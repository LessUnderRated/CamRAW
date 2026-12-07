package com.cameratesy.probe

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.view.MotionEvent
import android.view.View
import java.util.Locale
import kotlin.math.abs
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.min

/**
 * The light meter on the viewfinder: overlays drawn from the meter's 128 x 96 EV grid (false colour, zebra on cells
 * that will clip, the spot circle with its angle, saved spots with their zones), and a panel - EV100 readout (long
 * press locks it), modes, compensation, the equivalent-settings strip, RAW histogram, clip share and the meter's
 * switches. Touches outside the panel go through to the viewfinder (tap to focus also places the spot).
 */
@SuppressLint("ViewConstructor")
class MeterView(ctx: Context, private val meter: Meter, private val actions: Actions) : View(ctx) {
    interface Actions {
        fun driveChanged(); fun settingsChanged(); fun calibrate(); fun saveSpot()
        /** sensor uv of the RAW frame -> viewfinder uv (0..1 of this view), or null when outside the picture */
        fun toView(u: Float, v: Float): FloatArray?
        fun lensLabel(): String
    }

    private val dp = ctx.resources.displayMetrics.density
    var expanded = false
    private val accent = Color.rgb(255, 110, 60)
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 12 * dp; typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL) }
    private val big = Paint(text).apply { textSize = 24 * dp; typeface = Typeface.create("sans-serif-light", Typeface.NORMAL) }
    private val small = Paint(text).apply { textSize = 10 * dp }
    private val bg = Paint().apply { color = Color.argb(170, 0, 0, 0) }
    private val chipOn = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = accent }
    private val chipOff = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(70, 255, 255, 255) }
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1.5f * dp; color = Color.WHITE }
    private val grid = Bitmap.createBitmap(LightMeter.GW, LightMeter.GH, Bitmap.Config.ARGB_8888)
    private val gridPx = IntArray(LightMeter.GW * LightMeter.GH)
    private val gridPaint = Paint().apply { isFilterBitmap = false }
    private val zebraPaint = Paint().apply {
        val s = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
        for (y in 0 until 8) for (x in 0 until 8) s.setPixel(x, y, if ((x + y) % 8 < 3) Color.argb(200, 255, 255, 255) else Color.argb(90, 255, 0, 0))
        shader = BitmapShader(s, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT)
    }

    private class Hit(val r: RectF, val act: () -> Unit, val long: (() -> Unit)? = null)
    private val hits = ArrayList<Hit>()
    private var compTrack: RectF? = null
    private var pill = RectF()

    fun refresh() = postInvalidateOnAnimation()

    /** grid (cell x, y) -> view px; null if outside the picture */
    private fun cellToView(cx: Float, cy: Float): FloatArray? = actions.toView(cx / LightMeter.GW, cy / LightMeter.GH)?.let { floatArrayOf(it[0] * width, it[1] * height) }

    override fun onDraw(c: Canvas) {
        hits.clear(); compTrack = null
        val st = meter.state
        if (meter.enabled && st?.grid != null) drawOverlay(c, st)
        if (meter.enabled && st != null && st.grid != null) drawSpots(c, st)
        if (expanded) drawPanel(c, st) else drawPill(c, st)
    }

    private fun gridMatrix(): Matrix? {
        val a = cellToView(0f, 0f) ?: return null; val b = cellToView(LightMeter.GW.toFloat(), 0f) ?: return null; val d = cellToView(0f, LightMeter.GH.toFloat()) ?: return null
        return Matrix().apply { setPolyToPoly(floatArrayOf(0f, 0f, LightMeter.GW.toFloat(), 0f, 0f, LightMeter.GH.toFloat()), 0, floatArrayOf(a[0], a[1], b[0], b[1], d[0], d[1]), 0, 3) }
    }

    private fun drawOverlay(c: Canvas, st: Meter.State) {
        val g = st.grid ?: return
        if (!meter.falseColor && !meter.zebra) return
        val m = gridMatrix() ?: return
        // stops relative to the exposure setting; a cell clips when Y_target 2^(EV - EV_set) >= 1
        val clipAt = log2(1f / st.yTarget)
        var n = 0
        for (i in gridPx.indices) {
            val d = g.ev[i] - st.evSet
            val clips = g.flags[i] == LightMeter.CLIPPED || d >= clipAt
            if (clips) n++
            gridPx[i] = when {
                !meter.falseColor -> Color.TRANSPARENT
                clips -> Color.argb(150, 230, 30, 30)
                d < -4f -> Color.argb(130, 40, 80, 255)
                abs(d) <= 1f -> Color.argb(110, 150, 150, 150)
                d in 2f..2.5f -> Color.argb(140, 255, 220, 0)
                else -> Color.TRANSPARENT
            }
        }
        c.save(); c.clipRect(0f, 0f, width.toFloat(), height.toFloat()); c.concat(m)
        if (meter.falseColor) { grid.setPixels(gridPx, 0, LightMeter.GW, 0, 0, LightMeter.GW, LightMeter.GH); c.drawBitmap(grid, 0f, 0f, gridPaint) }
        if (meter.zebra) {
            zebraPaint.shader.setLocalMatrix(Matrix().apply { setScale(0.125f, 0.125f) })
            for (y in 0 until LightMeter.GH) {
                var x = 0
                while (x < LightMeter.GW) {
                    val i = y * LightMeter.GW + x
                    if (g.flags[i] == LightMeter.CLIPPED || g.ev[i] - st.evSet >= clipAt) {
                        var e = x; while (e + 1 < LightMeter.GW && (g.flags[y * LightMeter.GW + e + 1] == LightMeter.CLIPPED || g.ev[y * LightMeter.GW + e + 1] - st.evSet >= clipAt)) e++
                        c.drawRect(x.toFloat(), y.toFloat(), e + 1f, y + 1f, zebraPaint); x = e + 1
                    } else x++
                }
            }
        }
        c.restore()
        clipShare = n.toFloat() / gridPx.size
    }
    private var clipShare = 0f

    private fun drawSpots(c: Canvas, st: Meter.State) {
        val g = st.grid ?: return
        val pxPerCell = run { val a = cellToView(0f, 0f); val b = cellToView(1f, 0f); if (a == null || b == null) 0f else kotlin.math.hypot(b[0] - a[0], b[1] - a[1]) }
        // spot circle (always shown in SPOT mode, small cross in the others), labelled with its angle
        cellToView(meter.spotU * LightMeter.GW, meter.spotV * LightMeter.GH)?.let { p ->
            val r = max(6 * dp, st.spotCells * pxPerCell)
            ring.color = if (meter.mode == LightMeter.Mode.SPOT) accent else Color.argb(150, 255, 255, 255)
            c.drawCircle(p[0], p[1], r, ring)
            val ev = st.spot?.ev ?: g.at(meter.spotU, meter.spotV)
            val z = LightMeter.zone(ev, st.evSet)
            label(c, p[0] + r + 4 * dp, p[1], String.format(Locale.US, "%.1f° · EV %s · %s", meter.spotDeg, LightMeter.fmtEv(ev), zoneName(z)) + if (st.spot?.clipped == true) " ≥" else "")
        }
        for (s in meter.saved) cellToView(s.u * LightMeter.GW, s.v * LightMeter.GH)?.let { p ->
            ring.color = Color.argb(220, 120, 220, 255)
            c.drawCircle(p[0], p[1], 5 * dp, ring)
            label(c, p[0] + 8 * dp, p[1], "${zoneName(LightMeter.zone(s.ev, st.evSet))} · ${LightMeter.fmtEv(s.ev)}")
        }
    }

    private fun label(c: Canvas, x: Float, y: Float, s: String) {
        val w = small.measureText(s)
        val xx = min(x, width - w - 6 * dp)
        c.drawRoundRect(xx - 3 * dp, y - 9 * dp, xx + w + 3 * dp, y + 4 * dp, 4 * dp, 4 * dp, bg)
        c.drawText(s, xx, y, small)
    }

    private fun zoneName(z: Float): String {
        val roman = arrayOf("0", "I", "II", "III", "IV", "V", "VI", "VII", "VIII", "IX", "X")
        val whole = Math.round(z)
        val frac = z - whole
        val base = if (whole in 0..10) roman[whole] else if (whole < 0) "<0" else ">X"
        return "Zone $base" + when { frac > 0.2f -> "+⅓"; frac < -0.2f -> "−⅓"; else -> "" }
    }

    private fun evText(st: Meter.State?): String = when {
        !meter.enabled -> "EV off"
        st == null -> "EV …"
        else -> "EV " + LightMeter.fmtEv(st.evMetered)
    }

    private fun drawPill(c: Canvas, st: Meter.State?) {
        val s = evText(st) + (if (meter.locked) " · AEL" else "") + (if (meter.drive && meter.enabled) " · M" else "")
        val w = text.measureText(s) + 20 * dp
        pill = RectF(10 * dp, 8 * dp, 10 * dp + w, 36 * dp)
        c.drawRoundRect(pill, 14 * dp, 14 * dp, bg)
        c.drawText(s, pill.left + 10 * dp, pill.centerY() + 4 * dp, text)
        hits += Hit(pill, { expanded = true; invalidate() }, { toggleLock() })
    }

    private fun toggleLock() {
        val st = meter.state
        meter.locked = !meter.locked && st != null && !st.evMetered.isNaN()
        meter.lockedEv = if (meter.locked) st!!.evMetered else Float.NaN
        performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
        actions.settingsChanged(); invalidate()
    }

    private fun chips(c: Canvas, y: Float, items: List<Triple<String, Boolean, () -> Unit>>, h: Float = 24 * dp) {
        var x = 10 * dp
        val gap = 5 * dp
        val total = items.sumOf { (text.measureText(it.first) + 14 * dp).toDouble() }.toFloat() + gap * (items.size - 1)
        val scale = if (total > width - 20 * dp) (width - 20 * dp) / total else 1f
        for ((label, on, act) in items) {
            val w = (text.measureText(label) + 14 * dp) * scale
            val r = RectF(x, y, x + w, y + h)
            c.drawRoundRect(r, h / 2, h / 2, if (on) chipOn else chipOff)
            val tw = text.measureText(label)
            c.save(); c.scale(scale, 1f, r.centerX(), r.centerY()); c.drawText(label, r.centerX() - tw / 2, r.centerY() + 4 * dp, text); c.restore()
            hits += Hit(r, act)
            x += w + gap * scale
        }
    }

    private fun drawPanel(c: Canvas, st: Meter.State?) {
        val top = 6 * dp
        val panel = RectF(4 * dp, top, width - 4 * dp, top + 236 * dp)
        c.drawRoundRect(panel, 12 * dp, 12 * dp, bg)
        // row 1: readout (tap collapses, long press locks), mode, lens, lock; histogram on the right
        var y = top + 30 * dp
        c.drawText(evText(st), 14 * dp, y, big)
        val sub = listOfNotNull(meter.mode.label, actions.lensLabel(), if (meter.locked) "AEL" else null, if (st?.ae == true) "AE" else null,
            if (meter.comp != 0f) String.format(Locale.US, "%+.1f", meter.comp) else null).joinToString(" · ")
        c.drawText(sub, 14 * dp, y + 15 * dp, small)
        hits += Hit(RectF(panel.left, top, panel.left + 160 * dp, top + 50 * dp), { expanded = false; invalidate() }, { toggleLock() })
        st?.grid?.let { drawHist(c, RectF(width - 150 * dp, top + 8 * dp, width - 14 * dp, top + 44 * dp), it) }
        val note = listOfNotNull(st?.note?.takeIf { it.isNotEmpty() }, if (clipShare > 0.0005f) String.format(Locale.US, "clip %.1f%%", clipShare * 100) else null,
            st?.solved?.note?.takeIf { it.isNotEmpty() }).joinToString(" · ")
        if (note.isNotEmpty()) c.drawText(note, width - 150 * dp, top + 56 * dp, small)
        // row 2: modes
        y = top + 62 * dp
        chips(c, y, LightMeter.Mode.entries.map { m -> Triple(m.label, meter.mode == m, { meter.mode = m; actions.settingsChanged(); invalidate() }) })
        // row 3: compensation -3..+3 in 1/3 stops (in ETTR it moves only where grey renders)
        y += 34 * dp
        val tr = RectF(46 * dp, y + 8 * dp, width - 60 * dp, y + 12 * dp)
        c.drawText("±EV", 14 * dp, y + 14 * dp, small)
        c.drawRoundRect(tr, 2 * dp, 2 * dp, chipOff)
        for (k in -9..9) { val x = tr.left + (k + 9) / 18f * tr.width(); c.drawRect(x - 0.5f * dp, tr.top - (if (k % 3 == 0) 4 else 2) * dp, x + 0.5f * dp, tr.top, chipOff) }
        val kx = tr.left + (meter.comp + 3f) / 6f * tr.width()
        c.drawCircle(kx, tr.centerY(), 8 * dp, chipOn)
        c.drawText(String.format(Locale.US, "%+.1f", meter.comp), width - 52 * dp, y + 14 * dp, text)
        compTrack = RectF(tr.left - 10 * dp, y - 4 * dp, tr.right + 10 * dp, y + 24 * dp)
        // row 4: equivalent settings at this aperture (the solver's choice highlighted), or another camera's pairs
        y += 30 * dp
        drawStrip(c, y, st)
        // row 5 / 6: switches
        y += 30 * dp
        chips(c, y, listOf(
            Triple(if (meter.enabled) "ON" else "OFF", meter.enabled, { meter.enabled = !meter.enabled; if (!meter.enabled) { meter.locked = false; meter.drive = false }; actions.driveChanged(); invalidate() }),
            Triple(if (meter.drive) "DRIVE: METER" else "DRIVE: AUTO", meter.drive, { meter.drive = !meter.drive; actions.driveChanged(); invalidate() }),
            Triple("FALSE COLOR", meter.falseColor, { meter.falseColor = !meter.falseColor; invalidate() }),
            Triple("ZEBRA", meter.zebra, { meter.zebra = !meter.zebra; invalidate() }),
            Triple("+SPOT", false, { actions.saveSpot(); invalidate() }),
            Triple("CLR", false, { meter.saved.clear(); invalidate() }),
        ))
        y += 30 * dp
        val cal = st?.camKey?.let { meter.cal(it) }
        chips(c, y, listOf(
            Triple(String.format(Locale.US, "%.1f°", meter.spotDeg), false, { meter.spotDeg = listOf(0.5f, 1f, 2f, 5f).let { l -> l[(l.indexOf(meter.spotDeg).coerceAtLeast(0) + 1) % l.size] }; actions.settingsChanged(); invalidate() }),
            Triple(if (meter.rawFromMeter) "RAW EV: METER" else "RAW EV: PHONE", meter.rawFromMeter, { meter.rawFromMeter = !meter.rawFromMeter; invalidate() }),
            Triple("DNG", meter.saveDng, { meter.saveDng = !meter.saveDng; invalidate() }),
            Triple("EXT", meter.external, { meter.external = !meter.external; invalidate() }),
            Triple(when (cal?.source) { "reference" -> "CAL ✓"; "self" -> "CAL self"; "estimate" -> "CAL est."; else -> "CAL" }, cal?.measured == true, { actions.calibrate() }),
            Triple("TRIM " + String.format(Locale.US, "%+.1f", cal?.userTrim ?: 0f), (cal?.userTrim ?: 0f) != 0f, {
                cal?.let { it.userTrim = (Math.round((if (it.userTrim >= 0.95f) -1f else it.userTrim + 0.1f) * 10f) / 10f); meter.saveCal() }; actions.settingsChanged(); invalidate() }),
        ))
        y += 30 * dp
        // multi-spot summary
        if (meter.saved.size >= 2) {
            val evs = meter.saved.map { it.ev }
            c.drawText(String.format(Locale.US, "%d spots · average EV %.1f · range %.1f stops", evs.size, evs.average(), evs.max() - evs.min()), 14 * dp, y + 6 * dp, small)
        }
        hits += Hit(panel, {})            // swallow taps on the panel's background
    }

    private fun drawStrip(c: Canvas, y: Float, st: Meter.State?) {
        val ev = st?.evSet ?: Float.NaN
        if (ev.isNaN()) { c.drawText("no reading", 14 * dp, y + 14 * dp, small); return }
        val parts: List<Pair<String, Boolean>>
        if (meter.external) {
            val pairs = LightMeter.external(ev, meter.extIso, meter.extNd, meter.reciprocityP)
            parts = listOf("ISO ${meter.extIso}${if (meter.extNd > 0) " ND${meter.extNd.toInt()}" else ""}" to false) +
                pairs.map { (n, t, tc) -> (String.format(Locale.US, "f/%s %s", if (n % 1f == 0f) n.toInt().toString() else n.toString(), LightMeter.fmtShutter(tc))) to (tc > t * 1.01) }
            hits += Hit(RectF(10 * dp, y, width - 10 * dp, y + 24 * dp), {
                // tap: ISO 100 -> 3200, then ND 0 / 3 / 6 / 10 stops
                val isos = listOf(100, 200, 400, 800, 1600, 3200); val i = isos.indexOf(meter.extIso)
                if (i < isos.size - 1) meter.extIso = isos[i + 1] else { meter.extIso = 100; meter.extNd = listOf(0f, 3f, 6f, 10f).let { l -> l[(l.indexOf(meter.extNd) + 1) % l.size] } }
                invalidate() })
        } else {
            val s = meter.source ?: return
            val strip = LightMeter.strip(ev, (st?.grid?.fNumber ?: 1.8f), meter.limits(s.chars))
            val chosen = st?.solved?.iso
            val ci = strip.indexOfFirst { it.first == chosen }.let { if (it < 0) 0 else it }
            parts = strip.drop(max(0, ci - 2)).take(6).map { (iso, t) -> "$iso ${LightMeter.fmtShutter(t)}" to (iso == chosen) }
        }
        var x = 14 * dp
        for ((p, hl) in parts) {
            val red = meter.external && hl
            val paint = Paint(small).apply { color = when { red -> Color.rgb(255, 80, 80); !meter.external && hl -> accent; else -> Color.WHITE } }
            c.drawText(p, x, y + 14 * dp, paint); x += small.measureText(p) + 12 * dp
            if (x > width - 30 * dp) break
        }
    }

    /** RAW histogram per channel in stops below raw white (log scale), ETTR limit marked. */
    private fun drawHist(c: Canvas, r: RectF, g: LightMeter.Grid) {
        c.drawRect(r, Paint().apply { color = Color.argb(90, 0, 0, 0) })
        val cols = intArrayOf(Color.argb(200, 255, 80, 80), Color.argb(200, 80, 255, 80), Color.argb(200, 80, 255, 80), Color.argb(200, 90, 140, 255))
        val maxC = (0 until 4).maxOf { ch -> g.hist[ch].max() }.coerceAtLeast(1)
        val bw = r.width() / LightMeter.HIST_BINS
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeWidth = 1f * dp; style = Paint.Style.STROKE }
        for (ch in intArrayOf(0, 1, 3)) {
            p.color = cols[ch]
            val path = android.graphics.Path()
            for (b in 0 until LightMeter.HIST_BINS) {
                // bin 0 = within 1/4 stop of white, at the right
                val x = r.right - (b + 0.5f) * bw
                val v = log2(1f + g.hist[ch][b]) / log2(1f + maxC)
                val yy = r.bottom - v * r.height()
                if (b == 0) path.moveTo(x, yy) else path.lineTo(x, yy)
            }
            c.drawPath(path, p)
        }
        val ettr = r.right + log2(LightMeter.Y_MAX_ETTR) * 4f * bw
        c.drawLine(ettr, r.top, ettr, r.bottom, Paint().apply { color = accent; strokeWidth = 1f * dp })
    }

    private var downAt = 0L; private var down: Hit? = null; private var dragging = false
    private val longPress = Runnable { down?.long?.let { it(); down = null } }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val ct = compTrack
                if (expanded && ct != null && ct.contains(e.x, e.y)) { dragging = true; setComp(e.x, ct); return true }
                // the smallest hit area under the finger: a chip before the panel background it sits on
                val hh = hits.filter { it.r.contains(e.x, e.y) }.minByOrNull { it.r.width() * it.r.height() } ?: return false
                down = hh; downAt = e.eventTime
                if (hh.long != null) postDelayed(longPress, 500)
                return true
            }
            MotionEvent.ACTION_MOVE -> { if (dragging) compTrack?.let { setComp(e.x, it) }; return dragging || down != null }
            MotionEvent.ACTION_UP -> {
                removeCallbacks(longPress)
                if (dragging) { dragging = false; actions.settingsChanged(); return true }
                val h = down; down = null
                if (h != null && h.r.contains(e.x, e.y)) h.act()
                return h != null
            }
            MotionEvent.ACTION_CANCEL -> { removeCallbacks(longPress); down = null; dragging = false }
        }
        return false
    }

    private fun setComp(x: Float, tr: RectF) {
        val v = ((x - tr.left - 10 * dp) / (tr.width() - 20 * dp) * 6f - 3f).coerceIn(-3f, 3f)
        val q = Math.round(v * 3f) / 3f
        if (q != meter.comp) { meter.comp = q; performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK); invalidate() }
    }
}

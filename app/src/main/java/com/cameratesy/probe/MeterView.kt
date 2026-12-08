package com.cameratesy.probe

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.view.View
import java.util.Locale
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.min

/**
 * What the light meter draws on the viewfinder - display only; its controls are the camera screen's own (the EV pill,
 * the arc dial, the corner buttons and a row of pills, see CameraActivity). Always: the overlays from the meter's
 * 128 x 96 EV grid (false colour, zebra on cells that will clip) and the spot (a ring; with its angle, EV and zone in
 * SPOT mode). Nothing else sits on the picture: the readout is [MeterBar], below it.
 */
@SuppressLint("ViewConstructor")
class MeterView(ctx: Context, private val meter: Meter, private val host: Host) : View(ctx) {
    interface Host {
        /** sensor uv of the RAW frame -> viewfinder uv (0..1 of this view) */
        fun toView(u: Float, v: Float): FloatArray?
        fun lensLabel(): String
    }

    var open = false
    private val dp = ctx.resources.displayMetrics.density
    private val accent = Color.rgb(255, 110, 60)
    // the camera screen's type: small tracked capitals for labels (as the dial's title), bold white for values
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(190, 255, 255, 255); textSize = 9.5f * dp; letterSpacing = 0.1f; setShadowLayer(3 * dp, 0f, 0f, Color.argb(160, 0, 0, 0)) }
    private val value = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 11f * dp; typeface = Typeface.DEFAULT_BOLD; textAlign = Paint.Align.CENTER }
    private val tag = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 10f * dp }
    private val plate = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(110, 0, 0, 0) }      // the pills' background
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1.5f * dp }
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1.2f * dp; strokeJoin = Paint.Join.ROUND }
    private val grid = Bitmap.createBitmap(LightMeter.GW, LightMeter.GH, Bitmap.Config.ARGB_8888)
    private val gridPx = IntArray(LightMeter.GW * LightMeter.GH)
    private val gridPaint = Paint().apply { isFilterBitmap = false }
    private val zebraPaint = Paint().apply {
        val s = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
        for (y in 0 until 8) for (x in 0 until 8) s.setPixel(x, y, if ((x + y) % 8 < 3) Color.argb(200, 255, 255, 255) else Color.argb(90, 255, 0, 0))
        shader = BitmapShader(s, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT).apply { setLocalMatrix(Matrix().apply { setScale(0.125f, 0.125f) }) }
    }
    /** share of the frame that clips at the current setting (for the readout) */
    @Volatile var clipShare = 0f; private set

    fun refresh() = postInvalidateOnAnimation()

    private fun cellToView(cx: Float, cy: Float): FloatArray? = host.toView(cx / LightMeter.GW, cy / LightMeter.GH)?.let { floatArrayOf(it[0] * width, it[1] * height) }

    override fun onDraw(c: Canvas) {
        if (!meter.enabled) return
        val st = meter.state
        if (st?.grid != null) { drawOverlay(c, st); drawSpots(c, st) }
    }

    private fun drawOverlay(c: Canvas, st: Meter.State) {
        val g = st.grid ?: return
        val a = cellToView(0f, 0f) ?: return; val b = cellToView(LightMeter.GW.toFloat(), 0f) ?: return; val d = cellToView(0f, LightMeter.GH.toFloat()) ?: return
        val m = Matrix().apply { setPolyToPoly(floatArrayOf(0f, 0f, LightMeter.GW.toFloat(), 0f, 0f, LightMeter.GH.toFloat()), 0, floatArrayOf(a[0], a[1], b[0], b[1], d[0], d[1]), 0, 3) }
        // stops relative to the exposure setting; a cell clips when Y_target 2^(EV - EV_set) >= 1
        val clipAt = log2(1f / st.yTarget)
        var n = 0
        for (i in gridPx.indices) {
            val e = g.ev[i] - st.evSet
            val clips = g.flags[i] == LightMeter.CLIPPED || e >= clipAt
            if (clips) n++
            gridPx[i] = when {
                !meter.falseColor -> Color.TRANSPARENT
                clips -> Color.argb(150, 230, 30, 30)
                e < -4f -> Color.argb(130, 40, 80, 255)
                abs(e) <= 1f -> Color.argb(110, 150, 150, 150)
                e in 2f..2.5f -> Color.argb(140, 255, 220, 0)
                else -> Color.TRANSPARENT
            }
        }
        clipShare = n.toFloat() / gridPx.size
        if (!meter.falseColor && !meter.zebra) return
        c.save(); c.clipRect(0f, 0f, width.toFloat(), height.toFloat()); c.concat(m)
        if (meter.falseColor) { grid.setPixels(gridPx, 0, LightMeter.GW, 0, 0, LightMeter.GW, LightMeter.GH); c.drawBitmap(grid, 0f, 0f, gridPaint) }
        if (meter.zebra) for (y in 0 until LightMeter.GH) {
            var x = 0
            while (x < LightMeter.GW) {
                fun clips(xx: Int) = g.flags[y * LightMeter.GW + xx] == LightMeter.CLIPPED || g.ev[y * LightMeter.GW + xx] - st.evSet >= clipAt
                if (clips(x)) { var e = x; while (e + 1 < LightMeter.GW && clips(e + 1)) e++; c.drawRect(x.toFloat(), y.toFloat(), e + 1f, y + 1f, zebraPaint); x = e + 1 } else x++
            }
        }
        c.restore()
    }

    private fun drawSpots(c: Canvas, st: Meter.State) {
        val g = st.grid ?: return
        val pxPerCell = run { val a = cellToView(0f, 0f); val b = cellToView(1f, 0f); if (a == null || b == null) 0f else hypot(b[0] - a[0], b[1] - a[1]) }
        val spotMode = meter.mode == LightMeter.Mode.SPOT
        // the spot: accent with its reading in SPOT mode or with the meter open, a faint ring otherwise
        cellToView(meter.spotU * LightMeter.GW, meter.spotV * LightMeter.GH)?.let { p ->
            val r = max(6 * dp, st.spotCells * pxPerCell)
            ring.color = if (spotMode) accent else Color.argb(if (open) 200 else 90, 255, 255, 255)
            c.drawCircle(p[0], p[1], r, ring)
            if (spotMode) {
                val ev = st.spot?.ev ?: g.at(meter.spotU, meter.spotV)
                chip(c, p[0] + r + 6 * dp, p[1], String.format(Locale.US, "%.1f°  EV %s%s  %s", meter.spotDeg, LightMeter.fmtEv(ev), if (st.spot?.clipped == true) "+" else "", zoneName(LightMeter.zone(ev, st.evSet))))
            }
        }
        for (s in meter.saved) cellToView(s.u * LightMeter.GW, s.v * LightMeter.GH)?.let { p ->
            ring.color = Color.argb(230, 255, 255, 255)
            c.drawCircle(p[0], p[1], 4 * dp, ring)
            chip(c, p[0] + 9 * dp, p[1], zoneName(LightMeter.zone(s.ev, st.evSet)) + "  " + LightMeter.fmtEv(s.ev))
        }
    }

    /** A small pill of text next to a point (kept inside the view). */
    private fun chip(c: Canvas, x: Float, y: Float, s: String) {
        val w = tag.measureText(s) + 14 * dp; val h = 20 * dp
        val xx = min(x, width - w - 6 * dp); val yy = (y - h / 2).coerceIn(4 * dp, height - h - 4 * dp)
        c.drawRoundRect(xx, yy, xx + w, yy + h, h / 2, h / 2, plate)
        c.drawText(s, xx + 7 * dp, yy + h / 2 + 3.5f * dp, tag)
    }

    private fun zoneName(z: Float): String {
        val roman = arrayOf("0", "I", "II", "III", "IV", "V", "VI", "VII", "VIII", "IX", "X")
        val whole = Math.round(z); val frac = z - whole
        return "Zone " + (if (whole in 0..10) roman[whole] else if (whole < 0) "<0" else ">X") + when { frac > 0.2f -> "+⅓"; frac < -0.2f -> "−⅓"; else -> "" }
    }
}

/**
 * The meter's readout, at the bottom of the viewfinder next to the controls. Closed: a small "EV 7.4" pill (tap opens
 * the meter, long press locks the reading). Open: one card - EV and mode, the equivalent settings a stop either side of
 * the solver's choice, the RAW histogram. Touches outside the pill / card go through to the viewfinder.
 */
@SuppressLint("ViewConstructor")
class MeterBar(ctx: Context, private val meter: Meter, private val host: Host) : View(ctx) {
    interface Host { fun tap(); fun longPress(); fun clipShare(): Float; fun driving(): Boolean }

    var open = false; set(v) { field = v; invalidate() }
    private val dp = ctx.resources.displayMetrics.density
    private val accent = Color.rgb(255, 110, 60)
    private val warn = Color.rgb(255, 96, 96)
    private val plate = Paint(Paint.ANTI_ALIAS_FLAG)
    private val small = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 9.5f * dp; letterSpacing = 0.1f }
    private val big = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 22f * dp; typeface = Typeface.DEFAULT_BOLD }
    private val mid = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 14f * dp; typeface = Typeface.DEFAULT_BOLD; textAlign = Paint.Align.CENTER }
    private val pillText = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 12.5f * dp; typeface = Typeface.DEFAULT_BOLD }
    private val rule = Paint().apply { color = Color.argb(45, 255, 255, 255) }
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1.2f * dp; strokeJoin = Paint.Join.ROUND }
    private val active = RectF()

    private fun evText(st: Meter.State?) = when { !meter.enabled -> "off"; st == null || st.evMetered.isNaN() -> "–"; else -> LightMeter.fmtEv(st.evMetered) }
    private fun dim(a: Int) = Color.argb(a, 255, 255, 255)

    override fun onDraw(c: Canvas) {
        val st = meter.state
        if (!open) {
            // the pill, bottom left, in the screen's pill style
            // off (RAW / HDR with the live meter not switched on): a dim "METER" to tap
            val s = if (!meter.enabled) "METER" else "EV " + evText(st) + (if (meter.locked) "  AE-L" else "") + (if (host.driving()) "  M" else "")
            pillText.color = if (meter.enabled) Color.WHITE else dim(150)
            val w = pillText.measureText(s) + 24 * dp; val h = 32 * dp
            active.set(10 * dp, height - h, 10 * dp + w, height.toFloat())
            plate.color = Color.argb(110, 0, 0, 0)
            c.drawRoundRect(active, h / 2, h / 2, plate)
            c.drawText(s, active.left + 12 * dp, active.centerY() + 4.5f * dp, pillText)
            return
        }
        active.set(10 * dp, 0f, width - 10 * dp, height.toFloat())
        plate.color = Color.argb(150, 0, 0, 0)
        c.drawRoundRect(active, 16 * dp, 16 * dp, plate)
        val top = active.top + 19 * dp; val base = active.bottom - 12 * dp          // label line, value line
        // --- EV and mode
        val x0 = active.left + 16 * dp
        small.textAlign = Paint.Align.LEFT; small.color = if (meter.locked) accent else dim(170)
        c.drawText((if (meter.locked) "AE-L · " else "EV · ") + meter.mode.label, x0, top, small)
        val ev = evText(st)
        c.drawText(ev, x0, base, big)
        val calTag = when (st?.camKey?.let { meter.cal(it).source }) { "estimate" -> "EST"; "default" -> "UNCAL"; else -> if (st?.ae == true) "AE" else "" }
        if (calTag.isNotEmpty()) { small.color = dim(120); c.drawText(calTag, x0 + big.measureText(ev) + 6 * dp, base, small) }
        val leftW = 104 * dp; val histW = 100 * dp
        c.drawRect(active.left + leftW, active.top + 12 * dp, active.left + leftW + 1 * dp, active.bottom - 12 * dp, rule)
        c.drawRect(active.right - histW - 1 * dp, active.top + 12 * dp, active.right - histW, active.bottom - 12 * dp, rule)
        // --- equivalent settings: the solver's choice in the middle, a stop either side
        val mx0 = active.left + leftW; val mw = active.right - histW - mx0
        val evSet = st?.evSet ?: Float.NaN
        class Col(val label: String, val value: String, val colour: Int)
        val cols: List<Col> = when {
            evSet.isNaN() -> emptyList()
            meter.external -> LightMeter.external(evSet, meter.extIso, meter.extNd, meter.reciprocityP).filter { it.first in listOf(2.8f, 5.6f, 11f) }
                .map { (n, t, tc) -> Col("f/" + (if (n % 1f == 0f) n.toInt().toString() else n.toString()), LightMeter.fmtShutter(tc), if (tc > t * 1.01) warn else Color.WHITE) }
            else -> meter.source?.let { s ->
                val strip = LightMeter.strip(evSet, st?.grid?.fNumber ?: 1.8f, meter.limits(s.chars))
                val chosen = st?.solved?.iso
                val ci = strip.indexOfFirst { it.first == chosen }.coerceAtLeast(0).coerceIn(min(3, strip.size - 1), max(0, strip.size - 4))
                val short = (st?.solved?.shortStops ?: 0f) > 0.2f
                listOfNotNull(strip.getOrNull(ci - 3), strip.getOrNull(ci), strip.getOrNull(ci + 3)).map { (iso, t) ->
                    val sel = iso == chosen || (chosen != null && strip.none { it.first == chosen } && iso == strip[ci].first)
                    Col("ISO $iso" + (if (sel && short) String.format(Locale.US, "  −%.1f", st!!.solved!!.shortStops) else ""), LightMeter.fmtShutter(t), if (sel) (if (short) warn else accent) else Color.WHITE)
                }
            } ?: emptyList()
        }
        small.textAlign = Paint.Align.CENTER
        if (cols.isEmpty()) { small.color = dim(150); c.drawText(if (st?.ae == true) "CAMERA AE" else "WAITING", mx0 + mw / 2, active.centerY() + 3 * dp, small) }
        cols.forEachIndexed { i, col ->
            val cx = mx0 + mw * (i + 0.5f) / cols.size
            small.color = if (col.colour == Color.WHITE) dim(150) else col.colour
            c.drawText(col.label, cx, top, small)
            mid.color = col.colour; c.drawText(col.value, cx, base - 1 * dp, mid)
        }
        // --- RAW histogram (stops below white, log scale), ETTR limit, clip share
        // (labelled like the other two blocks: "RAW", or the share of the frame that clips)
        val hr = RectF(active.right - histW + 12 * dp, top + 6 * dp, active.right - 14 * dp, active.bottom - 10 * dp)
        val clip = host.clipShare()
        small.textAlign = Paint.Align.LEFT; small.color = if (clip > 0.0005f) warn else dim(150)
        c.drawText(if (clip > 0.0005f) String.format(Locale.US, "CLIP %.1f%%", clip * 100) else "RAW", hr.left, top, small)
        st?.grid?.let { g ->
            val maxC = (0 until 4).maxOf { ch -> g.hist[ch].max() }.coerceAtLeast(1)
            val bw = hr.width() / LightMeter.HIST_BINS
            for ((ch, colour) in listOf(0 to Color.argb(220, 255, 90, 90), 3 to Color.argb(220, 100, 150, 255), 1 to Color.argb(235, 120, 255, 120))) {
                line.color = colour
                val path = Path()
                for (b in 0 until LightMeter.HIST_BINS) {
                    val x = hr.right - (b + 0.5f) * bw
                    val y = hr.bottom - log2(1f + g.hist[ch][b]) / log2(1f + maxC) * hr.height()
                    if (b == 0) path.moveTo(x, y) else path.lineTo(x, y)
                }
                c.drawPath(path, line)
            }
            line.color = accent
            val ettr = hr.right + log2(LightMeter.Y_MAX_ETTR) * 4f * bw
            c.drawLine(ettr, hr.top, ettr, hr.bottom, line)
        }
    }

    private var down = false
    private val longPress = Runnable { if (down) { down = false; host.longPress() } }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: android.view.MotionEvent): Boolean {
        when (e.actionMasked) {
            android.view.MotionEvent.ACTION_DOWN -> { if (!active.contains(e.x, e.y)) return false; down = true; postDelayed(longPress, 450); return true }
            android.view.MotionEvent.ACTION_UP -> { removeCallbacks(longPress); if (down && active.contains(e.x, e.y)) host.tap(); down = false; return true }
            android.view.MotionEvent.ACTION_CANCEL -> { removeCallbacks(longPress); down = false }
        }
        return down
    }
}

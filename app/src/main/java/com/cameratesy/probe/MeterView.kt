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
 * 128 x 96 EV grid (false colour, zebra on cells that will clip) and the spot with its angle, EV and zone. With the
 * meter open ([open]): a slim readout under the EV pill - RAW histogram, the equivalent settings, one status line.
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
    private var clipShare = 0f

    fun refresh() = postInvalidateOnAnimation()

    private fun cellToView(cx: Float, cy: Float): FloatArray? = host.toView(cx / LightMeter.GW, cy / LightMeter.GH)?.let { floatArrayOf(it[0] * width, it[1] * height) }

    override fun onDraw(c: Canvas) {
        if (!meter.enabled) return
        val st = meter.state
        if (st?.grid != null) { drawOverlay(c, st); drawSpots(c, st) }
        if (open) drawReadout(c, st)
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
            if (spotMode || open) {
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

    /** Under the EV pill: histogram (top right), the equivalent settings in one bar, one status line. */
    private fun drawReadout(c: Canvas, st: Meter.State?) {
        val m = 10 * dp
        st?.grid?.let { drawHist(c, RectF(width - m - 112 * dp, 8 * dp, width - m, 40 * dp), it) }
        val bar = RectF(m, 48 * dp, width - m, 76 * dp)
        c.drawRoundRect(bar, bar.height() / 2, bar.height() / 2, plate)
        val ev = st?.evSet ?: Float.NaN
        val items: List<Pair<String, Int>> = when {       // text, colour
            ev.isNaN() -> listOf("waiting for a reading" to Color.argb(170, 255, 255, 255))
            meter.external -> LightMeter.external(ev, meter.extIso, meter.extNd, meter.reciprocityP).filter { it.first in listOf(2f, 2.8f, 4f, 5.6f, 8f, 11f, 16f) }.takeLast(5)
                .map { (n, t, tc) -> "f/${if (n % 1f == 0f) n.toInt().toString() else n.toString()}  ${LightMeter.fmtShutter(tc)}" to (if (tc > t * 1.01) Color.rgb(255, 90, 90) else Color.WHITE) }
            else -> meter.source?.let { s ->
                val strip = LightMeter.strip(ev, st?.grid?.fNumber ?: 1.8f, meter.limits(s.chars))
                val chosen = st?.solved?.iso
                // whole stops of ISO around the solver's choice
                val ci = strip.indexOfFirst { it.first == chosen }.coerceAtLeast(0)
                (-2..2).mapNotNull { k -> strip.getOrNull(ci + 3 * k) }.map { (iso, t) -> "$iso  ${LightMeter.fmtShutter(t)}" to (if (iso == chosen) accent else Color.WHITE) }
            } ?: listOf("camera AE" to Color.argb(170, 255, 255, 255))
        }
        val slot = bar.width() / items.size
        items.forEachIndexed { i, (s, col) -> value.color = col; c.drawText(s, bar.left + slot * (i + 0.5f), bar.centerY() + 4 * dp, value) }
        // status: what the number rests on, and anything to know about it
        val evs = meter.saved.map { it.ev }
        val parts = listOfNotNull(
            if (meter.external) "ISO ${meter.extIso}" + (if (meter.extNd > 0f) " · ND ${meter.extNd.toInt()}" else "") else "ISO · SHUTTER AT f/${String.format(Locale.US, "%.1f", st?.grid?.fNumber ?: 1.8f)}",
            host.lensLabel().uppercase(Locale.US),
            if (st?.ae == true) "CAMERA AE" else null,
            if (clipShare > 0.0005f) String.format(Locale.US, "CLIP %.1f%%", clipShare * 100) else null,
            st?.note?.takeIf { it.isNotEmpty() }?.uppercase(Locale.US), st?.solved?.note?.takeIf { it.isNotEmpty() }?.uppercase(Locale.US),
            if (evs.size >= 2) String.format(Locale.US, "%d SPOTS · AVG %.1f · RANGE %.1f", evs.size, evs.average(), evs.max() - evs.min()) else null)
        c.drawText(android.text.TextUtils.ellipsize(parts.joinToString("  ·  "), android.text.TextPaint(label), bar.width() - 8 * dp, android.text.TextUtils.TruncateAt.END).toString(),
            bar.left + 6 * dp, bar.bottom + 15 * dp, label)
    }

    /** RAW histogram per channel in stops below raw white (log scale), the ETTR limit marked. */
    private fun drawHist(c: Canvas, r: RectF, g: LightMeter.Grid) {
        c.drawRoundRect(r, 10 * dp, 10 * dp, plate)
        val inner = RectF(r.left + 6 * dp, r.top + 4 * dp, r.right - 6 * dp, r.bottom - 4 * dp)
        val maxC = (0 until 4).maxOf { ch -> g.hist[ch].max() }.coerceAtLeast(1)
        val bw = inner.width() / LightMeter.HIST_BINS
        for ((ch, col) in listOf(0 to Color.argb(220, 255, 90, 90), 3 to Color.argb(220, 100, 150, 255), 1 to Color.argb(230, 120, 255, 120))) {
            line.color = col
            val path = Path()
            for (b in 0 until LightMeter.HIST_BINS) {
                val x = inner.right - (b + 0.5f) * bw                                   // bin 0 = within 1/4 stop of white, at the right
                val y = inner.bottom - log2(1f + g.hist[ch][b]) / log2(1f + maxC) * inner.height()
                if (b == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            c.drawPath(path, line)
        }
        line.color = accent
        val ettr = inner.right + log2(LightMeter.Y_MAX_ETTR) * 4f * bw
        c.drawLine(ettr, inner.top, ettr, inner.bottom, line)
    }
}

package com.cameratesy.probe

import android.graphics.Bitmap
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * TAP metering as LOCAL exposure. Brightening the whole picture until a dark spot is middle grey blows everything else
 * out, and widening the highlight roll-off only squeezes it all flat (v1.0.3 / v1.0.5). The classic remedy is to
 * change the exposure of the picture's BASE layer only - its large-scale brightness, smooth inside areas and sharp at
 * their edges - and keep the detail on top as it is (Durand & Dorsey 2002, "Fast bilateral filtering for the display
 * of high-dynamic-range images": base/detail in log luminance, only the base compressed).
 *
 * The base here is the guided filter of log2 luma with itself as the guide (He, Sun & Tang, "Guided image filtering",
 * TPAMI 2013, which lists HDR compression among its uses; edge-preserving, no gradient reversal). Its "fast" form
 * (He & Sun 2015, arXiv:1505.00996) computes the smoothed coefficients a, b at 1/4 size and applies B = a I + b at full
 * size, which keeps the edges at full resolution: prep.frag does that per pixel.
 *
 * The tapped spot's base gets the exposure that puts it at 18%; the change fades linearly in log2 base to nothing at the
 * picture's brightest base (lifting a dark spot) or darkest (darkening a bright one), so the far end of the range stays
 * where the develop put it. Within an area the base is smooth, so the gain is too: local contrast and texture are kept.
 */
object TapTone {
    /** [ab]: mean a, mean b per cell (interleaved), [w] x [h] cells over the frame; [lo] / [hi]: the 0.5% / 99.5%
     *  base levels (log2); [src]: the picture it was made from. */
    class Map(val w: Int, val h: Int, val ab: FloatArray, val lo: Float, val hi: Float, val src: Bitmap?) {
        /** Base level (log2) at ([u], [v]) of a pixel with log2 luma [i]. */
        fun baseAt(u: Float, v: Float, i: Float): Float {
            val x = (u * w - 0.5f).coerceIn(0f, w - 1f); val y = (v * h - 0.5f).coerceIn(0f, h - 1f)
            val x0 = x.toInt().coerceAtMost(w - 1); val y0 = y.toInt().coerceAtMost(h - 1)
            val x1 = min(w - 1, x0 + 1); val y1 = min(h - 1, y0 + 1); val fx = x - x0; val fy = y - y0
            fun at(k: Int): Float = (ab[(y0 * w + x0) * 2 + k] * (1 - fx) + ab[(y0 * w + x1) * 2 + k] * fx) * (1 - fy) +
                (ab[(y1 * w + x0) * 2 + k] * (1 - fx) + ab[(y1 * w + x1) * 2 + k] * fx) * fy
            return at(0) * i + at(1)
        }
    }

    /** Subsampling (fast guided filter: s = 4), window radius (share of the long side, at 1/4 size), and eps (log2^2:
     *  steps of ~1 stop and more are edges, finer variation is smoothed). */
    private const val S = 4
    private const val R = 0.02f
    private const val EPS = 0.25f

    private fun dec(c: Float): Float = if (c <= 0.04045f) c / 12.92f else ((c + 0.055f) / 1.055f).pow(2.4f)
    private fun halfToFloat(h: Int): Float {
        val e = (h shr 10) and 31; val m = h and 1023
        val v = when (e) { 0 -> m / 1024f / 16384f; 31 -> 65504f; else -> (1f + m / 1024f) * 2f.pow(e - 15) }
        return if (h and 0x8000 != 0) -v else v
    }

    /** Linear luma per cell of [S] x [S] pixels of [pv] (ARGB_8888 or RGBA_F16, sRGB-encoded). */
    fun cells(pv: Bitmap): Triple<Int, Int, FloatArray> {
        val w = pv.width; val h = pv.height; val cw = max(1, w / S); val ch = max(1, h / S)
        val out = FloatArray(cw * ch)
        val f16 = pv.config == Bitmap.Config.RGBA_F16
        val buf = if (f16) ByteBuffer.allocate(w * h * 8).order(ByteOrder.nativeOrder()).also { pv.copyPixelsToBuffer(it) } else null
        val px = if (f16) null else IntArray(w * h).also { pv.getPixels(it, 0, w, 0, 0, w, h) }
        val lut = FloatArray(256) { dec(it / 255f) }
        for (cy in 0 until ch) for (cx in 0 until cw) {
            var s = 0f; var n = 0
            var y = cy * S; while (y < min(h, cy * S + S)) { var x = cx * S; while (x < min(w, cx * S + S)) {
                val i = y * w + x
                if (buf != null) {
                    val r = dec(halfToFloat(buf.getShort(i * 8).toInt() and 0xFFFF)); val g = dec(halfToFloat(buf.getShort(i * 8 + 2).toInt() and 0xFFFF))
                    val b = dec(halfToFloat(buf.getShort(i * 8 + 4).toInt() and 0xFFFF))
                    s += 0.2126f * r + 0.7152f * g + 0.0722f * b
                } else { val c = px!![i]; s += 0.2126f * lut[(c shr 16) and 255] + 0.7152f * lut[(c shr 8) and 255] + 0.0722f * lut[c and 255] }
                n++; x += 2 }; y += 2 }
            out[cy * cw + cx] = s / max(1, n)
        }
        return Triple(cw, ch, out)
    }

    fun build(pv: Bitmap): Map {
        val (w, h, lum) = cells(pv)
        return build(w, h, lum, pv)
    }

    /** The guided filter of I = log2 luma with itself as guide (He et al. Algorithm 1), on [w] x [h] cells. */
    fun build(w: Int, h: Int, lum: FloatArray, src: Bitmap?): Map {
        val n = w * h; val r = max(2, (R * max(w, h)).roundToInt())
        val inv = (1.0 / ln(2.0)).toFloat()
        val i0 = FloatArray(n) { ln(max(lum[it], 1e-5f)) * inv }
        val mI = box(i0, w, h, r); val mII = box(FloatArray(n) { i0[it] * i0[it] }, w, h, r)
        val a = FloatArray(n); val b = FloatArray(n)
        for (k in 0 until n) { val v = max(0f, mII[k] - mI[k] * mI[k]); a[k] = v / (v + EPS); b[k] = mI[k] - a[k] * mI[k] }
        val ma = box(a, w, h, r); val mb = box(b, w, h, r)
        val ab = FloatArray(n * 2); val base = FloatArray(n)
        for (k in 0 until n) { ab[k * 2] = ma[k]; ab[k * 2 + 1] = mb[k]; base[k] = ma[k] * i0[k] + mb[k] }
        base.sort()
        return Map(w, h, ab, base[(n * 0.005f).toInt()], base[((n - 1) * 0.995f).toInt()], src)
    }

    /** Mean over the (2r+1)^2 window, clipped at the borders (integral image). */
    private fun box(src: FloatArray, w: Int, h: Int, r: Int): FloatArray {
        val sat = DoubleArray((w + 1) * (h + 1))
        for (y in 0 until h) { var row = 0.0; for (x in 0 until w) { row += src[y * w + x]; sat[(y + 1) * (w + 1) + x + 1] = sat[y * (w + 1) + x + 1] + row } }
        val out = FloatArray(w * h)
        for (y in 0 until h) { val y0 = max(0, y - r); val y1 = min(h, y + r + 1)
            for (x in 0 until w) { val x0 = max(0, x - r); val x1 = min(w, x + r + 1)
                val s = sat[y1 * (w + 1) + x1] - sat[y0 * (w + 1) + x1] - sat[y1 * (w + 1) + x0] + sat[y0 * (w + 1) + x0]
                out[y * w + x] = (s / ((y1 - y0) * (x1 - x0))).toFloat() } }
        return out
    }

    /**
     * The TAP setting for a spot of linear luma [lum] at ([u], [v]): (gain EV, spot base, far base). The gain puts the
     * spot's base at 18% (at most +-[maxEv]); the far end is the picture's brightest (lifting) or darkest (darkening)
     * base, at least a stop past where the spot lands so the curve keeps rising (output base = B + gain fades from the
     * spot's 18% to the far end's own level).
     */
    fun setting(m: Map, u: Float, v: Float, lum: Float, maxEv: Float = 6f): FloatArray {
        val i = ln(max(lum, 1e-5f)) / ln(2f)
        val bs = m.baseAt(u, v, i)
        val g = (ln(0.18f) / ln(2f) - bs).coerceIn(-maxEv, maxEv)
        val far = if (g >= 0f) max(m.hi, bs + g + 1f) else min(m.lo, bs + g - 1f)
        return floatArrayOf(g, bs, far)
    }
}

package com.cameratesy.probe

import java.util.concurrent.Executors
import java.util.concurrent.Future
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * Linear RAW develop for the absolute film-simulation LUTs.
 *
 * abpy/FujifilmCameraProfiles' cube LUTs are made for "an image with linear contrast" from a linear camera profile with
 * white balance As Shot (Adobe Camera Raw). Phone JPEGs are not that: they carry the vendor's tone curve and local tone
 * mapping, so the app could only apply the looks relative to Provia. A RAW_SENSOR frame can be developed exactly like
 * a linear profile does:
 *   black / white level -> lens shading gain map -> as-shot WB gains -> demosaic (Malvar-He-Cutler 2004)
 *   -> clip at the saturation point -> camera colour matrix (camera RGB -> linear sRGB, from the capture result)
 *   -> exposure gain -> sRGB encoding (no tone curve).
 * The absolute LUT then supplies Fuji's tone curve and colour. Exposure: solved so the median brightness after the
 * Provia LUT matches the phone's own JPEG of the same frame (validated on Fujifilm X-T4 RAF + in-camera Provia JPEGs:
 * median-matched exposure lands within 0.05 EV of the best fit, ColorChecker mean dE ~3.5 vs 10.7 without the LUT;
 * see tools/filmsim/raw_validate.py).
 */
class RawDevelop(threads: Int = Runtime.getRuntime().availableProcessors().coerceIn(1, 8)) : AutoCloseable {

    /**
     * @param data  raw mosaic, row-major w*h (RAW_SENSOR, 16-bit unsigned stored in Short)
     * @param cfa   CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT (0 RGGB, 1 GRBG, 2 GBRG, 3 BGGR)
     * @param black black level per 2x2 position, index (y&1)*2 + (x&1)
     * @param gains as-shot WB gains R, G_even, G_odd, B (COLOR_CORRECTION_GAINS)
     * @param ccm   3x3 row-major camera RGB (after gains) -> linear sRGB (COLOR_CORRECTION_TRANSFORM)
     * @param shading optional lens shading map, mapH x mapW x 4 (R, G_even, G_odd, B gains), spanning the whole frame
     */
    class Input(
        val w: Int, val h: Int, val data: ShortArray, val cfa: Int, val black: FloatArray, val white: Float,
        val gains: FloatArray, val ccm: FloatArray, val shading: FloatArray? = null, val mapW: Int = 0, val mapH: Int = 0,
    )

    class Output(val w: Int, val h: Int, val argb: IntArray, val ev: Float, val ms: Long)

    private val pool = Executors.newFixedThreadPool(threads)
    private val nThreads = threads
    override fun close() = pool.shutdown()

    /** colour (0 R, 1 G, 2 B) at 2x2 position (y&1)*2+(x&1) */
    private fun pattern(cfa: Int): IntArray = when (cfa) {
        1 -> intArrayOf(1, 0, 2, 1)   // GRBG
        2 -> intArrayOf(1, 2, 0, 1)   // GBRG
        3 -> intArrayOf(2, 1, 1, 0)   // BGGR
        else -> intArrayOf(0, 1, 1, 2) // RGGB
    }

    private fun parallel(n: Int, body: (Int, Int) -> Unit) {
        val step = (n + nThreads * 4 - 1) / (nThreads * 4)
        val fs = ArrayList<Future<*>>()
        var s = 0
        while (s < n) { val a = s; val b = min(n, s + step); fs += pool.submit { body(a, b) }; s = b }
        fs.forEach { it.get() }
    }

    /** Shading gain for colour [c] (0 R, 1 G, 2 B) at pixel (x, y): bilinear in the map. */
    private fun shadingAt(inp: Input, c: Int, x: Int, y: Int): Float {
        val sm = inp.shading ?: return 1f
        val mx = x.toFloat() / max(1, inp.w - 1) * (inp.mapW - 1); val my = y.toFloat() / max(1, inp.h - 1) * (inp.mapH - 1)
        val x0 = min(mx.toInt(), inp.mapW - 2).coerceAtLeast(0); val y0 = min(my.toInt(), inp.mapH - 2).coerceAtLeast(0)
        val fx = mx - x0; val fy = my - y0
        fun g(xx: Int, yy: Int): Float {
            val o = (yy * inp.mapW + xx) * 4
            return when (c) { 0 -> sm[o]; 2 -> sm[o + 3]; else -> 0.5f * (sm[o + 1] + sm[o + 2]) }
        }
        if (inp.mapW < 2 || inp.mapH < 2) return g(0, 0)
        return (g(x0, y0) * (1 - fx) + g(x0 + 1, y0) * fx) * (1 - fy) + (g(x0, y0 + 1) * (1 - fx) + g(x0 + 1, y0 + 1) * fx) * fy
    }

    private fun gainOf(inp: Input, c: Int) = when (c) { 0 -> inp.gains[0]; 2 -> inp.gains[3]; else -> 0.5f * (inp.gains[1] + inp.gains[2]) }

    /**
     * Normalised, shading-corrected, white-balanced mosaic (each sample clipped at sensor saturation first).
     * Shading is applied per 8x8 block centre (the map is a smooth ~17x13 grid).
     */
    private fun mosaic(inp: Input): FloatArray {
        val pat = pattern(inp.cfa); val m = FloatArray(inp.w * inp.h)
        val scale = FloatArray(4) { 1f / max(1f, inp.white - inp.black[it]) }
        val wb = FloatArray(3) { gainOf(inp, it) }
        parallel((inp.h + 7) / 8) { a, b ->
            val blk = FloatArray(4)
            for (by in a until b) for (bx in 0 until (inp.w + 7) / 8) {
                for (p in 0 until 4) { val c = pat[p]; blk[p] = shadingAt(inp, c, bx * 8 + 4, by * 8 + 4) * wb[c] }
                for (y in by * 8 until min(inp.h, by * 8 + 8)) for (x in bx * 8 until min(inp.w, bx * 8 + 8)) {
                    val p = ((y and 1) shl 1) or (x and 1); val i = y * inp.w + x
                    val v = ((inp.data[i].toInt() and 0xFFFF) - inp.black[p]) * scale[p]
                    m[i] = v.coerceIn(0f, 1f) * blk[p]
                }
            }
        }
        return m
    }

    /** Saturation point after WB: the channel with the smallest gain clips first; clamp all three there (no pink highlights). */
    private fun clipLevel(inp: Input) = minOf(gainOf(inp, 0), gainOf(inp, 1), gainOf(inp, 2))

    /**
     * Small linear-sRGB sample of the frame (2x2 superpixels every [step] quads), before the exposure gain:
     * for the exposure solve. Returns interleaved rgb.
     */
    fun stats(inp: Input, step: Int = 8): FloatArray {
        val pat = pattern(inp.cfa); val clip = clipLevel(inp)
        val qw = inp.w / 2; val qh = inp.h / 2
        val out = ArrayList<Float>()
        val rgb = FloatArray(3); val cnt = IntArray(3)
        var qy = step / 2
        while (qy < qh) {
            var qx = step / 2
            while (qx < qw) {
                rgb.fill(0f); cnt.fill(0)
                for (p in 0 until 4) {
                    val x = qx * 2 + (p and 1); val y = qy * 2 + (p shr 1); val c = pat[p]
                    val v = ((inp.data[y * inp.w + x].toInt() and 0xFFFF) - inp.black[p]) / max(1f, inp.white - inp.black[p])
                    rgb[c] += v.coerceIn(0f, 1f) * shadingAt(inp, c, x, y) * gainOf(inp, c); cnt[c]++
                }
                for (c in 0 until 3) rgb[c] = min(rgb[c] / max(1, cnt[c]), clip)
                val cc = inp.ccm
                out += max(0f, cc[0] * rgb[0] + cc[1] * rgb[1] + cc[2] * rgb[2])
                out += max(0f, cc[3] * rgb[0] + cc[4] * rgb[1] + cc[5] * rgb[2])
                out += max(0f, cc[6] * rgb[0] + cc[7] * rgb[1] + cc[8] * rgb[2])
                qx += step
            }
            qy += step
        }
        return out.toFloatArray()
    }

    /**
     * Exposure (EV) so the median luma after [lut] (applied to the sRGB-encoded linear image) equals [targetMedian]
     * (median luma of the phone's JPEG, sRGB-encoded 0..1). Bisection: the LUT output rises with exposure.
     */
    fun solveExposure(stats: FloatArray, lut: CpuLut, targetMedian: Float, lo: Float = -3f, hi: Float = 4f): Float {
        val n = stats.size / 3; val lum = FloatArray(n); val o = FloatArray(3)
        fun median(ev: Float): Float {
            val g = 2f.pow(ev)
            for (i in 0 until n) {
                lut.apply(enc(stats[i * 3] * g), enc(stats[i * 3 + 1] * g), enc(stats[i * 3 + 2] * g), o)
                lum[i] = 0.2126f * o[0] + 0.7152f * o[1] + 0.0722f * o[2]
            }
            lum.sort(); return lum[n / 2]
        }
        var a = lo; var b = hi
        repeat(18) { val m = 0.5f * (a + b); if (median(m) < targetMedian) a = m else b = m }
        return 0.5f * (a + b)
    }

    /**
     * Full develop. [half]: 2x2 superpixels (for very large sensors), else full-resolution Malvar-He-Cutler demosaic.
     * Output ARGB, linear light encoded with the sRGB transfer function (no tone curve).
     */
    fun develop(inp: Input, ev: Float, half: Boolean = inp.w * inp.h > 20_000_000): Output {
        val t0 = System.currentTimeMillis()
        val pat = pattern(inp.cfa); val clip = clipLevel(inp); val g = 2f.pow(ev); val cc = inp.ccm
        val w = inp.w; val h = inp.h
        val encT = IntArray(ENC_N + 1) { (enc(it.toFloat() / ENC_N) * 255f + 0.5f).toInt() }
        fun pack(r: Float, gg: Float, b: Float): Int {
            val rr = min(r, clip); val g2 = min(gg, clip); val bb = min(b, clip)
            var R = (cc[0] * rr + cc[1] * g2 + cc[2] * bb) * g; var G = (cc[3] * rr + cc[4] * g2 + cc[5] * bb) * g; var B = (cc[6] * rr + cc[7] * g2 + cc[8] * bb) * g
            // Clipping each channel at 1 on its own turned bright saturated colours (lamp-lit red) pink/white: where the
            // brightest channel passes 1, scale all three together instead (hue kept, Lottes "max3"). The rest is unchanged.
            val mx = max(R, max(G, B))
            if (mx > 1f) { R /= mx; G /= mx; B /= mx }
            fun q(v: Float) = encT[(v.coerceIn(0f, 1f) * ENC_N).toInt()]
            return (0xFF shl 24) or (q(R) shl 16) or (q(G) shl 8) or q(B)
        }
        val m = mosaic(inp)
        if (half) {
            val ow = w / 2; val oh = h / 2; val out = IntArray(ow * oh)
            parallel(oh) { a, b ->
                val s = FloatArray(3); val n = IntArray(3)
                for (qy in a until b) for (qx in 0 until ow) {
                    s.fill(0f); n.fill(0)
                    for (p in 0 until 4) { val c = pat[p]; s[c] += m[(qy * 2 + (p shr 1)) * w + qx * 2 + (p and 1)]; n[c]++ }
                    out[qy * ow + qx] = pack(s[0] / max(1, n[0]), s[1] / max(1, n[1]), s[2] / max(1, n[2]))
                }
            }
            return Output(ow, oh, out, ev, System.currentTimeMillis() - t0)
        }
        val out = IntArray(w * h)
        parallel(h) { a, b ->
            for (y in a until b) for (x in 0 until w) {
                fun v(dx: Int, dy: Int): Float {
                    var xx = x + dx; var yy = y + dy
                    // mirror at the borders keeping the CFA phase
                    if (xx < 0) xx = -xx; if (yy < 0) yy = -yy
                    if (xx >= w) xx = 2 * (w - 1) - xx; if (yy >= h) yy = 2 * (h - 1) - yy
                    return m[yy * w + xx]
                }
                val p = ((y and 1) shl 1) or (x and 1); val c = pat[p]
                val c0 = v(0, 0)
                val cross = v(-1, 0) + v(1, 0) + v(0, -1) + v(0, 1)
                val far = v(-2, 0) + v(2, 0) + v(0, -2) + v(0, 2)
                var r: Float; var gg: Float; var bl: Float
                if (c == 1) {
                    // green site: which colour sits left/right?
                    val horiz = pat[((y and 1) shl 1) or ((x + 1) and 1)]
                    val hz = v(-1, 0) + v(1, 0); val vt = v(0, -1) + v(0, 1)
                    val diag = v(-1, -1) + v(1, -1) + v(-1, 1) + v(1, 1)
                    val hFar = v(-2, 0) + v(2, 0); val vFar = v(0, -2) + v(0, 2)
                    // MHC: colour in the row  = (5c - 1*diag - 1*hFar + 0.5*vFar + 4*hz) / 8 ; in the column: transposed
                    val inRow = (5f * c0 - diag - hFar + 0.5f * vFar + 4f * hz) / 8f
                    val inCol = (5f * c0 - diag - vFar + 0.5f * hFar + 4f * vt) / 8f
                    gg = c0
                    if (horiz == 0) { r = inRow; bl = inCol } else { bl = inRow; r = inCol }
                } else {
                    gg = (4f * c0 + 2f * cross - far) / 8f
                    val diag = v(-1, -1) + v(1, -1) + v(-1, 1) + v(1, 1)
                    val other = (6f * c0 + 2f * diag - 1.5f * far) / 8f
                    if (c == 0) { r = c0; bl = other } else { bl = c0; r = other }
                }
                out[y * w + x] = pack(max(0f, r), max(0f, gg), max(0f, bl))
            }
        }
        return Output(w, h, out, ev, System.currentTimeMillis() - t0)
    }

    companion object {
        private const val ENC_N = 16384
        fun enc(l: Float): Float { val v = l.coerceIn(0f, 1f); return if (v <= 0.0031308f) v * 12.92f else 1.055f * v.pow(1f / 2.4f) - 0.055f }
        fun dec(c: Float): Float = if (c <= 0.04045f) c / 12.92f else ((c + 0.055f) / 1.055f).pow(2.4f)
    }
}

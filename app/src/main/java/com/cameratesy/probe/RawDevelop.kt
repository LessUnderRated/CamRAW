package com.cameratesy.probe

import java.util.concurrent.Executors
import java.util.concurrent.Future
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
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
 *   black / white level -> lens shading gain map -> as-shot WB gains -> highlight reconstruction (clipped channels
 *   rebuilt from the unclipped ones) -> chroma denoise -> demosaic (Malvar-He-Cutler 2004) -> camera colour matrix
 *   (camera RGB -> linear sRGB, from the capture result) -> exposure gain -> hue-preserving shoulder -> sRGB encoding.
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
        /** A merged burst (RawMerge) is stored scaled up for precision; the DNG divides by this to the sensor's levels. */
        val dngDiv: Int = 1,
        /**
         * A burst merged by [GpuMerge] has all three colours measured at every pixel (R, G, B planes, same black /
         * white as [data], which then holds each site's own colour). The develop takes green and the colour
         * differences from these instead of interpolating them (except in clipped quads, rebuilt from the mosaic).
         */
        val rgb: Array<ShortArray>? = null,
        /** The same three planes still on the GPU ([Gpu.Photo]), where the GPU develop takes them; [rgb] is null then. */
        val merged: Merged? = null,
    ) {
        /** All three colours measured at every pixel? */
        val colours get() = rgb != null || merged != null
        /** This picture for work on the CPU: the merged planes copied out of the GPU if they are there. */
        fun onCpu(): Input = if (rgb != null || merged == null) this else Input(w, h, data, cfa, black, white, gains, ccm, shading, mapW, mapH, dngDiv, merged.planes())
        /** Without the planes on the GPU (given up once the picture is developed: ~100 MB). */
        fun mosaicOnly(): Input = if (merged == null) this else Input(w, h, data, cfa, black, white, gains, ccm, shading, mapW, mapH, dngDiv, rgb)
    }

    /** A merged burst's R, G, B planes kept outside this class (on the GPU). */
    interface Merged : AutoCloseable {
        /** A copy of the planes; null when they are gone. */
        fun planes(): Array<ShortArray>?
    }

    /** [argb]: the 8-bit develop (highlights through the shoulder). [f16] (hdr = true, a direct buffer - native memory,
     *  not the Java heap: 100 MB for a 12 MP frame ran an 8-frame HDR out of the app's 512 MB heap): the same picture as RGBA half
     *  floats, sRGB-encoded but NOT through the shoulder - the highlights above white kept (up to the picture's white
     *  point) for the editor and an Ultra HDR save; [whiteT] = the shoulder's white parameter, so the editor applies the
     *  identical shoulder for the SDR picture. */
    class Output(val w: Int, val h: Int, val argb: IntArray, val ev: Float, val ms: Long, val info: String = "",
                 val f16: java.nio.ByteBuffer? = null, val whiteT: Float = 1f,
                 /** already cropped to the zoom and turned upright (the GPU develop does it as it writes) */
                 val upright: Boolean = false)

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

    /** WB gain x lens shading gain per colour (0 R, 1 G, 2 B) on a grid of 8x8-pixel blocks (the shading map is a smooth ~17x13 grid). */
    private class Gains(val bw: Int, val bh: Int, val g: FloatArray)
    private fun gainGrid(inp: Input): Gains {
        val bw = (inp.w + 7) / 8; val bh = (inp.h + 7) / 8; val g = FloatArray(bw * bh * 3)
        parallel(bh) { a, b -> for (by in a until b) for (bx in 0 until bw) for (c in 0 until 3) g[(by * bw + bx) * 3 + c] = shadingAt(inp, c, bx * 8 + 4, by * 8 + 4) * gainOf(inp, c) }
        return Gains(bw, bh, g)
    }

    private fun scales(inp: Input) = FloatArray(4) { 1f / max(1f, inp.white - inp.black[it]) }

    /**
     * Normalised, shading-corrected, white-balanced mosaic. Values below the black level stay negative: clamping the
     * noise at zero here leaves a positive offset that the WB gains and the matrix turn into a magenta/blue cast
     * in the shadows. The clamp happens once, after the colour matrix.
     */
    private fun mosaic(inp: Input, gg: Gains): FloatArray {
        val pat = pattern(inp.cfa); val m = FloatArray(inp.w * inp.h); val scale = scales(inp)
        parallel(gg.bh) { a, b ->
            val blk = FloatArray(4)
            for (by in a until b) for (bx in 0 until gg.bw) {
                for (p in 0 until 4) blk[p] = gg.g[(by * gg.bw + bx) * 3 + pat[p]]
                for (y in by * 8 until min(inp.h, by * 8 + 8)) for (x in bx * 8 until min(inp.w, bx * 8 + 8)) {
                    val p = ((y and 1) shl 1) or (x and 1); val i = y * inp.w + x
                    m[i] = min(((inp.data[i].toInt() and 0xFFFF) - inp.black[p]) * scale[p], 1f) * blk[p]
                }
            }
        }
        return m
    }

    /** bin (fractional) of the frame-wide colour statistics for log(u1 / u2) */
    private fun gbin(t: Float) = ((t + 2f) * (GBINS / 4f)).coerceIn(0f, GBINS - 1f)

    /** How clipped a sample is, from its share of the sensor range: 0 below [CLIP_LO], 1 from [CLIP_HI]. */
    private fun clipW(f: Float): Float { val t = ((f - CLIP_LO) / (CLIP_HI - CLIP_LO)).coerceIn(0f, 1f); return t * t * (3f - 2f * t) }

    /**
     * Highlight reconstruction on the mosaic, per 2x2 quad.
     *
     * After white balance the three channels saturate at different levels (gain x shading), so a bright colour loses
     * its channels one at a time. Clamping all three at the lowest of those levels keeps highlights neutral but
     * throws away every channel that had not clipped yet: a lamp-lit red (R past the level, G and B far below) lost
     * most of its red and came out pink. Here unclipped samples are kept as measured, and a clipped channel is rebuilt
     * from the channels that did not clip:
     *  - colour ratios: for each channel, the ratio to the other two among nearby pixels that were *about to clip in
     *    that channel* (weighted by its sensor share ^8, per block of ~1/128 of the width, empty blocks filled from a
     *    few coarser levels). With nothing near: the same statistic over the whole frame for pixels whose two known
     *    channels have this pixel's ratio; with only one channel known: neutral.
     *    Things that clip red are the colour of the things that nearly clip red (propagating the colour of the
     *    unclipped surround into the clipped area, as in darktable's highlight reconstruction modes).
     *  - never below the cube-root mean of the unclipped channels (darktable "inpaint opposed": no magenta when
     *    green clips first), never below the measured value.
     *  - this holds while one channel is at the top of the range. As a second one gets there the pixel rolls off to
     *    neutral at its brightest level: a blown core is white, and the way there is smooth.
     */
    private fun highlights(inp: Input, m: FloatArray): Float {
        val pat = pattern(inp.cfa); val scale = scales(inp); val w = inp.w
        val qw = inp.w / 2; val qh = inp.h / 2
        val bq = (qw / 128).coerceIn(4, 32)
        val gw = (qw + bq - 1) / bq; val gh = (qh + bq - 1) / bq
        // per block, per channel c, per reference u (the other two, ascending): weight, weighted log(c / u)
        val fld = FloatArray(gw * gh * 12)
        // whole frame, per channel c, per bin of log(u1 / u2): weight, weighted log(c / u1)
        val glob = FloatArray(3 * GBINS * 2)
        val clipped = java.util.concurrent.atomic.AtomicInteger(); val bright = java.util.concurrent.atomic.AtomicInteger()
        // quad -> per colour: largest sensor share [f] and mean value [v]
        fun load(qx: Int, qy: Int, f: FloatArray, v: FloatArray) {
            f.fill(0f); v.fill(0f)
            val i0 = qy * 2 * w + qx * 2
            for (p in 0 until 4) {
                val i = i0 + (p and 1) + (p shr 1) * w; val c = pat[p]
                val fr = ((inp.data[i].toInt() and 0xFFFF) - inp.black[p]) * scale[p]
                if (fr > f[c]) f[c] = fr
                v[c] += if (c == 1) 0.5f * m[i] else m[i]
            }
        }
        parallel(gh) { a, b ->
            val f = FloatArray(3); val v = FloatArray(3); val l = FloatArray(3); var n = 0; var nb = 0; val gl = FloatArray(3 * GBINS * 2)
            for (gy in a until b) for (qy in gy * bq until min(qh, gy * bq + bq)) for (qx in 0 until qw) {
                load(qx, qy, f, v)
                val fm = max(f[0], max(f[1], f[2]))
                if (fm >= CLIP_LO) n++
                if (fm >= FADE_FIRST) nb++
                for (c in 0 until 3) l[c] = if (f[c] < CLIP_LO && v[c] > 1e-4f) ln(v[c]) else Float.NaN
                val o = (gy * gw + qx / bq) * 12
                for (c in 0 until 3) {
                    if (l[c].isNaN()) continue
                    val t = f[c] / CLIP_LO; val t2 = t * t; val t4 = t2 * t2; val wt = t4 * t4
                    if (wt < 1e-7f) continue
                    // a pair counts when both of its channels are unclipped: a white surface about to clip red has
                    // already clipped green, and still says what red / blue is there
                    val u1 = if (c == 0) 1 else 0; val u2 = if (c == 2) 1 else 2
                    if (!l[u1].isNaN()) { fld[o + c * 4] += wt; fld[o + c * 4 + 1] += wt * (l[c] - l[u1]) }
                    if (!l[u2].isNaN()) { fld[o + c * 4 + 2] += wt; fld[o + c * 4 + 3] += wt * (l[c] - l[u2]) }
                    if (!l[u1].isNaN() && !l[u2].isNaN()) {
                        val k = (c * GBINS + gbin(l[u1] - l[u2]).toInt()) * 2
                        gl[k] += wt; gl[k + 1] += wt * (l[c] - l[u1])
                    }
                }
            }
            clipped.addAndGet(n); bright.addAndGet(nb)
            synchronized(glob) { for (k in gl.indices) glob[k] += gl[k] }
        }
        if (bright.get() == 0) return 0f
        // push: pooled sums per coarser level, [FILL_LEVELS] of them: colour is carried over a short distance only,
        // so a blown white surface does not take the colour of a red one across the frame.
        val lv = ArrayList<FloatArray>(); val lw = ArrayList<Int>(); val lh = ArrayList<Int>()
        lv += fld; lw += gw; lh += gh
        while (lv.size <= FILL_LEVELS && (lw.last() > 1 || lh.last() > 1)) {
            val cw = lw.last(); val ch = lh.last(); val pw = (cw + 1) / 2; val ph = (ch + 1) / 2
            val src = lv.last(); val dst = FloatArray(pw * ph * 12)
            for (y in 0 until ch) for (x in 0 until cw) { val so = (y * cw + x) * 12; val d = ((y / 2) * pw + x / 2) * 12; for (k in 0 until 12) dst[d + k] += src[so + k] }
            lv += dst; lw += pw; lh += ph
        }
        // per cell and ratio: weight and weight x log ratio, after the pull (a parent's say drops 4x per level)
        var ew = FloatArray(lw.last() * lh.last() * 6); var es = FloatArray(ew.size)
        run { val t = lv.last(); for (i in ew.indices) { ew[i] = t[i * 2]; es[i] = t[i * 2 + 1] } }
        for (lev in lv.size - 2 downTo 0) {
            val cw = lw[lev]; val ch = lh[lev]; val pw = lw[lev + 1]; val ph = lh[lev + 1]; val src = lv[lev]
            val nw = FloatArray(cw * ch * 6); val ns = FloatArray(cw * ch * 6)
            for (y in 0 until ch) for (x in 0 until cw) {
                val px = ((x + 0.5f) / 2f - 0.5f).coerceIn(0f, pw - 1f); val py = ((y + 0.5f) / 2f - 0.5f).coerceIn(0f, ph - 1f)
                val x0 = px.toInt(); val y0 = py.toInt(); val x1 = min(pw - 1, x0 + 1); val y1 = min(ph - 1, y0 + 1); val fx = px - x0; val fy = py - y0
                val so = (y * cw + x) * 12; val eo = (y * cw + x) * 6
                for (k in 0 until 6) {
                    fun bil(t: FloatArray) = (t[(y0 * pw + x0) * 6 + k] * (1 - fx) + t[(y0 * pw + x1) * 6 + k] * fx) * (1 - fy) +
                        (t[(y1 * pw + x0) * 6 + k] * (1 - fx) + t[(y1 * pw + x1) * 6 + k] * fx) * fy
                    nw[eo + k] = src[so + k * 2] + 0.25f * bil(ew); ns[eo + k] = src[so + k * 2 + 1] + 0.25f * bil(es)
                }
            }
            ew = nw; es = ns
        }
        val fw = ew; val fs = es
        fun share(i: Int, p: Int) = ((inp.data[i].toInt() and 0xFFFF) - inp.black[p]) * scale[p]
        parallel(qh) { a, b ->
            val ws = FloatArray(4); val vs = FloatArray(4); val nv = FloatArray(4)          // per sample: clippedness, value, new value
            val v = FloatArray(3); val rs = FloatArray(3); val kc = FloatArray(3); val sh = FloatArray(3); val est = FloatArray(3); val rho = FloatArray(6)
            for (qy in a until b) for (qx in 0 until qw) {
                val i0 = qy * 2 * w + qx * 2
                var any = false
                for (p in 0 until 4) { val f = share(i0 + (p and 1) + (p shr 1) * w, p); ws[p] = clipW(f); if (f >= FADE_FIRST) any = true }
                if (!any) continue
                // each colour as a reference: its samples weighted by how unclipped they are; kc = its best sample's clippedness
                v.fill(0f); rs.fill(0f); kc.fill(1f)
                for (p in 0 until 4) {
                    val c = pat[p]; vs[p] = m[i0 + (p and 1) + (p shr 1) * w]; val r = 1f - ws[p] + 1e-3f
                    v[c] += r * vs[p]; rs[c] += r; kc[c] = min(kc[c], ws[p])
                }
                for (c in 0 until 3) v[c] /= rs[c]
                val gx = ((qx + 0.5f) / bq - 0.5f).coerceIn(0f, gw - 1f); val gy = ((qy + 0.5f) / bq - 0.5f).coerceIn(0f, gh - 1f)
                val x0 = gx.toInt(); val y0 = gy.toInt()
                val x1 = min(gw - 1, x0 + 1); val y1 = min(gh - 1, y0 + 1); val fx = gx - x0; val fy = gy - y0
                for (c in 0 until 3) {
                    est[c] = 0f
                    val u1 = if (c == 0) 1 else 0; val u2 = if (c == 2) 1 else 2
                    val r1 = 1f - kc[u1] + 1e-3f; val r2 = 1f - kc[u2] + 1e-3f
                    val a1 = max(v[u1], 1e-5f); val a2 = max(v[u2], 1e-5f)
                    // Nothing near to go by: what the frame's pixels of this colour (same u1 / u2) look like just
                    // before they clip.
                    var p1 = 0f; var p2 = 0f; var pc = 0f
                    if (kc[u1] < 1f && kc[u2] < 1f) {
                        val t = ln(a1 / a2); val gb = gbin(t) - 0.5f
                        val b0 = gb.toInt().coerceIn(0, GBINS - 1); val b1 = min(GBINS - 1, b0 + 1); val bf = (gb - b0).coerceIn(0f, 1f)
                        val wg = glob[(c * GBINS + b0) * 2] * (1 - bf) + glob[(c * GBINS + b1) * 2] * bf
                        val sg = glob[(c * GBINS + b0) * 2 + 1] * (1 - bf) + glob[(c * GBINS + b1) * 2 + 1] * bf
                        if (wg > 0f) { p1 = sg / wg; p2 = p1 + t; pc = (1f - kc[u1]) * (1f - kc[u2]) * wg / (wg + GLOBAL_MIN) }
                    }
                    for (j in 0 until 2) {
                        val k = c * 2 + j
                        fun bil(t: FloatArray) = (t[(y0 * gw + x0) * 6 + k] * (1 - fx) + t[(y0 * gw + x1) * 6 + k] * fx) * (1 - fy) +
                            (t[(y1 * gw + x0) * 6 + k] * (1 - fx) + t[(y1 * gw + x1) * 6 + k] * fx) * fy
                        rho[k] = (bil(fs) + FILL * pc * (if (j == 0) p1 else p2)) / (bil(fw) + FILL)
                    }
                    val fromRatio = exp((r1 * (ln(a1) + rho[c * 2]) + r2 * (ln(a2) + rho[c * 2 + 1])) / (r1 + r2))
                    val cr = (r1 * Math.cbrt(a1.toDouble()).toFloat() + r2 * Math.cbrt(a2.toDouble()).toFloat()) / (r1 + r2)
                    est[c] = max(fromRatio, cr * cr * cr)
                }
                var top = 0f
                for (p in 0 until 4) { nv[p] = vs[p] + ws[p] * max(0f, est[pat[p]] - vs[p]); top = max(top, nv[p]) }
                // One channel at the top of the sensor range and the others far from it: a saturated colour, kept. With
                // two channels up there the colour cannot be told once they clip (two estimates from one channel
                // disagree and band), so it rolls off to neutral at the brightest level, the way a highlight blows
                // out - starting below the clip level, or a sky would turn white along a hard line.
                // (shares averaged over the 3x3 quads around: per quad, sensor noise would dither the roll-off)
                sh.fill(0f)
                for (dy in -1..1) for (dx in -1..1) {
                    val j0 = (qy + dy).coerceIn(0, qh - 1) * 2 * w + (qx + dx).coerceIn(0, qw - 1) * 2
                    for (p in 0 until 4) sh[pat[p]] += min(share(j0 + (p and 1) + (p shr 1) * w, p), 1f) * (if (pat[p] == 1) 0.5f / 9f else 1f / 9f)
                }
                val first = max(sh[0], max(sh[1], sh[2])); val second = sh[0] + sh[1] + sh[2] - first - min(sh[0], min(sh[1], sh[2]))
                val t1 = ((first - FADE_FIRST) / (CLIP_HI - FADE_FIRST)).coerceIn(0f, 1f); val t2 = ((second - FADE_SECOND) / (CLIP_HI - FADE_SECOND)).coerceIn(0f, 1f)
                val fade = t1 * t1 * (3f - 2f * t1) * t2 * t2 * (3f - 2f * t2)
                for (p in 0 until 4) {
                    val o = nv[p] + fade * (top - nv[p])
                    if (o != vs[p]) m[i0 + (p and 1) + (p shr 1) * w] = o
                }
            }
        }
        // Rim of a blown area: a clipped sample whose quad-mates lie outside it had nothing to be rebuilt from and is
        // still at its own clip level (different per channel = a coloured outline). It belongs to the blown area: lift
        // it to the clipped same-colour neighbours.
        val fixes = java.util.Collections.synchronizedList(ArrayList<Pair<IntArray, FloatArray>>())
        parallel(qh) { a, b ->
            var idx = IntArray(256); var value = FloatArray(256); var n = 0
            for (qy in max(1, a) until min(qh - 1, b)) for (qx in 1 until qw - 1) for (p in 0 until 4) {
                val i = qy * 2 * w + qx * 2 + (p and 1) + (p shr 1) * w
                if (share(i, p) < CLIP_HI) continue
                var mx = 0f
                for (dy in -2..2 step 2) for (dx in -2..2 step 2) { val j = i + dy * w + dx; if (j != i && share(j, p) >= CLIP_HI && m[j] > mx) mx = m[j] }
                if (mx * 0.8f > m[i]) { if (n == idx.size) { idx = idx.copyOf(n * 2); value = value.copyOf(n * 2) }; idx[n] = i; value[n++] = mx }
            }
            if (n > 0) fixes += idx.copyOf(n) to value.copyOf(n)
        }
        for ((idx, value) in fixes) for (k in idx.indices) m[idx[k]] = value[k]
        return clipped.get().toFloat() / (qw * qh)
    }

    /**
     * Sensor noise from the frame itself: the two greens of a quad see the same light, so their difference is noise.
     * Robust spread (median) per brightness bin, then variance = a * level + b (shot + read noise) in sensor-range units.
     */
    fun noiseModel(inp: Input): FloatArray {
        val pat = pattern(inp.cfa); val scale = scales(inp)
        val p1 = pat.indexOf(1); val p2 = pat.lastIndexOf(1)
        val bins = Array(NOISE_BINS) { FloatArray(4096) }; val cnt = IntArray(NOISE_BINS); val sum = DoubleArray(NOISE_BINS)
        val qw = inp.w / 2; val qh = inp.h / 2; val step = max(1, kotlin.math.sqrt(qw * qh / 400_000.0).toInt())
        var qy = step / 2
        while (qy < qh) {
            var qx = (qy / step * 7) % step
            while (qx < qw) {
                val i0 = qy * 2 * inp.w + qx * 2
                val a = ((inp.data[i0 + (p1 and 1) + (p1 shr 1) * inp.w].toInt() and 0xFFFF) - inp.black[p1]) * scale[p1]
                val b = ((inp.data[i0 + (p2 and 1) + (p2 shr 1) * inp.w].toInt() and 0xFFFF) - inp.black[p2]) * scale[p2]
                if (a < CLIP_LO && b < CLIP_LO) {
                    val x = 0.5f * (a + b); val k = (kotlin.math.sqrt(max(x, 0f)) * NOISE_BINS).toInt().coerceIn(0, NOISE_BINS - 1)
                    if (cnt[k] == bins[k].size) bins[k] = bins[k].copyOf(cnt[k] * 2)
                    bins[k][cnt[k]++] = abs(a - b); sum[k] += x
                }
                qx += step
            }
            qy += step
        }
        var sw = 0.0; var sx = 0.0; var sy = 0.0; var sxx = 0.0; var sxy = 0.0
        for (k in 0 until NOISE_BINS) {
            if (cnt[k] < 300) continue
            val d = bins[k].copyOf(cnt[k]); d.sort()
            val sd = 1.4826f * d[cnt[k] / 2] / 1.41421f; val v = (sd * sd).toDouble(); val x = sum[k] / cnt[k]
            val wt = cnt[k].toDouble() / max(v * v, 1e-16)            // relative error
            sw += wt; sx += wt * x; sy += wt * v; sxx += wt * x * x; sxy += wt * x * v
        }
        val floor = (0.3f * scale[p1]).let { it * it }                 // quantisation
        if (sw <= 0.0) return floatArrayOf(0f, floor)
        val den = sw * sxx - sx * sx
        var a = if (den > 1e-30) ((sw * sxy - sx * sy) / den) else 0.0
        var b = (sy - a * sx) / sw
        if (a < 0) { a = 0.0; b = sy / sw }
        if (b < 0) { b = 0.0; a = if (sxx > 0) sxy / sxx else 0.0 }
        return floatArrayOf(a.toFloat(), max(b.toFloat(), floor))
    }

    /**
     * Demosaic, part 1, with chroma denoise. Green is interpolated at the red and blue sites (edge-directed) and [m]
     * becomes the full-resolution green plane. Returned: the colour differences R-G and B-G, one per quad, at the
     * red / blue sample positions; part 2 interpolates those.
     *
     * Under warm light the blue gain (~3x) and the colour matrix (blue row ~2.5 / -1.3) multiply the sensor noise several
     * times in colour, far more than in brightness: blotchy colour noise the phone's own JPEG does not have. The
     * colour differences are smoothed with an edge-avoiding a-trous filter (Dammertz et al. 2010, [LEVELS] levels of a
     * 3x3 B-spline): neighbours count only if their green and both colour differences agree within the measured
     * noise ([noiseModel]), so real colour edges stay. Green - and with it brightness detail and grain - is left alone;
     * all of this happens before any clamp at black.
     */
    /**
     * [ce]: floor of the colour ratios. The colour differences are carried as ratios to green, (R - G) / (G + ce): a
     * thin dark line next to a bright coloured area takes the area's hue at its own (low) brightness, where a plain
     * difference would paint the area's full colour difference onto it (Ratio Corrected Demosaicing's point).
     */
    private fun chroma(inp: Input, m: FloatArray, gg: Gains, noise: FloatArray, strength: Float, ce: Float): Array<FloatArray> {
        val pat = pattern(inp.cfa); val w = inp.w; val h = inp.h; val qw = w / 2; val qh = h / 2; val n = qw * qh
        val pr = pat.indexOf(0); val pb = pat.indexOf(2); val p1 = pat.indexOf(1); val p2 = pat.lastIndexOf(1)
        fun off(p: Int) = (p and 1) + (p shr 1) * w
        val g = FloatArray(n); var cr = FloatArray(n); var cb = FloatArray(n)
        fun at(x: Int, y: Int): Float {      // mirror at the borders keeping the CFA phase
            var xx = x; var yy = y
            if (xx < 0) xx = -xx; if (yy < 0) yy = -yy
            if (xx >= w) xx = 2 * (w - 1) - xx; if (yy >= h) yy = 2 * (h - 1) - yy
            return m[yy * w + xx]
        }
        val na = noise[0]; val nb = noise[1]
        // Green at a red / blue site, edge-directed (Hamilton & Adams 1997 estimates along the row and the column).
        // Which direction: decided from the row / column variation here AND in the two neighbouring rows / columns,
        // then the more decided of this site and its four diagonal neighbours wins (the neighbourhood refinement of
        // RCD / PPG-style demosaics). A per-pixel decision flips along thin lines and leaves dashes and zippers.
        // Within the noise both directions count the same (no maze pattern in flat noisy areas).
        val dirR = FloatArray(n); val dirB = FloatArray(n)
        fun stat(x: Int, y: Int, gn: Float): Float {
            val c0 = at(x, y)
            val v = abs(at(x, y - 1) - at(x, y + 1)) + abs(2f * c0 - at(x, y - 2) - at(x, y + 2)) +
                0.5f * (abs(at(x - 1, y - 1) - at(x - 1, y + 1)) + abs(at(x + 1, y - 1) - at(x + 1, y + 1)))
            val hh = abs(at(x - 1, y) - at(x + 1, y)) + abs(2f * c0 - at(x - 2, y) - at(x + 2, y)) +
                0.5f * (abs(at(x - 1, y - 1) - at(x + 1, y - 1)) + abs(at(x - 1, y + 1) - at(x + 1, y + 1)))
            val eps = 16f * gn * gn * (na * max(c0 / gn, 0f) + nb) + 1e-12f
            return (v * v + eps) / (v * v + hh * hh + 2f * eps)      // share of vertical variation: 1 -> interpolate along the row
        }
        parallel(qh) { a, b ->
            for (qy in a until b) for (qx in 0 until qw) {
                val q = qy * qw + qx
                val gn = gg.g[(min(gg.bh - 1, qy / 4) * gg.bw + min(gg.bw - 1, qx / 4)) * 3 + 1]
                dirR[q] = stat(qx * 2 + (pr and 1), qy * 2 + (pr shr 1), gn)
                dirB[q] = stat(qx * 2 + (pb and 1), qy * 2 + (pb shr 1), gn)
            }
        }
        /** direction share at a red / blue site (x, y), kept inside the frame on the same CFA phase */
        fun dirAt(x: Int, y: Int): Float {
            val xx = if (x < 0) x + 2 else if (x >= w) x - 2 else x; val yy = if (y < 0) y + 2 else if (y >= h) y - 2 else y
            val q = min(qh - 1, yy / 2) * qw + min(qw - 1, xx / 2)
            return if (pat[(yy and 1) * 2 + (xx and 1)] == 0) dirR[q] else dirB[q]
        }
        fun greenAt(x: Int, y: Int, gn: Float): Float {
            val c0 = m[y * w + x]
            val a = at(x - 1, y); val b = at(x + 1, y); val c = at(x, y - 1); val d = at(x, y + 1)
            val lh = 2f * c0 - at(x - 2, y) - at(x + 2, y); val lv = 2f * c0 - at(x, y - 2) - at(x, y + 2)
            val dc = dirAt(x, y)
            val dn = 0.25f * (dirAt(x - 1, y - 1) + dirAt(x + 1, y - 1) + dirAt(x - 1, y + 1) + dirAt(x + 1, y + 1))
            val dd = if (abs(0.5f - dc) < abs(0.5f - dn)) dn else dc
            var v = dd * (0.5f * (a + b) + 0.25f * lh) + (1f - dd) * (0.5f * (c + d) + 0.25f * lv)
            // next to a (rebuilt) highlight the second difference overshoots by whole stops: stay between the neighbours there
            if (c0 > HL || a + b + c + d > 4f * HL) v = v.coerceIn(min(min(a, b), min(c, d)), max(max(a, b), max(c, d)))
            return v
        }
        parallel(qh) { a, b ->
            for (qy in a until b) for (qx in 0 until qw) {
                val i0 = qy * 2 * w + qx * 2; val q = qy * qw + qx
                val gn = gg.g[(min(gg.bh - 1, qy / 4) * gg.bw + min(gg.bw - 1, qx / 4)) * 3 + 1]
                g[q] = 0.5f * (m[i0 + off(p1)] + m[i0 + off(p2)])
                cr[q] = m[i0 + off(pr)] - greenAt(qx * 2 + (pr and 1), qy * 2 + (pr shr 1), gn)
                cb[q] = m[i0 + off(pb)] - greenAt(qx * 2 + (pb and 1), qy * 2 + (pb shr 1), gn)
            }
        }
        parallel(qh) { a, b ->
            for (qy in a until b) for (qx in 0 until qw) { val i0 = qy * 2 * w + qx * 2; val q = qy * qw + qx; m[i0 + off(pr)] -= cr[q]; m[i0 + off(pb)] -= cb[q] }
        }
        // merged burst: real green at every pixel and measured colour differences, up to where the highlight
        // reconstruction starts to act (FADE_FIRST); from there blended over to the reconstructed mosaic, which has
        // taken over where a sample is near clipping (CLIP_LO) - a hard switch there showed the roll-off as an edge
        inp.onCpu().rgb?.let { pl ->
            val scale = scales(inp)
            val bk = FloatArray(3) { c -> inp.black[pat.indexOf(c)] }; val sc = FloatArray(3) { c -> scale[pat.indexOf(c)] }
            parallel(qh) { a, b ->
                for (qy in a until b) for (qx in 0 until qw) {
                    val i0 = qy * 2 * w + qx * 2
                    var top = 0f
                    for (p in 0 until 4) top = max(top, ((inp.data[i0 + off(p)].toInt() and 0xFFFF) - inp.black[p]) * scale[p])
                    val mw = mergedWeight(top)
                    if (mw <= 0f) continue
                    val go = (min(gg.bh - 1, qy / 4) * gg.bw + min(gg.bw - 1, qx / 4)) * 3
                    val gR = gg.g[go]; val gG = gg.g[go + 1]; val gB = gg.g[go + 2]
                    var sg = 0f; var sr = 0f; var sb = 0f
                    for (p in 0 until 4) {
                        val i = i0 + off(p)
                        val gv = min(((pl[1][i].toInt() and 0xFFFF) - bk[1]) * sc[1], 1f) * gG
                        val rv = min(((pl[0][i].toInt() and 0xFFFF) - bk[0]) * sc[0], 1f) * gR
                        val bv = min(((pl[2][i].toInt() and 0xFFFF) - bk[2]) * sc[2], 1f) * gB
                        m[i] += mw * (gv - m[i]); sg += gv; sr += rv - gv; sb += bv - gv
                    }
                    val q = qy * qw + qx
                    g[q] += mw * (0.25f * sg - g[q]); cr[q] += mw * (0.25f * sr - cr[q]); cb[q] += mw * (0.25f * sb - cb[q])
                }
            }
        }
        // false colour: a lone pixel whose colour difference disagrees with all its neighbours (a demosaic error on a thin
        // line, a hot pixel) is replaced by the 3x3 median of the colour differences (dcraw / darktable "color smoothing");
        // the edge-preserving denoise below would keep it as an edge.
        // differences -> ratios to the green at the same site (m holds green everywhere by now)
        parallel(qh) { a, b ->
            for (qy in a until b) for (qx in 0 until qw) {
                val q = qy * qw + qx; val i0 = qy * 2 * w + qx * 2
                cr[q] /= max(m[i0 + off(pr)], 0f) + ce; cb[q] /= max(m[i0 + off(pb)], 0f) + ce
            }
        }
        cr = median3(cr, qw, qh); cb = median3(cb, qw, qh)
        if (strength <= 0f) return arrayOf(cr, cb)
        var cr2 = FloatArray(n); var cb2 = FloatArray(n)
        val ky = 1f / (KY * KY); val kc0 = 1f / (KC * KC * strength * strength)
        for (level in 0 until LEVELS) {
            val s = 1 shl level; val kc = kc0 * (1 shl level)      // the colour tolerance tightens as the noise goes
            val src1 = cr; val src2 = cb; val dst1 = cr2; val dst2 = cb2
            parallel(qh) { a, b ->
                val tg = FloatArray(9); val t1 = FloatArray(9); val t2 = FloatArray(9)
                for (qy in a until b) {
                    val gRow = min(gg.bh - 1, qy / 4) * gg.bw
                    for (qx in 0 until qw) {
                        val q = qy * qw + qx; val g0 = g[q]; val c0 = src1[q]; val d0 = src2[q]
                        var k = 0; var m1 = 0f; var m2 = 0f
                        for (dy in -1..1) {
                            val yy = (qy + dy * s).coerceIn(0, qh - 1) * qw
                            for (dx in -1..1) {
                                val j = yy + (qx + dx * s).coerceIn(0, qw - 1)
                                tg[k] = g[j]; t1[k] = src1[j]; t2[k] = src2[j]
                                val kw = KERNEL[k]; m1 += kw * t1[k]; m2 += kw * t2[k]; k++
                            }
                        }
                        val go = (gRow + min(gg.bw - 1, qx / 4)) * 3
                        val gr = gg.g[go]; val gn = gg.g[go + 1]; val gb = gg.g[go + 2]
                        // noise of one green sample, and of the differences (0.34: what the interpolated green adds).
                        // The red / blue level comes from the neighbourhood mean: taken from the pixel itself, pixels
                        // that noise made brighter would get a wider tolerance than the darker ones, and the mean drifts.
                        val vg = gn * gn * (na * max(g0 / gn, 0f) + nb)
                        val vr = 0.53f * gr * gr * (na * max((g0 + m1) / gr, 0f) + nb) + 0.34f * vg
                        val vb = 0.53f * gb * gb * (na * max((g0 + m2) / gb, 0f) + nb) + 0.34f * vg
                        val gs = (max(g0, 0f) + ce) * (max(g0, 0f) + ce)      // ratios: variance / green^2
                        val ig = ky / (0.5f * vg); val ir = kc * gs / vr; val ib = kc * gs / vb
                        var sw = 0f; var s1 = 0f; var s2 = 0f
                        for (j in 0 until 9) {
                            val dg = tg[j] - g0; val xg = dg * dg * ig
                            val tgo = 1f - 0.25f * xg
                            if (tgo <= 0f) continue
                            val d1 = t1[j] - c0; val d2 = t2[j] - d0
                            val t = tgo - 0.25f * (d1 * d1 * ir + d2 * d2 * ib)
                            if (t <= 0f) continue
                            val b2 = t * t; val wt = b2 * b2 * KERNEL[j]
                            sw += wt; s1 += wt * t1[j]; s2 += wt * t2[j]
                        }
                        dst1[q] = s1 / sw; dst2[q] = s2 / sw
                    }
                }
            }
            cr = dst1; cb = dst2; cr2 = src1; cb2 = src2
        }
        return arrayOf(cr, cb)
    }

    /** 3x3 median per quad (edges repeated). */
    private fun median3(src: FloatArray, qw: Int, qh: Int): FloatArray {
        val out = FloatArray(src.size)
        parallel(qh) { a, b ->
            val t = FloatArray(9)
            for (y in a until b) for (x in 0 until qw) {
                var k = 0
                for (j in -1..1) { val r = (y + j).coerceIn(0, qh - 1) * qw; for (i in -1..1) t[k++] = src[r + (x + i).coerceIn(0, qw - 1)] }
                t.sort(); out[y * qw + x] = t[4]
            }
        }
        return out
    }

    /**
     * Small linear-sRGB sample of the picture (2x2 superpixels every [step] quads), before the exposure gain: for the
     * exposure solve and the white point. [crop] > 1: only the centre 1/crop of the frame - the part a zoomed picture
     * keeps (the phone's JPEG, which sets the exposure target, shows only that part). A quad with a saturated sample
     * counts as neutral at its brightest channel, as the develop renders it. Returns interleaved rgb.
     */
    fun stats(inp: Input, crop: Float = 1f, step: Int = 8): FloatArray {
        val pat = pattern(inp.cfa); val scale = scales(inp)
        val qw = inp.w / 2; val qh = inp.h / 2
        val cw = (qw / max(1f, crop)).toInt().coerceIn(1, qw); val ch = (qh / max(1f, crop)).toInt().coerceIn(1, qh)
        val x0 = (qw - cw) / 2; val y0 = (qh - ch) / 2
        val st = min(step, max(1, min(cw, ch) / 96))
        val out = FloatArray(((cw + st) / st) * ((ch + st) / st) * 3); var n = 0
        val rgb = FloatArray(3); val cnt = IntArray(3)
        var qy = y0 + st / 2
        while (qy < y0 + ch) {
            var qx = x0 + st / 2
            while (qx < x0 + cw) {
                rgb.fill(0f); cnt.fill(0); var clipped = false
                for (p in 0 until 4) {
                    val x = qx * 2 + (p and 1); val y = qy * 2 + (p shr 1); val c = pat[p]
                    val v = ((inp.data[y * inp.w + x].toInt() and 0xFFFF) - inp.black[p]) * scale[p]
                    if (v >= CLIP_HI) clipped = true
                    rgb[c] += min(v, 1f) * shadingAt(inp, c, x, y) * gainOf(inp, c); cnt[c]++
                }
                for (c in 0 until 3) rgb[c] /= max(1, cnt[c])
                if (clipped) { val top = max(rgb[0], max(rgb[1], rgb[2])); rgb.fill(top) }
                val cc = inp.ccm
                out[n++] = max(0f, cc[0] * rgb[0] + cc[1] * rgb[1] + cc[2] * rgb[2])
                out[n++] = max(0f, cc[3] * rgb[0] + cc[4] * rgb[1] + cc[5] * rgb[2])
                out[n++] = max(0f, cc[6] * rgb[0] + cc[7] * rgb[1] + cc[8] * rgb[2])
                qx += st
            }
            qy += st
        }
        return out.copyOf(n)
    }

    /**
     * Scene-linear luma of a spot of the frame, before the exposure gain (the units of [stats]): the median over the
     * quads within [r] (share of the frame's long side) of ([u], [v]) (0..1 in the whole sensor frame). For exposing a
     * develop so that spot lands at a chosen brightness (the editor's TAP metering exposes for 0.18 / this).
     */
    fun spotLuma(inp: Input, u: Float, v: Float, r: Float): Float {
        val pat = pattern(inp.cfa); val scale = scales(inp)
        val qw = inp.w / 2; val qh = inp.h / 2
        val cx = (u * qw).toInt().coerceIn(0, qw - 1); val cy = (v * qh).toInt().coerceIn(0, qh - 1)
        val rq = max(2, (r * max(qw, qh)).toInt()); val st = max(1, rq / 12)
        val ys = ArrayList<Float>(); val rgb = FloatArray(3); val cnt = IntArray(3); val cc = inp.ccm
        var qy = cy - rq
        while (qy <= cy + rq) {
            var qx = cx - rq
            while (qx <= cx + rq) {
                if (qx in 0 until qw && qy in 0 until qh && (qx - cx) * (qx - cx) + (qy - cy) * (qy - cy) <= rq * rq) {
                    rgb.fill(0f); cnt.fill(0); var clipped = false
                    for (p in 0 until 4) {
                        val x = qx * 2 + (p and 1); val y = qy * 2 + (p shr 1); val c = pat[p]
                        val vv = ((inp.data[y * inp.w + x].toInt() and 0xFFFF) - inp.black[p]) * scale[p]
                        if (vv >= CLIP_HI) clipped = true
                        rgb[c] += min(vv, 1f) * shadingAt(inp, c, x, y) * gainOf(inp, c); cnt[c]++
                    }
                    for (c in 0 until 3) rgb[c] /= max(1, cnt[c])
                    if (clipped) { val top = max(rgb[0], max(rgb[1], rgb[2])); rgb.fill(top) }
                    val lr = max(0f, cc[0] * rgb[0] + cc[1] * rgb[1] + cc[2] * rgb[2])
                    val lg = max(0f, cc[3] * rgb[0] + cc[4] * rgb[1] + cc[5] * rgb[2])
                    val lb = max(0f, cc[6] * rgb[0] + cc[7] * rgb[1] + cc[8] * rgb[2])
                    ys += 0.2126f * lr + 0.7152f * lg + 0.0722f * lb
                }
                qx += st
            }
            qy += st
        }
        if (ys.isEmpty()) return Float.NaN
        ys.sort(); return ys[ys.size / 2]
    }

    /**
     * Share of the quads in the centre 1/[crop] of the frame with a saturated sample: [0] any colour, [1] two or more
     * colours (far over: the colour there cannot be rebuilt), [2..4] red / green / blue.
     */
    fun clipped(inp: Input, crop: Float = 1f): FloatArray {
        val pat = pattern(inp.cfa)
        val qw = inp.w / 2; val qh = inp.h / 2
        val cw = (qw / max(1f, crop)).toInt().coerceIn(1, qw); val ch = (qh / max(1f, crop)).toInt().coerceIn(1, qh)
        val x0 = (qw - cw) / 2; val y0 = (qh - ch) / 2
        val lim = IntArray(4) { (inp.black[it] + CLIP_HI * (inp.white - inp.black[it])).toInt() }
        val n = IntArray(5)
        for (qy in y0 until y0 + ch) for (qx in x0 until x0 + cw) {
            var m = 0
            for (p in 0 until 4) if ((inp.data[(qy * 2 + (p shr 1)) * inp.w + qx * 2 + (p and 1)].toInt() and 0xFFFF) >= lim[p]) m = m or (1 shl pat[p])
            if (m != 0) { n[0]++; if (m and (m - 1) != 0) n[1]++; for (c in 0 until 3) if (m and (1 shl c) != 0) n[2 + c]++ }
        }
        return FloatArray(5) { n[it] / (cw * ch).toFloat() }
    }

    /**
     * Level (linear, after the exposure gain [ev]) the output shoulder maps to white: the [pct] quantile of the
     * brightest channel over [stats] - the brightest part of the picture that is more than a few specular points.
     * 1 when the picture fits the output range anyway.
     */
    fun whitePoint(stats: FloatArray, ev: Float, pct: Float = 0.995f, maxWhite: Float = WHITE_MAX): Float {
        val n = stats.size / 3; if (n == 0) return 1f
        val mx = FloatArray(n) { max(stats[it * 3], max(stats[it * 3 + 1], stats[it * 3 + 2])) }
        mx.sort()
        return (mx[((n - 1) * pct).toInt()] * 2f.pow(ev)).coerceIn(1f, maxWhite)
    }

    /**
     * Exposure (EV) so the median luma after [lut] (applied to the sRGB-encoded linear image) equals [targetMedian]
     * (median luma of the phone's JPEG, sRGB-encoded 0..1). Bisection: the LUT output rises with exposure.
     */
    fun solveExposure(stats: FloatArray, lut: CpuLut, targetMedian: Float, lo: Float = -3f, hi: Float = 6f): Float {
        // 18 medians through the film LUT: every k-th sample, ~12,000 of them, places the median as well as all 48,000
        val k = max(1, stats.size / 3 / 12_000); val n = stats.size / 3 / k; val lum = FloatArray(n); val o = FloatArray(3)
        fun median(ev: Float): Float {
            val g = 2f.pow(ev)
            for (i in 0 until n) {
                val j = i * k * 3
                lut.apply(enc(stats[j] * g), enc(stats[j + 1] * g), enc(stats[j + 2] * g), o)
                lum[i] = 0.2126f * o[0] + 0.7152f * o[1] + 0.0722f * o[2]
            }
            lum.sort(); return lum[n / 2]
        }
        var a = lo; var b = hi
        repeat(18) { val m = 0.5f * (a + b); if (median(m) < targetMedian) a = m else b = m }
        return 0.5f * (a + b)
    }

    /**
     * Colour of the brightest saturated reds in the picture (centre 1/[crop]): linear sRGB after WB and the colour
     * matrix, before exposure, as G/R and B/R (the lower, the more saturated), plus the dark squares' level next to
     * them is not known here - only the picture's 5th-percentile grey. For the log: tells whether a pale red comes from
     * the sensor data or from later steps.
     */
    fun colourProbe(inp: Input, crop: Float = 1f): String {
        val st = stats(inp, crop, 6)          // a log line: every 6th quad is plenty (every 2nd took ~0.5 s)
        val n = st.size / 3
        val reds = (0 until n).filter { val r = st[it * 3]; r > 1e-4f && r > 1.8f * max(st[it * 3 + 1], st[it * 3 + 2]) }.sortedByDescending { st[it * 3] }
        val grey = FloatArray(n) { max(st[it * 3], max(st[it * 3 + 1], st[it * 3 + 2])) }.also { it.sort() }
        if (reds.size < 20) return String.format(java.util.Locale.US, "no saturated red (%d samples) · dark 5%% %.4f · median %.4f", reds.size, grey[n / 20], grey[n / 2])
        val top = reds.take(max(20, reds.size / 20))
        val gr = top.map { st[it * 3 + 1] / st[it * 3] }.sorted(); val br = top.map { st[it * 3 + 2] / st[it * 3] }.sorted()
        return String.format(java.util.Locale.US, "brightest reds (%d of %d samples): R %.4f G/R %.3f B/R %.3f · all reds G/R %.3f · picture dark 5%% %.4f median %.4f",
            top.size, n, st[top[top.size / 2] * 3], gr[gr.size / 2], br[br.size / 2],
            reds.map { st[it * 3 + 1] / st[it * 3] }.sorted()[reds.size / 2], grey[n / 20], grey[n / 2])
    }

    /** [inp] with its colour matrix replaced by [m] x the camera's (m acts on linear sRGB). */
    fun withMatrix(inp: Input, m: FloatArray): Input {
        val c = inp.ccm; val o = FloatArray(9)
        for (r in 0 until 3) for (k in 0 until 3) o[r * 3 + k] = m[r * 3] * c[k] + m[r * 3 + 1] * c[3 + k] + m[r * 3 + 2] * c[6 + k]
        return Input(inp.w, inp.h, inp.data, inp.cfa, inp.black, inp.white, inp.gains, o, inp.shading, inp.mapW, inp.mapH, inp.dngDiv, inp.rgb, inp.merged)
    }

    class ColourMatch(val m: FloatArray, val info: String)

    /**
     * Colour of the phone's own JPEG of the same frame, fitted as a 3x3 matrix on top of the camera's colour matrix.
     * The capture result's COLOR_CORRECTION_TRANSFORM is only the first colour step of the phone's processing: its
     * JPEG then saturates colours further (a lamp-lit red: G/R 0.25 after the matrix, ~0.05 in the phone's JPEG),
     * so the RAW develop came out washed out next to the phone's picture.
     * Both images are cut into GX x GY blocks over the picture (centre 1/[crop] of the sensor; the JPEG is that crop,
     * turned by [rot] degrees clockwise); uniform, unclipped, not too dark blocks are compared as chromaticities
     * (rgb / (r+g+b), so the phone's local tone mapping and brightness do not matter). Each output row is fitted by
     * weighted least squares with the row summing to 1 (white stays white: the WB is the RAW's) and a pull towards
     * the identity, so a picture without colour variety keeps the camera's matrix. Saturated blocks weigh more.
     * [jpeg]: linear RGB of the JPEG, [jw] x [jh], interleaved.
     */
    fun matchColour(inp: Input, crop: Float, jpeg: FloatArray, jw: Int, jh: Int, rot: Int): ColourMatch {
        val pat = pattern(inp.cfa); val scale = scales(inp); val cc = inp.ccm
        val qw = inp.w / 2; val qh = inp.h / 2
        val cw = (qw / max(1f, crop)).toInt().coerceIn(1, qw); val ch = (qh / max(1f, crop)).toInt().coerceIn(1, qh)
        val x0 = (qw - cw) / 2; val y0 = (qh - ch) / 2
        val nb = GX * GY
        // RAW side: per block sums of linear sRGB, of the brightest channel and its square, clipped flag
        val rs = DoubleArray(nb * 5); val clip = BooleanArray(nb); val rn = IntArray(nb)
        val st = max(1, min(cw / (GX * 8), ch / (GY * 8)))
        for (qy in y0 until y0 + ch step st) for (qx in x0 until x0 + cw step st) {
            val b = min(GY - 1, (qy - y0) * GY / ch) * GX + min(GX - 1, (qx - x0) * GX / cw)
            var r = 0f; var g = 0f; var bl = 0f; var cl = false
            for (p in 0 until 4) {
                val x = qx * 2 + (p and 1); val y = qy * 2 + (p shr 1); val c = pat[p]
                val v = ((inp.data[y * inp.w + x].toInt() and 0xFFFF) - inp.black[p]) * scale[p]
                if (v >= CLIP_LO) cl = true
                val lv = v * shadingAt(inp, c, x, y) * gainOf(inp, c)
                when (c) { 0 -> r += lv; 2 -> bl += lv; else -> g += 0.5f * lv }
            }
            val R = cc[0] * r + cc[1] * g + cc[2] * bl; val G = cc[3] * r + cc[4] * g + cc[5] * bl; val B = cc[6] * r + cc[7] * g + cc[8] * bl
            val mx = max(R, max(G, B))
            rs[b * 5] += R.toDouble(); rs[b * 5 + 1] += G.toDouble(); rs[b * 5 + 2] += B.toDouble(); rs[b * 5 + 3] += mx.toDouble(); rs[b * 5 + 4] += (mx * mx).toDouble()
            rn[b]++; if (cl) clip[b] = true
        }
        // JPEG side: each pixel back to sensor-picture coordinates (u, v in 0..1)
        val js = DoubleArray(nb * 5); val jn = IntArray(nb); val jclip = BooleanArray(nb)
        for (y in 0 until jh) for (x in 0 until jw) {
            val a = (x + 0.5f) / jw; val c = (y + 0.5f) / jh
            val u: Float; val v: Float
            when (rot) { 90 -> { u = c; v = 1f - a }; 180 -> { u = 1f - a; v = 1f - c }; 270 -> { u = 1f - c; v = a }; else -> { u = a; v = c } }
            val b = min(GY - 1, (v * GY).toInt()) * GX + min(GX - 1, (u * GX).toInt())
            val i = (y * jw + x) * 3; val R = jpeg[i]; val G = jpeg[i + 1]; val B = jpeg[i + 2]
            val mx = max(R, max(G, B)); if (mx > 0.97f) jclip[b] = true
            js[b * 5] += R.toDouble(); js[b * 5 + 1] += G.toDouble(); js[b * 5 + 2] += B.toDouble(); js[b * 5 + 3] += mx.toDouble(); js[b * 5 + 4] += (mx * mx).toDouble(); jn[b]++
        }
        val d = ArrayList<FloatArray>(); val t = ArrayList<FloatArray>(); val wts = ArrayList<Float>()
        val lr = ArrayList<Double>(); val lj = ArrayList<Double>()
        for (b in 0 until nb) {
            if (rn[b] < 4 || jn[b] < 4 || clip[b] || jclip[b]) continue
            fun cv(sum: DoubleArray, n: Int): Double { val m = sum[b * 5 + 3] / n; val v = sum[b * 5 + 4] / n - m * m; return if (m <= 0) 9.0 else kotlin.math.sqrt(max(0.0, v)) / m }
            if (cv(rs, rn[b]) > 0.35 || cv(js, jn[b]) > 0.35) continue                     // edges: the two images do not line up exactly
            val dr = FloatArray(3) { (rs[b * 5 + it] / rn[b]).toFloat() }; val jr = FloatArray(3) { (js[b * 5 + it] / jn[b]).toFloat() }
            if (max(dr[0], max(dr[1], dr[2])) < 0.002f || max(jr[0], max(jr[1], jr[2])) < 0.03f) continue   // too dark: noise and the JPEG's black level
            val ds = dr.sum(); val jsum = jr.sum(); if (ds <= 0f || jsum <= 0f) continue
            val dn = FloatArray(3) { dr[it] / ds }; val tn = FloatArray(3) { jr[it] / jsum }
            val sat = (tn.maxOrNull()!! - tn.minOrNull()!!) / tn.maxOrNull()!!
            d += dn; t += tn; wts += 1f + 4f * sat
            lr += ln(ds.toDouble()); lj += ln(jsum.toDouble())
        }
        val id = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)
        if (d.size < MATCH_MIN) return ColourMatch(id, "colour match off (${d.size} usable blocks)")
        // the two pictures must show the same thing: block brightness has to go up and down together (a JPEG that is
        // turned or cropped differently would teach the fit nonsense colours)
        val corr = run {
            val ma = lr.average(); val mb = lj.average(); var sab = 0.0; var saa = 0.0; var sbb = 0.0
            for (i in lr.indices) { val a = lr[i] - ma; val b = lj[i] - mb; sab += a * b; saa += a * a; sbb += b * b }
            if (saa <= 1e-12 || sbb <= 1e-12) 0.0 else sab / kotlin.math.sqrt(saa * sbb)
        }
        if (corr < MATCH_CORR) return ColourMatch(id, String.format(java.util.Locale.US, "colour match off: JPEG does not line up with the RAW (brightness correlation %.2f, %d blocks)", corr, d.size))
        val wsum = wts.sum(); val lam = MATCH_RIDGE * wsum
        val m = FloatArray(9)
        for (r in 0 until 3) {
            // m_r = (a, b, 1 - a - b): residual a (d0 - d2) + b (d1 - d2) + d2 - t_r
            var s00 = lam.toDouble(); var s01 = 0.0; var s11 = lam.toDouble(); var y0s = lam.toDouble() * id[r * 3]; var y1s = lam.toDouble() * id[r * 3 + 1]
            for (i in d.indices) {
                val e0 = d[i][0] - d[i][2]; val e1 = d[i][1] - d[i][2]; val y = t[i][r] - d[i][2]; val w = wts[i]
                s00 += w * e0 * e0; s01 += w * e0 * e1; s11 += w * e1 * e1; y0s += w * e0 * y; y1s += w * e1 * y
            }
            val det = s00 * s11 - s01 * s01
            val a = ((y0s * s11 - y1s * s01) / det).toFloat(); val bb = ((y1s * s00 - y0s * s01) / det).toFloat()
            m[r * 3] = a.coerceIn(-2f, 3f); m[r * 3 + 1] = bb.coerceIn(-2f, 3f); m[r * 3 + 2] = 1f - m[r * 3] - m[r * 3 + 1]
        }
        fun err(mm: FloatArray): Double {
            var e = 0.0
            for (i in d.indices) for (r in 0 until 3) { val v = mm[r * 3] * d[i][0] + mm[r * 3 + 1] * d[i][1] + mm[r * 3 + 2] * d[i][2] - t[i][r]; e += wts[i] * v * v }
            return kotlin.math.sqrt(e / wsum)
        }
        val e0 = err(id); val e1 = err(m)
        // reds: G/R in the develop, in the JPEG, after the fit (the most saturated tenth of the red blocks)
        val reds = d.indices.filter { t[it][0] > 1.8f * max(t[it][1], t[it][2]) }.sortedBy { t[it][1] / t[it][0] }
        val redInfo = if (reds.size >= 3) {
            val k = reds.take(max(3, reds.size / 10))
            fun med(f: (Int) -> Float) = k.map(f).sorted()[k.size / 2]
            String.format(java.util.Locale.US, " · reds (%d blocks) G/R RAW %.3f JPEG %.3f fitted %.3f", reds.size,
                med { d[it][1] / d[it][0] }, med { t[it][1] / t[it][0] },
                med { (m[3] * d[it][0] + m[4] * d[it][1] + m[5] * d[it][2]) / max(1e-6f, m[0] * d[it][0] + m[1] * d[it][1] + m[2] * d[it][2]) })
        } else ""
        if (e1 > 0.9 * e0) return ColourMatch(id, String.format(java.util.Locale.US, "colour match off: no gain (error %.4f -> %.4f, %d blocks)%s", e0, e1, d.size, redInfo))
        return ColourMatch(m, String.format(java.util.Locale.US, "colour match %d blocks (correlation %.2f) · error %.4f -> %.4f · matrix %s%s",
            d.size, corr, e0, e1, m.joinToString(" ") { "%.3f".format(java.util.Locale.US, it) }, redInfo))
    }

    /** Gaussian pyramid step: 5-tap binomial blur, then every second sample (clamped borders). */
    private fun down(src: FloatArray, w: Int, h: Int): Triple<FloatArray, Int, Int> {
        val ow = (w + 1) / 2; val oh = (h + 1) / 2
        val tmp = FloatArray(ow * h); val out = FloatArray(ow * oh)
        parallel(h) { a, b ->
            for (y in a until b) for (x in 0 until ow) {
                val c = 2 * x; val r = y * w
                tmp[y * ow + x] = (src[r + max(c - 2, 0)] + 4f * src[r + max(c - 1, 0)] + 6f * src[r + c] +
                    4f * src[r + min(c + 1, w - 1)] + src[r + min(c + 2, w - 1)]) / 16f
            }
        }
        parallel(oh) { a, b ->
            for (y in a until b) { val c = 2 * y
                for (x in 0 until ow) out[y * ow + x] = (tmp[max(c - 2, 0) * ow + x] + 4f * tmp[max(c - 1, 0) * ow + x] + 6f * tmp[c * ow + x] +
                    4f * tmp[min(c + 1, h - 1) * ow + x] + tmp[min(c + 2, h - 1) * ow + x]) / 16f }
        }
        return Triple(out, ow, oh)
    }

    /** Coarser pyramid level [src] (sw x sh) bilinearly up to w x h, at [x], [y]. */
    private fun upAt(src: FloatArray, sw: Int, sh: Int, x: Int, y: Int): Float {
        val fx = ((x + 0.5f) * 0.5f - 0.5f).coerceIn(0f, sw - 1f); val fy = ((y + 0.5f) * 0.5f - 0.5f).coerceIn(0f, sh - 1f)
        val x0 = min(fx.toInt(), sw - 1); val y0 = min(fy.toInt(), sh - 1); val x1 = min(x0 + 1, sw - 1); val y1 = min(y0 + 1, sh - 1)
        val ax = fx - x0; val ay = fy - y0
        return (src[y0 * sw + x0] * (1 - ax) + src[y0 * sw + x1] * ax) * (1 - ay) + (src[y1 * sw + x0] * (1 - ax) + src[y1 * sw + x1] * ax) * ay
    }

    /**
     * Local tone mapping as in HDR+ (Hasinoff et al. 2016, sec. 6): from the picture's grey level two synthetic
     * exposures are made - long (gain [g], the exposure that matches the phone's brightness, for the shadows) and short
     * (g / [ratio], for the highlights) - gamma-encoded and blended with exposure fusion (Mertens et al. 2007: Laplacian
     * pyramid, per-pixel weight favouring mid-tones). The fused grey level, linear again, divided by the long one is a
     * gain per quad; the develop multiplies the colour by it, so hue and saturation stay as they are. The grey level is
     * the brightest channel (not luma): a saturated red is as close to clipping as its red channel.
     * Lamp-lit red next to the black squares: the lamp-lit area gets the short exposure, the room the long one, and
     * the contrast between neighbours (red vs. black square) is kept instead of being squeezed by a global curve.
     * Returns the gain per quad (qw x qh, relative to [g]).
     */
    private fun localToneMap(inp: Input, m: FloatArray, g0: Float, ratio: Float, crop: Float): FloatArray {
        val pat = pattern(inp.cfa); val cc = inp.ccm; val w = inp.w; val qw = w / 2; val qh = inp.h / 2; val n = qw * qh
        val grey = FloatArray(n)
        parallel(qh) { a, b ->
            val s = FloatArray(3)
            for (qy in a until b) for (qx in 0 until qw) {
                s.fill(0f)
                for (p in 0 until 4) s[pat[p]] += m[(qy * 2 + (p shr 1)) * w + qx * 2 + (p and 1)] * (if (pat[p] == 1) 0.5f else 1f)
                val r = cc[0] * s[0] + cc[1] * s[1] + cc[2] * s[2]; val gg = cc[3] * s[0] + cc[4] * s[1] + cc[5] * s[2]; val bb = cc[6] * s[0] + cc[7] * s[1] + cc[8] * s[2]
                grey[qy * qw + qx] = max(0f, max(r, max(gg, bb)))
            }
        }
        // mid-tone median of the picture (centre 1/crop), to keep its brightness: fusion pulls the mid-tones down a little
        val cw = (qw / max(1f, crop)).toInt().coerceAtLeast(1); val ch = (qh / max(1f, crop)).toInt().coerceAtLeast(1)
        val st = max(1, min(cw, ch) / 200)
        val sample = ArrayList<Int>()
        var yy = (qh - ch) / 2; while (yy < (qh + ch) / 2) { var xx = (qw - cw) / 2; while (xx < (qw + cw) / 2) { sample += yy * qw + xx; xx += st }; yy += st }
        val idx = sample.toIntArray()
        val wt = FloatArray(LTM_N + 1) { val e = it.toFloat() / LTM_N; exp(-(e - 0.5f) * (e - 0.5f) / (2f * LTM_SIGMA * LTM_SIGMA)) + 1e-3f }
        fun eOf(v: Float) = enc(v)
        var gl = g0; var gain = FloatArray(n)
        repeat(2) { iter ->
            val gs = gl / ratio
            // level 0: both exposures and the short one's share of the weight
            var e1 = FloatArray(n); var e2 = FloatArray(n); var ws = FloatArray(n)
            parallel(qh) { a, b ->
                for (i in a * qw until b * qw) {
                    val s1 = eOf(grey[i] * gs); val s2 = eOf(grey[i] * gl)
                    e1[i] = s1; e2[i] = s2
                    val w1 = wt[(s1 * LTM_N).toInt()]; val w2 = wt[(s2 * LTM_N).toInt()]
                    ws[i] = w1 / (w1 + w2)
                }
            }
            // Gaussian pyramids, down to a few samples
            val p1 = arrayListOf(e1); val p2 = arrayListOf(e2); val pw = arrayListOf(ws); val dims = arrayListOf(qw to qh)
            while (dims.last().first > 8 && dims.last().second > 8) {
                val (dw, dh) = dims.last()
                val a1 = down(p1.last(), dw, dh); p1 += a1.first; p2 += down(p2.last(), dw, dh).first; pw += down(pw.last(), dw, dh).first; dims += a1.second to a1.third
            }
            // collapse: coarsest level blended, then each finer level adds the blended Laplacian detail
            val top = dims.size - 1
            var acc = FloatArray(p1[top].size) { pw[top][it] * p1[top][it] + (1 - pw[top][it]) * p2[top][it] }
            for (l in top - 1 downTo 0) {
                val (lw, lh) = dims[l]; val (sw, sh) = dims[l + 1]
                val c1 = p1[l + 1]; val c2 = p2[l + 1]; val prev = acc; val f1 = p1[l]; val f2 = p2[l]; val fw = pw[l]
                val nx = FloatArray(lw * lh)
                parallel(lh) { a, b ->
                    for (y in a until b) for (x in 0 until lw) {
                        val i = y * lw + x
                        val d1 = f1[i] - upAt(c1, sw, sh, x, y); val d2 = f2[i] - upAt(c2, sw, sh, x, y)
                        nx[i] = upAt(prev, sw, sh, x, y) + fw[i] * d1 + (1 - fw[i]) * d2
                    }
                }
                acc = nx
            }
            e1 = FloatArray(0); e2 = FloatArray(0); ws = FloatArray(0)
            val fused = acc
            parallel(qh) { a, b ->
                for (i in a * qw until b * qw) {
                    val lg = grey[i] * gl
                    gain[i] = if (lg < 1e-5f) 1f else (dec(fused[i].coerceIn(0f, 1f)) / lg).coerceIn(1f / ratio, LTM_MAX_UP)
                }
            }
            if (iter == 0) {
                // keep the picture's median grey level where the exposure solve put it
                val before = FloatArray(idx.size) { grey[idx[it]] * gl }; val after = FloatArray(idx.size) { grey[idx[it]] * gl * gain[idx[it]] }
                before.sort(); after.sort()
                val k = if (after[after.size / 2] > 1e-5f) (before[before.size / 2] / after[after.size / 2]).coerceIn(1f, 2f) else 1f
                if (k < 1.02f) return gain.also { for (i in it.indices) it[i] *= gl / g0 }
                gl *= k
            }
        }
        for (i in gain.indices) gain[i] *= gl / g0
        return gain
    }

    /**
     * GPU DEVELOP PLAN: the parts of [develop] that are block-level or sampled, computed here for [GpuDevelop], which
     * runs everything per pixel on the GPU (assets/shaders/develop). Same values as [develop] computes on the way.
     *  - [gains]: WB x shading per 8x8-pixel block ([gbw] x [gbh] x 3)
     *  - highlight reconstruction ([hl] = some quad near clipping): the colour-ratio field after the fill pyramid
     *    ([fw], [fs]: [gw] x [gh] x 6, blocks of [bq] quads) and the frame-wide statistic [glob] (3 x GBINS x 2)
     *  - [noise] (a, b), the ratio floor [ce], exposure gain [g], local tone mapping ([ltm], [ratio]), shoulder [wT]
     */
    class Plan(val pat: IntArray, val scale: FloatArray, val gbw: Int, val gbh: Int, val gains: FloatArray,
               val hl: Boolean, val bq: Int, val gw: Int, val gh: Int, val fw: FloatArray, val fs: FloatArray, val glob: FloatArray,
               val clipped: Float, val noise: FloatArray, val ce: Float, val g: Float, val ltm: Boolean, val ratio: Float,
               val wT: Float, val ccm: FloatArray, val denoise: Float, val crop: Float, val ms: Long) {
        companion object {
            const val GBINS_ = GBINS; const val CLIP_LO_ = CLIP_LO; const val CLIP_HI_ = CLIP_HI; const val FADE_FIRST_ = FADE_FIRST
            const val FADE_SECOND_ = FADE_SECOND; const val FILL_ = FILL; const val GLOBAL_MIN_ = GLOBAL_MIN; const val HL_ = HL
            const val SHOULDER_ = SHOULDER; const val LEVELS_ = LEVELS; const val KY_ = KY; const val KC_ = KC
            const val LTM_N_ = LTM_N; const val LTM_SIGMA_ = LTM_SIGMA; const val LTM_MAX_UP_ = LTM_MAX_UP; const val ENC_N_ = ENC_N
        }
    }

    /** [gpuStats]: leave the per-block highlight statistics to the GPU ([GpuDevelop] fills them in; the frame-wide
     *  colour statistic then comes from every 4th quad in each direction, weights x16). */
    fun plan(inp: Input, ev: Float, denoise: Float = 1f, white: Float = 1f, crop: Float = 1f, gpuStats: Boolean = false, maxRatio: Float = LTM_RATIO): Plan {
        val t0 = System.currentTimeMillis()
        val pat = pattern(inp.cfa); val scale = scales(inp)
        val ltm = white > LTM_FROM
        val ratio = min(max(1f, white), maxRatio)
        val wT = ((if (ltm) white / ratio else max(1f, white)).coerceAtLeast(1f) - SHOULDER) / (1f - SHOULDER)
        val gg = gainGrid(inp)
        val hs = if (gpuStats) hlGlob(inp, gg) else hlStats(inp, gg)
        val noise = noiseModel(inp)
        val ce = 4f * kotlin.math.sqrt(max(noise[1], 1e-12f)) * gg.g.let { g -> var sg = 0f; var k = 1; while (k < g.size) { sg += g[k]; k += 3 }; sg / (g.size / 3) } + 1e-4f
        return Plan(pat, scale, gg.bw, gg.bh, gg.g, hs.any, hs.bq, hs.gw, hs.gh, hs.fw, hs.fs, hs.glob, hs.clipped, noise, ce, 2f.pow(ev),
            ltm, ratio, wT, inp.ccm.copyOf(), denoise, crop, System.currentTimeMillis() - t0)
    }

    /**
     * [inp] at half the size, for a quick look (the editor's preview while re-exposing): each sample the mean of the four
     * samples of its colour in the 4x4 raw block its 2x2 quad maps to, so the result is a mosaic of the same pattern with
     * the same black / white levels (noise halved, which the plan's noise model measures); merged R, G, B planes as 2x2
     * means. The shading map is over the whole frame either way.
     */
    fun binned(inp: Input): Input {
        val w = inp.w / 4 * 2; val h = inp.h / 4 * 2; val W = inp.w
        // four samples -> their mean; where one of them clipped, towards the brightest: a mean of clipped and unclipped
        // samples looks unclipped, so the highlight reconstruction skipped it and the blown colour showed (magenta rims)
        fun bin(s: ShortArray, o: Int, dx: Int, dy: Int, lo: Float, hi: Float): Short {
            val a = s[o].toInt() and 0xFFFF; val b = s[o + dx].toInt() and 0xFFFF; val c = s[o + dy].toInt() and 0xFFFF; val e = s[o + dx + dy].toInt() and 0xFFFF
            val mean = (a + b + c + e + 2) shr 2; val top = max(max(a, b), max(c, e))
            if (top <= lo) return mean.toShort()
            return (mean + (top - mean) * min(1f, (top - lo) / (hi - lo))).toInt().toShort()
        }
        val pat = pattern(inp.cfa)
        val lo = FloatArray(4) { inp.black[it] + CLIP_LO * (inp.white - inp.black[it]) }; val hi = FloatArray(4) { inp.black[it] + CLIP_HI * (inp.white - inp.black[it]) }
        val d = ShortArray(w * h)
        parallel(h) { a, b ->
            for (y in a until b) { val by = (y shr 1) * 4 + (y and 1)
                for (x in 0 until w) { val p = (y and 1) * 2 + (x and 1)
                    d[y * w + x] = bin(inp.data, by * W + (x shr 1) * 4 + (x and 1), 2, 2 * W, lo[p], hi[p]) } }
        }
        val rgb = inp.onCpu().rgb?.let { pl -> Array(3) { c -> val p = pat.indexOf(c); ShortArray(w * h).also { out ->
            parallel(h) { a, b -> for (y in a until b) for (x in 0 until w) out[y * w + x] = bin(pl[c], 2 * y * W + 2 * x, 1, W, lo[p], hi[p]) } } } }
        return Input(w, h, d, inp.cfa, inp.black, inp.white, inp.gains, inp.ccm, inp.shading, inp.mapW, inp.mapH, inp.dngDiv, rgb)
    }

    /**
     * [p] at another exposure: only the gain and what follows from the white point (local tone map on/off, its ratio, the
     * shoulder) change with it - the gain grid, highlight statistics and noise model are the data's own (so is everything [GpuDevelop] prepares from
     * them: [ccm], the colour matrix after the colour match, can come later too). For developing
     * the same shot again at another exposure (the editor) without the ~0.1-0.4 s of planning each time.
     */
    fun replan(p: Plan, ev: Float, white: Float, maxRatio: Float = LTM_RATIO, denoise: Float = p.denoise, ccm: FloatArray = p.ccm): Plan {
        val ltm = white > LTM_FROM
        val ratio = min(max(1f, white), maxRatio)
        val wT = ((if (ltm) white / ratio else max(1f, white)).coerceAtLeast(1f) - SHOULDER) / (1f - SHOULDER)
        return Plan(p.pat, p.scale, p.gbw, p.gbh, p.gains, p.hl, p.bq, p.gw, p.gh, p.fw, p.fs, p.glob, p.clipped, p.noise, p.ce, 2f.pow(ev),
            ltm, ratio, wT, ccm, denoise, p.crop, 0L)
    }

    /** [hlStats]' frame-wide statistic alone, from every 4th quad in each direction (weights x16). */
    private fun hlGlob(inp: Input, gg: Gains): HlStats {
        val pat = pattern(inp.cfa); val scale = scales(inp); val w = inp.w
        val qw = inp.w / 2; val qh = inp.h / 2
        val bq = (qw / 128).coerceIn(4, 32)
        val gw = (qw + bq - 1) / bq; val gh = (qh + bq - 1) / bq
        val glob = FloatArray(3 * GBINS * 2)
        parallel((qh + 3) / 4) { a, b ->
            val f = FloatArray(3); val v = FloatArray(3); val l = FloatArray(3); val gl = FloatArray(3 * GBINS * 2)
            for (qy4 in a until b) { val qy = qy4 * 4
                val gRow = min(gg.bh - 1, qy / 4) * gg.bw
                var qx = 0
                while (qx < qw) {
                    f.fill(0f); v.fill(0f)
                    val i0 = qy * 2 * w + qx * 2; val go = (gRow + min(gg.bw - 1, qx / 4)) * 3
                    for (p in 0 until 4) {
                        val i = i0 + (p and 1) + (p shr 1) * w; val c = pat[p]
                        val fr = ((inp.data[i].toInt() and 0xFFFF) - inp.black[p]) * scale[p]
                        if (fr > f[c]) f[c] = fr
                        val mv = min(fr, 1f) * gg.g[go + c]
                        v[c] += if (c == 1) 0.5f * mv else mv
                    }
                    for (c in 0 until 3) l[c] = if (f[c] < CLIP_LO && v[c] > 1e-4f) ln(v[c]) else Float.NaN
                    for (c in 0 until 3) {
                        if (l[c].isNaN()) continue
                        val t = f[c] / CLIP_LO; val t2 = t * t; val t4 = t2 * t2; val wt = 16f * t4 * t4
                        if (wt < 16e-7f) continue
                        val u1 = if (c == 0) 1 else 0; val u2 = if (c == 2) 1 else 2
                        if (!l[u1].isNaN() && !l[u2].isNaN()) {
                            val k = (c * GBINS + gbin(l[u1] - l[u2]).toInt()) * 2
                            gl[k] += wt; gl[k + 1] += wt * (l[c] - l[u1])
                        }
                    }
                    qx += 4
                }
            }
            synchronized(glob) { for (k in gl.indices) glob[k] += gl[k] }
        }
        return HlStats(true, bq, gw, gh, FloatArray(0), FloatArray(0), glob, 0f)
    }

    private class HlStats(val any: Boolean, val bq: Int, val gw: Int, val gh: Int, val fw: FloatArray, val fs: FloatArray, val glob: FloatArray, val clipped: Float)

    /** The statistics half of [highlights] without the full mosaic: each quad's values computed from the raw data. */
    private fun hlStats(inp: Input, gg: Gains): HlStats {
        val pat = pattern(inp.cfa); val scale = scales(inp); val w = inp.w
        val qw = inp.w / 2; val qh = inp.h / 2
        val bq = (qw / 128).coerceIn(4, 32)
        val gw = (qw + bq - 1) / bq; val gh = (qh + bq - 1) / bq
        val fld = FloatArray(gw * gh * 12)
        val glob = FloatArray(3 * GBINS * 2)
        val clipped = java.util.concurrent.atomic.AtomicInteger(); val bright = java.util.concurrent.atomic.AtomicInteger()
        parallel(gh) { a, b ->
            val f = FloatArray(3); val v = FloatArray(3); val l = FloatArray(3); var n = 0; var nb = 0; val gl = FloatArray(3 * GBINS * 2)
            for (gy in a until b) for (qy in gy * bq until min(qh, gy * bq + bq)) {
                val gRow = min(gg.bh - 1, qy / 4) * gg.bw
                for (qx in 0 until qw) {
                    f.fill(0f); v.fill(0f)
                    val i0 = qy * 2 * w + qx * 2; val go = (gRow + min(gg.bw - 1, qx / 4)) * 3
                    for (p in 0 until 4) {
                        val i = i0 + (p and 1) + (p shr 1) * w; val c = pat[p]
                        val fr = ((inp.data[i].toInt() and 0xFFFF) - inp.black[p]) * scale[p]
                        if (fr > f[c]) f[c] = fr
                        val mv = min(fr, 1f) * gg.g[go + c]
                        v[c] += if (c == 1) 0.5f * mv else mv
                    }
                    val fm = max(f[0], max(f[1], f[2]))
                    if (fm >= CLIP_LO) n++
                    if (fm >= FADE_FIRST) nb++
                    for (c in 0 until 3) l[c] = if (f[c] < CLIP_LO && v[c] > 1e-4f) ln(v[c]) else Float.NaN
                    val o = (gy * gw + qx / bq) * 12
                    for (c in 0 until 3) {
                        if (l[c].isNaN()) continue
                        val t = f[c] / CLIP_LO; val t2 = t * t; val t4 = t2 * t2; val wt = t4 * t4
                        if (wt < 1e-7f) continue
                        val u1 = if (c == 0) 1 else 0; val u2 = if (c == 2) 1 else 2
                        if (!l[u1].isNaN()) { fld[o + c * 4] += wt; fld[o + c * 4 + 1] += wt * (l[c] - l[u1]) }
                        if (!l[u2].isNaN()) { fld[o + c * 4 + 2] += wt; fld[o + c * 4 + 3] += wt * (l[c] - l[u2]) }
                        if (!l[u1].isNaN() && !l[u2].isNaN()) {
                            val k = (c * GBINS + gbin(l[u1] - l[u2]).toInt()) * 2
                            gl[k] += wt; gl[k + 1] += wt * (l[c] - l[u1])
                        }
                    }
                }
            }
            clipped.addAndGet(n); bright.addAndGet(nb)
            synchronized(glob) { for (k in gl.indices) glob[k] += gl[k] }
        }
        val cl = clipped.get().toFloat() / (qw * qh)
        if (bright.get() == 0) return HlStats(false, bq, gw, gh, FloatArray(gw * gh * 6), FloatArray(gw * gh * 6), glob, cl)
        val (ew, es) = fillField(fld, gw, gh)
        return HlStats(true, bq, gw, gh, ew, es, glob, cl)
    }


    /**
     * Full develop. [half]: 2x2 superpixels (for very large sensors), else full resolution: Malvar-He-Cutler green, red
     * and blue from interpolated (and denoised, strength [denoise]) colour differences.
     * Output ARGB, linear light encoded with the sRGB transfer function. [white]: the picture's white point at this
     * exposure (see [whitePoint]). Up to LTM_FROM: no tone curve below [SHOULDER], a hue-preserving shoulder above it
     * brings [white] into range. Brighter scenes: local tone mapping ([localToneMap], dynamic range compressed by
     * [white], at most LTM_RATIO) - like the phone's own HDR rendering. [crop]: the part of the frame the picture keeps.
     */
    fun develop(inp: Input, ev: Float, half: Boolean = inp.w * inp.h > 20_000_000, denoise: Float = 1f, white: Float = 1f, crop: Float = 1f,
                hdr: Boolean = false, maxRatio: Float = LTM_RATIO): Output {
        val t0 = System.currentTimeMillis()
        val pat = pattern(inp.cfa); val g = 2f.pow(ev); val cc = inp.ccm
        val w = inp.w; val h = inp.h
        val encT = IntArray(ENC_N + 1) { (enc(it.toFloat() / ENC_N) * 255f + 0.5f).toInt() }
        val ltm = white > LTM_FROM
        val ratio = min(max(1f, white), maxRatio)
        // after local tone mapping the white point is 1 (the shoulder then only keeps the hue of what is still over)
        val wT = ((if (ltm) white / ratio else max(1f, white)).coerceAtLeast(1f) - SHOULDER) / (1f - SHOULDER)
        val ow0 = if (half) w / 2 else w; val oh0 = if (half) h / 2 else h
        val f16 = if (hdr) NativeMem.alloc(ow0 * oh0 * 8, "develop") else null       // native: ~100 MB at 12 MP
        val f16s = f16?.asShortBuffer()                                   // absolute puts: safe from the worker threads
        fun pack(r: Float, gg: Float, b: Float, lg: Float = 1f, idx: Int = -1): Int {
            val gk = g * lg
            var R = (cc[0] * r + cc[1] * gg + cc[2] * b) * gk; var G = (cc[3] * r + cc[4] * gg + cc[5] * b) * gk; var B = (cc[6] * r + cc[7] * gg + cc[8] * b) * gk
            if (f16s != null && idx >= 0) {
                val o = idx * 4
                f16s.put(o, android.util.Half.toHalf(encX(R))); f16s.put(o + 1, android.util.Half.toHalf(encX(G))); f16s.put(o + 2, android.util.Half.toHalf(encX(B)))
                f16s.put(o + 3, HALF_ONE)
            }
            // The brightest channel goes through the shoulder and the other two are scaled with it, so the colour keeps
            // its hue and saturation (Lottes "max3"). Clipping each channel at 1 on its own turns bright saturated
            // colours (lamp-lit red) pink, then white. The shoulder (extended Reinhard above SHOULDER) is the identity
            // when the picture's white point is 1, so a scene that fits the range stays linear.
            val mx = max(R, max(G, B))
            if (mx > SHOULDER) {
                val t = (mx - SHOULDER) / (1f - SHOULDER)
                val k = (if (t >= wT) 1f else SHOULDER + (1f - SHOULDER) * t * (1f + t / (wT * wT)) / (1f + t)) / mx
                R *= k; G *= k; B *= k
            }
            fun q(v: Float) = encT[(v.coerceIn(0f, 1f) * ENC_N).toInt()]
            return (0xFF shl 24) or (q(R) shl 16) or (q(G) shl 8) or q(B)
        }
        val gains = gainGrid(inp)
        val m = mosaic(inp, gains)
        val t1 = System.currentTimeMillis()
        val clippedShare = highlights(inp, m)
        val t2 = System.currentTimeMillis()
        val noise = noiseModel(inp)
        val qw = w / 2; val qh = h / 2
        val lgain = if (ltm) localToneMap(inp, m, g, ratio, crop) else null
        val t2b = System.currentTimeMillis()
        /** local tone-map gain at pixel (x, y): bilinear between quad centres */
        fun lgAt(x: Int, y: Int): Float {
            val lgm = lgain ?: return 1f
            val fx = ((x - 0.5f) * 0.5f).coerceIn(0f, qw - 1f); val fy = ((y - 0.5f) * 0.5f).coerceIn(0f, qh - 1f)
            val x0 = min(fx.toInt(), qw - 1); val y0 = min(fy.toInt(), qh - 1); val x1 = min(x0 + 1, qw - 1); val y1 = min(y0 + 1, qh - 1)
            val ax = fx - x0; val ay = fy - y0
            return (lgm[y0 * qw + x0] * (1 - ax) + lgm[y0 * qw + x1] * ax) * (1 - ay) + (lgm[y1 * qw + x0] * (1 - ax) + lgm[y1 * qw + x1] * ax) * ay
        }
        fun info(dn: String) = String.format(java.util.Locale.US, "white point %.2f · local tone map %s · clipped quads %.2f%% (rebuilt in %d ms) · noise var %.2e*x + %.2e · chroma denoise %s",
            max(1f, white), if (ltm) String.format(java.util.Locale.US, "x%.1f (%d ms)", ratio, t2b - t2) else "off", clippedShare * 100, t2 - t1, noise[0], noise[1], dn)
        if (half) {
            val ow = w / 2; val oh = h / 2; val out = IntArray(ow * oh)
            parallel(oh) { a, b ->
                val s = FloatArray(3); val n = IntArray(3)
                for (qy in a until b) for (qx in 0 until ow) {
                    s.fill(0f); n.fill(0)
                    for (p in 0 until 4) { val c = pat[p]; s[c] += m[(qy * 2 + (p shr 1)) * w + qx * 2 + (p and 1)]; n[c]++ }
                    out[qy * ow + qx] = pack(s[0] / max(1, n[0]), s[1] / max(1, n[1]), s[2] / max(1, n[2]), lgain?.get(qy * qw + qx) ?: 1f, qy * ow + qx)
                }
            }
            return Output(ow, oh, out, ev, System.currentTimeMillis() - t0, info("off (superpixels)"), f16, wT)
        }
        // ratio floor: a few times the dark-level noise of green (white-balanced), so dark noise does not swing the ratios
        val ce = 4f * kotlin.math.sqrt(max(noise[1], 1e-12f)) * gains.g.let { gg -> var sg = 0f; var k = 1; while (k < gg.size) { sg += gg[k]; k += 3 }; sg / (gg.size / 3) } + 1e-4f
        val ch = chroma(inp, m, gains, noise, denoise, ce)      // m is the green plane from here on
        val t3 = System.currentTimeMillis()
        val cr = ch[0]; val cb = ch[1]
        val pr = pat.indexOf(0); val pb = pat.indexOf(2)
        val rx = pr and 1; val ry = pr shr 1; val bx = pb and 1; val by = pb shr 1
        val out = IntArray(w * h)
        // part 2: colour = green + the colour difference, interpolated between the quads' red / blue sample positions.
        // Bilinear, each tap also weighted by how close the green at its position is to this pixel's green (joint
        // bilateral upsampling, Kopf et al. 2007): colour does not bleed across an edge that green can see.
        val na = noise[0]; val nb = noise[1]
        parallel(h) { a, b ->
            for (y in a until b) {
                val yr = y - ry; val r0 = (if (yr < 0) 0 else yr shr 1).coerceAtMost(qh - 1); val r1 = if (yr < 0 || yr and 1 == 0) r0 else min(qh - 1, r0 + 1)
                val yb = y - by; val b0 = (if (yb < 0) 0 else yb shr 1).coerceAtMost(qh - 1); val b1 = if (yb < 0 || yb and 1 == 0) b0 else min(qh - 1, b0 + 1)
                val gRow = min(gains.bh - 1, y shr 3) * gains.bw
                for (x in 0 until w) {
                    val xr = x - rx; val c0 = (if (xr < 0) 0 else xr shr 1).coerceAtMost(qw - 1); val c1 = if (xr < 0 || xr and 1 == 0) c0 else min(qw - 1, c0 + 1)
                    val xb = x - bx; val d0 = (if (xb < 0) 0 else xb shr 1).coerceAtMost(qw - 1); val d1 = if (xb < 0 || xb and 1 == 0) d0 else min(qw - 1, d0 + 1)
                    val gv = m[y * w + x]
                    val gn = gains.g[(gRow + min(gains.bw - 1, x shr 3)) * 3 + 1]
                    val inv = 1f / (16f * gn * gn * (na * max(gv / gn, 0f) + nb) + 1e-12f)
                    var sw = 0f; var sr = 0f
                    for (k in 0 until 4) {
                        val qy = if (k < 2) r0 else r1; val qx = if (k and 1 == 0) c0 else c1
                        val d = m[(qy * 2 + ry) * w + qx * 2 + rx] - gv; val wt = 1f / (1f + d * d * inv)
                        sw += wt; sr += wt * cr[qy * qw + qx]
                    }
                    val r = gv + sr / sw * (max(gv, 0f) + ce)
                    sw = 0f; sr = 0f
                    for (k in 0 until 4) {
                        val qy = if (k < 2) b0 else b1; val qx = if (k and 1 == 0) d0 else d1
                        val d = m[(qy * 2 + by) * w + qx * 2 + bx] - gv; val wt = 1f / (1f + d * d * inv)
                        sw += wt; sr += wt * cb[qy * qw + qx]
                    }
                    out[y * w + x] = pack(r, gv, gv + sr / sw * (max(gv, 0f) + ce), lgAt(x, y), y * w + x)
                }
            }
        }
        return Output(w, h, out, ev, System.currentTimeMillis() - t0, info(if (denoise > 0f) "${t3 - t2} ms" else "off"), f16, wT)
    }

    companion object {
        private const val ENC_N = 16384
        /** share of the sensor range from which a sample counts as clipping / fully clipped (the top is not linear) */
        private const val CLIP_LO = 0.92f
        private const val CLIP_HI = 0.98f
        /** roll-off to white: from these shares of the sensor range for the highest and for the second-highest channel */
        private const val FADE_FIRST = 0.75f
        private const val FADE_SECOND = 0.6f
        /** colour-ratio field: the weight a block needs before it stops leaning on its parent, and how many coarser levels fill in */
        private const val FILL = 0.5f
        private const val FILL_LEVELS = 3
        private const val GBINS = 32
        private const val GLOBAL_MIN = 20f
        private const val NOISE_BINS = 24
        /** chroma denoise: levels, and the tolerance (in noise sd) on green and on the colour differences */
        private const val LEVELS = 5
        private val KERNEL = floatArrayOf(1f, 2f, 1f, 2f, 4f, 2f, 1f, 2f, 1f)
        private const val KY = 3f
        private const val KC = 3f
        /** white-balanced level from which the demosaic stops extrapolating (around the first channel's clip level) */
        private const val HL = 0.9f
        /** output shoulder: starts here (linear); the white point it can bring into range is at most WHITE_MAX */
        private const val SHOULDER = 0.5f
        private const val WHITE_MAX = 16f
        /** local tone mapping: from this white point; compression at most LTM_RATIO (HDR+ limits it to 8); weight
         *  table size, mid-tone weight width (Mertens et al.: 0.2) and how much a quad may be brightened */
        private const val LTM_FROM = 1.3f
        /** colour match against the phone's JPEG: block grid, blocks needed, pull towards the camera's own matrix */
        private const val GX = 48
        private const val GY = 36
        private const val MATCH_MIN = 40
        private const val MATCH_RIDGE = 0.02f
        private const val MATCH_CORR = 0.6
        private const val LTM_RATIO = 8f
        private const val LTM_N = 1024
        private const val LTM_SIGMA = 0.2f
        private const val LTM_MAX_UP = 1.5f
        /** The local tone map's median correction (see [localToneMap]): the sample grid it reads, in quads. */
        fun ltmSampleGrid(qw: Int, qh: Int, crop: Float): IntArray {
            val cw = (qw / max(1f, crop)).toInt().coerceAtLeast(1); val ch = (qh / max(1f, crop)).toInt().coerceAtLeast(1)
            val st = max(1, min(cw, ch) / 200)
            val x0 = (qw - cw) / 2; val y0 = (qh - ch) / 2
            val nx = ((qw + cw) / 2 - x0 + st - 1) / st; val ny = ((qh + ch) / 2 - y0 + st - 1) / st
            return intArrayOf(x0, y0, st, nx, ny)
        }

        /** [highlights]' push / pull over [FILL_LEVELS] coarser levels: per block and ratio, weight and weighted log ratio. */
        fun fillField(fld: FloatArray, gw: Int, gh: Int): Pair<FloatArray, FloatArray> {
            val lv = ArrayList<FloatArray>(); val lw = ArrayList<Int>(); val lh = ArrayList<Int>()
            lv += fld; lw += gw; lh += gh
            while (lv.size <= FILL_LEVELS && (lw.last() > 1 || lh.last() > 1)) {
                val cw = lw.last(); val ch = lh.last(); val pw = (cw + 1) / 2; val ph = (ch + 1) / 2
                val src = lv.last(); val dst = FloatArray(pw * ph * 12)
                for (y in 0 until ch) for (x in 0 until cw) { val so = (y * cw + x) * 12; val d = ((y / 2) * pw + x / 2) * 12; for (k in 0 until 12) dst[d + k] += src[so + k] }
                lv += dst; lw += pw; lh += ph
            }
            var ew = FloatArray(lw.last() * lh.last() * 6); var es = FloatArray(ew.size)
            run { val t = lv.last(); for (i in ew.indices) { ew[i] = t[i * 2]; es[i] = t[i * 2 + 1] } }
            for (lev in lv.size - 2 downTo 0) {
                val cw = lw[lev]; val ch = lh[lev]; val pw = lw[lev + 1]; val ph = lh[lev + 1]; val src = lv[lev]
                val nw = FloatArray(cw * ch * 6); val ns = FloatArray(cw * ch * 6)
                for (y in 0 until ch) for (x in 0 until cw) {
                    val px = ((x + 0.5f) / 2f - 0.5f).coerceIn(0f, pw - 1f); val py = ((y + 0.5f) / 2f - 0.5f).coerceIn(0f, ph - 1f)
                    val x0 = px.toInt(); val y0 = py.toInt(); val x1 = min(pw - 1, x0 + 1); val y1 = min(ph - 1, y0 + 1); val fx = px - x0; val fy = py - y0
                    val so = (y * cw + x) * 12; val eo = (y * cw + x) * 6
                    for (k in 0 until 6) {
                        fun bil(t: FloatArray) = (t[(y0 * pw + x0) * 6 + k] * (1 - fx) + t[(y0 * pw + x1) * 6 + k] * fx) * (1 - fy) +
                            (t[(y1 * pw + x0) * 6 + k] * (1 - fx) + t[(y1 * pw + x1) * 6 + k] * fx) * fy
                        nw[eo + k] = src[so + k * 2] + 0.25f * bil(ew); ns[eo + k] = src[so + k * 2 + 1] + 0.25f * bil(es)
                    }
                }
                ew = nw; es = ns
            }
            return ew to es
        }

        /** Inverse of a row-major 3x3 matrix (identity if singular). */
        fun inverse3(m: FloatArray): FloatArray {
            val a = m[0]; val b = m[1]; val c = m[2]; val d = m[3]; val e = m[4]; val f = m[5]; val g = m[6]; val h = m[7]; val i = m[8]
            val det = a * (e * i - f * h) - b * (d * i - f * g) + c * (d * h - e * g)
            if (abs(det) < 1e-6f) return floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)
            return floatArrayOf((e * i - f * h) / det, (c * h - b * i) / det, (b * f - c * e) / det,
                (f * g - d * i) / det, (a * i - c * g) / det, (c * d - a * f) / det,
                (d * h - e * g) / det, (b * g - a * h) / det, (a * e - b * d) / det)
        }
        fun enc(l: Float): Float { val v = l.coerceIn(0f, 1f); return if (v <= 0.0031308f) v * 12.92f else 1.055f * v.pow(1f / 2.4f) - 0.055f }
        /** sRGB transfer extended above 1 (extended sRGB, as the half-float develop is tagged) */
        fun encX(l: Float): Float { val v = max(l, 0f); return if (v <= 0.0031308f) v * 12.92f else 1.055f * v.pow(1f / 2.4f) - 0.055f }
        private const val HALF_ONE: Short = 0x3C00
        /** The develop's highlight shoulder start (final.frag applies the same curve to the half-float develop). */
        const val SHOULDER_START = SHOULDER
        /** Say of a merged burst's measured colours in a quad whose highest sample is at [top] (share of the range): 1 up
         *  to FADE_FIRST, 0 from CLIP_LO (develop/chgreen.frag has the same). */
        private fun mergedWeight(top: Float): Float { val t = ((CLIP_LO - top) / (CLIP_LO - FADE_FIRST)).coerceIn(0f, 1f); return t * t * (3f - 2f * t) }
        fun dec(c: Float): Float = if (c <= 0.04045f) c / 12.92f else ((c + 0.055f) / 1.055f).pow(2.4f)
    }
}

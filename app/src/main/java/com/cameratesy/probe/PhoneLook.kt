package com.cameratesy.probe

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.sqrt

/**
 * The phone's own look (its JPEG: the colour and brightness you saw on the camera screen), as a low-resolution
 * difference map the editor can add to the RAW develop (COLOR tab, COLOR MATCH: pre = phone, post = RAW develop).
 *
 * Only the large-scale difference is carried over, so the RAW keeps its detail and areas where the two already agree
 * stay as they are; the editor upsamples it guided by the develop's colours (joint bilateral, Kopf et al. 2007) so it
 * does not bleed across edges. The develop is a linear-contrast image the editor finishes with the absolute Provia LUT,
 * so the JPEG is taken through the inverse of that LUT first: after the editor's LUT it is the phone's picture again.
 */
object PhoneLook {

    /** [diff]: phone minus develop and [guide]: develop, both sRGB-encoded rgb, gw x gh cells over the develop. */
    class Map(val w: Int, val h: Int, val diff: FloatArray, val guide: FloatArray, val info: String)

    /**
     * Inverse of a film LUT (its output -> the input giving it). The LUT mixes the channels strongly, so plain Newton from
     * x = target gets lost; each output node is seeded with the input (from a dense 64^3 forward sampling) whose output
     * lands closest, empty nodes (colours the LUT never makes) take a neighbour's seed, then Newton steps with the full
     * 3x3 Jacobian and backtracking refine it.
     */
    /** Provia's inverse, computed once per process (~1 s of Newton iterations; it was recomputed for every RAW shot).
     *  [CameraActivity] starts it in the background when the camera opens. */
    fun proviaInverse(ctx: android.content.Context): CpuLut = proviaInv ?: synchronized(this) {
        proviaInv ?: inverse(FilmSim.cpu(ctx, FilmSim.PROVIA, true)).also { proviaInv = it }
    }
    @Volatile private var proviaInv: CpuLut? = null

    fun inverse(lut: CpuLut): CpuLut {
        val n = CpuLut.N; val nn = n * n * n; val m = 64
        val seed = FloatArray(nn * 3); val best = FloatArray(nn) { Float.MAX_VALUE }; val o = FloatArray(3)
        for (b in 0 until m) for (g in 0 until m) for (r in 0 until m) {
            val x0 = r / (m - 1f); val x1 = g / (m - 1f); val x2 = b / (m - 1f)
            lut.apply(x0, x1, x2, o)
            val qr = Math.round(o[0] * (n - 1)); val qg = Math.round(o[1] * (n - 1)); val qb = Math.round(o[2] * (n - 1))
            val k = (qb * n + qg) * n + qr
            val d0 = o[0] - qr / (n - 1f); val d1 = o[1] - qg / (n - 1f); val d2 = o[2] - qb / (n - 1f)
            val dd = d0 * d0 + d1 * d1 + d2 * d2
            if (dd < best[k]) { best[k] = dd; seed[k * 3] = x0; seed[k * 3 + 1] = x1; seed[k * 3 + 2] = x2 }
        }
        // fill nodes no input reaches from their neighbours
        var filled = BooleanArray(nn) { best[it] < Float.MAX_VALUE }
        while (!filled.all { it }) {
            val nf = filled.copyOf()
            for (k in 0 until nn) {
                if (filled[k]) continue
                val r = k % n; val g = (k / n) % n; val b = k / (n * n)
                for ((dr, dg, db) in NB) {
                    val rr = r + dr; val gg = g + dg; val bb = b + db
                    if (rr < 0 || gg < 0 || bb < 0 || rr >= n || gg >= n || bb >= n) continue
                    val q = (bb * n + gg) * n + rr
                    if (filled[q]) { seed[k * 3] = seed[q * 3]; seed[k * 3 + 1] = seed[q * 3 + 1]; seed[k * 3 + 2] = seed[q * 3 + 2]; nf[k] = true; break }
                }
            }
            filled = nf
        }
        val d = FloatArray(nn * 3); val t = FloatArray(3); val x = FloatArray(3); val xn = FloatArray(3)
        val on = FloatArray(3); val o2 = FloatArray(3); val jac = FloatArray(9)
        for (k in 0 until nn) {
            t[0] = (k % n) / (n - 1f); t[1] = ((k / n) % n) / (n - 1f); t[2] = (k / (n * n)) / (n - 1f)
            x[0] = seed[k * 3]; x[1] = seed[k * 3 + 1]; x[2] = seed[k * 3 + 2]
            lut.apply(x[0], x[1], x[2], o)
            var e = abs(t[0] - o[0]) + abs(t[1] - o[1]) + abs(t[2] - o[2])
            for (it in 0 until 15) {
                for (c in 0..2) {
                    val h = if (x[c] > 0.99f) -0.005f else 0.005f
                    val old = x[c]; x[c] = old + h; lut.apply(x[0], x[1], x[2], o2); x[c] = old
                    for (rI in 0..2) jac[rI * 3 + c] = (o2[rI] - o[rI]) / h + (if (rI == c) 1e-3f else 0f)
                }
                val ji = RawDevelop.inverse3(jac)
                val r0 = t[0] - o[0]; val r1 = t[1] - o[1]; val r2 = t[2] - o[2]
                val dx0 = ji[0] * r0 + ji[1] * r1 + ji[2] * r2; val dx1 = ji[3] * r0 + ji[4] * r1 + ji[5] * r2; val dx2 = ji[6] * r0 + ji[7] * r1 + ji[8] * r2
                if (dx0.isNaN() || dx1.isNaN() || dx2.isNaN()) break
                var al = 1f; var moved = false
                while (al > 1e-3f) {
                    xn[0] = (x[0] + al * dx0).coerceIn(0f, 1f); xn[1] = (x[1] + al * dx1).coerceIn(0f, 1f); xn[2] = (x[2] + al * dx2).coerceIn(0f, 1f)
                    lut.apply(xn[0], xn[1], xn[2], on)
                    val en = abs(t[0] - on[0]) + abs(t[1] - on[1]) + abs(t[2] - on[2])
                    if (en < e) { xn.copyInto(x); on.copyInto(o); e = en; moved = true; break }
                    al *= 0.5f
                }
                if (!moved || e < 1e-4f) break
            }
            d[k * 3] = x[0]; d[k * 3 + 1] = x[1]; d[k * 3 + 2] = x[2]
        }
        return CpuLut(d)
    }

    private val NB = listOf(Triple(1, 0, 0), Triple(-1, 0, 0), Triple(0, 1, 0), Triple(0, -1, 0), Triple(0, 0, 1), Triple(0, 0, -1))

    /** sRGB-encoded rgb (0..1) box-averaged over f x f blocks; [read] fills ARGB rows (x, y, w, h, out) like Bitmap.getPixels. */
    fun boxDown(read: (Int, Int, Int, Int, IntArray) -> Unit, w: Int, h: Int, f: Int): FloatArray {
        val gw = w / f; val gh = h / f; val out = FloatArray(gw * gh * 3); val rows = IntArray(w * f)
        for (gy in 0 until gh) {
            read(0, gy * f, w, f, rows)
            for (gx in 0 until gw) {
                var r = 0; var g = 0; var b = 0
                for (j in 0 until f) for (i in 0 until f) {
                    val c = rows[j * w + gx * f + i]; r += (c shr 16) and 255; g += (c shr 8) and 255; b += c and 255
                }
                val k = 1f / (f * f * 255f); val o = (gy * gw + gx) * 3
                out[o] = r * k; out[o + 1] = g * k; out[o + 2] = b * k
            }
        }
        return out
    }

    /** Cells [a] ([w] x [h] rgb) turned [rot] degrees clockwise (a multiple of 90). */
    fun turn(a: FloatArray, w: Int, h: Int, rot: Int): FloatArray {
        if (rot == 0) return a
        val nw = if (rot == 180) w else h; val nh = if (rot == 180) h else w; val o = FloatArray(a.size)
        for (y in 0 until nh) for (x in 0 until nw) {
            val sx = when (rot) { 90 -> y; 180 -> w - 1 - x; else -> w - 1 - y }; val sy = when (rot) { 90 -> h - 1 - x; 180 -> h - 1 - y; else -> x }
            for (c in 0..2) o[(y * nw + x) * 3 + c] = a[(sy * w + sx) * 3 + c]
        }
        return o
    }

    /** Pixels per cell side for a [w] x [h] picture: at most 384 cells along the long side. */
    fun cell(w: Int, h: Int) = max(1, (max(w, h) + 383) / 384)

    private fun lum(a: FloatArray) = FloatArray(a.size / 3) { 0.2126f * a[it * 3] + 0.7152f * a[it * 3 + 1] + 0.0722f * a[it * 3 + 2] }

    /** Develop cell centre (x, y) of a gw x gh grid -> JPEG grid position, for fit p = (scale, radial, shift x, shift y). */
    private fun map(x: Float, y: Float, gw: Int, gh: Int, bw: Int, bh: Int, p: FloatArray, out: FloatArray) {
        val rd = 0.5f * sqrt((gw * gw + gh * gh).toFloat())
        val px = (x + 0.5f - 0.5f * gw) / rd; val py = (y + 0.5f - 0.5f * gh) / rd
        val m = p[0] * (1 + p[1] * (px * px + py * py))
        out[0] = 0.5f * bw + (px * m + p[2]) * rd * bw / gw - 0.5f
        out[1] = 0.5f * bh + (py * m + p[3]) * rd * bh / gh - 0.5f
    }

    private fun bilin(a: FloatArray, w: Int, h: Int, ch: Int, c: Int, x: Float, y: Float): Float {
        val xx = x.coerceIn(0f, w - 1.001f); val yy = y.coerceIn(0f, h - 1.001f)
        val x0 = xx.toInt(); val y0 = yy.toInt(); val fx = xx - x0; val fy = yy - y0
        fun v(i: Int, j: Int) = a[((y0 + j) * w + x0 + i) * ch + c]
        return (v(0, 0) * (1 - fx) + v(1, 0) * fx) * (1 - fy) + (v(0, 1) * (1 - fx) + v(1, 1) * fx) * fy
    }

    /** Normalised cross-correlation of develop luma [a] with JPEG luma [b] under fit [p] (tones differ; NCC does not care). */
    private fun ncc(a: FloatArray, gw: Int, gh: Int, b: FloatArray, bw: Int, bh: Int, p: FloatArray): Float {
        val q = FloatArray(2)
        var n = 0; var sa = 0.0; var sb = 0.0; var sab = 0.0; var saa = 0.0; var sbb = 0.0
        for (y in 0 until gh) for (x in 0 until gw) {
            map(x.toFloat(), y.toFloat(), gw, gh, bw, bh, p, q)
            if (q[0] < 0 || q[1] < 0 || q[0] > bw - 1.001f || q[1] > bh - 1.001f) continue
            val va = a[y * gw + x].toDouble(); val vb = bilin(b, bw, bh, 1, 0, q[0], q[1]).toDouble()
            n++; sa += va; sb += vb; sab += va * vb; saa += va * va; sbb += vb * vb
        }
        return correlation(n.toDouble(), sa, sb, sab, saa, sbb)
    }

    /** Correlation from the sums over [n] cells of a, b, ab, aa, bb; -1 with too little to go by. */
    fun correlation(n: Double, sa: Double, sb: Double, sab: Double, saa: Double, sbb: Double): Float {
        if (n < 100) return -1f
        val cov = sab / n - sa / n * (sb / n); val va = saa / n - (sa / n) * (sa / n); val vb = sbb / n - (sb / n) * (sb / n)
        return if (va <= 1e-9 || vb <= 1e-9) -1f else (cov / sqrt(va * vb)).toFloat()
    }

    /** Below this the JPEG does not line up with the develop. */
    const val MIN_CORRELATION = 0.6f

    /** Brightness (sRGB-encoded luma) from which the phone's highlights give way to the develop's, and where they are all the develop's. */
    private const val HL_FROM = 0.80f
    private const val HL_FULL = 0.97f

    /**
     * Where the phone's JPEG is blown it has no picture to offer - only white, which painted over the windows and lamps the
     * RAW was under-exposed to keep. Its brightness is followed up to [HL_FROM]; from there the develop's own highlights
     * carry on: [t] rises from the develop level the phone shows at HL_FROM (so nothing jumps) to white at the
     * develop's brightest, in the develop's colours. What is blown in the RAW as well still ends up white.
     * [diff] is changed in place.
     */
    fun keepHighlights(diff: FloatArray, dev: FloatArray) {
        val n = dev.size / 3; val d = lum(dev); val ph = FloatArray(n) { val i = it * 3; 0.2126f * (dev[i] + diff[i]) + 0.7152f * (dev[i + 1] + diff[i + 1]) + 0.0722f * (dev[i + 2] + diff[i + 2]) }
        if (ph.none { it > HL_FROM }) return
        val knee = (0 until n).filter { abs(ph[it] - HL_FROM) < 0.05f }.map { d[it] }.sorted()
        val top = d.copyOf().also { it.sort() }[((n - 1) * 0.998f).toInt()].coerceIn(0.2f, 1f)
        val dk = (if (knee.size >= 20) knee[knee.size / 2] else HL_FROM * top).coerceIn(0.1f, 0.9f * top)
        for (k in 0 until n) {
            if (ph[k] <= HL_FROM || d[k] < 1e-3f) continue
            val t = if (d[k] < dk) HL_FROM * d[k] / dk else HL_FROM + (1f - HL_FROM) * ((d[k] - dk) / (top - dk)).coerceAtMost(1f)
            if (t >= ph[k]) continue
            val x = ((ph[k] - HL_FROM) / (HL_FULL - HL_FROM)).coerceIn(0f, 1f); val w = x * x * (3f - 2f * x)
            for (c in 0..2) { val i = k * 3 + c; diff[i] += w * (dev[i] * (t / d[k] - 1f) - diff[i]) }
        }
    }

    /** The finished map, with its log line: fit [p] at correlation [best]. [keep]: false only to compare the GPU's difference with the CPU's. */
    fun map(gw: Int, gh: Int, diff: FloatArray, dev: FloatArray, p: FloatArray, best: Float, keep: Boolean = true): Map {
        if (keep) keepHighlights(diff, dev)
        var sum = 0.0
        for (i in 0 until gw * gh) sum += max(abs(diff[i * 3]), max(abs(diff[i * 3 + 1]), abs(diff[i * 3 + 2])))
        return Map(gw, gh, diff, dev, String.format(java.util.Locale.US, "phone look %dx%d · scale %.4f radial %+.4f shift %+.4f/%+.4f correlation %.3f · mean difference %.3f",
            gw, gh, p[0], p[1], p[2], p[3], best, sum / (gw * gh)))
    }

    /**
     * [dev]: the develop, gw x gh cells (sRGB-encoded rgb, [boxDown]). [jpg]: the phone's JPEG upright, box-averaged to
     * about the same scale (bw x bh, same layout). The JPEG is registered to the develop (scale, radial distortion,
     * shift: the ISP's crop and distortion correction differ a little from the RAW's), taken through [inv], and the
     * difference is smoothed among cells of similar colour. Null if the two do not line up (correlation < 0.6).
     */
    fun build(dev: FloatArray, gw: Int, gh: Int, jpg: FloatArray, bw: Int, bh: Int, inv: CpuLut, keep: Boolean = true): Map? {
        val a = lum(dev); val b = lum(jpg)
        val p = floatArrayOf(1f, 0f, 0f, 0f)
        var best = ncc(a, gw, gh, b, bw, bh, p)
        val st = floatArrayOf(0.02f, 0.02f, 0.01f, 0.01f)
        var evals = 0
        while (st.any { it >= 0.0002f } && evals < 600) {
            for (i in 0..3) {
                if (st[i] < 0.0002f) continue
                var moved = false
                for (sg in intArrayOf(1, -1)) {
                    val old = p[i]; p[i] = old + sg * st[i]
                    val v = ncc(a, gw, gh, b, bw, bh, p); evals++
                    if (v > best) { best = v; moved = true; break } else p[i] = old
                }
                if (!moved) st[i] *= 0.5f
            }
        }
        if (best < MIN_CORRELATION) return null
        // phone colour per develop cell, into the develop's (pre-Provia) encoding
        val n = gw * gh; val raw = FloatArray(n * 3); val q = FloatArray(2); val o = FloatArray(3)
        for (y in 0 until gh) for (x in 0 until gw) {
            map(x.toFloat(), y.toFloat(), gw, gh, bw, bh, p, q)
            inv.apply(bilin(jpg, bw, bh, 3, 0, q[0], q[1]), bilin(jpg, bw, bh, 3, 1, q[0], q[1]), bilin(jpg, bw, bh, 3, 2, q[0], q[1]), o)
            val i = (y * gw + x) * 3
            for (c in 0..2) raw[i + c] = o[c] - dev[i + c]
        }
        // cross-bilateral smoothing (5x5, guided by the develop): residual misregistration at edges averages out
        val diff = FloatArray(n * 3)
        for (y in 0 until gh) for (x in 0 until gw) {
            val i = (y * gw + x) * 3
            var w0 = 0f; var d0 = 0f; var d1 = 0f; var d2 = 0f
            for (j in -2..2) for (k in -2..2) {
                val yy = y + j; val xx = x + k
                if (yy < 0 || xx < 0 || yy >= gh || xx >= gw) continue
                val m = (yy * gw + xx) * 3
                val dr = dev[m] - dev[i]; val dg = dev[m + 1] - dev[i + 1]; val db = dev[m + 2] - dev[i + 2]
                val w = exp(-(j * j + k * k) / 4.5f - (dr * dr + dg * dg + db * db) * 60f)
                w0 += w; d0 += w * raw[m]; d1 += w * raw[m + 1]; d2 += w * raw[m + 2]
            }
            diff[i] = d0 / w0; diff[i + 1] = d1 / w0; diff[i + 2] = d2 / w0
        }
        return map(gw, gh, diff, dev, p, best, keep)
    }
}

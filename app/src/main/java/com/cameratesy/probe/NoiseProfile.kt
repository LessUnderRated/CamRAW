package com.cameratesy.probe

import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Sensor-noise profile of a photo, so the renderer can put the same grain back where it blurs the photo.
 *
 * A real lens defocuses the scene *before* the sensor: the background is smooth and the sensor's grain is the same
 * everywhere. Blurring a noisy photo instead wipes its grain out of the background, so the texture of the noise
 * changes with depth. Google's portrait mode adds measured noise back to the defocused regions for this reason
 * (Wadhwa et al. 2018, "Synthetic Depth-of-Field with a Single-Camera Mobile Phone", sec. 6).
 *
 * Measurement follows AV1 film-grain estimation (libaom noise model / regrain): flat blocks only, each block's mean and
 * slope (best-fit plane) removed, grain strength per brightness level, and the grain's spatial correlation (its size).
 *  - luma Y and chroma (B-Y, R-Y) on the sRGB-encoded values the photo stores (where the renderer adds it back)
 *  - flat = within a few times the flattest tenth of the blocks at that brightness (regrain's "loosely flat")
 *  - correlation: lag-1 autocorrelation of the residuals, variance-weighted over the blocks, turned into the sigma of the
 *    Gaussian filter (5x5, as the shader draws it) through an exact model of what the plane fit does to correlated
 *    grain ([blockModel]); the same model corrects the strength, which the fit also eats into
 */
object NoiseProfile {
    const val BINS = 8
    private const val B = 16                // block size
    const val MAX_SIZE = 3f

    /** [y] luma grain sd per brightness bin, [c] chroma grain sd, [ySize]/[cSize] Gaussian sigma (px) of the grain. */
    class P(val y: FloatArray, val c: Float, val ySize: Float, val cSize: Float) {
        val any get() = y.any { it > 0.002f } || c > 0.002f
        override fun toString() = "Y " + y.joinToString(" ") { "%.4f".format(it) } + " size %.2f | C %.4f size %.2f".format(ySize, c, cSize)
    }
    val NONE = P(FloatArray(BINS), 0f, 0f, 0f)

    /** Reads a [w]x[h] ARGB region at ([x], [y]) into [out] (so a big Bitmap never has to be copied whole). */
    fun interface Source { fun read(x: Int, y: Int, w: Int, h: Int, out: IntArray) }

    fun estimate(px: IntArray, w: Int, h: Int, maxBlocks: Int = 24_000) =
        estimate(Source { x, y, bw, bh, out -> for (j in 0 until bh) System.arraycopy(px, (y + j) * w + x, out, j * bw, bw) }, w, h, maxBlocks)

    private class Blk(val mean: Float, val vy: Float, val vc: Float, val cy: Float, val cc: Float)

    fun estimate(src: Source, w: Int, h: Int, maxBlocks: Int = 24_000): P {
        if (w < 4 * B || h < 4 * B) return NONE
        val nb = (w / B) * (h / B)
        val stride = max(1, sqrt(nb.toDouble() / maxBlocks).toInt())
        val buf = IntArray(B * B)
        val ly = FloatArray(B * B); val lb = FloatArray(B * B); val lr = FloatArray(B * B)
        val bins = Array(BINS) { ArrayList<Blk>() }
        var by = 0
        while ((by + 1) * B <= h) {
            var bx = 0
            while ((bx + 1) * B <= w) {
                src.read(bx * B, by * B, B, B, buf)
                var mn = 1f; var mx = 0f
                for (i in 0 until B * B) {
                    val c = buf[i]; val r = ((c shr 16) and 255) / 255f; val g = ((c shr 8) and 255) / 255f; val b = (c and 255) / 255f
                    val y = 0.2126f * r + 0.7152f * g + 0.0722f * b
                    ly[i] = y; lb[i] = b - y; lr[i] = r - y
                    mn = min(mn, min(r, min(g, b))); mx = max(mx, max(r, max(g, b)))
                }
                // clipped or crushed blocks hold no measurable grain
                if (mn > 0.01f && mx < 0.985f) {
                    val mean = ly.average().toFloat()
                    val (vy, cy) = residual(ly); val (vb, cb) = residual(lb); val (vr, cr) = residual(lr)
                    val vc = 0.5f * (vb + vr)
                    bins[min(BINS - 1, (mean * BINS).toInt())] += Blk(mean, vy, vc, cy, if (vc > 0f) (vb * cb + vr * cr) / (vb + vr) else 0f)
                }
                bx += stride
            }
            by += stride
        }
        val sy = FloatArray(BINS) { -1f }
        var cSum = 0.0; var cW = 0.0; var ySz = 0.0; var yW = 0.0; var cSz = 0.0; var ccW = 0.0
        for (b in 0 until BINS) {
            val l = bins[b]; if (l.size < 40) continue
            val flat = flatOnly(l) { it.vy }
            sy[b] = sqrt(median(flat.map { it.vy }))
            for (k in flat) { ySz += k.cy * k.vy; yW += k.vy }
            val flatC = flatOnly(l) { it.vc }
            val vcMed = median(flatC.map { it.vc })
            cSum += vcMed * flatC.size; cW += flatC.size
            for (k in flatC) { cSz += k.cc * k.vc; ccW += k.vc }
        }
        if (sy.all { it < 0f }) return NONE
        fill(sy)
        val yS = sizeOf(if (yW > 0) (ySz / yW).toFloat() else 0f); val cS = sizeOf(if (ccW > 0) (cSz / ccW).toFloat() else 0f)
        val fy = sqrt(varFix(yS))
        for (b in sy.indices) sy[b] *= fy
        val c = if (cW > 0) sqrt(cSum / cW * varFix(cS)).toFloat() else 0f
        return P(sy, c, yS, cS)
    }

    /** Blocks within 3x the flattest tenth (texture inflates the rest). */
    private inline fun flatOnly(l: List<Blk>, v: (Blk) -> Float): List<Blk> {
        val s = l.map(v).sorted(); val lim = 3f * max(s[s.size / 10], 1e-7f)
        return l.filter { v(it) <= lim }
    }

    private fun median(v: List<Float>): Float { if (v.isEmpty()) return 0f; val s = v.sorted(); return s[s.size / 2] }

    /**
     * Removes the block's best-fit plane; returns (variance, lag-1 autocorrelation) of what is left, with the
     * variance corrected for the 3 fitted parameters.
     */
    private fun residual(v: FloatArray): Pair<Float, Float> {
        // plane a + bx*x + by*y on centred coordinates (orthogonal, so the fit is three sums)
        var s = 0f; var sx = 0f; var syy = 0f
        val c = (B - 1) / 2f
        var xx = 0f
        for (j in 0 until B) for (i in 0 until B) { val t = v[j * B + i]; s += t; sx += t * (i - c); syy += t * (j - c); xx += (i - c) * (i - c) }
        val a = s / (B * B); val bxk = sx / xx; val byk = syy / xx
        val r = FloatArray(B * B)
        var p = 0f
        for (j in 0 until B) for (i in 0 until B) { val e = v[j * B + i] - a - bxk * (i - c) - byk * (j - c); r[j * B + i] = e; p += e * e }
        if (p <= 0f) return 0f to 0f
        var cx = 0f; var cy = 0f
        for (j in 0 until B) for (i in 0 until B - 1) cx += r[j * B + i] * r[j * B + i + 1]
        for (j in 0 until B - 1) for (i in 0 until B) cy += r[j * B + i] * r[(j + 1) * B + i]
        val n = B * B
        // lag sums have B*(B-1) terms vs n for the power
        val rho = 0.5f * (cx + cy) / (B * (B - 1)) / (p / n)
        return p / (n - 3) to rho
    }

    /**
     * What a block measures from grain of size [sigma] (unit variance, drawn with the shader's 5x5 Gaussian):
     * (expected residual power after the plane fit, expected lag-1 rho as [residual] computes it). Removing each
     * block's plane also removes part of correlated grain, so both read low unless corrected through this model:
     * residual covariance is (I-H) C (I-H), H the projection onto {1, x, y}.
     */
    fun blockModel(sigma: Float): Pair<Float, Float> {
        val k = kernel(sigma); val r = k.size / 2
        val c1 = DoubleArray(B) { d -> if (d > 2 * r) 0.0 else (0 until k.size - d).sumOf { (k[it] * k[it + d]).toDouble() } }
        val n = B * B; val c = (B - 1) / 2.0
        fun cov(a: Int, b: Int) = c1[kotlin.math.abs(a % B - b % B)] * c1[kotlin.math.abs(a / B - b / B)]
        val u = arrayOf(DoubleArray(n) { 1.0 }, DoubleArray(n) { it % B - c }, DoubleArray(n) { it / B - c })
        val nu = DoubleArray(3) { j -> u[j].sumOf { it * it } }
        val v = Array(3) { j -> DoubleArray(n) { a -> (0 until n).sumOf { b -> cov(a, b) * u[j][b] } } }
        val g = Array(3) { i -> DoubleArray(3) { j -> (0 until n).sumOf { u[i][it] * v[j][it] } } }
        val tr = n - (0 until 3).sumOf { g[it][it] / nu[it] }
        val pairs = ArrayList<IntArray>()
        for (j in 0 until B) for (i in 0 until B - 1) { pairs += intArrayOf(j * B + i, j * B + i + 1); pairs += intArrayOf(i * B + j, (i + 1) * B + j) }
        var lag = 0.0
        for ((a, b) in pairs.map { it[0] to it[1] }) {
            var m = cov(a, b)
            for (i in 0 until 3) {
                m -= (u[i][a] * v[i][b] + v[i][a] * u[i][b]) / nu[i]
                for (j in 0 until 3) m += u[i][a] * g[i][j] * u[j][b] / (nu[i] * nu[j])
            }
            lag += m
        }
        return tr.toFloat() to (0.5 * lag / (B * (B - 1)) / (tr / n)).toFloat()
    }

    private val modelCache = HashMap<Int, Pair<Float, Float>>()
    private fun model(sigma: Float) = synchronized(modelCache) { modelCache.getOrPut((sigma * 200).toInt()) { blockModel((sigma * 200).toInt() / 200f) } }

    /** Grain size (Gaussian sigma, px; 0 = white) whose block-measured lag-1 correlation is [rho]. */
    fun sizeOf(rho: Float): Float {
        if (rho <= model(0.4f).second) return 0f
        var lo = 0.4f; var hi = MAX_SIZE
        if (rho >= model(hi).second) return hi
        repeat(14) { val m = 0.5f * (lo + hi); if (model(m).second < rho) lo = m else hi = m }
        return 0.5f * (lo + hi)
    }

    /** Factor from the (n-3)-normalised block variance to the grain's true variance at [size]. */
    private fun varFix(size: Float) = (B * B - 3) / model(size).first

    /** 1D Gaussian of [sigma] px (radius 3 sigma), scaled so filtered unit white noise keeps unit variance. 0 = identity. */
    fun kernel(sigma: Float): FloatArray {
        if (sigma < 0.3f) return floatArrayOf(1f)
        val r = kotlin.math.ceil(3f * sigma).toInt()
        val k = FloatArray(2 * r + 1) { val d = (it - r).toFloat(); kotlin.math.exp(-d * d / (2f * sigma * sigma)) }
        val n = sqrt(k.sumOf { (it * it).toDouble() }).toFloat()
        for (i in k.indices) k[i] /= n
        return k
    }

    /** Periodic [n]x[n] grain: unit-variance Gaussian, R = luma, G = B-Y, B = R-Y, stored as 128 + 32 v (+-4 sd). */
    fun tile(p: P, n: Int = 512, seed: Long = 0x5eed): IntArray {
        val rnd = java.util.Random(seed)
        fun field(sigma: Float): FloatArray {
            val k = kernel(sigma); val r = k.size / 2
            val a = FloatArray(n * n) { rnd.nextGaussian().toFloat() }
            if (r == 0) return a
            val t = FloatArray(n * n)
            for (y in 0 until n) for (x in 0 until n) { var s = 0f; for (i in k.indices) s += k[i] * a[y * n + Math.floorMod(x + i - r, n)]; t[y * n + x] = s }
            for (y in 0 until n) for (x in 0 until n) { var s = 0f; for (i in k.indices) s += k[i] * t[Math.floorMod(y + i - r, n) * n + x]; a[y * n + x] = s }
            return a
        }
        val fy = field(p.ySize); val fb = field(p.cSize); val fr = field(p.cSize)
        fun q(v: Float) = (128f + 32f * v).toInt().coerceIn(0, 255)
        return IntArray(n * n) { (0xFF shl 24) or (q(fy[it]) shl 16) or (q(fb[it]) shl 8) or q(fr[it]) }
    }

    private fun fill(s: FloatArray) {
        for (b in s.indices) if (s[b] < 0f) {
            var d = 1
            while (true) {
                val lo = b - d; val hi = b + d
                if (lo >= 0 && s[lo] >= 0f) { s[b] = s[lo]; break }
                if (hi < s.size && s[hi] >= 0f) { s[b] = s[hi]; break }
                d++
            }
        }
    }
}

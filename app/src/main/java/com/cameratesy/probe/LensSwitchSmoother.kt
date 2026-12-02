package com.cameratesy.probe

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin

/**
 * Keeps zooming across physical lenses visually continuous (after Qualcomm's seamless-zoom approach:
 * fade a spatial alignment and a photometric alignment between the two cameras' images):
 *  - photometric: per-channel levels are low-pass filtered (tau ~0.35 s); each frame gets gain = smoothed/current,
 *    so a lens switch (or AE jump) eases in at the previous brightness/colour instead of popping;
 *  - spatial: on a switch, phase correlation between the last old-lens thumbnail and the new one gives the
 *    offset; the new frames are shifted to line up, then the shift decays to 0 (~0.45 s, ease-out);
 *  - a short crossfade (~150 ms) from the last old-lens frame hides the hand-over hitch.
 * All inputs are 64x48 luma/RGB thumbnails read back from the GPU each frame.
 */
class LensSwitchSmoother {
    companion object { const val TW = 64; const val TH = 48 }

    private val smooth = floatArrayOf(-1f, -1f, -1f)
    private val history = ArrayDeque<FloatArray>()        // recent luma thumbnails (newest last)
    private var lastNs = 0L
    private var shiftX = 0f; private var shiftY = 0f       // uv
    private var shiftStart = 0L
    private var fadeStart = 0L
    @Volatile private var switchPending = false

    val gain = floatArrayOf(1f, 1f, 1f)
    val shift = floatArrayOf(0f, 0f)
    var oldMix = 0f; private set
    /** true on the frame a switch was detected: caller should freeze the previous ring frame for the crossfade. */
    var switchedThisFrame = false; private set

    fun notifySwitch() { switchPending = true }

    /** [rgba] = TW*TH*4 bytes (row 0 = top). Updates gain/shift/oldMix for the frame being written. */
    fun update(rgba: ByteArray, now: Long) {
        val dt = if (lastNs == 0L) 0.016f else ((now - lastNs) / 1e9f).coerceIn(0.001f, 0.2f); lastNs = now
        val mean = FloatArray(3); val luma = FloatArray(TW * TH)
        for (i in 0 until TW * TH) {
            val r = (rgba[i * 4].toInt() and 255) / 255f; val g = (rgba[i * 4 + 1].toInt() and 255) / 255f; val b = (rgba[i * 4 + 2].toInt() and 255) / 255f
            mean[0] += r; mean[1] += g; mean[2] += b; luma[i] = 0.299f * r + 0.587f * g + 0.114f * b
        }
        for (c in 0..2) mean[c] = maxOf(mean[c] / (TW * TH), 0.01f)

        // photometric: low-pass levels, gain toward the smoothed level
        val a = 1f - exp(-dt / 0.35f)
        for (c in 0..2) {
            if (smooth[c] < 0f) smooth[c] = mean[c]
            smooth[c] += (mean[c] - smooth[c]) * a
            gain[c] = (smooth[c] / mean[c]).coerceIn(0.55f, 1.8f)
        }

        // spatial: on a switch, align the new lens to the old one, then glide back
        switchedThisFrame = false
        if (switchPending && history.isNotEmpty()) {
            switchPending = false
            // the hand-over frame: the biggest change among the last few thumbnails
            val old = history.maxByOrNull { mad(it, luma) } ?: history.last()
            val (dx, dy) = phaseCorrelate(old, luma)
            if (abs(dx) < TW * 0.25f && abs(dy) < TH * 0.25f) { shiftX = dx / TW; shiftY = dy / TH; shiftStart = now }
            fadeStart = now; switchedThisFrame = true
        }
        val ts = ((now - shiftStart) / 1e9f / 0.45f).coerceIn(0f, 1f)
        val k = if (shiftStart == 0L) 0f else (1f - ts) * (1f - ts) * (1f - ts)    // ease-out
        shift[0] = shiftX * k; shift[1] = shiftY * k
        val tf = ((now - fadeStart) / 1e9f / 0.15f).coerceIn(0f, 1f)
        oldMix = if (fadeStart == 0L) 0f else 1f - tf

        history.addLast(luma); while (history.size > 4) history.removeFirst()
    }

    private fun mad(a: FloatArray, b: FloatArray): Float { var s = 0f; for (i in a.indices) s += abs(a[i] - b[i]); return s }

    /** Displacement (px, thumbnail space) of [b] relative to [a] via phase correlation on a 64x64 padded grid. */
    private fun phaseCorrelate(a: FloatArray, b: FloatArray): Pair<Float, Float> {
        val n = 64
        val ar = FloatArray(n * n); val ai = FloatArray(n * n); val br = FloatArray(n * n); val bi = FloatArray(n * n)
        var ma = 0f; var mb = 0f; for (i in a.indices) { ma += a[i]; mb += b[i] }; ma /= a.size; mb /= b.size
        for (y in 0 until TH) for (x in 0 until TW) {
            val w = (0.5f - 0.5f * cos(2 * PI * x / (TW - 1)).toFloat()) * (0.5f - 0.5f * cos(2 * PI * y / (TH - 1)).toFloat())
            ar[y * n + x] = (a[y * TW + x] - ma) * w; br[y * n + x] = (b[y * TW + x] - mb) * w
        }
        fft2(ar, ai, n, false); fft2(br, bi, n, false)
        // cross-power spectrum B * conj(A) normalised -> peak at the displacement of b relative to a
        for (i in 0 until n * n) {
            val re = br[i] * ar[i] + bi[i] * ai[i]; val im = bi[i] * ar[i] - br[i] * ai[i]
            val m = maxOf(kotlin.math.sqrt(re * re + im * im), 1e-9f)
            ar[i] = re / m; ai[i] = im / m
        }
        fft2(ar, ai, n, true)
        var best = 0; for (i in 1 until n * n) if (ar[i] > ar[best]) best = i
        val px = best % n; val py = best / n
        fun sub(c: Float, l: Float, r: Float): Float { val d = l - 2 * c + r; return if (abs(d) < 1e-9f) 0f else 0.5f * (l - r) / d }
        val c = ar[best]
        val fx = px + sub(c, ar[py * n + (px - 1 + n) % n], ar[py * n + (px + 1) % n])
        val fy = py + sub(c, ar[((py - 1 + n) % n) * n + px], ar[((py + 1) % n) * n + px])
        return (if (fx > n / 2) fx - n else fx) to (if (fy > n / 2) fy - n else fy)
    }

    private fun fft2(re: FloatArray, im: FloatArray, n: Int, inv: Boolean) {
        val tr = FloatArray(n); val ti = FloatArray(n)
        for (y in 0 until n) { for (x in 0 until n) { tr[x] = re[y * n + x]; ti[x] = im[y * n + x] }; fft(tr, ti, inv); for (x in 0 until n) { re[y * n + x] = tr[x]; im[y * n + x] = ti[x] } }
        for (x in 0 until n) { for (y in 0 until n) { tr[y] = re[y * n + x]; ti[y] = im[y * n + x] }; fft(tr, ti, inv); for (y in 0 until n) { re[y * n + x] = tr[y]; im[y * n + x] = ti[y] } }
    }

    /** In-place radix-2 FFT. */
    private fun fft(re: FloatArray, im: FloatArray, inv: Boolean) {
        val n = re.size; var j = 0
        for (i in 1 until n) { var bit = n shr 1; while (j and bit != 0) { j = j xor bit; bit = bit shr 1 }; j = j xor bit
            if (i < j) { var t = re[i]; re[i] = re[j]; re[j] = t; t = im[i]; im[i] = im[j]; im[j] = t } }
        var len = 2
        while (len <= n) {
            val ang = 2 * PI / len * (if (inv) 1 else -1); val wr = cos(ang).toFloat(); val wi = sin(ang).toFloat()
            var i = 0
            while (i < n) {
                var cr = 1f; var ci = 0f
                for (k in 0 until len / 2) {
                    val ur = re[i + k]; val ui = im[i + k]
                    val vr = re[i + k + len / 2] * cr - im[i + k + len / 2] * ci; val vi = re[i + k + len / 2] * ci + im[i + k + len / 2] * cr
                    re[i + k] = ur + vr; im[i + k] = ui + vi; re[i + k + len / 2] = ur - vr; im[i + k + len / 2] = ui - vi
                    val nr = cr * wr - ci * wi; ci = cr * wi + ci * wr; cr = nr
                }
                i += len
            }
            len = len shl 1
        }
    }
}

package com.cameratesy.probe

import kotlin.math.PI
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Light sources for lens flare: connected regions of the bright pass's "point source" map (alpha: a near-clipped spot
 * brighter than its surroundings, see bright.frag), any size from a street light to the sun. Each gives its position,
 * size and colour; the flare (ghosts, halo), sunstar, streak and veiling glare are then drawn per source - as real
 * flare is: images of each source through the lens (Zeiss, Blahnik & Voelker, "Reduction of reflections").
 *
 * A clipped source says nothing of its real brightness (the sun is ~2*10^5 x the sky): its energy is assumed to grow
 * with its area, and the flare sliders set how strong the lens' reflections are.
 */
/** A uniform array of [n]-component vectors (vec3 / vec4 arrays in the shaders). */
class UArr(val n: Int, val v: FloatArray)

object FlareSources {
    /** Position (uv of the frame texture), radius (fraction of the long side), area (share of the
     *  frame), colour (brightest channel 1) and peak strength. */
    class Src(val x: Float, val y: Float, val radius: Float, val area: Float, val r: Float, val g: Float, val b: Float, val peak: Float)

    /** [rgba]: the bright pass read back (w x h, rows as glReadPixels returns them). Positions come out in the texture's
     *  own (u, v) - what the shaders compare them with. That is the image's top-down y in the editor (Bitmaps upload
     *  row 0 = top) and bottom-up in the live camera texture; flipping here put every editor light at the wrong height. */
    fun find(rgba: FloatArray, w: Int, h: Int, max: Int = 6): List<Src> {
        val n = w * h
        val lab = IntArray(n)
        val out = ArrayList<Src>()
        val stack = IntArray(n)
        var next = 1
        for (start in 0 until n) {
            if (lab[start] != 0 || rgba[start * 4 + 3] < THRESH) continue
            // flood fill (4-neighbour)
            var sp = 0; stack[sp++] = start; lab[start] = next
            var sw = 0.0; var sx = 0.0; var sy = 0.0; var sr = 0.0; var sg = 0.0; var sb = 0.0; var cnt = 0; var peak = 0f
            while (sp > 0) {
                val i = stack[--sp]; val x = i % w; val y = i / w
                val a = rgba[i * 4 + 3]
                sw += a; sx += a * (x + 0.5); sy += a * (y + 0.5); cnt++; peak = max(peak, a)
                sr += rgba[i * 4] * a; sg += rgba[i * 4 + 1] * a; sb += rgba[i * 4 + 2] * a
                if (x > 0) { val j = i - 1; if (lab[j] == 0 && rgba[j * 4 + 3] >= THRESH) { lab[j] = next; stack[sp++] = j } }
                if (x < w - 1) { val j = i + 1; if (lab[j] == 0 && rgba[j * 4 + 3] >= THRESH) { lab[j] = next; stack[sp++] = j } }
                if (y > 0) { val j = i - w; if (lab[j] == 0 && rgba[j * 4 + 3] >= THRESH) { lab[j] = next; stack[sp++] = j } }
                if (y < h - 1) { val j = i + w; if (lab[j] == 0 && rgba[j * 4 + 3] >= THRESH) { lab[j] = next; stack[sp++] = j } }
            }
            next++
            val cx = (sx / sw).toFloat() / w; val cy = (sy / sw).toFloat() / h
            val m = max(1e-6, max(sr, max(sg, sb)))
            // area: summed coverage (alpha = share of each texel the light covers), resolution-independent
            val cov = sw.toFloat()
            val area = cov / n
            out += Src(cx, cy, sqrt(cov / PI.toFloat()) / max(w, h), area,
                (sr / m).toFloat().coerceIn(0.05f, 1f), (sg / m).toFloat().coerceIn(0.05f, 1f), (sb / m).toFloat().coerceIn(0.05f, 1f), peak)
        }
        return out.sortedByDescending { it.area }.take(max)
    }

    /** Uniform arrays for the shaders: uSrc[i] = (x, y, radius, energy), uSrcCol[i] = rgb. */
    fun uniforms(src: List<Src>, maxN: Int = 6): Triple<Int, FloatArray, FloatArray> {
        val a = FloatArray(maxN * 4); val c = FloatArray(maxN * 3)
        src.take(maxN).forEachIndexed { i, s ->
            a[i * 4] = s.x; a[i * 4 + 1] = s.y; a[i * 4 + 2] = max(s.radius, 0.002f)
            // energy: grows with the source's area (relative to a 1%-of-the-long-side light), saturating for huge blobs; the
            // area already sums each texel's coverage, so a partly covered texel isn't counted twice through the peak
            a[i * 4 + 3] = min(40f, (s.radius / 0.01f).let { it * it })
            c[i * 3] = s.r; c[i * 3 + 1] = s.g; c[i * 3 + 2] = s.b
        }
        return Triple(min(src.size, maxN), a, c)
    }

    private const val THRESH = 0.35f
    private fun smooth(a: Float, b: Float, x: Float): Float { val t = ((x - a) / (b - a)).coerceIn(0f, 1f); return t * t * (3f - 2f * t) }

    /**
     * The lens' ghosts: a fixed table per lens (seeded by its id), as each real lens has its own surface pairs. Each
     * ghost sits at m * (source - centre) from the centre (paraxial, Lee & Eisemann 2013), always one near m = -1 (the
     * point-mirrored spot that dominates phone flare), the rest unevenly spaced. Size: aperture-shaped discs, a fraction
     * of the frame at f/2.8, scaling as 1/N (so they shrink and brighten when stopping down). Colour: coating residual
     * reflection - multicoat green / magenta / amber / blue, single coat mostly magenta-purple (Zeiss: MgF2 reflects
     * red and blue). Returns (uGhost[i] = m, size, weight, ring) and uGhostCol[i].
     */
    fun ghosts(lensId: String, count: Int, halo: Float, coat: Float, fNumber: Float, maxN: Int = 10, haloColor: FloatArray? = null): Triple<Int, FloatArray, FloatArray> {
        var seed = lensId.hashCode().toLong() xor 0x5DEECE66DL
        fun rnd(): Float { seed = (seed * 6364136223846793005L + 1442695040888963407L); return ((seed ushr 33) and 0xFFFFFF).toFloat() / 0xFFFFFF }
        val g = FloatArray(maxN * 4); val c = FloatArray(maxN * 3)
        val multi = arrayOf(floatArrayOf(0.55f, 1f, 0.6f), floatArrayOf(1f, 0.55f, 0.95f), floatArrayOf(1f, 0.78f, 0.42f), floatArrayOf(0.55f, 0.75f, 1f))
        val single = arrayOf(floatArrayOf(0.9f, 0.5f, 1f), floatArrayOf(1f, 0.6f, 0.9f), floatArrayOf(0.75f, 0.55f, 1f), floatArrayOf(1f, 0.75f, 0.6f))
        val stop = (2.8f / max(fNumber, 0.7f)).coerceIn(0.08f, 3f)
        var k = 0
        val n = count.coerceIn(0, 8)
        for (i in 0 until n) {
            val m = if (i == 0) -1f + 0.06f * (rnd() - 0.5f) else -1.7f + 2.9f * rnd()
            // 3..60% of the frame at f/2.8: a ghost is a defocused image of the aperture, so it shrinks as 1/N and its
            // light concentrates - real f/11 ghosts are still 15-20% of the frame (RF85, XF50: Admiring Light, Dustin
            // Abbott), wide open the large ones are faint washes
            val base = if (i == 0) 0.012f + 0.01f * rnd() else 0.03f * Math.pow(20.0, rnd().toDouble()).toFloat()
            val w = if (i == 0) 1.6f else 0.4f + 0.8f * rnd()
            val ci = (rnd() * 4).toInt().coerceIn(0, 3)
            val col = FloatArray(3) { multi[ci][it] + coat * (single[ci][it] - multi[ci][it]) }
            g[k * 4] = m; g[k * 4 + 1] = (base * stop).coerceIn(0.006f, 1f); g[k * 4 + 2] = w; g[k * 4 + 3] = 0f
            col.copyInto(c, k * 3); k++
        }
        if (halo > 0.001f && k < maxN) {
            // a strongly defocused ghost seen as a large thin ring (an arc where the frame cuts it)
            g[k * 4] = 0.35f + 0.3f * rnd(); g[k * 4 + 1] = (0.28f * min(stop, 1.5f)).coerceIn(0.12f, 0.45f); g[k * 4 + 2] = halo * 2.5f * smooth(0.2f, 0.6f, stop); g[k * 4 + 3] = 1f   // gone by ~f/11 (Canon 50/0.95: phillipreeve)
            val hc = haloColor ?: floatArrayOf(0.85f, 0.92f, 1f)
            c[k * 3] = hc[0]; c[k * 3 + 1] = hc[1]; c[k * 3 + 2] = hc[2]; k++
        }
        return Triple(k, g, c)
    }
}

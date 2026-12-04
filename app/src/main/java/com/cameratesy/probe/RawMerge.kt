package com.cameratesy.probe

import java.util.concurrent.Executors
import java.util.concurrent.Future
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * HDR+ on the sensor's RAW frames (Hasinoff et al. 2016, "Burst photography for high dynamic range and low-light imaging
 * on mobile cameras", sec. 4-5): a burst shot at one (highlight-safe) exposure is aligned to the reference frame and
 * averaged, which lowers the noise by up to sqrt(N) so the develop can lift the shadows of an under-exposed frame.
 *
 *  * Alignment: coarse-to-fine on a 4-level pyramid of the Bayer quads' grey (2x2 average), tiles of 16 at each level,
 *    whole-quad shifts at the finest level so the colour filter pattern stays in phase (paper sec. 4).
 *  * Merge: per quad, the 3x3-averaged difference to the reference is compared with the noise measured from the burst
 *    itself (per brightness); a frame counts fully below 2.5 sigma and not at all beyond 5 sigma, so moving things and
 *    misaligned edges come from the reference only (a spatial-domain form of the paper's robust pairwise merge).
 *
 * Frames are added one at a time and dropped, so memory stays at the reference plus the accumulator.
 */
class RawMerge(private val ref: RawDevelop.Input, threads: Int = Runtime.getRuntime().availableProcessors().coerceIn(2, 8)) : AutoCloseable {

    private val pool = Executors.newFixedThreadPool(threads)
    private val nThreads = threads
    override fun close() = pool.shutdown()

    private val w = ref.w; private val h = ref.h
    private val qw = w / 2; private val qh = h / 2
    private val range = ref.white - ref.black.average().toFloat()
    private val acc = FloatArray(w * h)
    private val wsum = FloatArray(qw * qh)
    private val refG: Plane
    private val refPyr: List<Plane>
    private var noiseVar: FloatArray? = null
    var frames = 1; private set

    private class Plane(val w: Int, val h: Int, val p: FloatArray)

    init {
        for (y in 0 until 2 * qh) for (x in 0 until 2 * qw) {
            val i = y * w + x
            acc[i] = (ref.data[i].toInt() and 0xFFFF) - ref.black[(y and 1) * 2 + (x and 1)]
        }
        wsum.fill(1f)
        refG = grey(ref.data)
        refPyr = pyramid(refG)
    }

    private fun par(n: Int, body: (Int, Int) -> Unit) {
        val step = max(1, (n + nThreads * 4 - 1) / (nThreads * 4))
        val fs = ArrayList<Future<*>>()
        var s = 0
        while (s < n) { val a = s; val b = min(n, s + step); fs += pool.submit { body(a, b) }; s = b }
        fs.forEach { it.get() }
    }

    /** Quad grey, black-subtracted, 0..1 of the white level. */
    private fun grey(d: ShortArray): Plane {
        val g = FloatArray(qw * qh)
        val k = 0.25f / range
        par(qh) { a, b ->
            for (qy in a until b) for (qx in 0 until qw) {
                val i = 2 * qy * w + 2 * qx
                g[qy * qw + qx] = ((d[i].toInt() and 0xFFFF) - ref.black[0] + (d[i + 1].toInt() and 0xFFFF) - ref.black[1] +
                    (d[i + w].toInt() and 0xFFFF) - ref.black[2] + (d[i + w + 1].toInt() and 0xFFFF) - ref.black[3]) * k
            }
        }
        return Plane(qw, qh, g)
    }

    private fun down(s: Plane, f: Int): Plane {
        val ow = max(1, s.w / f); val oh = max(1, s.h / f); val o = FloatArray(ow * oh); val k = 1f / (f * f)
        for (y in 0 until oh) for (x in 0 until ow) {
            var t = 0f
            for (j in 0 until f) for (i in 0 until f) t += s.p[min(y * f + j, s.h - 1) * s.w + min(x * f + i, s.w - 1)]
            o[y * ow + x] = t * k
        }
        return Plane(ow, oh, o)
    }

    /** Levels 0 (quads), 1 (/2), 2 (/8), 3 (/32): the paper's 2-4-4 factors. */
    private fun pyramid(g: Plane): List<Plane> { val p1 = down(g, 2); val p2 = down(p1, 4); return listOf(g, p1, p2, down(p2, 4)) }

    /** Tile offsets at one level: tiles of [ts], search +-[r] around [init] (tile x, tile y -> offset), L1 or L2 distance. */
    private fun search(a: Plane, b: Plane, ts: Int, r: Int, l2: Boolean, init: (Int, Int) -> IntArray): Array<IntArray> {
        val tx = (a.w + ts - 1) / ts; val ty = (a.h + ts - 1) / ts
        val out = Array(tx * ty) { IntArray(2) }
        par(ty) { y0, y1 ->
            for (t in y0 until y1) for (s in 0 until tx) {
                val o = init(s, t)
                var best = Float.MAX_VALUE; var bx = o[0]; var by = o[1]; var atInit = Float.MAX_VALUE
                for (dy in -r..r) for (dx in -r..r) {
                    val ox = o[0] + dx; val oy = o[1] + dy
                    var e = 0f
                    for (j in t * ts until min((t + 1) * ts, a.h)) {
                        val yy = (j + oy).coerceIn(0, b.h - 1)
                        for (i in s * ts until min((s + 1) * ts, a.w)) {
                            val d = a.p[j * a.w + i] - b.p[yy * b.w + (i + ox).coerceIn(0, b.w - 1)]
                            e += if (l2) d * d else abs(d)
                        }
                    }
                    if (dx == 0 && dy == 0) atInit = e
                    if (e < best) { best = e; bx = ox; by = oy }
                }
                // a featureless tile (plain wall) fits every offset about equally: keep the coarser level's estimate
                if (best > 0.95f * atInit) { bx = o[0]; by = o[1] }
                out[t * tx + s][0] = bx; out[t * tx + s][1] = by
            }
        }
        return out
    }

    /** Add one frame (same size and exposure as the reference). Returns a log line. */
    fun add(data: ShortArray): String {
        require(data.size == ref.data.size)
        val altG = grey(data)
        // match brightness first (a frame at another exposure would align by brightness, not by content): median ratio
        val k0 = run {
            val ra = ArrayList<Float>(); val aa = ArrayList<Float>()
            for (i in refG.p.indices step 7) { val r = refG.p[i]; if (r in 0.01f..0.8f) ra.add(r) }
            for (i in altG.p.indices step 7) { val a = altG.p[i]; if (a in 0.01f..0.8f) aa.add(a) }
            if (ra.size < 100 || aa.size < 100) 1f else { ra.sort(); aa.sort(); (ra[ra.size / 2] / aa[aa.size / 2]).coerceIn(0.125f, 8f) }
        }
        if (abs(k0 - 1f) > 0.01f) par(qh) { a, b -> for (i in a * qw until b * qw) altG.p[i] *= k0 }
        val ap = pyramid(altG)
        // coarsest usable level: one global shift (exhaustive); then per tile, each level refining its parent's offset
        // (x factor) by +-4 where the levels are 4x apart, +-2 where 2x (the paper's search radii)
        val fac = intArrayOf(2, 4, 4)
        var top = 3
        while (top > 0 && min(refPyr[top].w, refPyr[top].h) < 24) top--
        val ts = 16
        var off = search(refPyr[top], ap[top], max(refPyr[top].w, refPyr[top].h), min(8, min(refPyr[top].w, refPyr[top].h) / 4), false) { _, _ -> intArrayOf(0, 0) }
        var pts = max(refPyr[top].w, refPyr[top].h)
        for (lv in top - 1 downTo 0) {
            val f = fac[lv]; val par = off; val pp = refPyr[lv + 1]; val ptsL = pts
            val ptx = (pp.w + ptsL - 1) / ptsL; val pty = (pp.h + ptsL - 1) / ptsL
            off = search(refPyr[lv], ap[lv], ts, if (f == 4) 4 else 2, lv == 0) { s, t ->
                val c = par[min((t * ts + ts / 2) / f / ptsL, pty - 1) * ptx + min((s * ts + ts / 2) / f / ptsL, ptx - 1)]
                intArrayOf(c[0] * f, c[1] * f)
            }
            pts = ts
        }
        val o0 = off
        val tx = (qw + ts - 1) / ts
        fun at(qx: Int, qy: Int): Int {        // aligned alt quad index, -1 outside
            val o = o0[(qy / ts) * tx + qx / ts]
            val ax = qx + o[0]; val ay = qy + o[1]
            return if (ax < 0 || ay < 0 || ax >= qw || ay >= qh) -1 else ay * qw + ax
        }
        // brightness match on mid tones (the HAL's exposure is not exact): median ratio, so moving things don't bias it
        val ratios = ArrayList<Float>()
        for (qy in 0 until qh step 4) for (qx in 0 until qw step 4) {
            val q = at(qx, qy); if (q < 0) continue
            val r = refG.p[qy * qw + qx]; val a = altG.p[q]
            if (r in 0.05f..0.7f && a in 0.05f..0.7f) ratios.add(r / a)
        }
        val kRel = if (ratios.size >= 100) { ratios.sort(); ratios[ratios.size / 2].coerceIn(0.5f, 2f) } else 1f
        val k = k0 * kRel                                   // raw alt -> reference brightness
        // difference, 3x3 averaged
        val diff = FloatArray(qw * qh)
        par(qh) { a, b -> for (qy in a until b) for (qx in 0 until qw) { val q = at(qx, qy); diff[qy * qw + qx] = if (q < 0) Float.NaN else kRel * altG.p[q] - refG.p[qy * qw + qx] } }
        val dd = FloatArray(qw * qh)
        par(qh) { a, b ->
            for (qy in a until b) for (qx in 0 until qw) {
                var s = 0f; var n = 0
                for (j in -1..1) for (i in -1..1) {
                    val y = qy + j; val x = qx + i
                    if (y < 0 || x < 0 || y >= qh || x >= qw) continue
                    val v = diff[y * qw + x]; if (!v.isNaN()) { s += v; n++ }
                }
                dd[qy * qw + qx] = if (n == 0 || diff[qy * qw + qx].isNaN()) Float.NaN else s / n
            }
        }
        // noise of that difference per brightness, measured once from the burst (median of d^2 / 0.455 = variance)
        val nb = 16
        fun bin(v: Float) = (sqrt(v.coerceIn(0f, 1f)) * nb).toInt().coerceAtMost(nb - 1)
        if (noiseVar == null) {
            val lists = Array(nb) { ArrayList<Float>() }
            for (qy in 1 until qh - 1 step 3) for (qx in 1 until qw - 1 step 3) {
                val v = dd[qy * qw + qx]; if (!v.isNaN()) lists[bin(refG.p[qy * qw + qx])].add(v * v)
            }
            val nv = FloatArray(nb) { b -> if (lists[b].size >= 64) lists[b].sorted()[lists[b].size / 2] / 0.455f else -1f }
            // fill bins without samples from the nearest measured one; never below a floor
            for (b in 0 until nb) if (nv[b] < 0) nv[b] = (1 until nb).asSequence().flatMap { sequenceOf(b - it, b + it) }.firstOrNull { it in 0 until nb && nv[it] >= 0 }?.let { nv[it] } ?: 1e-6f
            for (b in 0 until nb) nv[b] = max(nv[b], 1e-8f)
            noiseVar = nv
        }
        val nv = noiseVar!!
        // merge
        val clipLo = 0.97f * ref.white
        var kept = 0.0
        val rows = DoubleArray(qh)
        par(qh) { a, b ->
            for (qy in a until b) {
                var rk = 0.0
                for (qx in 0 until qw) {
                    val qi = qy * qw + qx
                    val d = dd[qi]; if (d.isNaN()) continue
                    val z = abs(d) / sqrt(nv[bin(refG.p[qi])])
                    var wt = ((5f - z) / 2.5f).coerceIn(0f, 1f)
                    if (wt <= 0f) continue
                    val q = at(qx, qy)
                    val ax = q % qw; val ay = q / qw
                    var altClip = false; var refClip = false
                    for (p in 0 until 4) {
                        val vi = (2 * ay + (p shr 1)) * w + 2 * ax + (p and 1)
                        if ((data[vi].toInt() and 0xFFFF) >= clipLo) altClip = true
                        if ((ref.data[(2 * qy + (p shr 1)) * w + 2 * qx + (p and 1)].toInt() and 0xFFFF) >= clipLo) refClip = true
                    }
                    if (altClip != refClip) wt = 0f
                    if (wt <= 0f) continue
                    for (p in 0 until 4) {
                        val py = p shr 1; val px = p and 1
                        acc[(2 * qy + py) * w + 2 * qx + px] += wt * k * ((data[(2 * ay + py) * w + 2 * ax + px].toInt() and 0xFFFF) - ref.black[p])
                    }
                    wsum[qi] += wt; rk += wt
                }
                rows[qy] = rk
            }
        }
        kept = rows.sum() / (qw.toDouble() * qh)
        frames++
        return String.format(java.util.Locale.US, "frame %d · shift %+d/%+d px · brightness x%.3f · used %.0f%%", frames,
            o0[(qh / 2 / ts) * tx + qw / 2 / ts][0] * 2, o0[(qh / 2 / ts) * tx + qw / 2 / ts][1] * 2, k, kept * 100)
    }

    /** Mean weight per quad over the picture (1 = reference only, N = every frame everywhere). */
    fun meanFrames(): Float = (wsum.sum() / wsum.size)

    /**
     * The merged frame as a RawDevelop input: values scaled by S (more than the sensor's bit depth: the average has
     * finer steps than one frame), black and white scaled with them; [RawDevelop.Input.dngDiv] = S for the DNG.
     */
    fun result(): RawDevelop.Input {
        val s = (32767f / ref.white).toInt().coerceIn(1, 16)
        val out = ShortArray(w * h)
        par(h) { a, b ->
            for (y in a until b) for (x in 0 until w) {
                val i = y * w + x; val p = (y and 1) * 2 + (x and 1)
                val qx = x / 2; val qy = y / 2
                val v = if (qx < qw && qy < qh) acc[i] / wsum[qy * qw + qx] else ((ref.data[i].toInt() and 0xFFFF) - ref.black[p])
                out[i] = ((v + ref.black[p]) * s).roundToInt().coerceIn(0, 32767).toShort()
            }
        }
        return RawDevelop.Input(ref.w, ref.h, out, ref.cfa, FloatArray(4) { ref.black[it] * s }, ref.white * s, ref.gains, ref.ccm,
            ref.shading, ref.mapW, ref.mapH, dngDiv = s)
    }
}

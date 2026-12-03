package com.cameratesy.probe

import java.util.concurrent.Executors
import java.util.concurrent.Future
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * HDR+-style burst merge on processed YUV frames (Hasinoff et al. 2016, simplified):
 *  - all frames share one short exposure (under-exposed so highlights don't clip)
 *  - reference = sharpest of the first frames
 *  - coarse-to-fine tile alignment (global search at 1/16, 16x16 tiles at 1/4, refined at full res)
 *  - per-pixel robust weights: frames that disagree with the reference beyond the noise level
 *    (motion, misalignment) are rejected, so moving subjects come from the reference only (no ghosts)
 *  - optional exposure bracket: a few much shorter frames fill in where the merged frames clip (lamp-lit colours)
 *  - the merged (less noisy) frame is brightened by the under-exposure gain with a hue-preserving highlight curve
 * Pure Kotlin (no Android types) so it can be tested on the JVM.
 */
class BurstMerge(private val threads: Int = Runtime.getRuntime().availableProcessors().coerceIn(2, 8)) {

    /** One YUV 4:2:0 frame, planar, full-range 8-bit. u/v are (w/2) x (h/2). */
    class Frame(val w: Int, val h: Int, val y: ByteArray, val u: ByteArray, val v: ByteArray)

    /** [shortUsed] bracket frames merged, [ratio] measured base/short exposure ratio (1 without a bracket). */
    class Result(val w: Int, val h: Int, val argb: IntArray, val ref: Int, val used: Int, val ms: Long, val shift: List<Pair<Int, Int>>,
                 val shortUsed: Int = 0, val ratio: Float = 1f)

    private val pool = Executors.newFixedThreadPool(threads)
    fun close() = pool.shutdown()

    private fun par(n: Int, body: (Int, Int) -> Unit) {
        val step = (n + threads - 1) / threads
        val fs = ArrayList<Future<*>>()
        var a = 0
        while (a < n) { val s = a; val e = min(n, a + step); fs += pool.submit { body(s, e) }; a = e }
        fs.forEach { it.get() }
    }

    // -------------------------------------------------------------- image pyramid helpers

    private class Plane(val w: Int, val h: Int, val p: FloatArray) {
        fun at(x: Int, y: Int) = p[y.coerceIn(0, h - 1) * w + x.coerceIn(0, w - 1)]
    }

    private fun down4(y: ByteArray, w: Int, h: Int): Plane {
        val dw = w / 4; val dh = h / 4; val o = FloatArray(dw * dh)
        par(dh) { a, b ->
            for (j in a until b) for (i in 0 until dw) {
                var s = 0
                for (yy in 0 until 4) { val r = (j * 4 + yy) * w + i * 4; for (xx in 0 until 4) s += y[r + xx].toInt() and 255 }
                o[j * dw + i] = s / 16f
            }
        }
        return Plane(dw, dh, o)
    }

    private fun down4(p: Plane): Plane {
        val dw = p.w / 4; val dh = p.h / 4; val o = FloatArray(dw * dh)
        for (j in 0 until dh) for (i in 0 until dw) {
            var s = 0f
            for (yy in 0 until 4) for (xx in 0 until 4) s += p.p[(j * 4 + yy) * p.w + i * 4 + xx]
            o[j * dw + i] = s / 16f
        }
        return Plane(dw, dh, o)
    }

    /** Half-res chroma plane -> 1/4 of full res (2x2 box). */
    private fun down2c(c: ByteArray, cw: Int, ch: Int): Plane {
        val dw = cw / 2; val dh = ch / 2; val o = FloatArray(dw * dh)
        for (j in 0 until dh) for (i in 0 until dw) {
            val r = j * 2 * cw + i * 2
            o[j * dw + i] = ((c[r].toInt() and 255) + (c[r + 1].toInt() and 255) + (c[r + cw].toInt() and 255) + (c[r + cw + 1].toInt() and 255)) / 4f - 128f
        }
        return Plane(dw, dh, o)
    }

    private fun sharpness(p: Plane): Double {
        var s = 0.0
        for (j in 1 until p.h - 1) for (i in 1 until p.w - 1) {
            val c = p.p[j * p.w + i]; s += abs(c - p.p[j * p.w + i + 1]) + abs(c - p.p[(j + 1) * p.w + i])
        }
        return s
    }

    /** Sum of absolute differences of a block of [ref] vs [alt] shifted by (dx, dy), sampling every [st] px. */
    private fun sad(ref: Plane, alt: Plane, x0: Int, y0: Int, bw: Int, bh: Int, dx: Int, dy: Int, st: Int = 1): Float {
        var s = 0f
        var j = y0
        while (j < y0 + bh) { var i = x0; while (i < x0 + bw) { s += abs(ref.at(i, j) - alt.at(i + dx, j + dy)); i += st }; j += st }
        return s
    }

    private fun sadFull(ref: ByteArray, alt: ByteArray, w: Int, h: Int, x0: Int, y0: Int, bs: Int, dx: Int, dy: Int): Int {
        var s = 0
        var j = y0
        while (j < min(h, y0 + bs)) {
            val yy = (j + dy).coerceIn(0, h - 1)
            var i = x0
            while (i < min(w, x0 + bs)) { s += abs((ref[j * w + i].toInt() and 255) - (alt[yy * w + (i + dx).coerceIn(0, w - 1)].toInt() and 255)); i += 2 }
            j += 2
        }
        return s
    }

    // -------------------------------------------------------------- merge

    /**
     * @param gain linear brightening applied after the merge (2^EV of the under-exposure); 1 = none
     * @param short exposure bracket: a few much shorter frames, used only where the merged base frames are clipped
     *        (HDR+ with bracketing / exposure fusion), so a lamp-lit red keeps its colour without darkening the whole burst
     * @param shortRatio nominal exposure ratio base / short (refined from the frames themselves)
     */
    fun merge(frames: List<Frame>, gain: Float = 2f, short: List<Frame> = emptyList(), shortRatio: Float = 4f): Result {
        val t0 = System.nanoTime()
        val w = frames[0].w; val h = frames[0].h
        val n = frames.size; val ns = short.size
        val lutLin = FloatArray(256) { val c = it / 255f; if (c <= 0.04045f) c / 12.92f else ((c + 0.055f) / 1.055f).pow(2.4f) }
        val enc = IntArray(4097) { val l = it / 4096f; (255f * (if (l <= 0.0031308f) l * 12.92f else 1.055f * l.pow(1 / 2.4f) - 0.055f) + 0.5f).toInt().coerceIn(0, 255) }
        // short frames brightened to the base exposure, for alignment only (clipped where the base clips too)
        val matched = short.map { f ->
            val m = ByteArray(256) { v -> enc[(lutLin[v] * shortRatio * 4096).toInt().coerceIn(0, 4096)].toByte() }
            Frame(w, h, ByteArray(w * h) { m[f.y[it].toInt() and 255] }, f.u, f.v)
        }
        val all = frames + matched
        val q = all.map { down4(it.y, w, h) }                        // 1/4 res
        val qq = q.map { down4(it) }                                  // 1/16 res
        val qu = frames.map { down2c(it.u, w / 2, h / 2) }; val qv = frames.map { down2c(it.v, w / 2, h / 2) }   // chroma at 1/4
        // reference: sharpest of the first 3 (least shake)
        val ref = (0 until min(3, n)).maxByOrNull { sharpness(q[it]) } ?: 0

        // tile grid at full res: 64 px tiles (16 px at 1/4)
        val T = 64; val tw = (w + T - 1) / T; val th = (h + T - 1) / T
        val offX = Array(n + ns) { IntArray(tw * th) }; val offY = Array(n + ns) { IntArray(tw * th) }
        val shifts = ArrayList<Pair<Int, Int>>()
        for (f in 0 until n + ns) {
            if (f == ref) { shifts += 0 to 0; continue }
            // 1) global translation at 1/16 (+-8 px there = +-128 full res)
            var gx = 0; var gy = 0; var best = Float.MAX_VALUE
            val m = 4
            for (dy in -8..8) for (dx in -8..8) {
                val s = sad(qq[ref], qq[f], m, m, qq[ref].w - 2 * m, qq[ref].h - 2 * m, dx, dy)
                if (s < best) { best = s; gx = dx; gy = dy }
            }
            shifts += gx * 16 to gy * 16
            // 2) per tile at 1/4: +-4 around the global shift; 3) full res refine +-3
            par(th) { a, b ->
                for (tj in a until b) for (ti in 0 until tw) {
                    val x0 = ti * 16; val y0 = tj * 16
                    var bx = gx * 4; var by = gy * 4; var bs = Float.MAX_VALUE
                    for (dy in -4..4) for (dx in -4..4) {
                        val s = sad(q[ref], q[f], x0, y0, 16, 16, gx * 4 + dx, gy * 4 + dy)
                        if (s < bs) { bs = s; bx = gx * 4 + dx; by = gy * 4 + dy }
                    }
                    var fx = bx * 4; var fy = by * 4; var fb = Int.MAX_VALUE
                    for (dy in -3..3) for (dx in -3..3) {
                        val s = sadFull(all[ref].y, all[f].y, w, h, ti * T, tj * T, T, bx * 4 + dx, by * 4 + dy)
                        if (s < fb) { fb = s; fx = bx * 4 + dx; fy = by * 4 + dy }
                    }
                    offX[f][tj * tw + ti] = fx; offY[f][tj * tw + ti] = fy
                }
            }
        }

        // noise level of the reference at 1/4 res (MAD of a Laplacian), for the robustness threshold
        val sigma = run {
            val r = q[ref]; val vals = ArrayList<Float>()
            var j = 1
            while (j < r.h - 1) { var i = 1; while (i < r.w - 1) {
                vals += abs(4 * r.p[j * r.w + i] - r.p[j * r.w + i - 1] - r.p[j * r.w + i + 1] - r.p[(j - 1) * r.w + i] - r.p[(j + 1) * r.w + i]); i += 3 }; j += 3 }
            vals.sort(); max(0.5f, vals[vals.size / 2] / 0.6745f / sqrt(20f))
        }
        val tol = 3.5f * sigma + 2f          // 1/4-res luma difference that still counts as "same content"

        // per-pixel offset: bilinear between tile centres (integer px)
        fun offAt(o: IntArray, x: Int, y: Int): Float {
            val fx = (x - T / 2f) / T; val fy = (y - T / 2f) / T
            val x0 = fx.toInt().coerceIn(0, tw - 1); val y0 = fy.toInt().coerceIn(0, th - 1)
            val x1 = min(x0 + 1, tw - 1); val y1 = min(y0 + 1, th - 1)
            val ax = (fx - x0).coerceIn(0f, 1f); val ay = (fy - y0).coerceIn(0f, 1f)
            val top = o[y0 * tw + x0] * (1 - ax) + o[y0 * tw + x1] * ax
            val bot = o[y1 * tw + x0] * (1 - ax) + o[y1 * tw + x1] * ax
            return top * (1 - ay) + bot * ay
        }

        // weights at 1/4 res: compare 1/4-res luma (already 4x4 averaged -> low noise)
        val qw = q[ref].w; val qh = q[ref].h
        val wq = Array(n) { FloatArray(qw * qh) }
        par(qh) { a, b ->
            for (j in a until b) for (i in 0 until qw) {
                val r = q[ref].p[j * qw + i]
                for (f in 0 until n) {
                    if (f == ref) { wq[f][j * qw + i] = 1f; continue }
                    val ox = offAt(offX[f], i * 4 + 2, j * 4 + 2) / 4f; val oy = offAt(offY[f], i * 4 + 2, j * 4 + 2) / 4f
                    val xi = (i + ox).roundToInt(); val yj = (j + oy).roundToInt()
                    // luma OR colour disagreement = motion (an object can match the background in brightness only)
                    val dl = abs(r - q[f].at(xi, yj))
                    val dc = abs(qu[ref].at(i, j) - qu[f].at(xi, yj)) + abs(qv[ref].at(i, j) - qv[f].at(xi, yj))
                    val e = max(dl, 1.5f * dc) / tol; wq[f][j * qw + i] = exp(-e * e)
                }
            }
        }
        // spread rejection a little (a moving edge must not leak into neighbours): min over 3x3
        for (f in 0 until n) if (f != ref) {
            val src = wq[f].copyOf()
            for (j in 0 until qh) for (i in 0 until qw) {
                var mn = 1f
                for (dy in -1..1) for (dx in -1..1) mn = min(mn, src[(j + dy).coerceIn(0, qh - 1) * qw + (i + dx).coerceIn(0, qw - 1)])
                wq[f][j * qw + i] = mn
            }
        }

        // exposure ratio base/short measured on mid-tones both frames see (the ISP's tone curve isn't exactly sRGB)
        val ratio = if (ns == 0) 1f else run {
            val rs = ArrayList<Float>(); val sq = down4(short[0].y, w, h); val (gx, gy) = shifts[n]
            var j = 0
            while (j < qh) { var i = 0; while (i < qw) {
                val b = q[ref].p[j * qw + i].roundToInt().coerceIn(0, 255); val sv = sq.at(i + gx / 4, j + gy / 4).roundToInt().coerceIn(0, 255)
                if (b in 60..200 && sv >= 12) rs += lutLin[b] / lutLin[sv]
                i += 2 }; j += 2 }
            if (rs.size < 200) shortRatio else { rs.sort(); rs[rs.size / 2].coerceIn(shortRatio * 0.5f, shortRatio * 2f) }
        }

        // merge Y at full res, UV at half res; fill clipped areas from the short frames; tone map; output ARGB
        val out = IntArray(w * h)
        val wh = max(gain, 1f) * ratio          // the brightest the short frames can show maps to white
        fun dec(yy: Float, uu: Float, vv: Float, o: FloatArray) {
            o[0] = lutLin[(yy + 1.402f * vv).roundToInt().coerceIn(0, 255)]
            o[1] = lutLin[(yy - 0.344136f * uu - 0.714136f * vv).roundToInt().coerceIn(0, 255)]
            o[2] = lutLin[(yy + 1.772f * uu).roundToInt().coerceIn(0, 255)]
        }
        par(h) { a, b ->
            val lb = FloatArray(3); val ls = FloatArray(3)
            for (j in a until b) {
                val qj = min(j / 4, qh - 1)
                for (i in 0 until w) {
                    val qi = min(i / 4, qw - 1)
                    var sy = 0f; var su = 0f; var sv = 0f; var sw = 0f
                    for (f in 0 until n) {
                        val wt = wq[f][qj * qw + qi]
                        if (wt < 0.02f) continue
                        val ox: Int; val oy: Int
                        if (f == ref) { ox = 0; oy = 0 } else { ox = offAt(offX[f], i, j).roundToInt(); oy = offAt(offY[f], i, j).roundToInt() }
                        val x = (i + ox).coerceIn(0, w - 1); val y = (j + oy).coerceIn(0, h - 1)
                        val fr = frames[f]
                        sy += wt * (fr.y[y * w + x].toInt() and 255)
                        val ci = (y / 2) * (w / 2) + min(x / 2, w / 2 - 1)
                        su += wt * ((fr.u[ci].toInt() and 255) - 128); sv += wt * ((fr.v[ci].toInt() and 255) - 128)
                        sw += wt
                    }
                    // BT.601 full range (JFIF) -> linear rgb
                    dec(sy / sw, su / sw, sv / sw, lb)
                    // clipped in the base exposure: take the short frames (scaled to the base exposure) instead
                    if (ns > 0) {
                        val mx = max(lb[0], max(lb[1], lb[2]))
                        val t = ((mx - 0.62f) / (0.88f - 0.62f)).coerceIn(0f, 1f).let { it * it * (3 - 2 * it) }   // linear 0.62..0.88 = enc ~0.81..0.95
                        if (t > 0f) {
                            var ty = 0f; var tu = 0f; var tv = 0f
                            for (k in 0 until ns) {
                                val x = (i + offAt(offX[n + k], i, j).roundToInt()).coerceIn(0, w - 1)
                                val y = (j + offAt(offY[n + k], i, j).roundToInt()).coerceIn(0, h - 1)
                                val fr = short[k]; val ci = (y / 2) * (w / 2) + min(x / 2, w / 2 - 1)
                                ty += fr.y[y * w + x].toInt() and 255; tu += (fr.u[ci].toInt() and 255) - 128; tv += (fr.v[ci].toInt() and 255) - 128
                            }
                            dec(ty / ns, tu / ns, tv / ns, ls)
                            for (c in 0 until 3) lb[c] += t * (ls[c] * ratio - lb[c])   // the base's clipped values are wrong in every channel
                        }
                    }
                    var r: Float; var g: Float; var bl: Float
                    if (gain > 1.001f || ns > 0) {
                        // brighten by the under-exposure gain, extended Reinhard on luminance (white = the brightest the
                        // frames can hold). A saturated red has low luminance, so that curve gives it nearly the full
                        // gain and its red channel overflowed and clipped on its own - lamp-lit red fabric turned
                        // pink/white. Where the brightest channel would pass 1, all three are scaled together instead
                        // (hue kept, as in Lottes' "max3" tone mapping, GDC 2016); everything that fits is unchanged.
                        val L = 0.2126f * lb[0] + 0.7152f * lb[1] + 0.0722f * lb[2]
                        val Lg = L * gain
                        val Lt = Lg * (1f + Lg / (wh * wh)) / (1f + Lg)
                        var k = if (L > 1e-5f) Lt / L else gain
                        val mx = max(lb[0], max(lb[1], lb[2])) * k
                        if (mx > 1f) k /= mx
                        r = enc[(lb[0] * k * 4096).toInt().coerceIn(0, 4096)] / 255f
                        g = enc[(lb[1] * k * 4096).toInt().coerceIn(0, 4096)] / 255f
                        bl = enc[(lb[2] * k * 4096).toInt().coerceIn(0, 4096)] / 255f
                    } else {
                        val yy = sy / sw; val uu = su / sw; val vv = sv / sw
                        r = (yy + 1.402f * vv) / 255f; g = (yy - 0.344136f * uu - 0.714136f * vv) / 255f; bl = (yy + 1.772f * uu) / 255f
                    }
                    out[j * w + i] = (255 shl 24) or ((r * 255).roundToInt().coerceIn(0, 255) shl 16) or
                        ((g * 255).roundToInt().coerceIn(0, 255) shl 8) or (bl * 255).roundToInt().coerceIn(0, 255)
                }
            }
        }
        return Result(w, h, out, ref, n, (System.nanoTime() - t0) / 1_000_000, shifts, ns, ratio)
    }
}

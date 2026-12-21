package com.cameratesy.probe

import java.util.concurrent.ExecutorService
import java.util.concurrent.Future
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * CPU half of the handheld burst merge (Wronski et al. 2019, "Handheld Multi-Frame Super-Resolution", as implemented
 * by Lafenetre, Facciolo & Eboli, "Implementing Handheld Burst Super-resolution", IPOL 2023 -
 * github.com/Jamy-L/Handheld-Multi-Frame-Super-Resolution). The GPU half is [GpuMerge].
 *
 * Alignment (their alignment/ module, HDR+ style with sub-pixel refinement):
 *  * grey = 2x2 Bayer average + [1,2,1] blur; pyramid with factors 2, 4, 4, 4 ([1,2,1] then decimate, per octave)
 *  * per level, coarsest first: block matching around the rounded incoming flow (L1 at the finest level, L2 above),
 *    then 3 inverse-compositional Lucas-Kanade iterations per tile (sub-pixel, steps clamped to 1 px)
 *  * flow handed to the next level by the best of 3 candidates (nearest coarse tile, horizontal / vertical neighbour)
 *  * finally on overlapping 16x16 tiles with stride 8, 3x3 median, and the local flow spread for the robustness.
 * Flow (dx, dy) is in grey (quad) pixels: the moving frame is sampled at reference position (x + dx, y + dy).
 *
 * Also here: the per-burst parameters from the image SNR, the noise look-up table for the robustness test
 * (Monte Carlo from the measured noise model, as their monte_carlo.py), and their "unblocker" map.
 */
class BurstAlign(private val pool: ExecutorService, private val nThreads: Int) {

    class Plane(val w: Int, val h: Int, val p: FloatArray) {
        operator fun get(x: Int, y: Int) = p[y.coerceIn(0, h - 1) * w + x.coerceIn(0, w - 1)]
    }

    /** Per-tile flow on a grid of [tx] x [ty] tiles of [ts] pixels every [stride] pixels. */
    class Flow(val tx: Int, val ty: Int, val ts: Int, val stride: Int, val dx: FloatArray = FloatArray(tx * ty), val dy: FloatArray = FloatArray(tx * ty)) {
        /** block-matching cost per tile (filled by the block matching) */
        var cost: FloatArray? = null
    }

    class Config(
        val factors: IntArray = intArrayOf(2, 4, 4, 4),
        val radii: IntArray = intArrayOf(1, 3, 3, 3, 3),
        val l2: BooleanArray = booleanArrayOf(false, true, true, true, true),
        val ica: Int = 3,
        tileSize: Int = 16,
    ) {
        /** Their derive_tile_sizes: the finest tile, then capped by 64 / prod(radius + 1), at least 8. */
        val tiles: IntArray = run {
            val t = ArrayList<Int>(); t += tileSize; var cap = 64.0
            for (lv in 1 until radii.size) { t += max(8.0, min(t.last().toDouble(), cap)).toInt(); cap /= radii[lv] + 1 }
            t.toIntArray()
        }
    }

    class RefLevel(val img: Plane, val gx: Plane, val gy: Plane, val hxx: FloatArray, val hxy: FloatArray, val hyy: FloatArray)
    class RefPyramid(val cfg: Config, val levels: List<RefLevel>)

    private fun par(n: Int, body: (Int, Int) -> Unit) {
        if (n <= 0) return
        val step = max(1, (n + nThreads * 4 - 1) / (nThreads * 4))
        val fs = ArrayList<Future<*>>()
        var s = 0
        while (s < n) { val a = s; val b = min(n, s + step); fs += pool.submit { body(a, b) }; s = b }
        fs.forEach { it.get() }
    }

    /** Grey of a Bayer frame: 2x2 average of black-subtracted, normalised samples x [gain], [1,2,1] blur, clipped to 0..1. */
    fun grey(data: ShortArray, w: Int, h: Int, black: FloatArray, white: Float, gain: Float = 1f): Plane {
        val qw = w / 2; val qh = h / 2
        val k = FloatArray(4) { 0.25f * gain / max(1f, white - black[it]) }
        val g = FloatArray(qw * qh)
        par(qh) { a, b ->
            for (qy in a until b) for (qx in 0 until qw) {
                val i = 2 * qy * w + 2 * qx
                g[qy * qw + qx] = ((data[i].toInt() and 0xFFFF) - black[0]) * k[0] + ((data[i + 1].toInt() and 0xFFFF) - black[1]) * k[1] +
                    ((data[i + w].toInt() and 0xFFFF) - black[2]) * k[2] + ((data[i + w + 1].toInt() and 0xFFFF) - black[3]) * k[3]
            }
        }
        val t = FloatArray(qw * qh); val o = FloatArray(qw * qh)
        par(qh) { a, b -> for (y in a until b) for (x in 0 until qw) { val r = y * qw; t[r + x] = 0.25f * g[r + max(0, x - 1)] + 0.5f * g[r + x] + 0.25f * g[r + min(qw - 1, x + 1)] } }
        par(qh) { a, b -> for (y in a until b) for (x in 0 until qw) o[y * qw + x] = (0.25f * t[max(0, y - 1) * qw + x] + 0.5f * t[y * qw + x] + 0.25f * t[min(qh - 1, y + 1) * qw + x]).coerceIn(0f, 1f) }
        return Plane(qw, qh, o)
    }

    /** One octave: [1,2,1]/4 at the even positions, both axes; odd sizes round up. */
    private fun down2(s: Plane): Plane {
        val ow = s.w / 2 + s.w % 2; val oh = s.h / 2 + s.h % 2
        val t = FloatArray(ow * s.h); val o = FloatArray(ow * oh)
        par(s.h) { a, b -> for (y in a until b) for (x in 0 until ow) t[y * ow + x] = 0.25f * (s[2 * x - 1, y] + 2f * s[2 * x, y] + s[2 * x + 1, y]) }
        par(oh) { a, b ->
            for (y in a until b) for (x in 0 until ow) {
                val y0 = (2 * y - 1).coerceIn(0, s.h - 1); val y1 = (2 * y).coerceIn(0, s.h - 1); val y2 = (2 * y + 1).coerceIn(0, s.h - 1)
                o[y * ow + x] = 0.25f * (t[y0 * ow + x] + 2f * t[y1 * ow + x] + t[y2 * ow + x])
            }
        }
        return Plane(ow, oh, o)
    }

    private fun downsample(s: Plane, f: Int): Plane { var p = s; var r = f; while (r > 1) { p = down2(p); r = r shr 1 }; return p }

    private fun levels(grey: Plane, cfg: Config): List<Plane> {
        val l = ArrayList<Plane>(); l += grey
        for (f in cfg.factors) l += downsample(l.last(), f)
        return l
    }

    /** False if a level cannot hold one tile (frame too small for this configuration). */
    fun fits(grey: Plane, cfg: Config): Boolean {
        var w = grey.w; var h = grey.h
        for (lv in cfg.tiles.indices) {
            if (lv > 0) { val f = cfg.factors[lv - 1]; w = (w + f - 1) / f; h = (h + f - 1) / f }
            if (w < cfg.tiles[lv] || h < cfg.tiles[lv]) return false
        }
        return true
    }

    /** Their configuration (factors 2,4,4,4) with coarse levels dropped until every level holds a tile. */
    fun config(grey: Plane, tile: Int): Config {
        for (n in 4 downTo 1) {
            val c = Config(intArrayOf(2, 4, 4, 4).copyOf(n), intArrayOf(1, 3, 3, 3, 3).copyOf(n + 1),
                booleanArrayOf(false, true, true, true, true).copyOf(n + 1), 3, tile)
            if (fits(grey, c)) return c
        }
        return Config(IntArray(0), intArrayOf(4), booleanArrayOf(false), 3, 16)
    }

    fun reference(grey: Plane, cfg: Config): RefPyramid = RefPyramid(cfg, levels(grey, cfg).mapIndexed { lv, img ->
        val ts = cfg.tiles[lv]; val w = img.w; val h = img.h
        val gx = FloatArray(w * h); val gy = FloatArray(w * h)
        par(h) { a, b ->
            for (y in a until b) for (x in 0 until w) {
                gx[y * w + x] = (img[x - 2, y] - 8f * img[x - 1, y] + 8f * img[x + 1, y] - img[x + 2, y]) / 12f
                gy[y * w + x] = (img[x, y - 2] - 8f * img[x, y - 1] + 8f * img[x, y + 1] - img[x, y + 2]) / 12f
            }
        }
        val tx = w / ts; val ty = h / ts
        val hxx = FloatArray(tx * ty); val hxy = FloatArray(tx * ty); val hyy = FloatArray(tx * ty)
        par(ty) { a, b ->
            for (t in a until b) for (s in 0 until tx) {
                var xx = 0f; var xy = 0f; var yy = 0f
                for (y in t * ts until (t + 1) * ts) for (x in s * ts until (s + 1) * ts) { val i = y * w + x; xx += gx[i] * gx[i]; xy += gx[i] * gy[i]; yy += gy[i] * gy[i] }
                hxx[t * tx + s] = xx; hxy[t * tx + s] = xy; hyy[t * tx + s] = yy
            }
        }
        RefLevel(img, Plane(w, h, gx), Plane(w, h, gy), hxx, hxy, hyy)
    })

    private fun blockMatch(ref: Plane, mov: Plane, init: Flow, ts: Int, r: Int, l2: Boolean): Flow {
        val tx = ref.w / ts; val ty = ref.h / ts
        require(init.tx == tx && init.ty == ty)
        val out = Flow(tx, ty, ts, ts)
        val costs = FloatArray(tx * ty); out.cost = costs
        par(ty) { a, b ->
            for (t in a until b) for (s in 0 until tx) {
                val i = t * tx + s
                val cx = init.dx[i].roundToInt(); val cy = init.dy[i].roundToInt()
                var best = Float.POSITIVE_INFINITY; var bx = 0; var by = 0
                for (sy in -r..r) for (sx in -r..r) {
                    var e = 0f
                    for (y in t * ts until (t + 1) * ts) {
                        val my = (y + cy + sy).coerceIn(0, mov.h - 1) * mov.w; val ry = y * ref.w
                        for (x in s * ts until (s + 1) * ts) {
                            val d = ref.p[ry + x] - mov.p[my + (x + cx + sx).coerceIn(0, mov.w - 1)]
                            e += if (l2) d * d else abs(d)
                        }
                    }
                    if (e < best) { best = e; bx = sx; by = sy }
                }
                out.dx[i] = (cx + bx).toFloat(); out.dy[i] = (cy + by).toFloat(); costs[i] = best
            }
        }
        return out
    }

    private fun bilinear(m: Plane, x: Float, y: Float): Float {
        val ix = floor(x).toInt(); val iy = floor(y).toInt(); val fx = x - ix; val fy = y - iy
        val top = m[ix, iy] + fx * (m[ix + 1, iy] - m[ix, iy]); val bot = m[ix, iy + 1] + fx * (m[ix + 1, iy + 1] - m[ix, iy + 1])
        return top + fy * (bot - top)
    }

    /** Inverse-compositional Lucas-Kanade: [n] Gauss-Newton steps per tile, the reference's gradients and Hessian. */
    private fun ica(ref: RefLevel, mov: Plane, flow: Flow, n: Int): Flow {
        var f = flow
        repeat(n) {
            val o = Flow(f.tx, f.ty, f.ts, f.stride); val ts = f.ts; val w = ref.img.w; val cur = f
            par(f.ty) { a, b ->
                for (t in a until b) for (s in 0 until cur.tx) {
                    val i = t * cur.tx + s; val dx = cur.dx[i]; val dy = cur.dy[i]
                    var rx = 0f; var ry = 0f
                    for (y in t * ts until (t + 1) * ts) for (x in s * ts until (s + 1) * ts) {
                        val res = ref.img.p[y * w + x] - bilinear(mov, x + dx, y + dy)
                        rx += ref.gx.p[y * w + x] * res; ry += ref.gy.p[y * w + x] * res
                    }
                    val ha = ref.hxx[i]; val hb = ref.hxy[i]; val hc = ref.hyy[i]
                    val det = ha * hc - hb * hb + 1.1920929e-7f
                    o.dx[i] = dx + ((hc * rx - hb * ry) / det).coerceIn(-1f, 1f)
                    o.dy[i] = dy + ((ha * ry - hb * rx) / det).coerceIn(-1f, 1f)
                }
            }
            f = o
        }
        return f
    }

    /** Coarse flow -> grid of [ts] tiles every [stride] px of the finer level: best of 3 nearby candidates by L1. */
    private fun transfer(src: Flow, ref: Plane, mov: Plane, ts: Int, stride: Int, ratio: Float, scale: Float, off: Float, tx: Int, ty: Int): Flow {
        val out = Flow(tx, ty, ts, stride)
        val spacing = ratio * stride
        par(ty) { a, b ->
            for (t in a until b) for (s in 0 until tx) {
                val u = (s * stride - off) / spacing; val v = (t * stride - off) / spacing
                val left = floor(u).toInt(); val top = floor(v).toInt()
                val nx = floor(u + 0.5f).toInt(); val ny = floor(v + 0.5f).toInt()
                val ox = if (nx == left) left + 1 else left; val oy = if (ny == top) top + 1 else top
                var bestE = Float.POSITIVE_INFINITY; var bdx = 0f; var bdy = 0f
                for (c in 0 until 3) {
                    val cx = (if (c == 1) ox else nx).coerceIn(0, src.tx - 1); val cy = (if (c == 2) oy else ny).coerceIn(0, src.ty - 1)
                    val fdx = src.dx[cy * src.tx + cx] * scale; val fdy = src.dy[cy * src.tx + cx] * scale
                    val sdx = fdx.roundToInt(); val sdy = fdy.roundToInt()
                    var e = 0f
                    for (y in t * stride until t * stride + ts) for (x in s * stride until s * stride + ts) e += abs(ref[x, y] - mov[x + sdx, y + sdy])
                    if (e < bestE) { bestE = e; bdx = fdx; bdy = fdy }
                }
                out.dx[t * tx + s] = bdx; out.dy[t * tx + s] = bdy
            }
        }
        return out
    }

    private fun median3(f: Flow): Flow {
        val o = Flow(f.tx, f.ty, f.ts, f.stride); val a = FloatArray(9); val b = FloatArray(9)
        for (y in 0 until f.ty) for (x in 0 until f.tx) {
            var k = 0
            for (j in -1..1) for (i in -1..1) { val q = (y + j).coerceIn(0, f.ty - 1) * f.tx + (x + i).coerceIn(0, f.tx - 1); a[k] = f.dx[q]; b[k] = f.dy[q]; k++ }
            a.sort(); b.sort(); o.dx[y * f.tx + x] = a[4]; o.dy[y * f.tx + x] = b[4]
        }
        return o
    }

    /** How many coarsest-level tiles took the [prior] (last [align] call). */
    @Volatile var priorUsed = 0; private set

    /**
     * Flow of [movGrey] against [ref] on 16x16 tiles every 8 px (grey pixels), 3x3 median filtered.
     * [prior]: an expected flow (grey px) at a grey position, e.g. from the gyroscope. At the coarsest level each tile is
     * searched both around no motion and around the prior, and the better match is kept - a wrong prior costs nothing.
     */
    fun align(ref: RefPyramid, movGrey: Plane, prior: ((Float, Float) -> FloatArray)? = null): Flow {
        val cfg = ref.cfg
        val mov = levels(movGrey, cfg)
        val top = mov.size - 1
        var flow = Flow(ref.levels[top].img.w / cfg.tiles[top], ref.levels[top].img.h / cfg.tiles[top], cfg.tiles[top], cfg.tiles[top])
        var lv = top
        priorUsed = 0
        while (true) {
            val r = ref.levels[lv]; val ts = cfg.tiles[lv]
            if (lv == top && prior != null) {
                val scale = cfg.factors.take(top).fold(1) { a, b -> a * b }.toFloat()
                val init = Flow(flow.tx, flow.ty, ts, ts)
                for (t in 0 until flow.ty) for (s in 0 until flow.tx) {
                    val pr = prior((s * ts + ts / 2f) * scale, (t * ts + ts / 2f) * scale)
                    init.dx[t * flow.tx + s] = pr[0] / scale; init.dy[t * flow.tx + s] = pr[1] / scale
                }
                val a = blockMatch(r.img, mov[lv], flow, ts, cfg.radii[lv], cfg.l2[lv])
                val b = blockMatch(r.img, mov[lv], init, ts, cfg.radii[lv], cfg.l2[lv])
                for (i in a.dx.indices) if (b.cost!![i] < a.cost!![i]) { a.dx[i] = b.dx[i]; a.dy[i] = b.dy[i]; priorUsed++ }
                flow = a
            } else flow = blockMatch(r.img, mov[lv], flow, ts, cfg.radii[lv], cfg.l2[lv])
            if (cfg.ica > 0) flow = ica(r, mov[lv], flow, cfg.ica)
            if (lv == 0) break
            val tgt = lv - 1; val tts = cfg.tiles[tgt]; val f = cfg.factors[tgt].toFloat()
            val ratio = f * flow.stride / tts
            val off = flow.ts * f / 2f - tts / 2f
            val ti = ref.levels[tgt].img
            flow = transfer(flow, ti, mov[tgt], tts, tts, ratio, f, off, ti.w / tts, ti.h / tts)
            lv = tgt
        }
        val g = ref.levels[0].img
        val fw = (g.w - 16) / 8 + 1; val fh = (g.h - 16) / 8 + 1
        flow = transfer(flow, g, mov[0], 16, 8, flow.stride / 8f, 1f, flow.ts / 2f - 8f, fw, fh)
        return median3(flow)
    }

    /**
     * Flow texture data (their prepare_flow): a second 3x3 median, then per tile (dx, dy, spread) where spread is the
     * 3x3 max - min of the flow in uv units (|.| over both axes) - large where the motion is not a plain shift.
     * Returns rgba floats (dx, dy in grey px; spread in uv; 0).
     */
    fun flowTexture(f: Flow, greyW: Int, greyH: Int): FloatArray {
        val m = median3(f)
        val out = FloatArray(f.tx * f.ty * 4)
        for (y in 0 until f.ty) for (x in 0 until f.tx) {
            var lx = Float.POSITIVE_INFINITY; var hx = Float.NEGATIVE_INFINITY; var ly = Float.POSITIVE_INFINITY; var hy = Float.NEGATIVE_INFINITY
            for (j in -1..1) for (i in -1..1) {
                val q = (y + j).coerceIn(0, f.ty - 1) * f.tx + (x + i).coerceIn(0, f.tx - 1)
                lx = min(lx, m.dx[q]); hx = max(hx, m.dx[q]); ly = min(ly, m.dy[q]); hy = max(hy, m.dy[q])
            }
            val o = (y * f.tx + x) * 4
            out[o] = m.dx[y * f.tx + x]; out[o + 1] = m.dy[y * f.tx + x]
            out[o + 2] = hypot((hx - lx) / greyW, (hy - ly) / greyH)
        }
        return out
    }

    /** Sharpness of a frame for picking the reference (HDR+: the sharpest of the first frames): mean squared gradient. */
    fun sharpness(g: Plane): Double {
        var s = 0.0
        val rows = DoubleArray(g.h)
        par(g.h - 1) { a, b ->
            for (y in a until b) { var r = 0.0; for (x in 0 until g.w - 1) { val i = y * g.w + x; val dx = g.p[i + 1] - g.p[i]; val dy = g.p[i + g.w] - g.p[i]; r += dx * dx + dy * dy }; rows[y] = r }
        }
        for (r in rows) s += r
        return s / (g.w.toDouble() * g.h)
    }

    class Rigid(val cx: Float, val cy: Float, val snapped: Int, val tiles: Int)

    /**
     * RIGID CHECK on a frame's tile flow (grey px), in place. A handheld burst frame moves almost rigidly (shift, a little
     * roll / zoom: an affine field); block matching on a repeating pattern (a checked blanket, tiles, a fence) can lock a
     * tile one period off - 236 px at the coarsest level's 128 px spacing - and the merge's robustness test can't see it,
     * as the shifted pattern matches itself. So: the median shift, an affine fit to the tiles within [tol] of it, then a
     * refit to the tiles within [tol] of that; tiles still further off are snapped to the fit. Real local motion snapped this
     * way fails the robustness test and is taken from the reference alone (less denoising, no ghost). Returns the fit's
     * shift at the frame centre and how many tiles were snapped.
     */
    fun rigidify(f: Flow, tol: Float = RIGID_TOL): Rigid {
        val n = f.tx * f.ty
        if (n < 6) return Rigid(f.dx.getOrElse(0) { 0f }, f.dy.getOrElse(0) { 0f }, 0, n)
        val px = FloatArray(n) { (it % f.tx) * f.stride + f.ts / 2f }; val py = FloatArray(n) { (it / f.tx) * f.stride + f.ts / 2f }
        val mx = f.dx.copyOf().also { it.sort() }[n / 2]; val my = f.dy.copyOf().also { it.sort() }[n / 2]
        var model = doubleArrayOf(mx.toDouble(), 0.0, 0.0, my.toDouble(), 0.0, 0.0)
        val cxm = px.average(); val cym = py.average()
        fun pred(i: Int, m: DoubleArray, xy: Int) = if (xy == 0) m[0] + m[1] * (px[i] - cxm) + m[2] * (py[i] - cym) else m[3] + m[4] * (px[i] - cxm) + m[5] * (py[i] - cym)
        fun inl(m: DoubleArray, i: Int) = kotlin.math.hypot(f.dx[i] - pred(i, m, 0), f.dy[i] - pred(i, m, 1)) <= tol
        repeat(2) {
            // least squares on the inliers: d = a + b (x - cx) + c (y - cy), for dx and dy
            val A = DoubleArray(9); val bx = DoubleArray(3); val by = DoubleArray(3); var k = 0
            for (i in 0 until n) if (inl(model, i)) {
                val v = doubleArrayOf(1.0, px[i] - cxm, py[i] - cym)
                for (r in 0..2) { for (c in 0..2) A[r * 3 + c] += v[r] * v[c]; bx[r] += v[r] * f.dx[i]; by[r] += v[r] * f.dy[i] }
                k++
            }
            if (k >= 6) {
                val sx = solve3(A, bx); val sy = solve3(A, by)
                if (sx != null && sy != null) model = doubleArrayOf(sx[0], sx[1], sx[2], sy[0], sy[1], sy[2])
            }
        }
        var snapped = 0
        for (i in 0 until n) if (!inl(model, i)) { f.dx[i] = pred(i, model, 0).toFloat(); f.dy[i] = pred(i, model, 1).toFloat(); snapped++ }
        return Rigid(model[0].toFloat(), model[3].toFloat(), snapped, n)
    }

    private fun solve3(a: DoubleArray, b: DoubleArray): DoubleArray? {
        val d = det3(a); if (kotlin.math.abs(d) < 1e-9) return null
        return DoubleArray(3) { c -> det3(DoubleArray(9) { i -> if (i % 3 == c) b[i / 3] else a[i] }) / d }
    }
    private fun det3(m: DoubleArray) = m[0] * (m[4] * m[8] - m[5] * m[7]) - m[1] * (m[3] * m[8] - m[5] * m[6]) + m[2] * (m[3] * m[7] - m[4] * m[6])

    /** Global shift of the centre tile (grey px), for the log. */
    fun centreShift(f: Flow): FloatArray { val i = (f.ty / 2) * f.tx + f.tx / 2; return floatArrayOf(f.dx[i], f.dy[i]) }

    companion object {
        /** RIGID CHECK tolerance (grey px = 2 raw px): tiles further than this from the frame's own motion are false matches */
        const val RIGID_TOL = 16f

        /** Brightness of [mov] relative to [ref] (multiply mov by this): median ratio of mid-tone greys. */
        /** [gain]: what [pairGain]'s second frame is multiplied by to match the first; [blocks] used; [top] / [bottom]:
         *  the same from the upper and lower half of the frame alone (NaN: too few blocks there). */
        class PairGain(val gain: Float, val blocks: Int, val top: Float, val bottom: Float) {
            /** The frame's brightness differs between its top and bottom: its exposure changed while it was read out. */
            val split get() = !top.isNaN() && !bottom.isNaN() && (max(top, bottom) / min(top, bottom)) > 1.25f
        }

        /**
         * Brightness of [mov] against [ref] MEASURED from the pictures, for frames of any two exposures: the same places
         * compared (means over coarse blocks, so a shift of a few pixels between the frames does not matter), only
         * blocks neither frame clipped in and with enough signal; the median ratio, then the ratio of sums over the
         * blocks within 30% of it (moving things drop out). Null: fewer than 30 usable blocks.
         * ([gain] below compares each frame's own mid-tones - different parts of the scene when the exposures differ:
         * it read x4.8 for a frame 1.9x brighter.) The settings asked for are not proof of what a sensor did: a new
         * exposure can take frames to apply.
         */
        fun pairGain(ref: Plane, mov: Plane): PairGain? {
            if (ref.w != mov.w || ref.h != mov.h) return null
            val w = ref.w; val h = ref.h; val bs = blockSize(w)
            val bw = w / bs; val bh = h / bs; val b = FloatArray(bw * bh * 4)
            for (by in 0 until bh) for (bx in 0 until bw) {
                var sr = 0f; var sm = 0f; var mxr = 0f; var mxm = 0f
                for (y in by * bs until by * bs + bs) { val o = y * w
                    for (x in bx * bs until bx * bs + bs) { val r = ref.p[o + x]; val m = mov.p[o + x]; sr += r; sm += m; if (r > mxr) mxr = r; if (m > mxm) mxm = m } }
                val n = (bs * bs).toFloat(); val i = (by * bw + bx) * 4
                b[i] = sr / n; b[i + 1] = sm / n; b[i + 2] = mxr; b[i + 3] = mxm
            }
            return pairGain(b, bw, bh)
        }

        /** Block side for [pairGain] on pictures [w] wide. */
        fun blockSize(w: Int) = max(4, w / 64)

        /** [pairGain] from the block statistics ([bw] x [bh] x (mean of each, brightest of each); align/blocks.frag makes them on the GPU). */
        fun pairGain(blocks: FloatArray, bw: Int, bh: Int): PairGain? {
            val rs = ArrayList<FloatArray>()            // ref mean, mov mean, row
            for (by in 0 until bh) for (bx in 0 until bw) {
                val i = (by * bw + bx) * 4; val sr = blocks[i]; val sm = blocks[i + 1]
                if (blocks[i + 2] < 0.8f && blocks[i + 3] < 0.8f && max(sr, sm) >= 0.02f && min(sr, sm) >= 0.001f) rs += floatArrayOf(sr, sm, by.toFloat())
            }
            fun est(l: List<FloatArray>): Float {
                if (l.size < 15) return Float.NaN
                val q = l.map { it[0] / it[1] }.sorted(); val g = q[q.size / 2]
                var a = 0.0; var b = 0.0
                for (e in l) { val r = e[0] / e[1]; if (r > g * 0.7f && r < g * 1.3f) { a += e[0]; b += e[1] } }
                return if (b > 0) (a / b).toFloat() else g
            }
            if (rs.size < 30) return null
            val g = est(rs)
            return PairGain(g, rs.size, est(rs.filter { it[2] < bh / 2f }), est(rs.filter { it[2] >= bh / 2f }))
        }

        fun gain(ref: Plane, mov: Plane): Float {
            val ra = ArrayList<Float>(); val aa = ArrayList<Float>()
            for (i in ref.p.indices step 7) { val r = ref.p[i]; if (r in 0.01f..0.8f) ra.add(r) }
            for (i in mov.p.indices step 7) { val a = mov.p[i]; if (a in 0.01f..0.8f) aa.add(a) }
            if (ra.size < 100 || aa.size < 100) return 1f
            ra.sort(); aa.sort()
            return (ra[ra.size / 2] / aa[aa.size / 2]).coerceIn(0.125f, 8f)
        }

        /** Their estimate_image_snr: sqrt(sum x^2 / sum var) over unclipped samples (normalised units). */
        fun snr(data: ShortArray, w: Int, h: Int, black: FloatArray, white: Float, a: Float, b: Float): Float {
            var top = 0.0; var bot = 0.0
            var y = 0
            while (y < h) {
                var x = (y / 2) % 3
                while (x < w) {
                    val p = (y and 1) * 2 + (x and 1)
                    val v = ((data[y * w + x].toInt() and 0xFFFF) - black[p]) / max(1f, white - black[p])
                    if (v > 0f && v < 1f) { top += v.toDouble() * v; bot += a.toDouble() * v + b }
                    x += 3
                }
                y += 3
            }
            return if (bot <= 0.0) 100f else sqrt(top / bot).toFloat()
        }

        private fun interp(x: Float, knots: Array<FloatArray>): Float {
            if (x <= knots[0][0]) return knots[0][1]
            for (i in 1 until knots.size) if (x <= knots[i][0]) {
                val t = (x - knots[i - 1][0]) / (knots[i][0] - knots[i - 1][0]); return knots[i - 1][1] + t * (knots[i][1] - knots[i - 1][1])
            }
            return knots.last()[1]
        }

        /** Tile size and kernel parameters from the SNR (their _COVARIANCE_SNR_KNOTS and resolve_snr). */
        class Params(snr: Float) {
            val tile = if (snr < 0.5f) 32 else if (snr < 2.7f) 64 else 16
            val sigmaDetail = interp(snr, arrayOf(floatArrayOf(8f, 0.33f), floatArrayOf(16f, 0.25f)))
            val kDenoise = interp(snr, arrayOf(floatArrayOf(6f, 5f), floatArrayOf(12f, 4f), floatArrayOf(30f, 3f)))
            val dTh = interp(snr, arrayOf(floatArrayOf(1f, 0.01f), floatArrayOf(4f, 0.002f), floatArrayOf(14f, 0.001f), floatArrayOf(30f, 0.001f)))
            val dTr = interp(snr, arrayOf(floatArrayOf(1f, 0.02f), floatArrayOf(3f, 0.015f), floatArrayOf(12f, 0.009f), floatArrayOf(30f, 0.006f)))
            val kStretch = 4f
            val kShrink = 2.2f
        }

        /**
         * Noise look-up table, 2 rows x [points] (their monte_carlo.py), for sqrt-domain brightness u in 0..1
         * (linear level u^2), raw variance a * level + b:
         * row 0: (Y error variance of the 3x3-weighted guide, Cg variance, Co variance, local std floor);
         * row 1: (green difference rms, variance of the difference of two guide lumas).
         * Co here is (r - b) / 2 as in the guide shader (their table used r/2 - b/4).
         */
        fun noiseLut(a: Float, b: Float, points: Int = 10, samples: Int = 4096, seed: Long = 0): FloatArray {
            val out = FloatArray(2 * points * 4)
            val wts = floatArrayOf(1f, 2f, 1f, 2f, 4f, 2f, 1f, 2f, 1f).map { it / 16f }
            val rnd = java.util.Random(seed)
            val d1 = FloatArray(samples * 36) { rnd.nextGaussian().toFloat() }
            val d2 = FloatArray(samples * 36) { rnd.nextGaussian().toFloat() }
            for (pi in 0 until points) {
                val u = pi / (points - 1f); val mean = u * u; val sig = sqrt(max(0f, b + a * mean))
                var yErr = 0.0; var c1 = 0.0; var c2 = 0.0; var yVar = 0.0; var gd = 0.0; var ld = 0.0
                val y1 = FloatArray(9)
                for (s in 0 until samples) {
                    var yw = 0f; var c1w = 0f; var c2w = 0f; var gdw = 0f; var y2w = 0f
                    for (k in 0 until 9) {
                        val o = (s * 9 + k) * 4
                        val r = sqrt(max(0f, mean + d1[o] * sig)); val g1 = sqrt(max(0f, mean + d1[o + 1] * sig))
                        val bb = sqrt(max(0f, mean + d1[o + 2] * sig)); val g2 = sqrt(max(0f, mean + d1[o + 3] * sig))
                        y1[k] = 0.25f * (r + g1 + g2 + bb)
                        yw += wts[k] * y1[k]; c1w += wts[k] * 0.25f * (-r + g1 + g2 - bb); c2w += wts[k] * 0.5f * (r - bb)
                        gdw += wts[k] * (g1 - g2) * (g1 - g2)
                        var y2 = 0f; for (c in 0 until 4) y2 += sqrt(max(0f, mean + d2[o + c] * sig)); y2w += 0.25f * y2
                        ld += ((y1[k] - 0.25f * y2) * (y1[k] - 0.25f * y2)).toDouble()
                    }
                    yErr += ((yw - u) * (yw - u)).toDouble(); c1 += (c1w * c1w).toDouble(); c2 += (c2w * c2w).toDouble(); gd += gdw.toDouble()
                    val m = y1.average(); var v = 0.0; for (k in 0 until 9) v += (y1[k] - m) * (y1[k] - m); yVar += v / 9
                }
                val o0 = pi * 4; val o1 = (points + pi) * 4
                out[o0] = (yErr / samples).toFloat(); out[o0 + 1] = (c1 / samples).toFloat(); out[o0 + 2] = (c2 / samples).toFloat()
                out[o0 + 3] = sqrt(yErr / samples + yVar / samples).toFloat()
                out[o1] = sqrt(gd / samples).toFloat(); out[o1 + 1] = (ld / (samples * 9)).toFloat()
            }
            return out
        }

        /**
         * Their unblocker: per 8x8-pixel tile of the reference, how much finer the texture is than at half resolution
         * (green, noise removed). Where tiles of the flow do not move together, the robustness is capped at 1 - score
         * there, so fine texture that a per-tile shift cannot follow is not merged into blocks. Grid (w/8) x (h/8).
         * [greens]: the two quad positions (index (y&1)*2 + (x&1)) holding green.
         */
        fun unblocker(data: ShortArray, w: Int, h: Int, black: FloatArray, white: Float, greens: IntArray, a: Float, b: Float,
                      t: Float = 0.05f, s: Float = 5.33f, fallback: Float = 0.2f): FloatArray {
            val ts = 8; val rows = h / ts; val cols = w / ts
            fun v(x: Int, y: Int): Float {
                val xx = x.coerceIn(0, w - 1); val yy = y.coerceIn(0, h - 1); val p = (yy and 1) * 2 + (xx and 1)
                return ((data[yy * w + xx].toInt() and 0xFFFF) - black[p]) / max(1f, white - black[p])
            }
            val green = BooleanArray(4) { it in greens }
            // full-resolution green: measured at green sites, mean of the 4 neighbours elsewhere
            fun gAt(x: Int, y: Int): Float = if (green[(y and 1) * 2 + (x and 1)]) v(x, y) else 0.25f * (v(x - 1, y) + v(x + 1, y) + v(x, y - 1) + v(x, y + 1))
            val score = FloatArray(rows * cols)
            val qw = w / 2; val qh = h / 2
            // half resolution: 2x2 mean of that green, [1,2,1] blurred
            val lr0 = FloatArray(qw * qh)
            for (qy in 0 until qh) for (qx in 0 until qw) lr0[qy * qw + qx] = 0.25f * (gAt(2 * qx, 2 * qy) + gAt(2 * qx + 1, 2 * qy) + gAt(2 * qx, 2 * qy + 1) + gAt(2 * qx + 1, 2 * qy + 1))
            val lrT = FloatArray(qw * qh); val lr = FloatArray(qw * qh)
            for (y in 0 until qh) for (x in 0 until qw) lrT[y * qw + x] = 0.25f * lr0[y * qw + max(0, x - 1)] + 0.5f * lr0[y * qw + x] + 0.25f * lr0[y * qw + min(qw - 1, x + 1)]
            for (y in 0 until qh) for (x in 0 until qw) lr[y * qw + x] = 0.25f * lrT[max(0, y - 1) * qw + x] + 0.5f * lrT[y * qw + x] + 0.25f * lrT[min(qh - 1, y + 1) * qw + x]
            for (ty in 0 until rows) for (tx in 0 until cols) {
                var s1 = 0.0; var s2 = 0.0
                for (y in ty * ts until ty * ts + ts) for (x in tx * ts until tx * ts + ts) { val g = gAt(x, y).toDouble(); s1 += g; s2 += g * g }
                val n = (ts * ts).toDouble(); val mean = s1 / n
                var fine = sqrt(max(0.0, s2 / n - mean * mean))
                fine = max(0.0, fine - sqrt(max(0.0, b + mean * a)))
                var c1 = 0.0; var c2 = 0.0
                for (y in ty * 4 until ty * 4 + 4) for (x in tx * 4 until tx * 4 + 4) { val g = lr[min(qh - 1, y) * qw + min(qw - 1, x)].toDouble(); c1 += g; c2 += g * g }
                val cm = c1 / 16; val coarse = sqrt(max(0.0, c2 / 16 - cm * cm))
                score[ty * cols + tx] = if (coarse != 0.0) ((fallback * fine / coarse / s - t).toFloat()).coerceIn(0f, 1f) else if (fine > 0) fallback else 0f
            }
            return score
        }

        /** Gaussian kernel weight helper for tests: exp(-0.5 d^2 / s^2). */
        fun gauss(d: Float, s: Float) = exp(-0.5f * d * d / (s * s))
    }
}

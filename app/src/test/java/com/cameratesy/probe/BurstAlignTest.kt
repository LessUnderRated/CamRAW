package com.cameratesy.probe

import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

/** Synthetic scenes and Bayer bursts shared by the burst tests. */
object SynthBurst {
    private fun hash(x: Int, y: Int, s: Int): Float {
        var h = x * 374761393 + y * 668265263 + s * 982451653
        h = (h xor (h ushr 13)) * 1274126177
        return ((h xor (h ushr 16)) and 0xFFFFFF) / 16777215f
    }
    private fun smooth(t: Float) = t * t * (3 - 2 * t)
    private fun vnoise(x: Float, y: Float, s: Int): Float {
        val ix = floor(x).toInt(); val iy = floor(y).toInt(); val fx = smooth(x - ix); val fy = smooth(y - iy)
        val a = hash(ix, iy, s); val b = hash(ix + 1, iy, s); val c = hash(ix, iy + 1, s); val d = hash(ix + 1, iy + 1, s)
        return (a + (b - a) * fx) + ((c + (d - c) * fx) - (a + (b - a) * fx)) * fy
    }

    /** Linear RGB scene at continuous position (x, y) in reference pixels: textures at several scales, edges, a disc. */
    fun scene(x: Float, y: Float, out: FloatArray) {
        var l = 0f; var amp = 0.5f; var f = 1f / 64f
        for (o in 0 until 6) { l += amp * vnoise(x * f, y * f, o); amp *= 0.55f; f *= 2f }
        val stripes = if (((x * 0.13f + y * 0.05f).toInt()) % 2 == 0) 1f else 0.55f
        val hue = vnoise(x / 150f, y / 150f, 9)
        val base = 0.03f + 0.6f * l * l * stripes
        out[0] = base * (0.6f + 0.8f * hue); out[1] = base; out[2] = base * (1.3f - 0.7f * hue)
        val dx = x - 300f; val dy = y - 200f
        if (dx * dx + dy * dy < 60f * 60f) { out[0] = 0.7f; out[1] = 0.25f; out[2] = 0.1f }
        // thin dark lines (0.9 px wide, every 7 px) at several angles: where stair-steps and zippers show
        if (y in 480f..740f && x in 60f..630f) {
            val band = ((x - 60f) / 95f).toInt()
            val ang = floatArrayOf(3f, 12f, 30f, 45f, 70f, 86f)[band.coerceIn(0, 5)] * Math.PI.toFloat() / 180f
            val t = x * kotlin.math.cos(ang) + y * kotlin.math.sin(ang)
            val m = ((t % 7f) + 7f) % 7f
            if (m < 0.9f) { out[0] *= 0.15f; out[1] *= 0.15f; out[2] *= 0.15f }
        }
    }

    /**
     * Bayer frame (cfa pattern [pat], index (y&1)*2+(x&1) -> 0 R 1 G 2 B) of the scene seen through a camera displaced by
     * ([tx], [ty]) px and rotated [rot] rad about the centre, with Poisson-Gaussian noise var = a*x + b, 12-bit.
     * [mover]: (cx, cy, r, ox, oy) a disc of other colour moved by (ox, oy) - something moving in the scene.
     */
    fun bayer(w: Int, h: Int, pat: IntArray, tx: Float, ty: Float, rot: Float, a: Float, b: Float, seed: Long,
              black: Float = 256f, white: Float = 4095f, mover: FloatArray? = null): ShortArray {
        val r = java.util.Random(seed); val c = FloatArray(3); val out = ShortArray(w * h)
        val cs = cos(rot); val sn = sin(rot); val cx = w / 2f; val cy = h / 2f
        for (y in 0 until h) for (x in 0 until w) {
            val px = x + 0.5f - cx; val py = y + 0.5f - cy
            val sx = cs * px - sn * py + cx + tx; val sy = sn * px + cs * py + cy + ty
            // 2x2 supersampled pixel aperture
            var v = 0f; val ch = pat[(y and 1) * 2 + (x and 1)]
            for (j in 0 until 3) for (i in 0 until 3) {
                val qx = sx - 1f / 3f + i / 3f; val qy = sy - 1f / 3f + j / 3f
                scene(qx, qy, c)
                if (mover != null) { val ddx = qx - mover[0] - mover[3]; val ddy = qy - mover[1] - mover[4]; if (ddx * ddx + ddy * ddy < mover[2] * mover[2]) { c[0] = 0.1f; c[1] = 0.6f; c[2] = 0.7f } }
                v += c[ch] / 9f
            }
            val n = v + sqrt(max(0f, a * v + b)) * r.nextGaussian().toFloat()
            out[y * w + x] = (black + n * (white - black)).coerceIn(0f, 4095f).toInt().toShort()
        }
        return out
    }
}

class BurstAlignTest {
    @Test fun alignsSubPixelShiftAndRotation() {
        val pool = Executors.newFixedThreadPool(4)
        val al = BurstAlign(pool, 4)
        val w = 1024; val h = 768; val pat = intArrayOf(1, 2, 0, 1)
        val black = FloatArray(4) { 256f }
        val ref = SynthBurst.bayer(w, h, pat, 0f, 0f, 0f, 2e-4f, 1e-5f, 1)
        // 13.3 / -7.6 px shift (6.65 / -3.8 grey px) and 0.3 degrees of roll
        val rot = 0.3f * Math.PI.toFloat() / 180f
        val mov = SynthBurst.bayer(w, h, pat, 13.3f, -7.6f, rot, 2e-4f, 1e-5f, 2)
        val gr = al.grey(ref, w, h, black, 4095f); val gm = al.grey(mov, w, h, black, 4095f)
        val cfg = al.config(gr, 16)
        println("levels ${cfg.tiles.size} tiles ${cfg.tiles.joinToString()}")
        val f = al.align(al.reference(gr, cfg), gm)
        // expected: moving frame sampled at reference position p + d, d = R(p - c) + c + t - p (in grey px = raw / 2)
        var err = 0.0; var worst = 0f; var n = 0; val all = ArrayList<Float>()
        val cs = cos(rot); val sn = sin(rot)
        for (ty in 1 until f.ty - 1) for (tx in 1 until f.tx - 1) {
            val gx = tx * 8 + 8f; val gy = ty * 8 + 8f                   // tile centre, grey px
            // mov(q + d) = ref(q): R(q + d - c) + c + t = q  ->  d = R^-1 (q - c - t) - (q - c)
            val qx = 2 * gx - w / 2f - 13.3f; val qy = 2 * gy - h / 2f + 7.6f
            val ex = (cs * qx + sn * qy - (2 * gx - w / 2f)) / 2f; val ey = (-sn * qx + cs * qy - (2 * gy - h / 2f)) / 2f
            val i = ty * f.tx + tx
            // the uniform disc (scene centre 300,200 r 60 raw px) has no texture to align on: excluded
            val ddx = 2 * gx - 300f; val ddy = 2 * gy - 200f
            if (ddx * ddx + ddy * ddy < 80f * 80f) continue
            val e = sqrt((f.dx[i] - ex) * (f.dx[i] - ex) + (f.dy[i] - ey) * (f.dy[i] - ey))
            err += e; worst = max(worst, e); n++; all += e
        }
        val mean = err / n; all.sort(); val p99 = all[(all.size * 0.99).toInt()]
        println("flow error mean %.3f p99 %.3f worst %.3f grey px over %d tiles".format(mean, p99, worst, n))
        assertTrue("mean flow error $mean grey px", mean < 0.08)
        assertTrue("99th percentile flow error $p99 grey px", p99 < 0.3f)
        pool.shutdown()
    }

    @Test fun noiseLutIsSane() {
        val lut = BurstAlign.noiseLut(2e-4f, 1e-5f)
        // variance of the guide luma grows with brightness for shot noise in linear, but in sqrt domain ~ a/4 at mid levels
        val mid = lut[5 * 4]; val hi = lut[9 * 4]
        println("Y err var mid %.3g hi %.3g, floor %.3g".format(mid, hi, lut[5 * 4 + 3]))
        assertTrue(mid > 1e-6f && mid < 1e-4f)
        assertTrue(abs(hi - mid) / mid < 0.8f)
    }
}

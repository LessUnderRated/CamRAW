package com.cameratesy.probe

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Known grain (strength rising with brightness, Gaussian-correlated like the renderer draws it) on a brightness ramp
 * with a textured stripe: the estimator must recover strength per bin, chroma strength, and grain size.
 */
class NoiseProfileTest {
    /** Unit-variance white noise filtered by the renderer's grain kernel. */
    private fun grain(w: Int, h: Int, sigma: Float, rnd: Random): FloatArray {
        val wh = FloatArray(w * h) { rnd.nextGaussian().toFloat() }
        val k = NoiseProfile.kernel(sigma); val r = k.size / 2
        if (r == 0) return wh
        val tmp = FloatArray(w * h); val out = FloatArray(w * h)
        for (y in 0 until h) for (x in 0 until w) { var a = 0f; for (i in k.indices) a += k[i] * wh[y * w + (x + i - r).coerceIn(0, w - 1)]; tmp[y * w + x] = a }
        for (y in 0 until h) for (x in 0 until w) { var a = 0f; for (i in k.indices) a += k[i] * tmp[(y + i - r).coerceIn(0, h - 1) * w + x]; out[y * w + x] = a }
        return out
    }

    private fun image(w: Int, h: Int, sigY: (Float) -> Float, sizeY: Float, sigC: Float, sizeC: Float, seed: Long): IntArray {
        val rnd = Random(seed)
        val gy = grain(w, h, sizeY, rnd); val gb = grain(w, h, sizeC, rnd); val gr = grain(w, h, sizeC, rnd)
        return IntArray(w * h) { i ->
            val x = i % w; val y = i / w
            var base = 0.05f + 0.9f * x / (w - 1f)
            if (y in h / 3 until h / 3 + 60) base += 0.08f * sin(x * 0.7f) * sin(y * 0.9f)   // texture: must not inflate
            val l = base + gy[i] * sigY(base); val dcb = gb[i] * sigC; val dcr = gr[i] * sigC
            val r = l + dcr; val b = l + dcb; val g = l - (0.2126f * dcr + 0.0722f * dcb) / 0.7152f
            fun q(v: Float) = (v.coerceIn(0f, 1f) * 255f).roundToInt()
            (0xFF shl 24) or (q(r) shl 16) or (q(g) shl 8) or q(b)
        }
    }

    @Test fun recoversStrengthAndSize() {
        val w = 1600; val h = 1200
        val sig = { l: Float -> 0.008f + 0.03f * l }
        for ((sy, sc) in listOf(0f to 0f, 0.8f to 1.2f, 1.3f to 0.7f, 2f to 2.5f)) {
            val p = NoiseProfile.estimate(image(w, h, sig, sy, 0.02f, sc, 7), w, h)
            println("true size Y $sy C $sc -> $p")
            for (b in 1 until NoiseProfile.BINS - 1) {
                val want = sig((b + 0.5f) / NoiseProfile.BINS)
                assertEquals("bin $b (size $sy)", want, p.y[b], want * 0.2f)
            }
            assertEquals(0.02f, p.c, 0.02f * 0.2f)
            assertEquals("Y size", sy, p.ySize, 0.15f + 0.1f * sy)
            assertEquals("C size", sc, p.cSize, 0.15f + 0.1f * sc)
        }
    }

    @Test fun tileHasTheProfileSize() {
        for (sz in listOf(0f, 1f, 2f)) {
            val n = 256; val t = NoiseProfile.tile(NoiseProfile.P(FloatArray(8), 0f, sz, sz), n)
            val v = FloatArray(n * n) { (((t[it] shr 16) and 255) - 128) / 32f }
            var p = 0.0; var c = 0.0
            for (y in 0 until n) for (x in 0 until n) { p += v[y * n + x] * v[y * n + x]; c += v[y * n + x] * v[y * n + (x + 1) % n] }
            val want = if (sz == 0f) 0f else { val k = NoiseProfile.kernel(sz); (0 until k.size - 1).sumOf { (k[it] * k[it + 1]).toDouble() }.toFloat() }
            println("tile size $sz: var %.3f rho %.3f (want %.3f)".format(p / (n * n), c / p, want))
            assertEquals(1.0, p / (n * n), 0.08); assertEquals(want.toDouble(), c / p, 0.03)
        }
    }

    @Test fun cleanImageReadsNearZero() {
        val w = 800; val h = 600
        val p = NoiseProfile.estimate(image(w, h, { 0f }, 0f, 0f, 0f, 3), w, h)
        println("clean: $p")
        assertTrue(p.y.all { it < 0.003f }); assertTrue(p.c < 0.003f)
    }

    /** -Dnoise.in=<photo.ppm> -Dnoise.out=<prefix>: profile of a real photo, plus its grain tile (PPM) and JSON for the harness. */
    @Test fun realPhoto() {
        val inp = System.getProperty("noise.in")?.takeIf { it.isNotEmpty() } ?: return
        val b = java.io.File(inp).readBytes()
        var pos = 0; val tok = ArrayList<String>()
        while (tok.size < 4) { val sb = StringBuilder(); while (b[pos].toInt().toChar().isWhitespace()) pos++; while (!b[pos].toInt().toChar().isWhitespace()) sb.append(b[pos++].toInt().toChar()); tok += sb.toString() }
        pos++
        val w = tok[1].toInt(); val h = tok[2].toInt()
        val px = IntArray(w * h) { val o = pos + it * 3; (0xFF shl 24) or ((b[o].toInt() and 255) shl 16) or ((b[o + 1].toInt() and 255) shl 8) or (b[o + 2].toInt() and 255) }
        val t0 = System.currentTimeMillis(); val p = NoiseProfile.estimate(px, w, h); val t1 = System.currentTimeMillis()
        val tile = NoiseProfile.tile(p); val t2 = System.currentTimeMillis()
        println("real ${w}x$h: $p (estimate ${t1 - t0} ms, tile ${t2 - t1} ms)")
        val out = System.getProperty("noise.out")!!
        val tb = ByteArray(512 * 512 * 3); for (i in tile.indices) { tb[i * 3] = (tile[i] shr 16).toByte(); tb[i * 3 + 1] = (tile[i] shr 8).toByte(); tb[i * 3 + 2] = tile[i].toByte() }
        java.io.File("$out.ppm").outputStream().use { it.write("P6\n512 512\n255\n".toByteArray()); it.write(tb) }
        val q = '"'
        java.io.File("$out.json").writeText("{${q}y$q:[" + p.y.joinToString(",") + "],${q}c$q:${p.c},${q}ySize$q:${p.ySize},${q}cSize$q:${p.cSize},${q}w$q:$w}")
    }
}

package com.cameratesy.probe

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.sin

/**
 * Synthetic RAW: a known linear-sRGB scene is pushed backwards through the camera model (inverse colour matrix,
 * inverse WB, lens shading falloff, black level, 10-bit-ish white level) and mosaicked in each CFA layout.
 * The develop must give the scene back (sRGB-encoded) and the exposure solve must hit the target median.
 */
class RawDevelopTest {
    private val w = 320; private val h = 240

    private fun scene(x: Int, y: Int): FloatArray {
        // smooth colour field + a few flat patches (demosaic is exact on smooth data, up to MHC's small bias)
        val r = 0.05f + 0.35f * (0.5f + 0.5f * sin(x * 0.02f)); val g = 0.05f + 0.3f * (0.5f + 0.5f * sin(y * 0.025f + 1f))
        val b = 0.04f + 0.25f * (0.5f + 0.5f * sin((x + y) * 0.015f + 2f))
        return floatArrayOf(r, g, b)
    }

    private fun inv3(m: FloatArray): FloatArray {
        val a = m[0]; val b = m[1]; val c = m[2]; val d = m[3]; val e = m[4]; val f = m[5]; val g = m[6]; val hh = m[7]; val i = m[8]
        val det = a * (e * i - f * hh) - b * (d * i - f * g) + c * (d * hh - e * g)
        return floatArrayOf(e * i - f * hh, c * hh - b * i, b * f - c * e, f * g - d * i, a * i - c * g, c * d - a * f, d * hh - e * g, b * g - a * hh, a * e - b * d).map { it / det }.toFloatArray()
    }

    private fun makeRaw(cfa: Int): RawDevelop.Input {
        val pat = when (cfa) { 1 -> intArrayOf(1, 0, 2, 1); 2 -> intArrayOf(1, 2, 0, 1); 3 -> intArrayOf(2, 1, 1, 0); else -> intArrayOf(0, 1, 1, 2) }
        val ccm = floatArrayOf(1.6f, -0.45f, -0.15f, -0.25f, 1.45f, -0.2f, 0.02f, -0.5f, 1.48f)
        val inv = inv3(ccm); val gains = floatArrayOf(2.1f, 1f, 1f, 1.7f)
        val black = floatArrayOf(64f, 64f, 64f, 64f); val white = 1023f
        val mapW = 17; val mapH = 13
        val shading = FloatArray(mapW * mapH * 4)
        for (j in 0 until mapH) for (i in 0 until mapW) {
            val dx = i / (mapW - 1f) - 0.5f; val dy = j / (mapH - 1f) - 0.5f
            val gn = 1f + 2.2f * (dx * dx + dy * dy)          // up to ~1.55x in the corners
            for (c in 0 until 4) shading[(j * mapW + i) * 4 + c] = gn
        }
        val data = ShortArray(w * h)
        for (y in 0 until h) for (x in 0 until w) {
            val s = scene(x, y)
            val cam = FloatArray(3) { k -> inv[k * 3] * s[0] + inv[k * 3 + 1] * s[1] + inv[k * 3 + 2] * s[2] }
            val p = ((y and 1) shl 1) or (x and 1); val c = pat[p]
            val gain = when (c) { 0 -> gains[0]; 2 -> gains[3]; else -> 1f }
            val dx = x / (w - 1f) - 0.5f; val dy = y / (h - 1f) - 0.5f
            val fall = 1f / (1f + 2.2f * (dx * dx + dy * dy))
            val v = cam[c] / gain * fall
            data[y * w + x] = (black[p] + v * (white - black[p])).coerceIn(0f, 1023f).toInt().toShort()
        }
        return RawDevelop.Input(w, h, data, cfa, black, white, gains, ccm, shading, mapW, mapH)
    }

    @Test fun developRecoversSceneForEveryCfa() {
        RawDevelop(4).use { dev ->
            for (cfa in 0..3) {
                val out = dev.develop(makeRaw(cfa), 0f, half = false)
                var err = 0.0; var n = 0
                for (y in 4 until h - 4) for (x in 4 until w - 4) {
                    val s = scene(x, y); val c = out.argb[y * w + x]
                    val got = floatArrayOf(((c shr 16) and 255) / 255f, ((c shr 8) and 255) / 255f, (c and 255) / 255f)
                    for (k in 0 until 3) { err += abs(got[k] - RawDevelop.enc(s[k])); n++ }
                }
                val mae = err / n * 255
                println("cfa $cfa: mean abs error %.2f / 255 (%d ms)".format(mae, out.ms))
                assertTrue("cfa $cfa mae $mae", mae < 2.0)
                val half = dev.develop(makeRaw(cfa), 0f, half = true)
                assertEquals(w / 2, half.w)
            }
        }
    }

    @Test fun exposureSolveHitsTarget() {
        // tone-curve LUT: neutral gamma-ish curve, monotonic
        val n = CpuLut.N; val d = FloatArray(n * n * n * 3)
        for (b in 0 until n) for (g in 0 until n) for (r in 0 until n) {
            val o = ((b * n + g) * n + r) * 3
            d[o] = (r / 31f).pow(0.7f); d[o + 1] = (g / 31f).pow(0.7f); d[o + 2] = (b / 31f).pow(0.7f)
        }
        val lut = CpuLut(d)
        RawDevelop(2).use { dev ->
            val st = dev.stats(makeRaw(0), 4)
            val ev = dev.solveExposure(st, lut, 0.55f)
            // check: the median after the solve is the target
            val o = FloatArray(3); val g = 2f.pow(ev)
            val lum = (0 until st.size / 3).map { i -> lut.apply(RawDevelop.enc(st[i * 3] * g), RawDevelop.enc(st[i * 3 + 1] * g), RawDevelop.enc(st[i * 3 + 2] * g), o); 0.2126f * o[0] + 0.7152f * o[1] + 0.0722f * o[2] }.sorted()
            println("solved EV %.3f median %.3f".format(ev, lum[lum.size / 2]))
            assertEquals(0.55f, lum[lum.size / 2], 0.01f)
        }
    }

    /** -Draw.in=<dump from tools/filmsim/dump_dng.py> -Draw.luts=<a.rgb,b.rgb> -Draw.out=<prefix>: develop a real phone DNG. */
    @Test fun realDng() {
        val inp = System.getProperty("raw.in")?.takeIf { it.isNotEmpty() } ?: return
        val b = java.io.File(inp).readBytes(); val bb = java.nio.ByteBuffer.wrap(b).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        val w = bb.int; val h = bb.int; val cfa = bb.int
        val black = FloatArray(4) { bb.float }; val white = bb.float; val gains = FloatArray(4) { bb.float }; val ccm = FloatArray(9) { bb.float }
        val target = bb.float
        val data = ShortArray(w * h); bb.asShortBuffer().get(data)
        val raw = RawDevelop.Input(w, h, data, cfa, black, white, gains, ccm)
        val out = System.getProperty("raw.out")!!
        RawDevelop().use { dev ->
            val luts = System.getProperty("raw.luts")!!.split(",").map { f ->
                val px = java.io.File(f).readBytes(); CpuLut.fromStrip(IntArray(1024 * 32) { ((px[it * 3].toInt() and 255) shl 16) or ((px[it * 3 + 1].toInt() and 255) shl 8) or (px[it * 3 + 2].toInt() and 255) })
            }
            val t0 = System.currentTimeMillis()
            val ev = dev.solveExposure(dev.stats(raw), luts[0], target)
            val img = dev.develop(raw, ev)
            println("real: ${w}x$h EV %.2f develop %d ms, total %d ms".format(ev, img.ms, System.currentTimeMillis() - t0))
            val o = FloatArray(3)
            for ((k, lut) in (listOf<CpuLut?>(null) + luts).withIndex()) {
                val bytes = ByteArray(img.w * img.h * 3)
                for (i in 0 until img.w * img.h) {
                    val c = img.argb[i]; var r = ((c shr 16) and 255) / 255f; var g = ((c shr 8) and 255) / 255f; var bl = (c and 255) / 255f
                    if (lut != null) { lut.apply(r, g, bl, o); r = o[0]; g = o[1]; bl = o[2] }
                    bytes[i * 3] = (r * 255 + 0.5f).toInt().toByte(); bytes[i * 3 + 1] = (g * 255 + 0.5f).toInt().toByte(); bytes[i * 3 + 2] = (bl * 255 + 0.5f).toInt().toByte()
                }
                java.io.File("${out}_$k.ppm").outputStream().use { it.write("P6\n${img.w} ${img.h}\n255\n".toByteArray()); it.write(bytes) }
            }
        }
    }
}

package com.cameratesy.probe

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.abs
import kotlin.math.max

class PhoneLookTest {

    private fun provia(): CpuLut {
        val f = listOf("../.cache/assets/luts/filmsim/abs/provia.png", ".cache/assets/luts/filmsim/abs/provia.png").map(::File).first { it.exists() }
        return CpuLut.fromStrip(png(f.readBytes()))
    }

    /** Minimal PNG reader (8-bit RGB/RGBA, not interlaced) -> ARGB. */
    private fun png(b: ByteArray): IntArray {
        fun u32(i: Int) = ((b[i].toInt() and 255) shl 24) or ((b[i + 1].toInt() and 255) shl 16) or ((b[i + 2].toInt() and 255) shl 8) or (b[i + 3].toInt() and 255)
        var i = 8; var w = 0; var h = 0; var ct = 0; val idat = java.io.ByteArrayOutputStream()
        while (i < b.size) {
            val len = u32(i); val type = String(b, i + 4, 4)
            if (type == "IHDR") { w = u32(i + 8); h = u32(i + 12); ct = b[i + 17].toInt() }
            if (type == "IDAT") idat.write(b, i + 8, len)
            i += 12 + len
        }
        val bpp = if (ct == 6) 4 else 3; val stride = w * bpp
        val raw = java.util.zip.InflaterInputStream(idat.toByteArray().inputStream()).readBytes()
        val cur = ByteArray(stride); val prev = ByteArray(stride); val out = IntArray(w * h)
        for (y in 0 until h) {
            val f = raw[y * (stride + 1)].toInt()
            for (x in 0 until stride) {
                val v = raw[y * (stride + 1) + 1 + x].toInt() and 255
                val a = if (x >= bpp) cur[x - bpp].toInt() and 255 else 0; val up = prev[x].toInt() and 255
                val c = if (x >= bpp) prev[x - bpp].toInt() and 255 else 0
                val pr = when (f) { 1 -> a; 2 -> up; 3 -> (a + up) / 2; 4 -> { val p = a + up - c; val pa = abs(p - a); val pb = abs(p - up); val pc = abs(p - c); if (pa <= pb && pa <= pc) a else if (pb <= pc) up else c }; else -> 0 }
                cur[x] = (v + pr).toByte()
            }
            for (x in 0 until w) out[y * w + x] = (0xFF shl 24) or ((cur[x * bpp].toInt() and 255) shl 16) or ((cur[x * bpp + 1].toInt() and 255) shl 8) or (cur[x * bpp + 2].toInt() and 255)
            cur.copyInto(prev)
        }
        return out
    }

    @Test fun inverseProviaRoundTrips() {
        val lut = provia(); val inv = PhoneLook.inverse(lut)
        val o = FloatArray(3); val back = FloatArray(3)
        var worst = 0f
        for (c in listOf(floatArrayOf(0.5f, 0.5f, 0.5f), floatArrayOf(0.8f, 0.2f, 0.15f), floatArrayOf(0.3f, 0.45f, 0.7f), floatArrayOf(0.9f, 0.8f, 0.6f), floatArrayOf(0.2f, 0.25f, 0.2f))) {
            lut.apply(c[0], c[1], c[2], o)          // a "phone" colour Provia can produce
            inv.apply(o[0], o[1], o[2], back)
            lut.apply(back[0], back[1], back[2], back)
            worst = max(worst, (0..2).maxOf { abs(back[it] - o[it]) })
        }
        assertTrue("Provia(inverse(x)) off by $worst", worst < 0.03f)
    }

    /** Synthetic scene; the "JPEG" is the same scene scaled 2%, shifted, at another size, with redder reds and a blown patch. */
    @Test fun registersAndCarriesThePhonesLook() {
        val gw = 240; val gh = 180
        fun scene(x: Float, y: Float): FloatArray {          // x, y in 0..1
            val chk = ((x * 8).toInt() + (y * 6).toInt()) % 2 == 0
            val lit = (1f - ((x - 0.7f) * (x - 0.7f) + (y - 0.3f) * (y - 0.3f)) * 6f).coerceIn(0.2f, 1f)
            return if (chk) floatArrayOf(0.75f * lit, 0.2f * lit, 0.18f * lit) else floatArrayOf(0.12f, 0.12f, 0.13f)
        }
        val dev = FloatArray(gw * gh * 3)
        for (y in 0 until gh) for (x in 0 until gw) scene((x + 0.5f) / gw, (y + 0.5f) / gh).copyInto(dev, (y * gw + x) * 3)
        val bw = 200; val bh = 150; val s = 1.02f; val tx = 0.01f
        val jpg = FloatArray(bw * bh * 3)
        for (y in 0 until bh) for (x in 0 until bw) {
            // jpeg pixel -> scene position (inverse of develop -> jpeg: centre + s * p + shift)
            val u = 0.5f + ((x + 0.5f) / bw - 0.5f - tx * 1.25f) / s; val v = 0.5f + ((y + 0.5f) / bh - 0.5f) / s
            val c = scene(u, v)
            val red = c[0] > 2 * c[1]
            val o = (y * bw + x) * 3
            jpg[o] = if (red) (c[0] * 1.3f).coerceAtMost(1f) else c[0]; jpg[o + 1] = if (red) c[1] * 0.6f else c[1]; jpg[o + 2] = c[2]
        }
        val id = CpuLut(FloatArray(CpuLut.N * CpuLut.N * CpuLut.N * 3).also { d ->
            val n = CpuLut.N; for (b in 0 until n) for (g in 0 until n) for (r in 0 until n) { val i = ((b * n + g) * n + r) * 3; d[i] = r / (n - 1f); d[i + 1] = g / (n - 1f); d[i + 2] = b / (n - 1f) }
        })
        val m = PhoneLook.build(dev, gw, gh, jpg, bw, bh, id)
        assertNotNull(m); m!!
        println(m.info)
        assertTrue(m.info, m.info.contains("correlation 0.9"))
        // a red cell in the lit area gets the phone's redder red; a dark cell is left (almost) alone
        val rx = (0.6875f * gw).toInt(); val ry = (0.25f * gh).toInt()          // centre of a red square near the light
        val i = (ry * gw + rx) * 3
        assertTrue("red channel up: ${m.diff[i]}", m.diff[i] > 0.1f)
        assertTrue("green down: ${m.diff[i + 1]}", m.diff[i + 1] < -0.03f)
        val kx = (0.5625f * gw).toInt(); val k = (ry * gw + kx) * 3          // a dark square
        assertEquals(0f, m.diff[k], 0.03f)
        // nothing in common -> no map
        val noise = java.util.Random(1).let { r -> FloatArray(bw * bh * 3) { r.nextFloat() } }
        assertNull(PhoneLook.build(dev, gw, gh, noise, bw, bh, id))
    }

    /** A window blown in the phone's JPEG and kept by the RAW: its picture stays, brighter than the wall; the wall gets the phone's brightness. */
    @Test fun blownPhoneHighlightsKeepTheRaws() {
        val n = 4000; val dev = FloatArray(n * 3); val phone = FloatArray(n * 3)
        for (i in 0 until n) { val v = i / (n - 1f)                    // develop levels 0..1; the phone brighter, white from 0.7 on
            for (c in 0..2) { dev[i * 3 + c] = v; phone[i * 3 + c] = (v / 0.7f).coerceAtMost(1f) } }
        val diff = FloatArray(n * 3) { phone[it] - dev[it] }; PhoneLook.keepHighlights(diff, dev)
        val out = FloatArray(n) { dev[it * 3] + diff[it * 3] }
        for (i in 0 until n) if (phone[i * 3] < 0.8f) assertEquals(phone[i * 3], out[i], 1e-5f)
        for (i in 1 until n) assertTrue("brightness order at $i: ${out[i - 1]} -> ${out[i]}", out[i] >= out[i - 1] - 1e-4f)
        assertTrue("0.75 still white: ${out[(0.75f * n).toInt()]}", out[(0.75f * n).toInt()] < 0.93f)
        assertEquals(1f, out[n - 1], 0.01f)
        // blown in the RAW too: white stays white
        val d2 = FloatArray(300) { if (it < 150) 0.5f else 1f }; val e2 = FloatArray(300) { if (it < 150) 0.1f else 0f }; PhoneLook.keepHighlights(e2, d2)
        assertEquals(1f, d2[200] + e2[200], 1e-4f)
    }
}

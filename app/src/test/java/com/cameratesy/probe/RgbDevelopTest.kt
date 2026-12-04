package com.cameratesy.probe

import org.junit.Assert.assertTrue
import org.junit.Test

/** The develop of a merged burst with all three colours measured (Input.rgb) keeps more detail than demosaicing. */
class RgbDevelopTest {
    @Test fun rgbInputBeatsDemosaic() {
        val w = 512; val h = 384; val pat = intArrayOf(1, 2, 0, 1); val c = FloatArray(3)
        val truth = Array(3) { FloatArray(w * h) }
        for (y in 0 until h) for (x in 0 until w) { SynthBurst.scene(x + 0.5f, y + 0.5f, c); for (k in 0 until 3) truth[k][y * w + x] = c[k] }
        val planes = Array(3) { k -> ShortArray(w * h) { HdrBurst.enc(truth[k][it]) } }
        val data = ShortArray(w * h) { i -> planes[pat[((i / w) and 1) * 2 + ((i % w) and 1)]][i] }
        val id = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f); val g = floatArrayOf(1f, 1f, 1f, 1f)
        val black = FloatArray(4) { HdrBurst.B0 }; val white = HdrBurst.B0 + HdrBurst.RANGE
        val bayer = RawDevelop.Input(w, h, data, 2, black, white, g, id)
        val rgb = RawDevelop.Input(w, h, data, 2, black, white, g, id, rgb = planes)
        fun err(o: RawDevelop.Output): Double {
            var e = 0.0; var n = 0
            for (y in 8 until h - 8) for (x in 8 until w - 8) {
                val p = o.argb[y * w + x]; val gv = RawDevelop.dec(((p shr 8) and 255) / 255f)
                val t = truth[1][y * w + x]; e += (gv - t) * (gv - t); n++
            }
            return 10 * kotlin.math.log10(1.0 / (e / n))
        }
        val (eb, er) = RawDevelop().use { d -> err(d.develop(bayer, 0f, half = false, denoise = 0f)) to err(d.develop(rgb, 0f, half = false, denoise = 0f)) }
        println("green PSNR demosaic %.2f dB · measured RGB %.2f dB".format(eb, er))
        assertTrue("RGB path $er dB vs demosaic $eb dB", er > eb + 1.0)
    }
}

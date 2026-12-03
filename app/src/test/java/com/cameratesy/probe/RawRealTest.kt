package com.cameratesy.probe

import org.junit.Test
import kotlin.math.ln

/**
 * Real phone DNG (dump from tools/filmsim/dump_dng.py), developed as shot and again after multiplying the sensor data
 * by raw.over and clipping it at the white level - the same scene over-exposed, with the as-shot develop as the truth.
 * -Draw.in=<dump.bin> -Draw.luts=<provia.rgb> -Draw.dbg=<out dir> [-Draw.over=4]
 */
class RawRealTest {
    private fun save(o: RawDevelop.Output, f: java.io.File) {
        val b = ByteArray(o.w * o.h * 3); for (i in 0 until o.w * o.h) { val c = o.argb[i]; b[i * 3] = (c shr 16).toByte(); b[i * 3 + 1] = (c shr 8).toByte(); b[i * 3 + 2] = c.toByte() }
        f.outputStream().use { it.write("P6\n${o.w} ${o.h}\n255\n".toByteArray()); it.write(b) }
    }

    @Test fun overexposed() {
        val inp = System.getProperty("raw.in")?.takeIf { it.isNotEmpty() } ?: return
        val dir = System.getProperty("raw.dbg")?.takeIf { it.isNotEmpty() } ?: return
        val k = System.getProperty("raw.over")?.takeIf { it.isNotEmpty() }?.toFloat() ?: 4f
        val tag = java.io.File(inp).nameWithoutExtension
        val b = java.io.File(inp).readBytes(); val bb = java.nio.ByteBuffer.wrap(b).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        val w = bb.int; val h = bb.int; val cfa = bb.int
        val black = FloatArray(4) { bb.float }; val white = bb.float; val gains = FloatArray(4) { bb.float }; val ccm = FloatArray(9) { bb.float }
        val target = bb.float
        val data = ShortArray(w * h); bb.asShortBuffer().get(data)
        val raw = RawDevelop.Input(w, h, data, cfa, black, white, gains, ccm)
        val px = java.io.File(System.getProperty("raw.luts")!!.split(",")[0]).readBytes()
        val lut = CpuLut.fromStrip(IntArray(1024 * 32) { ((px[it * 3].toInt() and 255) shl 16) or ((px[it * 3 + 1].toInt() and 255) shl 8) or (px[it * 3 + 2].toInt() and 255) })
        RawDevelop().use { dev ->
            val st = dev.stats(raw); val ev = dev.solveExposure(st, lut, target)
            val a = dev.develop(raw, ev, white = dev.whitePoint(st, ev)); save(a, java.io.File(dir, "${tag}_asshot.ppm"))
            println("$tag as shot: EV %.2f, ${a.ms} ms".format(ev))
            val over = ShortArray(w * h) { i -> val p = ((i / w and 1) shl 1) or (i % w and 1); (black[p] + ((data[i].toInt() and 0xFFFF) - black[p]) * k).coerceIn(0f, white).toInt().toShort() }
            val o = dev.develop(RawDevelop.Input(w, h, over, cfa, black, white, gains, ccm), ev - ln(k) / ln(2f)); save(o, java.io.File(dir, "${tag}_over.ppm"))
            println("$tag x$k: ${o.ms} ms")
            val n = dev.develop(raw, ev, denoise = 0f); save(n, java.io.File(dir, "${tag}_nodenoise.ppm")); println("  ${a.info}\n  ${o.info}")
        }
    }
}

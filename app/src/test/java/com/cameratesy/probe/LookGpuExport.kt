package com.cameratesy.probe

import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sqrt

/**
 * Phone look validation data for tools/harness/look.html: a real develop (cpu_<name>.rgb of DevelopGpuExport, 2048 x 1536)
 * and a stand-in for the phone's JPEG of it - scaled, distorted, shifted, through the film LUT, more saturated - as cells,
 * the inverse LUT, and the map the CPU makes (PhoneLook.build). -Dlook.in=<DevelopGpuExport dir> -Ddev.lut=<provia.rgb>
 */
class LookGpuExport {
    private fun f32(f: File, a: FloatArray) = f.writeBytes(ByteBuffer.allocate(a.size * 4).order(ByteOrder.LITTLE_ENDIAN).also { it.asFloatBuffer().put(a) }.array())

    @Test fun export() {
        val dir = File(System.getProperty("look.in")?.takeIf { it.isNotEmpty() } ?: return)
        val px = File(System.getProperty("dev.lut")).readBytes()
        val lut = CpuLut.fromStrip(IntArray(1024 * 32) { ((px[it * 3].toInt() and 255) shl 16) or ((px[it * 3 + 1].toInt() and 255) shl 8) or (px[it * 3 + 2].toInt() and 255) })
        val inv = PhoneLook.inverse(lut); f32(File(dir, "look_inv.f32"), inv.strip())
        val w = 2048; val h = 1536
        for (name in listOf("asshot", "over4")) {
            val b = File(dir, "cpu_$name.rgb").readBytes()
            val argb = IntArray(w * h) { ((b[it * 3].toInt() and 255) shl 16) or ((b[it * 3 + 1].toInt() and 255) shl 8) or (b[it * 3 + 2].toInt() and 255) }
            fun cells(a: IntArray, aw: Int, ah: Int, f: Int) = PhoneLook.boxDown({ x, y, bw, bh, o -> for (j in 0 until bh) System.arraycopy(a, (y + j) * aw + x, o, j * bw, bw) }, aw, ah, f)
            // the "JPEG": sampled at the inverse of (scale 1.013, radial -0.012, shift 0.006 / -0.004), 1024 x 768
            val jw = 1024; val jh = 768; val rd = 0.5f * sqrt((w * w + h * h).toFloat()); val o = FloatArray(3)
            val jpg = IntArray(jw * jh) { i ->
                val qx = ((i % jw + 0.5f) / jw - 0.5f) * w / rd - 0.006f; val qy = ((i / jw + 0.5f) / jh - 0.5f) * h / rd + 0.004f
                var m = 1f; repeat(6) { val x = qx / m; val y = qy / m; m = 1.013f * (1 - 0.012f * (x * x + y * y)) }
                val x = (qx / m * rd + 0.5f * w).toInt().coerceIn(0, w - 1); val y = (qy / m * rd + 0.5f * h).toInt().coerceIn(0, h - 1)
                val c = argb[y * w + x]; lut.apply(((c shr 16) and 255) / 255f, ((c shr 8) and 255) / 255f, (c and 255) / 255f, o)
                val l = 0.2126f * o[0] + 0.7152f * o[1] + 0.0722f * o[2]
                fun q(v: Float) = ((l + 1.2f * (v - l)).coerceIn(0f, 1f) * 255f + 0.5f).toInt()
                (q(o[0]) shl 16) or (q(o[1]) shl 8) or q(o[2])
            }
            val fd = PhoneLook.cell(w, h); val fj = PhoneLook.cell(jw, jh)
            val dev = cells(argb, w, h, fd); val j = cells(jpg, jw, jh, fj)
            val gw = w / fd; val gh = h / fd; val bw = jw / fj; val bh = jh / fj
            val t = System.nanoTime(); val m = PhoneLook.build(dev, gw, gh, j, bw, bh, inv, keep = false)!!
            println("$name: ${m.info} · CPU ${(System.nanoTime() - t) / 1000000} ms")
            f32(File(dir, "look_dev_$name.f32"), dev); f32(File(dir, "look_jpg_$name.f32"), j); f32(File(dir, "look_diff_$name.f32"), m.diff)
            File(dir, "look_$name.json").writeText("""{"gw":$gw,"gh":$gh,"bw":$bw,"bh":$bh,"info":"${m.info}"}""")
        }
    }
}

package com.cameratesy.probe

import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors

/** What the capture path still spends on the CPU, at 12 MP (desktop JVM: relative sizes). -Ddev.in=<dump.bin> -Ddev.lut=<provia.rgb> */
class CpuStageTiming {
    @Test fun stages() {
        val inp = System.getProperty("dev.in")?.takeIf { it.isNotEmpty() } ?: return
        val bb = ByteBuffer.wrap(File(inp).readBytes()).order(ByteOrder.LITTLE_ENDIAN)
        val w = bb.int; val h = bb.int; val cfa = bb.int
        val black = FloatArray(4) { bb.float }; val white = bb.float; val gains = FloatArray(4) { bb.float }; val ccm = FloatArray(9) { bb.float }
        bb.float
        val data = ShortArray(w * h); bb.asShortBuffer().get(data)
        val shading = FloatArray(17 * 13 * 4) { 1f + 0.5f * ((it / 4) % 17 - 8f) * ((it / 4) % 17 - 8f) / 64f }
        val ip = RawDevelop.Input(w, h, data, cfa, black, white, gains, ccm, shading, 17, 13)
        fun t(name: String, f: () -> Unit) { val t0 = System.currentTimeMillis(); f(); println("  %-28s %5d ms".format(name, System.currentTimeMillis() - t0)) }
        RawDevelop().use { dev ->
            repeat(2) { pass ->
                println("pass $pass")
                t("stats") { dev.stats(ip) }
                t("clipped") { dev.clipped(ip) }
                t("plan (hl stats, noise, gains)") { dev.plan(ip, 0f, white = 2f) }
                t("colourProbe") { dev.colourProbe(ip) }
                t("noiseModel") { dev.noiseModel(ip) }
                t("unblocker") { BurstAlign.unblocker(data, w, h, black, white, intArrayOf(0, 3), 4e-4f, 2e-5f) }
                t("snr") { BurstAlign.snr(data, w, h, black, white, 4e-4f, 2e-5f) }
                val argb = IntArray(w * h) { (it * 2654435761L).toInt() }
                t("phone look boxDown") { PhoneLook.boxDown({ x, y, bw, bh, o -> for (j in 0 until bh) System.arraycopy(argb, (y + j) * w + x, o, j * bw, bw) }, w, h, 11) }
                t("noise profile (editor)") { NoiseProfile.estimate(argb, w, h) }
                t("light map grid") {
                    val f = LightMeter.Frame(w, h, LightMeter.Px { x, y -> data[y * w + x].toInt() and 0xFFFF }, cfa, black, white, shading, 17, 13, false,
                        floatArrayOf(gains[0], 1f, gains[3]), floatArrayOf(0.2f, 0.75f, 0.05f), 10_000_000L, 100, 1.8f)
                    LightMeter.grid(f, LightMeter.Cal())
                }
            }
            System.getProperty("dev.lut")?.takeIf { it.isNotEmpty() }?.let { lf ->
                val px = File(lf).readBytes()
                val lut = CpuLut.fromStrip(IntArray(1024 * 32) { ((px[it * 3].toInt() and 255) shl 16) or ((px[it * 3 + 1].toInt() and 255) shl 8) or (px[it * 3 + 2].toInt() and 255) })
                t("LUT inverse (now cached)") { PhoneLook.inverse(lut) }
            }
        }
    }
}

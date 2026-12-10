package com.cameratesy.probe

import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * HDR+ bracket validation data for tools/harness/merge.html: a static scene lit from 2^-9 to 1.5x the short frames'
 * white (left to right), 4 short frames (exposure 1) and 2 long ones (16x: clipped over 1/16), Poisson-Gaussian noise
 * per frame; the noise-free truth. Two runs: short frames only, and the bracket (long frames' gain 1/16, clipped
 * samples skipped, weight 16). -Ddev.out=<dir>
 */
class BracketMergeExport {
    @Test fun export() {
        val root = File(System.getProperty("dev.out")?.takeIf { it.isNotEmpty() } ?: return).apply { mkdirs() }
        val w = 1024; val h = 768; val pat = intArrayOf(1, 2, 0, 1); val cfa = 2
        val black = FloatArray(4) { 256f }; val white = 4095f; val range = white - 256f
        val a = 4e-4f; val b = 2e-5f
        fun light(x: Float) = Math.pow(2.0, -9.0 + 9.6 * x / w).toFloat()
        val truth = FloatArray(w * h * 3); val c = FloatArray(3)
        for (y in 0 until h) for (x in 0 until w) { SynthBurst.scene(x + 0.5f, y + 0.5f, c); val l = light(x + 0.5f); for (k in 0 until 3) truth[(y * w + x) * 3 + k] = c[k] * l }
        fun frame(exposure: Float, seed: Long): ShortArray {
            val r = java.util.Random(seed)
            return ShortArray(w * h) { i -> val x = i % w; val y = i / w
                val v = truth[i * 3 + pat[((y and 1) shl 1) or (x and 1)]] * exposure
                val nv = v + kotlin.math.sqrt(a * maxOf(v, 0f) + b) * r.nextGaussian().toFloat()
                (256f + nv * range).coerceIn(0f, white).let { Math.round(it) }.toShort() }
        }
        val shorts = List(4) { frame(1f, 10L + it) }; val longs = List(2) { frame(16f, 20L + it) }
        File(root, "truth.f32").writeBytes(ByteBuffer.allocate(truth.size * 4).order(ByteOrder.LITTLE_ENDIAN).apply { asFloatBuffer().put(truth) }.array())
        val pool = java.util.concurrent.Executors.newFixedThreadPool(4); val al = BurstAlign(pool, 4)
        val snr = BurstAlign.snr(shorts[0], w, h, black, white, a, b); val prm = BurstAlign.Companion.Params(snr)
        val g0 = al.grey(shorts[0], w, h, black, white)
        val fw = (g0.w - 16) / 8 + 1; val fh = (g0.h - 16) / 8 + 1
        for ((name, frames, gains) in listOf(Triple("short", shorts, FloatArray(4) { 1f }), Triple("bracket", shorts + longs, floatArrayOf(1f, 1f, 1f, 1f, 1f / 16, 1f / 16)))) {
            val dir = File(root, name).apply { mkdirs() }; val n = frames.size
            File(dir, "frames.u16").writeBytes(ByteBuffer.allocate(n * w * h * 2).order(ByteOrder.LITTLE_ENDIAN).apply { val sb = asShortBuffer(); frames.forEach { sb.put(it) } }.array())
            File(dir, "flows.f32").writeBytes(ByteArray(n * fw * fh * 16))         // the frames do not move
            File(dir, "lut.f32").writeBytes(ByteBuffer.allocate(80 * 4).order(ByteOrder.LITTLE_ENDIAN).apply { asFloatBuffer().put(BurstAlign.noiseLut(a, b)) }.array())
            val ub = BurstAlign.unblocker(frames[0], w, h, black, white, intArrayOf(pat.indexOf(1), pat.lastIndexOf(1)), a, b)
            File(dir, "unblock.f32").writeBytes(ByteBuffer.allocate(ub.size * 4).order(ByteOrder.LITTLE_ENDIAN).apply { asFloatBuffer().put(ub) }.array())
            val clip = gains.map { if (it < 0.95f) 1 else 0 }; val wts = gains.map { (1f / it).coerceIn(1f, 64f) }
            File(dir, "meta.json").writeText("""{"w":$w,"h":$h,"n":$n,"ref":0,"cfa":$cfa,"pat":[${pat.joinToString()}],"black":[${black.joinToString()}],"white":$white,
"fw":$fw,"fh":$fh,"gains":[${gains.joinToString()}],"clipSkip":[${clip.joinToString()}],"weights":[${wts.joinToString()}],"lutN":10,"ubCols":${w / 8},"ubRows":${h / 8},
"sigmaDetail":${prm.sigmaDetail},"kDenoise":${prm.kDenoise},"dTh":${prm.dTh},"dTr":${prm.dTr},"kStretch":${prm.kStretch},"kShrink":${prm.kShrink},
"frameT":${minOf(4f, maxOf(0.5f, 0.6f * (n - 1)))}}""")
        }
        pool.shutdown()
    }
}

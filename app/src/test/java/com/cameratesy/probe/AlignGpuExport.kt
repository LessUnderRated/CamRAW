package com.cameratesy.probe

import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors

/**
 * GPU alignment validation data: a synthetic Bayer burst (SynthBurst: shift, roll, noise, something moving) aligned by
 * the CPU aligner (BurstAlign) -> raw frames, the flow and the brightness gains, for tools/harness/align.html.
 * -Ddev.out=<dir>
 */
class AlignGpuExport {
    @Test fun export() {
        val dir = File(System.getProperty("dev.out")?.takeIf { it.isNotEmpty() } ?: return).apply { mkdirs() }
        val w = 1536; val h = 1152; val pat = intArrayOf(1, 2, 0, 1); val black = FloatArray(4) { 256f }; val white = 4095f
        val moves = listOf(floatArrayOf(0f, 0f, 0f), floatArrayOf(13.3f, -7.6f, 0.004f), floatArrayOf(-41.7f, 22.2f, -0.006f))
        val frames = moves.mapIndexed { k, m -> SynthBurst.bayer(w, h, pat, m[0], m[1], m[2], 2e-4f, 1e-5f, 10L + k, mover = floatArrayOf(700f, 450f, 70f, 9f * k, -4f * k)) }
        // the third frame 1.3x brighter: the brightness match path
        val bright = frames[2].map { v -> (256f + ((v.toInt() and 0xFFFF) - 256f) * 1.3f).coerceIn(0f, 4095f).toInt().toShort() }.toShortArray()
        val all = listOf(frames[0], frames[1], bright)
        val pool = Executors.newFixedThreadPool(4); val al = BurstAlign(pool, 4)
        val g0 = al.grey(all[0], w, h, black, white)
        val cfg = al.config(g0, 16); val ref = al.reference(g0, cfg)
        val sb = StringBuilder("{\"w\":$w,\"h\":$h,\"black\":256,\"white\":4095,\"tiles\":[${cfg.tiles.joinToString(",")}],\"factors\":[${cfg.factors.joinToString(",")}],\"radii\":[${cfg.radii.joinToString(",")}],\"l2\":[${cfg.l2.joinToString(",")}],\"ica\":${cfg.ica},\"sharp0\":${al.sharpness(g0)},\"frames\":[")
        for (k in 1 until all.size) {
            var mg = al.grey(all[k], w, h, black, white)
            val gain = BurstAlign.gain(g0, mg)
            if (kotlin.math.abs(gain - 1f) > 0.02f) mg = BurstAlign.Plane(mg.w, mg.h, FloatArray(mg.p.size) { (mg.p[it] * gain).coerceAtMost(1f) })
            val f = al.align(ref, mg)
            File(dir, "flow_$k.f32").outputStream().use { o -> val b = ByteBuffer.allocate(f.dx.size * 8).order(ByteOrder.LITTLE_ENDIAN); for (i in f.dx.indices) { b.putFloat(f.dx[i]); b.putFloat(f.dy[i]) }; o.write(b.array()) }
            sb.append((if (k > 1) "," else "") + "{\"k\":$k,\"gain\":$gain,\"fw\":${f.tx},\"fh\":${f.ty}}")
            println("frame $k: gain %.4f · flow ${f.tx}x${f.ty} · centre ${al.centreShift(f).joinToString { "%.2f".format(it) }}".format(gain))
        }
        // the unblocker of frame 0 (noise a = 4e-4, b = 2e-5), for the GPU version in GpuMerge
        val ub = BurstAlign.unblocker(all[0], w, h, black, white, intArrayOf(0, 3), 4e-4f, 2e-5f)
        File(dir, "unblock.f32").outputStream().use { o -> val b = ByteBuffer.allocate(ub.size * 4).order(ByteOrder.LITTLE_ENDIAN); for (v in ub) b.putFloat(v); o.write(b.array()) }
        File(dir, "align.json").writeText(sb.append("]}").toString())
        File(dir, "frames.u16").outputStream().use { o -> val b = ByteBuffer.allocate(w * h * 2 * all.size).order(ByteOrder.LITTLE_ENDIAN); for (fr in all) for (v in fr) b.putShort(v); o.write(b.array()) }
        pool.shutdown()
    }
}

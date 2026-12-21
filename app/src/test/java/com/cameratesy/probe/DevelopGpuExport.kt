package com.cameratesy.probe

import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * GPU develop validation data: a real phone RAW dump (tools/filmsim/dump_dng.py), centre 2048 x 1536, developed by the
 * CPU (RawDevelop.develop) as shot, 4x over-exposed (highlight reconstruction + local tone mapping) and as a merged
 * burst (R, G, B planes); with each develop's plan (RawDevelop.plan) for tools/harness/develop.html, which runs the GPU
 * passes and compares. -Ddev.in=<dump.bin> -Ddev.out=<dir> [-Ddev.lut=<provia.rgb>]
 */
class DevelopGpuExport {
    @Test fun export() {
        val inp = System.getProperty("dev.in")?.takeIf { it.isNotEmpty() } ?: return
        val dir = File(System.getProperty("dev.out")?.takeIf { it.isNotEmpty() } ?: return).apply { mkdirs() }
        val bb = ByteBuffer.wrap(File(inp).readBytes()).order(ByteOrder.LITTLE_ENDIAN)
        val W = bb.int; val H = bb.int; val cfa = bb.int
        val black = FloatArray(4) { bb.float }; val white = bb.float; val gains = FloatArray(4) { bb.float }; val ccm = FloatArray(9) { bb.float }
        val target = bb.float
        val all = ShortArray(W * H); bb.asShortBuffer().get(all)
        val w = 2048; val h = 1536; val x0 = ((W - w) / 4) * 2; val y0 = ((H - h) / 4) * 2
        val data = ShortArray(w * h) { all[(y0 + it / w) * W + x0 + it % w] }
        val lutF = System.getProperty("dev.lut")?.takeIf { it.isNotEmpty() }
        RawDevelop().use { dev ->
            val base = RawDevelop.Input(w, h, data, cfa, black, white, gains, ccm)
            val st = dev.stats(base)
            val ev = if (lutF != null) {
                val px = File(lutF).readBytes()
                dev.solveExposure(st, CpuLut.fromStrip(IntArray(1024 * 32) { ((px[it * 3].toInt() and 255) shl 16) or ((px[it * 3 + 1].toInt() and 255) shl 8) or (px[it * 3 + 2].toInt() and 255) }), target)
            } else 1f
            val pat = when (cfa) { 1 -> intArrayOf(1, 0, 2, 1); 2 -> intArrayOf(1, 2, 0, 1); 3 -> intArrayOf(2, 1, 1, 0); else -> intArrayOf(0, 1, 1, 2) }
            val over = ShortArray(w * h) { i -> val p = ((i / w and 1) shl 1) or (i % w and 1); (black[p] + ((data[i].toInt() and 0xFFFF) - black[p]) * 4f).coerceIn(0f, white).toInt().toShort() }
            // merged burst stand-in: each colour plane from the nearest sample of that colour (any valid data exercises the path)
            fun planesOf(data: ShortArray) = Array(3) { c -> ShortArray(w * h) { i -> val x = i % w; val y = i / w
                var best = data[i]; var bd = 99
                for (dy in -1..1) for (dx in -1..1) { val xx = (x + dx).coerceIn(0, w - 1); val yy = (y + dy).coerceIn(0, h - 1)
                    if (pat[((yy and 1) shl 1) or (xx and 1)] == c) { val d = dx * dx + dy * dy; if (d < bd) { bd = d; best = data[yy * w + xx] } } }
                best } }
            val cases = listOf(
                Triple("asshot", base, ev),
                Triple("over4", RawDevelop.Input(w, h, over, cfa, black, white, gains, ccm), ev - 2f),
                Triple("merged", RawDevelop.Input(w, h, data, cfa, black, white, gains, ccm, rgb = planesOf(data)), ev),
                Triple("mergedover", RawDevelop.Input(w, h, over, cfa, black, white, gains, ccm, rgb = planesOf(over)), ev - 2f))
            for ((name, ip, e) in cases) {
                val s2 = dev.stats(ip)
                val wp = maxOf(dev.whitePoint(s2, e), if (name.endsWith("over4") || name == "mergedover") 3f else 1f)
                val plan = dev.plan(ip, e, white = wp, gpuStats = System.getProperty("dev.gpustats") == "1")
                val out = dev.develop(ip, e, white = wp)
                File(dir, "raw_$name.u16").outputStream().use { o -> val b = ByteBuffer.allocate(w * h * 2).order(ByteOrder.LITTLE_ENDIAN); for (v in ip.data) b.putShort(v); o.write(b.array()) }
                ip.rgb?.let { pl -> File(dir, "rgb_$name.u16").outputStream().use { o -> val b = ByteBuffer.allocate(w * h * 6).order(ByteOrder.LITTLE_ENDIAN); for (c in 0 until 3) for (v in pl[c]) b.putShort(v); o.write(b.array()) } }
                File(dir, "cpu_$name.rgb").outputStream().use { o -> val b = ByteArray(w * h * 3); for (i in 0 until w * h) { val c = out.argb[i]; b[i * 3] = (c shr 16).toByte(); b[i * 3 + 1] = (c shr 8).toByte(); b[i * 3 + 2] = c.toByte() }; o.write(b) }
                fun arr(a: FloatArray) = a.joinToString(",", "[", "]") { if (it.isFinite()) it.toString() else "0" }
                fun arrI(a: IntArray) = a.joinToString(",", "[", "]")
                File(dir, "plan_$name.json").writeText("""{"w":$w,"h":$h,"black":${arr(black)},"merged":${ip.rgb != null},"pat":${arrI(plan.pat)},"scale":${arr(plan.scale)},
                    "gbw":${plan.gbw},"gbh":${plan.gbh},"gains":${arr(plan.gains)},"hl":${plan.hl},"bq":${plan.bq},"gw":${plan.gw},"gh":${plan.gh},
                    "fw":${arr(plan.fw)},"fs":${arr(plan.fs)},"glob":${arr(plan.glob)},"noise":${arr(plan.noise)},"ce":${plan.ce},"g":${plan.g},
                    "ltm":${plan.ltm},"ratio":${plan.ratio},"wT":${plan.wT},"ccm":${arr(plan.ccm)},"denoise":${plan.denoise},"crop":${plan.crop},
                    "grid":${arrI(RawDevelop.ltmSampleGrid(w / 2, h / 2, plan.crop))}}""")
                println("$name: ev %.2f white %.2f".format(e, wp) + " · hl ${plan.hl} ltm ${plan.ltm} · CPU ${out.ms} ms · ${out.info}")
            }
        }
    }
}

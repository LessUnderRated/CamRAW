package com.cameratesy.probe

import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max
import kotlin.math.pow

/**
 * TAP metering on a RAW shot, two ways, on a real phone RAW dump (-Ddev.in=<dump.bin> -Ddev.out=<dir>): a dark spot
 * tapped, (a) the finished develop brightened by EXPOSURE (the editor's shader gain, then its rawShoulder) - v1.0.3 -
 * against (b) the data developed again at the exposure that puts the spot's scene luma at 18% (Shared.devShot). Writes
 * both as PPM and prints the clipped share, the tapped spot's level and the spread of the picture's brightness.
 */
class TapExposeExport {
    private fun half(h: Int): Float {
        val s = if (h and 0x8000 != 0) -1f else 1f; val e = (h shr 10) and 31; val m = h and 1023
        return s * when (e) { 0 -> m / 1024f * 2f.pow(-14); 31 -> Float.MAX_VALUE; else -> (1f + m / 1024f) * 2f.pow(e - 15) }
    }
    private fun dec(c: Float) = if (c <= 0.04045f) c / 12.92f else ((c + 0.055f) / 1.055f).pow(2.4f)
    private fun enc(l: Float): Float { val v = l.coerceIn(0f, 1f); return if (v <= 0.0031308f) v * 12.92f else 1.055f * v.pow(1f / 2.4f) - 0.055f }
    private fun rawShoulder(c: FloatArray, wT0: Float) {
        val S = 0.5f; val wT = max(wT0, 1f); val mx = max(c[0], max(c[1], c[2])); if (mx <= S) return
        val t = (mx - S) / (1f - S); val k = (if (t >= wT) 1f else S + (1f - S) * t * (1f + t / (wT * wT)) / (1f + t)) / mx
        for (i in 0..2) c[i] *= k
    }

    @Test fun export() {
        val inp = System.getProperty("dev.in")?.takeIf { it.isNotEmpty() } ?: return
        val dir = File(System.getProperty("dev.out")?.takeIf { it.isNotEmpty() } ?: return).apply { mkdirs() }
        val bb = ByteBuffer.wrap(File(inp).readBytes()).order(ByteOrder.LITTLE_ENDIAN)
        val W = bb.int; val H = bb.int; val cfa = bb.int
        val black = FloatArray(4) { bb.float }; val white = bb.float; val gains = FloatArray(4) { bb.float }; val ccm = FloatArray(9) { bb.float }
        bb.float
        val data = ShortArray(W * H); bb.asShortBuffer().get(data)
        RawDevelop().use { dev ->
            val ip = RawDevelop.Input(W, H, data, cfa, black, white, gains, ccm)
            val st = dev.stats(ip)
            val ev0 = 1f
            // the tapped spot: the 8th-darkest of a 10 x 10 grid of spots (a dark corner, as in the screenshot)
            val spots = (0 until 100).map { i -> val u = 0.05f + 0.1f * (i % 10); val v = 0.05f + 0.1f * (i / 10); Triple(u, v, dev.spotLuma(ip, u, v, 0.0125f)) }
                .filter { it.third > 0f }.sortedBy { it.third }
            val (u, v, lum) = spots[System.getProperty("dev.gpustats")?.toIntOrNull() ?: 7]
            val ev1 = kotlin.math.log2(0.18f / lum).coerceIn(ev0 - 6f, ev0 + 6f)
            println(String.format("tapped spot (%.2f, %.2f): scene luma %.5f -> develop at %+.2f EV (shot at %+.2f: %+.2f EV)", u, v, lum, ev1, ev0, ev1 - ev0))
            fun run(ev: Float, ratio: Float = 8f) = dev.develop(ip, ev, white = dev.whitePoint(st, ev), hdr = true, maxRatio = ratio)
            val a = run(ev0); val b1 = run(ev1)
            val (b, evB) = RawDevelop.exposeForSpot(ev1, ev0 - 6f, ev0 + 6f,
                { e -> run(e, RawDevelop.TAP_RATIO) }, { o -> RawDevelop.outSpotLuma(o, u, v, 0.0125f) }, {}, log = { println(it) })
            println(String.format("TAP: %+.2f EV over the shot", evB - ev0))
            val w = a.w; val h = a.h
            fun picture(o: RawDevelop.Output, gain: Float): FloatArray {
                val f = o.f16!!.order(ByteOrder.nativeOrder()); f.rewind()
                val out = FloatArray(w * h * 3); val c = FloatArray(3)
                for (i in 0 until w * h) {
                    for (k in 0..2) c[k] = dec(half(f.short.toInt() and 0xFFFF)) * gain
                    f.short
                    rawShoulder(c, o.whiteT)
                    for (k in 0..2) out[i * 3 + k] = enc(c[k])
                }
                return out
            }
            val pa = picture(a, 0.18f / RawDevelop.outSpotLuma(a, u, v, 0.0125f)); val pb = picture(b, 1f)
            fun report(name: String, p: FloatArray) {
                var clip = 0; val ys = FloatArray(w * h)
                for (i in 0 until w * h) { val y = 0.2126f * dec(p[i * 3]) + 0.7152f * dec(p[i * 3 + 1]) + 0.0722f * dec(p[i * 3 + 2]); ys[i] = y; if (y > 0.97f) clip++ }
                val cx = (u * w).toInt(); val cy = (v * h).toInt(); val r = (0.0125f * max(w, h)).toInt()
                val sp = ArrayList<Float>(); for (yy in cy - r..cy + r) for (xx in cx - r..cx + r) if (xx in 0 until w && yy in 0 until h) sp += ys[yy * w + xx]
                sp.sort(); ys.sort()
                println(String.format("%s: tapped spot %.1f%% grey · %.1f%% of the picture at white · luma 10/50/90/99%%: %.3f %.3f %.3f %.3f",
                    name, sp[sp.size / 2] * 100, clip * 100f / (w * h), ys[w * h / 10], ys[w * h / 2], ys[w * h * 9 / 10], ys[w * h * 99 / 100]))
                File(dir, "$name.ppm").outputStream().use { os ->
                    os.write("P6\n$w $h\n255\n".toByteArray()); val bt = ByteArray(w * h * 3) { (p[it] * 255f + 0.5f).toInt().coerceIn(0, 255).toByte() }; os.write(bt)
                }
            }
            report("as_shot", picture(a, 1f)); report("old_gain", pa); report("one_redevelop", picture(b1, 1f)); report("new_redevelop", pb)
            println("develop: ${b.info}")
        }
    }
}

package com.cameratesy.probe

import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max
import kotlin.math.pow

/**
 * TAP metering on a RAW shot, on a real phone RAW dump (-Ddev.in=<dump.bin> -Ddev.out=<dir>, -Ddev.gpustats=<k>: the
 * k-th darkest spot): the develop brightened so the tapped spot is at 18%, (a) with the develop's own shoulder (v1.0.3:
 * the rest blew out) and (b) with the shoulder widened by the same gain (GlRenderer.whiteFor). Writes PPMs and prints
 * the clipped share, the spot's level and the spread of the picture's brightness.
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

    /** Median linear luma of the half-float develop around (x, y) (0..1), radius r (share of the long side). */
    private fun spotLuma(o: RawDevelop.Output, x: Float, y: Float, r: Float): Float {
        val f = o.f16!!.duplicate().order(ByteOrder.nativeOrder()); val w = o.w; val h = o.h
        val cx = (x * w).toInt(); val cy = (y * h).toInt(); val rr = max(2, (r * max(w, h)).toInt())
        val ys = ArrayList<Float>()
        for (yy in cy - rr..cy + rr step 2) for (xx in cx - rr..cx + rr step 2) if (xx in 0 until w && yy in 0 until h) {
            val i = (yy * w + xx) * 4
            val c = FloatArray(3) { dec(half(f.getShort((i + it) * 2).toInt() and 0xFFFF)) }
            ys += 0.2126f * c[0] + 0.7152f * c[1] + 0.0722f * c[2]
        }
        ys.sort(); return ys[ys.size / 2]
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
            val a = dev.develop(ip, ev0, white = dev.whitePoint(st, ev0), hdr = true)
            // the tapped spot: the k-th darkest of a 10 x 10 grid of spots in the developed picture
            val spots = (0 until 100).map { i -> val u = 0.05f + 0.1f * (i % 10); val v = 0.05f + 0.1f * (i / 10); Triple(u, v, spotLuma(a, u, v, 0.0125f)) }
                .filter { it.third > 0f }.sortedBy { it.third }
            val (u, v, lum) = spots[System.getProperty("dev.gpustats")?.toIntOrNull() ?: 7]
            println(String.format("tapped spot (%.2f, %.2f) at %.1f%% grey -> %+.2f EV", u, v, lum * 100, kotlin.math.log2(0.18f / lum)))
            val w = a.w; val h = a.h
            fun picture(o: RawDevelop.Output, gain: Float, widen: Boolean = false): FloatArray {
                val wT = if (widen && gain > 1f) max(o.whiteT, (gain * (0.5f + 0.5f * o.whiteT) - 0.5f) / 0.5f) else o.whiteT
                val f = o.f16!!.order(ByteOrder.nativeOrder()); f.rewind()
                val out = FloatArray(w * h * 3); val c = FloatArray(3)
                for (i in 0 until w * h) {
                    for (k in 0..2) c[k] = dec(half(f.short.toInt() and 0xFFFF)) * gain
                    f.short
                    rawShoulder(c, wT)
                    for (k in 0..2) out[i * 3 + k] = enc(c[k])
                }
                return out
            }
            val pa = picture(a, 0.18f / lum)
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
            report("as_shot", picture(a, 1f)); report("old_gain", pa); report("instant", picture(a, 0.18f / lum, true))
            // v1.0.6: local exposure (TapTone base layer, as prep.frag applies it), the develop's own shoulder
            val f = a.f16!!.order(ByteOrder.nativeOrder())
            val lin = FloatArray(w * h * 3) { dec(half(f.getShort((it / 3 * 4 + it % 3) * 2).toInt() and 0xFFFF)) }
            val S = 4; val cw = w / S; val ch = h / S
            val cells = FloatArray(cw * ch) { c -> val cx = c % cw; val cy = c / cw; var s2 = 0f
                for (yy in 0 until S step 2) for (xx in 0 until S step 2) { val i = (cy * S + yy) * w + cx * S + xx; s2 += 0.2126f * lin[i * 3] + 0.7152f * lin[i * 3 + 1] + 0.0722f * lin[i * 3 + 2] }
                s2 / 4 }
            val m = TapTone.build(cw, ch, cells, null)
            val t = TapTone.setting(m, u, v, lum)
            println(String.format("TapTone: gain %+.2f EV at base %.2f, fading to 0 at %.2f (base range %.2f..%.2f)", t[0], t[1], t[2], m.lo, m.hi))
            val pt = FloatArray(w * h * 3); val c = FloatArray(3)
            for (i in 0 until w * h) {
                val l = 0.2126f * lin[i * 3] + 0.7152f * lin[i * 3 + 1] + 0.0722f * lin[i * 3 + 2]
                val bse = m.baseAt((i % w + 0.5f) / w, (i / w + 0.5f) / h, kotlin.math.ln(max(l, 1e-5f)) / kotlin.math.ln(2f))
                val g = 2f.pow(t[0] * (1f - ((bse - t[1]) / (t[2] - t[1])).coerceIn(0f, 1f)))
                for (k in 0..2) c[k] = lin[i * 3 + k] * g
                rawShoulder(c, a.whiteT)
                for (k in 0..2) pt[i * 3 + k] = enc(c[k])
            }
            report("local", pt)
        }
    }
}

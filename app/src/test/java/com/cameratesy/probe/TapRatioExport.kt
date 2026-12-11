package com.cameratesy.probe

import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max
import kotlin.math.pow

/**
 * Re-exposing a RAW for a dark tapped spot (the editor's TAP): the develop at the exposure that puts the spot's scene
 * light at 18%, with the local tone map allowed to compress the range by at most 8 (the shot's own develop) .. 64x.
 * Real phone RAW dump: -Ddev.in=<dump.bin> -Ddev.out=<dir> [-Ddev.gpustats=<k>: the k-th darkest of 100 spots].
 * Prints the spot's level in the picture, the share at white and the brightness spread; writes PPMs.
 */
class TapRatioExport {
    private fun half(h: Int): Float {
        val s = if (h and 0x8000 != 0) -1f else 1f; val e = (h shr 10) and 31; val m = h and 1023
        return s * when (e) { 0 -> m / 1024f * 2f.pow(-14); 31 -> 65504f; else -> (1f + m / 1024f) * 2f.pow(e - 15) }
    }
    private fun dec(c: Float) = if (c <= 0.04045f) c / 12.92f else ((c + 0.055f) / 1.055f).pow(2.4f)
    private fun enc(l: Float): Float { val v = l.coerceIn(0f, 1f); return if (v <= 0.0031308f) v * 12.92f else 1.055f * v.pow(1f / 2.4f) - 0.055f }

    @Test fun export() {
        val inp = System.getProperty("dev.in")?.takeIf { it.isNotEmpty() } ?: return
        val dir = File(System.getProperty("dev.out")?.takeIf { it.isNotEmpty() } ?: return).apply { mkdirs() }
        val bb = ByteBuffer.wrap(File(inp).readBytes()).order(ByteOrder.LITTLE_ENDIAN)
        val W = bb.int; val H = bb.int; val cfa = bb.int
        val black = FloatArray(4) { bb.float }; val white = bb.float; val gains = FloatArray(4) { bb.float }; val ccm = FloatArray(9) { bb.float }
        bb.float
        val all = ShortArray(W * H); bb.asShortBuffer().get(all)
        val w = 2048; val h = 1536; val x0 = ((W - w) / 4) * 2; val y0 = ((H - h) / 4) * 2
        val data = ShortArray(w * h) { all[(y0 + it / w) * W + x0 + it % w] }
        RawDevelop().use { dev ->
            val ip = RawDevelop.Input(w, h, data, cfa, black, white, gains, ccm)
            val st = dev.stats(ip)
            val spots = (0 until 100).map { i -> val u = 0.05f + 0.1f * (i % 10); val v = 0.05f + 0.1f * (i / 10); Triple(u, v, dev.spotLuma(ip, u, v, 0.0125f)) }
                .filter { it.third > 0f }.sortedBy { it.third }
            val (u, v, lum) = spots[System.getProperty("dev.gpustats")?.toIntOrNull() ?: 0]
            val ev0 = 1f; val ev = kotlin.math.log2(0.18f / lum)
            println(String.format("spot (%.2f, %.2f): scene %.4f -> exposure %+.2f EV (%+.2f over the shot)", u, v, lum, ev, ev - ev0))
            val evX = ev0 + 6f      // an extreme push, as tapping a near-black area
            data class Case(val name: String, val e: Float, val cap: Float, val wmax: Float)
            for (cs in listOf(Case("shot", ev0, 8f, 16f), Case("tap_r8", ev, 8f, 16f), Case("tap_scaled", ev, 8f * 2f.pow(ev - ev0), 16f * 2f.pow(ev - ev0)),
                    Case("x6_old", evX, 8f, 16f), Case("x6_w1024_r32", evX, 32f, 1024f), Case("x6_ptw", evX, 32f, 1024f))) {
                val ptw = cs.name == "x6_ptw"; var satSum = 0f; var satN = 0
                val name = cs.name; val e = cs.e; val cap = cs.cap.coerceAtMost(64f)
                val wp = dev.whitePoint(st, e, maxWhite = cs.wmax.coerceAtMost(1024f))
                val o = dev.develop(ip, e, white = wp, hdr = true, maxRatio = cap)
                // the picture as the editor shows it: half-float develop through the develop's own shoulder
                val f = o.f16!!.order(ByteOrder.nativeOrder())
                val n = o.w * o.h; val ys = FloatArray(n); val px = ByteArray(n * 3); val c = FloatArray(3)
                var clip = 0
                for (i in 0 until n) {
                    for (k in 0..2) c[k] = dec(half(f.getShort((i * 4 + k) * 2).toInt() and 0xFFFF))
                    val S = 0.5f; val wT = max(o.whiteT, 1f); val mx = max(c[0], max(c[1], c[2]))
                    if (mx > S) { val t = (mx - S) / (1f - S); val yy = if (t >= wT) 1f else S + (1f - S) * t * (1f + t / (wT * wT)) / (1f + t); for (k in 0..2) c[k] *= yy / mx
                        // final.frag's path to white
                        val wMax = S + (1f - S) * wT
                        if (ptw && mx > 1f && wMax > 1f) { val L = kotlin.math.ln(wMax); val q = ((kotlin.math.ln(mx) - 0.6f * L) / (0.4f * L)).coerceIn(0f, 1f); val aa = 0.6f * q * q * (3 - 2 * q); for (k in 0..2) c[k] += (yy - c[k]) * aa }
                        if (mx > 1f) { val mn = minOf(c[0], c[1], c[2]); val mm = maxOf(c[0], c[1], c[2]); satSum += if (mm > 0f) 1f - mn / mm else 0f; satN++ } }
                    ys[i] = 0.2126f * c[0] + 0.7152f * c[1] + 0.0722f * c[2]; if (ys[i] > 0.97f) clip++
                    for (k in 0..2) px[i * 3 + k] = (enc(c[k]) * 255f + 0.5f).toInt().coerceIn(0, 255).toByte()
                }
                val cx = (u * o.w).toInt(); val cy = (v * o.h).toInt(); val r = (0.0125f * max(o.w, o.h)).toInt()
                val sp = ArrayList<Float>(); for (yy in cy - r..cy + r) for (xx in cx - r..cx + r) if (xx in 0 until o.w && yy in 0 until o.h) sp += ys[yy * o.w + xx]
                sp.sort(); val so = ys.sortedArray()
                println(String.format("%-8s ev %+.2f white %.1f ratio cap %.0f: spot %.1f%% grey · %.1f%% at white · luma 10/50/90/99%%: %.3f %.3f %.3f %.3f · %s",
                    name, e, wp, cap, sp[sp.size / 2] * 100, clip * 100f / n, so[n / 10], so[n / 2], so[n * 9 / 10], so[n * 99 / 100], o.info.substringBefore(" · clipped")) + String.format(" · over white: %.1f%% of pixels, mean saturation %.2f", satN * 100f / n, if (satN > 0) satSum / satN else 0f))
                File(dir, "$name.ppm").outputStream().use { os -> os.write("P6\n${o.w} ${o.h}\n255\n".toByteArray()); os.write(px) }
            }
        }
    }
}

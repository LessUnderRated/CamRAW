package com.cameratesy.probe

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sin

/**
 * Synthetic RAW: a known linear-sRGB scene is pushed backwards through the camera model (inverse colour matrix,
 * inverse WB, lens shading falloff, black level, 10-bit-ish white level) and mosaicked in each CFA layout.
 * The develop must give the scene back (sRGB-encoded) and the exposure solve must hit the target median.
 */
class RawDevelopTest {
    private val w = 320; private val h = 240

    private fun scene(x: Int, y: Int): FloatArray {
        // smooth colour field + a few flat patches (demosaic is exact on smooth data, up to MHC's small bias)
        val r = 0.05f + 0.35f * (0.5f + 0.5f * sin(x * 0.02f)); val g = 0.05f + 0.3f * (0.5f + 0.5f * sin(y * 0.025f + 1f))
        val b = 0.04f + 0.25f * (0.5f + 0.5f * sin((x + y) * 0.015f + 2f))
        return floatArrayOf(r, g, b)
    }

    private fun inv3(m: FloatArray): FloatArray {
        val a = m[0]; val b = m[1]; val c = m[2]; val d = m[3]; val e = m[4]; val f = m[5]; val g = m[6]; val hh = m[7]; val i = m[8]
        val det = a * (e * i - f * hh) - b * (d * i - f * g) + c * (d * hh - e * g)
        return floatArrayOf(e * i - f * hh, c * hh - b * i, b * f - c * e, f * g - d * i, a * i - c * g, c * d - a * f, d * hh - e * g, b * g - a * hh, a * e - b * d).map { it / det }.toFloatArray()
    }

    private fun makeRaw(cfa: Int): RawDevelop.Input {
        val pat = when (cfa) { 1 -> intArrayOf(1, 0, 2, 1); 2 -> intArrayOf(1, 2, 0, 1); 3 -> intArrayOf(2, 1, 1, 0); else -> intArrayOf(0, 1, 1, 2) }
        val ccm = floatArrayOf(1.6f, -0.45f, -0.15f, -0.25f, 1.45f, -0.2f, 0.02f, -0.5f, 1.48f)
        val inv = inv3(ccm); val gains = floatArrayOf(2.1f, 1f, 1f, 1.7f)
        val black = floatArrayOf(64f, 64f, 64f, 64f); val white = 1023f
        val mapW = 17; val mapH = 13
        val shading = FloatArray(mapW * mapH * 4)
        for (j in 0 until mapH) for (i in 0 until mapW) {
            val dx = i / (mapW - 1f) - 0.5f; val dy = j / (mapH - 1f) - 0.5f
            val gn = 1f + 2.2f * (dx * dx + dy * dy)          // up to ~1.55x in the corners
            for (c in 0 until 4) shading[(j * mapW + i) * 4 + c] = gn
        }
        val data = ShortArray(w * h)
        for (y in 0 until h) for (x in 0 until w) {
            val s = scene(x, y)
            val cam = FloatArray(3) { k -> inv[k * 3] * s[0] + inv[k * 3 + 1] * s[1] + inv[k * 3 + 2] * s[2] }
            val p = ((y and 1) shl 1) or (x and 1); val c = pat[p]
            val gain = when (c) { 0 -> gains[0]; 2 -> gains[3]; else -> 1f }
            val dx = x / (w - 1f) - 0.5f; val dy = y / (h - 1f) - 0.5f
            val fall = 1f / (1f + 2.2f * (dx * dx + dy * dy))
            val v = cam[c] / gain * fall
            data[y * w + x] = (black[p] + v * (white - black[p])).coerceIn(0f, 1023f).toInt().toShort()
        }
        return RawDevelop.Input(w, h, data, cfa, black, white, gains, ccm, shading, mapW, mapH)
    }

    @Test fun developRecoversSceneForEveryCfa() {
        RawDevelop(4).use { dev ->
            for (cfa in 0..3) {
                val out = dev.develop(makeRaw(cfa), 0f, half = false)
                var err = 0.0; var n = 0
                for (y in 4 until h - 4) for (x in 4 until w - 4) {
                    val s = scene(x, y); val c = out.argb[y * w + x]
                    val got = floatArrayOf(((c shr 16) and 255) / 255f, ((c shr 8) and 255) / 255f, (c and 255) / 255f)
                    for (k in 0 until 3) { err += abs(got[k] - RawDevelop.enc(s[k])); n++ }
                }
                val mae = err / n * 255
                println("cfa $cfa: mean abs error %.2f / 255 (%d ms)".format(mae, out.ms))
                assertTrue("cfa $cfa mae $mae", mae < 2.0)
                val half = dev.develop(makeRaw(cfa), 0f, half = true)
                assertEquals(w / 2, half.w)
            }
        }
    }

    @Test fun exposureSolveHitsTarget() {
        // tone-curve LUT: neutral gamma-ish curve, monotonic
        val n = CpuLut.N; val d = FloatArray(n * n * n * 3)
        for (b in 0 until n) for (g in 0 until n) for (r in 0 until n) {
            val o = ((b * n + g) * n + r) * 3
            d[o] = (r / 31f).pow(0.7f); d[o + 1] = (g / 31f).pow(0.7f); d[o + 2] = (b / 31f).pow(0.7f)
        }
        val lut = CpuLut(d)
        RawDevelop(2).use { dev ->
            val st = dev.stats(makeRaw(0), step = 4)
            val ev = dev.solveExposure(st, lut, 0.55f)
            // check: the median after the solve is the target
            val o = FloatArray(3); val g = 2f.pow(ev)
            val lum = (0 until st.size / 3).map { i -> lut.apply(RawDevelop.enc(st[i * 3] * g), RawDevelop.enc(st[i * 3 + 1] * g), RawDevelop.enc(st[i * 3 + 2] * g), o); 0.2126f * o[0] + 0.7152f * o[1] + 0.0722f * o[2] }.sorted()
            println("solved EV %.3f median %.3f".format(ev, lum[lum.size / 2]))
            assertEquals(0.55f, lum[lum.size / 2], 0.01f)
        }
    }

    // ---- lamp scene: the capture that came out pink (Galaxy S26, tungsten lamp on a red/black checked blanket) ----
    private val lw = 1200; private val lh = 900
    private val lampCcm = floatArrayOf(1.391f, -0.266f, -0.125f, -0.336f, 1.250f, 0.086f, -0.164f, -1.313f, 2.477f)   // from the device log
    private val lampGains = floatArrayOf(1.36f, 1f, 1f, 2.95f)
    private fun hash(x: Int, y: Int): Float { var n = x * 374761393 + y * 668265263; n = (n xor (n ushr 13)) * 1274126177; return ((n xor (n ushr 16)) and 0xFFFF) / 65535f }

    /** linear sRGB scene radiance (already exposed: 1 = output white) */
    private fun lampScene(x: Int, y: Int): FloatArray {
        // test patches along the bottom
        if (y >= 780) {
            return when {
                x < 300 -> floatArrayOf(0.012f, 0.012f, 0.012f)                                   // dark neutral
                x < 600 -> floatArrayOf(0.18f, 0.18f, 0.18f)                                      // mid grey
                x < 900 -> if (x < 750) floatArrayOf(0.20f, 0.12f, 0.10f) else floatArrayOf(0.12f, 0.14f, 0.20f)   // colour edge
                else -> floatArrayOf(0.02f, 0.02f, 0.03f)
            }
        }
        if (y >= 700) { val e = 0.1f * 60f.pow(x / (lw - 1f)); return floatArrayOf(0.8f * e, 0.8f * e, 0.8f * e) }   // white card, 0.08 .. 4.8
        val dx = x - 800f; val dy = y - 250f; val d2 = dx * dx + dy * dy
        if (d2 < 28f * 28f) return floatArrayOf(40f, 36f, 30f)                                    // the bulb
        val light = 7f / (1f + d2 / (150f * 150f)) + 0.05f
        if (x < 150 || x >= 1050 || y < 50) return floatArrayOf(0.02f * light, 0.02f * light, 0.03f * light)
        val red = (((x - 150) / 100) + ((y - 50) / 100)) % 2 == 0
        val tex = 0.85f + 0.3f * hash(x / 2, y / 2)                                               // fabric weave
        return if (red) floatArrayOf(0.55f * tex * light, 0.02f * tex * light, 0.02f * tex * light)
        else floatArrayOf(0.03f * tex * light, 0.03f * tex * light, 0.035f * tex * light)
    }

    /** [under]: shot that many times darker by lowering the ISO - same light on the sensor, less of its range used */
    private fun lampRaw(seed: Long = 7, under: Float = 1f): RawDevelop.Input {
        val pat = intArrayOf(1, 2, 0, 1)                                                           // GBRG, as on the device
        val inv = inv3(lampCcm); val black = FloatArray(4) { 256f }; val white = 4095f
        val rnd = java.util.Random(seed); val data = ShortArray(lw * lh)
        for (y in 0 until lh) for (x in 0 until lw) {
            val s = lampScene(x, y); val c = pat[((y and 1) shl 1) or (x and 1)]
            val cam = inv[c * 3] * s[0] + inv[c * 3 + 1] * s[1] + inv[c * 3 + 2] * s[2]
            val v = max(0f, cam / (when (c) { 0 -> lampGains[0]; 2 -> lampGains[3]; else -> 1f })) / under
            val noisy = v + rnd.nextGaussian().toFloat() * kotlin.math.sqrt(8e-4f / under * v + 2e-5f / under)   // shot + read noise, about ISO 500
            data[y * lw + x] = (256.5f + noisy * (white - 256f)).coerceIn(0f, white).toInt().toShort()
        }
        return RawDevelop.Input(lw, lh, data, 2, black, white, lampGains, lampCcm)
    }

    private fun rgbOf(c: Int) = floatArrayOf(((c shr 16) and 255).toFloat(), ((c shr 8) and 255).toFloat(), (c and 255).toFloat())
    private fun meanRgb(argb: IntArray, w: Int, x0: Int, y0: Int, x1: Int, y1: Int, pick: (Int, Int) -> Boolean = { _, _ -> true }): FloatArray {
        val s = DoubleArray(3); var n = 0
        for (y in y0 until y1) for (x in x0 until x1) if (pick(x, y)) { val c = rgbOf(argb[y * w + x]); for (k in 0 until 3) s[k] += c[k]; n++ }
        return FloatArray(3) { (s[it] / max(1, n)).toFloat() }
    }
    private fun chromaSd(argb: IntArray, w: Int, x0: Int, y0: Int, x1: Int, y1: Int): Pair<Float, Float> {
        // sd of luma and of the colour differences over 4x4 block means (blotches, not just pixel noise)
        val ys = ArrayList<Float>(); val cs = ArrayList<Float>()
        var y = y0
        while (y + 4 <= y1) { var x = x0; while (x + 4 <= x1) { val m = meanRgb(argb, w, x, y, x + 4, y + 4); ys += 0.2126f * m[0] + 0.7152f * m[1] + 0.0722f * m[2]; cs += m[0] - m[1]; cs += m[2] - m[1]; x += 4 }; y += 4 }
        fun sd(l: List<Float>): Float { val mu = l.average(); return kotlin.math.sqrt(l.sumOf { (it - mu) * (it - mu) } / l.size).toFloat() }
        val half = cs.size / 2
        return sd(ys) to kotlin.math.sqrt((sd(cs.filterIndexed { i, _ -> i % 2 == 0 }).pow(2) + sd(cs.filterIndexed { i, _ -> i % 2 == 1 }).pow(2)) / 2f).also { check(half > 0) }
    }
    private fun savePpm(argb: IntArray, w: Int, h: Int, f: java.io.File) {
        val b = ByteArray(w * h * 3); for (i in 0 until w * h) { val c = argb[i]; b[i * 3] = (c shr 16).toByte(); b[i * 3 + 1] = (c shr 8).toByte(); b[i * 3 + 2] = c.toByte() }
        f.outputStream().use { it.write("P6\n$w $h\n255\n".toByteArray()); it.write(b) }
    }

    @Test fun lampLitRedStaysRed() {
        val raw = lampRaw()
        RawDevelop(4).use { dev ->
            val out = dev.develop(raw, 0f, half = false)
            println("lamp: ${out.info} · ${out.ms} ms")
            System.getProperty("raw.dbg")?.takeIf { it.isNotEmpty() }?.let { savePpm(out.argb, lw, lh, java.io.File(it, "lamp_new.ppm")) }
            val isRed = { x: Int, y: Int -> x in 150 until 1050 && y in 50 until 700 && (((x - 150) / 100) + ((y - 50) / 100)) % 2 == 0 }
            // red squares by how far the red channel is past the sensor range
            val inv = inv3(lampCcm)
            fun over(x: Int, y: Int): Float { val s = lampScene(x, y); return (inv[0] * s[0] + inv[1] * s[1] + inv[2] * s[2]) / lampGains[0] }
            for ((name, lo, hi, maxG) in listOf(
                arrayOf("red, within the sensor range but past the old clamp", 0.76f, 0.9f, 80f),
                arrayOf("red, sensor clipped up to 1.5x", 1.0f, 1.5f, 90f),
                arrayOf("red, sensor clipped 1.5x .. 2.5x (rolling off to white)", 1.5f, 2.5f, 256f))) {
                val m = meanRgb(out.argb, lw, 150, 50, 1050, 700) { x, y -> isRed(x, y) && isRed(x - 6, y - 6) && isRed(x + 6, y + 6) && over(x, y) >= lo as Float && over(x, y) < hi as Float }
                println("  $name: ${m.joinToString { "%.0f".format(it) }}")
                // red, or red on its way to white - never another hue
                assertTrue("$name should be red, got ${m.toList()}", m[0] > 235f && m[1] < maxG as Float && m[2] < maxG && abs(m[1] - m[2]) < 12f)
            }
            // white card: neutral at every exposure, also far past clipping (no magenta)
            for (x0 in listOf(100, 500, 700, 800, 900, 1000, 1100)) {
                val m = meanRgb(out.argb, lw, x0, 710, x0 + 60, 770)
                println("  white card x=$x0: ${m.joinToString { "%.0f".format(it) }}")
                assertTrue("white card at $x0 not neutral: ${m.toList()}", abs(m[0] - m[1]) < 8f && abs(m[2] - m[1]) < 8f)
            }
            val bulb = meanRgb(out.argb, lw, 790, 240, 810, 260)
            assertTrue("bulb must be white: ${bulb.toList()}", bulb.all { it > 250f })
            // shadows: no colour cast from clamped noise
            // (mean in linear light, as the eye averages grain; truth 0.012)
            val dark = DoubleArray(3); var dn = 0
            for (y in 800 until 880) for (x in 20 until 280) { val c = rgbOf(out.argb[y * lw + x]); for (k in 0 until 3) dark[k] += RawDevelop.dec(c[k] / 255f).toDouble(); dn++ }
            for (k in 0 until 3) dark[k] /= dn.toDouble()
            println("  dark patch, linear: ${dark.joinToString { "%.4f".format(it) }}")
            assertTrue("dark patch cast: ${dark.toList()}", abs(dark[0] - dark[1]) < 0.0015 && abs(dark[2] - dark[1]) < 0.0015 && abs(dark[1] - 0.012) < 0.002)
            // chroma noise: down a lot against no denoise, brightness grain untouched
            val off = dev.develop(raw, 0f, half = false, denoise = 0f)
            System.getProperty("raw.dbg")?.takeIf { it.isNotEmpty() }?.let { savePpm(off.argb, lw, lh, java.io.File(it, "lamp_nodenoise.ppm")) }
            run { val d2 = DoubleArray(3); var n2 = 0
                for (y in 800 until 880) for (x in 20 until 280) { val c = rgbOf(off.argb[y * lw + x]); for (k in 0 until 3) d2[k] += RawDevelop.dec(c[k] / 255f).toDouble(); n2++ }
                println("  dark patch, linear, no denoise: ${d2.joinToString { "%.4f".format(it / n2) }}") }
            val a = chromaSd(off.argb, lw, 320, 800, 580, 880); val b = chromaSd(out.argb, lw, 320, 800, 580, 880)
            println("  grey patch (4x4 means): luma sd %.2f -> %.2f, colour sd %.2f -> %.2f".format(a.first, b.first, a.second, b.second))
            println("  noise profile, no denoise: ${NoiseProfile.estimate(off.argb, lw, lh)}"); println("  noise profile:             ${NoiseProfile.estimate(out.argb, lw, lh)}")
            assertTrue("colour noise should drop at least 3x (${a.second} -> ${b.second})", b.second < a.second / 3f)
            assertTrue("brightness grain must stay (${a.first} -> ${b.first})", b.first > a.first * 0.8f && b.first < a.first * 1.1f)
            // a colour edge with little brightness contrast survives the denoise
            val l = meanRgb(out.argb, lw, 730, 800, 746, 880); val lFar = meanRgb(out.argb, lw, 640, 800, 700, 880)
            val r = meanRgb(out.argb, lw, 754, 800, 770, 880); val rFar = meanRgb(out.argb, lw, 800, 800, 860, 880)
            println("  colour edge: left ${l.joinToString { "%.0f".format(it) }} (far ${lFar.joinToString { "%.0f".format(it) }}) | right ${r.joinToString { "%.0f".format(it) }} (far ${rFar.joinToString { "%.0f".format(it) }})")
            for (k in 0 until 3) { assertEquals(lFar[k], l[k], 5f); assertEquals(rFar[k], r[k], 5f) }
        }
    }

    /**
     * The same scene shot 2 EV darker (what the camera does when the first frame has saturated areas) and brightened
     * back by the develop: nothing lit by the lamp may come out pink or white, brighter squares stay brighter.
     */
    @Test fun shotForTheHighlightsKeepsLitRedRed() {
        val auto = lampRaw(); val dark = lampRaw(under = 4f)
        RawDevelop(4).use { dev ->
            val c1 = dev.clipped(auto); val c4 = dev.clipped(dark)
            println("clipped: auto ${c1.joinToString { "%.2f%%".format(it * 100) }} | 2 EV under ${c4.joinToString { "%.2f%%".format(it * 100) }}")
            assertTrue("auto-exposed frame must ask for a darker one", c1[0] > 0.003f && c1[2] > c1[3])
            // what is left is the bulb and the far end of the white card (4.8x white), not the blanket
            assertTrue("darker frame must be nearly free of saturation", c4[0] < 0.01f && c4[0] < 0.75f * c1[0])
            val st = dev.stats(dark); val white = dev.whitePoint(st, 2f)
            val out = dev.develop(dark, 2f, half = false, white = white)
            println("lamp, 2 EV under: white point $white · ${out.info}")
            System.getProperty("raw.dbg")?.takeIf { it.isNotEmpty() }?.let { savePpm(out.argb, lw, lh, java.io.File(it, "lamp_under.ppm")) }
            assertTrue("white point should be where the lit squares are: $white", white > 2f && white < 6f)
            val glob = dev.develop(dark, 2f, half = false, white = 1.29f)   // global curve only, for comparison
            System.getProperty("raw.dbg")?.takeIf { it.isNotEmpty() }?.let { savePpm(glob.argb, lw, lh, java.io.File(it, "lamp_under_global.ppm")) }
            val isRed = { x: Int, y: Int -> x in 150 until 1050 && y in 50 until 700 && (((x - 150) / 100) + ((y - 50) / 100)) % 2 == 0 }
            val inv = inv3(lampCcm)
            fun over(x: Int, y: Int): Float { val s = lampScene(x, y); return (inv[0] * s[0] + inv[1] * s[1] + inv[2] * s[2]) / lampGains[0] }
            var last = 0f
            for ((lo, hi) in listOf(0.1f to 0.2f, 0.2f to 0.4f, 0.4f to 0.76f, 0.76f to 1.2f, 1.2f to 1.8f, 1.8f to 3f)) {
                val m = meanRgb(out.argb, lw, 150, 50, 1050, 700) { x, y -> isRed(x, y) && isRed(x - 6, y - 6) && isRed(x + 6, y + 6) && over(x, y) >= lo && over(x, y) < hi }
                println("  red at %.2f..%.2fx the auto-exposed sensor range: ${m.joinToString { "%.0f".format(it) }}".format(lo, hi))
                // sRGB-encoded: green and blue at most a quarter of red means linear below 5 % - a saturated red
                assertTrue("red at $lo..$hi came out ${m.toList()}", m[1] < 0.3f * m[0] && m[2] < 0.3f * m[0])
                assertTrue("brighter squares must stay brighter ($lo..$hi: ${m[0]} after $last)", m[0] > last + 2f || (last > 250f && m[0] >= last - 0.5f))
                last = m[0]
            }
            // every single pixel of the lit squares: no white or pink holes
            var pale = 0; var n = 0
            for (y in 50 until 700) for (x in 150 until 1050) if (isRed(x, y) && isRed(x - 6, y - 6) && isRed(x + 6, y + 6) && over(x, y) > 0.5f &&
                (x - 800) * (x - 800) + (y - 250) * (y - 250) > 40 * 40) {                       // not the bulb itself
                val c = rgbOf(out.argb[y * lw + x]); n++; if (c[1] > 0.5f * c[0] || c[2] > 0.5f * c[0]) pale++
            }
            println("  pale pixels in the lit red squares: $pale of $n")
            assertTrue("$pale of $n lit red pixels are pale", pale < n / 2000)
            for (x0 in listOf(100, 500, 700, 800, 900, 1000, 1100)) {
                val m = meanRgb(out.argb, lw, x0, 710, x0 + 60, 770)
                println("  white card x=$x0: ${m.joinToString { "%.0f".format(it) }}")
                assertTrue("white card at $x0 not neutral: ${m.toList()}", abs(m[0] - m[1]) < 8f && abs(m[2] - m[1]) < 8f)
            }
            // mid grey 0.18 -> 118 with the global curve; local tone mapping (compression x4.4) may darken it a little
            val grey = meanRgb(out.argb, lw, 320, 800, 580, 880)
            println("  mid grey: ${grey.joinToString { "%.0f".format(it) }}")
            for (k in 0 until 3) assertEquals(112f, grey[k], 8f)
            // the white card keeps its gradation instead of running into white (global curve: flat from x=800)
            val c800 = meanRgb(out.argb, lw, 800, 710, 860, 770)[1]; val c1100 = meanRgb(out.argb, lw, 1100, 710, 1160, 770)[1]
            assertTrue("white card gradation lost: $c800 -> $c1100", c1100 > c800 + 4f)
            println("  colour probe: ${dev.colourProbe(dark)}")
        }
    }

    /**
     * The phone's JPEG is more saturated than the camera's colour matrix (lamp-lit red: G/R ~0.05 vs 0.25). A "JPEG"
     * made from the same RAW with a known saturation boost, turned 90 degrees as the phone stores it: the colour match
     * must find the boost from the two images, keep white white, and make the develop's reds as saturated as the JPEG's.
     */
    @Test fun colourMatchFindsThePhonesSaturation() {
        val k = 0.45f; val lw3 = floatArrayOf(0.2126f, 0.7152f, 0.0722f)
        // the camera's matrix is the scene's colour washed out by k; the "JPEG" has the scene's true colour
        val wash = FloatArray(9) { (if (it / 3 == it % 3) 1f - k else 0f) + k * lw3[it % 3] }
        val sat = FloatArray(9) { (if (it / 3 == it % 3) 1f / (1f - k) else 0f) - k / (1f - k) * lw3[it % 3] }   // its inverse
        val truth = lampRaw(under = 4f)
        RawDevelop(4).use { dev ->
            val raw = dev.withMatrix(truth, wash)
            val jpg = dev.develop(truth, 1f, half = true, denoise = 0f)
            // turn 90 degrees clockwise, as the phone's JPEG is stored, and linearise
            val jw = jpg.h; val jh = jpg.w; val lin = FloatArray(jw * jh * 3)
            for (y in 0 until jpg.h) for (x in 0 until jpg.w) {
                val c = jpg.argb[y * jpg.w + x]; val nx = jpg.h - 1 - y; val ny = x; val i = (ny * jw + nx) * 3
                lin[i] = RawDevelop.dec(((c shr 16) and 255) / 255f); lin[i + 1] = RawDevelop.dec(((c shr 8) and 255) / 255f); lin[i + 2] = RawDevelop.dec((c and 255) / 255f)
            }
            val cm = dev.matchColour(raw, 1f, lin, jw, jh, 90)
            println("colour match: ${cm.info}")
            println("  true boost: ${sat.joinToString(" ") { "%.3f".format(it) }}")
            for (r in 0 until 3) assertEquals("row $r must keep white white", 1f, cm.m[r * 3] + cm.m[r * 3 + 1] + cm.m[r * 3 + 2], 1e-4f)
            // the editor's COLOR MATCH slider undoes the match with the inverse: inverse x matrix = identity
            val inv = RawDevelop.inverse3(cm.m)
            for (r in 0 until 3) for (c in 0 until 3) assertEquals((if (r == c) 1f else 0f), (0 until 3).sumOf { (inv[r * 3 + it] * cm.m[it * 3 + c]).toDouble() }.toFloat(), 1e-4f)
            // the scene has few hues (red, greys, two muted patches), so the matrix itself is not pinned down - what it
            // does to those hues is
            // the matched develop's lit red against the JPEG's
            val a = dev.develop(dev.withMatrix(raw, cm.m), 1f, half = true, denoise = 0f)
            val base = dev.develop(raw, 1f, half = true, denoise = 0f)
            fun gr(o: RawDevelop.Output): Float {
                var g = 0.0; var r = 0.0
                for (y in 150 until 200) for (x in 300 until 345) { val c = o.argb[y * o.w + x]; r += RawDevelop.dec(((c shr 16) and 255) / 255f); g += RawDevelop.dec(((c shr 8) and 255) / 255f) }
                return (g / r).toFloat()
            }
            println("  red square G/R: camera matrix %.3f · JPEG %.3f · matched %.3f".format(gr(base), gr(jpg), gr(a)))
            assertEquals(gr(jpg), gr(a), 0.25f * gr(jpg) + 0.005f)
            // no colour variety (a grey card only): keep the camera's matrix
            val grey = FloatArray(jw * jh * 3) { 0.18f }
            val none = dev.matchColour(raw, 1f, grey, jw, jh, 90)
            println("  grey-only JPEG: ${none.info}")
            assertTrue("a JPEG without colour must not change the matrix", none.m.contentEquals(floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)))
            // the JPEG read the wrong way round: the blocks do not line up, keep the camera's matrix
            val wrong = dev.matchColour(raw, 1f, lin, jw, jh, 270)
            println("  JPEG turned the wrong way: ${wrong.info}")
            assertTrue("misaligned JPEG must not change the matrix", wrong.m.contentEquals(floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)))
        }
    }

    /** A zoomed picture is the centre of the RAW frame: the exposure must come from that part, not from the dark surround. */
    @Test fun exposureFollowsTheZoomCrop() {
        val fw = 640; val fh = 480; val data = ShortArray(fw * fh)
        val gains = floatArrayOf(2f, 1f, 1f, 1.5f); val pat = intArrayOf(0, 1, 1, 2)
        for (y in 0 until fh) for (x in 0 until fw) {
            val inside = x in fw / 4 until fw * 3 / 4 && y in fh / 4 until fh * 3 / 4
            val c = pat[((y and 1) shl 1) or (x and 1)]
            val v = (if (inside) 0.2f else 0.02f) * (0.8f + 0.4f * hash(x / 2, y / 2)) / (when (c) { 0 -> gains[0]; 2 -> gains[3]; else -> 1f })
            data[y * fw + x] = (64.5f + v * (1023f - 64f)).toInt().toShort()
        }
        val raw = RawDevelop.Input(fw, fh, data, 0, FloatArray(4) { 64f }, 1023f, gains, floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f))
        val n = CpuLut.N; val d = FloatArray(n * n * n * 3)
        for (b in 0 until n) for (g in 0 until n) for (r in 0 until n) { val o = ((b * n + g) * n + r) * 3; d[o] = r / 31f; d[o + 1] = g / 31f; d[o + 2] = b / 31f }
        val lut = CpuLut(d); val target = RawDevelop.enc(0.2f)
        RawDevelop(2).use { dev ->
            val full = dev.solveExposure(dev.stats(raw), lut, target); val zoomed = dev.solveExposure(dev.stats(raw, 2f), lut, target)
            println("EV for the whole frame %.2f, for the 2x crop %.2f".format(full, zoomed))
            assertEquals(0f, zoomed, 0.15f)
            assertTrue("whole-frame exposure is the dark surround's", full > 2.5f)
            val c = dev.clipped(raw, 2f); assertEquals(0f, c[0], 0f)
        }
    }

    /** -Draw.in=<dump from tools/filmsim/dump_dng.py> -Draw.luts=<a.rgb,b.rgb> -Draw.out=<prefix>: develop a real phone DNG. */
    @Test fun realDng() {
        val inp = System.getProperty("raw.in")?.takeIf { it.isNotEmpty() } ?: return
        val b = java.io.File(inp).readBytes(); val bb = java.nio.ByteBuffer.wrap(b).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        val w = bb.int; val h = bb.int; val cfa = bb.int
        val black = FloatArray(4) { bb.float }; val white = bb.float; val gains = FloatArray(4) { bb.float }; val ccm = FloatArray(9) { bb.float }
        val target = bb.float
        val data = ShortArray(w * h); bb.asShortBuffer().get(data)
        val raw = RawDevelop.Input(w, h, data, cfa, black, white, gains, ccm)
        val out = System.getProperty("raw.out")!!
        RawDevelop().use { dev ->
            val luts = System.getProperty("raw.luts")!!.split(",").map { f ->
                val px = java.io.File(f).readBytes(); CpuLut.fromStrip(IntArray(1024 * 32) { ((px[it * 3].toInt() and 255) shl 16) or ((px[it * 3 + 1].toInt() and 255) shl 8) or (px[it * 3 + 2].toInt() and 255) })
            }
            val t0 = System.currentTimeMillis()
            val ev = dev.solveExposure(dev.stats(raw), luts[0], target)
            val img = dev.develop(raw, ev)
            println("real: ${w}x$h EV %.2f develop %d ms, total %d ms".format(ev, img.ms, System.currentTimeMillis() - t0))
            val o = FloatArray(3)
            for ((k, lut) in (listOf<CpuLut?>(null) + luts).withIndex()) {
                val bytes = ByteArray(img.w * img.h * 3)
                for (i in 0 until img.w * img.h) {
                    val c = img.argb[i]; var r = ((c shr 16) and 255) / 255f; var g = ((c shr 8) and 255) / 255f; var bl = (c and 255) / 255f
                    if (lut != null) { lut.apply(r, g, bl, o); r = o[0]; g = o[1]; bl = o[2] }
                    bytes[i * 3] = (r * 255 + 0.5f).toInt().toByte(); bytes[i * 3 + 1] = (g * 255 + 0.5f).toInt().toByte(); bytes[i * 3 + 2] = (bl * 255 + 0.5f).toInt().toByte()
                }
                java.io.File("${out}_$k.ppm").outputStream().use { it.write("P6\n${img.w} ${img.h}\n255\n".toByteArray()); it.write(bytes) }
            }
        }
    }
}

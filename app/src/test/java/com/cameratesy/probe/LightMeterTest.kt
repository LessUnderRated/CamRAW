package com.cameratesy.probe

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.log2
import kotlin.math.pow

/** The light meter against synthetic Bayer frames of known luminance, aperture, shutter and ISO (design doc tests). */
class LightMeterTest {
    private val w = 4080; private val h = 3060
    private val black = 256f; private val white = 4095f
    private val yW = floatArrayOf(0.25f, 0.68f, 0.07f)          // a forward matrix's Y row (sums to 1 for white-balanced neutral)

    /**
     * Frame of a scene of luminance [lum] (cd/m^2 at (u, v)), shot at N / t / S, with vignetting [vig] (gain lost at the
     * corner, as a shading map would put back) and per-channel WB [wb]: a neutral surface records Y = Y_target L t S / (K N^2).
     */
    private fun frame(lum: (Float, Float) -> Float, n: Float, tS: Double, iso: Int, cfa: Int = 0, vig: Float = 0f,
                      wb: FloatArray = floatArrayOf(1f, 1f, 1f), withMap: Boolean = true, yTarget: Float = LightMeter.Y_TARGET_DEFAULT): LightMeter.Frame {
        val col = LightMeter.cfaColours(cfa)
        fun fall(u: Float, v: Float): Float { val r2 = ((u - 0.5f) * (u - 0.5f) + (v - 0.5f) * (v - 0.5f)) / 0.5f; return 1f - vig * r2 }
        val px = LightMeter.Px { x, y ->
            val u = (x + 0.5f) / w; val v = (y + 0.5f) / h
            val Y = yTarget * lum(u, v) * tS.toFloat() * iso / (LightMeter.K * n * n)
            val c = col[(y and 1) * 2 + (x and 1)]
            val chan = when (c) { 0 -> 0; 3 -> 2; else -> 1 }
            (black + Y * fall(u, v) / wb[chan] * (white - black)).coerceIn(0f, white).toInt()
        }
        val mw = 17; val mh = 13
        val map = if (withMap && vig > 0f) FloatArray(mw * mh * 4) { i -> val c = i / 4; val u = (c % mw) / (mw - 1f); val v = (c / mw) / (mh - 1f); 1f / fall(u, v) } else null
        return LightMeter.Frame(w, h, px, cfa, FloatArray(4) { black }, white, map, mw, mh, false, wb, yW,
            (tS * 1e9).toLong(), iso, n, noise = 0f)
    }

    private fun ev100(lum: Float) = log2(lum * 100f / LightMeter.K)
    private val cal = LightMeter.Cal()

    @Test fun uniformSceneReadsItsLuminance() {
        // L, N, S from dim interior to sunlit at the S26's f-numbers; t from 2 stops under to 1 stop over the meter's own
        // exposure (N^2 / t = L S / K), the range one frame reads without clipping or noise
        val cases = listOf(Triple(250f, 1.8f, 100), Triple(4000f, 1.8f, 50), Triple(16f, 2.2f, 800), Triple(1000f, 2.4f, 100), Triple(60f, 1.8f, 400))
        for ((lum, n, iso) in cases) for (k in listOf(-2, 0, 1)) {
            val t = n * n * LightMeter.K / (lum * iso) * 2.0.pow(k)
            for (cfa in 0..3) {
                val g = LightMeter.grid(frame({ _, _ -> lum }, n, t, iso, cfa), cal)
                val r = LightMeter.read(g, LightMeter.Mode.AVERAGE)
                assertTrue("L $lum k $k cfa $cfa: ${r.ev} vs ${ev100(lum)} (${r.note})", abs(r.ev - ev100(lum)) < 0.02f)
            }
        }
    }

    @Test fun shadingMapAndWhiteBalanceAreUndone() {
        val lum = 500f
        val f = frame({ _, _ -> lum }, 2.2f, 2.2 * 2.2 * 12.5 / (lum * 100), 100, vig = 0.6f, wb = floatArrayOf(1.9f, 1f, 1.6f))
        val g = LightMeter.grid(f, cal)
        val corner = g.at(0.02f, 0.02f); val centre = g.at(0.5f, 0.5f)
        assertTrue("corner $corner centre $centre", abs(corner - ev100(lum)) < 0.03f && abs(centre - ev100(lum)) < 0.02f)
        // without the map the ultrawide's corners read dark - the pitfall the doc warns about
        val g2 = LightMeter.grid(frame({ _, _ -> lum }, 2.2f, 2.2 * 2.2 * 12.5 / (lum * 100), 100, vig = 0.6f, withMap = false), cal)
        assertTrue(g2.at(0.02f, 0.02f) < ev100(lum) - 0.5f)
    }

    @Test fun exposureChangesValidityNotTheReading() {
        // the same scene at exposures 2 stops under, at, and 1 over the surround's: same EV100 (absolute readings);
        // the bright square (+4 EV) clips in the longer two and drops out instead of shifting the reading
        val scene = { u: Float, v: Float -> if (u > 0.4f && u < 0.6f && v > 0.4f && v < 0.6f) 1920f else 120f }
        val t0 = 1.8 * 1.8 * 12.5 / (120 * 100)
        val reads = listOf(t0 / 4, t0, t0 * 2).map { t ->
            val g = LightMeter.grid(frame(scene, 1.8f, t, 100), cal); g.at(0.2f, 0.2f)
        }
        assertTrue(reads.toString(), reads.all { abs(it - ev100(120f)) < 0.02f })
    }

    @Test fun modes() {
        // grey surround (100 cd/m^2, exposed for it) with a bright window (+2.5 EV, under clipping) top right and a dark corner
        val win = 100f * 2f.pow(2.5f)
        val scene = { u: Float, v: Float -> when { u > 0.7f && v < 0.3f -> win; u < 0.2f && v > 0.8f -> 12f; else -> 100f } }
        val g = LightMeter.grid(frame(scene, 1.8f, 1.8 * 1.8 * 12.5 / (100 * 50), 50), cal)
        val spot = LightMeter.read(g, LightMeter.Mode.SPOT, LightMeter.Where(0.5f, 0.5f, 3f))
        assertEquals(ev100(100f), spot.ev, 0.02f)
        val avg = LightMeter.read(g, LightMeter.Mode.AVERAGE)
        // linear mean: 9% of the frame at +2.5 EV lifts it ~0.45 EV
        assertTrue("average is pulled up by the window: ${avg.ev}", avg.ev > ev100(100f) + 0.3f && avg.ev < ev100(100f) + 0.7f)
        // matrix: zone log-mean, centre-weighted: close to the surround
        val mat = LightMeter.read(g, LightMeter.Mode.MATRIX)
        assertTrue("matrix ${mat.ev} vs ${ev100(100f)} (${mat.note})", abs(mat.ev - ev100(100f)) < 0.5f)
        // ETTR: brightest 0.5% of cells at 0.85 of full scale
        val e = LightMeter.read(g, LightMeter.Mode.ETTR)
        assertEquals(ev100(win) - log2(LightMeter.Y_MAX_ETTR / LightMeter.Y_TARGET_DEFAULT), e.ev, 0.05f)
        // zone placement of the dark corner when exposing for the grey: 5 + (log2(12/100)) = ~V - 3
        assertEquals(5f + log2(12f / 100f), LightMeter.zone(g.at(0.1f, 0.9f), spot.ev), 0.34f)
    }

    @Test fun clippedSpotAsksForADarkerFrame() {
        val g = LightMeter.grid(frame({ _, _ -> 30000f }, 1.8f, 1 / 30.0, 400), cal)
        val r = LightMeter.read(g, LightMeter.Mode.SPOT, LightMeter.Where(0.5f, 0.5f, 3f))
        assertTrue(!r.valid && r.needDarker)
        val e = LightMeter.read(g, LightMeter.Mode.ETTR)
        assertTrue(e.needDarker)
    }

    @Test fun fullResolutionSpot() {
        val scene = { u: Float, v: Float -> val du = u - 0.3f; val dv = v - 0.6f; if (du * du * 16f / 9f + dv * dv < 0.0004f) 800f else 50f }
        val f = frame(scene, 2.4f, 2.4 * 2.4 * 12.5 / (800 * 100), 100)
        // a 30 px spot inside the small bright target the 128 x 96 grid only half covers
        val s = LightMeter.spot(f, cal, 0.3f, 0.6f, 30f)
        assertEquals(ev100(800f), s.ev, 0.03f)
    }

    @Test fun solver() {
        val lim = LightMeter.Limits(50, 6400, 1600, 10_000L, 30_000_000_000L)
        // EV100 12 at f/1.8: base ISO, t = N^2 / (2^12 * 0.5)
        val a = LightMeter.solve(12f, 1.8f, lim, 1 / 15f)
        assertEquals(50, a.iso); assertEquals(1.8 * 1.8 / (4096 * 0.5), a.tNs * 1e-9, 1e-6)
        // EV100 3 (dim): ISO rises until t fits 1/15 s
        val b = LightMeter.solve(3f, 1.8f, lim, 1 / 15f)
        assertEquals(1 / 15.0, b.tNs * 1e-9, 1e-4); assertEquals(3f, b.ev, 0.02f)
        // EV100 -2: above the analog maximum the RAW underexposes
        val c = LightMeter.solve(-2f, 1.8f, lim, 1 / 15f)
        assertEquals(1600, c.iso); assertTrue("short ${c.shortStops}", c.shortStops > 1f)
        // 60 Hz mains: t rounded to whole 1/120 s, ISO keeps the exposure
        val d = LightMeter.solve(7f, 1.8f, lim, 1 / 15f, flickerHz = 60)
        val k = d.tNs * 1e-9 * 120
        assertEquals(Math.round(k).toDouble(), k, 1e-3); assertEquals(7f, d.ev, 0.05f)
        // strip: every pair exposes the same
        LightMeter.strip(10f, 2.2f, lim).forEach { (iso, t) -> assertEquals(10.0, log2(2.2 * 2.2 / t) - log2(iso / 100.0), 1e-6) }
    }

    @Test fun calibrationRecoversYTarget() {
        // a sensor whose true middle-grey level is 0.15: bracket -3..+2 EV around the handheld's EV 10 (frames over
        // 0.95 of full scale or under the noise excluded, as the procedure says)
        val truth = 0.15f; val evRef = 10f
        val samples = (-3..2).map { k ->
            val evFrame = evRef + k
            val y = truth * 2f.pow(evRef - evFrame)
            LightMeter.CalSample(y, evFrame, 50, y < 0.95f && y > 0.004f)
        }
        val (yt, spread) = LightMeter.yTargetFrom(samples, evRef)
        assertEquals(truth, yt, 1e-4f); assertTrue(spread < 1e-3f)
        // ISO 400 labelled but really 1/6 stop hotter
        val s = LightMeter.CalSample(truth * 2f.pow(1f / 6f), evRef, 400, true)
        assertEquals(1f / 6f, LightMeter.isoCorrFrom(s, evRef, truth), 1e-4f)
        val c = LightMeter.Cal(truth); c.isoCorrection[50] = 0f; c.isoCorrection[400] = 1f / 6f
        assertEquals(1f / 12f, c.isoCorr(141), 0.01f)
        assertEquals(c.toJson().toString(), LightMeter.Cal.fromJson(c.toJson()).toJson().toString())
    }

    @Test fun formulas() {
        // render gain: a capture 2 EV under the render reading (ETTR) is lifted to 0.18 for the metered grey
        assertEquals(0.18f / LightMeter.Y_TARGET_DEFAULT / 4f, LightMeter.renderGain(12f, 10f, LightMeter.Y_TARGET_DEFAULT), 1e-5f)
        assertEquals(LightMeter.K / 100f * 1024f, LightMeter.luminance(10f), 1e-3f)
        assertEquals(LightMeter.C_INCIDENT / 100f * 1024f, LightMeter.lux(10f), 1e-2f)
        // 1 degree on the wide (6.3 mm, 1.0 um pitch at full resolution): r = f tan(0.5 deg) / p
        val r = LightMeter.spotRadiusPx(1f, 6.3f, 0.001f)
        assertEquals(1f, LightMeter.spotAngleDeg(r, 6.3f, 0.001f), 1e-4f)
        assertEquals("1/125", LightMeter.fmtShutter(1 / 128.0)); assertEquals("2\"", LightMeter.fmtShutter(2.05)); assertEquals("0.5\"", LightMeter.fmtShutter(0.51))
        // HP5 reciprocity past 1 s: EV 0 at ISO 400, f/2.8 -> 1.96 s metered, 1.96^1.31 given
        val ext = LightMeter.external(0f, 400, 0f, 1.31f).first { it.first == 2.8f }
        assertTrue(ext.second > 1.0)
        assertEquals(ext.second.pow(1.31), ext.third, 1e-6)
    }

    /** Self-calibration: a sensor with a known electron count per level, paper texture and read noise on top. */
    @Test fun photonNoiseGivesTheShotSlope() {
        val kTrue = 1.6e-4f                       // 6250 e- at full scale
        fun hash(x: Int, y: Int, s: Int): Double { var h = x * 374761393 + y * 668265263 + s * 982451653; h = (h xor (h ushr 13)) * 1274126177; return ((h xor (h ushr 16)) and 0xFFFFFF) / 16777216.0 + 1e-9 }
        fun gauss(x: Int, y: Int, s: Int) = kotlin.math.sqrt(-2 * kotlin.math.ln(hash(x, y, s))) * kotlin.math.cos(2 * Math.PI * hash(x, y, s + 77))
        val ms = ArrayList<Float>(); val vs = ArrayList<Float>()
        for ((i, level) in listOf(0.02f, 0.04f, 0.08f, 0.16f, 0.32f, 0.6f).withIndex()) {
            val px = LightMeter.Px { x, y ->
                val tex = 1.0 + 0.02 * gauss(x, y, 999)                   // the paper: the same in every frame, 2% contrast
                val n = level * tex
                val noisy = n + kotlin.math.sqrt(kTrue * n + 2e-7) * gauss(x, y, i)
                (black + noisy * (white - black)).coerceIn(0.0, white.toDouble()).toInt()
            }
            val f = LightMeter.Frame(w, h, px, 2, FloatArray(4) { black }, white, null, 0, 0, true, floatArrayOf(1f, 1f, 1f), yW, 8_000_000L, 100, 1.8f)
            val pt = LightMeter.greenPatch(f, 0.5f, 0.5f, 180)
            assertEquals(level, pt.mean, level * 0.01f)
            assertTrue("white noise: d2 ${pt.varD2} d4 ${pt.varD4}", kotlin.math.abs(pt.varD2 / pt.varD4 - 1f) < 0.08f)
            ms += pt.mean; vs += pt.varD2
        }
        val (a, b, _) = LightMeter.shotSlope(ms.toFloatArray(), vs.toFloatArray()).toList()
        assertEquals(kTrue, a, kTrue * 0.06f)                          // the texture term must not leak into the slope
        assertEquals(0.02f * 0.02f, b, 1.5e-4f)
        // main camera of the S26: 2.0 um binned pixels, slope 1.6e-6 per ISO -> Y_target ~0.135
        assertEquals(0.135f, LightMeter.yTargetFromNoise(1.6e-6f * 100, 100, 2.0f), 0.002f)
    }

    /** METER mode: metering chosen after the shot - the gain from the light map puts what the mode reads at 0.18. */
    @Test fun meteringAfterTheShot() {
        // a face (150 cd/m^2) against a bright background (900), shot a stop darker than a meter would for the background
        // (the face is then 3.6 stops under middle grey in the RAW - still above the noise floor)
        val scene = { u: Float, v: Float -> if (u > 0.4f && u < 0.6f && v > 0.35f && v < 0.65f) 150f else 900f }
        val t = 1.8 * 1.8 * 12.5 / (900 * 100) / 2.0
        val g = LightMeter.grid(frame(scene, 1.8f, t, 100), cal)
        fun rawY(lum: Float) = LightMeter.Y_TARGET_DEFAULT * lum * t.toFloat() * 100 / (LightMeter.K * 1.8f * 1.8f)
        // spot on the face: its raw level times the gain is middle grey
        val spot = LightMeter.read(g, LightMeter.Mode.SPOT, LightMeter.Where(0.5f, 0.5f, 3f))
        assertEquals(0.18f, rawY(150f) * LightMeter.renderGain(spot.ev, g.evFrame, g.yTarget), 0.004f)
        // average: dominated by the background, so the face comes out well under middle grey
        val avg = LightMeter.read(g, LightMeter.Mode.AVERAGE)
        val face = rawY(150f) * LightMeter.renderGain(avg.ev, g.evFrame, g.yTarget)
        assertTrue("face at $face", face < 0.05f)
        // the shift the editor applies is relative to how the shot was developed
        val evDev = 1.0f
        assertEquals(log2(0.18f / rawY(150f)) - evDev, log2(LightMeter.renderGain(spot.ev, g.evFrame, g.yTarget)) - evDev, 0.03f)
    }

    data class Quad(val l: Float, val n: Float, val t: Double, val iso: Int)
}

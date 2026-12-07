package com.cameratesy.probe

import org.junit.Assert.assertTrue
import org.junit.Test

/** The infograph zooms where each effect shows: checked on scenes where the right spot is known. */
class EffectInfoTest {
    private val w = 1440; private val h = 1080; private val aw = 160; private val ah = 120

    /** grey background, a saturated red patch (top left), a saturated blue patch (top right), a flat mid-grey area
     *  (bottom left), a sharp high-contrast edge near the bottom-right corner */
    private fun scene(): IntArray = IntArray(aw * ah) { i ->
        val x = i % aw; val y = i / aw
        fun rgb(r: Int, g: Int, b: Int) = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        when {
            x in 10..35 && y in 10..30 -> rgb(220, 40, 30)
            x in 120..150 && y in 10..30 -> rgb(30, 60, 210)
            x in 135..158 && y in 95..118 -> if ((x / 3 + y / 3) % 2 == 0) rgb(250, 250, 250) else rgb(10, 10, 10)
            x in 10..60 && y in 70..110 -> rgb(128, 128, 128)
            else -> rgb(90 + (x * 7 + y * 13) % 40, 95, 100)       // mildly textured, desaturated
        }
    }
    private fun centre(r: FloatArray) = floatArrayOf((r[0] + r[2]) / 2, (r[1] + r[3]) / 2)
    private fun inside(r: FloatArray, u: Float, v: Float) = u in r[0]..r[2] && v in r[1]..r[3]

    // background blurred everywhere except a sharp subject in the middle
    private val coc = { u: Float, v: Float -> if (u in 0.4f..0.6f && v in 0.35f..0.65f) 0f else 18f }
    private val lights = listOf(
        FlareSources.Src(0.3f, 0.5f, 0.004f, 1e-5f, 1f, 0.8f, 0.5f, 1f),    // blurred, near the centre
        FlareSources.Src(0.93f, 0.08f, 0.004f, 1e-5f, 1f, 1f, 1f, 1f),      // blurred, in a corner
        FlareSources.Src(0.5f, 0.5f, 0.03f, 3e-3f, 1f, 1f, 1f, 1f))         // big, in focus (the brightest)

    private fun roi(where: EffectInfo.Where, l: List<FlareSources.Src> = lights) =
        EffectInfo.roi(where, w, h, scene(), aw, ah, coc, l, floatArrayOf(0.5f, 0.5f))

    @Test fun picksTheRightSpots() {
        assertTrue("light", inside(roi(EffectInfo.Where.LIGHT), 0.3f, 0.5f) || inside(roi(EffectInfo.Where.LIGHT), 0.93f, 0.08f))
        assertTrue("field light", inside(roi(EffectInfo.Where.FIELD_LIGHT), 0.93f, 0.08f))
        assertTrue("brightest", inside(roi(EffectInfo.Where.BRIGHTEST), 0.5f, 0.5f))
        val sat = centre(roi(EffectInfo.Where.SATURATED)); assertTrue("saturated ${sat.toList()}", sat[0] < 0.4f && sat[1] < 0.4f)
        val blue = centre(roi(EffectInfo.Where.BLUE)); assertTrue("blue ${blue.toList()}", blue[0] > 0.6f && blue[1] < 0.4f)
        val flat = centre(roi(EffectInfo.Where.FLAT_MID)); assertTrue("flat ${flat.toList()}", flat[0] < 0.45f && flat[1] > 0.55f)
        val edge = centre(roi(EffectInfo.Where.CORNER_EDGE)); assertTrue("corner edge ${edge.toList()}", edge[0] > 0.7f && edge[1] > 0.7f)
        val subj = roi(EffectInfo.Where.SUBJECT_EDGE)
        assertTrue("subject edge ${subj.toList()}", inside(subj, 0.4f, centre(subj)[1]) || inside(subj, 0.6f, centre(subj)[1]) || inside(subj, centre(subj)[0], 0.35f) || inside(subj, centre(subj)[0], 0.65f))
        // the filter ghost of the brightest light lands point-mirrored through the centre
        val one = listOf(FlareSources.Src(0.8f, 0.2f, 0.01f, 3e-4f, 1f, 1f, 1f, 1f))
        assertTrue("ghost", inside(roi(EffectInfo.Where.GHOST, one), 0.2f, 0.8f))
        assertTrue("note without lights (filter)", roi(EffectInfo.Where.GHOST, emptyList())[4] > 0.5f)
        // no lights at all: falls back and says so
        assertTrue("note without lights", roi(EffectInfo.Where.LIGHT, emptyList())[4] > 0.5f)
        assertTrue("note without lights (sunstar)", roi(EffectInfo.Where.BRIGHTEST, emptyList())[4] > 0.5f)
    }

    /** Filter / hood numbers as documented in Accessory (sources there). */
    @Test fun accessoryNumbers() {
        assertTrue(Accessory.ghost(0) == 0f && Accessory.veil(0) == 0f)
        // sensor 20% x two faces: multi-coated 0.4% -> 0.16%, single-coated 1.5% -> 0.6%, uncoated 4% -> 1.6% of a light
        assertTrue(kotlin.math.abs(Accessory.ghost(1) - 0.0016f) < 1e-5f)
        assertTrue(kotlin.math.abs(Accessory.ghost(2) - 0.006f) < 1e-5f)
        assertTrue(kotlin.math.abs(Accessory.ghost(3) - 0.016f) < 1e-5f)
        // Imatest: single-coated UV filter +0.17% veiling glare
        assertTrue(kotlin.math.abs(Accessory.veil(2) - 0.0017f) < 1e-6f)
        for (f in 0..3) { val t = Accessory.tint(f); val y = 0.2126f * t[0] + 0.7152f * t[1] + 0.0722f * t[2]; assertTrue("tint $f luma $y", y in 0.95f..1.02f) }
    }

    /** Light positions stay in the texture's own row order (the shaders compare them with texture coordinates). */
    @Test fun sourcesKeepRowOrder() {
        val w = 40; val h = 20; val px = FloatArray(w * h * 4)
        for (y in 3..5) for (x in 30..32) { val i = (y * w + x) * 4; px[i] = 1f; px[i + 1] = 1f; px[i + 2] = 1f; px[i + 3] = 1f }
        val s = FlareSources.find(px, w, h).single()
        assertTrue("x ${s.x}", kotlin.math.abs(s.x - 31.5f / w) < 1e-3f)
        assertTrue("y ${s.y} (row 4.5 of 20)", kotlin.math.abs(s.y - 4.5f / h) < 1e-3f)
    }
}

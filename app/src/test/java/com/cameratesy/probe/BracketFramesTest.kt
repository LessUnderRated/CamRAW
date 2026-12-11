package com.cameratesy.probe

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Frames of different exposures in one burst (HDR+ bracket; the auto-exposed frame of an HDR burst): a dim scene with a
 * bright window 15x brighter (clipped in the long frame), the long frame 8x the short one and shifted 9 / -5 px.
 * - the brightness ratio is measured from the pictures (pairGain), whatever the settings said;
 * - a frame whose exposure changed while it was read out is told apart (top / bottom differ);
 * - the long frame aligns onto the short reference when the reference is clipped at the same level (HdrBurst.process).
 */
class BracketFramesTest {
    private val w = 1024; private val h = 768; private val pat = intArrayOf(1, 2, 0, 1)
    private val black = FloatArray(4) { 256f }; private val white = 4095f
    private fun window(x: Float, y: Float) = x in 600f..900f && y in 100f..400f

    /** [exposure] may differ per row (a settings change during the read-out). */
    private fun frame(exposure: (Int) -> Float, tx: Float, ty: Float, seed: Long, a: Float = 4e-4f, b: Float = 2e-5f): ShortArray {
        val r = java.util.Random(seed); val c = FloatArray(3)
        return ShortArray(w * h) { i -> val x = i % w; val y = i / w
            val sx = x + 0.5f + tx; val sy = y + 0.5f + ty
            SynthBurst.scene(sx, sy, c)
            val v = c[pat[((y and 1) shl 1) or (x and 1)]] * (if (window(sx, sy)) 0.9f else 0.06f) * exposure(y)
            val nv = v + sqrt(a * maxOf(v, 0f) + b) * r.nextGaussian().toFloat()
            Math.round((256f + nv * (white - 256f)).coerceIn(0f, white)).toShort() }
    }

    @Test fun brightnessIsMeasuredFromThePictures() {
        val pool = Executors.newFixedThreadPool(4); val al = BurstAlign(pool, 4)
        try {
            val gs = al.grey(frame({ 1f }, 0f, 0f, 1), w, h, black, white)
            for ((ratio, tx, ty) in listOf(Triple(8f, 9f, -5f), Triple(2f, -3f, 4f), Triple(0.5f, 2f, 2f), Triple(1f, 6f, 1f))) {
                val gl = al.grey(frame({ ratio }, tx, ty, 2), w, h, black, white)
                val pg = BurstAlign.pairGain(gs, gl)
                assertNotNull(pg)
                println(String.format("exposure x%.1f, shift %.0f/%.0f: measured gain %.4f (true %.4f) on %d blocks · top %.4f bottom %.4f", ratio, tx, ty, pg!!.gain, 1f / ratio, pg.blocks, pg.top, pg.bottom))
                assertEquals(1f / ratio, pg.gain, 0.03f / ratio)
                assertTrue(!pg.split)
                // the unpaired mid-tone estimate this replaces, for the record
                println(String.format("   (each frame's own mid-tones: %.4f)", BurstAlign.gain(gs, gl)))
            }
            // the sensor switched from 4x to 8x halfway down the frame
            val pg = BurstAlign.pairGain(gs, al.grey(frame({ y -> if (y < h / 2) 4f else 8f }, 3f, -2f, 3), w, h, black, white))!!
            println(String.format("exposure changed mid-frame: top %.4f bottom %.4f -> split %b", pg.top, pg.bottom, pg.split))
            assertTrue(pg.split)
        } finally { pool.shutdown() }
    }

    @Test fun longFrameAlignsOnTheClippedReference() {
        val pool = Executors.newFixedThreadPool(4); val al = BurstAlign(pool, 4)
        try {
            val tx = 9f; val ty = -5f; val ratio = 8f
            val gs = al.grey(frame({ 1f }, 0f, 0f, 1), w, h, black, white)
            val gl0 = al.grey(frame({ ratio }, tx, ty, 2), w, h, black, white)
            val gain = BurstAlign.pairGain(gs, gl0)!!.gain
            val gl = BurstAlign.Plane(gl0.w, gl0.h, FloatArray(gl0.p.size) { (gl0.p[it] * gain).coerceAtMost(1f) })
            val cfg = al.config(gs, 16)
            fun run(ref: BurstAlign.Plane): Triple<Float, Float, BurstAlign.Rigid> {
                val f = al.align(al.reference(ref, cfg), gl)
                var bad = 0; var n = 0; var badWin = 0; var nWin = 0
                for (j in 1 until f.ty - 1) for (i in 1 until f.tx - 1) {
                    val e = sqrt((f.dx[j * f.tx + i] + tx / 2).let { it * it } + (f.dy[j * f.tx + i] + ty / 2).let { it * it })
                    val gx = 2f * (i * 8 + 8); val gy = 2f * (j * 8 + 8)
                    val near = gx in 560f..940f && gy in 60f..440f
                    if (near) { nWin++; if (e > 1f) badWin++ } else { n++; if (e > 1f) bad++ }
                }
                return Triple(bad.toFloat() / n, badWin.toFloat() / nWin, al.rigidify(f))
            }
            val plain = run(gs)
            val clamped = run(BurstAlign.Plane(gs.w, gs.h, FloatArray(gs.p.size) { minOf(gs.p[it], gain) }))
            for ((name, r) in listOf("reference as it is" to plain, "reference clipped like the long frame" to clamped))
                println(String.format("%s: tiles off by > 1 px: %.1f%% outside the window, %.1f%% in / around it · frame shift %.2f/%.2f (true %.2f/%.2f)",
                    name, r.first * 100, r.second * 100, r.third.cx, r.third.cy, -tx / 2, -ty / 2))
            assertTrue(clamped.second <= plain.second)
            assertTrue(clamped.second < 0.25f)
            assertTrue(abs(clamped.third.cx + tx / 2) < 0.3f && abs(clamped.third.cy + ty / 2) < 0.3f)
        } finally { pool.shutdown() }
    }
}

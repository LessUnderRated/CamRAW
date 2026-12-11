package com.cameratesy.probe

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

/** Developing a shot again at another exposure (editor) plans once and replans per exposure: same plan as planning
 *  afresh at that exposure, and the same picture. */
class ReplanTest {
    private fun input(): RawDevelop.Input {
        val w = 256; val h = 192; val rnd = java.util.Random(7)
        // a dark room with a bright, partly clipped window: exposures from -2 to +6 EV cross the local tone map's start
        val data = ShortArray(w * h) { i -> val x = i % w; val y = i / w
            val base = if (x in 150..230 && y in 30..120) 3800.0 else 80.0 + 40.0 * kotlin.math.sin(x * 0.2) * kotlin.math.cos(y * 0.15)
            (64 + base + rnd.nextGaussian() * 6).coerceIn(0.0, 4095.0).toInt().toShort() }
        return RawDevelop.Input(w, h, data, 0, FloatArray(4) { 64f }, 4095f, floatArrayOf(1.8f, 1f, 1f, 1.6f),
            floatArrayOf(1.6f, -0.4f, -0.2f, -0.3f, 1.5f, -0.2f, 0f, -0.5f, 1.5f))
    }

    @Test fun replanMatchesPlan() {
        val inp = input()
        RawDevelop().use { dev ->
            val st = dev.stats(inp)
            val p0 = dev.plan(inp, 1f, white = dev.whitePoint(st, 1f))
            for (ev in listOf(-2f, 0f, 1f, 2.5f, 4f, 6f)) {
                val wp = dev.whitePoint(st, ev)
                val a = dev.plan(inp, ev, white = wp); val b = dev.replan(p0, ev, wp)
                assertEquals(a.g, b.g, 1e-6f); assertEquals(a.ltm, b.ltm); assertEquals(a.ratio, b.ratio, 1e-6f); assertEquals(a.wT, b.wT, 1e-6f)
                assertArrayEquals(a.gains, b.gains, 0f); assertArrayEquals(a.noise, b.noise, 0f); assertEquals(a.ce, b.ce, 0f)
                assertArrayEquals(a.fw, b.fw, 0f); assertArrayEquals(a.fs, b.fs, 0f); assertArrayEquals(a.glob, b.glob, 0f)
            }
        }
    }
}

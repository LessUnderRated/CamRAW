package com.cameratesy.probe

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HandoverTest {
    /**
     * Simulated switch: old camera at 60 fps, pre-roll from Handover, camera closed for [gapMs] (open + session +
     * black warm-up), display ticking every 16 ms through a 48-frame ring. Returns the longest time the picture
     * stood still and whether a new-camera frame was ever shown before acceptance.
     */
    private fun simulate(gapMs: Double, delayMs: Double, estMs: Double): Pair<Double, Boolean> {
        val h = Handover()
        val ring = 48; val times = LongArray(ring); val valid = BooleanArray(ring); val isNew = BooleanArray(ring)
        var head = 0
        fun push(t: Long, new: Boolean) { times[head] = t; valid[head] = true; isNew[head] = new; head = (head + 1) % ring }
        val frame = 16_666_667L
        var t = 0L
        repeat(40) { push(t, false); t += frame }                     // running before the tap
        val tap = t
        var playT = tap - (delayMs * 1e6).toLong()
        val pre = h.prerollNs(estMs * 1e6, delayMs * 1e6).toLong()
        val close = tap + pre; val accept = close + (gapMs * 1e6).toLong()
        var lastOld = t - frame; var nextFrame = t                      // LiveRenderer: newest ring frame at the tap
        var shown = -1L; var shownSince = tap; var maxStill = 0L; var showedNew = false
        var now = tap
        while (now < accept) {
            while (nextFrame <= now) { if (nextFrame < close) { push(nextFrame, false); lastOld = nextFrame } else push(nextFrame, true); nextFrame += frame }
            playT = h.advance(playT, 16_000_000L)
            val i = h.pick(times, valid, playT, lastOld)
            if (i >= 0) {
                if (isNew[i]) showedNew = true
                if (times[i] != shown) { shown = times[i]; shownSince = now }
                maxStill = maxOf(maxStill, now - shownSince)
            }
            now += 16_000_000L
        }
        return maxStill / 1e6 to showedNew
    }

    @Test fun bankCoversTheGapWhenTheEstimateIsRight() {
        for ((gap, delay) in listOf(300.0 to 0.0, 500.0 to 0.0, 500.0 to 150.0, 400.0 to 250.0)) {
            val (still, showedNew) = simulate(gap, delay, gap)
            println("gap $gap ms delay $delay ms: longest still picture %.0f ms".format(still))
            assertTrue("gap $gap delay $delay: picture stood still $still ms", still <= 50.0)
            assertTrue(!showedNew)
        }
    }

    @Test fun aLongerGapThanExpectedOnlyHoldsTheRest() {
        val (still, showedNew) = simulate(700.0, 0.0, 500.0)
        println("gap 700 ms, estimate 500 ms: longest still picture %.0f ms".format(still))
        assertTrue(still < 700.0 - 0.4 * 500 + 60)                      // the bank still covered most of it
        assertTrue(!showedNew)
    }

    @Test fun blackWarmUpFramesAreNotAccepted() {
        val h = Handover(); h.startGap(0.45f)
        val seq = floatArrayOf(0f, 0f, 0.01f, 0.08f, 0.30f, 0.41f, 0.44f, 0.445f)
        var acceptedAt = -1
        for ((i, l) in seq.withIndex()) if (h.accept(l, 100_000_000L) != null) { acceptedAt = i; break }
        assertEquals(6, acceptedAt)                                     // first frame close to the old brightness AND steady
        val h2 = Handover(); h2.startGap(0.45f)
        repeat(30) { assertNull(h2.accept(0f, 1_000_000_000L)) }        // black stays out, even late
        assertEquals("accepted on timeout", h2.accept(0.2f, 1_900_000_000L))
    }

    /** Logged on the S26 (0.54): camera switches 525-755 ms, session restarts 39-169 ms, interleaved. */
    @Test fun estimatesFromTheLoggedGapsCoverTheNextCameraSwitch() {
        val h = Handover()
        val log = listOf(0 to 728.0, 0 to 525.0, 0 to 722.0, 0 to 528.0, 1 to 77.0, 0 to 734.0, 0 to 701.0, 1 to 83.0, 0 to 755.0, 1 to 169.0, 1 to 167.0)
        for ((kind, gap) in log) {
            val est = h.gapEstimate(kind) / 1e6
            if (kind == 0) {
                val (still, _) = simulate(gap, 0.0, est)
                println("camera switch gap $gap ms, estimate %.0f ms: longest still picture %.0f ms".format(est, still))
                assertTrue("gap $gap with estimate $est: still $still ms", still <= 50.0)
            }
            h.record(kind, gap * 1e6)
        }
        // restarts no longer drag the camera-switch estimate down
        assertTrue(h.gapEstimate(0) / 1e6 >= 755.0)
        assertTrue(h.gapEstimate(1) / 1e6 < 300.0)
    }

    /** Logged: a new camera that never came within the brightness band held 1.8 s; now steady frames go after 0.7 s. */
    @Test fun aSteadyButDifferentExposureIsAcceptedSooner() {
        val h = Handover(); h.startGap(0.45f)
        var at = -1L
        for (k in 0 until 40) { val t = k * 33_000_000L; if (h.accept(0.16f, t) != null) { at = t; break } }
        assertTrue("accepted at ${at / 1e6} ms", at in 700_000_000L..800_000_000L)
    }
}

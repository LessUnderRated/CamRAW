package com.cameratesy.probe

import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.concurrent.Executors

class RigidCheckTest {
    private val al = BurstAlign(Executors.newFixedThreadPool(2), 2)

    /** A frame shifted (+3, -2) and rolled 0.3 deg, with 12 tiles locked one pattern period (118 px) off. */
    @Test fun snapsFalseMatchesKeepsRoll() {
        val f = BurstAlign.Flow(60, 45, 16, 8)
        val roll = Math.toRadians(0.3).toFloat()
        val cx = (60 * 8) / 2f; val cy = (45 * 8) / 2f
        for (t in 0 until 45) for (s in 0 until 60) {
            val x = s * 8 + 8f - cx; val y = t * 8 + 8f - cy
            f.dx[t * 60 + s] = 3f - roll * y; f.dy[t * 60 + s] = -2f + roll * x
        }
        val truthX = f.dx.copyOf(); val truthY = f.dy.copyOf()
        val bad = (0 until 12).map { 900 + it * 37 }
        for (i in bad) { f.dx[i] += 118f; f.dy[i] += 103f }
        val r = al.rigidify(f)
        assertEquals(12, r.snapped)
        for (i in bad) { assertEquals(truthX[i], f.dx[i], 0.05f); assertEquals(truthY[i], f.dy[i], 0.05f) }
        assertEquals(3f, r.cx, 0.2f); assertEquals(-2f, r.cy, 0.2f)
        // the roll at the corners (~1.3 px) is motion, not an outlier
        assertEquals(truthX[0], f.dx[0], 0.05f)
    }

    @Test fun cleanFrameUntouched() {
        val f = BurstAlign.Flow(40, 30, 16, 8)
        for (i in f.dx.indices) { f.dx[i] = -5f + (i % 7) * 0.1f; f.dy[i] = 1f }
        val before = f.dx.copyOf()
        assertEquals(0, al.rigidify(f).snapped)
        for (i in before.indices) assertEquals(before[i], f.dx[i], 0f)
    }
}

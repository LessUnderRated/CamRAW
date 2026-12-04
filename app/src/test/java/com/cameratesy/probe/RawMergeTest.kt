package com.cameratesy.probe

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.sqrt

class RawMergeTest {
    private val w = 640; private val h = 480
    private val black = 64f; private val white = 1023f

    private fun hash(x: Int, y: Int): Float { var n = x * 374761393 + y * 668265263; n = (n xor (n ushr 13)) * 1274126177; return ((n xor (n ushr 16)) and 0xFFFF) / 65535f }
    /** value noise: non-repeating texture, smooth within a cell */
    private fun vnoise(x: Float, y: Float): Float {
        val x0 = kotlin.math.floor(x).toInt(); val y0 = kotlin.math.floor(y).toInt(); val fx = x - x0; val fy = y - y0
        val a = hash(x0, y0) + (hash(x0 + 1, y0) - hash(x0, y0)) * fx; val b = hash(x0, y0 + 1) + (hash(x0 + 1, y0 + 1) - hash(x0, y0 + 1)) * fx
        return a + (b - a) * fy
    }

    /** RGGB scene: smooth gradients + texture; [dx],[dy] shift in px (even = whole quads), a bright square at [objX]. */
    private fun frame(rnd: Random, dx: Int, dy: Int, objX: Int, noise: Float): ShortArray {
        val d = ShortArray(w * h)
        for (y in 0 until h) for (x in 0 until w) {
            val sx = x - dx; val sy = y - dy
            var v = 0.15f + 0.25f * sx / w + 0.15f * vnoise(sx / 32f, sy / 32f) + 0.08f * vnoise(sx / 6f + 50f, sy / 6f + 50f)
            if (sx in objX until objX + 60 && sy in 200 until 260) v = 0.85f
            val c = (y and 1) * 2 + (x and 1)
            val lvl = v * (if (c == 0) 0.9f else if (c == 3) 0.6f else 1f)
            val dn = black + lvl * (white - black) * 0.8f
            val sd = if (noise <= 0f) 0f else sqrt(noise * noise + dn * 0.05f)
            d[y * w + x] = (dn + rnd.nextGaussian().toFloat() * sd).toInt().coerceIn(0, 1023).toShort()
        }
        return d
    }
    private fun input(d: ShortArray) = RawDevelop.Input(w, h, d, 0, FloatArray(4) { black }, white, floatArrayOf(2f, 1f, 1f, 1.5f),
        floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f))

    @Test fun mergeAlignsAveragesAndRejectsMotion() {
        val rnd = Random(7); val noise = 6f
        val ref = frame(rnd, 0, 0, 100, noise)
        val clean = frame(Random(1), 0, 0, 100, 0f).let { c -> FloatArray(c.size) { c[it].toFloat() } }
        RawMerge(input(ref)).use { m ->
            for ((i, sh) in listOf(4 to 2, -2 to 6, 6 to -4, 2 to 2, -6 to 0).withIndex()) {
                // the bright object moves 30 px per frame: must not ghost
                println(m.add(frame(rnd, sh.first, sh.second, 100 + 30 * (i + 1), noise)))
            }
            val out = m.result()
            val s = out.dngDiv
            // noise against the clean scene, on a static area away from the object's path and the borders
            fun rms(get: (Int) -> Float): Double {
                var e = 0.0; var n = 0
                for (y in 40 until 180) for (x in 40 until 600) { val i = y * w + x; val d = get(i) - clean[i]; e += d * d; n++ }
                return sqrt(e / n)
            }
            val before = rms { ref[it].toFloat() }
            val after = rms { (out.data[it].toInt() and 0xFFFF) / s.toFloat() }
            println("noise rms single %.2f merged %.2f · mean frames %.2f".format(before, after, m.meanFrames()))
            assertTrue("merge should cut noise: $before -> $after", after < before * 0.6)
            // the object stays where the reference has it, no copies along its path
            val objRef = clean[230 * w + 130]; val bg = clean[230 * w + 300]
            assertEquals(objRef.toDouble(), ((out.data[230 * w + 130].toInt() and 0xFFFF) / s.toFloat()).toDouble(), 40.0)
            assertEquals(bg.toDouble(), ((out.data[230 * w + 300].toInt() and 0xFFFF) / s.toFloat()).toDouble(), 40.0)
            assertEquals(black * s, out.black[0], 0.01f); assertEquals(white * s, out.white, 0.01f)
        }
    }

    /** Burst frames at twice the reference's brightness (another exposure) must still align and merge cleanly. */
    @Test fun mergeHandlesABrighterBurst() {
        val rnd = Random(3); val noise = 4f
        val ref = frame(rnd, 0, 0, -1000, noise)
        val clean = frame(Random(1), 0, 0, -1000, 0f).let { c -> FloatArray(c.size) { c[it].toFloat() } }
        fun brighter(d: ShortArray) = ShortArray(d.size) { (((d[it].toInt() and 0xFFFF) - black) * 2f + black).toInt().coerceIn(0, 1023).toShort() }
        RawMerge(input(ref)).use { m ->
            val lines = listOf(4 to 2, -2 to 6, 6 to -4).map { (dx, dy) -> m.add(brighter(frame(rnd, dx, dy, -1000, noise / 2))) }
            lines.forEach(::println)
            assertTrue(lines.toString(), lines.all { it.contains("brightness x0.5") })
            val out = m.result(); val s = out.dngDiv
            var e = 0.0; var e1 = 0.0; var n = 0
            for (y in 40 until 440) for (x in 40 until 600) {
                val i = y * w + x
                val dm = (out.data[i].toInt() and 0xFFFF) / s.toFloat() - clean[i]; val d1 = ref[i] - clean[i]
                e += dm * dm; e1 += d1 * d1; n++
            }
            println("brighter burst: rms single %.2f merged %.2f".format(sqrt(e1 / n), sqrt(e / n)))
            assertTrue("merged ${sqrt(e / n)} vs single ${sqrt(e1 / n)}", sqrt(e / n) < 0.7 * sqrt(e1 / n))
        }
    }
}

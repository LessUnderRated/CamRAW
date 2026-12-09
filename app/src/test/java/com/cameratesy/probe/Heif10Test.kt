package com.cameratesy.probe

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class Heif10Test {
    private fun px(tf: Heif10.Tf, r: Float, g: Float, b: Float, gain: Float): IntArray {
        val p = Heif10.P010(2, 2, tf)
        val fb = ByteBuffer.allocateDirect(2 * 2 * 16).order(ByteOrder.nativeOrder()).asFloatBuffer()
        repeat(4) { fb.put(r); fb.put(g); fb.put(b); fb.put(gain) }
        fb.rewind()
        p.put(0, 2, 2, fb)
        val y = (p.buf.getShort(0).toInt() and 0xffff) shr 6
        val cb = (p.buf.getShort(8).toInt() and 0xffff) shr 6
        val cr = (p.buf.getShort(10).toInt() and 0xffff) shr 6
        return intArrayOf(y, cb, cr)
    }

    @Test fun hlgReferenceWhiteIs75Percent() {
        // BT.2408: 203 cd/m2 diffuse white = HLG 75 % -> narrow range 64 + 876 * 0.75 = 721
        val (y, cb, cr) = px(Heif10.Tf.HLG, 1f, 1f, 1f, 1f).toList()
        assertEquals(721.0, y.toDouble(), 2.0)
        assertEquals(512, cb); assertEquals(512, cr)
    }

    @Test fun hlgHeadroomStaysInRange() {
        val y4 = px(Heif10.Tf.HLG, 1f, 1f, 1f, 4f)[0]
        assertTrue("4x white brighter than white", y4 > 800)
        assertTrue("within narrow range", y4 <= 940)
        assertEquals(64, px(Heif10.Tf.HLG, 0f, 0f, 0f, 1f)[0])
    }

    @Test fun sdrMatchesAndroidDefault() {
        // BT.2020 matrix, limited range: what Android's P010 converter assumes when the colour tags are missing
        assertEquals(940, px(Heif10.Tf.SDR, 1f, 1f, 1f, 1f)[0])
        assertEquals(64, px(Heif10.Tf.SDR, 0f, 0f, 0f, 1f)[0])
        val (y, cb, cr) = px(Heif10.Tf.SDR, 1f, 0f, 0f, 1f).toList()
        assertEquals(Math.round(64 + 876 * 0.2627).toInt(), y); assertEquals(960, cr); assertTrue(cb < 512)
    }

    @Test fun oetfKnots() {
        assertEquals(0.5f, Heif10.oetf(1f / 12f), 1e-4f)
        assertEquals(1f, Heif10.oetf(1f), 1e-4f)
    }
}

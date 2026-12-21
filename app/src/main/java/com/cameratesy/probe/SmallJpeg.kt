package com.cameratesy.probe

import android.graphics.BitmapFactory

/** The phone's JPEG of a RAW shot at a quarter of its size (ARGB pixels), for what the develop takes from it. */
class SmallJpeg(val px: IntArray, val w: Int, val h: Int) {

    /** Median luma, sRGB-encoded 0..1: the brightness the develop is exposed to. */
    val median: Float = run {
        val hist = IntArray(BINS + 1)
        for (c in px) hist[((0.2126f * ((c shr 16) and 255) + 0.7152f * ((c shr 8) and 255) + 0.0722f * (c and 255)) * (BINS / 255f) + 0.5f).toInt()]++
        var n = 0; var i = 0
        while (i < BINS) { n += hist[i]; if (n > px.size / 2) break; i++ }
        i / BINS.toFloat()
    }

    /** Linear rgb at half this size ([w] / 2 x [h] / 2; means of 2x2 pixels), for RawDevelop.matchColour. */
    fun linear(): FloatArray {
        val lin = FloatArray(256) { RawDevelop.dec(it / 255f) * 0.25f }
        val lw = w / 2; val lh = h / 2; val o = FloatArray(lw * lh * 3)
        for (y in 0 until lh) for (x in 0 until lw) { val i = (y * lw + x) * 3
            for (k in 0 until 4) { val c = px[(2 * y + (k shr 1)) * w + 2 * x + (k and 1)]
                o[i] += lin[(c shr 16) and 255]; o[i + 1] += lin[(c shr 8) and 255]; o[i + 2] += lin[c and 255] } }
        return o
    }

    class Cells(val a: FloatArray, val w: Int, val h: Int)

    /** Cells for the phone look (PhoneLook.boxDown), turned [rot] degrees clockwise to stand upright. */
    fun cells(rot: Int): Cells {
        val f = PhoneLook.cell(w, h); val gw = w / f; val gh = h / f
        val a = PhoneLook.boxDown({ x, y, bw, bh, o -> for (j in 0 until bh) System.arraycopy(px, (y + j) * w + x, o, j * bw, bw) }, w, h, f)
        return if (rot == 90 || rot == 270) Cells(PhoneLook.turn(a, gw, gh, rot), gh, gw) else Cells(PhoneLook.turn(a, gw, gh, rot), gw, gh)
    }

    companion object {
        private const val BINS = 2048
        fun of(jpeg: ByteArray): SmallJpeg {
            val b = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, BitmapFactory.Options().apply { inSampleSize = 4 })
            val px = IntArray(b.width * b.height); b.getPixels(px, 0, b.width, 0, 0, b.width, b.height)
            return SmallJpeg(px, b.width, b.height).also { b.recycle() }
        }
    }
}

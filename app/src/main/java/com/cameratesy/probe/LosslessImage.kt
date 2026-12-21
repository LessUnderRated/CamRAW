package com.cameratesy.probe

import android.graphics.Bitmap
import android.graphics.ColorSpace
import java.nio.ByteBuffer

/** The develop as a bitmap, as it came: RGBA half floats, extended sRGB (highlights above white kept). */
object LosslessImage {
    /** From RawDevelop.Output.f16 (a direct buffer of RGBA halves): native memory to native memory (NativeMem), nothing on
     *  the Java heap. */
    fun f16Bitmap(w: Int, h: Int, f16: ByteBuffer): Bitmap {
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.RGBA_F16, true, ColorSpace.get(ColorSpace.Named.EXTENDED_SRGB))
        f16.rewind(); bmp.copyPixelsFromBuffer(f16)
        return bmp
    }
}

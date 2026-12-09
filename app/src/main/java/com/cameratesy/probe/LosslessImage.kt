package com.cameratesy.probe

import android.graphics.Bitmap
import android.graphics.ColorSpace
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * The develop handed to the editor without compression: a small header and the bitmap's raw pixels. It replaces a
 * JPEG at quality 97 that the editor then saved as JPEG again (two lossy passes on every RAW / HDR shot). RGBA_F16
 * (8 bytes a pixel, extended sRGB: highlights above white kept for the editor and an Ultra HDR save) or ARGB_8888.
 * About 100 MB for a 12 MP half-float frame, written and read in a fraction of a second (no encoding).
 */
object LosslessImage {
    const val EXT = ".crf"
    private const val MAGIC = 0x43524631          // "CRF1"

    class Image(val bitmap: Bitmap, val whiteT: Float)

    fun write(f: File, bmp: Bitmap, whiteT: Float = 1f) {
        val f16 = bmp.config == Bitmap.Config.RGBA_F16
        val head = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(MAGIC).putInt(bmp.width).putInt(bmp.height).putInt(if (f16) 1 else 0).putFloat(whiteT).putInt(0)
        head.flip()
        val px = NativeMem.alloc(bmp.byteCount, "crf")
        try {
            bmp.copyPixelsToBuffer(px); px.flip()
            RandomAccessFile(f, "rw").use { raf ->
                raf.setLength(0)
                val ch = raf.channel
                ch.write(head); while (px.hasRemaining()) ch.write(px)
            }
        } finally { NativeMem.free(px) }
    }

    fun read(f: File): Image {
        RandomAccessFile(f, "r").use { raf ->
            val ch = raf.channel
            val head = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
            while (head.hasRemaining()) if (ch.read(head) < 0) error("truncated header")
            head.flip()
            check(head.int == MAGIC) { "not a CamRaw lossless image" }
            val w = head.int; val h = head.int; val f16 = head.int == 1; val whiteT = head.float
            val bmp = if (f16) Bitmap.createBitmap(w, h, Bitmap.Config.RGBA_F16, true, ColorSpace.get(ColorSpace.Named.EXTENDED_SRGB))
                else Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val px = NativeMem.alloc(bmp.byteCount, "crf")
            try {
                while (px.hasRemaining()) if (ch.read(px) < 0) error("truncated pixels")
                px.flip(); bmp.copyPixelsFromBuffer(px)
            } finally { NativeMem.free(px) }
            return Image(bmp, if (whiteT > 0f) whiteT else 1f)
        }
    }

    /** A half-float bitmap (extended sRGB) from RawDevelop.Output.f16 (a direct buffer of RGBA halves): native memory
     *  to native memory (NativeMem), nothing on the Java heap. */
    fun f16Bitmap(w: Int, h: Int, f16: ByteBuffer): Bitmap {
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.RGBA_F16, true, ColorSpace.get(ColorSpace.Named.EXTENDED_SRGB))
        f16.rewind(); bmp.copyPixelsFromBuffer(f16)
        return bmp
    }
}

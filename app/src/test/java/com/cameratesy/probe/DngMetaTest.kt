package com.cameratesy.probe

import org.junit.Assert.assertEquals
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Metering tags patched into a TIFF: readable back, the existing tags and data untouched. */
class DngMetaTest {
    /** A minimal TIFF: IFD 0 (ImageWidth, optional Exif pointer), Exif IFD (ExposureTime 1/125), some "image" bytes. */
    private fun tiff(order: ByteOrder, withExif: Boolean): ByteArray {
        val b = ByteBuffer.allocate(256).order(order)
        b.put(if (order == ByteOrder.LITTLE_ENDIAN) "II".toByteArray() else "MM".toByteArray()); b.putShort(42); b.putInt(8)
        val n0 = if (withExif) 2 else 1
        b.position(8); b.putShort(n0.toShort())
        b.putShort(256); b.putShort(3); b.putInt(1); b.putShort(64); b.putShort(0)            // ImageWidth 64
        if (withExif) { b.putShort(DngMeta.EXIF_IFD.toShort()); b.putShort(4); b.putInt(1); b.putInt(100) }
        b.putInt(0)
        if (withExif) {
            b.position(100); b.putShort(1)
            b.putShort(33434.toShort()); b.putShort(5); b.putInt(1); b.putInt(120)            // ExposureTime -> 120
            b.putInt(0)
            b.position(120); b.putInt(1); b.putInt(125)
        }
        b.position(160); repeat(64) { b.put(it.toByte()) }                                     // image data
        return b.array()
    }

    @Test fun addsMeteringTags() {
        for (order in listOf(ByteOrder.LITTLE_ENDIAN, ByteOrder.BIG_ENDIAN)) for (withExif in listOf(true, false)) {
            val src = tiff(order, withExif)
            val (i0, ex) = DngMeta.meteringTags(order, baselineEv = 1.25f, biasEv = -0.67f, mode = 3, ev100 = 12.3f)
            val out = DngMeta.addTags(src, i0, ex)
            assertEquals(1.25, DngMeta.readNumber(out, DngMeta.BASELINE_EXPOSURE)!!, 1e-4)
            assertEquals(-0.67, DngMeta.readNumber(out, DngMeta.EXPOSURE_BIAS, exif = true)!!, 1e-4)
            assertEquals(3.0, DngMeta.readNumber(out, DngMeta.METERING_MODE, exif = true)!!, 0.0)
            assertEquals(7.3, DngMeta.readNumber(out, DngMeta.BRIGHTNESS_VALUE, exif = true)!!, 1e-4)
            // old tags and data still there
            assertEquals(64.0, DngMeta.readNumber(out, 256)!!, 0.0)
            if (withExif) assertEquals(1 / 125.0, DngMeta.readNumber(out, 33434, exif = true)!!, 1e-9)
            for (i in 0 until 64) assertEquals(i.toByte(), out[160 + i])
            // patching again replaces, not duplicates
            val again = DngMeta.addTags(out, listOf(DngMeta.sr(DngMeta.BASELINE_EXPOSURE, -0.5f, order)), emptyList())
            assertEquals(-0.5, DngMeta.readNumber(again, DngMeta.BASELINE_EXPOSURE)!!, 1e-4)
            assertEquals(3.0, DngMeta.readNumber(again, DngMeta.METERING_MODE, exif = true)!!, 0.0)
        }
    }

    /** BlackLevel / WhiteLevel of the stored data replace the sensor's (a GPU HDR merge stores black 4096, white 61440). */
    @Test fun replacesLevels() {
        for (order in listOf(ByteOrder.LITTLE_ENDIAN, ByteOrder.BIG_ENDIAN)) {
            val sensor = DngMeta.addTags(tiff(order, false), DngMeta.levelTags(order, FloatArray(4) { 64f }, 1023f), emptyList())
            assertEquals(1023.0, DngMeta.readNumber(sensor, DngMeta.WHITE_LEVEL)!!, 0.0)
            val merged = DngMeta.addTags(sensor, DngMeta.levelTags(order, FloatArray(4) { HdrBurst.B0 }, HdrBurst.B0 + HdrBurst.RANGE), emptyList())
            assertEquals(61440.0, DngMeta.readNumber(merged, DngMeta.WHITE_LEVEL)!!, 0.0)
            assertEquals(4096.0, DngMeta.readNumber(merged, DngMeta.BLACK_LEVEL)!!, 0.0)
            for (i in 0 until 64) assertEquals(i.toByte(), merged[160 + i])
        }
    }
}

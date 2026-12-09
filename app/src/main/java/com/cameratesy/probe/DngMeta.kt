package com.cameratesy.probe

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Adds tags to a finished DNG / TIFF (DngCreator can only set description, location, orientation and thumbnail):
 * the metering's BaselineExposure (DNG tag 50730, in IFD 0) and the EXIF ExposureBiasValue, MeteringMode and
 * BrightnessValue (in the Exif IFD). The two directories are rewritten at the end of the file with the new entries
 * merged in (sorted, replacing same-numbered ones); everything they point to stays where it was, so nothing else moves.
 */
object DngMeta {
    const val SHORT = 3; const val LONG = 4; const val SRATIONAL = 10; const val ASCII = 2
    const val BASELINE_EXPOSURE = 50730
    const val EXIF_IFD = 34665
    const val BRIGHTNESS_VALUE = 37379; const val EXPOSURE_BIAS = 37380; const val METERING_MODE = 37383

    class Tag(val id: Int, val type: Int, val count: Int, val data: ByteArray)

    private fun typeSize(t: Int) = when (t) { 1, 2, 6, 7 -> 1; 3, 8 -> 2; 4, 9, 11, 13 -> 4; 5, 10, 12 -> 8; else -> 1 }

    fun sr(id: Int, v: Float, o: ByteOrder): Tag {
        val den = 10000
        return Tag(id, SRATIONAL, 1, ByteBuffer.allocate(8).order(o).putInt(Math.round(v * den)).putInt(den).array())
    }
    fun short(id: Int, v: Int, o: ByteOrder) = Tag(id, SHORT, 1, ByteBuffer.allocate(2).order(o).putShort(v.toShort()).array())
    fun longs(id: Int, v: IntArray, o: ByteOrder) = Tag(id, LONG, v.size, ByteBuffer.allocate(4 * v.size).order(o).apply { v.forEach { putInt(it) } }.array())
    const val BLACK_LEVEL = 50714; const val WHITE_LEVEL = 50717

    /** BlackLevel (per CFA position, 2x2 repeat as DngCreator writes it) and WhiteLevel of the data actually stored:
     *  DngCreator stamps the sensor's static levels, wrong for a merged burst (GPU merge: black 4096, white 61440 -
     *  a blown, unusable DNG) and for a frame with a dynamic black level. */
    fun levelTags(order: ByteOrder, black: FloatArray, white: Float): List<Tag> =
        listOf(longs(BLACK_LEVEL, IntArray(4) { Math.round(black[it]) }, order), longs(WHITE_LEVEL, intArrayOf(Math.round(white)), order))

    private class Entry(val id: Int, val type: Int, val count: Int, val raw4: ByteArray, val newData: ByteArray?)

    private fun readIfd(b: ByteBuffer, off: Int): Pair<MutableList<Entry>, Int> {
        val n = b.getShort(off).toInt() and 0xFFFF
        val out = ArrayList<Entry>(n)
        for (i in 0 until n) {
            val e = off + 2 + i * 12
            val raw = ByteArray(4); for (k in 0 until 4) raw[k] = b.get(e + 8 + k)
            out += Entry(b.getShort(e).toInt() and 0xFFFF, b.getShort(e + 2).toInt() and 0xFFFF, b.getInt(e + 4), raw, null)
        }
        return out to b.getInt(off + 2 + n * 12)
    }

    /** [dng] with [ifd0] tags added to IFD 0 and [exif] tags to the Exif IFD (created if there is none). */
    fun addTags(dng: ByteArray, ifd0: List<Tag>, exif: List<Tag>): ByteArray {
        val order = when { dng[0] == 'I'.code.toByte() && dng[1] == 'I'.code.toByte() -> ByteOrder.LITTLE_ENDIAN
            dng[0] == 'M'.code.toByte() && dng[1] == 'M'.code.toByte() -> ByteOrder.BIG_ENDIAN; else -> error("not a TIFF") }
        val b = ByteBuffer.wrap(dng).order(order)
        require(b.getShort(2).toInt() == 42) { "not a classic TIFF" }
        val ifd0Off = b.getInt(4)
        val (e0, next0) = readIfd(b, ifd0Off)
        val out = java.io.ByteArrayOutputStream(dng.size + 4096)
        out.write(dng)
        fun align() { while (out.size() % 4 != 0) out.write(0) }

        fun merged(old: List<Entry>, add: List<Tag>): MutableList<Entry> {
            val m = old.filter { o -> add.none { it.id == o.id } }.toMutableList()
            add.forEach { t -> m += Entry(t.id, t.type, t.count, ByteArray(4), t.data) }
            m.sortBy { it.id }
            return m
        }
        /** Write an IFD at the end (values over 4 bytes appended first); returns its offset. [patch] fills entries. */
        fun writeIfd(es: List<Entry>, next: Int, override: Map<Int, Int> = emptyMap()): Int {
            val valueOff = HashMap<Int, Int>()
            for (e in es) {
                val d = e.newData ?: continue
                if (d.size > 4) { align(); valueOff[e.id] = out.size(); out.write(d) }
            }
            align()
            val at = out.size()
            val bb = ByteBuffer.allocate(2 + es.size * 12 + 4).order(order)
            bb.putShort(es.size.toShort())
            for (e in es) {
                bb.putShort(e.id.toShort()); bb.putShort(e.type.toShort()); bb.putInt(e.count)
                val ov = override[e.id]
                when {
                    ov != null -> bb.putInt(ov)
                    e.newData == null -> bb.put(e.raw4)
                    e.newData.size > 4 -> bb.putInt(valueOff[e.id]!!)
                    else -> { val v = ByteArray(4); e.newData.copyInto(v); bb.put(v) }
                }
            }
            bb.putInt(next)
            out.write(bb.array())
            return at
        }

        val exifEntry = e0.firstOrNull { it.id == EXIF_IFD }
        var exifAt: Int? = null
        if (exif.isNotEmpty()) {
            val oldExif = exifEntry?.let { ByteBuffer.wrap(it.raw4).order(order).getInt(0) }?.let { readIfd(b, it) }
            exifAt = writeIfd(merged(oldExif?.first ?: emptyList(), exif), oldExif?.second ?: 0)
        }
        val add0 = ifd0.toMutableList()
        if (exifAt != null && exifEntry == null) add0 += Tag(EXIF_IFD, LONG, 1, ByteBuffer.allocate(4).order(order).putInt(exifAt).array())
        val m0 = merged(e0, add0)
        val newIfd0 = writeIfd(m0, next0, if (exifAt != null) mapOf(EXIF_IFD to exifAt) else emptyMap())
        val res = out.toByteArray()
        ByteBuffer.wrap(res).order(order).putInt(4, newIfd0)
        return res
    }

    /** Read a tag's SRATIONAL / SHORT / LONG value back (tests, log). [exif]: look in the Exif IFD. */
    fun readNumber(dng: ByteArray, id: Int, exif: Boolean = false): Double? {
        val order = if (dng[0] == 'I'.code.toByte()) ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN
        val b = ByteBuffer.wrap(dng).order(order)
        var (es, _) = readIfd(b, b.getInt(4))
        if (exif) {
            val p = es.firstOrNull { it.id == EXIF_IFD } ?: return null
            es = readIfd(b, ByteBuffer.wrap(p.raw4).order(order).getInt(0)).first
        }
        val e = es.firstOrNull { it.id == id } ?: return null
        val r = ByteBuffer.wrap(e.raw4).order(order)
        return when (e.type) {
            // the first value; when count x size is over 4 bytes the entry holds an offset to the values
            SHORT -> (if (e.count * 2 > 4) b.getShort(r.getInt(0)) else r.getShort(0)).toInt().and(0xFFFF).toDouble()
            LONG -> (if (e.count * 4 > 4) b.getInt(r.getInt(0)) else r.getInt(0)).toDouble()
            SRATIONAL -> { val o = r.getInt(0); b.getInt(o).toDouble() / b.getInt(o + 4) }
            5 -> { val o = r.getInt(0); (b.getInt(o).toLong() and 0xFFFFFFFFL).toDouble() / (b.getInt(o + 4).toLong() and 0xFFFFFFFFL) }
            else -> null
        }
    }

    /** The metering tags for one shot (design doc table). [mode] EXIF code 1 / 2 / 3 / 5 / 255. */
    fun meteringTags(order: ByteOrder, baselineEv: Float, biasEv: Float, mode: Int, ev100: Float): Pair<List<Tag>, List<Tag>> =
        listOf(sr(BASELINE_EXPOSURE, baselineEv, order)) to
            listOf(sr(EXPOSURE_BIAS, biasEv, order), short(METERING_MODE, mode, order), sr(BRIGHTNESS_VALUE, ev100 - 5f, order))
}

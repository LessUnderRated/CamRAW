package com.cameratesy.probe

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecInfo.CodecCapabilities
import android.media.MediaCodecInfo.CodecProfileLevel
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.FileDescriptor
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * 10-BIT HEIC: HEVC Main 10 stills in an HEIF file, from the editor's half-float final render.
 *
 * The same scheme as AndroidX HeifWriter (androidx.heifwriter EncoderBase / HeifEncoder / WriterBase, Apache-2.0),
 * re-written here for 10-bit buffer input, which HeifWriter's public Builder doesn't expose: P010 frames
 * (CodecCapabilities.COLOR_FormatYUVP010) into either the platform HEIC image encoder (MIMETYPE_IMAGE_ANDROID_HEIC,
 * which tiles internally) or an HEVC video encoder fed 512 x 512 tiles, one intra frame each; MediaMuxer
 * (MUXER_OUTPUT_HEIF) then writes the tiles as one grid image. Both need an encoder that lists P010 input and the
 * Main 10 profile - checked first, so an unsupported phone gets a clear message, not a broken file.
 *
 * Two encodings:
 *  - HLG: BT.2100 HLG, BT.2020 primaries, limited range. HDR = linear(SDR picture) x the gain map's ratio (the same
 *    HDR the Ultra HDR save carries), SDR white placed at 203 cd/m2 = HLG 75 % (ITU-R BT.2408) of a 1000 cd/m2
 *    display, through BT.2100's inverse OOTF (system gamma 1.2) and the HLG OETF.
 *  - SDR: the finished sRGB picture, as BT.2020-matrix Y'CbCr, limited range: what Android's 10-bit converter falls
 *    back to (ColorConverter::getMatrix: P010 with unspecified aspects -> BT2020_LTD_10BIT), so the picture decodes the
 *    same whether or not the colour tags reach it. Full-range BT.601 (v0.91) came out with stretched contrast and reds
 *    ~1.2x too saturated: the tags didn't reach the converter. 4x finer steps than JPEG.
 *
 * Android shows HLG wrong: its HEIF decoder (frameworks/av HeifDecoderImpl -> Skia SkHeifCodec) hands Skia only an
 * ICC profile for colour, never the nclx HLG / BT.2020 tag, and MediaMuxer writes no ICC into HEIF (MPEG4Writer's
 * 'colr' is nclx-only) - so HLG code values are drawn as sRGB: flat, lifted shadows. HLG stays as an experiment.
 */
object Heif10 {
    enum class Tf { HLG, SDR }

    const val TILE = 512

    class Codec(val name: String, val mime: String, val hw: Boolean, val cq: Boolean = false)

    /** The encoder to use for [w] x [h], or null with the reason in [why]. */
    fun pick(w: Int, h: Int, why: StringBuilder? = null): Codec? {
        val list = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { it.isEncoder }
        var best: Codec? = null
        for (mime in listOf(MediaFormat.MIMETYPE_IMAGE_ANDROID_HEIC, MediaFormat.MIMETYPE_VIDEO_HEVC)) {
            for (info in list) {
                val caps = try { info.getCapabilitiesForType(mime) } catch (_: Exception) { continue }
                val p010 = caps.colorFormats.contains(CodecCapabilities.COLOR_FormatYUVP010)
                val main10 = caps.profileLevels.any { it.profile == CodecProfileLevel.HEVCProfileMain10 }
                val size = if (mime == MediaFormat.MIMETYPE_IMAGE_ANDROID_HEIC) caps.videoCapabilities.isSizeSupported(w, h)
                    else caps.videoCapabilities.isSizeSupported(TILE, TILE)
                why?.append("${info.name} ($mime): P010 $p010, Main10 $main10, size $size, CQ ${caps.encoderCapabilities.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CQ)}\n")
                if (!p010 || !main10 || !size) continue
                val cq = caps.encoderCapabilities.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CQ)
                val c = Codec(info.name, mime, info.isHardwareAccelerated, cq)
                // constant quality first (as HeifWriter's encoder pick), then hardware
                if (best == null || (c.cq && !best.cq) || (c.cq == best.cq && c.hw && !best.hw)) best = c
            }
            if (best != null) return best
        }
        return null
    }

    /**
     * Converts the editor's half-float strips into P010 (Y plane, then interleaved CbCr; 16-bit little-endian words,
     * value in the top 10 bits) in [dst] (w * h * 3 bytes, w and h even).
     */
    class P010(val w: Int, val h: Int, val tf: Tf) {
        val buf: ByteBuffer = NativeMem.alloc(w * h * 3, "p010").order(ByteOrder.LITTLE_ENDIAN)
        fun release() = NativeMem.free(buf)
        private val cOff = w * h * 2
        private val lut = FloatArray(4097) { srgbToLinear(it / 4096f) }

        /** [rows] rows starting at [y0] (even) of RGBA floats ([data]: srcW floats per row x 4); rows past h ignored. */
        fun put(y0: Int, rows: Int, srcW: Int, data: FloatBuffer) {
            val yv = FloatArray(4); val cb = FloatArray(4); val cr = FloatArray(4)
            var y = 0
            while (y + 1 < rows && y0 + y + 1 < h) {
                for (x in 0 until w step 2) {
                    var k = 0
                    for (dy in 0..1) for (dx in 0..1) {
                        val i = ((y + dy) * srcW + x + dx) * 4
                        encode(data.get(i), data.get(i + 1), data.get(i + 2), data.get(i + 3), k, yv, cb, cr)
                        buf.putShort(((y0 + y + dy) * w + x + dx) * 2, (yv[k].roundToInt().coerceIn(0, 1023) shl 6).toShort())
                        k++
                    }
                    val ci = cOff + ((y0 + y) / 2 * (w / 2) + x / 2) * 4
                    buf.putShort(ci, (((cb[0] + cb[1] + cb[2] + cb[3]) * 0.25f).roundToInt().coerceIn(0, 1023) shl 6).toShort())
                    buf.putShort(ci + 2, (((cr[0] + cr[1] + cr[2] + cr[3]) * 0.25f).roundToInt().coerceIn(0, 1023) shl 6).toShort())
                }
                y += 2
            }
        }

        private fun lin(v: Float): Float { val f = v.coerceIn(0f, 1f) * 4096f; val i = f.toInt().coerceAtMost(4095); val t = f - i; return lut[i] + (lut[i + 1] - lut[i]) * t }

        /** One pixel: sRGB-encoded SDR picture (r, g, b) and HDR / SDR ratio [gain] -> code values Y, Cb, Cr (0..1023). */
        private fun encode(r: Float, g: Float, b: Float, gain: Float, k: Int, yv: FloatArray, cb: FloatArray, cr: FloatArray) {
            if (tf == Tf.SDR) {
                val rr = r.coerceIn(0f, 1f); val gg = g.coerceIn(0f, 1f); val bb = b.coerceIn(0f, 1f)
                val yy = 0.2627f * rr + 0.6780f * gg + 0.0593f * bb
                yv[k] = 876f * yy + 64f; cb[k] = 896f * (bb - yy) / 1.8814f + 512f; cr[k] = 896f * (rr - yy) / 1.4746f + 512f
                return
            }
            // HDR linear in BT.709 primaries, SDR white = 1
            val gn = max(1f, gain)
            val lr = lin(r) * gn; val lg = lin(g) * gn; val lb = lin(b) * gn
            // to BT.2020 primaries (ITU-R BT.2087), then display light relative to 1000 cd/m2 (SDR white 203 cd/m2)
            val s = 0.203f
            val dr = max(0f, (0.6274f * lr + 0.3293f * lg + 0.0433f * lb) * s)
            val dg = max(0f, (0.0691f * lr + 0.9195f * lg + 0.0114f * lb) * s)
            val db = max(0f, (0.0164f * lr + 0.0880f * lg + 0.8956f * lb) * s)
            // BT.2100 inverse OOTF (gamma 1.2): scene = display * Yd^((1 - gamma) / gamma)
            val yd = 0.2627f * dr + 0.6780f * dg + 0.0593f * db
            val m = if (yd > 1e-6f) yd.pow(-1f / 6f) else 0f
            val er = oetf(dr * m); val eg = oetf(dg * m); val eb = oetf(db * m)
            val yy = 0.2627f * er + 0.6780f * eg + 0.0593f * eb
            // limited range (BT.2100 narrow): Y 64..940, C 64..960
            yv[k] = 876f * yy + 64f; cb[k] = 896f * (eb - yy) / 1.8814f + 512f; cr[k] = 896f * (er - yy) / 1.4746f + 512f
        }
    }

    private fun srgbToLinear(c: Float): Float = if (c <= 0.04045f) c / 12.92f else ((c + 0.055f) / 1.055f).pow(2.4f)

    /** BT.2100 HLG OETF, scene light 0..1 -> signal 0..1 */
    fun oetf(e: Float): Float {
        val a = 0.17883277f; val b = 0.28466892f; val c = 0.55991073f
        val v = e.coerceIn(0f, 1f)
        return if (v <= 1f / 12f) sqrt(3f * v) else a * ln(12f * v - b) + c
    }

    /**
     * Encode [src] (P010, [w] x [h]) with [codec] into an HEIF at [fd] (seekable, read-write). Blocks; returns a
     * one-line note for the log (tiles, codec).
     */
    fun write(fd: FileDescriptor, src: P010, codec: Codec, quality: Int = 95): String {
        val w = src.w; val h = src.h
        val heic = codec.mime == MediaFormat.MIMETYPE_IMAGE_ANDROID_HEIC
        val tw = if (heic) w else TILE; val th = if (heic) h else TILE
        val cols = (w + tw - 1) / tw; val rowsN = (h + th - 1) / th; val nTiles = cols * rowsN
        val grid = !heic && nTiles > 1
        val enc = MediaCodec.createByCodecName(codec.name)
        val caps = enc.codecInfo.getCapabilitiesForType(codec.mime)
        var rateNote = ""
        val fmt = MediaFormat.createVideoFormat(codec.mime, tw, th).apply {
            if (grid) {
                setInteger(MediaFormat.KEY_TILE_WIDTH, tw); setInteger(MediaFormat.KEY_TILE_HEIGHT, th)
                setInteger(MediaFormat.KEY_GRID_COLUMNS, cols); setInteger(MediaFormat.KEY_GRID_ROWS, rowsN)
            }
            setInteger(MediaFormat.KEY_COLOR_FORMAT, CodecCapabilities.COLOR_FormatYUVP010)
            setInteger(MediaFormat.KEY_PROFILE, CodecProfileLevel.HEVCProfileMain10)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 0)
            setInteger(MediaFormat.KEY_FRAME_RATE, nTiles)
            setInteger(MediaFormat.KEY_OPERATING_RATE, if (nTiles > 1) 120 else 30)
            if (src.tf == Tf.HLG) {
                setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT2020)
                setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
                setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_HLG)
            } else {
                // the matrix and range written (see Tf.SDR); the primaries are sRGB's - Android draws HEIF as sRGB (no ICC)
                setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT2020)
                setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
                setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
            }
            val ec = caps.encoderCapabilities
            if (ec.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CQ)) {
                val q = ec.qualityRange
                setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CQ)
                val qv = (q.lower + (q.upper - q.lower) * quality / 100.0).toInt()
                setInteger(MediaFormat.KEY_QUALITY, qv); rateNote = "constant quality $qv of ${q.lower}..${q.upper}"
            } else {
                setInteger(MediaFormat.KEY_BITRATE_MODE, if (ec.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR))
                    MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR else MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
                // HeifWriter's budget (w h 1.5 8 bits x max compression 0.25 x quality); the frame rate is the tile count,
                // so this is the bits of the whole picture
                val br = caps.videoCapabilities.bitrateRange.clamp((w.toLong() * h * 1.5 * 8 * 0.25 * quality / 100.0).toInt())
                setInteger(MediaFormat.KEY_BIT_RATE, br); rateNote = "bitrate ${br / 1000} kbit"
            }
        }
        val mux = MediaMuxer(fd, MediaMuxer.OutputFormat.MUXER_OUTPUT_HEIF)
        var track = -1; var muxing = false; var written = 0
        try {
            enc.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            enc.start()
            val info = MediaCodec.BufferInfo()
            var tile = 0; var eosIn = false; var done = false
            val t0 = System.currentTimeMillis()
            while (!done) {
                check(System.currentTimeMillis() - t0 < 120_000) { "encoder timed out ($written of $nTiles tiles)" }
                if (!eosIn) {
                    val ix = enc.dequeueInputBuffer(5_000)
                    if (ix >= 0) {
                        val pts = 132L + tile.toLong() * 1_000_000L / nTiles
                        if (tile < nTiles) {
                            val img = enc.getInputImage(ix) ?: error("no input image (the encoder takes no flexible P010 input)")
                            fillTile(img, src, (tile % cols) * tw, (tile / cols) * th, tw, th)
                            enc.queueInputBuffer(ix, 0, enc.getInputBuffer(ix)!!.capacity(), pts, 0)
                            tile++
                        } else {
                            enc.queueInputBuffer(ix, 0, 0, pts, MediaCodec.BUFFER_FLAG_END_OF_STREAM); eosIn = true
                        }
                    }
                }
                val ox = enc.dequeueOutputBuffer(info, 5_000)
                if (ox == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val of = enc.outputFormat
                    // as HeifEncoder's callback: label the track as an HEIC image of the full size, with the grid
                    if (of.getString(MediaFormat.KEY_MIME) != MediaFormat.MIMETYPE_IMAGE_ANDROID_HEIC) {
                        of.setString(MediaFormat.KEY_MIME, MediaFormat.MIMETYPE_IMAGE_ANDROID_HEIC)
                        of.setInteger(MediaFormat.KEY_WIDTH, w); of.setInteger(MediaFormat.KEY_HEIGHT, h)
                        if (grid) {
                            of.setInteger(MediaFormat.KEY_TILE_WIDTH, tw); of.setInteger(MediaFormat.KEY_TILE_HEIGHT, th)
                            of.setInteger(MediaFormat.KEY_GRID_ROWS, rowsN); of.setInteger(MediaFormat.KEY_GRID_COLUMNS, cols)
                        }
                    }
                    of.setInteger(MediaFormat.KEY_IS_DEFAULT, 1)
                    track = mux.addTrack(of); mux.start(); muxing = true
                } else if (ox >= 0) {
                    val ob = enc.getOutputBuffer(ox)!!
                    if (info.size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                        check(muxing) { "output before format" }
                        ob.position(info.offset); ob.limit(info.offset + info.size)
                        val bi = MediaCodec.BufferInfo().apply { set(ob.position(), ob.remaining(), 0, 0) }
                        // one sample per tile (HeifWriter writes them all at time 0)
                        if (written < nTiles) mux.writeSampleData(track, ob, bi)
                        written++
                    }
                    enc.releaseOutputBuffer(ox, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0 || written >= nTiles) done = true
                }
            }
            check(written >= nTiles) { "encoder gave $written of $nTiles tiles" }
            return "${codec.name} (${if (heic) "HEIC image encoder" else "HEVC $cols x $rowsN tiles"}, ${rateNote}), ${src.tf}"
        } finally {
            try { enc.stop() } catch (_: Exception) {}
            enc.release()
            try { if (muxing) mux.stop() } finally { mux.release() }
        }
    }

    /** One tile of [src] into the encoder's input image (P010 planes, any strides); edge pixels repeat past the picture. */
    private fun fillTile(img: android.media.Image, src: P010, left: Int, top: Int, tw: Int, th: Int) {
        val w = src.w; val h = src.h; val s = src.buf
        val py = img.planes[0]; val yb = py.buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        val yRs = py.rowStride; val yPs = py.pixelStride
        val cw = min(tw, w - left)                     // columns inside the picture
        for (j in 0 until th) {
            val sy = min(top + j, h - 1)
            val srow = sy * w * 2
            if (yPs == 2 && cw > 0) {
                val sl = s.duplicate(); sl.position(srow + left * 2); sl.limit(srow + (left + cw) * 2)
                yb.position(j * yRs); yb.put(sl)
                if (cw < tw) { val last = s.getShort(srow + (w - 1) * 2); for (i in cw until tw) yb.putShort(j * yRs + i * 2, last) }
            } else for (i in 0 until tw) {
                val sx = min(left + i, w - 1)
                yb.putShort(j * yRs + i * yPs, s.getShort(srow + sx * 2))
            }
        }
        val pu = img.planes[1]; val pv = img.planes[2]
        val ub = pu.buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN); val vb = pv.buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        val cOff = w * h * 2; val cwSrc = w / 2; val chSrc = h / 2
        for (j in 0 until th / 2) {
            val sy = min(top / 2 + j, chSrc - 1)
            for (i in 0 until tw / 2) {
                val sx = min(left / 2 + i, cwSrc - 1)
                val si = cOff + (sy * cwSrc + sx) * 4
                ub.putShort(j * pu.rowStride + i * pu.pixelStride, s.getShort(si))
                vb.putShort(j * pv.rowStride + i * pv.pixelStride, s.getShort(si + 2))
            }
        }
    }
}

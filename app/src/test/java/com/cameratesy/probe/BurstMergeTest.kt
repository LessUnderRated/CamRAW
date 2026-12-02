package com.cameratesy.probe

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Random
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.roundToInt

/**
 * Synthetic handheld burst: one photo, random shake per frame, Gaussian sensor noise, and a bright square that
 * moves between frames. Checks that merging cuts noise and leaves no ghost copies of the moving square.
 * Set -Dburst.photo=<raw: int32 w, int32 h, then RGB bytes> to use a real photo (default: generated texture), -Dburst.out=<dir> to dump images.
 */
class BurstMergeTest {
    class Img(val width: Int, val height: Int, val px: IntArray) { fun getRGB(x: Int, y: Int) = px[y * width + x] }

    private fun readRaw(f: File): Img {
        val b = f.readBytes(); val bb = java.nio.ByteBuffer.wrap(b).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        val w = bb.int; val h = bb.int
        return Img(w, h, IntArray(w * h) { val o = 8 + it * 3; ((b[o].toInt() and 255) shl 16) or ((b[o + 1].toInt() and 255) shl 8) or (b[o + 2].toInt() and 255) })
    }
    private fun savePpm(a: IntArray, w: Int, h: Int, f: File) {
        val out = ByteArray(w * h * 3); for (k in 0 until w * h) { out[k * 3] = (a[k] shr 16).toByte(); out[k * 3 + 1] = (a[k] shr 8).toByte(); out[k * 3 + 2] = a[k].toByte() }
        f.outputStream().use { it.write("P6\n$w $h\n255\n".toByteArray()); it.write(out) }
    }
    private fun yuvOf(img: Img, sx: Int, sy: Int, noise: Float, rnd: Random, sq: Pair<Int, Int>?, dark: Float): BurstMerge.Frame {
        val w = img.width - 160; val h = img.height - 160
        val y = ByteArray(w * h); val u = ByteArray(w / 2 * h / 2); val v = ByteArray(w / 2 * h / 2)
        val us = FloatArray(w / 2 * h / 2); val vs = FloatArray(w / 2 * h / 2)
        for (j in 0 until h) for (i in 0 until w) {
            var rgb = img.getRGB(i + 80 + sx, j + 80 + sy)
            if (sq != null && i in sq.first until sq.first + 120 && j in sq.second until sq.second + 120) rgb = 0xFFF0E040.toInt()
            var r = (rgb shr 16 and 255) * dark; var g = (rgb shr 8 and 255) * dark; var b = (rgb and 255) * dark
            val Y = 0.299f * r + 0.587f * g + 0.114f * b + rnd.nextGaussian().toFloat() * noise
            y[j * w + i] = Y.roundToInt().coerceIn(0, 255).toByte()
            val ci = (j / 2) * (w / 2) + i / 2
            us[ci] += (-0.168736f * r - 0.331264f * g + 0.5f * b) / 4; vs[ci] += (0.5f * r - 0.418688f * g - 0.081312f * b) / 4
        }
        for (k in us.indices) { u[k] = (us[k] + 128 + rnd.nextGaussian().toFloat() * noise * 0.5f).roundToInt().coerceIn(0, 255).toByte()
                                v[k] = (vs[k] + 128 + rnd.nextGaussian().toFloat() * noise * 0.5f).roundToInt().coerceIn(0, 255).toByte() }
        return BurstMerge.Frame(w, h, y, u, v)
    }

    private fun psnrY(a: IntArray, clean: BurstMerge.Frame, mask: (Int, Int) -> Boolean): Double {
        var se = 0.0; var n = 0
        for (j in 0 until clean.h) for (i in 0 until clean.w) {
            if (!mask(i, j)) continue
            val p = a[j * clean.w + i]
            val Y = 0.299 * (p shr 16 and 255) + 0.587 * (p shr 8 and 255) + 0.114 * (p and 255)
            val d = Y - (clean.y[j * clean.w + i].toInt() and 255); se += d * d; n++
        }
        return 10 * log10(255.0 * 255.0 / (se / n))
    }

    private fun yToArgb(f: BurstMerge.Frame) = IntArray(f.w * f.h) { val v = f.y[it].toInt() and 255; (255 shl 24) or (v shl 16) or (v shl 8) or v }

    @Test fun mergeReducesNoiseWithoutGhosts() {
        val src = System.getProperty("burst.photo")?.takeIf { it.isNotEmpty() }?.let { readRaw(File(it)) } ?: run {
            val w = 1600; val h = 1200
            Img(w, h, IntArray(w * h) { val i = it % w; val j = it / w
                val v = (128 + 60 * sin(i / 23.0) * cos(j / 31.0) + 30 * sin((i + j) / 7.0)).toInt()
                (v shl 16) or ((v * 0.8).toInt() shl 8) or (255 - v) })
        }
        val rnd = Random(7)
        val n = 6
        val shake = List(n) { if (it == 0) 0 to 0 else (rnd.nextInt(61) - 30) to (rnd.nextInt(61) - 30) }
        // moving square: frame k at a different place (in reference coordinates)
        val sqPos = List(n) { 300 + it * 150 to 400 }
        val frames = List(n) { k ->
            val (sx, sy) = shake[k]
            // square position is in scene coords -> shift into frame coords so it truly moves in the scene
            yuvOf(src, sx, sy, 9f, rnd, sqPos[k].first - sx to sqPos[k].second - sy, 1f)
        }
        val clean = yuvOf(src, 0, 0, 0f, Random(1), sqPos[0], 1f)

        val bm = BurstMerge()
        val res = bm.merge(frames, gain = 1f)
        // pick the merge's reference to compare against (it may choose any of the first 3 frames)
        println("ref=${res.ref} shifts(global)=${res.shift} truth=${shake} merge=${res.ms} ms  size ${res.w}x${res.h}")
        val r = res.ref
        val cleanR = yuvOf(src, shake[r].first, shake[r].second, 0f, Random(1), sqPos[r].first - shake[r].first to sqPos[r].second - shake[r].second, 1f)
        val inSquares = { i: Int, j: Int -> sqPos.any { (x, y) -> i in (x - shake[r].first - 20) until (x - shake[r].first + 140) && j in (y - shake[r].second - 20) until (y - shake[r].second + 140) } }
        val single = psnrY(yToArgb(frames[r]), cleanR, { i, j -> !inSquares(i, j) && i in 40 until cleanR.w - 40 && j in 40 until cleanR.h - 40 })
        val merged = psnrY(res.argb, cleanR, { i, j -> !inSquares(i, j) && i in 40 until cleanR.w - 40 && j in 40 until cleanR.h - 40 })
        // ghosts: where other frames had the square, the merged image must match the clean background
        val ghostMask = { i: Int, j: Int -> sqPos.withIndex().any { (k, p) -> k != r && i in (p.first - shake[r].first + 10) until (p.first - shake[r].first + 110) && j in (p.second - shake[r].second + 10) until (p.second - shake[r].second + 110) } &&
            !(i in (sqPos[r].first - shake[r].first - 10) until (sqPos[r].first - shake[r].first + 130) && j in (sqPos[r].second - shake[r].second - 10) until (sqPos[r].second - shake[r].second + 130)) }
        val ghost = psnrY(res.argb, cleanR, ghostMask)
        val ghostSingle = psnrY(yToArgb(frames[r]), cleanR, ghostMask)
        println(String.format("PSNR static: single %.2f dB -> merged %.2f dB (+%.2f) | moving-object regions: single %.2f, merged %.2f", single, merged, merged - single, ghostSingle, ghost))
        System.getProperty("burst.out")?.takeIf { it.isNotEmpty() }?.let { dir ->
            fun save(a: IntArray, w: Int, h: Int, name: String) = savePpm(a, w, h, File(dir, name.replace(".png", ".ppm")))
            save(yToArgb(frames[r]), res.w, res.h, "burst_single.png"); save(res.argb, res.w, res.h, "burst_merged.png")
            // under-exposed burst + gain (HDR+ style)
            val dark = List(n) { k -> yuvOf(src, shake[k].first, shake[k].second, 9f, Random(100L + k), sqPos[k].first - shake[k].first to sqPos[k].second - shake[k].second, 0.5f) }
            save(bm.merge(dark, gain = 2f).argb, res.w, res.h, "burst_dark_merged_gain2.png")
            save(yToArgb(dark[0]), res.w, res.h, "burst_dark_single.png")
        }
        bm.close()
        assertTrue("merge should cut noise by >= 3 dB (got ${merged - single})", merged - single >= 3.0)
        assertTrue("moving object must not ghost (merged $ghost vs single $ghostSingle)", ghost >= ghostSingle - 1.0)
    }
}

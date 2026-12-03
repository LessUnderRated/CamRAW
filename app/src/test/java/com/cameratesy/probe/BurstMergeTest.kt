package com.cameratesy.probe

import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.pow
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

    /**
     * Lamp-lit red fabric: the base frames clip it to pink-white (as the phone ISP does), two frames 2 EV shorter hold
     * the real red. The bracketed merge must give red back there and leave the rest as the plain merge gives it.
     */
    @Test fun bracketRecoversClippedColour() {
        val w = 640; val h = 480
        fun enc(l: Float): Int { val v = l.coerceIn(0f, 1f); return (255f * (if (v <= 0.0031308f) v * 12.92f else 1.055f * v.toDouble().pow(1 / 2.4).toFloat() - 0.055f) + 0.5f).toInt() }
        // scene in linear light at the BASE exposure: grey ramp + a red patch 3x over white
        fun scene(i: Int, j: Int): FloatArray =
            if (i in 240 until 400 && j in 160 until 320) floatArrayOf(3.0f, 0.28f, 0.2f) else { val v = 0.05f + 0.4f * i / w; floatArrayOf(v, v * 0.95f, v * 0.9f) }
        fun frame(expo: Float, sx: Int, sy: Int, rnd: Random): BurstMerge.Frame {
            val rgb = IntArray(w * h)
            for (j in 0 until h) for (i in 0 until w) {
                val c = scene((i + sx).coerceIn(0, w - 1), (j + sy).coerceIn(0, h - 1)).map { it * expo }
                // ISP-like clip: a clipped channel drags the others towards white (pink-white fabric in the preview)
                val over = ((c.maxOrNull()!! - 1f) / 0.5f).coerceIn(0f, 1f)
                val cc = c.map { (it + over * (1f - it)).coerceIn(0f, 1f) }
                fun q(v: Float) = (enc(v) + rnd.nextGaussian() * 2.0).toInt().coerceIn(0, 255)
                rgb[j * w + i] = (q(cc[0]) shl 16) or (q(cc[1]) shl 8) or q(cc[2])
            }
            val y = ByteArray(w * h); val u = ByteArray(w * h / 4); val v = ByteArray(w * h / 4)
            for (k in 0 until w * h) { val c = rgb[k]; y[k] = (0.299 * ((c shr 16) and 255) + 0.587 * ((c shr 8) and 255) + 0.114 * (c and 255)).toInt().coerceIn(0, 255).toByte() }
            for (j in 0 until h / 2) for (i in 0 until w / 2) {
                var su = 0.0; var sv = 0.0
                for (d in 0 until 4) { val c = rgb[(j * 2 + d / 2) * w + i * 2 + d % 2]; val r = (c shr 16) and 255; val g = (c shr 8) and 255; val b = c and 255
                    val yy = 0.299 * r + 0.587 * g + 0.114 * b; su += 128 + 0.564 * (b - yy); sv += 128 + 0.713 * (r - yy) }
                u[j * (w / 2) + i] = (su / 4).toInt().coerceIn(0, 255).toByte(); v[j * (w / 2) + i] = (sv / 4).toInt().coerceIn(0, 255).toByte()
            }
            return BurstMerge.Frame(w, h, y, u, v)
        }
        val rnd = Random(3)
        val base = List(4) { frame(1f, it * 3, -it * 2, rnd) }
        val short = List(2) { frame(0.25f, 5 + it, 4, rnd) }
        BurstMerge().let { bm ->
            val plain = bm.merge(base, gain = 1.0001f)
            val br = bm.merge(base, gain = 1.0001f, short = short, shortRatio = 4f)
            bm.close()
            fun at(a: IntArray, i: Int, j: Int) = a[(j - br.shift[br.ref].second) * w + i].let { intArrayOf((it shr 16) and 255, (it shr 8) and 255, it and 255) }
            val pc = at(plain.argb, 320, 240); val bc = at(br.argb, 320, 240)
            val pg = at(plain.argb, 100, 400); val bg = at(br.argb, 100, 400)
            println("red patch: plain ${pc.toList()} bracketed ${bc.toList()} | grey: plain ${pg.toList()} bracketed ${bg.toList()}")
            assertTrue("plain merge is pink-white there (test premise)", pc[1] > 150)
            assertTrue("bracketed red must be saturated: ${bc.toList()}", bc[0] > 180 && bc[1] < 0.45 * bc[0] && bc[2] < 0.45 * bc[0])
            assertTrue("grey must stay neutral", kotlin.math.abs(bg[0] - bg[2]) < 25)
        }
    }
}

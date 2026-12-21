package com.cameratesy.probe

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.opengl.GLES30.*
import android.opengl.GLUtils
import kotlin.math.floor
import kotlin.math.min

/**
 * Fujifilm film simulations as 3D LUTs (1024x32 strips, sRGB -> sRGB), built by tools/filmsim/build_luts.py from
 * abpy/FujifilmCameraProfiles (CC BY-NC-SA 4.0, derived from Adobe's camera-matching profiles).
 *  - assets/filmsim/<id>.png      relative to Provia: for phone JPEGs, which are already a "standard" rendering.
 *  - assets/filmsim/abs/<id>.png  absolute (tone curve + colour), for the linear RAW develop - the input the LUTs were made for.
 * Acros is fitted to Fujifilm sample JPEGs (no LUT exists in that set). Index 0 = none.
 */
object FilmSim {
    val ids = listOf("", "provia", "velvia", "astia", "chrome", "classicneg", "nostalgic", "neghi", "negstd", "eterna", "bleach", "reala", "acros")
    val names = listOf("NONE", "PROVIA", "VELVIA", "ASTIA", "CLASSIC CHROME", "CLASSIC NEG", "NOSTALGIC NEG", "PRO NEG HI", "PRO NEG STD", "ETERNA", "BLEACH BYPASS", "REALA ACE", "ACROS")
    val short = listOf("—", "PROVIA", "VELVIA", "ASTIA", "CHROME", "C.NEG", "N.NEG", "NEG HI", "NEG STD", "ETERNA", "BLEACH", "REALA", "ACROS")
    const val PROVIA = 1
    fun index(id: String) = ids.indexOf(id).coerceAtLeast(0)
    private fun path(i: Int, abs: Boolean) = if (abs) "filmsim/abs/${ids[i]}.png" else "filmsim/${ids[i]}.png"

    /** Per-GL-context LUT texture cache; call only on that context's thread. */
    class Cache(private val ctx: Context) {
        private val tex = HashMap<Int, Int>()
        fun texture(i: Int, abs: Boolean = false): Int {
            if (i <= 0 || i >= ids.size) return 0
            return tex.getOrPut(if (abs) i + 1000 else i) {
                val bmp = ctx.assets.open(path(i, abs)).use { BitmapFactory.decodeStream(it) }
                val t = IntArray(1); glGenTextures(1, t, 0); glBindTexture(GL_TEXTURE_2D, t[0])
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR); glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR)
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE); glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE)
                GLUtils.texImage2D(GL_TEXTURE_2D, 0, bmp, 0); bmp.recycle()
                t[0]
            }
        }
    }

    /** The LUT on the CPU, loaded once per process (every RAW shot's exposure solve asked for Provia again). */
    fun cpu(ctx: Context, i: Int, abs: Boolean): CpuLut = synchronized(cpuCache) {
        cpuCache.getOrPut(path(i, abs)) {
            val bmp = ctx.assets.open(path(i, abs)).use { BitmapFactory.decodeStream(it) }
            val px = IntArray(1024 * 32); bmp.getPixels(px, 0, 1024, 0, 0, 1024, 32); bmp.recycle()
            CpuLut.fromStrip(px)
        }
    }
    private val cpuCache = HashMap<String, CpuLut>()
}

/** Trilinear 32^3 LUT on the CPU (exposure solve for the RAW develop, depth/preview input). Values 0..1. */
class CpuLut(private val d: FloatArray) {
    /** The table as rgb rows of a 1024 x 32 strip (blue slices along x, green down, red within a slice), for the GPU. */
    fun strip() = FloatArray(N * N * N * 3).also { o -> for (b in 0 until N) for (g in 0 until N) for (r in 0 until N) for (c in 0..2) o[(g * N * N + b * N + r) * 3 + c] = d[((b * N + g) * N + r) * 3 + c] }

    companion object {
        const val N = 32
        /** [px]: 1024x32 ARGB strip, blue slice along x, green along y, red within a slice. */
        fun fromStrip(px: IntArray): CpuLut {
            val d = FloatArray(N * N * N * 3)
            for (b in 0 until N) for (g in 0 until N) for (r in 0 until N) {
                val c = px[g * 1024 + b * N + r]; val o = ((b * N + g) * N + r) * 3
                d[o] = ((c shr 16) and 255) / 255f; d[o + 1] = ((c shr 8) and 255) / 255f; d[o + 2] = (c and 255) / 255f
            }
            return CpuLut(d)
        }
    }

    fun apply(r: Float, g: Float, b: Float, out: FloatArray) {
        val x = r.coerceIn(0f, 1f) * (N - 1); val y = g.coerceIn(0f, 1f) * (N - 1); val z = b.coerceIn(0f, 1f) * (N - 1)
        val x0 = min(floor(x).toInt(), N - 2); val y0 = min(floor(y).toInt(), N - 2); val z0 = min(floor(z).toInt(), N - 2)
        val fx = x - x0; val fy = y - y0; val fz = z - z0
        out[0] = 0f; out[1] = 0f; out[2] = 0f
        for (dz in 0..1) for (dy in 0..1) for (dx in 0..1) {
            val w = (if (dx == 1) fx else 1 - fx) * (if (dy == 1) fy else 1 - fy) * (if (dz == 1) fz else 1 - fz)
            val o = (((z0 + dz) * N + y0 + dy) * N + x0 + dx) * 3
            out[0] += w * d[o]; out[1] += w * d[o + 1]; out[2] += w * d[o + 2]
        }
    }

    fun apply(src: Bitmap): Bitmap {
        val w = src.width; val h = src.height; val px = IntArray(w * h); src.getPixels(px, 0, w, 0, 0, w, h)
        val o = FloatArray(3)
        for (i in px.indices) {
            val c = px[i]
            apply(((c shr 16) and 255) / 255f, ((c shr 8) and 255) / 255f, (c and 255) / 255f, o)
            px[i] = (0xFF shl 24) or ((o[0] * 255f + 0.5f).toInt() shl 16) or ((o[1] * 255f + 0.5f).toInt() shl 8) or (o[2] * 255f + 0.5f).toInt()
        }
        return Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
    }
}

package com.cameratesy.probe

import android.content.Context
import android.graphics.BitmapFactory
import android.opengl.GLES30.*
import android.opengl.GLUtils

/**
 * Fujifilm film simulations as 3D LUTs (assets/filmsim/<id>.png, 1024x32 strips, sRGB -> sRGB).
 * Built by tools/filmsim/build_luts.py from abpy/FujifilmCameraProfiles (CC BY-NC-SA 4.0, derived from Adobe's
 * camera-matching profiles), applied relative to Provia because a phone JPEG is already a "standard" rendering.
 * Acros is fitted to Fujifilm sample JPEGs (no LUT exists in that set). Index 0 = none.
 */
object FilmSim {
    val ids = listOf("", "provia", "velvia", "astia", "chrome", "classicneg", "nostalgic", "neghi", "negstd", "eterna", "bleach", "reala", "acros")
    val names = listOf("NONE", "PROVIA", "VELVIA", "ASTIA", "CLASSIC CHROME", "CLASSIC NEG", "NOSTALGIC NEG", "PRO NEG HI", "PRO NEG STD", "ETERNA", "BLEACH BYPASS", "REALA ACE", "ACROS")
    val short = listOf("—", "PROVIA", "VELVIA", "ASTIA", "CHROME", "C.NEG", "N.NEG", "NEG HI", "NEG STD", "ETERNA", "BLEACH", "REALA", "ACROS")
    fun index(id: String) = ids.indexOf(id).coerceAtLeast(0)

    /** Per-GL-context LUT texture cache; call only on that context's thread. */
    class Cache(private val ctx: Context) {
        private val tex = HashMap<Int, Int>()
        fun texture(i: Int): Int {
            if (i <= 0 || i >= ids.size) return 0
            return tex.getOrPut(i) {
                val bmp = ctx.assets.open("filmsim/${ids[i]}.png").use { BitmapFactory.decodeStream(it) }
                val t = IntArray(1); glGenTextures(1, t, 0); glBindTexture(GL_TEXTURE_2D, t[0])
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR); glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR)
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE); glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE)
                GLUtils.texImage2D(GL_TEXTURE_2D, 0, bmp, 0); bmp.recycle()
                t[0]
            }
        }
    }
}

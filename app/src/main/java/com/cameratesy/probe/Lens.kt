package com.cameratesy.probe

import android.content.Context
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** A lens preset from assets/lenses.json. */
data class Lens(
    val id: String, val maker: String, val name: String, val label: String,
    val focal: Float, val maxF: Float, val sensorW: Float,
    val blades: Float, val round: Float, val rot: Float, val cat: Float, val swirl: Float, val rim: Float,
    val disp: Float, val lateral: Float, val highlights: Float, val bloom: Float, val vignette: Float, val grain: Float,
) {
    val isNative get() = focal <= 0f
    val format: String get() = when {
        sensorW >= 40f -> "645"
        sensorW >= 30f -> "FF"
        else -> "APS-C"
    }

    companion object {
        fun loadAll(ctx: Context): List<Lens> {
            val arr = JSONObject(ctx.assets.open("lenses.json").bufferedReader().readText()).getJSONArray("lenses")
            return (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                fun f(k: String) = o.getDouble(k).toFloat()
                Lens(o.getString("id"), o.getString("maker"), o.getString("name"), o.optString("label", o.getString("name")), f("focal"), f("maxF"), f("sensorW"),
                    f("blades"), f("round"), f("rot"), f("cat"), f("swirl"), f("rim"), f("disp"), f("lateral"),
                    f("highlights"), f("bloom"), f("vignette"), f("grain"))
            }
        }
    }
}

/** Everything the editor can change. Starts from a lens preset; sliders then override. */
data class LensParams(
    var fNumber: Float = 2f,
    var equiv: Boolean = true,
    var strength: Float = 1f,
    var focusD: Float = 1f,          // meters (set by tapping)
    var blades: Float = 0f, var round: Float = 1f, var rot: Float = 0f,
    var cat: Float = 0f, var swirl: Float = 0f, var rim: Float = 0f,
    var disp: Float = 0f, var lateral: Float = 0f,
    var exposure: Float = 0f, var highlights: Float = 0f, var bloom: Float = 0f, var vignette: Float = 0f, var grain: Float = 0f,
) {
    fun applyLens(l: Lens) {
        fNumber = if (l.isNative) 2f else l.maxF
        blades = l.blades; round = l.round; rot = l.rot; cat = l.cat; swirl = l.swirl; rim = l.rim
        disp = l.disp; lateral = l.lateral; highlights = l.highlights; bloom = l.bloom; vignette = l.vignette; grain = l.grain
        strength = 1f; exposure = 0f
    }
}

/** Mirror of tools/harness/lensmath.js — keep identical. */
object LensMath {
    data class U(val cocK: Float, val maxCoc: Float, val disp: Float)

    fun uniforms(lens: Lens, p: LensParams, phoneEq: Float, longSide: Int): U {
        val fEff = if (p.equiv) lens.focal else phoneEq * lens.sensorW / 36f
        val m = if (p.equiv) (lens.focal * 36f / lens.sensorW) / phoneEq else 1f
        val a = fEff / p.fNumber
        val smm = p.focusD * m * 1000f
        val k = if (lens.isNative) 0f else p.strength * 0.5f * a * fEff / max(smm - fEff, 1f) / lens.sensorW * longSide
        val maxCoc = 0.045f * longSide
        return U(k, maxCoc, p.disp * 0.10f * min(abs(k), maxCoc))
    }

    /** Standard full-stop-ish aperture scale from the lens' max aperture down to f/16. */
    fun apertures(maxF: Float): List<Float> {
        val stops = listOf(0.95f, 1.0f, 1.2f, 1.4f, 1.8f, 2.0f, 2.8f, 4.0f, 5.6f, 8.0f, 11f, 16f)
        val from = if (maxF <= 0f) 1.4f else maxF
        return (listOf(from) + stops.filter { it > from + 0.01f }).distinct()
    }
}

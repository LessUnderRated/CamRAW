package com.cameratesy.probe

import android.content.Context
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.min

/** A lens preset from assets/lenses.json. */
data class Lens(
    val id: String, val maker: String, val name: String, val label: String,
    val focal: Float, val maxF: Float, val sensorW: Float,
    val blades: Float, val round: Float, val rot: Float, val cat: Float, val swirl: Float, val rim: Float,
    val disp: Float, val lateral: Float, val highlights: Float, val bloom: Float, val vignette: Float, val grain: Float,
    val minFocus: Float = 0f,          // m, published minimum focus distance
    // optical character (see lenses.json _doc for sources / estimates)
    val flare: Float = 0f, val ghosts: Float = 0f, val halo: Float = 0f, val coat: Float = 0f, val stars: Float = 0f,
    val streak: Float = 0f, val haze: Float = 0f, val warm: Float = 0f, val distort: Float = 0f, val field: Float = 0f,
    val astig: Float = 0f, val onion: Float = 0f, val apod: Float = 0f, val squeeze: Float = 1f,
    val sim: Int = 0, val simAmt: Float = 0f, val chrome: Float = 0f, val chromeBlue: Float = 0f,   // maker colour look (FilmSim index, 0 = none) and its default intensity
) {
    val eq35 get() = if (isNative) 0f else focal * 36f / sensorW
    val isNative get() = focal <= 0f
    val format: String get() = when {
        sensorW >= 60f -> "6x7"
        sensorW >= 50f -> "645"
        sensorW >= 40f -> "GFX"
        sensorW >= 30f -> "FF"
        else -> "APS-C"
    }

    companion object {
        private fun g(o: JSONObject, k: String, def: Float = 0f) = o.optDouble(k, def.toDouble()).toFloat()

        fun loadAll(ctx: Context): List<Lens> {
            val arr = JSONObject(ctx.assets.open("lenses.json").bufferedReader().readText()).getJSONArray("lenses")
            return (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                fun f(k: String) = o.getDouble(k).toFloat()
                Lens(o.getString("id"), o.getString("maker"), o.getString("name"), o.optString("label", o.getString("name")), f("focal"), f("maxF"), f("sensorW"),
                    f("blades"), f("round"), f("rot"), f("cat"), f("swirl"), f("rim"), f("disp"), f("lateral"),
                    f("highlights"), f("bloom"), f("vignette"), f("grain"), o.optDouble("minFocus", 0.0).toFloat(),
                    g(o, "flare"), g(o, "ghosts"), g(o, "halo"), g(o, "coat"), g(o, "stars"), g(o, "streak"), g(o, "haze"),
                    g(o, "warm"), g(o, "distort"), g(o, "field"), g(o, "astig"), g(o, "onion"), g(o, "apod"), g(o, "squeeze", 1f),
                    FilmSim.index(o.optString("sim", "")), g(o, "simAmt"), g(o, "chrome"), g(o, "chromeBlue"))
            }
        }
    }
}

/** Everything the editor can change. Starts from a lens preset; sliders then override. */
data class LensParams(
    var fNumber: Float = 2f,
    var mapping: Int = LensMath.EQUIV,   // EQUIV / REAL / FOV
    var strength: Float = 1f,
    var focusD: Float = 1f,          // meters (set by tapping)
    var blades: Float = 0f, var round: Float = 1f, var rot: Float = 0f,
    var cat: Float = 0f, var swirl: Float = 0f, var rim: Float = 0f,
    var disp: Float = 0f, var lateral: Float = 0f,
    // Depth controls (see DEPTH tab; each maps to a documented knob)
    var depthScale: Float = 1f,    // FOCAL CAL: Depth Pro 2 metric depth scales linearly with the focal length used
    var farClip: Float = 1000f,    // FAR CLIP (m): README recommends clipping sky (km-scale) depths
    var range: Float = 0f,         // FOCUS RANGE: sharp zone half-width, fraction of 1/S (Lens Blur style)
    var edges: Float = 1f,         // EDGE SNAP: joint-bilateral range weight multiplier
    var smooth: Float = 1f,        // SMOOTH: joint-bilateral spatial sigma multiplier
    var view: Int = 0,             // 0 photo, 1 depth, 2 overlay
    var lowLight: Int = 0,         // 0 auto, 1 off, 2 on: CLAHE on the depth model's input
    var exposure: Float = 0f, var highlights: Float = 0f, var bloom: Float = 0f, var vignette: Float = 0f,
    // GRAIN, one control 0..2: 0..1 = how much of the photo's own grain is kept in the blur (0 = blur goes smooth), 1..2 = film grain on top
    var grain: Float = 1f,
    var flare: Float = 0f, var ghosts: Float = 0f, var halo: Float = 0f, var coat: Float = 0f, var stars: Float = 0f,
    var streak: Float = 0f, var haze: Float = 0f, var warm: Float = 0f, var distort: Float = 0f, var field: Float = 0f,
    var astig: Float = 0f, var onion: Float = 0f, var apod: Float = 0f, var squeeze: Float = 1f,
    var sim: Int = 0, var simAmt: Float = 0f, var chrome: Float = 0f, var chromeBlue: Float = 0f,
    var phoneLook: Float = 0f,     // RAW: 0 = the develop, 1 = the phone JPEG's large-scale colour/brightness (PhoneLook)
    var colorMatch: Float = 1f,    // RAW: how much of the phone JPEG's colour the develop takes (0 camera matrix only, 1 matched)
) {
    fun applyLens(l: Lens) {
        fNumber = if (l.isNative) 2f else l.maxF
        blades = l.blades; round = l.round; rot = l.rot; cat = l.cat; swirl = l.swirl; rim = l.rim
        disp = l.disp; lateral = l.lateral; highlights = l.highlights; bloom = l.bloom; vignette = l.vignette; grain = 1f + l.grain
        flare = l.flare; ghosts = l.ghosts; halo = l.halo; coat = l.coat; stars = l.stars; streak = l.streak
        haze = l.haze; warm = l.warm; distort = l.distort; field = l.field; astig = l.astig; onion = l.onion
        apod = l.apod; squeeze = l.squeeze; sim = l.sim; simAmt = l.simAmt; chrome = l.chrome; chromeBlue = l.chromeBlue
        strength = 1f; exposure = 0f
    }
    /** Film grain added on top (0..1) and share of the photo's own grain kept in the blur (0..1), from the one GRAIN control. */
    val filmGrain get() = (grain - 1f).coerceIn(0f, 1f)
    val photoGrain get() = grain.coerceIn(0f, 1f)
}

/** Copy every user-adjustable field (used to carry camera settings into the editor). */
fun LensParams.copyFrom(s: LensParams) {
    fNumber = s.fNumber; mapping = s.mapping; strength = s.strength; range = s.range; exposure = s.exposure
    depthScale = s.depthScale; farClip = s.farClip; edges = s.edges; smooth = s.smooth; lowLight = s.lowLight
    blades = s.blades; round = s.round; rot = s.rot; cat = s.cat; swirl = s.swirl; rim = s.rim
    disp = s.disp; lateral = s.lateral; highlights = s.highlights; bloom = s.bloom; vignette = s.vignette; grain = s.grain
    flare = s.flare; ghosts = s.ghosts; halo = s.halo; coat = s.coat; stars = s.stars; streak = s.streak; haze = s.haze
    warm = s.warm; distort = s.distort; field = s.field; astig = s.astig; onion = s.onion; apod = s.apod; squeeze = s.squeeze; sim = s.sim; simAmt = s.simAmt; chrome = s.chrome; chromeBlue = s.chromeBlue
    colorMatch = s.colorMatch; phoneLook = s.phoneLook
}

/** Mirror of tools/harness/lensmath.js — keep identical. */
object LensMath {
    const val EQUIV = 0   // phone framing; blur of the real lens at the distance giving the same framing
    const val REAL = 1    // phone framing; the lens' format + f-number at your real distance
    const val FOV = 2     // crop to the real lens' field of view; real lens at your real distance

    data class U(val cocK: Float, val maxCoc: Float, val disp: Float, val round: Float, val cat: Float, val vignette: Float,
                 val fieldPx: Float = 0f, val diffPx: Float = 0f, val starAmt: Float = 0f, val starN: Float = 0f,
                 val starLen: Float = 0f, val distortK: Float = 0f)

    /** How much the photo is cropped in FOV mode (>= 1). */
    fun cropFactor(lens: Lens, p: LensParams, phoneEq: Float) =
        if (p.mapping == FOV && !lens.isNative) max(1f, lens.eq35 / phoneEq) else 1f

    fun uniforms(lens: Lens, p: LensParams, phoneEq: Float, longSide: Int): U {
        val fEff = if (p.mapping == REAL) phoneEq * lens.sensorW / 36f else lens.focal
        val m = if (p.mapping == EQUIV) lens.eq35 / phoneEq else 1f
        val a = fEff / p.fNumber
        val smm = max(p.focusD * m, lens.minFocus) * 1000f          // can't focus closer than the real lens
        val k = if (lens.isNative) 0f else p.strength * 0.5f * a * fEff / max(smm - fEff, 1f) / lens.sensorW * longSide
        val maxCoc = 0.12f * longSide
        // Wide open the aperture is round and mechanical vignetting (cat's eye, falloff) is strongest;
        // stopping down reveals the blade polygon and clears the corners (gone ~1.5 stops down).
        val open = if (lens.maxF <= 0f) 1f else (1f - log2(p.fNumber / lens.maxF) / 1.5f).coerceIn(0f, 1f)
        val round = p.round + (1f - p.round) * open
        // off-axis softness (coma / field curvature) is worst wide open; diffraction: Airy radius 1.22 * lambda * N
        val fieldPx = if (lens.isNative) 0f else p.field * (0.25f + 0.75f * open) * 0.006f * longSide
        val diffPx = if (lens.isNative) 0f else 1.22f * 0.00055f * p.fNumber / lens.sensorW * longSide
        // sunstars: show as the lens is stopped down; spikes = blades (even) or 2 x blades (odd); round aperture: none
        val n = Math.round(p.blades)
        val starN = if (n < 3) 0f else (if (n % 2 == 0) n else 2 * n).toFloat()
        val closed = 1f - open
        val starAmt = p.stars * (0.12f + 0.88f * closed * closed)
        return U(k, maxCoc, p.disp * 0.10f * min(abs(k), maxCoc), round, p.cat * open, p.vignette * (0.3f + 0.7f * open),
            fieldPx, diffPx, starAmt, starN, 0.03f + 0.07f * closed, p.distort / 100f * 2f)
    }

    /** Standard full-stop-ish aperture scale from the lens' max aperture down to f/16. */
    fun apertures(maxF: Float): List<Float> {
        val stops = listOf(0.95f, 1.0f, 1.2f, 1.4f, 1.8f, 2.0f, 2.8f, 4.0f, 5.6f, 8.0f, 11f, 16f)
        val from = if (maxF <= 0f) 1.4f else maxF
        return (listOf(from) + stops.filter { it > from + 0.01f }).distinct()
    }
}

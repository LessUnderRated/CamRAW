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
    val hood: Boolean = true,          // ships with a hood (lenses.json "hood": false for those that don't)
    /** HALO ring colour (linear RGB, brightest 1) where a lens has its own, e.g. the Pentax 67 105's red-orange ring;
     *  null = the usual faint bluish white */
    val haloColor: FloatArray? = null,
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
                    FilmSim.index(o.optString("sim", "")), g(o, "simAmt"), g(o, "chrome"), g(o, "chromeBlue"), o.optBoolean("hood", true),
                    o.optJSONArray("haloColor")?.let { a -> FloatArray(3) { a.getDouble(it).toFloat() } })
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
    var hood: Int = 1,             // lens hood: 1 on, 0 off (blocks stray light from outside the frame)
    var filter: Int = 0,           // filter on the lens: 0 none, 1 multi-coated UV, 2 single-coated UV, 3 uncoated UV
    var metering: Int = 0,         // 0 as developed (phone match), 1 matrix, 2 average, 3 centre, 4 spot, 5 highlights (light map), 6 tap (the picture)
    var meterShift: Float = 0f,    // the exposure change that metering asks for (EV), on top of EXPOSURE
    // TAP metering (TapTone): EV at the tapped spot's base level [tapBase] (log2), fading to 0 at [tapFar] (log2 base)
    var tapGain: Float = 0f, var tapBase: Float = 0f, var tapFar: Float = 0f,
) {
    fun applyLens(l: Lens) {
        fNumber = if (l.isNative) 2f else l.maxF
        blades = l.blades; round = l.round; rot = l.rot; cat = l.cat; swirl = l.swirl; rim = l.rim
        disp = l.disp; lateral = l.lateral; highlights = l.highlights; bloom = l.bloom; vignette = l.vignette; grain = 1f + l.grain
        flare = l.flare; ghosts = l.ghosts; halo = l.halo; coat = l.coat; stars = l.stars; streak = l.streak
        haze = l.haze; warm = l.warm; distort = l.distort; field = l.field; astig = l.astig; onion = l.onion
        apod = l.apod; squeeze = l.squeeze; sim = l.sim; simAmt = l.simAmt; chrome = l.chrome; chromeBlue = l.chromeBlue
        hood = if (l.hood) 1 else 0; filter = 0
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
    colorMatch = s.colorMatch; phoneLook = s.phoneLook; hood = s.hood; filter = s.filter
}

/**
 * HOOD and FILTER (UV / protective filter), from measurements where they exist.
 *
 * Filter ghost: a bright point focused on the sensor is partly reflected by it, leaves the lens again and is mirrored
 * back by the flat filter, so a copy of every bright light forms point-mirrored through the frame centre (forum reports:
 * "always diagonally opposite the light"). Its strength is sensor reflectance x filter reflectance: sensor ~20% (as
 * stray-light models take a detector surface, CSST mock observations, arXiv 2511.06956; bounded by 1 - QE), filter per
 * surface 4% uncoated, ~1.5% single-coated (B+W: under 2%; MgF2 ~1%), ~0.4% multi-coated (B+W MRC under 0.5%,
 * Lensrentals 0.3%), two surfaces. Its defocus: the returning beam converges as if from an object "beyond infinity"
 * (vergence -1/S instead of +1/S), CoC = 2 K - sharp when focused far, a soft disc up close.
 *
 * Filter veiling glare: Imatest measured a single-coated UV filter on a Canon 24-70 at f/8 raising veiling glare from
 * 0.391% to 0.564% (RAW): +0.17% of the scene's mean luminance, scaled here by the filter's reflectance.
 *
 * Hood: blocks light from outside the frame only (a light inside the frame flares the same with or without one,
 * Pentax Forums tests). ISO 9358 veiling glare (HAZE) is measured with light from all around; ISO 18844 uses a white
 * field 1.41x the frame width, i.e. about half of it outside the frame. Taken here: half of HAZE's global veil comes
 * from outside the frame, lit like the frame's border, and a hood keeps 30% of that. No published measurement of a
 * hood's effect was found, so those two shares are estimates from the test geometry.
 */
object Accessory {
    private val SURFACE_R = floatArrayOf(0f, 0.004f, 0.015f, 0.04f)
    const val SENSOR_R = 0.2f
    /** residual reflection colour (luma 1): multicoat green, single MgF2 layer magenta (reflects red and blue), bare glass neutral */
    private val TINT = arrayOf(floatArrayOf(1f, 1f, 1f), floatArrayOf(0.62f, 1.13f, 0.72f), floatArrayOf(1.25f, 0.85f, 1.3f), floatArrayOf(1f, 1f, 1f))
    const val OUT_SHARE = 0.5f
    const val HOOD_KEEP = 0.3f
    fun filterR(f: Int) = 2f * SURFACE_R[f.coerceIn(0, 3)]
    /** share of a light that comes back as the filter ghost */
    fun ghost(f: Int) = SENSOR_R * filterR(f)
    /** added veiling glare, share of the mean scene luminance (Imatest: +0.17% for a single-coated filter) */
    fun veil(f: Int) = 0.0017f * filterR(f) / 0.03f
    fun tint(f: Int) = TINT[f.coerceIn(0, 3)]
}

/** Mirror of tools/harness/lensmath.js — keep identical. */
object LensMath {
    const val EQUIV = 0   // phone framing; blur of the real lens at the distance giving the same framing
    const val REAL = 1    // phone framing; the lens' format + f-number at your real distance
    const val FOV = 2     // crop to the real lens' field of view; real lens at your real distance

    /** [vignette]: optical vignetting at the corner, EV; [vigNat]: tan^2 of the lens' half-diagonal angle (natural cos^4 falloff). */
    data class U(val cocK: Float, val maxCoc: Float, val disp: Float, val round: Float, val cat: Float, val vignette: Float,
                 val fieldPx: Float = 0f, val diffPx: Float = 0f, val starAmt: Float = 0f, val starN: Float = 0f,
                 val starLen: Float = 0f, val distortK: Float = 0f, val vigNat: Float = 0f,
                 /** BLOOM at this aperture (lens glow fades as it is stopped down); [fade]: 1 wide open .. 0 a few stops down */
                 val bloom: Float = 0f, val fade: Float = 1f,
                 /** bokeh shape (bokeh.frag): N / N0, astigmatism focus offset px, apodization exponent, diffraction rim,
                  *  blur size where the spherical-aberration rim halves (px) */
                 val catN: Float = 1f, val astigPx: Float = 0f, val apodA: Float = 0f, val diffRim: Float = 0f, val saC0: Float = 1f,
                 /** EQUIV: the photographer steps back m x to keep the framing (prep.frag: S' = m S, D' = D + (m - 1) S),
                  *  and the nearest distance the lens focuses at (m) */
                 val stepM: Float = 1f, val minFocus: Float = 0f)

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
        // stopping down reveals the blade polygon and clears the corners (open: 1 wide open, 0 three stops down).
        val open = if (lens.maxF <= 0f) 1f else (1f - log2(p.fNumber / lens.maxF) / 1.5f).coerceIn(0f, 1f)
        // Wide open many lenses are near round (curved blades, a pupil larger than the blade polygon), some already show
        // the polygon (Sony FE 50/1.8 at f/1.8): the blade shape comes in as the lens is stopped down
        val stopsR = if (lens.maxF <= 0f) 0f else 2f * log2(max(1f, p.fNumber / lens.maxF))
        // Rounded blades are shaped to make a circle near wide open; ~2 stops down their arcs meet at ever sharper corners
        // and the polygon shows (crisp 18-point stars from rounded 9-blade lenses at f/11-16: XF23 / XF33 / XF50, RF85,
        // Otus 55 at f/8). Kept at least a quarter of the rounding.
        val roundSD = p.round * (1f - (stopsR - 2f) / 3f).coerceIn(0.25f, 1f)
        val round = roundSD + (1f - roundSD) * 0.7f * Math.pow(2.0, -Math.pow(stopsR.toDouble(), 1.5)).toFloat()
        // Off-axis softness (coma / field curvature) is worst wide open. FIELD 1 = 0.12% of the long side of extra blur at
        // the corner (a very soft vintage corner; good modern lenses add ~0.01-0.03%, from MTF50 centre vs edge at LensTip).
        val fieldPx = if (lens.isNative) 0f else p.field * (0.25f + 0.75f * open) * 0.0012f * longSide
        // Diffraction as the uniform disc with the Airy pattern's MTF50: radius 0.87 lambda N (1.22 lambda N is the first
        // dark ring, which looks ~1.4x too soft), on the simulated lens' own format
        val diffPx = if (lens.isNative) 0f else 0.87f * 0.00055f * p.fNumber / lens.sensorW * longSide
        // Vignetting (LensTip / OpticalLimits corner EV, RAW): natural cos^4 of the lens' half-diagonal angle plus optical
        // vignetting, VIGNETTE 1 = 4 EV at the corner wide open; stopping down removes about half the excess per stop
        // (fit to LensTip series for Canon 50/1.4, Sigma 35/1.4 Art, Fuji 56/1.2: EV(s) = EV0 * 2^-(s^1.5)).
        val stops = if (lens.maxF <= 0f) 0f else 2f * log2(max(1f, p.fNumber / lens.maxF))
        val vigEv = if (lens.isNative) 0f else p.vignette * 4f * Math.pow(2.0, -Math.pow(stops.toDouble(), 1.5)).toFloat()
        val halfDiag = 0.601f * lens.sensorW
        val vigNat = if (lens.isNative || p.vignette <= 0f) 0f else (halfDiag / max(lens.focal, 1f)).let { it * it } * min(1f, p.vignette * 10f)
        // sunstars: diffraction at straight blade edges - spikes = blades (even) or 2 x blades (odd), none from a round
        // aperture; absent wide open, growing as the lens is stopped down (Nikon 58/1.4G, 9 rounded blades: none to f/2.8,
        // frayed f/4-8, clean f/11-16), weaker for rounded blades
        val n = Math.round(p.blades)
        val starN = if (n < 3) 0f else (if (n % 2 == 0) n else 2 * n).toFloat()
        val closed = 1f - open
        val stopsDown = if (lens.maxF <= 0f) 0f else 2f * log2(max(1f, p.fNumber / lens.maxF))
        val fade = Math.pow(2.0, -Math.pow(stopsDown.toDouble(), 1.5)).toFloat()      // each stop removes about half
        val shut = 1f - fade
        val starAmt = p.stars * shut * Math.sqrt(shut.toDouble()).toFloat() * (0.4f + 0.6f * (1f - roundSD.coerceIn(0f, 1f)))
        // Spike length: edge diffraction falls off as 1/r^2, so a spike is seen out to ~sqrt(source energy x N) (the
        // spike's own width grows with N): STAR_K * sqrt(N) here, x sqrt(E) per light in final.frag. Calibrated to real
        // sunstars: ~25% of the frame at f/11 (XF50, RF85), 30-40% at f/16 (XF23, XF33) for the sun
        val starLen = STAR_K * Math.sqrt(p.fNumber.toDouble()).toFloat()
        val nRatio = if (lens.maxF <= 0f) 1f else max(1f, p.fNumber / lens.maxF)
        // LoCA: a constant focus shift per colour, so the fringe is a fixed width (not a share of the blur), falling as 1/N:
        // DISPERSION 1 = 0.07% of the long side wide open (Zeiss 1.4/50 design: ~1-2.5 px on 4000 px at f/1.4)
        val dispPx = if (lens.isNative) 0f else p.disp * 0.0007f * longSide / nRatio
        return U(k, maxCoc, dispPx, round, p.cat, vigEv,
            fieldPx, diffPx, starAmt, starN, starLen, p.distort / 100f, vigNat,
            if (lens.isNative) 0f else p.bloom * (0.15f + 0.85f * fade), fade,
            nRatio, if (lens.isNative) 0f else p.astig * 0.0015f * longSide / nRatio,
            p.apod * 3.9f / (nRatio * nRatio), 0.3f * shut,
            // the SA rim halves at a blur that grows with the amount of spherical aberration: unchanged up to RIM 0.5,
            // 3x at RIM 1 - soap-bubble lenses (Trioplan: rim ~2.2x the disc inside on large discs, 35mmc / phillipreeve
            // samples) kept only ~1.05-1.3x with one fixed 1.5%
            0.015f * longSide * (1f + 8f * max(0f, abs(p.rim) - 0.5f).let { it * it }),
            m, if (lens.isNative) 0f else lens.minFocus)
    }

    /** Sunstar length coefficient (share of the long side per sqrt(N x light energy)), see starLen. */
    const val STAR_K = 0.0023f

    /** Standard full-stop-ish aperture scale from the lens' max aperture down to f/16. */
    fun apertures(maxF: Float): List<Float> {
        val stops = listOf(0.95f, 1.0f, 1.2f, 1.4f, 1.8f, 2.0f, 2.8f, 4.0f, 5.6f, 8.0f, 11f, 16f)
        val from = if (maxF <= 0f) 1.4f else maxF
        return (listOf(from) + stops.filter { it > from + 0.01f }).distinct()
    }
}

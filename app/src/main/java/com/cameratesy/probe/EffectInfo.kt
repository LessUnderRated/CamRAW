package com.cameratesy.probe

import android.graphics.Bitmap
import android.graphics.RectF
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * The effect infograph (tap a control's name in the editor): what the effect is, how it is modelled and measured, and
 * where on the photo it shows - the photo is zoomed there and re-rendered at full resolution while the slider moves.
 */
object EffectInfo {
    enum class Where { WHOLE, LIGHT, FIELD_LIGHT, BRIGHTEST, GHOST, SUBJECT_EDGE, CORNER_EDGE, SATURATED, BLUE, FLAT_MID }

    class Info(val text: String, val where: Where)

    val all: Map<String, Info> = mapOf(
        "APERTURE" to Info("The lens' f-number. A wider aperture (smaller number) is a bigger entrance pupil, so out-of-focus points spread into bigger discs - the thin-lens circle of confusion grows with the aperture diameter and with how far a point is from the focal plane. Stopping down also brings out the blade polygon and sunstars and clears cat's eye and corner darkening.\n\nLook at the edge between the subject and the background.", Where.SUBJECT_EDGE),
        "STRENGTH" to Info("Scales the computed blur. 1x is the circle of confusion of this lens at this distance as optics predicts it; use it to correct a depth map that is off, or to exaggerate.", Where.SUBJECT_EDGE),
        "MAPPING" to Info("EQUIV MAG keeps your framing and uses the distance at which the real lens frames the subject the same (the usual comparison). REAL DIST: the lens' format and f-number at your actual distance. LENS FOV crops to the real lens' field of view.", Where.WHOLE),
        "DISPERSION" to Info("Longitudinal chromatic aberration (bokeh fringing): each colour focuses at a slightly different distance, so out-of-focus edges get purple fringes in front of the focal plane and green ones behind (Zeiss, Nasse: \"Depth of field and bokeh\"). The fringe has a fixed width that shrinks as 1/N and is gone by about f/4. 1 = 0.07% of the frame wide open - strong, like a fast vintage lens (Helios 44 at f/2).\n\nLook at contrasty edges just in front of or behind the subject.", Where.SUBJECT_EDGE),
        "LATERAL" to Info("Transverse chromatic aberration: red and blue are magnified slightly differently, so edges toward the corners show red/cyan or blue/yellow fringes that grow with the distance from the centre. Measured as a share of that distance (Imatest, LensTip): good lenses 0.02-0.05%, poor ones ~0.2%. ±1 = 0.3%; the sign swaps the colours.\n\nZoomed on a contrasty edge near a corner.", Where.CORNER_EDGE),
        "SWIRL" to Info("Swirly background (Helios 44, Petzval designs): out-of-focus discs stretch along circles around the centre and the background seems to rotate. It comes mostly from cat's-eye clipping plus field curvature and is mostly gone by f/2.8. 1 = Helios 44M-4 at f/2 (disc aspect ~0.65 at the edge, OpticalLimits).\n\nZoomed on an out-of-focus light away from the centre.", Where.FIELD_LIGHT),
        "CAT'S EYE" to Info("Optical vignetting: away from the axis the cone of light is cut by the front and rear element rims, so bokeh discs become lemon shapes toward the corners, long side along the circle around the centre. Modelled as the pupil clipped by two circles, fitted to LensTip crops: 1 = a fast 50 mm wide open (corner disc ~50% of the centre one, Sony FE 50/1.8 / Sigma 50/1.2). Stopping down shrinks the pupil inside the clipping, so it clears in about two stops.\n\nZoomed on an out-of-focus light near a corner.", Where.FIELD_LIGHT),
        "BLADES" to Info("Number of aperture blades. Stopped down, a defocused point takes the shape of the blade polygon; the polygon is turned over on the other side of focus. Sunstars get one spike per blade for even counts, two for odd counts. 0 = a round aperture.\n\nZoomed on an out-of-focus light.", Where.LIGHT),
        "ROUNDNESS" to Info("Curved blades keep the opening round as the lens is stopped down; 0 = straight-sided polygon. Wide open most lenses are near round anyway (some, like the Sony FE 50/1.8, already show the polygon at f/1.8).", Where.LIGHT),
        "ROTATION" to Info("Angle of the blade polygon - and of the sunstar spikes, which run at right angles to the blade edges.", Where.LIGHT),
        "RIM" to Info("Spherical aberration. On one side of focus the disc gets a thin bright ring at its edge (\"bubble\" bokeh: Meyer Trioplan, Voigtlander Nokton), on the other it fades softly toward the edge; both weaker on very large blurs (Zeiss CLN35 p.36-39). + = bright ring behind the focal plane (over-corrected lens), - = in front (most fast lenses).\n\nZoomed on an out-of-focus light.", Where.LIGHT),
        "ONION" to Info("Onion rings: fine concentric rings inside the discs from the diamond-turning marks on moulded aspherical elements. In real lenses they are subtle, ±2-5% (LensTip: Sigma 50/1.2 \"distinct\"); 1 = distinct.\n\nZoomed on an out-of-focus light.", Where.LIGHT),
        "APODIZE" to Info("Apodization filter (Fuji XF56 APD, Sony 100 STF, Canon RF 85 DS): a radial ND filter in the aperture makes each disc fade smoothly to its edge, so backgrounds melt. Profile from Canon's DS illustration; 1 = Sony STF (about 2 stops of light lost wide open). The effect fades as the lens is stopped down.\n\nZoomed on an out-of-focus light.", Where.LIGHT),
        "SQUEEZE" to Info("Front anamorphic squeeze: defocused discs become tall ovals with aspect = squeeze (2x = 2:1); the blades and cat's eye are inside the oval.\n\nZoomed on an out-of-focus light.", Where.LIGHT),
        "SIMULATION" to Info("Fujifilm film simulation, as a 3D colour look-up table built from abpy's FujifilmCameraProfiles (applied to the linear RAW develop when the photo is RAW).", Where.WHOLE),
        "INTENSITY" to Info("How much of the film simulation is applied.", Where.WHOLE),
        "COLOR CHROME" to Info("Fujifilm Color Chrome Effect: highly saturated reds, oranges, yellows and greens get deeper, darker tones while keeping their colour. Fitted to Fujifilm X100V in-camera on/off pairs in CIELAB: Strong darkens lightness by 0.30 (C* - 10)(1 - L*/100) L*, less for bright colours, hue and chroma kept; Weak is half (1.6 dE from Fuji's own output).\n\nZoomed on the most saturated area.", Where.SATURATED),
        "CHROME BLUE" to Info("Color Chrome FX Blue: darkens saturated blues only, like a polariser on a sky - lightness -0.40 (C* - 5) L* at Strong, hue and chroma kept (fitted to Fujifilm X100V in-camera on/off pairs: 1.6 dE from Fuji's own output), half at Weak.\n\nZoomed on the most saturated blue.", Where.BLUE),
        "GRAIN" to Info("Below the middle: how much of the photo's own sensor noise is put back where it is blurred (a real lens blurs before the sensor, so the noise is the same everywhere). Above the middle: film grain on top. Full = Tri-X 400 (datasheet RMS granularity 17): sized for a 35 mm frame and scaled to the output, so preview and saved photo match; strongest in mid-tones, none in pure black or white, mostly common to the three colours.\n\nZoomed close on a flat mid-tone area.", Where.FLAT_MID),
        "COLOR MATCH" to Info("RAW shots: the develop's colour is fitted to the phone's own JPEG of the same frame. Lower values take strongly changed colours back toward the camera's colour matrix alone.", Where.WHOLE),
        "PHONE LOOK" to Info("RAW shots: blends toward the phone JPEG's large-scale look (its colour and brightness, as on the camera screen) while the detail stays from the RAW develop.", Where.WHOLE),
        "GHOSTS" to Info("Ghosts: light reflected twice between lens surfaces. Each ghost is a defocused image of the aperture on the line from a bright light through the frame centre; they get smaller and brighter as the lens is stopped down, and their colour comes from the coatings (Zeiss white paper on reflections). Only bright lights - the sun, lamps - make them, so a photo without one shows none.", Where.WHOLE),
        "COUNT" to Info("How many of the lens' ghosts are drawn. Each lens has its own fixed set (positions, sizes, colours), as each real lens has its own pairs of surfaces.", Where.WHOLE),
        "HALO" to Info("A large faint ring or arc around the frame from a strongly defocused reflection; where the frame cuts it, an arc.", Where.WHOLE),
        "COATING" to Info("Multicoated glass reflects ~0.2% per surface: faint green, magenta or amber ghosts. A single coat reflects ~1%, several times brighter and purple-tinted (Zeiss: MgF2 reflects red and blue).", Where.WHOLE),
        "SUNSTAR" to Info("Diffraction at the straight edges of the aperture blades: a spike at right angles to each edge - as many spikes as blades for even counts, twice as many for odd. They are absent wide open, get longer and crisper as the lens is stopped down (f/8-f/16), and their tips are faintly coloured (red reaches further).\n\nZoomed on the brightest light.", Where.BRIGHTEST),
        "STREAK" to Info("Anamorphic streak: the cylindrical elements of an anamorphic lens stretch the flare of a bright light into a thin horizontal (here blue) line across the frame.", Where.WHOLE),
        "HOOD" to Info("A lens hood only blocks light from outside the picture: with a light inside the frame flare is the same with or without one. Off, light from the scene around the frame - half of a lens' veiling glare by the ISO 18844 test geometry - washes over the shadows, more when the surroundings are bright (sky, sun just out of frame); on, about 30% of it gets through. No published measurement of a hood exists, so those shares are estimates; the effect scales with HAZE.\n\nZoomed out: it lifts the whole frame's shadows.", Where.WHOLE),
        "FILTER" to Info("A UV / protective filter. Digital sensors already block UV, so it adds nothing to the picture - but its two flat glass faces add reflections. Light from each bright point bounces off the sensor (~20%), back out through the lens, off the filter and back in: a copy of every light, rotated 180° through the frame centre (\"always diagonally opposite\"). Sharp when focused far, a soft disc up close. Strength = sensor x filter reflectance: multi-coated (~0.4% per face) a faint green dot, single-coated (~1.5%) magenta, uncoated cheap glass (4%) almost as bright as the light. It also adds veiling glare (Imatest: +0.17% with a single-coated filter). The ghost's energy follows HIGHLIGHTS.\n\nZoomed where the brightest light's ghost lands.", Where.GHOST),
        "HAZE" to Info("Veiling glare (ISO 9358): stray light scattered inside the lens lifts the shadows over the whole frame, in proportion to how much light the scene has, and most around bright lights. Good lenses 0.2-2%, poor or uncoated ones up to ~10%; 1 = 8%.", Where.WHOLE),
        "DISTORTION" to Info("Barrel (+) or pincushion (-) distortion, in % as LensTip and OpticalLimits publish it (SMIA TV distortion, measured with Imatest): straight lines near the edges bow outward or inward. Lens presets use their measured values.", Where.WHOLE),
        "FIELD" to Info("Off-axis softness (coma, field curvature) wide open: sharpness falls toward the corners. 1 = a very soft vintage corner (0.12% of the frame of extra blur); good modern lenses add only 0.01-0.03% (LensTip MTF centre vs edge). Improves as the lens is stopped down.\n\nZoomed on detail near a corner.", Where.CORNER_EDGE),
        "ASTIGMATISM" to Info("Off the axis the lens focuses lines along the radius and lines around it at different distances: out-of-focus points stretch radially on one side of focus and tangentially on the other, most near focus. Part of the swirly, restless look of old lenses.\n\nZoomed on an out-of-focus light away from the centre.", Where.FIELD_LIGHT),
        "WARMTH" to Info("Colour of the glass. + : yellowed (thoriated) or warm-coated glass absorbs some blue - 1 ≈ +40 mired, mostly a blue cut. - : cooler.", Where.WHOLE),
        "EXPOSURE" to Info("Brightness in stops (EV), applied in linear light before the film look.", Where.WHOLE),
        "METERING" to Info("Shots taken in METER mode keep a map of the scene's real light levels, so you choose how the camera should have metered after the fact. PHONE: as it was developed. MATRIX: the whole scene weighed zone by zone, bright lamps ignored. AVG: plain average. CTR: centre-weighted. SPOT: the point you tap becomes middle grey (tap the picture to move it). HIGH: the brightest areas kept just below white. EXPOSURE still adds on top. Anything that clipped in the capture stays clipped; lifting a dark shot far shows noise.", Where.WHOLE),
        "HIGHLIGHTS" to Info("A photo stores lights at most as white, but real lamps are 5-11 stops brighter (a frosted bulb ~130 kcd/m², a clear sky 3-5 kcd/m²). This puts that energy back in out-of-focus lights, so they form bright bokeh balls instead of dim grey discs: pinpoints up to ~70x, larger glowing spots ~13x. In-focus lights are left alone.\n\nZoomed on an out-of-focus light.", Where.LIGHT),
        "BLOOM" to Info("Lens glow: spherical aberration wide open sends a share of all light into a soft halo around it, so highlights bleed into dark surroundings and contrast drops (e.g. Nikon 58/1.4 at f/1.4). It mostly disappears one to two stops down. Lights glow most.\n\nZoomed on the brightest light.", Where.BRIGHTEST),
        "VIGNETTE" to Info("Corner darkening: the natural cos⁴ falloff of the lens' angle of view plus optical vignetting from its barrel. 1 = 4 EV darker at the corner wide open; each stop down removes about half of it. Lens presets use LensTip / OpticalLimits measured corner EV.", Where.WHOLE),
        "VIEW" to Info("PHOTO: the rendered result. DEPTH: the depth map (red near, blue far, white = in focus). OVERLAY: both.", Where.WHOLE),
        "FOCUS RANGE" to Info("Widens the sharp zone around the focus distance (as Adobe's Lens Blur does): everything within it stays perfectly sharp.\n\nZoomed on the subject edge.", Where.SUBJECT_EDGE),
        "FOCAL CAL" to Info("Depth Pro's metric depth scales with the focal length it assumes; this corrects the distances if blur looks too strong or weak for how far things really are.", Where.WHOLE),
        "FAR CLIP" to Info("Distances beyond this are treated as this far (skies and far backgrounds can come out as kilometres).", Where.WHOLE),
        "EDGE SNAP" to Info("How strongly the low-resolution depth map follows the photo's edges when it is upsampled (joint-bilateral filter): higher keeps blur from leaking across the subject's outline.\n\nZoomed on the subject edge.", Where.SUBJECT_EDGE),
        "SMOOTH" to Info("How far the depth upsampling reaches: smoother depth, but less detail at fine edges.\n\nZoomed on the subject edge.", Where.SUBJECT_EDGE),
        "LOW LIGHT" to Info("Contrast enhancement (CLAHE) of the image the depth model sees, which helps it in dark scenes.", Where.WHOLE),
    )

    /** Where to zoom: [rect] in uv of the current image; [note] when the photo has nothing the effect acts on. */
    class Roi(val rect: RectF, val note: String = "")

    /**
     * Pick the area of [pv] (the current image, any size) where [where] shows best. [coc] gives the blur radius (px of
     * pv's long side) at a uv position; [lights] the renderer's light sources (frame uv); [focus] the focus point.
     */
    fun roi(where: Where, pv: Bitmap, coc: (Float, Float) -> Float, lights: List<FlareSources.Src>, focus: FloatArray): Roi {
        if (where == Where.WHOLE) return Roi(RectF(0f, 0f, 1f, 1f))
        val L = max(pv.width, pv.height).toFloat()
        val s = 160f / L; val aw = max(8, (pv.width * s).toInt()); val ah = max(8, (pv.height * s).toInt())
        val sm = Bitmap.createScaledBitmap(pv, aw, ah, true)
        val px = IntArray(aw * ah); sm.getPixels(px, 0, aw, 0, 0, aw, ah)
        if (sm !== pv) sm.recycle()
        val r = roi(where, pv.width, pv.height, px, aw, ah, coc, lights, focus)
        return Roi(RectF(r[0], r[1], r[2], r[3]), noteOf(where, r[4]))
    }

    private fun noteOf(where: Where, flag: Float): String = if (flag < 0.5f) "" else when (where) {
        Where.LIGHT, Where.FIELD_LIGHT -> "No out-of-focus light in this photo - the shape shows best on small bright lights (street lights, reflections) in the blurred background."
        Where.BRIGHTEST -> "No bright light source found - this effect comes from small, very bright lights (sun, lamps)."
        Where.GHOST -> "No bright light source found - filter ghosts are copies of bright lights (lamps, the sun, the moon)."
        Where.BLUE -> "No saturated blue in this photo (sky, water) - FX Blue acts only on blues."
        Where.SATURATED -> "No strongly saturated colours in this photo - Color Chrome acts on saturated reds, oranges, yellows and greens."
        else -> ""
    }

    /**
     * The same on plain pixels (testable): image [w] x [h], analysed through [px] (ARGB, [aw] x [ah]). Returns
     * (left, top, right, bottom, 1 if the photo lacks what the effect needs).
     */
    fun roi(where: Where, w: Int, h: Int, px: IntArray, aw: Int, ah: Int, coc: (Float, Float) -> Float, lights: List<FlareSources.Src>, focus: FloatArray): FloatArray {
        val L = max(w, h).toFloat()
        fun out(r: FloatArray, missing: Boolean = false) = floatArrayOf(r[0], r[1], r[2], r[3], if (missing) 1f else 0f)
        fun square(cx: Float, cy: Float, side: Float): FloatArray {    // side: share of the long side
            val rw = (side * L / w).coerceAtMost(1f); val rh = (side * L / h).coerceAtMost(1f)
            val x0 = (cx - rw / 2).coerceIn(0f, 1f - rw); val y0 = (cy - rh / 2).coerceIn(0f, 1f - rh)
            return floatArrayOf(x0, y0, x0 + rw, y0 + rh)
        }
        fun ch(i: Int, k: Int) = ((px[i] shr (16 - 8 * k)) and 255) / 255f
        fun lum(i: Int) = 0.2126f * ch(i, 0) + 0.7152f * ch(i, 1) + 0.0722f * ch(i, 2)
        fun grad(x: Int, y: Int): Float {
            val gx = lum(y * aw + min(aw - 1, x + 1)) - lum(y * aw + max(0, x - 1))
            val gy = lum(min(ah - 1, y + 1) * aw + x) - lum(max(0, y - 1) * aw + x)
            return hypot(gx, gy)
        }
        fun r2(u: Float, v: Float): Float { val dx = (u - 0.5f) * w / L * 2; val dy = (v - 0.5f) * h / L * 2; return (dx * dx + dy * dy) / ((w * w + h * h) / (L * L)) }
        fun best(score: (Int, Int) -> Float): Pair<Float, FloatArray> {
            var bs = 0f; var bx = 0.5f; var by = 0.5f
            for (y in 2 until ah - 2 step 2) for (x in 2 until aw - 2 step 2) {
                var t = 0f
                for (j in -2..2) for (i in -2..2) t += score(x + i, y + j)
                if (t > bs) { bs = t; bx = (x + 0.5f) / aw; by = (y + 0.5f) / ah }
            }
            return bs to floatArrayOf(bx, by)
        }
        return when (where) {
            Where.LIGHT, Where.FIELD_LIGHT -> {
                val pick = lights.maxByOrNull { l -> coc(l.x, l.y) * (if (where == Where.FIELD_LIGHT) sqrt(r2(l.x, l.y)) + 0.05f else 1f) }
                if (pick != null && coc(pick.x, pick.y) > 2f) {
                    val c = coc(pick.x, pick.y)
                    out(square(pick.x, pick.y, (7f * c / L).coerceIn(0.1f, 0.45f)))
                } else {
                    // no blurred light: the most blurred textured area (or off-centre for field effects)
                    val (_, at) = best { x, y -> val u = (x + 0.5f) / aw; val v = (y + 0.5f) / ah
                        coc(u, v) * (0.02f + grad(x, y)) * (if (where == Where.FIELD_LIGHT) r2(u, v) else 1f) }
                    out(square(at[0], at[1], 0.3f), true)
                }
            }
            Where.BRIGHTEST -> {
                val pick = lights.maxByOrNull { it.area }
                if (pick != null) out(square(pick.x, pick.y, (pick.radius * 14f).coerceIn(0.14f, 0.45f)))
                else out(square(0.5f, 0.5f, 0.5f), true)
            }
            Where.GHOST -> {      // the filter ghost of the brightest light: point-mirrored through the centre
                val pick = lights.maxByOrNull { it.area }
                if (pick != null) out(square(1f - pick.x, 1f - pick.y, (pick.radius * 14f).coerceIn(0.14f, 0.45f)))
                else out(square(0.5f, 0.5f, 0.5f), true)
            }
            Where.SUBJECT_EDGE -> {
                val (_, at) = best { x, y ->
                    val u = (x + 0.5f) / aw; val v = (y + 0.5f) / ah
                    val dc = abs(coc(min(1f, u + 2f / aw), v) - coc(max(0f, u - 2f / aw), v)) + abs(coc(u, min(1f, v + 2f / ah)) - coc(u, max(0f, v - 2f / ah)))
                    val near = 1f / (1f + 6f * hypot(u - focus[0], v - focus[1]))
                    dc * near * (0.05f + grad(x, y))
                }
                out(square(at[0], at[1], 0.32f))
            }
            Where.CORNER_EDGE -> {
                val (_, at) = best { x, y -> val u = (x + 0.5f) / aw; val v = (y + 0.5f) / ah
                    grad(x, y) * r2(u, v) * r2(u, v) / (1f + coc(u, v)) }
                out(square(at[0], at[1], 0.16f))
            }
            Where.SATURATED, Where.BLUE -> {
                val (bs, at) = best { x, y ->
                    val i = y * aw + x; val r = ch(i, 0); val g = ch(i, 1); val b = ch(i, 2)
                    val mx = max(r, max(g, b)); val mn = min(r, min(g, b)); val sat = if (mx > 0.05f) (mx - mn) / mx else 0f
                    val blue = b > r && b > g && b - max(r, g) > 0.05f
                    if (where == Where.BLUE) (if (blue) sat * sat else 0f) else (if (!blue) sat * sat * (1f - 0.6f * mx) else 0f)
                }
                if (bs < 0.5f) out(square(0.5f, 0.5f, 0.5f), true)
                else out(square(at[0], at[1], 0.3f))
            }
            Where.FLAT_MID -> {
                val (_, at) = best { x, y -> val l = lum(y * aw + x); if (l in 0.3f..0.7f) 1f / (0.02f + grad(x, y)) * (1f - abs(l - 0.5f)) else 0f }
                out(square(at[0], at[1], 0.12f))
            }
            Where.WHOLE -> out(floatArrayOf(0f, 0f, 1f, 1f))
        }
    }
}

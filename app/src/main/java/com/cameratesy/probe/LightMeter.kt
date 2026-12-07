package com.cameratesy.probe

import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlin.math.tan

/**
 * A light meter on linear RAW data (design doc "Light metering for a RAW camera app on Android (Galaxy S26)").
 *
 * Every frame becomes a 128 x 96 grid of absolute EV100 values: the frame's own exposure (N, t, S from its
 * CaptureResult - never the requested values) plus each cell's brightness relative to Y_target, the normalised raw
 * level a correctly metered surface records (ISO 2720 with K = 12.5; 0.127 = 0.18 / 1.41 from ISO 12232 saturation
 * speed until calibration measures it per camera):
 *
 *   EV100 = log2(N^2 / t) - log2(S / 100) + log2(Y / Y_target)        L = K / 100 * 2^EV100
 *
 * Metering modes are weight maps over that grid; the solver turns an EV100 into shutter and ISO at the lens' fixed
 * aperture. Because readings are absolute, changing the exposure changes only which cells are valid, not the reading.
 */
object LightMeter {
    const val GW = 128; const val GH = 96
    const val K = 12.5f
    const val C_INCIDENT = 250f
    const val Y_TARGET_DEFAULT = 0.127f
    const val CLIP = 0.98f                    // a cell is clipped when any sample reaches 98% of white
    const val Y_MAX_ETTR = 0.85f              // ETTR keeps the bright end under 85% of full scale
    const val OK: Byte = 0; const val CLIPPED: Byte = 1; const val NOISY: Byte = 2

    enum class Mode(val label: String, val exif: Int) {
        AVERAGE("AVG", 1), CENTER("CTR", 2), SPOT("SPOT", 3), MATRIX("MATRIX", 5), ETTR("ETTR", 255)
    }

    /** CFA position (row * 2 + col) -> colour 0 R, 1 G (even row), 2 G (odd row), 3 B, for SENSOR_INFO_COLOR_FILTER_ARRANGEMENT 0..3. */
    fun cfaColours(cfa: Int): IntArray = when (cfa) {
        0 -> intArrayOf(0, 1, 2, 3)        // RGGB
        1 -> intArrayOf(1, 0, 3, 2)        // GRBG
        2 -> intArrayOf(1, 3, 0, 2)        // GBRG
        3 -> intArrayOf(3, 1, 2, 0)        // BGGR
        else -> intArrayOf(0, 1, 2, 3)
    }

    /** Per-camera calibration (stored as a versioned JSON per camera id). */
    class Cal(
        var yTarget: Float = Y_TARGET_DEFAULT,
        val isoCorrection: java.util.TreeMap<Int, Float> = java.util.TreeMap(),   // ISO -> EV the label is off by
        var noiseFloor: Float = 0f,          // normalised Y; 0 = from the frame's noise profile
        var userTrim: Float = 0f,            // +-1 EV, 0.1 steps
        var spread: Float = 0f,              // calibration bracket spread, EV
        var measured: Boolean = false,
        var version: Int = 1,
        /** where Y_target comes from: "default" (0.127), "estimate" (derived for this phone model from logs), "self"
         *  (the sensor's photon noise, measured on this phone), "reference" (a handheld meter / known light) */
        var source: String = "default",
    ) {
        /** EV the reported [iso] reads too high (interpolated in log ISO between calibrated points). */
        fun isoCorr(iso: Int): Float {
            if (isoCorrection.isEmpty()) return 0f
            val lo = isoCorrection.floorEntry(iso); val hi = isoCorrection.ceilingEntry(iso)
            if (lo == null) return hi.value; if (hi == null || hi.key == lo.key) return lo.value
            val f = (ln(iso.toFloat()) - ln(lo.key.toFloat())) / (ln(hi.key.toFloat()) - ln(lo.key.toFloat()))
            return lo.value + f * (hi.value - lo.value)
        }
        fun toJson(): JSONObject = JSONObject().put("yTarget", yTarget.toDouble()).put("noiseFloor", noiseFloor.toDouble())
            .put("userTrim", userTrim.toDouble()).put("spread", spread.toDouble()).put("measured", measured).put("version", version).put("source", source)
            .put("isoCorrection", JSONObject().also { o -> isoCorrection.forEach { (k, v) -> o.put(k.toString(), v.toDouble()) } })
        companion object {
            fun fromJson(o: JSONObject) = Cal(o.optDouble("yTarget", Y_TARGET_DEFAULT.toDouble()).toFloat(),
                java.util.TreeMap<Int, Float>().also { m -> o.optJSONObject("isoCorrection")?.let { ic -> ic.keys().forEach { k -> m[k.toInt()] = ic.getDouble(k).toFloat() } } },
                o.optDouble("noiseFloor", 0.0).toFloat(), o.optDouble("userTrim", 0.0).toFloat(), o.optDouble("spread", 0.0).toFloat(),
                o.optBoolean("measured", false), o.optInt("version", 1), o.optString("source", if (o.optBoolean("measured", false)) "reference" else "default"))
        }
    }

    /**
     * One RAW frame as the meter needs it. [px] returns the raw sample at (x, y) - the meter reads a sparse stride
     * through the frame, so a direct read beats copying whole rows. [black] per CFA position
     * (row * 2 + col), from SENSOR_DYNAMIC_BLACK_LEVEL; [shading] mapW x mapH x 4 gains (R, G even, G odd, B), always
     * applied: with SENSOR_INFO_LENS_SHADING_APPLIED false it is the full correction, with it true the correction that
     * remains (AOSP) - [shadingApplied] is kept for the log; [wb] white-balance gains R, G, B (1 / neutral point);
     * [yW] the Y row of the forward matrix (white-balanced camera RGB -> XYZ); [noise] the noise profile's offset
     * term O (read-noise variance, normalised) or 0.
     */
    class Frame(
        val w: Int, val h: Int, val px: Px, val cfa: Int,
        val black: FloatArray, val white: Float,
        val shading: FloatArray?, val mapW: Int, val mapH: Int, val shadingApplied: Boolean,
        val wb: FloatArray, val yW: FloatArray,
        val expNs: Long, val iso: Int, val fNumber: Float, val noise: Float = 0f,
    ) {
        val evFrame: Float get() = log2(fNumber * fNumber / (expNs * 1e-9f)) - log2(iso / 100f)
    }

    /** Raw sample at (x, y); a primitive interface - a Kotlin function type would box every call. */
    fun interface Px { fun at(x: Int, y: Int): Int }

    /** The per-cell EV100 grid of one frame, its clip / noise flags, and the RAW histogram (stops below white). */
    class Grid(val ev: FloatArray, val flags: ByteArray, val evFrame: Float, val yTarget: Float, val clippedFrac: Float,
               val hist: Array<IntArray>, val expNs: Long, val iso: Int, val fNumber: Float) {
        val validFrac: Float get() = flags.count { it == OK }.toFloat() / flags.size
        /** EV100 at grid position (u, v) in 0..1 (nearest cell). */
        fun at(u: Float, v: Float): Float = ev[(v * GH).toInt().coerceIn(0, GH - 1) * GW + (u * GW).toInt().coerceIn(0, GW - 1)]
        fun flagAt(u: Float, v: Float): Byte = flags[(v * GH).toInt().coerceIn(0, GH - 1) * GW + (u * GW).toInt().coerceIn(0, GW - 1)]
    }

    const val HIST_BINS = 56          // 14 stops below white in quarter stops

    /** Bilinear shading gain of colour [c] at sensor position (u, v). */
    private fun shade(f: Frame, c: Int, u: Float, v: Float): Float {
        val s = f.shading ?: return 1f
        val x = (u * (f.mapW - 1)).coerceIn(0f, f.mapW - 1f); val y = (v * (f.mapH - 1)).coerceIn(0f, f.mapH - 1f)
        val x0 = min(x.toInt(), f.mapW - 2); val y0 = min(y.toInt(), f.mapH - 2); val fx = x - x0; val fy = y - y0
        fun g(i: Int, j: Int) = s[(j * f.mapW + i) * 4 + c]
        return (g(x0, y0) * (1 - fx) + g(x0 + 1, y0) * fx) * (1 - fy) + (g(x0, y0 + 1) * (1 - fx) + g(x0 + 1, y0 + 1) * fx) * fy
    }

    /** Cell noise floor: ~8x the read noise (from the frame's noise profile), else the calibration's, else a default. */
    private fun floorOf(f: Frame, cal: Cal) = when {
        f.noise > 0f -> 8f * sqrt(f.noise)
        cal.noiseFloor > 0f -> cal.noiseFloor
        else -> 8f * 2f / max(1f, f.white - f.black.average().toFloat())
    }

    /**
     * Decimate [f] into the 128 x 96 EV grid: each cell is the mean of [samples] x [samples] Bayer quads spread
     * over it (R, mean of the two greens, B), black-subtracted and normalised, shading-corrected, white-balanced, Y
     * from the forward matrix. Reads 2 sensor rows per sampled quad row (a stride through the frame, not every pixel).
     */
    fun grid(f: Frame, cal: Cal, samples: Int = 3): Grid {
        val col = cfaColours(f.cfa)
        val range = FloatArray(4) { max(1f, f.white - f.black[it]) }
        val clipLv = FloatArray(4) { f.black[it] + CLIP * (f.white - f.black[it]) }
        val ev = FloatArray(GW * GH); val flags = ByteArray(GW * GH)
        val hist = Array(4) { IntArray(HIST_BINS) }
        val qw = f.w / 2; val qh = f.h / 2
        val evF = f.evFrame - cal.isoCorr(f.iso) + cal.userTrim
        val floor = floorOf(f, cal)
        var nClip = 0
        val acc = FloatArray(GW * 3); val cnt = IntArray(GW); val clip = BooleanArray(GW)
        // per CFA position: raw value -> normalised level, clip test, histogram bin (quarter stops below white)
        val top = max(1, f.white.toInt() + 1)
        val norm = Array(4) { p -> FloatArray(top) { (it - f.black[p]) / range[p] } }
        val bin = Array(4) { p -> IntArray(top) { val n = (it - f.black[p]) / range[p]; if (n <= 1e-5f) HIST_BINS else (-log2(n) * 4f).toInt() } }
        val cIdx = IntArray(4) { col[it] }
        val isR = BooleanArray(4) { col[it] == 0 }; val isB = BooleanArray(4) { col[it] == 3 }
        for (gy in 0 until GH) {
            java.util.Arrays.fill(acc, 0f); java.util.Arrays.fill(cnt, 0); java.util.Arrays.fill(clip, false)
            val qy0 = gy * qh / GH; val qy1 = max(qy0 + 1, (gy + 1) * qh / GH)
            for (sy in 0 until samples) {
                val qy = qy0 + ((sy + 0.5f) * (qy1 - qy0) / samples).toInt()
                for (gx in 0 until GW) {
                    val qx0 = gx * qw / GW; val qx1 = max(qx0 + 1, (gx + 1) * qw / GW)
                    for (sx in 0 until samples) {
                        val qx = qx0 + ((sx + 0.5f) * (qx1 - qx0) / samples).toInt()
                        var r = 0f; var g = 0f; var b = 0f
                        for (p in 0 until 4) {
                            val raw = min(top - 1, f.px.at(2 * qx + (p and 1), 2 * qy + (p shr 1)))
                            if (raw >= clipLv[p]) clip[gx] = true
                            val n = norm[p][raw]
                            if (isR[p]) r = n else if (isB[p]) b = n else g += 0.5f * n
                            val bi = bin[p][raw]; if (bi in 0 until HIST_BINS) hist[cIdx[p]][bi]++
                        }
                        acc[gx * 3] += r; acc[gx * 3 + 1] += g; acc[gx * 3 + 2] += b; cnt[gx]++
                    }
                }
            }
            val v = (gy + 0.5f) / GH
            for (gx in 0 until GW) {
                val u = (gx + 0.5f) / GW; val n = max(1, cnt[gx])
                val r = acc[gx * 3] / n * shade(f, 0, u, v) * f.wb[0]
                val g = acc[gx * 3 + 1] / n * 0.5f * (shade(f, 1, u, v) + shade(f, 2, u, v)) * f.wb[1]
                val b = acc[gx * 3 + 2] / n * shade(f, 3, u, v) * f.wb[2]
                val y = f.yW[0] * r + f.yW[1] * g + f.yW[2] * b
                val i = gy * GW + gx
                ev[i] = evF + log2(max(y, 1e-6f) / cal.yTarget)
                flags[i] = when { clip[gx] -> CLIPPED; y < floor -> NOISY; else -> OK }
                if (clip[gx]) nClip++
            }
        }
        return Grid(ev, flags, evF, cal.yTarget, nClip.toFloat() / (GW * GH), hist, f.expNs, f.iso, f.fNumber)
    }

    /** A spot measured at full quad resolution: EV100, and whether any sample in it clipped / it sank into noise. */
    class Spot(val ev: Float, val clipped: Boolean, val noisy: Boolean, val quads: Int)

    /** Spot of radius [rPx] sensor pixels at (u, v) of the frame, every quad inside (strided to at most ~16k). */
    fun spot(f: Frame, cal: Cal, u: Float, v: Float, rPx: Float): Spot {
        val col = cfaColours(f.cfa)
        val range = FloatArray(4) { max(1f, f.white - f.black[it]) }
        val clipLv = FloatArray(4) { f.black[it] + CLIP * (f.white - f.black[it]) }
        val cx = u * f.w; val cy = v * f.h; val rq = max(1f, rPx / 2f)
        val area = Math.PI * rq * rq
        val step = max(1, sqrt(area / 16384.0).toInt())
        var sr = 0.0; var sg = 0.0; var sb = 0.0; var n = 0; var clip = false
        val qy0 = max(0, ((cy - rPx) / 2).toInt()); val qy1 = min(f.h / 2 - 1, ((cy + rPx) / 2).toInt())
        var qy = qy0
        while (qy <= qy1) {
            val dy = (2 * qy + 1 - cy) / 2f
            val half = sqrt(max(0f, rq * rq - dy * dy))
            var qx = max(0, ((cx / 2) - half).toInt())
            val qx1 = min(f.w / 2 - 1, ((cx / 2) + half).toInt())
            while (qx <= qx1) {
                for (p in 0 until 4) {
                    val vv = f.px.at(2 * qx + (p and 1), 2 * qy + (p shr 1)).toFloat()
                    if (vv >= clipLv[p]) clip = true
                    val nn = (vv - f.black[p]) / range[p]
                    when (col[p]) { 0 -> sr += nn; 3 -> sb += nn; else -> sg += 0.5 * nn }
                }
                n++; qx += step
            }
            qy += step
        }
        if (n == 0) return Spot(Float.NaN, false, true, 0)
        val r = (sr / n).toFloat() * shade(f, 0, u, v) * f.wb[0]
        val g = (sg / n).toFloat() * 0.5f * (shade(f, 1, u, v) + shade(f, 2, u, v)) * f.wb[1]
        val b = (sb / n).toFloat() * shade(f, 3, u, v) * f.wb[2]
        val y = f.yW[0] * r + f.yW[1] * g + f.yW[2] * b
        val evF = f.evFrame - cal.isoCorr(f.iso) + cal.userTrim
        return Spot(evF + log2(max(y, 1e-6f) / cal.yTarget), clip, y < floorOf(f, cal), n)
    }

    /** What a mode reads: the EV100 to expose at (before compensation), and why it may not be trustworthy. */
    class Reading(val ev: Float, val mode: Mode, val valid: Boolean, val note: String = "",
                  /** the metered region clipped: the true value is brighter - re-meter darker */
                  val needDarker: Boolean = false,
                  /** the metered region sank into noise - re-meter brighter */
                  val needBrighter: Boolean = false)

    /** Spot / tap position in grid uv and the spot radius in grid cells; faces as uv rectangles (l, t, r, b). */
    class Where(val u: Float = 0.5f, val v: Float = 0.5f, val spotCells: Float = 2f, val faces: List<FloatArray> = emptyList())

    private fun lin(ev: Float) = 2.0.pow(ev.toDouble())

    /** Reduce [g] to one EV100 by [mode]. [spot] (full-resolution spot measurement) replaces the grid's in SPOT mode. */
    fun read(g: Grid, mode: Mode, at: Where = Where(), spot: Spot? = null): Reading {
        val valid = g.flags.count { it == OK }
        if (mode == Mode.SPOT && spot != null && !spot.ev.isNaN()) {
            return Reading(spot.ev, mode, !spot.clipped && !spot.noisy,
                when { spot.clipped -> "spot clipped: brighter than this"; spot.noisy -> "spot too dark for this exposure"; else -> "" },
                needDarker = spot.clipped, needBrighter = spot.noisy && !spot.clipped)
        }
        if (valid < GW * GH / 50) return Reading(Float.NaN, mode, false, "too few valid cells (${valid * 100 / (GW * GH)}%)",
            needDarker = g.clippedFrac > 0.5f, needBrighter = g.clippedFrac <= 0.5f)
        return when (mode) {
            Mode.AVERAGE, Mode.CENTER, Mode.SPOT -> {
                val sigma = 0.2f * GH
                val cu = at.u * GW; val cv = at.v * GH; val rs = at.spotCells
                var sw = 0.0; var sl = 0.0; var anyClip = false; var anyNoisy = false; var inSpot = 0
                for (y in 0 until GH) for (x in 0 until GW) {
                    val i = y * GW + x
                    val w = when (mode) {
                        Mode.AVERAGE -> 1.0
                        Mode.CENTER -> { val dx = x + 0.5f - GW / 2f; val dy = y + 0.5f - GH / 2f; 0.25 + exp(-(dx * dx + dy * dy) / (2.0 * sigma * sigma)) }
                        else -> { val dx = x + 0.5f - cu; val dy = y + 0.5f - cv; if (dx * dx + dy * dy <= rs * rs) 1.0 else 0.0 }
                    }
                    if (w <= 0.0) continue
                    if (mode == Mode.SPOT) { inSpot++; if (g.flags[i] == CLIPPED) anyClip = true; if (g.flags[i] == NOISY) anyNoisy = true }
                    if (g.flags[i] != OK) continue
                    sw += w; sl += w * lin(g.ev[i])
                }
                if (sw <= 0.0) Reading(Float.NaN, mode, false, if (anyClip) "spot clipped" else "spot too dark", needDarker = anyClip, needBrighter = !anyClip)
                else Reading(log2(sl / sw).toFloat(), mode, !(mode == Mode.SPOT && (anyClip || anyNoisy)),
                    if (mode == Mode.SPOT && anyClip) "part of the spot clipped" else "", needDarker = mode == Mode.SPOT && anyClip)
            }
            Mode.ETTR -> ettr(g)
            Mode.MATRIX -> matrix(g, at)
        }
    }

    /** EV100 of the 99.5th percentile of the valid (and clipped: lower bounds) cells, and the ETTR setting from it. */
    fun ettr(g: Grid): Reading {
        var n = 0
        val vals = FloatArray(GW * GH)
        for (i in g.ev.indices) if (g.flags[i] != NOISY) vals[n++] = g.ev[i]
        if (n < GW * GH / 50) return Reading(Float.NaN, Mode.ETTR, false, "frame too dark: brighter", needBrighter = true)
        java.util.Arrays.sort(vals, 0, n)
        val p = vals[((n - 1) * 0.995).roundToInt()]
        // a clipped cell among the brightest 0.5%: its EV is only a lower bound, so the percentile is too
        var clipped = false
        for (i in g.ev.indices) if (g.flags[i] == CLIPPED && g.ev[i] >= p) { clipped = true; break }
        val set = p - log2(Y_MAX_ETTR / g.yTarget)
        return Reading(set, Mode.ETTR, !clipped, if (clipped) "brightest cells clipped: re-metering darker" else "", needDarker = clipped)
    }

    /**
     * Matrix (starting heuristics from the design doc): 8 x 6 zones, each its cells' mean EV; base = weighted mean
     * (edge 1, centre 2, tap 8, faces 8) of zones not more than 5 stops above the median (point lights); +0.7 EV of
     * exposure for bright, flat scenes (snow, sand); halfway to ETTR if over 10% of valid cells would clip.
     */
    fun matrix(g: Grid, at: Where): Reading {
        val zw = GW / 8; val zh = GH / 6
        val zone = FloatArray(48) { Float.NaN }
        for (zy in 0 until 6) for (zx in 0 until 8) {
            var s = 0.0; var n = 0
            for (y in zy * zh until (zy + 1) * zh) for (x in zx * zw until (zx + 1) * zw) { val i = y * GW + x; if (g.flags[i] == OK) { s += g.ev[i]; n++ } }
            if (n >= zw * zh / 4) zone[zy * 8 + zx] = (s / n).toFloat()
        }
        val ok = zone.filter { !it.isNaN() }.sorted()
        if (ok.size < 6) return Reading(Float.NaN, Mode.MATRIX, false, "too few valid zones")
        val med = ok[ok.size / 2]
        val tz = (at.v * 6).toInt().coerceIn(0, 5) * 8 + (at.u * 8).toInt().coerceIn(0, 7)
        var sw = 0.0; var se = 0.0
        for (i in 0 until 48) {
            val e = zone[i]; if (e.isNaN() || e > med + 5f) continue
            val zx = i % 8; val zy = i / 8
            var w = if (zx == 0 || zx == 7 || zy == 0 || zy == 5) 1.0 else 2.0
            if (i == tz) w = 8.0
            val zu0 = zx / 8f; val zu1 = (zx + 1) / 8f; val zv0 = zy / 6f; val zv1 = (zy + 1) / 6f
            if (at.faces.any { it[0] < zu1 && it[2] > zu0 && it[1] < zv1 && it[3] > zv0 }) w = 8.0
            sw += w; se += w * e
        }
        var base = (se / sw).toFloat()
        val notes = ArrayList<String>()
        if (base > 14.5f && ok.last() - ok.first() < 4f) { base -= 0.7f; notes += "bright scene +0.7" }
        // a cell clips when Y_target * 2^(EV - base) >= 1
        val clipAt = base + log2(1f / g.yTarget)
        val valid = g.flags.count { it == OK }
        val wouldClip = g.ev.indices.count { g.flags[it] == CLIPPED || (g.flags[it] == OK && g.ev[it] >= clipAt) }
        if (wouldClip > 0.10f * (valid + g.flags.count { it == CLIPPED })) {
            val e = ettr(g)
            if (!e.ev.isNaN() && e.ev > base) { base += 0.5f * (e.ev - base); notes += "highlight guard" }
        }
        return Reading(base, Mode.MATRIX, true, notes.joinToString(" · "))
    }

    /** Zone-system placement of a point at [evPoint] when exposing at [evSet] (V = middle grey), in 1/3 steps. */
    fun zone(evPoint: Float, evSet: Float): Float = (Math.round((5f + evPoint - evSet) * 3f) / 3f)

    /** Spot radius in sensor pixels for a cone of [deg] degrees: r = f tan(angle / 2) / pixel pitch. */
    fun spotRadiusPx(deg: Float, focalMm: Float, pitchMm: Float): Float = (focalMm * tan(Math.toRadians(deg / 2.0)) / pitchMm).toFloat()
    fun spotAngleDeg(rPx: Float, focalMm: Float, pitchMm: Float): Float = Math.toDegrees(2.0 * atan(rPx * pitchMm / focalMm.toDouble())).toFloat()

    // ------------------------------------------------------------------------------------------- driving exposure

    class Limits(val isoMin: Int, val isoMax: Int, val analogMax: Int, val tMinNs: Long, val tMaxNs: Long)
    class Exposure(val tNs: Long, val iso: Int, val ev: Float, val shortStops: Float, val note: String)

    /**
     * Shutter and ISO at aperture [n] for [evSet] (= metered - compensation): base ISO first; if t is longer than the
     * handheld limit raise ISO to fit, up to the analog maximum (above it the RAW underexposes and is lifted later);
     * clamp t; under mains light ([flickerHz] 50 / 60) round t to whole half-periods of the light when it is longer.
     * [shortStops]: how far under the target the result is (analog limit / shutter range).
     */
    fun solve(evSet: Float, n: Float, lim: Limits, handheldS: Float, flickerHz: Int = 0): Exposure {
        val notes = ArrayList<String>()
        fun tFor(iso: Double) = n * n / (2.0.pow(evSet.toDouble()) * iso / 100.0)
        var iso = lim.isoMin.toDouble()
        var t = tFor(iso)
        if (t > handheldS) {
            iso = min(lim.analogMax.toDouble(), lim.isoMin * t / handheldS)
            t = tFor(iso)
            if (t > handheldS) { t = handheldS.toDouble(); notes += "above analog ISO: RAW underexposed" }
        }
        val tMin = lim.tMinNs * 1e-9; val tMax = lim.tMaxNs * 1e-9
        if (t < tMin) { t = tMin; notes += "shortest shutter" }
        if (t > tMax) { t = tMax; notes += "longest shutter" }
        if (flickerHz > 0) {
            val p = 1.0 / (2 * flickerHz)            // light flickers at twice the mains frequency
            if (t >= p) {
                val tr = max(p, floor(t / p + 0.5) * p)
                // keep the exposure with ISO where it can
                val isoR = (iso * t / tr).coerceIn(lim.isoMin.toDouble(), lim.analogMax.toDouble())
                iso = isoR; t = tr; notes += "flicker ${flickerHz} Hz"
            }
        }
        val got = log2(n * n / t) - log2(iso / 100.0)     // EV100 the settings expose for
        return Exposure((t * 1e9).toLong(), iso.roundToInt(), got.toFloat(), (got - evSet).toFloat().coerceAtLeast(0f), notes.joinToString(" · "))
    }

    /** Equivalent settings at the fixed aperture: shutter for each 1/3-stop ISO from base to the analog maximum. */
    fun strip(evSet: Float, n: Float, lim: Limits): List<Pair<Int, Double>> {
        val out = ArrayList<Pair<Int, Double>>()
        var k = 0
        while (true) {
            val iso = lim.isoMin * 2.0.pow(k / 3.0)
            if (iso > lim.analogMax * 1.01) break
            val shown = iso.roundToInt()                 // the shutter for the ISO shown, so each pair is exact
            out += shown to n * n / (2.0.pow(evSet.toDouble()) * shown / 100.0)
            k++
        }
        return out
    }

    /** Aperture / shutter pairs for another camera at [iso] with [nd] stops of ND; film reciprocity Tc = Tm^P past 1 s. */
    fun external(evSet: Float, iso: Int, nd: Float, p: Float): List<Triple<Float, Double, Double>> =
        listOf(1.4f, 2f, 2.8f, 4f, 5.6f, 8f, 11f, 16f, 22f).map { n ->
            val t = n * n / (2.0.pow(evSet.toDouble()) * iso / 100.0) * 2.0.pow(nd.toDouble())
            Triple(n, t, if (t > 1.0) t.pow(p.toDouble()) else t)
        }

    /** RAW render gain: puts a surface at [evRender] at 0.18 scene-linear in a frame exposed for [evCapture]. */
    fun renderGain(evRender: Float, evCapture: Float, yTarget: Float): Float = (0.18 / (yTarget * 2.0.pow((evRender - evCapture).toDouble()))).toFloat()

    /** Illuminance (lux) an incident reading of [ev100] stands for: E = C / 100 * 2^EV100. */
    fun lux(ev100: Float): Float = (C_INCIDENT / 100.0 * 2.0.pow(ev100.toDouble())).toFloat()
    fun luminance(ev100: Float): Float = (K / 100.0 * 2.0.pow(ev100.toDouble())).toFloat()

    // ------------------------------------------------------------------------------------------- calibration

    /** One calibration frame: the gray card's Y, the frame's EV and whether it was clipped / in the noise. */
    class CalSample(val y: Float, val evFrame: Float, val iso: Int, val ok: Boolean, val gMean: Float = 0f, val gVar: Float = 0f)

    // ---- self-calibration: the sensor counts photons, so its shot noise is an absolute reference.
    // A metered surface puts H = q K / S lux s on the sensor (ISO 2720, q = 0.65 for the lens); a green pixel of area A
    // collects H A eta electrons; full scale holds 1 / k electrons, where k is the shot-noise slope of the normalised
    // signal (variance = k x) at that ISO. So Y_target = q K A eta k / S, with no external light meter.
    const val Q_LENS = 0.65f
    /** Electrons per lux-second per um^2 in the green channel: integrated for a BSI green pixel (peak QE ~0.75, ~100 nm
     *  wide, IR-cut 0.95) under 3200-5500 K light: 2300-2900; +-20% with the QE assumed (no vendor publishes it). */
    const val ETA_GREEN = 2600f

    fun yTargetFromNoise(k: Float, iso: Int, pitchUm: Float): Float = Q_LENS * K * pitchUm * pitchUm * ETA_GREEN * k / iso

    /** Green samples of a square patch: mean level and noise variance (0..1 units) from same-colour neighbours 2 and 4
     *  px apart (half the mean squared difference: scene gradients and fixed offsets drop out). */
    class Patch(val mean: Float, val varD2: Float, val varD4: Float, val pairs: Int, val clipped: Boolean)

    fun greenPatch(f: Frame, u: Float, v: Float, halfPx: Int): Patch {
        val col = cfaColours(f.cfa)
        val p = col.indexOf(1); val ox = p and 1; val oy = p shr 1          // the green on the red row
        val range = max(1f, f.white - f.black[p]); val clipLv = f.black[p] + CLIP * (f.white - f.black[p])
        val x0 = (((u * f.w).toInt() - halfPx).coerceIn(0, f.w - 8) / 2) * 2 + ox; val x1 = min(f.w - 6, (u * f.w).toInt() + halfPx)
        val y0 = (((v * f.h).toInt() - halfPx).coerceIn(0, f.h - 2) / 2) * 2 + oy; val y1 = min(f.h - 1, (v * f.h).toInt() + halfPx)
        var s = 0.0; var s2 = 0.0; var s4 = 0.0; var n = 0; var clip = false
        var y = y0
        while (y < y1) {
            var x = x0
            while (x < x1) {
                val a = f.px.at(x, y); val b = f.px.at(x + 2, y); val c = f.px.at(x + 4, y)
                if (a >= clipLv || b >= clipLv || c >= clipLv) clip = true
                val na = (a - f.black[p]) / range; val nb = (b - f.black[p]) / range; val nc = (c - f.black[p]) / range
                s += na; s2 += (na - nb) * (na - nb); s4 += (na - nc) * (na - nc); n++
                x += 6
            }
            y += 2
        }
        if (n == 0) return Patch(0f, 0f, 0f, 0, false)
        return Patch((s / n).toFloat(), (s2 / n / 2).toFloat(), (s4 / n / 2).toFloat(), n, clip)
    }

    /**
     * Shot-noise slope from one scene at several exposures: variance = a m + b m^2 + c (shot noise, the scene's own
     * texture - which scales with the signal squared -, read noise), least squares on relative errors with b, c >= 0.
     * Returns (a, b, c).
     */
    fun shotSlope(m: FloatArray, v: FloatArray): FloatArray {
        require(m.size == v.size && m.size >= 3) { "needs 3 or more exposures" }
        fun solve(useB: Boolean, useC: Boolean): Pair<DoubleArray, Double>? {
            val basis = { x: Double -> listOfNotNull(x, if (useB) x * x else null, if (useC) 1.0 else null).toDoubleArray() }
            val k = basis(1.0).size
            val A = Array(k) { DoubleArray(k + 1) }
            for (i in m.indices) { val w = 1.0 / (v[i].toDouble() * v[i]); val b = basis(m[i].toDouble())
                for (r in 0 until k) { for (c in 0 until k) A[r][c] += w * b[r] * b[c]; A[r][k] += w * b[r] * v[i] } }
            for (c in 0 until k) {                      // Gauss-Jordan
                val piv = (c until k).maxByOrNull { kotlin.math.abs(A[it][c]) }!!; if (kotlin.math.abs(A[piv][c]) < 1e-300) return null
                val t = A[c]; A[c] = A[piv]; A[piv] = t
                for (r in 0 until k) if (r != c) { val f = A[r][c] / A[c][c]; for (j in c..k) A[r][j] -= f * A[c][j] }
            }
            val x = DoubleArray(k) { A[it][k] / A[it][it] }
            if (x.any { it < 0 }) return null
            val full = doubleArrayOf(x[0], if (useB) x[1] else 0.0, if (useC) x[k - 1] else 0.0)
            var res = 0.0
            for (i in m.indices) { val e = (full[0] * m[i] + full[1] * m[i] * m[i] + full[2] - v[i]) / v[i]; res += e * e }
            return full to res
        }
        val best = listOf(true to true, true to false, false to true, false to false).mapNotNull { solve(it.first, it.second) }.minByOrNull { it.second }
            ?: error("no noise fit")
        return FloatArray(3) { best.first[it].toFloat() }
    }

    /**
     * Y_target from a bracket of the card around the handheld reading [evRef]: Y = Y_target 2^(EV_ref - EV_frame),
     * so each frame gives Y 2^(EV_frame - EV_ref); averaged in log over usable frames. Returns (Y_target, spread EV).
     */
    fun yTargetFrom(s: List<CalSample>, evRef: Float): Pair<Float, Float> {
        val est = s.filter { it.ok && it.y > 0f }.map { log2(it.y) + it.evFrame - evRef }
        require(est.isNotEmpty()) { "no usable frame (all clipped or too dark)" }
        val m = est.average().toFloat()
        return 2f.pow(m) to (est.max() - est.min())
    }

    /** ISO correction (EV) at a frame of [iso] given base [yTarget]: how much brighter the label's ISO records. */
    fun isoCorrFrom(s: CalSample, evRef: Float, yTarget: Float): Float = log2(s.y) + s.evFrame - evRef - log2(yTarget)

    // ------------------------------------------------------------------------------------------- formatting

    private val SHUTTERS = doubleArrayOf(30.0, 25.0, 20.0, 15.0, 13.0, 10.0, 8.0, 6.0, 5.0, 4.0, 3.2, 2.5, 2.0, 1.6, 1.3, 1.0, 0.8, 0.6, 0.5, 0.4, 0.3,
        1 / 4.0, 1 / 5.0, 1 / 6.0, 1 / 8.0, 1 / 10.0, 1 / 13.0, 1 / 15.0, 1 / 20.0, 1 / 25.0, 1 / 30.0, 1 / 40.0, 1 / 50.0, 1 / 60.0, 1 / 80.0, 1 / 100.0,
        1 / 125.0, 1 / 160.0, 1 / 200.0, 1 / 250.0, 1 / 320.0, 1 / 400.0, 1 / 500.0, 1 / 640.0, 1 / 800.0, 1 / 1000.0, 1 / 1250.0, 1 / 1600.0,
        1 / 2000.0, 1 / 2500.0, 1 / 3200.0, 1 / 4000.0, 1 / 5000.0, 1 / 6400.0, 1 / 8000.0, 1 / 10000.0, 1 / 12800.0, 1 / 16000.0)

    /** Shutter time on the nearest 1/3-stop mark, for display only (the camera gets the exact value). */
    fun fmtShutter(t: Double): String {
        if (t.isNaN() || t <= 0) return "--"
        if (t > 30.5) return "${t.roundToInt()}\""
        val s = SHUTTERS.minByOrNull { abs(ln(it / t)) }!!
        return if (s >= 0.3) (if (s >= 1) "${if (s % 1.0 == 0.0) s.toInt().toString() else s.toString()}\"" else "0.${(s * 10).roundToInt()}\"") else "1/${(1 / s).roundToInt()}"
    }
    fun fmtEv(ev: Float) = if (ev.isNaN()) "--" else String.format(java.util.Locale.US, "%.1f", ev)
}

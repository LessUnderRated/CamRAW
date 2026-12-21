package com.cameratesy.probe

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureResult
import android.media.Image
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.pow

/**
 * The camera side of [LightMeter]: which RAW frames are meter frames (tagged requests, matched by sensor timestamp so a
 * capture never receives one), joining each frame to its CaptureResult, metering it on a worker thread, the current
 * reading / exposure solution, the user's settings, the calibration bracket, and the per-camera calibration file.
 */
class Meter(private val ctx: Context, private val log: (String) -> Unit) {
    enum class Kind { METER, BRACKET, CAL }

    // ---- settings (persisted)
    private val prefs = ctx.getSharedPreferences("meter", Context.MODE_PRIVATE)
    var enabled = prefs.getBoolean("enabled", true); set(v) { field = v; save() }
    var mode = LightMeter.Mode.entries.getOrElse(prefs.getInt("mode", LightMeter.Mode.MATRIX.ordinal)) { LightMeter.Mode.MATRIX }; set(v) { field = v; save() }
    var comp = prefs.getFloat("comp", 0f); set(v) { field = (Math.round(v * 3f) / 3f).coerceIn(-3f, 3f); save() }
    /** METER: the camera exposes at the meter's solution (AE off); else the camera's own AE runs and the meter only reads. */
    var drive = prefs.getBoolean("drive", false); set(v) { field = v; save() }
    var falseColor = prefs.getBoolean("fc", false); set(v) { field = v; save() }
    var zebra = prefs.getBoolean("zebra", true); set(v) { field = v; save() }
    var saveDng = prefs.getBoolean("dng", false); set(v) { field = v; save() }
    /** RAW develop exposure from the meter (EV_render -> 0.18) instead of matching the phone's JPEG. */
    // off by default: until a lens is calibrated the meter's develop exposure is only as good as the 0.127 default, and
    // it differs from the phone's own (v0.63 made it the default: RAW shots came out ~1 EV brighter than the viewfinder)
    var rawFromMeter = prefs.getBoolean("rawMeter2", false); set(v) { field = v; save() }
    var spotDeg = prefs.getFloat("spotDeg", 1f); set(v) { field = v.coerceIn(0.5f, 10f); save() }
    var flicker = prefs.getInt("flicker", -1); set(v) { field = v; save() }        // -1 auto (camera's detection), 0 off, 50, 60
    var external = prefs.getBoolean("ext", false); set(v) { field = v; save() }
    /** The live meter as an option in RAW and HDR modes (METER mode always has it). */
    var live = prefs.getBoolean("live", false); set(v) { field = v; save() }
    var extIso = prefs.getInt("extIso", 400); set(v) { field = v; save() }
    var extNd = prefs.getFloat("extNd", 0f); set(v) { field = v; save() }
    var reciprocityP = prefs.getFloat("recipP", 1.31f); set(v) { field = v; save() }  // Ilford HP5 Plus
    private fun save() = prefs.edit().putBoolean("enabled", enabled).putInt("mode", mode.ordinal).putFloat("comp", comp).putBoolean("drive", drive)
        .putBoolean("fc", falseColor).putBoolean("zebra", zebra).putBoolean("dng", saveDng).putBoolean("rawMeter2", rawFromMeter).putFloat("spotDeg", spotDeg)
        .putInt("flicker", flicker).putBoolean("ext", external).putBoolean("live", live).putInt("extIso", extIso).putFloat("extNd", extNd).putFloat("recipP", reciprocityP).apply()

    // ---- calibration per RAW source ("camera id" or physical id), versioned JSON in the app's files
    private val calFile = File(ctx.filesDir, "meter_cal.json")
    private val cals = HashMap<String, LightMeter.Cal>().also { m ->
        try { if (calFile.exists()) JSONObject(calFile.readText()).let { o -> o.keys().forEach { k -> m[k] = LightMeter.Cal.fromJson(o.getJSONObject(k)) } } } catch (_: Throwable) {}
    }
    fun cal(key: String): LightMeter.Cal = synchronized(cals) {
        cals.getOrPut(key) { LightMeter.Cal() }.also { c ->
            // nothing measured on this phone yet: the estimate for this phone model, if there is one
            if (c.source == "default") ESTIMATES.entries.firstOrNull { android.os.Build.MODEL.startsWith(it.key) }?.value?.get(key)?.let { c.yTarget = it; c.source = "estimate" }
        }
    }
    fun saveCal() = synchronized(cals) {
        try { calFile.writeText(JSONObject().also { o -> cals.forEach { (k, v) -> o.put(k, v.toJson()) } }.toString(2)) } catch (t: Throwable) { log("meter calibration not saved: ${t.message}") }
    }

    // ---- live state (written by the worker, read by UI / camera)
    class State(
        val grid: LightMeter.Grid?, val reading: LightMeter.Reading?, val evMetered: Float, val evSet: Float, val evRender: Float,
        val solved: LightMeter.Exposure?, val spot: LightMeter.Spot?, val camKey: String, val ae: Boolean, val note: String,
        val evCapture: Float, val yTarget: Float, val spotCells: Float,
    )
    @Volatile var state: State? = null; private set
    @Volatile var locked = false
    @Volatile var lockedEv = Float.NaN
    /** Spot / tap position in sensor uv of the RAW frame. */
    @Volatile var spotU = 0.5f; @Volatile var spotV = 0.5f
    /** Saved spots: sensor uv and their EV100 when saved (absolute, so they stay valid). */
    class Saved(val u: Float, val v: Float, val ev: Float)
    val saved = java.util.concurrent.CopyOnWriteArrayList<Saved>()
    /** Re-meter request from the last frame: -2 darker, +2 brighter, 0 none (the camera adds a meter-only frame). */
    @Volatile var bracket = 0
    var onUpdate: (() -> Unit)? = null

    // ---- frame routing
    private val kinds = ConcurrentHashMap<Long, Tag>()
    private val results = ConcurrentHashMap<Long, CaptureResult>()
    private val images = ConcurrentHashMap<Long, Image>()
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "meter").apply { priority = Thread.NORM_PRIORITY - 1 } }
    @Volatile private var busy = false
    /** Meter frames metered since the stream (re)started: 0 for long means the HAL is not delivering them. */
    @Volatile var frames = 0
    @Volatile var paused = false                       // a capture is running: meter frames are dropped at once

    /** Source of the frames: characteristics, physical id (the sub-result to read), calibration key, focal / pitch. */
    class Source(val chars: CameraCharacteristics, val phys: String?, val key: String, val focalMm: Float, val pitchMm: Float, val w: Int)
    /** A meter request's tag: what it is and which lens / stream it was issued for (frames still in flight after a lens
     *  switch arrive after the new lens' source is set - metering them as the new lens read the main sensor as the tele). */
    class Tag(val kind: Kind, val src: Source?)
    @Volatile var source: Source? = null

    fun mark(ts: Long, k: Tag) { kinds[ts] = k; if (kinds.size > 64) kinds.keys.sorted().take(kinds.size - 64).forEach { kinds.remove(it) } }
    fun isMeterFrame(ts: Long) = kinds.containsKey(ts)

    /** A RAW image of a meter / calibration request (camera thread): joined to its result, metered on the worker. */
    fun onImage(img: Image) {
        val ts = img.timestamp
        if (paused && kinds[ts]?.kind != Kind.CAL) { kinds.remove(ts); img.close(); return }
        val res = results.remove(ts)
        if (res != null) submit(img, res) else { images.put(ts, img)?.close(); trim() }
    }
    fun onResult(ts: Long, res: CaptureResult) {
        val img = images.remove(ts)
        if (img != null) submit(img, res) else { results[ts] = res; trim() }
    }
    private fun trim() {
        // never keep more than one unmatched image open (the reader is shared with captures)
        if (images.size > 1) images.keys.sorted().dropLast(1).forEach { images.remove(it)?.close(); kinds.remove(it) }
        if (results.size > 8) results.keys.sorted().dropLast(8).forEach { results.remove(it) }
    }
    private fun submit(img: Image, res: CaptureResult) {
        val tag = kinds.remove(img.timestamp)
        val kind = tag?.kind ?: Kind.METER
        val src = tag?.src ?: source
        if (src == null || (kind != Kind.CAL && busy)) { img.close(); return }      // still working on the previous one: skip
        if (img.width != src.w) { img.close(); return }                            // not this lens' stream
        busy = true
        worker.execute {
            try { process(img, res, src, kind) } catch (t: Throwable) { log("meter frame failed: ${t.message}") }
            finally { try { img.close() } catch (_: Throwable) {}; busy = false }
        }
    }

    /** The frame as the meter reads it, from the RAW image and its result (dynamic black / white, shading map, WB). */
    private fun frameOf(img: Image, res0: CaptureResult, src: Source): LightMeter.Frame {
        val c = src.chars
        val res = src.phys?.let { (res0 as? android.hardware.camera2.TotalCaptureResult)?.physicalCameraResults?.get(it) } ?: res0
        val pl = img.planes[0]; val buf = pl.buffer.order(java.nio.ByteOrder.nativeOrder()); val rs = pl.rowStride; val w = img.width; val h = img.height
        val px = LightMeter.Px { x, y -> buf.getShort(y * rs + 2 * x).toInt() and 0xFFFF }
        val black = res.get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL)?.takeIf { it.size == 4 }
            ?: c.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)?.let { p -> FloatArray(4) { p.getOffsetForIndex(it and 1, it shr 1).toFloat() } }
            ?: FloatArray(4) { 64f }
        val white = (res.get(CaptureResult.SENSOR_DYNAMIC_WHITE_LEVEL) ?: c.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL) ?: 1023).toFloat()
        val sm = res.get(CaptureResult.STATISTICS_LENS_SHADING_CORRECTION_MAP)
        var shading: FloatArray? = null; var mw = 0; var mh = 0
        if (sm != null && sm.columnCount >= 2 && sm.rowCount >= 2) {
            mw = sm.columnCount; mh = sm.rowCount; shading = FloatArray(mw * mh * 4)
            for (j in 0 until mh) for (i in 0 until mw) for (ch in 0 until 4) shading[(j * mw + i) * 4 + ch] = sm.getGainFactor(ch, i, j)
        }
        val applied = c.get(CameraCharacteristics.SENSOR_INFO_LENS_SHADING_APPLIED) == true
        val neutral = res.get(CaptureResult.SENSOR_NEUTRAL_COLOR_POINT)?.map { it.toFloat() }
        val wb = if (neutral != null && neutral.size == 3 && neutral.all { it > 0f }) floatArrayOf(neutral[1] / neutral[0], 1f, neutral[1] / neutral[2])
            else res.get(CaptureResult.COLOR_CORRECTION_GAINS)?.let { g -> floatArrayOf(g.red / g.greenEven, 1f, g.blue / g.greenEven) } ?: floatArrayOf(1f, 1f, 1f)
        val fm = c.get(CameraCharacteristics.SENSOR_FORWARD_MATRIX1)
        // Y row of the forward matrix (white-balanced camera RGB -> XYZ D50); Rec.709 weights only if there is none
        val yW = fm?.let { m -> floatArrayOf(m.getElement(0, 1).toFloat(), m.getElement(1, 1).toFloat(), m.getElement(2, 1).toFloat()) }
            ?.takeIf { it.sum() > 0.5f } ?: floatArrayOf(0.2126f, 0.7152f, 0.0722f)
        val noise = res.get(CaptureResult.SENSOR_NOISE_PROFILE)?.takeIf { it.isNotEmpty() }?.map { it.second }?.average()?.toFloat() ?: 0f
        val n = res.get(CaptureResult.LENS_APERTURE) ?: c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)?.firstOrNull() ?: 1.8f
        return LightMeter.Frame(w, h, px, c.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT) ?: 0, black, white,
            shading, mw, mh, applied, wb, yW, res.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 1L, res.get(CaptureResult.SENSOR_SENSITIVITY) ?: 100, n,
            noise = noise)          // the profile's offset term is already a variance of the 0..1 (black..white) signal
    }

    /** Limits for the solver, from the frame's camera. */
    fun limits(c: CameraCharacteristics): LightMeter.Limits {
        val iso = c.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
        val t = c.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
        val lo = iso?.lower ?: 50; val hi = iso?.upper ?: 3200
        return LightMeter.Limits(lo, hi, (c.get(CameraCharacteristics.SENSOR_MAX_ANALOG_SENSITIVITY) ?: hi).coerceIn(lo, hi), t?.lower ?: 10_000L, t?.upper ?: 1_000_000_000L)
    }
    fun handheld(c: CameraCharacteristics): Float =
        if (c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)?.contains(CaptureResult.LENS_OPTICAL_STABILIZATION_MODE_ON) == true) 1 / 15f else 1 / 30f
    @Volatile var sceneFlicker = 0                      // from STATISTICS_SCENE_FLICKER: 0 none / unknown, 50, 60

    private fun process(img: Image, res: CaptureResult, src: Source, kind: Kind) {
        val t0 = System.nanoTime()
        frames++
        val f = frameOf(img, res, src)
        dump(src, res, f)
        if (kind == Kind.CAL) { calFrame(f, src); return }
        val cal = cal(src.key)
        val g = LightMeter.grid(f, cal)
        // spot: a fixed angle (1 degree like a handheld spot meter) whatever the lens - more pixels on the tele
        val rPx = LightMeter.spotRadiusPx(spotDeg, src.focalMm, src.pitchMm)
        val sp = LightMeter.spot(f, cal, spotU, spotV, rPx)
        img.close()
        val spotCells = rPx / (f.w.toFloat() / LightMeter.GW)
        val where = LightMeter.Where(spotU, spotV, max(1f, spotCells))
        val r = LightMeter.read(g, mode, where, sp)
        // ETTR: the capture exposure protects highlights; compensation moves only where grey renders (matrix - comp)
        val render = if (mode == LightMeter.Mode.ETTR) LightMeter.read(g, LightMeter.Mode.MATRIX, where).ev - comp else Float.NaN
        val prev = state
        // a clipped / noisy region gives no new number: keep the last good reading and ask for a bracket frame
        val metered = when {
            locked && !lockedEv.isNaN() -> lockedEv
            r.valid && !r.ev.isNaN() -> r.ev
            !r.ev.isNaN() && prev?.evMetered?.isNaN() != false -> r.ev
            else -> prev?.evMetered ?: r.ev
        }
        bracket = if (kind == Kind.BRACKET) 0 else when { r.needDarker -> -2; r.needBrighter -> 2; else -> 0 }
        val evSet = if (mode == LightMeter.Mode.ETTR) metered else metered - comp
        val evRender = if (mode == LightMeter.Mode.ETTR) (if (render.isNaN()) evSet else render) else evSet
        val lim = limits(src.chars)
        val fl = when (flicker) { -1 -> sceneFlicker; else -> flicker }
        val sol = if (evSet.isNaN()) null else LightMeter.solve(evSet, f.fNumber, lim, handheld(src.chars), fl)
        state = State(g, r, metered, evSet, evRender, sol, sp, src.key, false, r.note, g.evFrame, cal.yTarget, spotCells)
        if ((System.nanoTime() - t0) > 60_000_000L) log(String.format(Locale.US, "meter pass %.1f ms", (System.nanoTime() - t0) / 1e6))
        onUpdate?.invoke()
    }

    private val dumped = java.util.Collections.synchronizedSet(HashSet<String>())

    /**
     * For calibrating from a photo: once per lens, the camera facts the meter rests on; once per lens and ISO step (1/3
     * stop), that frame's black / white, noise profile (S, O: shot-noise and read-noise terms of the 0..1 signal; 1/S
     * is about the electrons at full scale) and shading / WB state.
     */
    private fun dump(src: Source, res0: CaptureResult, f: LightMeter.Frame) {
        val c = src.chars
        val res = src.phys?.let { (res0 as? android.hardware.camera2.TotalCaptureResult)?.physicalCameraResults?.get(it) } ?: res0
        if (dumped.add(src.key)) {
            val fm = c.get(CameraCharacteristics.SENSOR_FORWARD_MATRIX1)
            val fm2 = c.get(CameraCharacteristics.SENSOR_FORWARD_MATRIX2)
            fun m(x: android.hardware.camera2.params.ColorSpaceTransform?) = x?.let { t -> (0 until 9).joinToString(" ") { "%.4f".format(Locale.US, t.getElement(it % 3, it / 3).toFloat()) } } ?: "none"
            log(String.format(Locale.US, "meter lens %s · RAW %dx%d · focal %s mm · sensor %s mm · pixel array %s · f/%s · ISO %s (analog max %s) · exposure %s ns · " +
                "post-RAW boost %s · white %s · black pattern %s · shading applied %s · CFA %s · illuminants %s/%s · forward matrix 1 [%s] · 2 [%s] · OIS %s",
                src.key, f.w, f.h, c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.joinToString(), c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE),
                c.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE), c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)?.joinToString(),
                c.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE), c.get(CameraCharacteristics.SENSOR_MAX_ANALOG_SENSITIVITY),
                c.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE), c.get(CameraCharacteristics.CONTROL_POST_RAW_SENSITIVITY_BOOST_RANGE),
                c.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL), c.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN),
                c.get(CameraCharacteristics.SENSOR_INFO_LENS_SHADING_APPLIED), c.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT),
                c.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT1), c.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT2), m(fm), m(fm2),
                c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)?.joinToString()))
        }
        val step = Math.round(log2(f.iso / 100f) * 3f)
        if (dumped.add("${src.key}@$step")) {
            val np = res.get(CaptureResult.SENSOR_NOISE_PROFILE)?.joinToString(" ") { String.format(Locale.US, "(%.3e, %.3e)", it.first, it.second) } ?: "none"
            val sm = res.get(CaptureResult.STATISTICS_LENS_SHADING_CORRECTION_MAP)
            // the map's green gain at the centre and the four corners: ~1 everywhere = only a residual correction (RAW
            // already flattened), 2-4 at the corners = the full vignetting correction
            val smInfo = sm?.let { m ->
                val cx = m.columnCount / 2; val cy = m.rowCount / 2; val r = m.columnCount - 1; val b = m.rowCount - 1
                String.format(Locale.US, "%dx%d centre %.2f corners %.2f/%.2f/%.2f/%.2f", m.columnCount, m.rowCount, m.getGainFactor(1, cx, cy),
                    m.getGainFactor(1, 0, 0), m.getGainFactor(1, r, 0), m.getGainFactor(1, 0, b), m.getGainFactor(1, r, b))
            } ?: "none"
            log(String.format(Locale.US, "meter frame %s · ISO %d · %.3f ms · f/%.2f · EV %.2f · black %s · white %.0f · noise profile %s · shading map %s · neutral %s · WB %s · yW %s",
                src.key, f.iso, f.expNs / 1e6, f.fNumber, f.evFrame, f.black.joinToString("/") { "%.1f".format(Locale.US, it) }, f.white, np,
                smInfo, res.get(CaptureResult.SENSOR_NEUTRAL_COLOR_POINT)?.joinToString(),
                f.wb.joinToString("/") { "%.3f".format(Locale.US, it) }, f.yW.joinToString("/") { "%.4f".format(Locale.US, it) }))
        }
    }

    /** No RAW stream: the phone's own AE reading (the processed image's average, post-RAW boost included). */
    fun aeReading(exp: Long, iso: Int, n: Float, boost: Int, key: String, c: CameraCharacteristics) {
        if (exp <= 0 || iso <= 0) return
        val ev = log2(n * n / (exp * 1e-9f)) - log2(iso * (boost / 100f) / 100f) + cal(key).userTrim
        val metered = if (locked && !lockedEv.isNaN()) lockedEv else ev
        val evSet = metered - comp
        state = State(null, null, metered, evSet, evSet, LightMeter.solve(evSet, n, limits(c), handheld(c), if (flicker == -1) sceneFlicker else flicker),
            null, key, true, "camera AE (no RAW stream here)", ev, cal(key).yTarget, 0f)
        onUpdate?.invoke()
    }

    // ---- calibration bracket (design doc "Calibration"): gray card filling the centre, handheld spot reading EV_ref
    class CalRun(val evRef: Float, val key: String, val plan: List<Pair<Long, Int>>, val selfCal: Boolean, val pitchUm: Float, val done: (String) -> Unit) {
        val samples = ArrayList<LightMeter.CalSample>()
    }
    @Volatile var calRun: CalRun? = null

    /** Requests for the bracket: base ISO from -3 to +2 EV around [evRef], then ISO x2, x8 and the analog maximum at EV_ref. */
    fun calPlan(evRef: Float, n: Float, c: CameraCharacteristics): List<Pair<Long, Int>> {
        val lim = limits(c)
        fun t(ev: Float, iso: Int) = (n * n / (2.0.pow(ev.toDouble()) * iso / 100.0) * 1e9).toLong().coerceIn(lim.tMinNs, lim.tMaxNs)
        val base = (-3..2).map { k -> t(evRef + k, lim.isoMin) to lim.isoMin }
        val isos = listOf(lim.isoMin * 2, lim.isoMin * 8, lim.analogMax).filter { it in (lim.isoMin + 1)..lim.analogMax }.distinct()
        return base + isos.map { t(evRef, it) to it }
    }

    private fun calFrame(f: LightMeter.Frame, src: Source) {
        val run = calRun ?: return
        // a neutral calibration (Y_target 1, no corrections) gives log2(Y) = EV - EV_frame
        val neutral = LightMeter.Cal(1f)
        val sp = LightMeter.spot(f, neutral, 0.5f, 0.5f, 0.12f * f.h)
        val y = 2f.pow(sp.ev - f.evFrame)
        // photon noise of the same patch: green mean and variance (neighbour differences), for the self-calibration
        val pt = LightMeter.greenPatch(f, 0.5f, 0.5f, (0.1f * f.h).toInt())
        synchronized(run) {
            run.samples += LightMeter.CalSample(y, f.evFrame, f.iso, !sp.clipped && !pt.clipped && y > 0.004f && y < 0.95f, pt.mean, pt.varD2)
            log(String.format(Locale.US, "meter calibration frame %d/%d · ISO %d · %.2f ms · card Y %.4f%s · green mean %.5f var %.3e (4 px apart %.3e, %d pairs)", run.samples.size, run.plan.size, f.iso, f.expNs / 1e6, y,
                if (sp.clipped) " (clipped)" else "", pt.mean, pt.varD2, pt.varD4, pt.pairs))
            if (run.samples.size < run.plan.size) return
        }
        calRun = null
        val iso0 = run.plan.first().second
        val result = try {
            val base = run.samples.filter { it.iso == iso0 }
            val (ytRef, spread) = LightMeter.yTargetFrom(base, run.evRef)
            // the sensor's own photon count: shot-noise slope at base ISO from the bracket (texture and read noise fitted out)
            val fit = base.filter { it.ok && it.gMean > 0f && it.gVar > 0f }
            val noise = try { if (fit.size >= 4) LightMeter.shotSlope(fit.map { it.gMean }.toFloatArray(), fit.map { it.gVar }.toFloatArray()) else null } catch (_: Throwable) { null }
            val ytSelf = noise?.takeIf { it[0] > 0f }?.let { LightMeter.yTargetFromNoise(it[0], iso0, run.pitchUm) }
            val noiseInfo = if (noise != null && ytSelf != null) String.format(Locale.US, "photon noise: slope %.3e at ISO %d = %.0f e- at full scale (texture %.1e, read %.1e) -> Y_target %.4f",
                noise[0], iso0, 1f / noise[0], noise[1], noise[2], ytSelf) else "photon noise: no fit (needs 4 unclipped frames of a plain surface)"
            if (run.selfCal && ytSelf == null) error(noiseInfo)
            val yt = if (run.selfCal) ytSelf!! else ytRef
            val c = cal(run.key)
            c.yTarget = yt; c.spread = spread; c.measured = true; c.version++; c.source = if (run.selfCal) "self" else "reference"
            c.isoCorrection.clear(); c.isoCorrection[iso0] = 0f
            // ISO steps relative to base ISO (the same light, so independent of the absolute level)
            run.samples.filter { it.iso != iso0 && it.ok }.forEach { s -> c.isoCorrection[s.iso] = LightMeter.isoCorrFrom(s, run.evRef, ytRef) }
            saveCal()
            String.format(Locale.US, "Y_target %.4f (%s; default 0.127) · bracket spread %.2f EV%s · ISO corrections %s · %s%s", yt,
                if (run.selfCal) "from the sensor's photon noise, about ±1/3 stop" else "from your reference", spread,
                if (spread > 0.1f) " - over 0.1 EV: light not steady, or the sensor not linear" else "",
                c.isoCorrection.entries.joinToString { "${it.key}: %+.2f".format(Locale.US, it.value) }, noiseInfo,
                if (!run.selfCal && ytSelf != null) String.format(Locale.US, " (reference vs photon noise: %+.2f EV)", log2(ytRef / ytSelf)) else "")
        } catch (t: Throwable) { "calibration failed: ${t.message}" }
        log("meter calibration ${run.key}: $result")
        run.done(result)
    }

    /** Snapshot for a capture: what the DNG and the RAW develop need. */
    class Shot(val mode: LightMeter.Mode, val evRender: Float, val evMetered: Float, val comp: Float, val spotU: Float, val spotV: Float,
               val key: String, val yTarget: Float, val calVersion: Int, val calMeasured: Boolean, val ae: Boolean)
    fun shot(): Shot? = state?.takeIf { !it.evRender.isNaN() }?.let { s ->
        val c = cal(s.camKey)
        Shot(mode, s.evRender, s.evMetered, comp, spotU, spotV, s.camKey, c.yTarget, c.version, c.measured, s.ae)
    }

    /** Description JSON for the DNG (design doc "What to store with each DNG"). */
    fun describe(s: Shot, evCapture: Float): String = JSONObject().put("app", "CamRaw").put("meter", JSONObject()
        .put("mode", s.mode.name).put("evRender", s.evRender.toDouble()).put("evCapture", evCapture.toDouble()).put("evMetered", s.evMetered.toDouble())
        .put("comp", s.comp.toDouble()).put("spot", org.json.JSONArray().put(s.spotU.toDouble()).put(s.spotV.toDouble())).put("lens", s.key)
        .put("yTarget", s.yTarget.toDouble()).put("calibration", s.calVersion).put("calibrated", s.calMeasured).put("source", if (s.ae) "camera AE" else "RAW")
        .put("K", LightMeter.K.toDouble())).toString()

    /** The current lens has a measured calibration. */
    fun calibrated(): Boolean = state?.camKey?.let { cal(it).measured } ?: false
    /** Short tag for the readout: nothing when measured, else what the level rests on. */
    fun calLabel(): String = state?.camKey?.let { cal(it) }?.let { when (it.source) { "reference" -> ""; "self" -> " · self-cal"; "estimate" -> " · est."; else -> " · uncal." } } ?: ""

    /** The camera closed: drop held images and pending joins (their reader is gone). */
    fun reset() {
        images.values.forEach { try { it.close() } catch (_: Throwable) {} }; images.clear(); results.clear(); kinds.clear()
    }

    /** Run [job] once the frame being metered (if any) is done with; at once when the meter has ended. */
    fun afterFrame(job: () -> Unit) { try { worker.execute(job) } catch (_: java.util.concurrent.RejectedExecutionException) { job() } }

    fun shutdown() { worker.shutdownNow(); images.values.forEach { try { it.close() } catch (_: Throwable) {} }; images.clear() }

    companion object {
        /**
         * Y_target estimates per phone model and RAW source, used until something is measured on the phone itself.
         * Galaxy S26 (SM-S942): from the sensor's photon noise in the owner's logs - main camera slope 1.6e-6 x ISO (the
         * app's green-pair measurements at ISO 104 / 435 and the HAL's model agree within 7%; 26 ke- at full scale at
         * ISO 25, 2.0 um binned pixels) -> 0.135; tele 1.23x the main (the same paper read 0.3 EV higher on it, and its
         * measured noise slope 8.2e-6 x ISO on 1.0 um pixels gives 1.28x) -> 0.166. About +-1/3 stop (green QE assumed).
         */
        val ESTIMATES = mapOf("SM-S942" to mapOf("0" to 0.135f, "5" to 0.135f, "6" to 0.166f))

        /** EV the frame of [res] was exposed at (N, t, S of that frame). */
        fun evOf(res: CaptureResult, c: CameraCharacteristics): Float {
            val n = res.get(CaptureResult.LENS_APERTURE) ?: c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)?.firstOrNull() ?: 1.8f
            val t = (res.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: return Float.NaN) * 1e-9f
            val s = res.get(CaptureResult.SENSOR_SENSITIVITY) ?: return Float.NaN
            return log2(n * n / t) - log2(s / 100f)
        }
        fun near(a: Float, b: Float, tol: Float) = !a.isNaN() && !b.isNaN() && abs(a - b) < tol
    }
}

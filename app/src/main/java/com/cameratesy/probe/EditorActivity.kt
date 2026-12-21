package com.cameratesy.probe

import android.annotation.SuppressLint
import android.app.Activity
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.RenderEffect
import android.graphics.Shader
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.ExifInterface
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.view.GestureDetector
import android.view.Gravity
import android.view.ScaleGestureDetector
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.pow

/** Lens editor: presets + BLUR / CHROMA / SWIRL / SHAPE / LIGHT controls, tap-to-focus, hold to compare, save. */
class EditorActivity : Activity() {

    private val ui = Handler(Looper.getMainLooper())
    /** Queue [job] on the work thread. After the editor closed (work shut down) a late callback - a finished
     *  full-resolution tile, a render posted from the UI - is dropped instead of crashing (RejectedExecutionException). */
    private fun onWork(job: () -> Unit) {
        if (work.isShutdown) return
        try { work.execute(job) } catch (_: java.util.concurrent.RejectedExecutionException) {}
    }
    private val work = Executors.newSingleThreadExecutor()
    private val dp by lazy { resources.displayMetrics.density }
    private val accent = Color.rgb(255, 110, 60)

    private lateinit var lenses: List<Lens>
    private var lens: Lens? = null
    private val params = LensParams()
    private var phoneEq = 26f
    private var full: Bitmap? = null
    private var fullOrig: Bitmap? = null                 // uncropped photo
    private var depthOrig: DepthEngine.DepthMap? = null  // uncropped depth
    @Volatile private var curCrop = 1f
    private var preview: Bitmap? = null
    private var previewShown: Bitmap? = null     // what "compare" shows (the Provia rendering for a linear RAW develop)
    /** Photo is a linear RAW develop (CameraActivity RAW mode): display/depth input get the absolute Provia LUT. */
    private var linear = false
    /** the photo is a RAW develop with a colour match the COLOR MATCH slider can scale */
    @Volatile private var matchAvail = false
    @Volatile private var phoneAvail = false
    /** A merge / RAW develop is still on its way (Shared.pending); Save waits for it. */
    @Volatile private var merging = false
    private val provia by lazy { FilmSim.cpu(this, FilmSim.PROVIA, true) }
    private fun disp(b: Bitmap): Bitmap = if (linear) provia.apply(b) else b
    private var depth: DepthEngine.DepthMap? = null
    private var renderer: GlRenderer? = null
    private var focusUv = floatArrayOf(0.5f, 0.5f)
    private var lastFrame: Bitmap? = null
    private lateinit var uiRoot: FrameLayout
    private var info: InfoPanel? = null
    private var lastRenderMs = 0L
    // Adaptive quality: render every frame at full quality unless full-quality frames prove too slow.
    private val fullTaps = 288
    @Volatile private var fullMs = 0L            // last measured full-quality render time
    private fun interactiveTaps(): Int = when {
        fullMs == 0L || fullMs <= 110 -> fullTaps    // fast enough: never drop quality while dragging
        fullMs <= 220 -> 192
        else -> 144
    }
    private var comparing = false

    // views
    private lateinit var title: TextView
    private lateinit var subtitle: TextView
    private lateinit var image: ImageView
    private lateinit var fadeImg: ImageView      // the picture before a new exposure, fading out
    /** Zoomed in, the editor's 1440 px preview would be enlarged: the visible area is rendered again from the
     *  full-resolution photo at screen density and laid over it (placed by [detailRect], in preview-bitmap pixels). */
    private lateinit var detail: ImageView
    private var detailRect: RectF? = null
    companion object {
        /** save formats; the intent extra (the camera's HEIF mode) overrides the saved choice for one photo */
        const val EXTRA_SAVE_FMT = "saveFmt"
        /** TAP metering: the touched area's weight against the whole frame's, and how far it moves the exposure from the
         *  shot's (EV): the shot is developed to the phone's own brightness - what the viewfinder showed - and tapping a
         *  dark spot there brightens the viewfinder a little, not by the 4-5 EV it takes to make black grey */
        const val TAP_W = 0.75f; const val TAP_UP_EV = 1.5f; const val TAP_DOWN_EV = 3f
        /** METERING option: expose for the tapped spot of the picture itself ([tapMeter]); the default for HDR+ shots */
        const val METER_TAP = 6
        const val FMT_UHDR = "uhdr"; const val FMT_JPEG = "jpeg"; const val FMT_HEIC_HLG = "heic_hlg"; const val FMT_HEIC_SDR = "heic_sdr"
    }

    private lateinit var overlay: Overlay
    private lateinit var backdrop: ImageView
    private lateinit var spinner: ProgressBar
    private val zoomM = Matrix()          // user pinch-zoom/pan on top of the fit-to-view matrix
    private var zoomScale = 1f
    private lateinit var tabRow: LinearLayout
    private lateinit var panel: FrameLayout
    private var currentTab = "PRESET"
    private val subSel = HashMap<String, Int>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        lenses = Lens.loadAll(this)
        buildUi()
        updateHdrView()
        val uri = intent.data ?: run { finish(); return }
        phoneEq = intent.getFloatExtra("phoneEq", 0f)
        linear = intent.getBooleanExtra("linear", false)
        intent.getFloatArrayExtra("focus")?.let { if (it.size == 2) focusUv = it }
        val pend = if (intent.getBooleanExtra("pending", false)) Shared.pending else null; myPend = pend
        AppLog.log(this, "Editor open ${uri.lastPathSegment} · linear $linear · pending ${pend != null} · eq $phoneEq")
        merging = pend != null
        onWork { load(uri) }
        // queued behind load on the single work thread, so the swap always lands on a loaded editor
        pend?.whenComplete { p, _ -> onWork { swapIn(p) } }
    }

    // ------------------------------------------------------------------ loading

    private fun load(uri: Uri) {
        try {
            val (bmp, eqFromExif) = decode(uri)
            if (phoneEq <= 0f) phoneEq = eqFromExif
            full = bmp; fullOrig = bmp
            val s = 1440f / max(bmp.width, bmp.height)
            val pv = if (s < 1f) Bitmap.createScaledBitmap(bmp, (bmp.width * s).toInt(), (bmp.height * s).toInt(), true) else bmp
            preview = pv
            val shown = disp(pv); previewShown = shown
            ui.post { image.setImageBitmap(shown); applyMatrix(); setBackdrop(shown) }
            DepthEngine.warmUp(this).get()
            val d = DepthEngine.estimate(this, shown, phoneEq, params.lowLight)
            depth = d; depthOrig = d
            renderer = GlRenderer(this).also { it.linearSrc = linear; it.whiteT = srcWhiteT; it.srcWidth = bmp.width; it.setImage(pv); it.setDepth(d, pv) }
            measureNoise(bmp)
            params.focusD = d.metersAt(focusUv[0], focusUv[1]) * params.depthScale
            val fromCamera = intent.getBooleanExtra("withSettings", false)
            ui.post {
                spinner.visibility = View.GONE; overlay.invalidate()
                val start = (if (fromCamera) lenses.firstOrNull { it.id == Shared.lensId } else null)
                    ?: lenses.firstOrNull { it.id == "planar50" } ?: lenses[0]
                selectLens(start)
                if (fromCamera) Shared.params?.let { params.copyFrom(it); params.view = 0; updateTitle(); requestRender() }
                // PHONE LOOK: the last setting, on every picture (100% until changed)
                params.phoneLook = getSharedPreferences("camraw", MODE_PRIVATE).getFloat("phoneLook", 1f); requestRender()
                // HDR+: tapping the picture exposes for that spot (and focuses there), as the bracket was shot for
                if (intent.getBooleanExtra("hdrPlus", false)) { params.metering = METER_TAP; params.meterShift = 0f; if (currentTab == "LIGHT") selectTab("LIGHT") }
            }
            if (merging) setPill("Merging…")
        } catch (t: Throwable) {
            ui.post { spinner.visibility = View.GONE; Toast.makeText(this, "Failed: ${t.message}", Toast.LENGTH_LONG).show() }
        }
    }

    /** Sensor grain, measured on the full photo (a crop doesn't change it); the renderer puts it back where it blurs. */
    private fun measureNoise(bmp: Bitmap) {
        try {
            val np = NoiseProfile.estimate({ x, y, w, h, out -> bmp.getPixels(out, 0, w, x, y, w, h) }, bmp.width, bmp.height)
            renderer?.setNoise(np)
            AppLog.log(this, "Noise profile ${bmp.width}x${bmp.height}: $np")
        } catch (t: Throwable) { android.util.Log.w("CamRaw", "noise profile", t) }
    }

    /** The finished merge / RAW develop replaces the quick image; lens, settings and focus point stay. Work thread. */
    private fun swapIn(p: Shared.Pending?) {
        try {
            if (p == null || renderer == null) return
            val bmp = p.bitmap; srcWhiteT = p.whiteT; myShot = Shared.devShot?.takeIf { hdrPlusShot }
            linear = p.linear; renderer?.linearSrc = p.linear; renderer?.whiteT = srcWhiteT; renderer?.matchInv = p.matchInv; matchAvail = p.matchInv != null; renderer?.setPhone(p.phone); phoneAvail = p.phone != null
            fullOrig = bmp; full = bmp
            measureNoise(bmp)
            rebuild(bmp)
            setPill(p.note)
            // from here the shot's RAW data can be developed again: a spot tapped while it was still merging applies now
            // (cropped to the lens' field first, as the tap was made on that picture)
            try { applyCrop() } catch (t: Throwable) { AppLog.log(this, "Crop after the swap: $t") }
            merging = false
            applyMetering()
            if (tapped) ui.post { noteRefresh?.invoke() }
            AppLog.log(this, "Editor swapped in ${bmp.width}x${bmp.height} · linear ${p.linear} · ${p.note}")
        } catch (t: Throwable) { setPill("Swap failed: ${t.message}"); AppLog.log(this, "Editor swap failed: ${t.message}") }
        finally { merging = false; ui.post { requestRender(); overlay.invalidate() } }
    }

    /** Depth for [fo] (new photo or LOW LIGHT toggled) and renderer/crop state rebuilt from it. Work thread. */
    private fun rebuild(fo: Bitmap, keepDepth: Boolean = false) {
        val s = 1440f / max(fo.width, fo.height)
        val pv = if (s < 1f) Bitmap.createScaledBitmap(fo, (fo.width * s).toInt(), (fo.height * s).toInt(), true) else fo
        val shown = disp(pv)
        // the same shot developed again at another exposure: same geometry, the depth map stays
        val d = (if (keepDepth) depthOrig else null) ?: DepthEngine.estimate(this, shown, phoneEq, params.lowLight)
        depthOrig = d; depth = d; curCrop = -1f     // force applyCrop to rebuild everything
        if (LensMath.cropFactor(lens ?: return, params, phoneEq) <= 1.001f) {
            renderer?.srcWidth = fo.width; renderer?.phoneCrop = 1f; renderer?.setImage(pv); renderer?.setDepth(d, pv); preview = pv; full = fo; curCrop = 1f
            params.focusD = d.metersAt(focusUv[0], focusUv[1]) * params.depthScale
            previewShown = shown
            ui.post { if (!comparing && lastFrame == null) image.setImageBitmap(shown); setBackdrop(shown) }
        }
    }

    /** The develop's shoulder white (RawDevelop.Output.whiteT) of the picture; 1 for everything but a RAW develop. */
    @Volatile private var srcWhiteT = 1f

    private fun decode(uri: Uri): Pair<Bitmap, Float> {
        srcWhiteT = 1f
        val bytes = contentResolver.openInputStream(uri)!!.use { it.readBytes() }
        val exif = ExifInterface(bytes.inputStream())
        val eq = exif.getAttributeInt(ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM, 0).toFloat().takeIf { it > 0 } ?: 26f
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        var sample = 1
        while (max(bounds.outWidth, bounds.outHeight) / sample > 4096) sample *= 2
        var bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply {
            inSampleSize = sample; inPreferredConfig = Bitmap.Config.ARGB_8888
        })
        val rot = when (exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
            ExifInterface.ORIENTATION_ROTATE_90 -> 90f; ExifInterface.ORIENTATION_ROTATE_180 -> 180f
            ExifInterface.ORIENTATION_ROTATE_270 -> 270f; else -> 0f
        }
        if (rot != 0f) bmp = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, Matrix().apply { postRotate(rot) }, true)
        return bmp to eq
    }

    // ------------------------------------------------------------------ rendering

    private val renderLock = Object()
    private var generation = 0
    private var renderRunning = false

    private fun requestRender() {
        requestDevelop()
        if (::detail.isInitialized && detail.visibility == View.VISIBLE) ui.post { hideDetail() }
        ui.removeCallbacks(hiResJob)
        synchronized(renderLock) {
            generation++
            if (renderRunning) return
            renderRunning = true
        }
        onWork { renderLoop() }
    }

    /** Re-run Depth Pro 2 (e.g. after toggling LOW LIGHT), then rebuild crop/renderer state. */
    private fun reestimateDepth() {
        val fo = fullOrig ?: return
        spinner.visibility = View.VISIBLE
        onWork {
            try { rebuild(fo) } catch (t: Throwable) { setPill("Depth failed: ${t.message}") }
            ui.post { spinner.visibility = View.GONE; if (currentTab == "DEPTH") selectTab("DEPTH"); requestRender() }
        }
    }

    /** LENS FOV mapping: centre-crop photo + depth to the real lens' field of view (runs on the work thread). */
    private fun applyCrop() {
        val l = lens ?: return; val r = renderer ?: return; val fo = fullOrig ?: return; val dor = depthOrig ?: return
        val c = LensMath.cropFactor(l, params, phoneEq)
        if (kotlin.math.abs(c - curCrop) < 0.01f) return
        val cw = Math.round(fo.width / c); val ch = Math.round(fo.height / c)
        val fc = if (c > 1.001f) Bitmap.createBitmap(fo, (fo.width - cw) / 2, (fo.height - ch) / 2, cw, ch) else fo
        val s = 1440f / max(fc.width, fc.height)
        val pv = Bitmap.createScaledBitmap(fc, (fc.width * s).toInt(), (fc.height * s).toInt(), true)
        val dc = dor.crop(c)
        // keep the focus point on the same scene point
        val k = if (curCrop > 0f) c / curCrop else 1f   // forced rebuild: same crop, keep focus
        focusUv = floatArrayOf(((focusUv[0] - 0.5f) * k + 0.5f).coerceIn(0f, 1f), ((focusUv[1] - 0.5f) * k + 0.5f).coerceIn(0f, 1f))
        curCrop = c; full = fc; preview = pv; depth = dc; r.phoneCrop = c
        r.srcWidth = fc.width; r.setImage(pv); r.setDepth(dc, pv)
        params.focusD = dc.metersAt(focusUv[0], focusUv[1]) * params.depthScale
        val shown = disp(pv); previewShown = shown
        ui.post { image.setImageBitmap(shown); zoomScale = 1f; zoomM.reset(); hideDetail(); applyMatrix(); setBackdrop(shown) }
    }

    @Volatile private var meterRead = Float.NaN            // the scene EV the chosen metering reads (for the label)

    /** METERING: the exposure shift that puts what the chosen mode reads at middle grey, from the shot's light map. */
    private fun applyMetering() {
        val ms = Shared.meterShot; val m = params.metering
        if (m == METER_TAP) { tapMeter(); return }
        if (ms == null || m == 0) { params.meterShift = 0f; meterRead = Float.NaN; return }
        val (u, v) = sensorUv(ms.orientation, ms.crop)
        val mode = listOf(LightMeter.Mode.MATRIX, LightMeter.Mode.AVERAGE, LightMeter.Mode.CENTER, LightMeter.Mode.SPOT, LightMeter.Mode.ETTR)[(m - 1).coerceIn(0, 4)]
        val r = LightMeter.read(ms.grid, mode, LightMeter.Where(u, v, 3f))
        if (r.ev.isNaN()) { params.meterShift = 0f; meterRead = Float.NaN; return }
        meterRead = r.ev
        params.meterShift = (kotlin.math.log2(LightMeter.renderGain(r.ev, ms.evCapture, ms.grid.yTarget)) - ms.evDev).coerceIn(-5f, 5f)    // an HDR+ bracket holds ~5 EV more
    }

    /** [focusUv] (in the picture as shown: rotated upright, zoom-cropped, lens-cropped) in the whole sensor frame, 0..1. */
    private fun sensorUv(orientation: Int, crop: Float): Pair<Float, Float> {
        val c = if (curCrop > 0f) curCrop else 1f
        val nx = 0.5f + (focusUv[0] - 0.5f) / c; val ny = 0.5f + (focusUv[1] - 0.5f) / c
        val (sx, sy) = when (orientation) { 90 -> ny to (1f - nx); 270 -> (1f - ny) to nx; 180 -> (1f - nx) to (1f - ny); else -> nx to ny }
        return (0.5f + (sx - 0.5f) / crop).coerceIn(0f, 1f) to (0.5f + (sy - 0.5f) / crop).coerceIn(0f, 1f)
    }

    // ------------------------------------------------------------------ exposure after the shot = developing again
    // EXPOSURE, METERING and TAP on a RAW-based shot from the camera set the exposure the shot is developed at - the
    // merged RAW data (Shared.devShot) goes through the whole develop again, as if the picture had been taken at that
    // exposure: nothing is brightened or darkened on top of the finished picture. What no exposure changes was done once, at
    // the capture, and is still on the GPU (Shared.DevShot.gpu): only the tone map, colour denoise and output run again.
    // While the exposure keeps changing only the latest one is developed.
    private val fromShot by lazy { intent.getBooleanExtra("pending", false) }
    private var myPend: java.util.concurrent.CompletableFuture<Shared.Pending?>? = null
    private val devExec = Executors.newSingleThreadExecutor()
    private val devLock = Any()
    @Volatile private var devWant = Float.NaN        // exposure asked for (EV of the develop)
    @Volatile private var devDone = Float.NaN        // exposure of the last develop made
    @Volatile private var devShown = Float.NaN       // exposure of the picture shown
    @Volatile private var devBusy = false
    @Volatile private var devDoneFull = true          // the last develop made was full size
    private var devSmall: RawDevelop.Input? = null        // the shot at half the size, for the CPU develop
    private var devDev: RawDevelop? = null
    @Volatile private var myShot: Shared.DevShot? = null   // given up with this editor
    private var devBmp: Bitmap? = null                // the last re-developed picture (recycled when the next one is shown)

    /** Geometric mean of the frame's scene luma (RawDevelop.stats of the shot), for the frame's share in TAP metering. */
    private var frameLog: Pair<Shared.DevShot, Float>? = null
    private fun frameLogMean(ds: Shared.DevShot): Float {
        frameLog?.takeIf { it.first === ds }?.let { return it.second }
        val st = ds.stats; val n = st.size / 3; var acc = 0.0; var k = 0
        for (i in 0 until n) { val y = 0.2126f * st[i * 3] + 0.7152f * st[i * 3 + 1] + 0.0722f * st[i * 3 + 2]; if (y > 0f) { acc += kotlin.math.ln(kotlin.math.max(y, 1e-5f).toDouble()); k++ } }
        val m = if (k > 0) kotlin.math.exp(acc / k).toFloat() else 0.18f
        frameLog = ds to m
        return m
    }

    /** PHONE LOOK is kept for the next pictures (written when the dial is let go of / moved; cheap). */
    private fun savePhoneLook(v: Float) { getSharedPreferences("camraw", MODE_PRIVATE).edit().putFloat("phoneLook", v).apply() }

    /** The shot's data, when this picture is that shot's develop. */
    private fun devShotHere(): Shared.DevShot? = Shared.devShot?.takeIf { fromShot && hdrPlusShot && linear && !merging }
    /** Re-developing the RAW for exposure changes is HDR+'s; the other modes change exposure on the picture, at once. */
    private val hdrPlusShot by lazy { intent.getBooleanExtra("hdrPlus", false) }

    /** The exposure the controls ask for, developed when it differs from the picture's (cheap: on every render). */
    private fun requestDevelop() {
        val ds = devShotHere() ?: run { renderer?.exposureBaked = false; return }
        renderer?.exposureBaked = true
        if (devShown.isNaN()) { devShown = ds.ev; devDone = ds.ev }
        val want = (ds.ev + params.exposure + params.meterShift).coerceIn(ds.ev - 8f, ds.ev + 8f)
        synchronized(devLock) {
            if (!devWant.isNaN() && kotlin.math.abs(want - devWant) < 0.01f) return
            devWant = want
            if (devBusy || (kotlin.math.abs(want - devDone) < 0.01f && devDoneFull)) return
            devBusy = true
        }
        ui.post { noteRefresh?.invoke() }
        if (devExec.isShutdown) return
        try { devExec.execute { devLoop(ds) } } catch (_: java.util.concurrent.RejectedExecutionException) {}
    }

    private fun devLoop(ds: Shared.DevShot) {
        while (true) {
            val ev = synchronized(devLock) {
                val w = devWant
                if (isDestroyed || (kotlin.math.abs(w - devDone) < 0.01f && devDoneFull)) { devBusy = false; null } else w
            } ?: break
            // a new exposure: the picture at half the size first (a quarter to read back and show), cross-faded in; the full
            // one when the exposure has rested for a moment (another tap meanwhile starts over with a half-size one)
            val full = kotlin.math.abs(ev - devDone) < 0.01f
            if (full) {
                var waited = 0
                while (waited < 450 && kotlin.math.abs(devWant - ev) < 0.01f && !isDestroyed) { Thread.sleep(50); waited += 50 }
                if (kotlin.math.abs(devWant - ev) >= 0.01f) continue
            }
            try {
                val t0 = System.currentTimeMillis()
                val (bmp, wT) = developAt(ds, ev, small = !full)
                devDone = ev; devDoneFull = full
                AppLog.log(this, String.format(Locale.US, "Exposure %+.2f EV from the shot: RAW developed again at %+.2f EV (%s, %dx%d) in %d ms",
                    ev - ds.ev, ev, if (full) "full size" else "half size first", bmp.width, bmp.height, System.currentTimeMillis() - t0))
                onWork { showDevelop(bmp, wT, ev, fade = !full) }
            } catch (t: Throwable) {
                AppLog.log(this, "Developing again failed: $t")
                synchronized(devLock) { devDone = ev; devDoneFull = true; devBusy = false }
                setPill("Could not develop at that exposure (${t.message})")
                break
            }
        }
        ui.post { noteRefresh?.invoke() }
    }

    /** The shot developed at [ev]; [small]: at half the size (on the GPU the full one stays there, only to be read back). */
    private fun developAt(ds: Shared.DevShot, ev: Float, small: Boolean = false): Pair<Bitmap, Float> {
        val dev = devDev ?: RawDevelop().also { devDev = it }
        // brighter than the shot: the scene's highlights are that much further over white. The develop's limits (white
        // point it can bring into range 16, local tone map x8) were set for a normal shot - lifting a dark spot by ~6 EV
        // pushed most of the room over them and blew it out. They grow with the push: up to 1024 and x32 (s10 test RAW
        // at +6 EV: 13.8% of the picture at white -> 5.2%, as the shot itself).
        val push = kotlin.math.max(0f, ev - ds.ev)
        val maxWhite = (16f * 2f.pow(push)).coerceAtMost(1024f); val maxRatio = (8f * 2f.pow(push / 2f)).coerceIn(8f, 32f)
        val white = dev.whitePoint(ds.stats, ev, maxWhite = maxWhite)
        // brightening after the shot is gain, like a higher ISO: the noise is shown that much larger, and a camera's
        // noise reduction rises with its gain. The develop's colour-noise reduction tolerance grows with the push
        // (x1 at the shot's exposure, x2 from +3.3 EV)
        val denoise = (1f + 0.3f * push).coerceAtMost(2f)
        var out: RawDevelop.Output? = null
        if (ds.inp.w * ds.inp.h <= 20_000_000) try {
            out = Gpu.run { c ->
                check(!ds.dropped) { "the shot is gone" }
                val g = ds.gpu?.takeIf { it.usable() } ?: GpuDevelop(c, ds.inp, dev.plan(ds.inp, ds.ev, crop = ds.crop, gpuStats = true)).also { ds.gpu = it }
                if (!g.holds(ev)) g.render(dev.replan(g.plan, ev, white, maxRatio, denoise, ds.inp.ccm), ds.orientation, ds.crop)
                g.read(half = small).also { if (!small) g.dropPicture() }
            }
        } catch (t: Throwable) {
            if (ds.dropped) throw t
            AppLog.log(this, "GPU develop failed ($t) - CPU develop"); Gpu.reset(); ds.gpu = null
        }
        val o = out ?: (if (small) devSmall ?: dev.binned(ds.inp).also { devSmall = it } else ds.inp)
            .let { dev.develop(it, ev, white = white, crop = ds.crop, hdr = true, maxRatio = maxRatio, denoise = denoise) }
        var bmp = o.f16?.let { val b = LosslessImage.f16Bitmap(o.w, o.h, it); NativeMem.free(it); b } ?: Bitmap.createBitmap(o.argb, o.w, o.h, Bitmap.Config.ARGB_8888)
        if (!o.upright) {
            if (ds.crop > 1.01f) {
                val cw = (bmp.width / ds.crop).toInt(); val ch = (bmp.height / ds.crop).toInt()
                val c = Bitmap.createBitmap(bmp, (bmp.width - cw) / 2, (bmp.height - ch) / 2, cw, ch); bmp.recycle(); bmp = c
            }
            if (ds.orientation != 0) {
                val r = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, android.graphics.Matrix().apply { postRotate(ds.orientation.toFloat()) }, true)
                bmp.recycle(); bmp = r
            }
        }
        return bmp to o.whiteT
    }

    /** The picture developed at [ev] replaces the one shown; lens, settings, focus and depth stay. Work thread. */
    private fun showDevelop(bmp: Bitmap, wT: Float, ev: Float, fade: Boolean = false) {
        if (isDestroyed) { bmp.recycle(); return }
        val old = devBmp
        srcWhiteT = wT; renderer?.whiteT = wT
        fullOrig = bmp; full = bmp; devBmp = bmp
        if (fade) fadeNext = true
        rebuild(bmp, keepDepth = true)
        devShown = ev
        if (old != null && old !== bmp) old.recycle()
        if (!devBusy) measureNoise(bmp)
        requestRender()
        ui.post { noteRefresh?.invoke() }
    }

    /** Re-reads the shown option control's note (METERING's reading after a tap). UI thread. */
    private var noteRefresh: (() -> Unit)? = null

    /** The tapped spot's brightness (linear, before EXPOSURE), [tapMeter]; NaN: none yet. */
    @Volatile private var tapLuma = Float.NaN

    /**
     * TAP metering: the picture itself around the tapped point - the median brightness of a spot ~2.5% of the frame
     * across, read from the photo being edited (the RAW / HDR / HDR+ develop with all its range, highlights above white
     * included) - is put at middle grey (18%). Like a camera's tap-to-expose, after the shot; EXPOSURE stays on top as
     * compensation. Needs no light map, so it works on any photo.
     */
    @Volatile private var tapped = false
    private var noRawSaid = false
    private fun tapMeter() {
        // nothing until a tap: the picture stays as developed (also when the finished develop swaps in)
        if (!tapped) { params.meterShift = 0f; tapLuma = Float.NaN; return }
        // a shot from the camera: the spot measured in its RAW data (scene light), and the exposure set so it reads
        // middle grey - tap-to-expose, after the shot; the RAW is then developed at that exposure (requestDevelop)
        devShotHere()?.let { ds ->
            val c = if (curCrop > 0f) curCrop else 1f
            val (u, v) = sensorUv(ds.orientation, ds.crop)
            // the tapped AREA (about a tenth of the frame across, as a phone's touch-to-meter box) - a 2.5% spot read
            // one shadow, and a spot meter makes whatever it reads middle grey: a black desk mat came out grey with the
            // room 4-5 EV over. Weighted like a camera's metering with a touched region: the area 3/4, the whole frame
            // (its log-average, as average metering) 1/4; then at most 1.5 EV brighter / 3 EV darker than the shot
            // (darker recovers highlights; for more, EXPOSURE goes +-4 EV).
            val l = try { RawDevelop(1).use { it.spotLuma(ds.inp, u, v, 0.05f / (ds.crop * c)) } } catch (_: Throwable) { Float.NaN }
            if (!l.isNaN()) {
                tapLuma = l * 2f.pow(ds.ev)
                val evSpot = kotlin.math.log2(0.18f / kotlin.math.max(l, 1e-6f))
                val evFrame = kotlin.math.log2(0.18f / frameLogMean(ds))
                params.meterShift = (TAP_W * evSpot + (1f - TAP_W) * evFrame - ds.ev).coerceIn(-TAP_DOWN_EV, TAP_UP_EV)
                return
            }
        }
        // not an HDR+ shot (or its RAW data is gone): a tap doesn't change the exposure - in RAW, HDR and METER only
        // EXPOSURE does
        params.meterShift = 0f; tapLuma = Float.NaN
    }

    /** Linear luma of picture [pv] (sRGB-encoded; half floats keep values over white): median over a disc of radius [r]
     *  (share of the long side) at ([u], [v]). */
    private fun picLuma(pv: Bitmap, u: Float, v: Float, r: Float): Float {
        val cx = (u * pv.width).toInt().coerceIn(0, pv.width - 1); val cy = (v * pv.height).toInt().coerceIn(0, pv.height - 1)
        val rr = maxOf(3, (r * maxOf(pv.width, pv.height)).toInt()); val st = maxOf(1, rr / 10)
        val ys = ArrayList<Float>()
        var y = cy - rr
        while (y <= cy + rr) { var x = cx - rr
            while (x <= cx + rr) {
                if (x in 0 until pv.width && y in 0 until pv.height && (x - cx) * (x - cx) + (y - cy) * (y - cy) <= rr * rr) ys += lumaAt(pv, x, y)
                x += st }
            y += st }
        if (ys.isEmpty()) return Float.NaN
        ys.sort(); return ys[ys.size / 2]
    }
    private fun lumaAt(pv: Bitmap, x: Int, y: Int): Float {
        val c = pv.getColor(x, y)
        return 0.2126f * RawDevelop.dec(c.red()) + 0.7152f * RawDevelop.dec(c.green()) + 0.0722f * RawDevelop.dec(c.blue())
    }
    /** Log-average linear luma of [pv] on a 48 x 48 grid (cached per picture). */
    private var picLog: Pair<Bitmap, Float>? = null
    private fun picLogMean(pv: Bitmap): Float {
        picLog?.takeIf { it.first === pv }?.let { return it.second }
        var acc = 0.0; var n = 0
        for (j in 0 until 48) for (i in 0 until 48) { val l = lumaAt(pv, ((i + 0.5f) / 48 * pv.width).toInt(), ((j + 0.5f) / 48 * pv.height).toInt()); acc += kotlin.math.ln(kotlin.math.max(l, 1e-5f).toDouble()); n++ }
        val m = kotlin.math.exp(acc / n).toFloat(); picLog = pv to m
        return m
    }

    private fun meterNote(i: Int): String = when {
        i == METER_TAP && merging -> "developing the RAW… a tap now applies when it is ready"
        i == METER_TAP && devShotHere() == null -> "HDR+ shots only: here exposure changes with EXPOSURE (LIGHT tab)"
        i == METER_TAP -> if (tapLuma.isNaN()) "tap the picture: the shot is exposed for that spot"
            else if (devShotHere() != null) String.format(Locale.US, "exposed for the tapped spot: %+.1f EV from the shot%s · tap elsewhere to re-expose",
                params.meterShift, if (devBusy) " · developing…" else "")
            else String.format(Locale.US, "tapped spot at %.1f%% grey -> %+.1f EV · tap elsewhere to re-expose", tapLuma * 100, params.meterShift)
        Shared.meterShot == null && merging -> "developing the RAW…"
        Shared.meterShot == null -> "RAW, HDR, HDR+ and METER shots only (this picture has no light map)"
        i == 0 -> "as developed · matched to the phone's exposure"
        meterRead.isNaN() -> "no reading there (clipped or too dark)"
        else -> String.format(Locale.US, "%s · scene EV %.1f · %+.1f EV%s", listOf("", "matrix", "average", "centre-weighted", "spot", "highlights kept")[i], meterRead, params.meterShift,
            if (i == 4) " · tap the picture to place it" else "")
    }

    private fun renderLoop() {
        while (true) {
            try { applyCrop() } catch (t: Throwable) { setPill("Crop failed: ${t.message}") }
            val gen: Int
            synchronized(renderLock) { gen = generation }
            val r = renderer; val l = lens
            if (r == null || l == null) { synchronized(renderLock) { renderRunning = false }; return }
            try {
                val taps = interactiveTaps()
                val f = r.render(l, params.copy(), phoneEq, taps, gain = hdrView)
                lastRenderMs = f.ms
                if (taps == fullTaps && params.view == 0 && f.blurred) fullMs = f.ms
                ui.post {
                    lastFrame = f.bitmap; hiShown = false; if (!comparing) show(f.bitmap); overlay.invalidate()
                    if (taps == fullTaps && synchronized(renderLock) { generation == gen }) { scheduleDetail(); scheduleHiRes() }
                }
                renderInfo(f.bitmap, taps)
            } catch (t: Throwable) { setPill("Render error: ${t.message}") }
            synchronized(renderLock) {
                if (generation == gen) {
                    renderRunning = false
                    // idle: refine with more samples after a short pause
                    if (interactiveTaps() < fullTaps) ui.postDelayed({ refine(gen) }, 250)
                    return
                }
            }
        }
    }

    private fun refine(gen: Int) {
        synchronized(renderLock) { if (generation != gen || renderRunning) return; renderRunning = true }
        onWork {
            try {
                val r = renderer; val l = lens
                if (r != null && l != null) {
                    val f = r.render(l, params.copy(), phoneEq, fullTaps, gain = hdrView)
                    if (params.view == 0 && f.blurred) fullMs = f.ms
                    renderInfo(f.bitmap, fullTaps)
                    synchronized(renderLock) { if (generation == gen) ui.post { if (synchronized(renderLock) { generation == gen }) { lastFrame = f.bitmap; hiShown = false; if (!comparing) show(f.bitmap); scheduleDetail(); scheduleHiRes() } } }
                }
            } catch (t: Throwable) { setPill("Render error: ${t.message}") }
            finally {
                synchronized(renderLock) { renderRunning = false }
                synchronized(renderLock) { if (generation != gen) ui.post { requestRender() } }
            }
        }
    }

    private fun save() {
        if (merging) { setPill("Still merging — one moment"); return }
        if (devBusy) { setPill("Developing the new exposure — one moment"); return }
        val r = renderer ?: return; val l = lens ?: return; if (full == null) return; val pv = preview ?: return
        spinner.visibility = View.VISIBLE
        val fmt = saveFmt()
        onWork {
            // the picture as it is when the save runs (a new exposure may have been developed meanwhile)
            val f = full ?: run { ui.post { spinner.visibility = View.GONE }; return@onWork }
            try {
                r.setImage(f)
                val t0 = System.currentTimeMillis()
                // the photo, also while the DEPTH tab shows the depth map or its overlay
                // ULTRA HDR: the same JPEG plus a gain map (Android 14+): HDR screens show the highlights the SDR picture
                // compressed - the RAW develop's headroom, bright lights, bloom and flare - other viewers the plain JPEG
                val hdr = fmt != FMT_JPEG && android.os.Build.VERSION.SDK_INT >= 34
                val heicFirst = fmt == FMT_HEIC_HLG || fmt == FMT_HEIC_SDR
                var out = r.render(l, params.copy(view = 0), phoneEq, 384, strips = true, gain = hdr && !heicFirst).bitmap
                var note = ""
                if (heicFirst) {
                    val heic = try { saveHeic(r, l, out.width, out.height, if (fmt == FMT_HEIC_HLG) Heif10.Tf.HLG else Heif10.Tf.SDR) }
                        catch (t: Throwable) { AppLog.log(this, "10-bit HEIC failed: $t"); setPill("10-bit HEIC failed (${t.message}) — saving Ultra HDR JPEG instead"); null }
                    if (heic != null) {
                        r.trim(); r.setImage(preview ?: pv); ui.post { requestRender() }
                        AppLog.log(this, "Saved ${out.width}x${out.height} 10-bit HEIC $heic in ${System.currentTimeMillis() - t0} ms")
                        ui.post { spinner.visibility = View.GONE; Toast.makeText(this, "Saved 10-bit HEIC${if (fmt == FMT_HEIC_HLG) " (HLG)" else ""} to Pictures/CamRaw", Toast.LENGTH_SHORT).show() }
                        return@onWork
                    }
                    if (hdr) out = r.render(l, params.copy(view = 0), phoneEq, 384, strips = true, gain = true).bitmap
                }
                if (hdr) note = if (out.hasGainmap()) " (Ultra HDR)" else " (nothing over white: plain JPEG)"
                r.trim(); r.setImage(preview ?: pv); ui.post { requestRender() }    // the preview's buffers back (zoom detail needs them)
                val name = "CamRaw_${l.id}_${System.currentTimeMillis()}.jpg"
                val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, name); put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                    put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/CamRaw")
                })!!
                contentResolver.openOutputStream(uri)!!.use { out.compress(Bitmap.CompressFormat.JPEG, 97, it) }
                AppLog.log(this, "Saved ${out.width}x${out.height}$note in ${System.currentTimeMillis() - t0} ms")
                ui.post { spinner.visibility = View.GONE; Toast.makeText(this, "Saved$note to Pictures/CamRaw", Toast.LENGTH_SHORT).show() }
            } catch (t: Throwable) {
                ui.post { spinner.visibility = View.GONE }; setPill("Save failed: ${t.message}")
                try { r.trim(); r.setImage(preview ?: pv) } catch (_: Throwable) {}
            }
        }
    }

    /**
     * 10-BIT HEIC of the picture [r] just rendered at full size: the final pass again in half float (Heif10: P010 ->
     * HEVC Main 10 -> HEIF). Work thread. Returns the encoder note, or throws (the caller falls back to Ultra HDR JPEG).
     */
    private fun saveHeic(r: GlRenderer, l: Lens, rw: Int, rh: Int, tf: Heif10.Tf): String {
        val w = rw and 1.inv(); val h = rh and 1.inv()
        val why = StringBuilder()
        val codec = Heif10.pick(w, h, why) ?: run {
            AppLog.log(this, "10-bit HEIC: no encoder with P010 input and HEVC Main 10:\n$why")
            error("no 10-bit HEVC encoder on this phone")
        }
        AppLog.log(this, "10-bit HEIC encoders:\n$why→ ${codec.name}")
        val p010 = Heif10.P010(w, h, tf)
        val t0 = System.currentTimeMillis()
        check(r.renderHdr16 { y0, n, data -> p010.put(y0, n, rw, data) }) { "nothing rendered" }
        val t1 = System.currentTimeMillis()
        val name = "CamRaw_${l.id}_${System.currentTimeMillis()}.heic"
        val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name); put(MediaStore.Images.Media.MIME_TYPE, "image/heic")
            put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/CamRaw")
        })!!
        try {
            val note = try { contentResolver.openFileDescriptor(uri, "rw")!!.use { Heif10.write(it.fileDescriptor, p010, codec) } } finally { p010.release() }
            return "$note · convert ${t1 - t0} ms, encode ${System.currentTimeMillis() - t1} ms"
        } catch (t: Throwable) {
            try { contentResolver.delete(uri, null, null) } catch (_: Throwable) {}
            throw t
        }
    }

    /** Save format (long press on Save, or the camera's HEIF mode for this photo). */
    private fun saveFmt(): String {
        intent.getStringExtra(EXTRA_SAVE_FMT)?.let { return it }
        val sp = getSharedPreferences("camraw", MODE_PRIVATE)
        return sp.getString("saveFmt", null) ?: if (sp.getBoolean("saveHdr", android.os.Build.VERSION.SDK_INT >= 34)) FMT_UHDR else FMT_JPEG
    }

    /** The viewer shows what the save will look like on this screen: HDR (gain map on every render) for HDR formats. */
    @Volatile private var hdrView = false
    private fun updateHdrView() {
        val f = saveFmt()
        hdrView = android.os.Build.VERSION.SDK_INT >= 34 && (f == FMT_UHDR || f == FMT_HEIC_HLG)
        // per the Ultra HDR display guide, the window asks for HDR only while HDR is shown (saves power otherwise)
        window.colorMode = if (hdrView) android.content.pm.ActivityInfo.COLOR_MODE_HDR else android.content.pm.ActivityInfo.COLOR_MODE_DEFAULT
    }

    private fun saveFormatDialog() {
        val hdrOk = android.os.Build.VERSION.SDK_INT >= 34
        val fmts = listOf(FMT_UHDR, FMT_JPEG, FMT_HEIC_SDR, FMT_HEIC_HLG)
        val items = arrayOf("Ultra HDR JPEG" + (if (hdrOk) "" else " (needs Android 14)"), "JPEG",
            "10-bit HEIC", "10-bit HEIC · HLG HDR (experimental: Android shows it flat)")
        android.app.AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Save as")
            .setSingleChoiceItems(items, fmts.indexOf(saveFmt()).coerceAtLeast(0)) { d, i ->
                val f = if (fmts[i] == FMT_UHDR && !hdrOk) FMT_JPEG else fmts[i]
                getSharedPreferences("camraw", MODE_PRIVATE).edit().putString("saveFmt", f).apply()
                intent.removeExtra(EXTRA_SAVE_FMT)
                d.dismiss()
                updateHdrView(); requestRender()
                Toast.makeText(this, when (f) {
                    FMT_UHDR -> "Ultra HDR: HDR screens show the brighter highlights; a normal JPEG everywhere else"
                    FMT_HEIC_HLG -> "10-bit HLG HEIC: Android's viewers ignore the HLG tag and show it flat - for testing other viewers"
                    FMT_HEIC_SDR -> "10-bit HEIC: smoother gradients than JPEG, no HDR (use Ultra HDR JPEG for HDR)"
                    else -> "Plain JPEG" }, Toast.LENGTH_SHORT).show()
            }
            .show()
    }

    // ------------------------------------------------------------------ UI

    /** Errors only; no on-screen log. */
    private fun setPill(s: String) = ui.post { Toast.makeText(this, s, Toast.LENGTH_SHORT).show() }

    private fun updatePill() {}

    private fun setBackdrop(pv: Bitmap) {
        backdrop.setImageBitmap(Bitmap.createScaledBitmap(pv, 48, max(1, 48 * pv.height / pv.width), true))
    }

    private fun updateTitle() {
        val l = lens ?: return
        title.text = if (l.isNative) "NATIVE" else String.format(Locale.US, "%s · f/%s", l.name.uppercase(Locale.US), fmtF(params.fNumber))
        subtitle.text = if (l.isNative) "NO LENS EMULATION" else "${l.maker.uppercase(Locale.US)} · ${l.focal.toInt()}MM · ${l.format} · ${listOf("EQUIV MAG", "REAL DIST", "LENS FOV")[params.mapping]}"
    }

    private fun fmtF(f: Float) = if (f < 10f) String.format(Locale.US, "%.1f", f) else f.toInt().toString()

    private fun text(s: String, size: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
        text = s; textSize = size; setTextColor(color); if (bold) typeface = Typeface.DEFAULT_BOLD
    }

    private fun roundBg(color: Int, radius: Float, stroke: Int = 0, strokeColor: Int = 0) = GradientDrawable().apply {
        cornerRadius = radius * dp; setColor(color); if (stroke > 0) setStroke((stroke * dp).toInt(), strokeColor)
    }

    private fun buildUi() {
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        uiRoot = root
        // context-aware backdrop: the photo itself, heavily blurred and dimmed, fills every empty area
        backdrop = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            setRenderEffect(RenderEffect.createBlurEffect(90f, 90f, Shader.TileMode.CLAMP))
            colorFilter = ColorMatrixColorFilter(ColorMatrix().apply { setScale(0.5f, 0.5f, 0.5f, 1f) })
        }
        root.addView(backdrop, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(col, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))

        // top bar
        val bar = FrameLayout(this).apply { setPadding((12 * dp).toInt(), (34 * dp).toInt(), (12 * dp).toInt(), (6 * dp).toInt()) }
        val back = text("‹", 20f, Color.WHITE).apply {
            gravity = Gravity.CENTER; background = roundBg(Color.argb(90, 0, 0, 0), 20f); setOnClickListener { finish() }
        }
        bar.addView(back, FrameLayout.LayoutParams((36 * dp).toInt(), (36 * dp).toInt(), Gravity.START or Gravity.CENTER_VERTICAL))
        val titles = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL }
        title = text("", 13f, Color.WHITE, true).apply { typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD) }
        subtitle = text("", 8.5f, Color.argb(170, 255, 255, 255)).apply { typeface = Typeface.MONOSPACE; letterSpacing = 0.12f }
        titles.addView(title); titles.addView(subtitle)
        titles.setOnLongClickListener { AppLog.show(this); true }
        bar.addView(titles, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.CENTER))
        val saveBtn = text("Save", 13f, accent, true).apply {
            gravity = Gravity.CENTER; background = roundBg(Color.argb(90, 0, 0, 0), 20f); setOnClickListener { save() }
            setOnLongClickListener { saveFormatDialog(); true }
        }
        bar.addView(saveBtn, FrameLayout.LayoutParams((58 * dp).toInt(), (36 * dp).toInt(), Gravity.END or Gravity.CENTER_VERTICAL))
        col.addView(bar)

        // image (pinch to zoom, two fingers to pan, double tap to reset, tap/drag to focus, hold to compare)
        val box = FrameLayout(this)
        image = ImageView(this).apply { scaleType = ImageView.ScaleType.MATRIX }
        image.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> applyMatrix() }
        box.addView(image, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        fadeImg = ImageView(this).apply { scaleType = ImageView.ScaleType.MATRIX; visibility = View.GONE }
        box.addView(fadeImg, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        detail = ImageView(this).apply { scaleType = ImageView.ScaleType.MATRIX; visibility = View.GONE }
        box.addView(detail, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        overlay = Overlay(this)
        box.addView(overlay, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        spinner = ProgressBar(this).apply { isIndeterminate = true }
        box.addView(spinner, FrameLayout.LayoutParams((26 * dp).toInt(), (26 * dp).toInt(), Gravity.CENTER))
        col.addView(box, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))

        // tabs
        val tabScroll = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false }
        tabRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding((8 * dp).toInt(), (8 * dp).toInt(), (8 * dp).toInt(), (2 * dp).toInt()) }
        // in the order an edit goes: the lens, its exposure, then the lens' look (focus, bokeh, optics, flare), the colour,
        // and last the depth map's fixes; PRESET shows as LENS
        for (t in listOf("PRESET", "LIGHT", "FOCUS", "BOKEH", "OPTICS", "FLARE", "COLOR", "DEPTH")) {
            tabRow.addView(text(if (t == "PRESET") "LENS" else t, 12f, Color.argb(170, 255, 255, 255), true).apply {
                tag = t; setPadding((11 * dp).toInt(), (5 * dp).toInt(), (11 * dp).toInt(), (5 * dp).toInt())
                setOnClickListener { selectTab(t) }
            })
        }
        tabScroll.addView(tabRow)
        col.addView(tabScroll)

        panel = FrameLayout(this).apply { setPadding(0, (2 * dp).toInt(), 0, (16 * dp).toInt()) }
        col.addView(panel, LinearLayout.LayoutParams(MATCH_PARENT, (172 * dp).toInt()))
        setContentView(root)
        selectTab("PRESET")
    }

    private fun selectTab(t: String) {
        if (t != "DEPTH" && params.view != 0) { params.view = 0; requestRender() }
        currentTab = t
        for (i in 0 until tabRow.childCount) {
            val v = tabRow.getChildAt(i) as TextView
            val on = v.tag == t
            v.setTextColor(if (on) Color.WHITE else Color.argb(160, 255, 255, 255))
            v.background = if (on) roundBg(Color.argb(70, 255, 255, 255), 14f) else null
        }
        panel.removeAllViews()
        if (t == "PRESET") panel.addView(lensStrip()) else panel.addView(controlPanel(t))
    }

    private fun selectLens(l: Lens) {
        lens = l
        params.applyLens(l)
        updateTitle()
        if (currentTab == "PRESET") { panel.removeAllViews(); panel.addView(lensStrip()) }
        requestRender()
    }

    private val lensBitmaps = HashMap<String, Bitmap?>()
    private fun lensBitmap(id: String): Bitmap? = lensBitmaps.getOrPut(id) {
        try { assets.open("lensimg/$id.webp").use { BitmapFactory.decodeStream(it) } } catch (_: Throwable) { null }
    }

    /** Lens strip: product image, then name / focal / aperture; the selected lens sits on a soft grey panel. */
    private fun lensStrip(): View {
        val sc = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false }
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding((8 * dp).toInt(), (4 * dp).toInt(), (8 * dp).toInt(), 0) }
        var selectedView: View? = null
        for (l in lenses) {
            val on = l.id == lens?.id
            val item = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
                setPadding((4 * dp).toInt(), (8 * dp).toInt(), (4 * dp).toInt(), (8 * dp).toInt())
                background = if (on) roundBg(Color.argb(70, 255, 255, 255), 14f) else null
                setOnClickListener { selectLens(l); getSharedPreferences("camraw", MODE_PRIVATE).edit().putString("lens", l.id).apply() }   // camera default
            }
            item.addView(ImageView(this).apply {
                setImageBitmap(lensBitmap(l.id)); scaleType = ImageView.ScaleType.FIT_CENTER
            }, LinearLayout.LayoutParams((56 * dp).toInt(), (56 * dp).toInt()))
            item.addView(text(l.label, 11f, Color.WHITE, true).apply {
                gravity = Gravity.CENTER; maxLines = 1; setPadding(0, (6 * dp).toInt(), 0, (1 * dp).toInt())
            })
            item.addView(text(if (l.isNative) "phone" else "${l.focal.toInt()}mm", 10f, Color.argb(160, 255, 255, 255)).apply { gravity = Gravity.CENTER })
            item.addView(text(if (l.isNative) "—" else "f/${fmtF(l.maxF)}", 10f, Color.argb(160, 255, 255, 255)).apply { gravity = Gravity.CENTER })
            row.addView(item, LinearLayout.LayoutParams((86 * dp).toInt(), WRAP_CONTENT).apply { setMargins((1 * dp).toInt(), 0, (1 * dp).toInt(), 0) })
            if (on) selectedView = item
        }
        sc.addView(row)
        selectedView?.let { v -> sc.post { sc.scrollTo((v.left - (sc.width - v.width) / 2).coerceAtLeast(0), 0) } }
        return sc
    }

    // A control on a tab: either a slider bound to a param, a stepped slider, or a two-way toggle.
    private class Ctl(
        val label: String, val min: Float = 0f, val max: Float = 1f, val anchor: Float = 0f,
        val labels: List<String> = listOf("0", "0.25", "0.5", "0.75", "1"),
        val get: (LensParams) -> Float = { 0f }, val set: (LensParams, Float) -> Unit = { _, _ -> },
        val steps: ((Lens) -> List<Float>)? = null, val fmt: (Float) -> String = { String.format(Locale.US, "%.2f", it) },
        val options: List<String>? = null, val getOpt: (LensParams) -> Int = { 0 }, val setOpt: (LensParams, Int) -> Unit = { _, _ -> },
        val note: (Int) -> String = { "" },
    )

    private val pm5 = listOf("-1", "-0.5", "0", "+0.5", "+1")
    // One GRAIN control: below the middle it fades the photo's own grain out of the blurred areas (0 = clean blur, the sharp
    // parts keep what the sensor recorded); above it, film grain is added on top of everything.
    private val grainCtl = Ctl("GRAIN", 0f, 2f, 1f, listOf("none", "", "photo", "", "+film"), { it.grain }, { p, v -> p.grain = v },
        fmt = { if (it < 0.01f) "none · blur smooth" else if (it <= 1f) String.format(Locale.US, "photo grain %.0f%%", it * 100)
                else String.format(Locale.US, "photo grain + film %.0f%%", (it - 1f) * 100) })

    private fun controls(tab: String): List<Ctl> = when (tab) {
        // exposure first, as a develop starts (METERING: chosen after the shot from the capture's light map)
        "LIGHT" -> listOf(
            Ctl("METERING", options = listOf("PHONE", "MATRIX", "AVG", "CTR", "SPOT", "HIGH", "TAP"), getOpt = { it.metering }, setOpt = { p, i -> p.metering = i; applyMetering() },
                note = { meterNote(it) }),
            Ctl("EXPOSURE", -4f, 4f, 0f, listOf("-4", "-2", "0", "+2", "+4"), { it.exposure }, { p, v -> p.exposure = v }, fmt = { String.format(Locale.US, "%+.1f EV", it) }),
            Ctl("HIGHLIGHTS", get = { it.highlights }, set = { p, v -> p.highlights = v }),
        )
        // how strongly the background blurs (FOCUS RANGE is in DEPTH, where the depth view stays on while it's set)
        "FOCUS" -> listOf(
            Ctl("APERTURE", get = { it.fNumber }, set = { p, v -> p.fNumber = v }, steps = { LensMath.apertures(it.maxF) }, fmt = { "f/" + fmtF(it) }),
            Ctl("STRENGTH", 0f, 2f, 1f, listOf("0", "0.5", "1×", "1.5", "2×"), { it.strength }, { p, v -> p.strength = v }, fmt = { String.format(Locale.US, "%.2f×", it) }),
            Ctl("MAPPING", options = listOf("EQUIV MAG", "REAL DIST", "LENS FOV"), getOpt = { it.mapping }, setOpt = { p, i -> p.mapping = i },
                note = { listOf("phone framing · real lens blur at matching distance", "phone framing · lens format at your distance", "cropped to the lens' real field of view")[it] }),
        )
        // what the out-of-focus discs look like
        "BOKEH" -> listOf(
            Ctl("BLADES", 0f, 16f, 0f, listOf("○", "4", "8", "12", "16"), { it.blades }, { p, v -> p.blades = if (v < 2.5f) 0f else Math.round(v).toFloat() },
                fmt = { if (it < 2.5f) "round" else "${Math.round(it)} blades" }),
            Ctl("ROUNDNESS", get = { it.round }, set = { p, v -> p.round = v }),
            Ctl("ROTATION", 0f, 60f, 0f, listOf("0°", "15°", "30°", "45°", "60°"), { it.rot }, { p, v -> p.rot = v }, fmt = { "${Math.round(it)}°" }),
            // up to 2: the deepest real corner clipping (Summilux 35 FLE II, Canon 50/0.95: corner discs 20-33% of the
            // centre's area) needs more than 1
            Ctl("CAT'S EYE", 0f, 2f, 0f, listOf("0", "0.5", "1", "1.5", "2"), { it.cat }, { p, v -> p.cat = v }),
            Ctl("SWIRL", get = { it.swirl }, set = { p, v -> p.swirl = v }),
            Ctl("RIM", -1f, 1f, 0f, pm5, { it.rim }, { p, v -> p.rim = v }),
            Ctl("ONION", get = { it.onion }, set = { p, v -> p.onion = v }, fmt = { if (it < 0.01f) "none" else String.format(Locale.US, "%.2f · aspherical rings", it) }),
            Ctl("APODIZE", get = { it.apod }, set = { p, v -> p.apod = v }, fmt = { if (it < 0.01f) "hard edge" else String.format(Locale.US, "%.2f · feathered", it) }),
            Ctl("DISPERSION", get = { it.disp }, set = { p, v -> p.disp = v }),
            Ctl("SQUEEZE", 1f, 2f, 1f, listOf("1×", "1.25", "1.5", "1.75", "2×"), { it.squeeze }, { p, v -> p.squeeze = v },
                fmt = { if (it < 1.01f) "spherical" else String.format(Locale.US, "%.2f× anamorphic", it) }),
        )
        // the rest of the lens' character: glow, falloff, geometry, corners, colour fringes, glass tint
        "OPTICS" -> listOf(
            Ctl("BLOOM", get = { it.bloom }, set = { p, v -> p.bloom = v }),
            Ctl("VIGNETTE", get = { it.vignette }, set = { p, v -> p.vignette = v }),
            Ctl("DISTORTION", -3f, 3f, 0f, listOf("-3%", "pin", "0", "barrel", "+3%"), { it.distort }, { p, v -> p.distort = v },
                fmt = { if (abs(it) < 0.05f) "none" else String.format(Locale.US, "%.1f%% %s", abs(it), if (it > 0) "barrel" else "pincushion") }),
            Ctl("FIELD", get = { it.field }, set = { p, v -> p.field = v }, fmt = { String.format(Locale.US, "%.2f · corner softness", it) }),
            Ctl("ASTIGMATISM", get = { it.astig }, set = { p, v -> p.astig = v }),
            Ctl("LATERAL", -1f, 1f, 0f, pm5, { it.lateral }, { p, v -> p.lateral = v }),
            Ctl("WARMTH", -1f, 1f, 0f, listOf("cool", "", "0", "", "warm"), { it.warm }, { p, v -> p.warm = v }),
        )
        // stray light from bright sources, and what cuts it
        "FLARE" -> listOf(
            Ctl("GHOSTS", get = { it.flare }, set = { p, v -> p.flare = v }),
            Ctl("COUNT", 0f, 8f, 0f, listOf("0", "2", "4", "6", "8"), { it.ghosts }, { p, v -> p.ghosts = Math.round(v).toFloat() }, fmt = { "${Math.round(it)} reflections" }),
            Ctl("HALO", get = { it.halo }, set = { p, v -> p.halo = v }),
            Ctl("COATING", get = { it.coat }, set = { p, v -> p.coat = v }, labels = listOf("multi", "", "", "", "single"),
                fmt = { if (it < 0.5f) "multicoat · green/magenta" else "single coat · amber" }),
            Ctl("SUNSTAR", get = { it.stars }, set = { p, v -> p.stars = v }, fmt = { String.format(Locale.US, "%.2f · stronger stopped down", it) }),
            Ctl("STREAK", get = { it.streak }, set = { p, v -> p.streak = v }),
            Ctl("HAZE", get = { it.haze }, set = { p, v -> p.haze = v }),
            Ctl("HOOD", options = listOf("OFF", "ON"), getOpt = { it.hood }, setOpt = { p, i -> p.hood = i }),
            Ctl("FILTER", options = listOf("NONE", "MC UV", "SC UV", "CHEAP UV"), getOpt = { it.filter }, setOpt = { p, i -> p.filter = i }),
        )
        // the look: Fujifilm film simulations (abpy LUTs) + Color Chrome, the RAW's match to the phone JPEG, then grain
        "COLOR" -> listOf(
            Ctl("SIMULATION", get = { it.sim.toFloat() }, set = { p, v -> p.sim = Math.round(v); if (p.sim > 0 && p.simAmt < 0.05f) p.simAmt = 1f },
                steps = { FilmSim.ids.indices.map { it.toFloat() } }, labels = FilmSim.short, fmt = { FilmSim.names[Math.round(it)] }),
            Ctl("INTENSITY", get = { it.simAmt }, set = { p, v -> p.simAmt = v }, labels = listOf("0", "25", "50", "75", "100"),
                fmt = { if (params.sim == 0) "no film sim" else String.format(Locale.US, "%.0f%%", it * 100) }),
            Ctl("COLOR CHROME", get = { it.chrome }, set = { p, v -> p.chrome = v }, labels = listOf("off", "", "weak", "", "strong")),
            Ctl("CHROME BLUE", get = { it.chromeBlue }, set = { p, v -> p.chromeBlue = v }, labels = listOf("off", "", "weak", "", "strong")),
            Ctl("COLOR MATCH", 0f, 1f, 1f, listOf("pre", "", "50", "", "post"), { it.colorMatch.coerceIn(0f, 1f) }, { p, v -> p.colorMatch = v },
                fmt = { if (!matchAvail) "RAW shots only" else if (it > 0.995f) "matched"
                        else String.format(Locale.US, "%.0f%% back to pre-match · strongly changed colours only", (1f - it) * 100) }),
            Ctl("PHONE LOOK", get = { it.phoneLook }, set = { p, v -> p.phoneLook = v; savePhoneLook(v) }, labels = listOf("RAW", "25", "50", "75", "phone"),
                fmt = { if (!phoneAvail) "RAW shots only" else if (it < 0.005f) "off · RAW develop" else String.format(Locale.US, "%.0f%% of the phone's look", it * 100) }),
            grainCtl,
        )
        // fixing the depth map: each a documented knob (Adobe Lens Blur, Depth Pro 2 README, joint bilateral upsampling)
        "DEPTH" -> listOf(
            Ctl("VIEW", options = listOf("PHOTO", "DEPTH", "OVERLAY"), getOpt = { it.view }, setOpt = { p, i -> p.view = i },
                note = { listOf("rendered photo", "red near → blue far · white = in focus", "depth over photo")[it] }),
            Ctl("FOCUS RANGE", 0f, 1f, 0f, listOf("plane", "", "", "", "wide"), { it.range }, { p, v -> p.range = v },
                fmt = { if (it < 0.01f) "focal plane only" else String.format(Locale.US, "±%.0f%% sharp zone", it * 100) }),
            Ctl("FOCAL CAL", 0.7f, 1.3f, 1f, listOf("-30%", "-15%", "0", "+15%", "+30%"), { it.depthScale }, { p, v -> p.depthScale = v },
                fmt = { String.format(Locale.US, "%+.0f%% distance · focus %.2f m", (it - 1) * 100, params.focusD) }),
            Ctl("FAR CLIP", 2f, 100f, 100f, listOf("2m", "", "50m", "", "∞"), { min(it.farClip, 100f) }, { p, v -> p.farClip = if (v >= 99f) 1000f else v },
                fmt = { if (it >= 99f) "off" else String.format(Locale.US, "%.0f m", it) }),
            Ctl("EDGE SNAP", 0f, 3f, 1f, listOf("0", "", "1×", "", "3×"), { it.edges }, { p, v -> p.edges = v }, fmt = { String.format(Locale.US, "%.2f×", it) }),
            Ctl("SMOOTH", 0.5f, 2f, 1f, listOf("fine", "", "1×", "", "soft"), { it.smooth }, { p, v -> p.smooth = v }, fmt = { String.format(Locale.US, "%.2f×", it) }),
            Ctl("LOW LIGHT", options = listOf("AUTO", "OFF", "ON"), getOpt = { it.lowLight }, setOpt = { p, i -> p.lowLight = i; reestimateDepth() },
                note = { "CLAHE on the depth input · " + (if (depth?.enhanced == true) "active" else "inactive") }),
        )
        else -> emptyList()
    }

    // ------------------------------------------------------------------ effect infograph

    /** Blur radius (px of the preview's long side) at a uv of the current image, from the depth map. */
    private fun cocAt(u: Float, v: Float): Float {
        val d = depth ?: return 0f; val l = lens ?: return 0f; val pv = preview ?: return 0f
        val L = LensMath.uniforms(l, params, phoneEq, max(pv.width, pv.height))
        val x = (u * (d.w - 1)).toInt().coerceIn(0, d.w - 1); val y = (v * (d.h - 1)).toInt().coerceIn(0, d.h - 1)
        val D = min(d.uDK * params.depthScale / max(d.norm[y * d.w + x], 1e-6f), params.farClip)
        return abs(L.cocK * params.focusD * (1f / params.focusD - 1f / D))
    }

    private fun openInfo(c: Ctl) {
        val pv = preview ?: return
        info?.let { uiRoot.removeView(it) }
        val inf = EffectInfo.all[c.label] ?: EffectInfo.Info("", EffectInfo.Where.WHOLE)
        val roi = try { EffectInfo.roi(inf.where, pv, ::cocAt, renderer?.lightSources ?: emptyList(), focusUv) }
                  catch (t: Throwable) { EffectInfo.Roi(RectF(0f, 0f, 1f, 1f)) }
        val panel = InfoPanel(c, inf, roi)
        info = panel
        uiRoot.addView(panel, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        lastFrame?.let { if (roi.rect.width() >= 0.999f && roi.rect.height() >= 0.999f) panel.setImage(it) }
        requestRender()
    }

    private fun closeInfo() {
        info?.let { uiRoot.removeView(it) }; info = null
        onWork { try { renderer?.trim() } catch (_: Throwable) {} }
        selectTab(currentTab)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() { if (info != null) closeInfo() else @Suppress("DEPRECATION") super.onBackPressed() }

    /**
     * After a render (work thread): the infograph's view - the area of the full-resolution photo it zooms on, rendered
     * on its own at that density (renderCrop) with a margin for blur that reaches in from outside, then cut to the area.
     */
    private fun renderInfo(frame: Bitmap, taps: Int) {
        val panel = info ?: return; val r = renderer ?: return; val l = lens ?: return; val fo = full ?: return
        val roi = panel.roi.rect
        if (params.view != 0 || (roi.width() >= 0.999f && roi.height() >= 0.999f)) { ui.post { if (info === panel) panel.setImage(frame) }; return }
        try {
            val L = max(fo.width, fo.height).toFloat()
            val mx = 0.05f * L / fo.width; val my = 0.05f * L / fo.height
            val x0 = (max(0f, roi.left - mx) * fo.width).toInt(); val y0 = (max(0f, roi.top - my) * fo.height).toInt()
            val x1 = (min(1f, roi.right + mx) * fo.width).toInt(); val y1 = (min(1f, roi.bottom + my) * fo.height).toInt()
            var crop = Bitmap.createBitmap(fo, x0, y0, max(8, x1 - x0), max(8, y1 - y0))
            val maxPx = 1600
            if (max(crop.width, crop.height) > maxPx) {
                val k = maxPx.toFloat() / max(crop.width, crop.height)
                crop = Bitmap.createScaledBitmap(crop, max(8, (crop.width * k).toInt()), max(8, (crop.height * k).toInt()), true)
            }
            val fr = floatArrayOf(x0.toFloat() / fo.width, y0.toFloat() / fo.height, (x1 - x0).toFloat() / fo.width, (y1 - y0).toFloat() / fo.height)
            val out = r.renderCrop(l, params.copy(), phoneEq, crop, fr, taps).bitmap
            val ix0 = (((roi.left - fr[0]) / fr[2]) * out.width).toInt().coerceIn(0, out.width - 2)
            val iy0 = (((roi.top - fr[1]) / fr[3]) * out.height).toInt().coerceIn(0, out.height - 2)
            val iw = ((roi.width() / fr[2]) * out.width).toInt().coerceIn(1, out.width - ix0)
            val ih = ((roi.height() / fr[3]) * out.height).toInt().coerceIn(1, out.height - iy0)
            val inner = Bitmap.createBitmap(out, ix0, iy0, iw, ih)
            ui.post { if (info === panel) panel.setImage(inner) }
        } catch (t: Throwable) { AppLog.log(this, "Infograph render failed: ${t.message}") }
    }

    /** Full-screen infograph: the zoomed, live-rendered area, where it is on the photo, the control, the explanation. */
    private inner class InfoPanel(val c: Ctl, val inf: EffectInfo.Info, val roi: EffectInfo.Roi) : FrameLayout(this@EditorActivity) {
        private val zoom = ImageView(context).apply { scaleType = ImageView.ScaleType.FIT_CENTER; setBackgroundColor(Color.BLACK) }
        private val map = ImageView(context).apply { scaleType = ImageView.ScaleType.FIT_XY; alpha = 0.92f }
        private val valueText = text("", 12f, accent, true).apply { typeface = Typeface.MONOSPACE; gravity = Gravity.CENTER }
        fun setImage(b: Bitmap) { zoom.setImageBitmap(b) }

        init {
            setBackgroundColor(Color.argb(245, 12, 12, 14))
            isClickable = true
            val col = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; setPadding((14 * dp).toInt(), (34 * dp).toInt(), (14 * dp).toInt(), (14 * dp).toInt()) }
            val head = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            head.addView(text(c.label, 17f, Color.WHITE, true), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            head.addView(text("✕", 20f, Color.WHITE, true).apply { setPadding((16 * dp).toInt(), (4 * dp).toInt(), (6 * dp).toInt(), (4 * dp).toInt()); setOnClickListener { closeInfo() } })
            col.addView(head)
            val zoomBox = FrameLayout(context)
            zoomBox.addView(zoom, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            // where on the photo: a thumbnail with the zoomed area outlined
            preview?.let { pv ->
                val tw = 150; val th = max(1, tw * pv.height / pv.width)
                val tb = Bitmap.createScaledBitmap(pv, tw, th, true).copy(Bitmap.Config.ARGB_8888, true)
                val cv = Canvas(tb)
                cv.drawRect(roi.rect.left * tw, roi.rect.top * th, roi.rect.right * tw, roi.rect.bottom * th,
                    Paint(Paint.ANTI_ALIAS_FLAG).apply { color = accent; style = Paint.Style.STROKE; strokeWidth = 3f })
                map.setImageBitmap(tb)
                if (roi.rect.width() < 0.999f || roi.rect.height() < 0.999f)
                    zoomBox.addView(map, FrameLayout.LayoutParams((64 * dp).toInt(), (64 * dp * th / tw).toInt(), Gravity.TOP or Gravity.START).apply { setMargins((6 * dp).toInt(), (6 * dp).toInt(), 0, 0) })
            }
            col.addView(zoomBox, LinearLayout.LayoutParams(MATCH_PARENT, (resources.displayMetrics.heightPixels * 0.42f).toInt()).apply { topMargin = (10 * dp).toInt() })
            if (roi.note.isNotEmpty()) col.addView(text(roi.note, 11.5f, accent, false).apply { setPadding(0, (6 * dp).toInt(), 0, 0) })
            col.addView(valueText, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = (6 * dp).toInt() })
            if (c.options != null) {
                val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
                fun refresh() {
                    row.removeAllViews(); val cur = c.getOpt(params); valueText.text = c.note(cur)
                    for ((i, lbl) in c.options.withIndex()) row.addView(text(lbl, if (c.options.size > 6) 10f else 11.5f, if (i == cur) Color.WHITE else Color.argb(160, 255, 255, 255), true).apply {
                        gravity = Gravity.CENTER
                        background = roundBg(if (i == cur) Color.argb(70, 255, 255, 255) else Color.argb(60, 0, 0, 0), 10f, if (i == cur) 1 else 0, accent)
                        setOnClickListener { c.setOpt(params, i); updateTitle(); requestRender(); refresh() }
                    }, LinearLayout.LayoutParams(0, (36 * dp).toInt(), 1f).apply { setMargins((4 * dp).toInt(), 0, (4 * dp).toInt(), 0) })
                }
                refresh(); col.addView(row)
            } else {
                val dial = ArcDial(context).apply { title = c.label; valueText = c.fmt }
                val l = lens
                if (c.steps != null && l != null) { val st = c.steps.invoke(l); dial.setSteps(st, c.get(params), if (c.labels.size == st.size) c.labels else st.map { fmtF(it) }) }
                else dial.setRange(c.min, c.max, c.anchor, c.get(params), c.labels)
                dial.onChange = { v ->
                    c.set(params, v)
                    if (c.label == "FOCAL CAL") depth?.let { params.focusD = it.metersAt(focusUv[0], focusUv[1]) * params.depthScale }
                    updateTitle(); requestRender()
                }
                col.addView(dial, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            }
            val sc = ScrollView(context)
            sc.addView(text(inf.text, 13.5f, Color.argb(225, 255, 255, 255), false).apply { setLineSpacing(0f, 1.25f); setPadding(0, (8 * dp).toInt(), 0, (8 * dp).toInt()) })
            col.addView(sc, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
            addView(col, LayoutParams(MATCH_PARENT, MATCH_PARENT))
        }
    }

    private fun controlPanel(tab: String): View {
        val ctls = controls(tab)
        val sel = (subSel[tab] ?: 0).coerceIn(0, ctls.size - 1)
        val c = ctls[sel]
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val valueLabel = text("", 11f, accent, true).apply { typeface = Typeface.MONOSPACE; gravity = Gravity.END; setPadding(0, 0, (18 * dp).toInt(), 0) }
        col.addView(valueLabel, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        if (c.options != null) {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding((18 * dp).toInt(), (10 * dp).toInt(), (18 * dp).toInt(), (10 * dp).toInt()) }
            val cur = c.getOpt(params)
            for ((i, lbl) in c.options.withIndex()) {
                val on = i == cur
                row.addView(text(lbl, if (c.options.size > 6) 10f else 11.5f, if (on) Color.WHITE else Color.argb(160, 255, 255, 255), true).apply {
                    gravity = Gravity.CENTER
                    background = roundBg(if (on) Color.argb(70, 255, 255, 255) else Color.argb(60, 0, 0, 0), 10f, if (on) 1 else 0, accent)
                    setOnClickListener { c.setOpt(params, i); updateTitle(); requestRender(); selectTab(tab) }
                }, LinearLayout.LayoutParams(0, (36 * dp).toInt(), 1f).apply { setMargins((4 * dp).toInt(), 0, (4 * dp).toInt(), 0) })
            }
            valueLabel.text = c.note(cur)
            noteRefresh = { valueLabel.text = c.note(c.getOpt(params)) }
            col.addView(row)
        } else {
            noteRefresh = null
            val s = ArcDial(this).apply { title = c.label; valueText = c.fmt }
            val l = lens
            if (c.steps != null && l != null) {
                val st = c.steps.invoke(l)
                s.setSteps(st, c.get(params), if (c.labels.size == st.size) c.labels else st.map { fmtF(it) })
            } else s.setRange(c.min, c.max, c.anchor, c.get(params), c.labels)
            valueLabel.text = ""
            if (tab == "DEPTH" && lens?.isNative == true && params.view == 0 && c.label in setOf("FOCUS RANGE", "FOCAL CAL", "FAR CLIP"))
                valueLabel.text = "Native has no blur — pick a lens or use VIEW: DEPTH"
            s.onChange = { v ->
                c.set(params, v)
                if (c.label == "FOCAL CAL") depth?.let { params.focusD = it.metersAt(focusUv[0], focusUv[1]) * params.depthScale }
                updateTitle(); requestRender()
            }
            col.addView(s, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        val subs = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        ctls.forEachIndexed { i, k ->
            subs.addView(LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
                setPadding((10 * dp).toInt(), (2 * dp).toInt(), (10 * dp).toInt(), 0)
                addView(text(if (i == sel) k.label + "  ⓘ" else k.label, 10.5f, if (i == sel) Color.WHITE else Color.argb(150, 255, 255, 255), i == sel).apply { maxLines = 1 },
                    LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
                addView(View(this@EditorActivity).apply { setBackgroundColor(if (i == sel) accent else Color.TRANSPARENT) },
                    LinearLayout.LayoutParams((16 * dp).toInt(), (2 * dp).toInt()).apply { topMargin = (4 * dp).toInt() })
                // tap a name to pick that control; tap the picked one again (or long-press any) for its infograph
                setOnClickListener { if (i == sel) openInfo(k) else { subSel[tab] = i; selectTab(tab) } }
                setOnLongClickListener { openInfo(k); true }
            })
        }
        val subScroll = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(subs) }
        col.addView(subScroll, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { gravity = Gravity.CENTER_HORIZONTAL })
        return col
    }

    // ------------------------------------------------------------------ overlay: focus reticle, tap, hold-to-compare

    /** Fit-to-view matrix for the current bitmap. */
    private fun fitMatrix(): Matrix {
        val d = image.drawable ?: return Matrix()
        val bw = d.intrinsicWidth.toFloat(); val bh = d.intrinsicHeight.toFloat()
        if (image.width == 0 || bw <= 0) return Matrix()
        val sc = min(image.width / bw, image.height / bh)
        return Matrix().apply { setScale(sc, sc); postTranslate((image.width - bw * sc) / 2, (image.height - bh * sc) / 2) }
    }

    private fun applyMatrix() {
        val m = fitMatrix(); m.postConcat(zoomM); image.imageMatrix = m; image.invalidate(); overlay.invalidate()
        image.drawable?.let { d ->
            val inv = Matrix()
            if (d.intrinsicWidth > 0 && m.invert(inv)) {
                val c = floatArrayOf(image.width / 2f, image.height / 2f); inv.mapPoints(c)
                viewCx = (c[0] / d.intrinsicWidth).coerceIn(0f, 1f); viewCy = (c[1] / d.intrinsicHeight).coerceIn(0f, 1f)
            }
        }
        val dr = detailRect; val db = detail.drawable
        if (dr != null && db != null) {
            val dm = Matrix(); dm.setScale(dr.width() / db.intrinsicWidth, dr.height() / db.intrinsicHeight); dm.postTranslate(dr.left, dr.top)
            dm.postConcat(m); detail.imageMatrix = dm; detail.invalidate()
        }
    }

    private fun hideDetail() { detailRect = null; detail.visibility = View.GONE; detail.setImageDrawable(null) }

    // ------------------------------------------------------------------ full-resolution picture

    /*
     * FULL RESOLUTION IN THE VIEWER: once the settings rest, the picture is rendered at the photo's full resolution in
     * the background and shown instead of the 1440 px preview - so pinch-zoom and pan only move a GPU texture (instant,
     * full quality at any zoom) instead of re-rendering the zoomed area each time (SubsamplingScaleImageView-style tiles
     * would still load on demand). 12 MP ARGB is 49 MB: under the 100 MB a view may draw, within the GPU's texture size;
     * setHasMipMap gives trilinear filtering when zoomed out. It starts as the preview upscaled and is filled in
     * TILE x TILE tiles (each with a blur margin, like the zoom detail), the one nearest the view centre first, each a
     * separate job on the work thread so an edit never waits more than a tile. The Ultra HDR gain map is assembled the
     * same way. Any edit drops back to the preview until the next rest.
     */
    private var hiRes: Bitmap? = null
    private var hiGm: Bitmap? = null                  // ALPHA_8 gain map of hiRes (Ultra HDR viewing)
    private var hiGmBytes: ByteArray? = null          // its pixels, row stride = hiGm.rowBytes (work thread fills, UI uploads)
    @Volatile private var hiGen = -1                  // generation hiRes is (being) rendered for
    private var hiShown = false
    private var hiDone: BooleanArray? = null
    @Volatile private var viewCx = 0.5f; @Volatile private var viewCy = 0.5f    // view centre, photo uv (tile order)
    private val hiResJob = Runnable { startHiRes() }
    private val HI_TILE = 1024

    private fun scheduleHiRes() { ui.removeCallbacks(hiResJob); if (params.view == 0) ui.postDelayed(hiResJob, 500) }

    /** What the viewer shows for the current render: the full-resolution picture once it exists, else the preview. */
    private fun shownFrame(): Bitmap? = if (hiShown) hiRes else lastFrame

    /** Show [b] (preview, full resolution or the original): the fit matrix follows its size, the zoom stays. */
    private fun show(b: Bitmap) {
        // a new exposure arriving: the picture before it fades out over the new one (a camera's exposure settles; a
        // one-frame swap read as a snap)
        if (fadeNext && image.drawable != null && !comparing) {
            fadeNext = false
            fadeImg.animate().cancel()
            fadeImg.setImageDrawable(image.drawable); fadeImg.imageMatrix = Matrix(image.imageMatrix)
            fadeImg.alpha = 1f; fadeImg.visibility = View.VISIBLE
            fadeImg.animate().alpha(0f).setDuration(320).setInterpolator(android.view.animation.DecelerateInterpolator())
                .withEndAction { fadeImg.visibility = View.GONE; fadeImg.setImageDrawable(null) }.start()
        }
        image.setImageBitmap(b); applyMatrix()
    }
    @Volatile private var fadeNext = false

    private fun startHiRes() {
        val frame = lastFrame ?: return; val fo = full ?: return
        if (params.view != 0) return
        val gen = synchronized(renderLock) { generation }
        if (hiGen == gen) return
        hiGen = gen
        val hdr = hdrView
        onWork {
            try {
                if (synchronized(renderLock) { generation != gen } || full !== fo) return@onWork
                val w = fo.width; val h = fo.height
                // the preview's own pixels (getPixels leaves its gain map out), upscaled: the start, replaced tile by tile
                val fw = frame.width; val fh = frame.height
                val px = IntArray(fw * fh); frame.getPixels(px, 0, fw, 0, 0, fw, fh)
                val base = Bitmap.createBitmap(px, fw, fh, Bitmap.Config.ARGB_8888)
                val hr = hiRes?.takeIf { it.width == w && it.height == h && !hiShown } ?: Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                android.graphics.Canvas(hr).drawBitmap(base, null, android.graphics.Rect(0, 0, w, h), android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG))
                base.recycle()
                hr.setHasMipMap(true)
                var gm: Bitmap? = null; var gb: ByteArray? = null
                if (hdr && android.os.Build.VERSION.SDK_INT >= 34) {
                    val gw = max(1, w / 4); val gh = max(1, h / 4)
                    gm = Bitmap.createBitmap(gw, gh, Bitmap.Config.ALPHA_8)
                    frame.gainmap?.gainmapContents?.let { src -> android.graphics.Canvas(gm).drawBitmap(src, null, android.graphics.Rect(0, 0, gw, gh), android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG)) }
                    gb = ByteArray(gm.rowBytes * gh).also { gm.copyPixelsToBuffer(java.nio.ByteBuffer.wrap(it)) }
                    GlRenderer.withGainmap(hr, gm)
                }
                val tx = (w + HI_TILE - 1) / HI_TILE; val ty = (h + HI_TILE - 1) / HI_TILE
                val done = BooleanArray(tx * ty)
                ui.post {
                    if (hiGen != gen || synchronized(renderLock) { generation != gen }) return@post
                    hiRes = hr; hiGm = gm; hiGmBytes = gb; hiDone = done; hiShown = true
                    hideDetail(); if (!comparing) show(hr)
                    onWork { hiTile(gen, fo, tx, ty) }
                }
            } catch (t: Throwable) { AppLog.log(this, "Full-resolution view failed: $t") }
        }
    }

    /** One tile of the full-resolution picture - the undone one nearest the view centre - then the next as a new job. */
    private fun hiTile(gen: Int, fo: Bitmap, tx: Int, ty: Int) {
        val r = renderer; val l = lens; val done = hiDone ?: return
        if (r == null || l == null || hiGen != gen || synchronized(renderLock) { generation != gen } || full !== fo) return
        val w = fo.width; val h = fo.height
        var best = -1; var bd = Float.MAX_VALUE
        for (i in done.indices) if (!done[i]) {
            val cx = ((i % tx) + 0.5f) * HI_TILE / w - viewCx; val cy = ((i / tx) + 0.5f) * HI_TILE / h - viewCy
            val d = cx * cx * w * w + cy * cy * h * h; if (d < bd) { bd = d; best = i }
        }
        if (best < 0) { AppLog.log(this, "Full-resolution view ready: ${w}x$h in ${tx * ty} tiles"); return }
        try {
            val t0 = System.currentTimeMillis()
            val cx0 = (best % tx) * HI_TILE; val cy0 = (best / tx) * HI_TILE
            val cx1 = min(w, cx0 + HI_TILE); val cy1 = min(h, cy0 + HI_TILE)
            // a margin for blur reaching in from outside (as the zoom detail), a multiple of 4 so the gain map lines up
            val m = ((0.04f * max(w, h)).toInt() + 3) / 4 * 4
            val x0 = max(0, cx0 - m); val y0 = max(0, cy0 - m); val x1 = min(w, cx1 + m); val y1 = min(h, cy1 + m)
            val crop = Bitmap.createBitmap(fo, x0, y0, x1 - x0, y1 - y0)
            val fr = floatArrayOf(x0.toFloat() / w, y0.toFloat() / h, (x1 - x0).toFloat() / w, (y1 - y0).toFloat() / h)
            val out = r.renderCrop(l, params.copy(), phoneEq, crop, fr, fullTaps, gain = hiGm != null).bitmap
            crop.recycle()
            val cw = cx1 - cx0; val ch = cy1 - cy0
            val px = IntArray(cw * ch); out.getPixels(px, 0, cw, cx0 - x0, cy0 - y0, cw, ch)
            // the tile's gain map (1/4 resolution) into the whole one
            val gb = hiGmBytes; val gm = hiGm
            if (gb != null && gm != null && android.os.Build.VERSION.SDK_INT >= 34) {
                val tg = out.gainmap?.gainmapContents
                val gx0 = cx0 / 4; val gy0 = cy0 / 4; val gx1 = min(gm.width, cx1 / 4); val gy1 = min(gm.height, cy1 / 4)
                val stride = gm.rowBytes
                if (tg == null) { for (y in gy0 until gy1) java.util.Arrays.fill(gb, y * stride + gx0, y * stride + gx1, 0) }
                else {
                    val tb = ByteArray(tg.rowBytes * tg.height); tg.copyPixelsToBuffer(java.nio.ByteBuffer.wrap(tb))
                    val ox = (cx0 - x0) / 4; val oy = (cy0 - y0) / 4
                    for (y in gy0 until gy1) { val sy = min(tg.height - 1, oy + y - gy0)
                        for (x in gx0 until gx1) gb[y * stride + x] = tb[sy * tg.rowBytes + min(tg.width - 1, ox + x - gx0)] }
                }
            }
            out.recycle()
            val ms = System.currentTimeMillis() - t0
            ui.post {
                val hr = hiRes
                if (hiGen != gen || hr == null || synchronized(renderLock) { generation != gen }) return@post
                hr.setPixels(px, 0, cw, cx0, cy0, cw, ch)
                if (gb != null && gm != null) { gm.copyPixelsFromBuffer(java.nio.ByteBuffer.wrap(gb)); GlRenderer.withGainmap(hr, gm) }
                done[best] = true
                image.invalidate()
                onWork { hiTile(gen, fo, tx, ty) }
            }
            if (best == 0) AppLog.log(this, "Full-resolution view: first tile ${cw}x$ch in $ms ms")
        } catch (t: Throwable) { AppLog.log(this, "Full-resolution tile failed: $t") }
    }

    private val detailJob = Runnable { renderDetail() }
    /** Re-render the zoomed area at full resolution once the view and the settings have settled. */
    private fun scheduleDetail(delayMs: Long = 250) { ui.removeCallbacks(detailJob); ui.postDelayed(detailJob, delayMs) }

    private fun renderDetail() {
        val frame = lastFrame ?: return
        if (hiShown || zoomScale < 1.15f || comparing || params.view != 0) { hideDetail(); return }
        // visible area in preview-bitmap pixels
        val inv = Matrix(); if (!image.imageMatrix.invert(inv)) return
        val vis = RectF(0f, 0f, image.width.toFloat(), image.height.toFloat()).also { inv.mapRect(it) }
        if (!vis.intersect(0f, 0f, frame.width.toFloat(), frame.height.toFloat())) return
        val screenPx = RectF(vis).also { image.imageMatrix.mapRect(it) }.width()       // screen pixels across the visible area
        val uv = RectF(vis.left / frame.width, vis.top / frame.height, vis.right / frame.width, vis.bottom / frame.height)
        val pvW = frame.width; val pvH = frame.height
        val gen = synchronized(renderLock) { generation }
        val zoomAt = Matrix(image.imageMatrix)
        onWork {
            val r = renderer; val l = lens; val fo = full
            if (r == null || l == null || fo == null) return@onWork
            try {
                // the area plus a margin for blur reaching in from outside, at the photo's density but no finer than the screen
                val L = max(fo.width, fo.height).toFloat()
                val mx = 0.04f * L / fo.width; val my = 0.04f * L / fo.height
                val x0 = (max(0f, uv.left - mx) * fo.width).toInt(); val y0 = (max(0f, uv.top - my) * fo.height).toInt()
                val x1 = (min(1f, uv.right + mx) * fo.width).toInt(); val y1 = (min(1f, uv.bottom + my) * fo.height).toInt()
                var crop = Bitmap.createBitmap(fo, x0, y0, max(8, x1 - x0), max(8, y1 - y0))
                val want = screenPx * (x1 - x0) / max(1f, uv.width() * fo.width)       // screen pixels across the crop
                val k = min(1f, min(want, 2560f) / crop.width)
                if (k < 0.98f) crop = Bitmap.createScaledBitmap(crop, max(8, (crop.width * k).toInt()), max(8, (crop.height * k).toInt()), true)
                val fr = floatArrayOf(x0.toFloat() / fo.width, y0.toFloat() / fo.height, (x1 - x0).toFloat() / fo.width, (y1 - y0).toFloat() / fo.height)
                val out = r.renderCrop(l, params.copy(), phoneEq, crop, fr, fullTaps, gain = hdrView).bitmap
                val rect = RectF(fr[0] * pvW, fr[1] * pvH, (fr[0] + fr[2]) * pvW, (fr[1] + fr[3]) * pvH)
                ui.post {
                    val same = synchronized(renderLock) { generation == gen }
                    if (!same || comparing || zoomScale < 1.15f) return@post
                    detailRect = rect; detail.setImageBitmap(out); detail.visibility = View.VISIBLE; applyMatrix()
                    // still zoomed but moved meanwhile: render the new view
                    if (image.imageMatrix != zoomAt) scheduleDetail()
                }
            } catch (t: Throwable) { AppLog.log(this, "Zoom detail render failed: $t") }
        }
    }

    private fun imageRect(): RectF? {
        val d = image.drawable ?: return null
        return RectF(0f, 0f, d.intrinsicWidth.toFloat(), d.intrinsicHeight.toFloat()).also { image.imageMatrix.mapRect(it) }
    }

    /** Keep the zoomed image covering the view (or centred when smaller). */
    private fun clampZoom() {
        val m = fitMatrix(); m.postConcat(zoomM)
        val d = image.drawable ?: return
        val r = RectF(0f, 0f, d.intrinsicWidth.toFloat(), d.intrinsicHeight.toFloat()).also { m.mapRect(it) }
        val vw = image.width.toFloat(); val vh = image.height.toFloat()
        val dx = if (r.width() <= vw) vw / 2 - r.centerX() else if (r.left > 0) -r.left else if (r.right < vw) vw - r.right else 0f
        val dy = if (r.height() <= vh) vh / 2 - r.centerY() else if (r.top > 0) -r.top else if (r.bottom < vh) vh - r.bottom else 0f
        zoomM.postTranslate(dx, dy)
    }

    private inner class Overlay(ctx: Context) : View(ctx) {
        private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = accent; style = Paint.Style.STROKE; strokeWidth = 1.6f * dp }
        private val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = accent }
        private var downAt = 0L
        private var downX = 0f; private var downY = 0f; private var dragging = false; private var multi = false
        private var lastFx = 0f; private var lastFy = 0f

        private val scaleDet = ScaleGestureDetector(ctx, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScaleBegin(d: ScaleGestureDetector): Boolean { lastFx = d.focusX; lastFy = d.focusY; return true }
            override fun onScale(d: ScaleGestureDetector): Boolean {
                val nz = (zoomScale * d.scaleFactor).coerceIn(1f, 8f); val f = nz / zoomScale; zoomScale = nz
                zoomM.postScale(f, f, d.focusX, d.focusY)
                zoomM.postTranslate(d.focusX - lastFx, d.focusY - lastFy); lastFx = d.focusX; lastFy = d.focusY
                if (zoomScale <= 1.001f) zoomM.reset() else clampZoom()
                applyMatrix(); if (zoomScale < 1.15f) hideDetail() else scheduleDetail(150); return true
            }
        })
        private val taps = GestureDetector(ctx, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDoubleTap(e: MotionEvent): Boolean { zoomScale = 1f; zoomM.reset(); hideDetail(); applyMatrix(); return true }
        })

        private val legendText = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 9.5f * dp; textAlign = Paint.Align.CENTER; setShadowLayer(3f, 0f, 0f, Color.BLACK) }
        private val legendPaint = Paint()

        /** Metre legend matching depthviz.frag: log scale 0.2 m (red) .. min(FAR CLIP, 60 m) (blue). */
        private fun drawLegend(c: Canvas, r: RectF) {
            val far = min(params.farClip, 60f)
            val w = min(r.width() - 32 * dp, 260 * dp); val x0 = r.centerX() - w / 2; val y0 = r.bottom - 26 * dp; val h = 6 * dp
            val n = 64
            for (i in 0 until n) {
                val t = 1f - i / (n - 1f)
                legendPaint.color = turbo(t)
                c.drawRect(x0 + w * i / n, y0, x0 + w * (i + 1) / n + 1, y0 + h, legendPaint)
            }
            for (m in listOf(0.2f, 0.5f, 1f, 2f, 5f, 10f, 20f, 60f)) {
                if (m > far * 1.01f) continue
                val u = (Math.log((m / 0.2f).toDouble()) / Math.log((far / 0.2f).toDouble())).toFloat()
                c.drawText(if (m < 1f) "${(m * 100).toInt()}cm" else "${m.toInt()}m", x0 + w * u, y0 + h + 11 * dp, legendText)
            }
            if (far < 59f) c.drawText("clip ${far.toInt()}m", x0 + w, y0 - 4 * dp, legendText)
        }

        private fun turbo(x: Float): Int {
            val r = 0.13572138f + x * (4.6153926f + x * (-42.66032258f + x * (132.13108234f + x * (-152.94239396f + x * 59.28637943f))))
            val g = 0.09140261f + x * (2.19418839f + x * (4.84296658f + x * (-14.18503333f + x * (4.27729857f + x * 2.82956604f))))
            val b = 0.1066733f + x * (12.64194608f + x * (-60.58204836f + x * (110.36276771f + x * (-89.90310912f + x * 27.34824973f))))
            fun q(v: Float) = (v.coerceIn(0f, 1f) * 255).toInt()
            return Color.rgb(q(r), q(g), q(b))
        }

        private val faint = Paint(p).apply { alpha = 80 }
        private val run = Paint(p).apply { strokeWidth = 2.6f * dp; strokeCap = Paint.Cap.ROUND }
        private val box = android.graphics.Path()

        override fun onDraw(c: Canvas) {
            val r = imageRect() ?: return
            if (comparing || (depth == null && !merging)) return
            if (params.view != 0 && depth != null) drawLegend(c, r)
            val x = r.left + focusUv[0] * r.width(); val y = r.top + focusUv[1] * r.height()
            val s = 18 * dp
            if (merging) {
                // HDR merge / RAW develop still running: a bright segment runs round the focus box until it is swapped in
                c.drawRect(x - s, y - s, x + s, y + s, faint)
                val per = 8 * s; val len = per * 0.25f
                val t = (android.os.SystemClock.uptimeMillis() % 1100L) / 1100f
                box.reset(); box.moveTo(x - s, y - s); box.lineTo(x + s, y - s); box.lineTo(x + s, y + s); box.lineTo(x - s, y + s); box.close()
                run.pathEffect = android.graphics.DashPathEffect(floatArrayOf(len, per - len), per - t * per)
                c.drawPath(box, run)
                postInvalidateOnAnimation()
            } else c.drawRect(x - s, y - s, x + s, y + s, p)
            c.drawCircle(x, y, 2.4f * dp, dot)
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(e: MotionEvent): Boolean {
            scaleDet.onTouchEvent(e); taps.onTouchEvent(e)
            if (e.pointerCount > 1 || scaleDet.isInProgress) { multi = true; removeCallbacks(holdCheck); return true }
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    multi = false
                    downAt = System.currentTimeMillis(); downX = e.x; downY = e.y; dragging = false
                    postDelayed(holdCheck, 350)
                }
                MotionEvent.ACTION_MOVE -> if (!comparing && !multi) {
                    if (!dragging && Math.hypot((e.x - downX).toDouble(), (e.y - downY).toDouble()) > 12 * dp) dragging = true
                    if (dragging) setFocus(e.x, e.y)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    removeCallbacks(holdCheck)
                    if (comparing) { comparing = false; shownFrame()?.let { show(it) }; if (detailRect != null) detail.visibility = View.VISIBLE; invalidate() }
                    else if (!multi && System.currentTimeMillis() - downAt < 350) setFocus(e.x, e.y)
                    multi = false
                }
            }
            return true
        }

        private val holdCheck = Runnable {
            if (multi) return@Runnable
            comparing = true; previewShown?.let { show(it) }; detail.visibility = View.GONE; invalidate()
        }

        private var lastMoveFocus = 0L
        private fun setFocus(x: Float, y: Float) {
            removeCallbacks(holdCheck)
            val r = imageRect() ?: return; val d = depth ?: return
            focusUv = floatArrayOf(((x - r.left) / r.width()).coerceIn(0f, 1f), ((y - r.top) / r.height()).coerceIn(0f, 1f))
            invalidate()
            val now = System.currentTimeMillis()
            if (now - lastMoveFocus < 60) return
            lastMoveFocus = now
            params.focusD = d.metersAt(focusUv[0], focusUv[1]) * params.depthScale
            if (params.metering == METER_TAP) {
                tapped = true
            }
            if (params.metering == 4 || params.metering == METER_TAP) { applyMetering(); noteRefresh?.invoke() }    // spot / tap metering follow the tapped point
            requestRender()
        }
    }

    override fun onDestroy() {
        try { devExec.execute { devDev?.close() } } catch (_: Throwable) {}
        // nothing opens this shot again: its data goes now, not with the next picture
        if (isFinishing) { myShot?.let { if (Shared.devShot === it) Shared.dropShot() }; if (myPend != null && Shared.pending === myPend) Shared.pending = null }
        devExec.shutdown()
        onWork { renderer?.release() }
        work.shutdown()
        super.onDestroy()
    }
}

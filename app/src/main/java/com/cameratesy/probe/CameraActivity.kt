package com.cameratesy.probe

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.ImageFormat
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RenderEffect
import android.graphics.Shader
import android.graphics.SurfaceTexture
import android.graphics.drawable.GradientDrawable
import android.hardware.camera2.*
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.Image
import android.media.ImageReader
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.provider.MediaStore
import android.util.Size
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.util.Locale
import java.util.concurrent.Executor
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Capture screen with a LIVE lens preview (LiveRenderer: every camera frame through the lens pipeline,
 * depth from the NPU interpolated in time, auto-tuned display delay), arc dial for settings, lens picker,
 * depth view, tap-to-focus, pinch / 0.6x·1x·3x zoom. Settings carry over to the editor.
 */
class CameraActivity : Activity() {
    companion object {
        const val EXTRA_SAFE = "safe"
        const val BURST_MAX = 8
        /** RAW: share of the picture that may be saturated on the sensor before the frame is shot again darker */
        const val RAW_CLIP_OK = 0.003f
        /** Modes in the order the button cycles: one processed shot, one RAW frame, the merged RAW burst, the bracket.
         *  (The light meter is on its own button in the RAW modes: the old METER mode was RAW with it forced on.) */
        const val MODE_SINGLE = 0; const val MODE_RAW = 1; const val MODE_HDR = 2
        /** HDR+: exposure bracketing - short frames for the highlights, long frames for the shadows, merged on the GPU
         *  into one picture with the whole range (re-exposable in the editor) */
        const val MODE_HDRP = 3
        /** METER: one RAW frame with the live light meter always on; its light map goes with the shot, so metering can
         *  be chosen again in the editor afterwards */
        const val MODE_METER = 4
        val MODE_NAMES = listOf("1×", "RAW", "HDR", "HDR+", "METER")
        /** HDR+: short and long frames, and the most the long ones may collect over the short (16-bit merge: ~5 EV) */
        const val HDRP_SHORT = 4; const val HDRP_LONG = 3; const val HDRP_MAX_RATIO = 32.0
        /** HDR+ long frames: this many times the short frames' smear allowed (they are for the shadows, and the merge
         *  drops them where their blur shows), and at most this long (stabilisation holds to ~1/8 s: Night Sight blog) */
        const val LONG_BLUR = 3f; const val LONG_MAX_NS = 125e6
        /** Stabilisation not reported and not yet measured: assume this share of the turning reaches the picture */
        const val STAB_UNKNOWN = 0.5f
        /** HDR: RAW frames merged (RawMerge), total incl. the reference; more in low light / when shot far under. */
        const val RAW_HDR_N = 4; const val RAW_HDR_MAX = 6
        /** HDR burst at most this many frames (the GPU merge takes up to 8) */
        const val RAW_HDR_LIMIT = 8
        /** motion metering: smear allowed per frame (px), and in the steadiness wait at the preview exposure */
        const val BLUR_PX = 2f
        const val STEADY_PX = 2.5f
        /** share of hand shake that optical stabilisation leaves in the picture (rough) */
        const val OIS_LEFT = 0.3f }

    private val ui = Handler(Looper.getMainLooper())
    private val camThread = HandlerThread("camera").apply { start() }
    private val camH = Handler(camThread.looper)
    private val exec = Executor { camH.post(it) }
    private lateinit var mgr: CameraManager
    private lateinit var chars: CameraCharacteristics
    private lateinit var preview: TextureView           // shows LiveRenderer output
    private lateinit var backdrop: ImageView
    private lateinit var liveBackdrop: TextureView
    private lateinit var reticle: Reticle
    private lateinit var dial: ArcDial
    private lateinit var dialBox: FrameLayout
    private lateinit var lensStripBox: FrameLayout
    private lateinit var paramBtn: TextView
    private lateinit var liveBtn: TextView
    private lateinit var lensBtn: ImageView
    private lateinit var viewBtn: TextView
    private val zoomButtons = mutableListOf<TextView>()
    private lateinit var zoomsRow: LinearLayout
    private lateinit var zoomPill: TextView
    private var zoomCollapsed = false
    @Volatile private var activePhysical: String? = null
    private val physicalNames = HashMap<String, String>()     // physical camera id -> "Wide 23mm"
    private val nativeZooms = mutableListOf(1f)                // each lens' own (uncropped) zoom ratio, e.g. 0.59, 1, 2.9
    private var pinchRaw = 1f                                  // unsnapped pinch zoom (lets you pull through a detent)
    private var lockedAt = -1f
    private var zoomAnim: android.animation.ValueAnimator? = null

    private var live: LiveRenderer? = null
    private var camSurface: Surface? = null
    private var liveSurface: Surface? = null
    private var liveOk = false   // separate backdrop stream no longer used: LiveRenderer composes the whole screen
    @Volatile private var device: CameraDevice? = null
    @Volatile private var session: CameraCaptureSession? = null
    @Volatile private var jpegReader: ImageReader? = null
    /** Counts opens and closes: a camera that finishes opening after it was closed again (app left, lens switched) is
     *  closed at once instead of starting a session on readers that are gone. Guards [device] with [camLock]. */
    private var camGen = 0
    private val camLock = Any()
    @Volatile private var resumed = false
    // ---- multi-frame (HDR+-style) capture: a burst of identical under-exposed YUV frames, aligned + merged (BurstMerge)
    @Volatile private var yuvReader: ImageReader? = null
    private var mode = MODE_HDR                // user setting (pill): HDR burst / single JPEG / RAW / METER / HDR+ bracket
    private val burstOn get() = hdrLike
    private val hdrLike get() = mode == MODE_HDR || mode == MODE_HDRP
    // ---- RAW mode: RAW_SENSOR + the phone's JPEG of the same frame -> RawDevelop (linear) -> absolute Fuji LUTs in the editor
    @Volatile private var rawReader: ImageReader? = null
    // Ultra-wide in the RAW modes. A logical RAW stream pins the logical camera to its main sensor (AOSP multi-camera:
    // it "must not switch to physical sub-cameras with different sensor sizes"), and a physical RAW stream did not move
    // the preview to the ultra-wide on this phone either. What RAW apps do instead (Open Camera on Samsung): switch to
    // the ultra-wide as a camera of its own when it is listed. Otherwise the session below 1x has no RAW stream, so the
    // logical camera can zoom out (HDR then merges processed frames, RAW is a single JPEG).
    // The same holds for the telephoto: in the RAW modes the logical camera's RAW is the main sensor cropped, so at the
    // tele's zoom the app switches to the tele as its own camera too (when listed).
    /** The back camera that switches lenses itself (LOGICAL_MULTI_CAMERA, most lenses); "0" on Samsung so far. */
    private var logicalId = "0"
    private class CamOpt(val id: String, val native: Float, val zr: ClosedFloatingPointRange<Float>, val label: String)
    private val directs = mutableListOf<CamOpt>()        // listed, back-facing, RAW-capable lenses other than the main one
    private val logicalOpt by lazy { CamOpt(logicalId, 1f, zoomRange, "main") }
    @Volatile private var curNative = 1f                 // the open camera's 1x on the logical camera's zoom scale
    private var curZr = 1f..10f
    // Session kind on the logical camera in the RAW modes: 0 RAW from the main sensor, 1 no RAW (so the logical camera
    // can switch to a lens without RAW of its own), 2 RAW from the tele's physical stream (AOSP: RAW from a sub-camera
    // the logical camera switches to needs a physical stream, not a logical RAW stream).
    @Volatile private var confKind = 0
    /** Whether the running session was set up for a RAW mode (RAW, HDR, HDR+, METER) or for 1x (JPEG only). */
    @Volatile private var sessionRaw: Boolean? = null
    private var physTeleId: String? = null               // the tele as a physical sub-camera advertising RAW
    private var physTeleChars: CameraCharacteristics? = null
    private var physTeleNative = 3f
    @Volatile private var physRawReader: ImageReader? = null
    @Volatile private var physRawBroken = false          // the HAL refused / never delivered it: optical tele without RAW
    @Volatile private var rawPhys: String? = null        // the running session's RAW is that physical stream
    @Volatile private var previewPhys: String? = null    // ... and the viewfinder too (Samsung keeps the main lens active)
    private var previewCropLogged = false
    private val UW_BELOW = 0.95f
    @Volatile private var switching = false                        // a camera hand-over is running (LiveRenderer.beginSwitch)
    private var closing = false                          // ... and the running camera / session is about to be closed for it
    private var afterCover: (() -> Unit)? = null         // e.g. the zoom-out that continues on the new camera
    private var rawSession = false
    private val rawRefused = mutableSetOf<String>()       // cameras whose RAW session was refused
    private var burstSession = false           // the running session has the YUV output
    @Volatile private var burstBusy = false
    private var lastExp = 0L; private var lastIso = 0; private var lastFocusDist: Float? = null
    /** the tele viewfinder's own exposure (physical stream), 0 when the viewfinder is not a physical stream */
    private var lastPhysExp = 0L; private var lastPhysIso = 0
    private val gyro by lazy { Gyro(this) }
    private lateinit var shakeGlow: ShakeGlow
    private var steadyWait = false
    private var manualSensor = false
    // ---- light meter (design doc "Light metering for a RAW camera app"): RAW meter frames, readout, exposure drive
    private lateinit var meter: Meter
    private lateinit var meterView: MeterView
    @Volatile private var meterStreaming = false          // the repeating request carries RAW meter frames
    @Volatile private var meterBroken = false             // the HAL refused the meter burst: camera AE reading only
    private var meterBurstKey = ""                         // what the running burst was built for (re-issue on change)
    private var lastRepeatMs = 0L
    private var meterSince = 0L                           // when the meter stream started (watchdog)
    private var aeTick = 0
    // the meter's controls on the camera screen's own: EV pill, a row of pills, and - with the meter open - the arc dial
    private lateinit var meterBar: MeterBar
    private var meterBtn: TextView? = null
    private lateinit var meterDock: LinearLayout
    private lateinit var meterRow: LinearLayout
    private val meterChips = LinkedHashMap<String, TextView>()
    private var meterMode = false                          // the dial and its corner buttons belong to the meter
    private var meterParam = 0
    private lateinit var hdrBtn: TextView
    @Volatile private var zoom = 1f
    private var zoomRange = 0.6f..10f
    private var baseEq = 23f
    private var sensorOrientation = 90
    private var afRegions: Array<MeteringRectangle>? = null
    private var focusNorm = floatArrayOf(0.5f, 0.5f)
    private var backdropSize = Size(320, 240)
    private var fpsRange: android.util.Range<Int>? = null
    @Volatile private var camId = "0"
    private val dp by lazy { resources.displayMetrics.density }
    private val accent = Color.rgb(255, 110, 60)

    // lens state (shared with the editor on capture)
    private lateinit var lenses: List<Lens>
    private var lens: Lens? = null
    private val params = LensParams()
    private var liveOn = true
    private var dialParam = 0
    private val dialNames = listOf("APERTURE", "FILM SIM", "FILM AMOUNT", "STRENGTH", "FOCUS RANGE", "EXPOSURE", "LIVE DELAY")
    private val dialShort = listOf("ƒ", "SIM", "AMT", "STR", "RNG", "EV", "DLY")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // a crash is waiting to be seen: the crash screen first, before the camera, depth model or GPU start
        if (CrashLog.has(this)) {
            startActivity(Intent(this, CrashActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            finish(); return
        }
        started = true
        if (intent?.hasExtra(EXTRA_SAFE) == true) Shared.safeMode = intent.getBooleanExtra(EXTRA_SAFE, false)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // the RAW develop's film LUT and its inverse (phone-look match), once, in the background: ready by the first shot
        Thread({ try { PhoneLook.proviaInverse(applicationContext) } catch (_: Throwable) {} }, "lut-warmup").apply { priority = Thread.MIN_PRIORITY }.start()
        mgr = getSystemService(CameraManager::class.java)
        logicalId = pickLogical(); camId = logicalId
        chars = mgr.getCameraCharacteristics(camId)
        baseEq = CameraProbe.equiv35(chars).takeIf { it > 0 } ?: 23f
        sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)?.let { zoomRange = it.lower..minOf(it.upper, 10f) }
        fpsRange = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)?.filter { it.upper == 60 }?.minByOrNull { it.lower }
        chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)?.getOutputSizes(SurfaceTexture::class.java)
            ?.filter { it.width * 3 == it.height * 4 && it.width >= 160 }?.minByOrNull { it.width }?.let { backdropSize = it }
        for (pid in chars.physicalCameraIds) try {
            val eq = CameraProbe.equiv35(mgr.getCameraCharacteristics(pid))
            physicalNames[pid] = (if (eq < 18f) "Ultra Wide" else if (eq < 40f) "Wide" else "Tele") + " ${Math.round(eq)}mm"
            if (baseEq > 0f && eq > 0f) nativeZooms += eq / baseEq
        } catch (_: Throwable) {}
        // other lenses as cameras of their own: listed (hidden physical IDs refuse to open on Samsung), back, RAW-capable
        val listedIds = try { mgr.cameraIdList.toList() } catch (_: Throwable) { emptyList() }
        for ((id, c) in listedIds.filter { it != logicalId }.mapNotNull { id -> try { id to mgr.getCameraCharacteristics(id) } catch (_: Throwable) { null } }) {
            if (c.get(CameraCharacteristics.LENS_FACING) != CameraCharacteristics.LENS_FACING_BACK) continue
            if (c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)?.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW) != true) continue
            val r = CameraProbe.equiv35(c) / baseEq
            if (r <= 0f || (r > 0.8f && r < 1.5f)) continue
            val zr = c.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)?.let { it.lower..it.upper } ?: 1f..1f
            directs += CamOpt(id, r, zr, if (r < 1f) "ultra-wide" else "tele")
        }
        logCameraInventory(listedIds)
        for (pid in chars.physicalCameraIds) try {
            val c = mgr.getCameraCharacteristics(pid); val r = CameraProbe.equiv35(c) / baseEq
            val raw = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)?.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW) == true
            val sizes = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)?.getOutputSizes(ImageFormat.RAW_SENSOR)
            if (r > 1.5f && raw && !sizes.isNullOrEmpty() && (physTeleId == null || r < physTeleNative)) { physTeleId = pid; physTeleChars = c; physTeleNative = r }
        } catch (_: Throwable) {}
        AppLog.log(this, "Tele RAW: " + (if (directs.any { it.native > 1.5f }) "own camera" else physTeleId?.let { "physical stream from $it (${"%.2f".format(physTeleNative)}x)" } ?: "none advertised (optical tele without RAW)"))
        try { AppLog.log(this, "CamRaw " + packageManager.getPackageInfo(packageName, 0).versionName) } catch (_: Throwable) {}
        AppLog.log(this, "Cameras listed ${listedIds.joinToString()} · logical $logicalId physical ${chars.physicalCameraIds.joinToString()} · lenses as own cameras (RAW modes): " +
            directs.joinToString { "${it.label} ${it.id} (${"%.2f".format(it.native)}x)" }.ifEmpty { "none" })
        getSharedPreferences("camraw", MODE_PRIVATE).let { sp ->
            mode = if (sp.contains("mode")) sp.getInt("mode", MODE_HDR) else if (sp.getBoolean("burst", true)) MODE_HDR else MODE_SINGLE
            // stored mode numbers of earlier versions: v1.0 HDR 0, 1x 1, RAW 2, METER 3, HEIF 4, HDR+ 5; v1.0.1 the same
            // without HEIF (HDR+ 4); now 1x, RAW, HDR, HDR+ (HEIF -> HDR, METER -> RAW: the meter has its own button)
            if (sp.contains("mode") && !sp.getBoolean("modeV3", false)) {
                val v2 = if (sp.getBoolean("modeV2", false)) mode else when (mode) { 4 -> 0; 5 -> 4; else -> mode }
                mode = when (v2) { 0 -> MODE_HDR; 1 -> MODE_SINGLE; 2 -> MODE_RAW; 3 -> MODE_METER; 4 -> MODE_HDRP; else -> MODE_HDR }
            }
            sp.edit().putInt("mode", mode).putBoolean("modeV2", true).putBoolean("modeV3", true).apply()
            mode = mode.coerceIn(0, MODE_NAMES.size - 1)
        }
        lenses = Lens.loadAll(this)
        // the last lens picked (camera or editor), kept across app restarts
        val lastLens = getSharedPreferences("camraw", MODE_PRIVATE).getString("lens", null) ?: Shared.lensId
        lens = lenses.firstOrNull { it.id == lastLens } ?: lenses.firstOrNull { it.id == "planar50" } ?: lenses[0]
        lens?.let { params.applyLens(it) }
        Shared.params?.let { params.copyFrom(it) }
        meter = Meter(this) { AppLog.log(this, it) }
        meter.onUpdate = { meterUpdated() }
        buildUi()
        if (Shared.safeMode) { liveOn = false; toast("SAFE MODE: live effects, meter and depth off - restart the app to leave it") }
        else DepthEngine.warmUp(this)
    }

    private var holdLive = false
    private var pendingSurface: Triple<SurfaceTexture, Int, Int>? = null

    private fun copyInto(src: LensParams, dst: LensParams) {
        dst.fNumber = src.fNumber; dst.mapping = src.mapping; dst.strength = src.strength; dst.range = src.range
        dst.exposure = src.exposure; dst.depthScale = src.depthScale; dst.farClip = src.farClip; dst.edges = src.edges
        dst.smooth = src.smooth; dst.lowLight = src.lowLight
        dst.blades = src.blades; dst.round = src.round; dst.rot = src.rot; dst.cat = src.cat; dst.swirl = src.swirl; dst.rim = src.rim
        dst.disp = src.disp; dst.lateral = src.lateral; dst.highlights = src.highlights; dst.bloom = src.bloom; dst.vignette = src.vignette; dst.grain = src.grain
    }

    // ------------------------------------------------------------------ UI

    private fun circleBtn(text: String, onClick: () -> Unit) = TextView(this).apply {
        this.text = text; setTextColor(Color.WHITE); textSize = 11f; gravity = Gravity.CENTER; typeface = android.graphics.Typeface.DEFAULT_BOLD
        background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.argb(120, 0, 0, 0)); setStroke((1 * dp).toInt(), Color.argb(90, 255, 255, 255)) }
        setOnClickListener { onClick() }
    }

    private fun pill(text: String, size: Float = 12.5f, onClick: () -> Unit) = TextView(this).apply {
        this.text = text; setTextColor(Color.WHITE); textSize = size; gravity = Gravity.CENTER
        setPadding((12 * dp).toInt(), (6 * dp).toInt(), (12 * dp).toInt(), (6 * dp).toInt())
        background = GradientDrawable().apply { cornerRadius = 40 * dp; setColor(Color.argb(110, 0, 0, 0)) }
        setOnClickListener { onClick() }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun buildUi() {
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        backdrop = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            setRenderEffect(RenderEffect.createBlurEffect(90f, 90f, Shader.TileMode.CLAMP))
            colorFilter = ColorMatrixColorFilter(ColorMatrix().apply { setScale(0.55f, 0.55f, 0.55f, 1f) })
        }
        liveBackdrop = TextureView(this).apply {
            setRenderEffect(RenderEffect.createColorFilterEffect(
                ColorMatrixColorFilter(ColorMatrix().apply { setScale(0.55f, 0.55f, 0.55f, 1f) }),
                RenderEffect.createBlurEffect(70f, 70f, Shader.TileMode.CLAMP)))
            surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(st: SurfaceTexture, ww: Int, hh: Int) {
                    st.setDefaultBufferSize(backdropSize.width, backdropSize.height)
                    if (device != null) camH.post { startSession() }
                }
                override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, ww: Int, hh: Int) {}
                override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean { liveSurface?.release(); liveSurface = null; return true }
                override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
            }
        }

        val w = resources.displayMetrics.widthPixels
        // Full-screen live view: viewfinder inside the rect, its own blurred continuation outside it.
        preview = TextureView(this)
        root.addView(preview, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        val box = FrameLayout(this)
        reticle = Reticle(this)
        ui.post(loadingPoll)
        box.addView(reticle, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        meterView = MeterView(this, meter, meterActions)
        box.addView(meterView, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        // the meter's card and tools sit at the bottom of the viewfinder while it is open (EV, equivalent settings,
        // histogram over a row of pills); closed, its reading is on the meter button in the bottom row
        meterBar = MeterBar(this, meter, object : MeterBar.Host {
            override fun tap() = meterTap()
            override fun longPress() { if (meter.enabled) meterLock() }
            override fun clipShare() = meterView.clipShare
            override fun driving() = driveExposure() != null
        })
        val chips = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        fun chip(key: String, label: String, onLong: (() -> Unit)? = null, onClick: () -> Unit) {
            val b = pill(label, 11f) { onClick(); styleMeter(); meterView.refresh() }.apply { letterSpacing = 0.05f }
            if (onLong != null) b.setOnLongClickListener { onLong(); styleMeter(); meterView.refresh(); true }
            meterChips[key] = b
            chips.addView(b, LinearLayout.LayoutParams(WRAP_CONTENT, (30 * dp).toInt()).apply { setMargins((4 * dp).toInt(), 0, (4 * dp).toInt(), 0) })
        }
        chip("lock", "AE-L") { meterLock() }
        chip("fc", "FALSE COLOR") { meter.falseColor = !meter.falseColor }
        chip("zebra", "ZEBRA") { meter.zebra = !meter.zebra }
        // tap saves the spot's reading (zones, average, range); long press clears them
        chip("spot", "+ SPOT", onLong = { meter.saved.clear() }) {
            meter.state?.let { st -> (st.spot?.ev?.takeIf { !it.isNaN() } ?: st.grid?.at(meter.spotU, meter.spotV))?.let { meter.saved += Meter.Saved(meter.spotU, meter.spotV, it) } }
        }
        chip("setup", "SETUP") { meterSetup() }
        meterRow = chips.apply { visibility = View.GONE }
        val dock = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        meterDock = dock
        dock.addView(meterBar, LinearLayout.LayoutParams(MATCH_PARENT, (56 * dp).toInt()))
        meterBar.visibility = View.GONE                   // the card shows only while the meter is open
        dock.addView(meterRow, LinearLayout.LayoutParams(MATCH_PARENT, (30 * dp).toInt()).apply { topMargin = (8 * dp).toInt() })
        box.addView(dock, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM).apply { bottomMargin = (10 * dp).toInt() })
        // the viewfinder layer (reticle, tap / pinch, meter) over the live picture - v0.68 to v0.70 lost this line
        root.addView(box, FrameLayout.LayoutParams(w, w * 4 / 3, Gravity.TOP).apply { topMargin = (36 * dp).toInt() })
        preview.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, ww: Int, hh: Int) { if (holdLive) pendingSurface = Triple(st, ww, hh) else startLive(st, ww, hh) }
            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, ww: Int, hh: Int) { live?.resize(ww, hh) }
            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean { pendingSurface = null; stopLive(); return true }
            // the cover over a camera switch goes once the new camera's frames are really on screen
            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
        }
        val scale = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScaleBegin(d: ScaleGestureDetector): Boolean {
                ui.removeCallbacks(expandZoom); zoomAnim?.cancel(); pinchRaw = zoom; collapseZoom(); return true
            }
            override fun onScale(d: ScaleGestureDetector): Boolean {
                pinchRaw = (pinchRaw * d.scaleFactor).coerceIn(zoomRange.start, zoomRange.endInclusive)
                // magnetic detents at each lens' native zoom (full sensor, no digital crop)
                val lock = nativeZooms.filter { it >= zoomRange.start - 0.01f && it <= zoomRange.endInclusive }
                    .minByOrNull { abs(pinchRaw / it - 1f) }?.takeIf { abs(pinchRaw / it - 1f) < 0.07f }
                if (lock != null && lock != lockedAt) preview.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
                lockedAt = lock ?: -1f
                setZoom((lock ?: pinchRaw).coerceIn(zoomRange.start, zoomRange.endInclusive)); return true
            }
            override fun onScaleEnd(d: ScaleGestureDetector) { ui.postDelayed(expandZoom, 1000) }
        })
        val taps = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapUp(e: MotionEvent): Boolean { focusAt(e.x / box.width, e.y / box.height); return true }   // viewfinder-relative
            override fun onDoubleTap(e: MotionEvent): Boolean { resetFocus(); return true }
        })
        box.setOnTouchListener { _, e -> scale.onTouchEvent(e); if (!scale.isInProgress) taps.onTouchEvent(e); true }

        // ---- bottom panel (per sketch): arc dial with corner buttons, lens / view buttons around zoom, shutter row
        val bottom = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL }
        dialBox = FrameLayout(this)
        dial = ArcDial(this)
        dialBox.addView(dial, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        paramBtn = circleBtn("ƒ") {
            if (meterMode) { meterParam = (meterParam + 1) % meterDials().size; bindMeterDial() }
            else { dialParam = (dialParam + 1) % dialNames.size; bindDial() }
        }
        liveBtn = circleBtn("LIVE") {
            if (meterMode) { meter.drive = !meter.drive; camH.post { repeat() }; styleLive(); styleMeter() }
            else { liveOn = !liveOn; pushLive(); styleLive() }
        }
        dialBox.addView(paramBtn, FrameLayout.LayoutParams((40 * dp).toInt(), (40 * dp).toInt(), Gravity.TOP or Gravity.START).apply { setMargins((14 * dp).toInt(), (2 * dp).toInt(), 0, 0) })
        dialBox.addView(liveBtn, FrameLayout.LayoutParams((40 * dp).toInt(), (40 * dp).toInt(), Gravity.TOP or Gravity.END).apply { setMargins(0, (2 * dp).toInt(), (14 * dp).toInt(), 0) })
        lensStripBox = FrameLayout(this).apply { visibility = View.GONE }
        val stack = FrameLayout(this)
        stack.addView(dialBox, FrameLayout.LayoutParams(MATCH_PARENT, (108 * dp).toInt()))
        stack.addView(lensStripBox, FrameLayout.LayoutParams(MATCH_PARENT, (108 * dp).toInt()))
        bottom.addView(stack, LinearLayout.LayoutParams(MATCH_PARENT, (108 * dp).toInt()))

        val zoomRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        lensBtn = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER; setPadding((3 * dp).toInt(), (3 * dp).toInt(), (3 * dp).toInt(), (3 * dp).toInt())
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.argb(120, 0, 0, 0)); setStroke((1 * dp).toInt(), Color.argb(90, 255, 255, 255)) }
            setOnClickListener { toggleLensStrip() }
        }
        viewBtn = circleBtn("PHOTO") { params.view = (params.view + 1) % 3; styleView(); pushLive() }
        zoomRow.addView(lensBtn, LinearLayout.LayoutParams((42 * dp).toInt(), (42 * dp).toInt()).apply { setMargins((28 * dp).toInt(), 0, 0, 0) })
        val zooms = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        for (z in listOf(0.6f, 1f, 3f).filter { it >= zoomRange.start - 0.01f && it <= zoomRange.endInclusive }) {
            val b = pill(if (z < 1f) ".6x" else "${z.toInt()}x", 12f) { animateZoomTo(nativeFor(z)) }
            b.tag = z; zoomButtons += b
            zooms.addView(b, LinearLayout.LayoutParams((44 * dp).toInt(), (30 * dp).toInt()).apply { setMargins((4 * dp).toInt(), 0, (4 * dp).toInt(), 0) })
        }
        zoomsRow = zooms
        zoomPill = TextView(this).apply {
            setTextColor(Color.WHITE); textSize = 12f; gravity = Gravity.CENTER; alpha = 0f
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            setPadding((14 * dp).toInt(), (6 * dp).toInt(), (14 * dp).toInt(), (6 * dp).toInt())
            background = GradientDrawable().apply { cornerRadius = 40 * dp; setColor(accent) }
        }
        val zoomWrap = FrameLayout(this)
        zoomWrap.addView(zooms, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.CENTER))
        zoomWrap.addView(zoomPill, FrameLayout.LayoutParams(WRAP_CONTENT, (30 * dp).toInt(), Gravity.CENTER))
        zoomRow.addView(zoomWrap, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        zoomRow.addView(viewBtn, LinearLayout.LayoutParams((42 * dp).toInt(), (42 * dp).toInt()).apply { setMargins(0, 0, (28 * dp).toInt(), 0) })
        bottom.addView(zoomRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        // the light meter's button where Gallery was: "METER" while idle (nothing measured), the reading while in use;
        // long press: AE lock while metering, else the app log
        val meterBtnV = pill("METER", 13f) { meterTap() }.apply {
            setOnLongClickListener { if (meter.enabled) meterLock() else AppLog.show(this@CameraActivity); true }
        }
        meterBtn = meterBtnV
        val shutter = View(this).apply {
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.WHITE); setStroke((4 * dp).toInt(), Color.argb(160, 255, 255, 255)) }
            setOnClickListener { takePicture() }
        }
        val probe = pill("HDR", 13f) {
            mode = (mode + 1) % MODE_NAMES.size; getSharedPreferences("camraw", MODE_PRIVATE).edit().putInt("mode", mode).apply(); styleHdr(); meterForMode()
            toast(listOf("Single shot", "RAW · one frame, Fuji film curves on the linear sensor data", "HDR · RAW burst merged, then developed",
                "HDR+ · short frames for the highlights, long frames for the shadows, merged: the whole range, re-exposable",
                "METER · RAW with the live light meter on")[mode])
            configureFor(zoom)       // another camera, or a session with / without RAW
        }.apply { setOnLongClickListener { startActivity(Intent(this@CameraActivity, ProbeActivity::class.java)); true } }
        hdrBtn = probe
        row.addView(meterBtnV, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { setMargins((36 * dp).toInt(), 0, (28 * dp).toInt(), 0) })
        row.addView(shutter, LinearLayout.LayoutParams((64 * dp).toInt(), (64 * dp).toInt()))
        row.addView(probe, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { setMargins((28 * dp).toInt(), 0, (36 * dp).toInt(), 0) })
        bottom.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = (12 * dp).toInt() })
        root.addView(bottom, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM).apply { bottomMargin = (28 * dp).toInt() })
        shakeGlow = ShakeGlow(this)
        root.addView(shakeGlow, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        setContentView(root)
        if (box.parent !== root) AppLog.log(this, "UI: the viewfinder layer is not on screen (no reticle, focus taps or meter)")
        highlightZoom(); bindDial(); styleLive(); styleView(); styleLensBtn(); styleHdr(); meterForMode()
        refreshBackdrop()
    }

    private fun fmtF(f: Float) = if (f < 10f) String.format(Locale.US, "%.1f", f) else f.toInt().toString()

    /** Bind the arc dial to the selected setting. */
    private fun bindDial() {
        if (meterMode) { bindMeterDial(); return }
        val l = lens ?: return
        dial.onRelease = null
        paramBtn.text = dialShort[dialParam]; paramBtn.textSize = 11f
        dial.title = dialNames[dialParam]
        when (dialParam) {
            0 -> { val st = LensMath.apertures(l.maxF); dial.valueText = { "f/" + fmtF(it) }; dial.setSteps(st, params.fNumber, st.map { fmtF(it) })
                   dial.onChange = { params.fNumber = it; pushLive() } }
            1 -> { val st = FilmSim.ids.indices.map { it.toFloat() }; dial.valueText = { FilmSim.names[it.toInt()] }
                   dial.setSteps(st, params.sim.toFloat(), FilmSim.short)
                   dial.onChange = { params.sim = it.toInt(); if (params.sim > 0 && params.simAmt < 0.05f) params.simAmt = 1f; pushLive() } }
            2 -> { dial.valueText = { if (params.sim == 0) "no film sim" else String.format(Locale.US, "%.0f%%", it * 100) }
                   dial.setRange(0f, 1f, 0f, params.simAmt, listOf("0", "25", "50", "75", "100"))
                   dial.onChange = { params.simAmt = it; pushLive() } }
            3 -> { dial.valueText = { String.format(Locale.US, "%.2f×", it) }; dial.setRange(0f, 2f, 1f, params.strength, listOf("0", "0.5", "1×", "1.5", "2×"))
                   dial.onChange = { params.strength = it; pushLive() } }
            4 -> { dial.valueText = { if (it < 0.01f) "plane" else String.format(Locale.US, "±%.0f%%", it * 100) }
                   dial.setRange(0f, 1f, 0f, params.range, listOf("plane", "25%", "50%", "75%", "wide")); dial.onChange = { params.range = it; pushLive() } }
            5 -> { dial.valueText = { String.format(Locale.US, "%+.1f EV", it) }; dial.setRange(-2f, 2f, 0f, params.exposure, listOf("-2", "-1", "0", "+1", "+2"))
                   dial.onChange = { params.exposure = it; pushLive() } }
            6 -> { val cur = live?.delayOverrideMs ?: -1f
                   dial.valueText = { if (it >= 250f) "AUTO" + (live?.let { r -> String.format(Locale.US, " %.0f ms", r.currentDelayNs() / 1e6) } ?: "") else String.format(Locale.US, "%.0f ms", it) }
                   dial.setRange(0f, 260f, 0f, if (cur < 0f) 260f else cur, listOf("0", "65", "130", "195", "AUTO"))
                   dial.onChange = { live?.delayOverrideMs = if (it >= 250f) -1f else it } }
        }
        dial.invalidate()
    }

    private fun styleLive() {
        // with the meter open this corner is the exposure drive: AUTO (the camera's AE) or METER (the meter's shutter / ISO)
        val on = if (meterMode) meter.drive else liveOn
        liveBtn.text = if (!meterMode) "LIVE" else if (meter.drive) "METER" else "AUTO"
        liveBtn.textSize = if (meterMode) 8.5f else 11f
        (liveBtn.background as GradientDrawable).setColor(if (on) accent else Color.argb(120, 0, 0, 0))
    }

    // ------------------------------------------------------------------ light meter controls

    private class MeterDial(val title: String, val short: String, val bind: () -> Unit)

    /** The meter's settings on the arc dial (the corner button steps through them), as the lens settings are. */
    private fun meterDials(): List<MeterDial> {
        fun steps(title: String, short: String, st: List<Float>, cur: Float, labels: List<String>, text: (Float) -> String, set: (Float) -> Unit) =
            MeterDial(title, short) { dial.valueText = text; dial.setSteps(st, cur, labels); dial.onChange = { set(it); styleMeter(); meterView.refresh() } }
        val modes = LightMeter.Mode.entries
        val thirds = (-9..9).map { it / 3f }
        val trim = (-10..10).map { it / 10f }
        val cal = meter.cal(meter.state?.camKey ?: (rawPhys ?: camId))
        val list = mutableListOf(
            steps("METERING", "MODE", modes.indices.map { it.toFloat() }, meter.mode.ordinal.toFloat(), modes.map { it.label },
                { listOf("Average", "Centre-weighted", "Spot", "Matrix", "Highlights · ETTR")[it.toInt()] }) { meter.mode = modes[it.toInt()] },
            steps("COMPENSATION", "±EV", thirds, meter.comp, thirds.map { if (it % 1f == 0f) String.format(Locale.US, "%+d", it.toInt()).replace("+0", "0") else "" },
                { String.format(Locale.US, "%+.1f EV", it) }) { meter.comp = it },
            steps("SPOT SIZE", "SPOT", listOf(0.5f, 1f, 2f, 5f), meter.spotDeg, listOf("½°", "1°", "2°", "5°"), { String.format(Locale.US, "%.1f°", it) }) { meter.spotDeg = it },
            steps("METER TRIM", "TRIM", trim, cal.userTrim, trim.map { if (Math.round(it * 10) % 5 == 0) String.format(Locale.US, "%+.1f", it).replace("+0.0", "0") else "" },
                { String.format(Locale.US, "%+.1f EV", it) }) { cal.userTrim = it },
        )
        if (meter.external) {
            val isos = listOf(25f, 50f, 64f, 100f, 125f, 160f, 200f, 400f, 800f, 1600f, 3200f)
            val nds = listOf(0f, 1f, 2f, 3f, 4f, 6f, 10f)
            val ps = listOf(1f, 1.1f, 1.2f, 1.26f, 1.31f, 1.4f, 1.5f)
            list += steps("FILM ISO", "ISO", isos, meter.extIso.toFloat(), isos.map { it.toInt().toString() }, { "ISO ${it.toInt()}" }) { meter.extIso = it.toInt() }
            list += steps("ND FILTER", "ND", nds, meter.extNd, nds.map { it.toInt().toString() }, { if (it == 0f) "none" else "${it.toInt()} stops" }) { meter.extNd = it }
            list += steps("RECIPROCITY", "Tᵖ", ps, meter.reciprocityP, ps.map { String.format(Locale.US, "%.2f", it) }, { if (it == 1f) "none" else String.format(Locale.US, "Tm^%.2f past 1 s", it) }) { meter.reciprocityP = it }
        }
        return list
    }

    private fun bindMeterDial() {
        val all = meterDials(); meterParam = meterParam.coerceIn(0, all.size - 1)
        val d = all[meterParam]
        paramBtn.text = d.short; paramBtn.textSize = if (d.short.length > 3) 8.5f else 10f
        dial.title = d.title
        dial.onRelease = { if (d.short == "TRIM") meter.saveCal() }
        d.bind(); dial.invalidate()
    }

    /** The live meter runs (RAW meter frames, readings, the readout) only while it is in use: always in METER mode; in
     *  RAW, HDR and HDR+ while its card is open, or after you closed it while it still does something for the photo: an AE lock,
     *  saved spots, or driving the exposure (only once opened this session - the saved AUTO-METER setting alone doesn't
     *  start it). False colour / zebra are settings of its display, not a reason to run. Otherwise nothing is measured
     *  or shown. Single JPEG: none. */
    private fun meterInUse() = meterMode || meterOpening || meter.locked || meter.saved.isNotEmpty() || (meter.enabled && meter.drive && meterUserOn)
    private var meterOpening = false
    /** The meter was switched on with its pill this session. Only then does a saved DRIVE setting keep it running (and
     *  setting the camera's exposure, auto-exposure off) in RAW / HDR / HDR+: on from METER mode or from the last
     *  session it took over the exposure there - taps no longer moved it. */
    private var meterUserOn = false

    private fun meterForMode() {
        val offered = mode != MODE_SINGLE
        val on = !Shared.safeMode && (mode == MODE_METER || (offered && meterInUse()))
        if (!on && meterMode) toggleMeter(false)
        if (!on) meterUserOn = false
        if (meter.enabled != on) { meter.enabled = on; if (!on) { meter.locked = false; meter.lockedEv = Float.NaN }; camH.post { repeat() } }
        meterDock.visibility = if (offered) View.VISIBLE else View.GONE
        styleMeter(); meterView.refresh()
    }

    /** The meter pill: off -> switches the live meter on (RAW / HDR); on -> opens / closes its card. */
    private fun meterTap() {
        if (mode == MODE_SINGLE) { toast("The light meter works in RAW, HDR, HDR+ and METER"); return }
        if (!meter.enabled) { meterOpening = true; meterUserOn = true; meterForMode(); meterOpening = false; toggleMeter(true) }
        else toggleMeter()
    }

    /** Open / close the meter: its settings take over the dial and the corner buttons, its pills show on the viewfinder. */
    private fun toggleMeter(open: Boolean = !meterMode) {
        meterMode = open && meter.enabled; meterView.open = meterMode; meterBar.open = meterMode
        meterRow.visibility = if (meterMode) View.VISIBLE else View.GONE
        meterBar.visibility = if (meterMode) View.VISIBLE else View.GONE      // closed: its reading is on the meter button
        if (!meterMode) meterForMode()                                          // closed and not in use: stop measuring
        if (meterMode && lensStripBox.visibility == View.VISIBLE) { lensStripBox.visibility = View.GONE; dialBox.visibility = View.VISIBLE }
        bindDial(); styleLive(); styleMeter(); meterView.refresh()
    }

    private fun meterLock() {
        val st = meter.state
        meter.locked = !meter.locked && st != null && !st.evMetered.isNaN()
        meter.lockedEv = if (meter.locked) st!!.evMetered else Float.NaN
        meterBar.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
        styleMeter(); meterView.refresh()
    }

    /** The readout and the pills' states (UI thread). */
    private fun styleMeter() {
        meterBar.invalidate()
        meterBtn?.let { b ->
            val st = meter.state
            val t = if (!meter.enabled) "METER" else {
                val ev = (if (meter.mode == LightMeter.Mode.SPOT) st?.spot?.ev else null) ?: st?.evMetered
                "EV " + (if (ev == null || ev.isNaN()) "–" else LightMeter.fmtEv(ev)) + (if (meter.locked) " · L" else "")
            }
            if (b.text.toString() != t) b.text = t
            b.setTextColor(if (meter.enabled) Color.WHITE else Color.argb(170, 255, 255, 255))
            (b.background as GradientDrawable).setColor(if (meterMode) Color.argb(170, 40, 40, 44) else Color.argb(110, 0, 0, 0))
        }
        fun fill(v: TextView, on: Boolean) = (v.background as GradientDrawable).setColor(if (on) accent else Color.argb(110, 0, 0, 0))
        meterChips["lock"]?.let { fill(it, meter.locked) }
        meterChips["fc"]?.let { fill(it, meter.falseColor) }
        meterChips["zebra"]?.let { fill(it, meter.zebra) }
        meterChips["spot"]?.let { val n = meter.saved.size; val t = if (n == 0) "+ SPOT" else "+ SPOT · $n"; if (it.text.toString() != t) it.text = t }
    }

    private fun meterSetup() {
        val key = meter.state?.camKey ?: (rawPhys ?: camId)
        val calState = when (meter.cal(key).source) { "reference" -> "calibrated"; "self" -> "self-calibrated"; "estimate" -> "estimated for this phone"; else -> "not calibrated" }
        android.app.AlertDialog.Builder(this).setTitle("Light meter · this lens $calState")
            .setMultiChoiceItems(arrayOf("Develop RAW at the meter's exposure", "Save a DNG with each RAW shot", "External camera / film mode"),
                booleanArrayOf(meter.rawFromMeter, meter.saveDng, meter.external)) { _, i, c ->
                when (i) { 0 -> meter.rawFromMeter = c; 1 -> meter.saveDng = c; else -> { meter.external = c; meterParam = 0; if (meterMode) bindMeterDial() } }
                styleMeter(); meterView.refresh()
            }
            .setPositiveButton("Done", null)
            .setNeutralButton("Calibrate…") { _, _ -> calibrationDialog() }
            .show()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() { if (meterMode) toggleMeter(false) else @Suppress("DEPRECATION") super.onBackPressed() }

    private fun styleView() { viewBtn.text = listOf("PHOTO", "DEPTH", "MIX")[params.view]; viewBtn.textSize = 8.5f }

    private fun styleLensBtn() {
        val l = lens ?: return
        lensBtn.setImageBitmap(try { assets.open("lensimg/${l.id}.webp").use { BitmapFactory.decodeStream(it) } } catch (_: Throwable) { null })
    }

    private val carousel by lazy {
        LensCarousel(this).apply {
            onSelect = { i -> lenses.getOrNull(i)?.let { selectLens(it) } }   // live: the view updates as each lens passes the centre
        }
    }

    /** Lens button: swaps the arc dial for a centred lens wheel (tap the button again to return). */
    private fun toggleLensStrip() {
        if (meterMode) toggleMeter(false)
        if (lensStripBox.visibility == View.VISIBLE) { lensStripBox.visibility = View.GONE; dialBox.visibility = View.VISIBLE; return }
        if (carousel.items.isEmpty()) {
            carousel.setItems(lenses.map { l ->
                LensCarousel.Item(l.label, if (l.isNative) "phone lens" else "${l.focal.toInt()}mm  f/${fmtF(l.maxF)}" + (if (l.squeeze > 1.01f) "  ${l.squeeze}× ana" else ""),
                    try { assets.open("lensimg/${l.id}.webp").use { BitmapFactory.decodeStream(it) } } catch (_: Throwable) { null })
            }, lenses.indexOfFirst { it.id == lens?.id }.coerceAtLeast(0))
        } else carousel.setSelected(lenses.indexOfFirst { it.id == lens?.id }.coerceAtLeast(0))
        if (carousel.parent == null) lensStripBox.addView(carousel, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.CENTER_VERTICAL))
        lensStripBox.visibility = View.VISIBLE; dialBox.visibility = View.INVISIBLE
    }

    private fun selectLens(l: Lens) {
        lens = l
        getSharedPreferences("camraw", MODE_PRIVATE).edit().putString("lens", l.id).apply()
        val keepMapping = params.mapping; val keepRange = params.range; val keepScale = params.depthScale; val keepView = params.view
        params.applyLens(l)
        params.mapping = keepMapping; params.range = keepRange; params.depthScale = keepScale; params.view = keepView
        styleLensBtn(); bindDial(); pushLive()
    }

    private fun pushLive() {
        val r = live ?: return
        r.lens = lens; r.params = params.copy(); r.phoneEq = baseEq * zoom; r.zoom = zoom; r.focusNorm = focusNorm; r.enabled = liveOn
    }

    // ------------------------------------------------------------------ live renderer

    private fun startLive(st: SurfaceTexture, w: Int, h: Int) {
        live?.release()
        live = LiveRenderer(this, st, w, h, viewRect()) { surf -> ui.post { camSurface = surf; openCamera() } }.also { r ->
            r.errorListener = { t -> ui.post { liveOn = false; styleLive(); Toast.makeText(this, "Live preview error: ${t.message} (saved to crash log)", Toast.LENGTH_LONG).show() } }
            r.onSwitchDone = { info -> ui.post { handoverDone(info) } }
        }
        pushLive()
    }

    /** Viewfinder rectangle in the full-screen TextureView (x, top, w, h px). */
    private fun viewRect(): FloatArray {
        val w = resources.displayMetrics.widthPixels.toFloat()
        return floatArrayOf(0f, 36 * dp, w, w * 4f / 3f)
    }

    /** Focus box shows the loading animation while the live lens view waits for its depth. */
    private val loadingPoll = object : Runnable {
        override fun run() {
            val l = live
            reticle.setLoading(liveOn && l != null && l.enabled && l.depthPending, focusNorm[0], focusNorm[1])
            ui.postDelayed(this, 120)
        }
    }

    private fun stopLive() { closeCamera(); live?.release(); live = null; camSurface = null }

    /** Blurred backdrop fallback (only if the 3-stream session isn't supported). */
    private fun refreshBackdrop() {
        if (isFinishing) return
        // no-op: the live renderer draws the blurred continuation itself
    }

    /** The preset pill whose range contains the current zoom (.6x below 1x, 1x below 3x, else 3x). */
    private fun activePill(): TextView? {
        val sorted = zoomButtons.sortedBy { it.tag as Float }
        return sorted.lastOrNull { zoom >= nativeFor(it.tag as Float) - 0.01f } ?: sorted.firstOrNull()
    }

    private fun zoomLabel(z: Float) = if (abs(z - Math.round(z * 10) / 10f) < 0.01f && z < 1f) String.format(Locale.US, ".%dx", Math.round(z * 10))
        else if (abs(z - Math.round(z)) < 0.05f) "${Math.round(z)}x" else String.format(Locale.US, "%.1fx", z)

    private fun cameraName(): String {
        val id = activePhysical
        return id?.let { physicalNames[it] } ?: when {
            zoom < 1f -> "Ultra Wide"; zoom < 3f -> "Wide"; else -> "Tele"
        }
    }

    private fun highlightZoom() {
        val act = activePill()
        zoomButtons.forEach { b ->
            val on = b === act
            (b.background as GradientDrawable).setColor(if (on) accent else Color.argb(110, 0, 0, 0))
            b.text = if (on) zoomLabel(zoom) else zoomLabel(b.tag as Float)
        }
        if (::zoomPill.isInitialized) zoomPill.text = "${zoomLabel(zoom)}  ·  ${cameraName()}"
    }

    /** Pinch start: the three pills slide together and fade into one pill showing zoom + camera. */
    private fun collapseZoom() {
        if (zoomCollapsed) return; zoomCollapsed = true
        highlightZoom()
        val cx = zoomsRow.width / 2f
        zoomButtons.forEach { b ->
            b.animate().translationX(cx - (b.left + b.width / 2f)).alpha(0f).scaleX(0.8f).setDuration(220)
                .setInterpolator(android.view.animation.DecelerateInterpolator()).start()
        }
        zoomPill.scaleX = 0.7f; zoomPill.scaleY = 0.7f
        zoomPill.animate().alpha(1f).scaleX(1f).scaleY(1f).setStartDelay(80).setDuration(220)
            .setInterpolator(android.view.animation.OvershootInterpolator(1.2f)).start()
    }

    /** After the pinch: pills slide back out; the pill for the active lens stays orange with the exact zoom. */
    private val expandZoom = Runnable {
        if (!zoomCollapsed) return@Runnable; zoomCollapsed = false
        highlightZoom()
        zoomPill.animate().alpha(0f).scaleX(0.7f).scaleY(0.7f).setStartDelay(0).setDuration(160).start()
        zoomButtons.forEach { b ->
            b.animate().translationX(0f).alpha(1f).scaleX(1f).setStartDelay(60).setDuration(260)
                .setInterpolator(android.view.animation.DecelerateInterpolator()).start()
        }
    }

    // ------------------------------------------------------------------ camera

    override fun onResume() {
        super.onResume()
        if (!started) return
        resumed = true
        gyro.start()
        // back from the editor: follow a lens picked there
        getSharedPreferences("camraw", MODE_PRIVATE).getString("lens", null)?.let { id ->
            if (id != lens?.id) lenses.firstOrNull { it.id == id }?.let { selectLens(it) }
        }
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(arrayOf(Manifest.permission.CAMERA), 1)
        else if (camSurface != null && device == null) openCamera()
    }

    override fun onPause() { if (!started) { super.onPause(); return }; resumed = false; gyro.stop(); ui.removeCallbacks(steadyTick); steadyWait = false; shakeGlow.update(false, 0f, 0f, 0f); closeCamera(); super.onPause() }

    override fun onRequestPermissionsResult(rc: Int, p: Array<out String>, g: IntArray) {
        if (g.firstOrNull() == PackageManager.PERMISSION_GRANTED) { if (camSurface != null) openCamera() }
        else Toast.makeText(this, "Camera permission needed (Gallery still works)", Toast.LENGTH_LONG).show()
    }

    @SuppressLint("MissingPermission")
    private fun openCamera() {
        // not while the app is in the background (the viewfinder's surface can arrive late): onResume opens it
        if (!resumed || device != null || camSurface == null || checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!
        val jpegSize = map.getOutputSizes(ImageFormat.JPEG).filter { it.width * 3 == it.height * 4 }
            .maxByOrNull { it.width.toLong() * it.height } ?: Size(4000, 3000)
        jpegReader = ImageReader.newInstance(jpegSize.width, jpegSize.height, ImageFormat.JPEG, 2)
        // burst frames: largest 4:3 YUV up to ~12.6 MP (merge time / memory)
        val yuvSize = map.getOutputSizes(ImageFormat.YUV_420_888).filter { it.width * 3 == it.height * 4 && it.width.toLong() * it.height <= 12_700_000L }
            .maxByOrNull { it.width.toLong() * it.height }
        yuvReader = yuvSize?.let { ImageReader.newInstance(it.width, it.height, ImageFormat.YUV_420_888, BURST_MAX + 2) }
        rawReader = if (chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)?.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW) == true)
            map.getOutputSizes(ImageFormat.RAW_SENSOR)?.maxByOrNull { it.width.toLong() * it.height }?.let { ImageReader.newInstance(it.width, it.height, ImageFormat.RAW_SENSOR, 4) }
        else null
        physRawReader = if (camId == logicalId) physTeleChars?.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)?.getOutputSizes(ImageFormat.RAW_SENSOR)
            ?.maxByOrNull { it.width.toLong() * it.height }?.let { ImageReader.newInstance(it.width, it.height, ImageFormat.RAW_SENSOR, 4) } else null
        manualSensor = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)?.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR) == true
        val gen = synchronized(camLock) { ++camGen }
        try {
            mgr.openCamera(camId, exec, object : CameraDevice.StateCallback() {
                override fun onOpened(d: CameraDevice) {
                    val current = synchronized(camLock) { if (gen == camGen) { device = d; true } else false }
                    if (current) startSession() else { AppLog.log(this@CameraActivity, "Camera ${d.id} opened after it was closed again: released"); d.close() }
                }
                private fun gone(d: CameraDevice) { d.close(); synchronized(camLock) { if (device === d) { device = null; session = null } } }
                override fun onDisconnected(d: CameraDevice) = gone(d)
                override fun onError(d: CameraDevice, e: Int) { gone(d); toast("Camera error $e") }
            })
        } catch (t: Throwable) { AppLog.log(this, "Camera $camId did not open: $t"); toast("Camera unavailable: ${t.message}") }
    }

    /** Camera thread. The camera can be closed from the UI at any moment here (app left): that ends it quietly. */
    private fun startSession() {
        val d = device ?: return
        try { startSessionOn(d) } catch (t: Throwable) {
            AppLog.log(this, "Session not started: $t")
            if (device === d) toast("Camera session: ${t.message}")
        }
    }

    private fun startSessionOn(d: CameraDevice) {
        val surf = camSurface ?: return; val jr = jpegReader ?: return
        try { session?.close() } catch (_: Throwable) {}
        session = null
        val lb = if (liveOk) liveBackdrop.surfaceTexture?.let { lt ->
            lt.setDefaultBufferSize(backdropSize.width, backdropSize.height)
            liveSurface ?: Surface(lt).also { liveSurface = it }
        } else null
        var base = listOf(OutputConfiguration(surf), OutputConfiguration(jr.surface))
        burstSession = false; rawSession = false
        val yr = yuvReader; val rr = rawReader
        val rawMode = (mode == MODE_RAW || hdrLike || mode == MODE_METER) && camId !in rawRefused
        sessionRaw = rawModeOn()
        rawPhys = null; previewPhys = null; previewCropLogged = false; live?.previewCrop = 1f
        confKind = if (camId == logicalId) sessionKind(zoom) else 0
        fun supported(outs: List<OutputConfiguration>) = try { d.isSessionConfigurationSupported(SessionConfiguration(SessionConfiguration.SESSION_REGULAR, outs, exec, object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(s: CameraCaptureSession) {}; override fun onConfigureFailed(s: CameraCaptureSession) {} })) } catch (_: Throwable) { true }
        if (confKind == 2) {
            // tele: RAW from its physical stream; the logical camera (no logical RAW stream) switches to the tele itself
            val pr = physRawReader; val pid = physTeleId
            if (pr != null && pid != null) {
                // the viewfinder from the tele as well: Samsung keeps the main lens active for the logical preview
                // even at 3-9x (log: "active lens 5"), so without this the screen shows a main-sensor crop
                val rawOut = OutputConfiguration(pr.surface).apply { setPhysicalCameraId(pid) }
                val withTelePreview = listOf(OutputConfiguration(surf).apply { setPhysicalCameraId(pid) }) + base.drop(1) + rawOut
                val rb = base + rawOut
                if (supported(withTelePreview)) { base = withTelePreview; rawSession = true; rawPhys = pid; previewPhys = pid }
                else if (supported(rb)) { base = rb; rawSession = true; rawPhys = pid }
            }
            if (!rawSession) { AppLog.log(this, "Tele physical RAW stream not supported: optical tele without RAW"); physRawBroken = true; confKind = 1 }
        }
        if (confKind == 2) Unit
        else if (confKind == 1) {
            val lensName = if (zoom < 1f) "Ultra-wide" else "Telephoto"
            toast(if (hdrLike) "$lensName: no RAW on this phone — HDR from processed frames" else "$lensName: no RAW on this phone — single shot")
        } else if (rawMode && rr != null) {
            val rb = base + OutputConfiguration(rr.surface)
            if (supported(rb)) { base = rb; rawSession = true } else if (mode == MODE_RAW || mode == MODE_METER) toast("RAW not supported here — single shot")
        } else if (mode == MODE_RAW || mode == MODE_METER) toast("No RAW on this camera — single shot")
        if (burstOn && yr != null && !rawSession) {
            val yb = listOf(OutputConfiguration(surf), OutputConfiguration(yr.surface))
            val ok = try { d.isSessionConfigurationSupported(SessionConfiguration(SessionConfiguration.SESSION_REGULAR, yb, exec, object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {}; override fun onConfigureFailed(s: CameraCaptureSession) {} })) } catch (_: Throwable) { true }
            if (ok) { base = yb; burstSession = true } else toast("HDR burst not supported here — single shot")
        }
        val cb = object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(s: CameraCaptureSession) { if (device !== d) { try { s.close() } catch (_: Throwable) {}; return }; session = s; repeat() }
            override fun onConfigureFailed(s: CameraCaptureSession) {
                if (device !== d) return
                if (rawPhys != null) { AppLog.log(this@CameraActivity, "Tele physical RAW session refused: optical tele without RAW"); physRawBroken = true; camH.post { startSession() }; return }
                if (lb != null) { liveOk = false; ui.post { liveBackdrop.visibility = View.GONE }; camH.post { startSession() }; return }
                // some phones list RAW but refuse it next to the viewfinder + JPEG: carry on without RAW on this camera
                if (rawSession && camId !in rawRefused) { AppLog.log(this@CameraActivity, "RAW session refused on camera $camId: JPEG / processed frames instead"); rawRefused += camId; camH.post { startSession() }; return }
                toast("Camera session failed")
            }
        }
        AppLog.log(this, "Session · mode ${MODE_NAMES[mode]} · zoom ${"%.2f".format(zoom)} · " + "camera $camId · " + when { rawSession -> (if (rawPhys != null) "RAW from tele physical $rawPhys" + (if (previewPhys != null) " · viewfinder from it too" else " · viewfinder from the logical camera") else "RAW output") + (if (hdrLike) " (HDR merges RAW frames)" else ""); burstSession -> "YUV burst (no RAW here: processed-frame HDR+)"; else -> "JPEG only" })
        var cfg = SessionConfiguration(SessionConfiguration.SESSION_REGULAR, if (lb != null) base + OutputConfiguration(lb) else base, exec, cb)
        if (lb != null && !(try { d.isSessionConfigurationSupported(cfg) } catch (_: Throwable) { true })) {
            liveOk = false; ui.post { liveBackdrop.visibility = View.GONE }
            cfg = SessionConfiguration(SessionConfiguration.SESSION_REGULAR, base, exec, cb)
        }
        d.createCaptureSession(cfg)
    }

    private fun CaptureRequest.Builder.common() = apply {
        val regions = afRegions
        if (regions != null) {
            set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
            set(CaptureRequest.CONTROL_AF_REGIONS, regions); set(CaptureRequest.CONTROL_AE_REGIONS, regions)
        } else set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
        set(CaptureRequest.CONTROL_ZOOM_RATIO, if (camId == logicalId) zoom else (zoom / curNative).coerceIn(curZr.start, curZr.endInclusive))
        driveExposure()?.let { x ->
            // DRIVE: METER - the meter's shutter / ISO at the lens' fixed aperture, AE off (exact values, not the 1/3 marks)
            set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
            set(CaptureRequest.SENSOR_EXPOSURE_TIME, x.tNs); set(CaptureRequest.SENSOR_SENSITIVITY, x.iso)
            set(CaptureRequest.SENSOR_FRAME_DURATION, maxOf(x.tNs, 16_666_666L))
        }
    }

    /** The meter's exposure when it drives the camera (a manual-capable camera, a reading to drive with). */
    private fun driveExposure(): LightMeter.Exposure? = if (meter.enabled && meter.drive && manualSensor) meter.state?.solved else null

    /** The RAW reader of the running session (the tele's physical stream, or the open camera's own). */
    private fun meterReader(): ImageReader? = if (!rawSession) null else if (rawPhys != null) physRawReader else rawReader

    /** What the meter's frames come from: characteristics, physical id, calibration key, focal length and pixel pitch. */
    private fun meterSource(rr: ImageReader): Meter.Source {
        val c = rawChars()
        val f = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: 6f
        val pw = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)?.width ?: 8f
        return Meter.Source(c, rawPhys, rawPhys ?: camId, f, pw / rr.width, rr.width)
    }

    /** Every RAW image of the reader when no capture is running: meter frames to the meter, anything else closed. */
    private fun installMeterListener(rr: ImageReader) {
        rr.setOnImageAvailableListener({ rd ->
            val img = try { rd.acquireNextImage() } catch (_: Throwable) { null } ?: return@setOnImageAvailableListener
            if (meter.isMeterFrame(img.timestamp)) meter.onImage(img) else img.close()
        }, camH)
    }

    /** Results of the repeating request: the viewfinder's bookkeeping, plus each meter frame's result and flicker. */
    private val repeatCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureStarted(s: CameraCaptureSession, r: CaptureRequest, ts: Long, fn: Long) {
            (r.tag as? Meter.Tag)?.let { meter.mark(ts, it) }
        }
        override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, res: TotalCaptureResult) {
            val kind = (r.tag as? Meter.Tag)?.kind
            if (kind == null || kind == Meter.Kind.METER) activeCamCallback.onCaptureCompleted(s, r, res)    // bracket frames are not the viewfinder's
            res.get(CaptureResult.STATISTICS_SCENE_FLICKER)?.let { meter.sceneFlicker = when (it) { CaptureResult.STATISTICS_SCENE_FLICKER_50HZ -> 50; CaptureResult.STATISTICS_SCENE_FLICKER_60HZ -> 60; else -> 0 } }
            if (kind != null) res.get(CaptureResult.SENSOR_TIMESTAMP)?.let { meter.onResult(it, res) }
            // the HAL took RAW in the repeating request but delivers no meter frames: fall back to the AE reading
            if (meterStreaming && meter.frames == 0 && meterSince > 0 && System.currentTimeMillis() - meterSince > 3000) {
                AppLog.log(this@CameraActivity, "Meter: no RAW meter frames in 3 s - the camera's AE reading only"); meterBroken = true; camH.post { repeat() }
            }
            else if (meter.enabled && !meterStreaming && aeTick++ % 6 == 0) {
                // no RAW meter stream here (JPEG-only session, a lens without RAW): the camera's own AE reading
                val c = chars
                val n = res.get(CaptureResult.LENS_APERTURE) ?: c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)?.firstOrNull() ?: 1.8f
                meter.source = null
                meter.aeReading(res.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L, res.get(CaptureResult.SENSOR_SENSITIVITY) ?: 0, n,
                    res.get(CaptureResult.CONTROL_POST_RAW_SENSITIVITY_BOOST) ?: 100, activePhysical ?: camId, c)
            }
        }
    }

    /** A new reading (meter thread): redraw; re-issue the repeating request when the drive or a bracket frame needs it. */
    private fun meterUpdated() {
        meterView.refresh()
        ui.post { styleMeter() }
        camH.post {
            val key = burstKey()
            if (key != meterBurstKey && !burstBusy && System.currentTimeMillis() - lastRepeatMs > 250) repeat()
        }
    }

    /** What the repeating request depends on: drive exposure (to 1/6 stop) and the bracket direction. */
    private fun burstKey(): String {
        val x = driveExposure()
        return "${meter.enabled}/${if (x != null) meter.bracket else 0}/" + (x?.let { "${Math.round(Math.log(it.tNs * it.iso.toDouble()) / Math.log(2.0) * 6)}/${it.iso}" } ?: "ae")
    }

    private val meterActions = object : MeterView.Host {
        override fun toView(u: Float, v: Float): FloatArray? {
            // RAW sensor uv -> the viewfinder's centre crop -> the screen's orientation
            val cr = meterCrop()
            val sx = 0.5f + (u - 0.5f) * cr; val sy = 0.5f + (v - 0.5f) * cr
            return when (sensorOrientation) { 90 -> floatArrayOf(1f - sy, sx); 270 -> floatArrayOf(sy, 1f - sx); 180 -> floatArrayOf(1f - sx, 1f - sy); else -> floatArrayOf(sx, sy) }
        }
        override fun lensLabel() = String.format(Locale.US, "%.1f×", zoom) + meter.calLabel()
    }

    /** How much the viewfinder is zoomed into the RAW frame's field (as takeRaw's crop). */
    private fun meterCrop(): Float {
        val native = if (rawPhys != null) physTeleNative else if (camId != logicalId) curNative else 1f
        return (zoom / native).coerceAtLeast(1f)
    }

    /** Viewfinder uv -> RAW sensor uv (inverse of toView). */
    private fun viewToSensor(nx: Float, ny: Float): FloatArray {
        val (sx, sy) = when (sensorOrientation) { 90 -> ny to (1f - nx); 270 -> (1f - ny) to nx; 180 -> (1f - nx) to (1f - ny); else -> nx to ny }
        val cr = meterCrop()
        return floatArrayOf(0.5f + (sx - 0.5f) / cr, 0.5f + (sy - 0.5f) / cr)
    }

    /**
     * Calibration (design doc): an evenly lit 18% gray card filling the centre, the handheld meter's spot reading of it
     * (EV100, K = 12.5). The camera shoots RAW frames from -3 to +2 EV around it at base ISO, then at ISO x2, x8 and the
     * analog maximum; Y_target and the ISO corrections are stored for this lens.
     */
    private fun calibrationDialog() {
        val rr = meterReader(); val src = rr?.let { meterSource(it) }
        if (rr == null || src == null || !manualSensor) { toast("Calibration needs RAW and manual exposure on this lens (RAW or HDR mode)"); return }
        // three references, best first: a handheld meter's EV100 of a gray card; a screen of known brightness (full white,
        // its cd/m2 from a measured review: EV100 = log2(8 L)); none - the sensor's own photon noise (self-calibration)
        val spotEv = meter.state?.let { st -> st.spot?.ev?.takeIf { !it.isNaN() } ?: st.evMetered }?.takeIf { !it.isNaN() }
        val num = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL or android.text.InputType.TYPE_NUMBER_FLAG_SIGNED
        val self = android.widget.CheckBox(this).apply { text = "No reference: self-calibrate from the sensor's photon noise (about ±1/3 stop)"; isChecked = true }
        val evIn = android.widget.EditText(this).apply { inputType = num; hint = "Handheld meter: EV at ISO 100, e.g. 9.7" }
        val nitsIn = android.widget.EditText(this).apply { inputType = num; hint = "or a full-white screen: its cd/m² (nits), e.g. 450" }
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding((20 * dp).toInt(), 0, (20 * dp).toInt(), 0); addView(self); addView(evIn); addView(nitsIn) }
        val watcher = object : android.text.TextWatcher {
            override fun afterTextChanged(e: android.text.Editable?) { self.isChecked = evIn.text.isBlank() && nitsIn.text.isBlank() }
            override fun beforeTextChanged(c: CharSequence?, a: Int, b: Int, d: Int) {}; override fun onTextChanged(c: CharSequence?, a: Int, b: Int, d: Int) {}
        }
        evIn.addTextChangedListener(watcher); nitsIn.addTextChangedListener(watcher)
        android.app.AlertDialog.Builder(this).setTitle("Calibrate the meter · ${src.key}")
            .setMessage("Fill the middle of the frame with a plain, evenly lit surface (white paper, a gray card, or a full-white screen), spot on it, phone held still or on a tripod. " +
                "Start takes ${meter.calPlan(0f, 1.8f, src.chars).size} RAW frames, about 10 s.\n\nWith a reference (a handheld meter's reading of that surface, or the screen's known brightness) enter it; with none, leave both empty.")
            .setView(box)
            .setNegativeButton("Cancel", null)
            .setNeutralButton("Reset") { _, _ -> meter.cal(src.key).let { it.yTarget = LightMeter.Y_TARGET_DEFAULT; it.isoCorrection.clear(); it.measured = false; it.spread = 0f; it.source = "default" }; meter.saveCal(); meterView.refresh(); toast("Calibration reset") }
            .setPositiveButton("Start") { _, _ ->
                val ev = evIn.text.toString().replace(',', '.').toFloatOrNull()
                val nits = nitsIn.text.toString().replace(',', '.').toFloatOrNull()?.takeIf { it > 0f }
                val ref = ev ?: nits?.let { kotlin.math.log2(it * 100f / LightMeter.K) }
                when {
                    ref != null -> camH.post { runCalibration(ref, false) }
                    spotEv != null -> camH.post { runCalibration(spotEv, true) }
                    else -> toast("No meter reading yet - wait for the EV readout")
                }
            }
            .show()
    }

    private fun runCalibration(evRef: Float, selfCal: Boolean) {
        val s = session ?: return; val d = device ?: return; val rr = meterReader() ?: return
        val src = meterSource(rr); meter.source = src
        val n = src.chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)?.firstOrNull() ?: 1.8f
        val plan = meter.calPlan(evRef, n, src.chars)
        meter.calRun = Meter.CalRun(evRef, src.key, plan, selfCal, src.pitchMm * 1000f) { msg -> ui.post {
            android.app.AlertDialog.Builder(this).setTitle("Meter calibration · ${src.key}").setMessage(msg).setPositiveButton("OK", null).show(); meterView.refresh() } }
        toast("Calibrating: hold still")
        AppLog.log(this, String.format(Locale.US, "meter calibration %s · %s EV100 %.2f · %d frames · pixel %.2f um", src.key, if (selfCal) "self (photon noise), bracket around" else "reference", evRef, plan.size, src.pitchMm * 1000f))
        installMeterListener(rr)
        try {
            for ((t, iso) in plan) s.capture(d.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                addTarget(rr.surface); common()
                set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                set(CaptureRequest.SENSOR_EXPOSURE_TIME, t); set(CaptureRequest.SENSOR_SENSITIVITY, iso)
                set(CaptureRequest.SENSOR_FRAME_DURATION, maxOf(t, 33_333_333L))
                set(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE, CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE_ON)
                setTag(Meter.Tag(Meter.Kind.CAL, src))
            }.build(), repeatCallback, camH)
        } catch (t: Throwable) { meter.calRun = null; toast("Calibration failed: ${t.message}") }
    }

    private fun previewRequest() = device!!.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
        addTarget(camSurface!!)
        if (liveOk) liveSurface?.let { addTarget(it) }
        fpsRange?.let { set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it) }
        common()
    }

    private fun repeat() {
        val s = session ?: return
        if (device == null || camSurface == null) return
        lastRepeatMs = System.currentTimeMillis()
        meterBurstKey = burstKey()
        val rr = meterReader()
        meterStreaming = meter.enabled && rr != null && !burstBusy && !meterBroken && !meter.paused
        if (meterStreaming && rr != null) try {
            // RAW meter frames on every third viewfinder frame (~10 Hz at 30 fps): tagged, so their timestamps route them
            meter.source = meterSource(rr)
            installMeterListener(rr)
            if (meterSince == 0L) { meterSince = System.currentTimeMillis(); meter.frames = 0 }
            val p = previewRequest().build()
            val m = previewRequest().apply {
                addTarget(rr.surface)
                set(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE, CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE_ON)
                setTag(Meter.Tag(Meter.Kind.METER, meter.source))
            }.build()
            val x = driveExposure()
            val list = if (meter.bracket != 0 && x != null) {
                // the metered region clipped / sank into noise at the user's exposure: a meter-only frame 2 stops
                // darker / brighter (not shown), the viewfinder stays at the user's exposure
                val k = Math.pow(2.0, meter.bracket.toDouble())
                val lim = meter.limits(rawChars())
                var t = x.tNs * k; var iso = x.iso.toDouble()
                if (t > 0.25e9) { iso = (iso * t / 0.25e9).coerceAtMost(lim.isoMax.toDouble()); t = 0.25e9 }
                val b = device!!.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                    addTarget(rr.surface); common()
                    set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                    set(CaptureRequest.SENSOR_EXPOSURE_TIME, t.toLong().coerceIn(lim.tMinNs, lim.tMaxNs)); set(CaptureRequest.SENSOR_SENSITIVITY, iso.toInt().coerceIn(lim.isoMin, lim.isoMax))
                    set(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE, CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE_ON)
                    setTag(Meter.Tag(Meter.Kind.BRACKET, meter.source))
                }.build()
                listOf(p, m, b)
            } else listOf(p, p, m)
            s.setRepeatingBurst(list, repeatCallback, camH)
            return
        } catch (t: Throwable) {
            AppLog.log(this, "Meter stream refused (${t.message}): the camera's AE reading only"); meterBroken = true; meterStreaming = false
        }
        try { s.setRepeatingRequest(previewRequest().build(), repeatCallback, camH) } catch (t: Throwable) { toast("Preview: ${t.message}") }
    }

    /** Tracks which physical lens the logical camera is actually using (reported per frame by the HAL). */
    private val activeCamCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, res: TotalCaptureResult) {
            res.get(CaptureResult.SENSOR_EXPOSURE_TIME)?.let { lastExp = it }
            res.get(CaptureResult.SENSOR_SENSITIVITY)?.let { lastIso = it }
            val ppr = previewPhys?.let { res.physicalCameraResults[it] }
            lastPhysExp = ppr?.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L; lastPhysIso = ppr?.get(CaptureResult.SENSOR_SENSITIVITY) ?: 0
            lastFocusDist = res.get(CaptureResult.LENS_FOCUS_DISTANCE)
            val ae = res.get(CaptureResult.CONTROL_AE_STATE)
            live?.aeSettled = ae == null || ae == CaptureResult.CONTROL_AE_STATE_CONVERGED ||
                ae == CaptureResult.CONTROL_AE_STATE_FLASH_REQUIRED || ae == CaptureResult.CONTROL_AE_STATE_LOCKED
            previewPhys?.let { pp -> res.physicalCameraResults[pp]?.let { teleViewfinderCrop(it) } }
            val id = res.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID) ?: return
            if (id != activePhysical) {
                if (activePhysical != null) live?.notifyLensSwitch()      // lens hand-over: smooth it
                activePhysical = id; ui.post { highlightZoom() }
            }
        }
    }

    /**
     * Preset label (.6 / 1 / 3) -> zoom. Wide presets snap to the lens' own zoom (.6 -> 0.59, its full field); tele
     * presets stay exact: at 2.90 (the tele's own zoom) Samsung still shows a crop of the main sensor and only hands
     * over to the tele at 3.0 (log: "active lens 5" at 2.90), as the stock camera's 3x does.
     */
    private fun nativeFor(preset: Float): Float =
        // tele presets: at least the tele's own 1x (S26: 2.90 -> 3.0 stays 3.0; a 3.1x tele -> 3.1, so the tele is used)
        (if (preset > 1.5f) nativeZooms.filter { abs(it / preset - 1f) < 0.25f }.minByOrNull { abs(it - preset) }?.let { maxOf(preset, it) } ?: preset
         else nativeZooms.minByOrNull { abs(it - preset) }?.takeIf { abs(it / preset - 1f) < 0.25f } ?: preset)
            .coerceIn(zoomRange.start, zoomRange.endInclusive)

    /** Smooth zoom glide (the logical camera hands over between lenses on its own). */
    private fun glideZoom(target: Float, end: (() -> Unit)? = null) {
        zoomAnim?.cancel()
        zoomAnim = android.animation.ValueAnimator.ofFloat(zoom, target).apply {
            duration = 280; interpolator = android.view.animation.DecelerateInterpolator()
            addUpdateListener { setZoom(it.animatedValue as Float) }
            if (end != null) addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(a: android.animation.Animator) { end() }
            })
            start()
        }
    }

    private fun animateZoomTo(target: Float) {
        zoomAnim?.cancel()
        val tTo = targetFor(target)
        if (tTo.id != camId && rawModeOn() && !burstBusy && !steadyWait) {        // (busy: the picture zooms now, the lens follows after the shot)
            ui.removeCallbacks(reconfigure)
            if (tTo.native < curNative) {
                // zoom out: the wider camera opens at the current view (it can crop in to it), then zooms out live
                afterCover = { glideZoom(target) }
                switchCamera(tTo)
            } else {
                // zoom in: the current camera zooms in (digital) to the target view, then the longer lens takes over there
                glideZoom(target) { configureFor(zoom) }
            }
            return
        }
        zoomAnim = android.animation.ValueAnimator.ofFloat(zoom, target).apply {
            duration = 280; interpolator = android.view.animation.DecelerateInterpolator()
            addUpdateListener { setZoom(it.animatedValue as Float) }
            start()
        }
    }

    private fun setZoom(z: Float) {
        zoom = z; highlightZoom(); pushLive()
        // RAW modes: crossing below/above 1x needs another RAW stream (ultra-wide physical vs logical)
        camH.post { repeat() }
        // RAW modes: another lens needs another camera (or a session without RAW); done once the zoom has settled
        ui.removeCallbacks(reconfigure)
        if (targetFor(z).id != camId || (camId == logicalId && sessionKind(z) != confKind)) ui.postDelayed(reconfigure, 350)
    }

    private fun rawModeOn() = mode == MODE_RAW || hdrLike || mode == MODE_METER
    /** The camera for zoom [z]: in the RAW modes the lens whose own 1x is the largest at or below [z]; else the logical. */
    private fun targetFor(z: Float): CamOpt {
        if (!rawModeOn()) return logicalOpt
        val all = directs + logicalOpt
        return all.filter { it.native <= z * 1.03f }.maxByOrNull { it.native } ?: all.minByOrNull { it.native }!!
    }
    /**
     * RAW mode on a lens that has no RAW camera of its own: leave RAW out so the logical camera can switch to that lens
     * (below 1x the ultra-wide; at the tele's zoom the optical tele, far better than a 3x crop of the main sensor).
     */
    private fun sessionKind(z: Float): Int {
        if (!rawModeOn() || targetFor(z).id != logicalId) return 0
        if (z < UW_BELOW) return 1
        if (teleNative?.let { z >= it * 0.97f } == true) return if (physTeleId != null && !physRawBroken) 2 else 1
        return 0
    }
    /** The logical camera's tele lens (its own 1x on our zoom scale), when the tele has no RAW camera of its own. */
    private val teleNative: Float? by lazy { if (directs.any { it.native > 1.5f }) null else nativeZooms.filter { it > 1.5f }.minOrNull() }

    private val reconfigure = Runnable { configureFor(zoom) }
    private fun configureFor(z: Float) {
        ui.removeCallbacks(reconfigure)
        // a shot is being taken: closing its session or camera now would lose it. Switch when it is in.
        if (burstBusy || steadyWait) { ui.postDelayed(reconfigure, 250); return }
        val t = targetFor(z)
        if (t.id != camId) switchCamera(t)
        // another lens group on the same camera, or 1x <-> a RAW mode (RAW output or not): a new session
        else if (!switching && ((camId == logicalId && sessionKind(z) != confKind) || (sessionRaw != null && sessionRaw != rawModeOn())))
            holdFrame(1) { camH.post { if (device != null) startSession() } }
    }

    /**
     * Camera hand-over: the old and new camera can't stream at once (the ultra-wide is also one of camera 0's lenses,
     * and Samsung opens one rear camera at a time). LiveRenderer plays the old camera's frames slowed down from now on,
     * says how long to keep it running (pre-roll) so the banked frames cover the gap; then [action] closes / reopens.
     * The new camera only appears once its frames are good (LiveRenderer.onSwitchDone -> [handoverDone]).
     */
    private fun holdFrame(kind: Int, action: () -> Unit) {
        val l = live
        if (l == null) { action(); return }
        switching = true
        ui.removeCallbacks(releaseCover); ui.postDelayed(releaseCover, 6000)        // never stuck
        closing = true
        l.beginSwitch(kind) { preMs -> ui.postDelayed({ closing = false; l.cameraClosing(); action() }, preMs) }
    }

    /** Close the open camera and open [t] (the zoom stays as it is: the new camera shows the same view). */
    private fun switchCamera(t: CamOpt) {
        if (switching) return                                  // one at a time; re-checked when it is done
        AppLog.log(this, "Switching to camera ${t.id} (${t.label}) at zoom ${"%.2f".format(zoom)}")
        holdFrame(0) {
            activePhysical = null                              // the new camera's lens is not a logical hand-over
            closeCamera(); camId = t.id; curNative = t.native; curZr = t.zr
            applyChars(mgr.getCameraCharacteristics(t.id)); openCamera()
        }
    }

    private fun handoverDone(info: String) {
        AppLog.log(this, info)
        ui.removeCallbacks(releaseCover); releaseCover.run()
    }

    private val releaseCover = Runnable {
        switching = false
        afterCover?.let { afterCover = null; it() }
        // the zoom may have moved on to another lens while this one was switching
        if (afterCover == null && zoomAnim?.isRunning != true) { ui.removeCallbacks(reconfigure); ui.postDelayed(reconfigure, 400) }
    }

    /**
     * How much the tele's own stream is zoomed, from its physical result (crop region against its active array, and
     * its zoom ratio), so the viewfinder can crop the rest digitally to the app's zoom.
     */
    private fun teleViewfinderCrop(pr: CaptureResult) {
        val active = physTeleChars?.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return
        val crop = pr.get(CaptureResult.SCALER_CROP_REGION)
        val cropK = if (crop != null && crop.width() > 0) active.width().toFloat() / crop.width() else 1f
        val zr = pr.get(CaptureResult.CONTROL_ZOOM_RATIO)
        // a zoom ratio equal to the app's logical one is the logical value passed through; otherwise it is relative to the tele
        val shown = when { zr == null -> physTeleNative * cropK; abs(zr - zoom) < 0.02f * zoom -> zr * cropK; else -> physTeleNative * zr * cropK }
        val c = (zoom / shown).coerceIn(1f, 8f)
        live?.previewCrop = c
        if (!previewCropLogged) {
            previewCropLogged = true
            AppLog.log(this, String.format(Locale.US, "Tele viewfinder stream: crop %s of %dx%d, zoom ratio %s -> shows %.2fx, app crops x%.2f for zoom %.2f",
                crop?.let { "${it.width()}x${it.height()}" } ?: "none", active.width(), active.height(), zr?.let { "%.2f".format(it) } ?: "none", shown, c, zoom))
        }
    }

    /** The back camera to start on: a logical multi-camera with the most physical lenses, else the first back camera. */
    private fun pickLogical(): String {
        val ids = try { mgr.cameraIdList.toList() } catch (_: Throwable) { return "0" }
        val back = ids.mapNotNull { id -> try { id to mgr.getCameraCharacteristics(id) } catch (_: Throwable) { null } }
            .filter { it.second.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK }
        val logical = back.filter { it.second.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)?.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA) == true }
        return (logical.maxByOrNull { it.second.physicalCameraIds.size } ?: back.firstOrNull())?.first ?: ids.firstOrNull() ?: "0"
    }

    /** Every camera ID the phone answers for (listed, physical sub-cameras, hidden): lens, RAW, sizes. For the log. */
    private fun logCameraInventory(listed: List<String>) {
        val phys = try { chars.physicalCameraIds } catch (_: Throwable) { emptySet() }
        val ids = (listed + phys + (0..15).map { it.toString() }).distinct()
        for (id in ids) {
            val c = try { mgr.getCameraCharacteristics(id) } catch (_: Throwable) { continue }
            val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)?.toSet() ?: emptySet()
            val raw = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)?.getOutputSizes(ImageFormat.RAW_SENSOR)?.maxByOrNull { it.width.toLong() * it.height }
            val eq = CameraProbe.equiv35(c)
            val facing = when (c.get(CameraCharacteristics.LENS_FACING)) { CameraCharacteristics.LENS_FACING_BACK -> "back"; CameraCharacteristics.LENS_FACING_FRONT -> "front"; else -> "ext" }
            val kind = when { id in listed -> "listed"; id in phys -> "physical of $logicalId"; else -> "hidden" }
            AppLog.log(this, String.format(Locale.US, "Camera %s · %s · %s · %.0fmm eq (%.2fx) · RAW cap %s · RAW size %s · manual %s · logical %s · physical [%s]",
                id, kind, facing, eq, if (baseEq > 0) eq / baseEq else 0f,
                if (CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW in caps) "yes" else "no", raw?.let { "${it.width}x${it.height}" } ?: "none",
                if (CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR in caps) "yes" else "no",
                if (CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA in caps) "yes" else "no", c.physicalCameraIds.joinToString()))
        }
    }

    /** Per-camera settings that come from its characteristics (the zoom UI stays on the logical camera's scale). */
    private fun applyChars(c: CameraCharacteristics) {
        chars = c
        sensorOrientation = c.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        fpsRange = c.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)?.filter { it.upper == 60 }?.minByOrNull { it.lower }
        c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)?.getOutputSizes(SurfaceTexture::class.java)
            ?.filter { it.width * 3 == it.height * 4 && it.width >= 160 }?.minByOrNull { it.width }?.let { backdropSize = it }
    }

    private fun focusAt(nx: Float, ny: Float) {
        focusNorm = floatArrayOf(nx, ny); pushLive()
        reticle.show(nx, ny)
        viewToSensor(nx, ny).let { meter.spotU = it[0].coerceIn(0f, 1f); meter.spotV = it[1].coerceIn(0f, 1f) }
        val act = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return
        val (sx, sy) = when (sensorOrientation) { 90 -> ny to (1f - nx); 270 -> (1f - ny) to nx; 180 -> (1f - nx) to (1f - ny); else -> nx to ny }
        val half = 0.07f
        val r = Rect(((sx - half).coerceIn(0f, 1f) * act.width()).toInt(), ((sy - half).coerceIn(0f, 1f) * act.height()).toInt(),
            ((sx + half).coerceIn(0f, 1f) * act.width()).toInt(), ((sy + half).coerceIn(0f, 1f) * act.height()).toInt())
        if ((chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0) <= 0) return
        afRegions = arrayOf(MeteringRectangle(r, MeteringRectangle.METERING_WEIGHT_MAX - 1))
        camH.post {
            val s = session ?: return@post
            try {
                s.stopRepeating()
                s.capture(previewRequest().apply { set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_CANCEL) }.build(), null, camH)
                s.capture(previewRequest().apply { set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START) }.build(), null, camH)
                repeat()
            } catch (t: Throwable) { toast("Focus: ${t.message}") }
        }
    }

    private fun resetFocus() {
        afRegions = null; focusNorm = floatArrayOf(0.5f, 0.5f); reticle.hide(); pushLive()
        meter.spotU = 0.5f; meter.spotV = 0.5f
        camH.post {
            try { session?.capture(previewRequest().apply { set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_CANCEL) }.build(), null, camH) } catch (_: Throwable) {}
            repeat()
        }
    }

    private fun takePicture() {
        // the session is about to be closed for another lens or mode: a shot started now would be cut off
        if (closing) { toast("Switching — one moment"); return }
        if (burstBusy) return
        // the session isn't the one this mode needs yet (just switched): never shoot a 1x JPEG in a RAW mode instead
        if (sessionRaw != null && sessionRaw != rawModeOn()) {
            toast("Switching to ${MODE_NAMES[mode]} — one moment")
            configureFor(zoom)
            return
        }
        Shared.dropShot()
        if (burstSession) { takeBurst(); return }
        if (rawSession) { if (hdrLike) waitSteady { takeRaw(true) } else takeRaw(false); return }
        val d = device ?: return; val s = session ?: return; val r = jpegReader ?: return
        AppLog.log(this, String.format(Locale.US, "SINGLE capture · zoom %.2f · preview AE %.2f ms ISO %d · live clip %.2f%%", zoom, lastExp / 1e6, lastIso, (live?.clipFrac ?: 0f) * 100))
        val eq = baseEq * zoom
        val focus = focusNorm.copyOf()
        Shared.lensId = lens?.id ?: "planar50"; Shared.params = params.copy(view = 0)
        burstBusy = true                                       // no lens / mode switch until the JPEG is here
        val done = java.util.concurrent.atomic.AtomicBoolean(false)
        fun end(note: String?) { if (done.compareAndSet(false, true)) { burstBusy = false; if (note != null) { AppLog.log(this, "SINGLE capture: $note"); toast(note) } } }
        r.setOnImageAvailableListener({ rd ->
            try {
                rd.acquireNextImage()?.use { img ->
                    val b = img.planes[0].buffer; val bytes = ByteArray(b.remaining()).also { b.get(it) }
                    val f = File(cacheDir, "capture.jpg").apply { writeBytes(bytes) }
                    ui.post { openEditor(Uri.fromFile(f), eq, focus, true) }
                    end(null)
                }
            } catch (t: Throwable) { end("Capture failed: ${t.message}") }
        }, camH)
        try {
            s.capture(d.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                addTarget(r.surface); common()
                set(CaptureRequest.JPEG_QUALITY, 97.toByte())
                set(CaptureRequest.JPEG_ORIENTATION, sensorOrientation)
            }.build(), object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureFailed(cs: CameraCaptureSession, rq: CaptureRequest, failure: android.hardware.camera2.CaptureFailure) = end("Capture failed (reason ${failure.reason})")
            }, camH)
            camH.postDelayed({ end("Capture timed out") }, 5000)
        } catch (t: Throwable) { end("Capture failed: ${t.message}") }
    }

    /**
     * HDR+-style capture (Hasinoff et al. 2016): N identical frames, under-exposed by 1 EV (shorter exposure time, so
     * highlights keep detail and there is less motion blur), AE/AWB/focus locked, zoom fixed. Frames from a different
     * physical lens (logical-camera hand-over) are dropped. BurstMerge aligns + merges them and brightens by the gain.
     */
    private fun takeBurst() {
        val d = device ?: return; val s = session ?: return; val r = yuvReader ?: return
        if (burstBusy) return; burstBusy = true
        val hdrPlus = mode == MODE_HDRP                         // the mode may be changed while the shot is processed
        val eq = baseEq * zoom; val focus = focusNorm.copyOf()
        Shared.lensId = lens?.id ?: "planar50"; Shared.params = params.copy(view = 0)
        val exp0 = lastExp; val iso0 = lastIso
        val dark = exp0 >= 33_000_000L                                   // >= 1/30 s: low light, more frames
        val n = if (dark) BURST_MAX else 6
        val manual = manualSensor && exp0 > 0 && iso0 > 0
        // Base frames 1 EV under (noise is averaged over the burst). If part of the live frame is already clipped (a
        // lamp-lit red the preview shows as white), add a bracket: 2 frames 2-3 EV shorter still, used only where the
        // base frames clip (HDR+ with bracketing). Pushing the whole burst darker instead made the processed 8-bit
        // frames far noisier once brightened back.
        val clip = live?.clipFrac ?: 0f
        val bracket = manual && clip > 0.004f
        val nShort = if (bracket) 2 else 0
        val range = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
        val isoMin = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)?.lower ?: 50
        /** Exposure time + ISO giving exp0*iso0 / [under], shortening the exposure first, then lowering ISO. */
        fun expFor(under: Double): Pair<Long, Int> {
            val e = (exp0 / under).toLong().coerceAtLeast(range?.lower ?: 0L)
            return e to (iso0 * (exp0 / under) / e).toInt().coerceIn(isoMin, iso0)
        }
        val (expTime, isoUse) = if (manual) expFor(2.0) else 0L to iso0
        val (expShort, isoShort) = if (bracket) expFor(if (clip > 0.03f) 16.0 else 8.0) else 0L to 0
        // the brightness the merge must restore: actual exposure*ISO ratio (exposure can be clamped to the sensor minimum)
        val gain = if (manual && expTime > 0) ((exp0.toDouble() * iso0) / (expTime.toDouble() * isoUse)).toFloat().coerceIn(1f, 8f) else 1f
        val shortRatio = if (bracket) ((expTime.toDouble() * isoUse) / (expShort.toDouble() * isoShort)).toFloat() else 1f
        AppLog.log(this, String.format(Locale.US, "HDR+ capture · %d base %.2f ms ISO %d (gain %.2f) · bracket %s · live clip %.2f%% · manual %s · preview AE %.2f ms ISO %d",
            n, expTime / 1e6, isoUse, gain, if (bracket) String.format(Locale.US, "%d x %.2f ms ISO %d (x%.2f)", nShort, expShort / 1e6, isoShort, shortRatio) else "off", clip * 100, manual, exp0 / 1e6, iso0))
        val frames = ArrayList<BurstMerge.Frame>(); val ids = HashMap<Long, String?>(); val stamps = ArrayList<Long>()
        val expOf = java.util.concurrent.ConcurrentHashMap<Long, Double>()   // timestamp -> exposure time x ISO
        val done = java.util.concurrent.atomic.AtomicBoolean(false)
        toast(if (gain > 1f) String.format(Locale.US, "HDR+ · %d frames · -1 EV%s", n, if (bracket) String.format(Locale.US, " + %d at %.0f EV", nShort, -1 - kotlin.math.log2(shortRatio)) else "") else "Burst · $n frames")
        fun finish() {
            if (!done.compareAndSet(false, true)) return
            r.setOnImageAvailableListener(null, null)
            // keep frames shot by the same physical lens as the first one
            val firstId = stamps.firstOrNull()?.let { ids[it] }
            val sameLens = frames.indices.filter { ids[stamps[it]].let { id -> id == null || firstId == null || id == firstId } }
            // bracket frames: identified by their exposure (fallback: capture order)
            val isShort = { k: Int -> expOf[stamps[k]]?.let { it < expTime.toDouble() * isoUse * 0.75 } ?: (k >= n) }
            val keep = sameLens.filter { !isShort(it) }.map { frames[it] }
            val keepShort = if (bracket) sameLens.filter { isShort(it) }.map { frames[it] } else emptyList()
            AppLog.log(this, "HDR+ frames received ${frames.size} · same lens ${sameLens.size} · base ${keep.size} · bracket ${keepShort.size} · exposure results ${expOf.size}" +
                " · products " + stamps.map { expOf[it]?.let { v -> String.format(Locale.US, "%.0f", v / 1e6) } ?: "?" })
            if (keep.isEmpty()) { burstBusy = false; toast("Burst failed"); return }
            val pend = java.util.concurrent.CompletableFuture<Shared.Pending?>(); Shared.pending = pend
            Thread {
                // all frames are in: show the first one in the editor now, swap the merge in when it is done
                try {
                    val q = quickLook(keep[0], gain)
                    ui.post { openEditor(Uri.fromFile(q), eq, focus, true, pending = true, hdrPlus = hdrPlus) }
                } catch (t: Throwable) { CrashLog.record(this, t, "quick look failed") }
                try {
                    val bm = BurstMerge(); val res = bm.merge(keep, gain, keepShort, shortRatio); bm.close()
                    var bmp = Bitmap.createBitmap(res.argb, res.w, res.h, Bitmap.Config.ARGB_8888)
                    if (sensorOrientation != 0) {
                        val rot = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, android.graphics.Matrix().apply { postRotate(sensorOrientation.toFloat()) }, true)
                        bmp.recycle(); bmp = rot
                    }
                    val brk = if (res.shortUsed > 0) String.format(Locale.US, " + %d bracket (x%.1f)", res.shortUsed, res.ratio)
                        else if (!manual) " · no bracket: manual exposure unavailable" else String.format(Locale.US, " · no bracket (clip %.1f%%)", clip * 100)
                    pend.complete(Shared.Pending(bmp, 1f, false, "Merged ${res.used} frames$brk in ${res.ms} ms"))
                    AppLog.log(this, String.format(Locale.US, "HDR+ merged %d + %d bracket · ref %d · measured ratio x%.2f · %d ms · %dx%d", res.used, res.shortUsed, res.ref, res.ratio, res.ms, res.w, res.h))
                } catch (t: Throwable) {
                    CrashLog.record(this, t, "HDR+ merge failed"); toast("Merge failed: ${t.message}"); pend.complete(null)
                } finally { ui.post { burstBusy = false } }
            }.start()
        }
        r.setOnImageAvailableListener({ rd ->
            val img = try { rd.acquireNextImage() } catch (_: Throwable) { null } ?: return@setOnImageAvailableListener
            img.use { if (frames.size < n + nShort) { frames += toFrame(it); stamps += it.timestamp } }
            if (frames.size >= n + nShort) finish()
        }, camH)
        val reqs = List(n + nShort) { k ->
            val sh = k >= n
            d.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                addTarget(r.surface); common()
                set(CaptureRequest.CONTROL_AWB_LOCK, true)
                if (manual) {
                    val e = if (sh) expShort else expTime; val iso = if (sh) isoShort else isoUse
                    set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                    set(CaptureRequest.SENSOR_EXPOSURE_TIME, e); set(CaptureRequest.SENSOR_SENSITIVITY, iso)
                    set(CaptureRequest.SENSOR_FRAME_DURATION, maxOf(e, 33_333_333L))
                } else set(CaptureRequest.CONTROL_AE_LOCK, true)
                lastFocusDist?.let { fd -> set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF); set(CaptureRequest.LENS_FOCUS_DISTANCE, fd) }
            }.build()
        }
        try {
            s.captureBurst(reqs, object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(cs: CameraCaptureSession, rq: CaptureRequest, res: TotalCaptureResult) {
                    val ts = res.get(CaptureResult.SENSOR_TIMESTAMP) ?: return
                    ids[ts] = res.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID)
                    val e = res.get(CaptureResult.SENSOR_EXPOSURE_TIME); val iso = res.get(CaptureResult.SENSOR_SENSITIVITY)
                    if (e != null && iso != null) expOf[ts] = e.toDouble() * iso
                }
            }, camH)
        } catch (t: Throwable) { burstBusy = false; toast("Burst: ${t.message}"); return }
        camH.postDelayed({
            if (!done.get()) AppLog.log(this, "HDR+ timeout after 4 s with ${frames.size} of ${n + nShort} frames")
            if (frames.isNotEmpty()) finish() else if (!done.get()) { done.set(true); r.setOnImageAvailableListener(null, null); burstBusy = false; toast("Burst timed out") }
        }, 4000)
    }

    /**
     * RAW mode: a RAW_SENSOR frame + the phone's JPEG of the same capture. The RAW is developed like a linear camera
     * profile (RawDevelop); the JPEG only sets the exposure (median brightness after the Provia curve = the phone's)
     * and is what the editor shows until the develop is done. The editor then applies the absolute Fuji LUTs - the
     * input they were designed for. Falls back to the JPEG.
     *
     * Highlights: the phone's auto-exposure lets a lamp-lit colour saturate the sensor (the stock camera hides that
     * with multi-frame HDR), and what the sensor did not record no develop can bring back. So when the first RAW frame
     * has saturated areas inside the picture, the RAW is shot again 1-3 EV under it - lower ISO first (same light on
     * the sensor, more headroom), then a shorter time - and the develop brightens that frame back.
     */
    // ---------------------------------------------------------------- HDR: steady hand, motion-metered burst

    /** The RAW stream's camera: the tele's own characteristics for its physical stream. */
    private fun rawChars() = if (rawPhys != null) physTeleChars ?: chars else chars

    /** Focal length in raw pixels, orientation and OIS of [c] for the gyroscope (back cameras only). */
    private fun geomOf(c: CameraCharacteristics, rawW: Int): HdrBurst.Geom? {
        if (c.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT) return null
        val f = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: return null
        val pw = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)?.width ?: return null
        val ois = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)?.contains(CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON) == true
        return HdrBurst.Geom(f / pw * rawW, c.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90, ois)
    }

    /**
     * Share of the gyroscope's turning that reaches the picture on the camera shooting RAW now: measured on this phone's
     * own bursts when there are any (HdrBurst.stabMeasured, kept per camera; x1.5 as margin), else [OIS_LEFT] when the
     * camera reports optical stabilisation, else [STAB_UNKNOWN].
     */
    private fun stabLeft(g: HdrBurst.Geom?): Float {
        val m = getSharedPreferences("camraw", MODE_PRIVATE).getFloat("stab_" + stabKey(), Float.NaN)
        if (!m.isNaN()) return (m * 1.5f).coerceIn(0.2f, 1f)
        return if (g?.ois == true) OIS_LEFT else STAB_UNKNOWN
    }
    private fun stabKey() = rawPhys ?: camId
    /** A burst's measurement into the running value for its camera. */
    private fun stabLearn(key: String, v: Float) {
        if (v.isNaN() || v <= 0f) return
        val sp = getSharedPreferences("camraw", MODE_PRIVATE); val old = sp.getFloat("stab_$key", Float.NaN)
        val nv = (if (old.isNaN()) v else 0.6f * old + 0.4f * v).coerceIn(0.05f, 1.5f)
        sp.edit().putFloat("stab_$key", nv).apply()
        AppLog.log(this, String.format(Locale.US, "Stabilisation of camera %s: x%.2f of the turning reaches the picture (this burst x%.2f) - motion metering uses x%.2f", key, nv, v, (nv * 1.5f).coerceIn(0.2f, 1f)))
    }

    /**
     * The highest ISO that still brightens the RAW: SENSOR_MAX_ANALOG_SENSITIVITY. Above it the camera multiplies after
     * the RAW is read (digital gain, for the JPEG and the preview), so in RAW_SENSOR data a frame at ISO 1866 is as
     * bright as one at ISO 473 when the analogue limit is 403 - measured on this phone's bursts: 16.9x for 124 vs 33 ms
     * at ISO 768 vs 89 (16.8x with ISO capped at 403, 32x without); the same brightness for ISO 1866 and 473.
     */
    private fun rawGainMax(rch: CameraCharacteristics): Double {
        val r = rch.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
        return (rch.get(CameraCharacteristics.SENSOR_MAX_ANALOG_SENSITIVITY) ?: r?.upper ?: 3200).toDouble()
            .coerceIn((r?.lower ?: 50).toDouble(), (r?.upper ?: 3200).toDouble())
    }

    /** Gyroscope and camera timestamps on the same clock (needed to relate turning to frames). */
    private fun gyroSync(c: CameraCharacteristics) = gyro.available &&
        c.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE) == CameraMetadata.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME

    /** Turning speed (rad/s) above which one frame at the preview's exposure smears more than [STEADY_PX]. */
    private fun steadyLimit(): Float {
        val c = rawChars(); val g = geomOf(c, rawReader?.width ?: 4000) ?: return 0.1f
        val e = (if (rawPhys != null && lastPhysExp > 0) lastPhysExp else lastExp).coerceAtLeast(4_000_000L) * 1e-9f
        return (STEADY_PX / (g.fPx * e * stabLeft(g))).coerceIn(0.03f, 0.35f)
    }

    private fun buzz() {
        try {
            val v = (getSystemService(VIBRATOR_MANAGER_SERVICE) as android.os.VibratorManager).defaultVibrator
            v.vibrate(android.os.VibrationEffect.createWaveform(longArrayOf(0, 45, 70, 45), intArrayOf(0, 255, 0, 255), -1))
        } catch (_: Throwable) {}
    }

    private var steadyTick: Runnable = Runnable {}

    /**
     * HDR waits for a steady hand: if the phone turns faster than [steadyLimit], a double buzz and a glow at the screen
     * edges (towards where it turns) until it has been steady for 120 ms - then [action]. After 2 s it shoots anyway
     * (the burst then uses shorter frames).
     */
    private fun waitSteady(action: () -> Unit) {
        if (steadyWait || burstBusy) return
        val lim = steadyLimit()
        val r = gyro.recent(150_000_000L)
        if (r == null || r[3] <= lim) { action(); return }
        steadyWait = true; buzz()
        AppLog.log(this, String.format(Locale.US, "HDR: too much motion (%.1f deg/s, limit %.1f) - waiting for a steady hand", Math.toDegrees(r[3].toDouble()), Math.toDegrees(lim.toDouble())))
        val start = android.os.SystemClock.uptimeMillis(); var steadySince = -1L
        steadyTick = object : Runnable {
            override fun run() {
                if (!steadyWait) return
                val q = gyro.recent(150_000_000L); val sp = q?.get(3) ?: 0f
                // camera turning direction on screen: about y -> left/right, about x -> up/down
                shakeGlow.update(true, -(q?.get(1) ?: 0f), q?.get(0) ?: 0f, sp / lim)
                val now = android.os.SystemClock.uptimeMillis()
                if (sp <= lim) { if (steadySince < 0) steadySince = now } else steadySince = -1
                val ok = steadySince >= 0 && now - steadySince >= 120
                if (ok || now - start > 2000) {
                    steadyWait = false; shakeGlow.update(false, 0f, 0f, 0f)
                    AppLog.log(this@CameraActivity, if (ok) "HDR: steady after ${now - start} ms" else "HDR: still moving after 2 s - shooting with short frames")
                    action(); return
                }
                ui.postDelayed(this, 30)
            }
        }
        ui.post(steadyTick)
    }

    /** The burst after the auto-exposed frame: per frame exposure, ISO and frame duration; [bracket]: HDR+ ([nShort]
     *  short frames first, then long ones). [e] / [iso]: the (first) short frames', for the noise profile. */
    private class BurstPlan(val e: Long, val iso: Int, val frames: Int, val u: Float, val frameDur: Long, val note: String,
                            val es: LongArray = LongArray(frames) { e }, val isos: IntArray = IntArray(frames) { iso },
                            val durs: LongArray = LongArray(frames) { frameDur }, val bracket: Boolean = false, val nShort: Int = frames)

    /**
     * HDR+ bracket from the preview's exposure: short frames under it so the highlights the preview clips fit (1 EV
     * under with nothing clipped, up to 3 EV), long frames over it by as much as the preview has deep shadow (1 to 3 EV),
     * the two at most [HDRP_MAX_RATIO] apart. Lower ISO first for the short frames; the long ones as long as the hand
     * allows (motion metering: at most [BLUR_PX] of smear), then a higher ISO to make up the rest.
     */
    private fun planBracket(phys: String?, rch: CameraCharacteristics, rawW: Int, rawH: Int): BurstPlan? {
        val pe = if (phys != null) lastPhysExp else lastExp; val pi = if (phys != null) lastPhysIso else lastIso
        if (pe <= 0 || pi <= 0) return null
        val isoR = rch.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE); val expR = rch.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
        val isoMin = isoR?.lower ?: 50; val isoMax = isoR?.upper ?: 3200
        val eMin = (expR?.lower ?: 100_000L).toDouble(); val eMaxSensor = (expR?.upper ?: 1_000_000_000L).toDouble()
        val clip = live?.clipFrac ?: 0f; val dark = live?.darkFrac ?: 0f
        val uS = if (clip > 0.12f) 8.0 else if (clip > 0.03f) 4.0 else 2.0
        var uL = if (dark > 0.3f) 8.0 else if (dark > 0.1f) 4.0 else 2.0
        if (uS * uL > HDRP_MAX_RATIO) uL = HDRP_MAX_RATIO / uS
        // brightness in the RAW: time x ISO only up to the sensor's analogue limit (rawGain) - above it the phone
        // multiplies after the RAW, so a frame 'at ISO 473' was as bright in the RAW as one at ISO 1866
        val aMax = rawGainMax(rch)
        val product = pe.toDouble() * minOf(pi.toDouble(), aMax)
        val geom = geomOf(rch, rawW)
        val w = gyro.recent(150_000_000L)?.get(3) ?: 0f
        val rate = w * (geom?.fPx ?: 0f) * stabLeft(geom)          // px/s
        val eMotion = if (rate > 1f) maxOf(4e6, BLUR_PX / rate * 1e9) else 1e9
        // Light is gathered by exposure TIME only; ISO sets where the frame clips (and, above the sensor's analogue
        // range, is plain multiplication). So:
        // short frames - the highlights: the same light as the preview with the ISO lowered (the time kept, up to
        // HDR+'s 66 ms per frame and what the hand allows), only then a shorter time
        var isoS = maxOf(isoMin.toDouble(), minOf(pi.toDouble(), aMax) / uS); var eS = product / uS / isoS
        val eCapS = minOf(eMotion, 66e6)
        if (eS > eCapS) { eS = eCapS; isoS = minOf(aMax, product / uS / eS) }
        eS = eS.coerceIn(eMin, eMaxSensor)
        // long frames - the shadows: as long a time as the hand allows (LONG_BLUR x the short frames' smear, 1/8 s at
        // most, never shorter than the short frames), then the ISO for the brightness asked
        val pL = product * uL
        val eCapL = minOf(maxOf(eMotion * LONG_BLUR, eS), LONG_MAX_NS, eMaxSensor)
        var eL = minOf(eCapL, pL / isoMin).coerceIn(eMin, eMaxSensor)
        val isoL = (pL / eL).coerceIn(isoMin.toDouble(), maxOf(isoMin.toDouble(), aMax))
        val minDur = try { rch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)?.getOutputMinFrameDuration(ImageFormat.RAW_SENSOR, Size(rawW, rawH)) } catch (_: Throwable) { null } ?: 33_333_333L
        val nS = HDRP_SHORT; val nL = HDRP_LONG; val n = nS + nL
        val es = LongArray(n) { if (it < nS) eS.toLong() else eL.toLong() }
        val isos = IntArray(n) { if (it < nS) isoS.roundToInt() else isoL.roundToInt() }
        val durs = LongArray(n) { maxOf(es[it], minDur) }
        val ratio = (eL * isoL) / (eS * isoS)
        val note = String.format(Locale.US, "HDR+ plan · preview %.2f ms ISO %d · live clip %.1f%% dark %.1f%% · turning %.1f deg/s = %.0f px/s -> %d short %.2f ms ISO %d (%.0f EV under) + %d long %.2f ms ISO %d (%.1f EV over) · bracket %.1f EV · light gathered %.0f ms (preview frame %.0f ms) · picture moves x%.2f of the turning",
            pe / 1e6, pi, clip * 100, dark * 100, Math.toDegrees(w.toDouble()), rate, nS, eS / 1e6, isoS.roundToInt(), kotlin.math.log2(uS), nL, eL / 1e6, isoL.roundToInt(),
            kotlin.math.log2(eL * isoL / product), kotlin.math.log2(ratio), (nS * eS + nL * eL) / 1e6, pe / 1e6, stabLeft(geom)) +
            String.format(Locale.US, " · RAW gain up to ISO %.0f", aMax)
        return BurstPlan(eS.toLong(), isoS.roundToInt(), n, uS.toFloat(), durs[0], note, es, isos, durs, bracket = true, nShort = nS)
    }

    /**
     * The HDR burst from the preview's exposure (which the still frame matches): [u] under it for the highlights when
     * the preview clips, then motion metering - each frame short enough that the measured turning smears at most
     * [BLUR_PX] (ISO raised to keep the brightness), and more frames when they got shorter. Null: no preview exposure.
     */
    private fun planBurst(phys: String?, rch: CameraCharacteristics, rawW: Int, rawH: Int): BurstPlan? {
        val pe = if (phys != null) lastPhysExp else lastExp; val pi = if (phys != null) lastPhysIso else lastIso
        if (pe <= 0 || pi <= 0) return null
        val isoR = rch.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE); val expR = rch.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
        val isoMin = isoR?.lower ?: 50; val isoMax = isoR?.upper ?: 3200
        val clip = live?.clipFrac ?: 0f
        val u = if (clip > 0.12f) 4f else if (clip > 0.015f) 2f else 1f
        // brightness in the RAW: time x ISO only up to the sensor's analogue limit (rawGain)
        val aMax = rawGainMax(rch)
        val product = pe.toDouble() * minOf(pi.toDouble(), aMax) / u
        // under-exposing: lower ISO first (same light, more headroom), then a shorter time
        var iso = maxOf(isoMin.toDouble(), minOf(pi.toDouble(), aMax) / u); var e = product / iso
        val eBase = e
        val geom = geomOf(rch, rawW)
        val w = gyro.recent(150_000_000L)?.get(3) ?: 0f
        val rate = w * (geom?.fPx ?: 0f) * stabLeft(geom)          // px/s
        if (rate > 1f) {
            val eMax = maxOf(4e6, BLUR_PX / rate * 1e9)
            if (e > eMax) { e = eMax; iso = product / e; if (iso > aMax) { iso = aMax; e = product / iso } }
        }
        e = e.coerceIn((expR?.lower ?: 100_000L).toDouble(), (expR?.upper ?: 1_000_000_000L).toDouble())
        val nBase = if (pe >= 33_000_000L || u >= 3.9f) RAW_HDR_MAX else RAW_HDR_N
        val frames = kotlin.math.ceil((nBase - 1) * eBase / e - 1e-6).toInt().coerceIn(nBase - 1, RAW_HDR_LIMIT - 1)
        val minDur = try { rch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)?.getOutputMinFrameDuration(ImageFormat.RAW_SENSOR, Size(rawW, rawH)) } catch (_: Throwable) { null } ?: 33_333_333L
        val dur = maxOf(e.toLong(), minDur)
        val note = String.format(Locale.US, "HDR plan · preview %.2f ms ISO %d · live clip %.1f%% -> %.0f EV under · turning %.1f deg/s = %.0f px/s%s -> %d frames of %.2f ms ISO %d · every %.1f ms (RAW min %.1f ms)",
            pe / 1e6, pi, clip * 100, kotlin.math.log2(u), Math.toDegrees(w.toDouble()), rate, if (geom?.ois == true) " after OIS" else "",
            frames + 1, e / 1e6, iso.roundToInt(), dur / 1e6, minDur / 1e6)
        return BurstPlan(e.toLong(), iso.roundToInt(), frames, u, dur, note)
    }

    /** RAW capture; [hdr]: then a burst at the chosen exposure, merged on the RAW data (RawMerge) before the develop. */
    private fun takeRaw(hdr: Boolean = false) {
        val phys = rawPhys                                   // tele physical RAW stream (else the open camera's own RAW)
        val d = device ?: return; val s = session ?: return; val jr = jpegReader ?: return; val rr = (if (phys != null) physRawReader else rawReader) ?: return
        val rch = if (phys != null) physTeleChars ?: chars else chars
        /** The RAW frame's own metadata: for the physical stream, that sub-camera's part of the result. */
        fun meta(res: TotalCaptureResult): CaptureResult = phys?.let { res.physicalCameraResults[it] } ?: res
        if (burstBusy) return; burstBusy = true
        val hdrPlus = hdr && mode == MODE_HDRP               // the mode may be changed while the shot is processed
        // the meter's reading for this shot (DNG tags, RAW develop exposure); its RAW frames stop while the capture runs
        val shotMeter = if (meter.enabled) meter.shot() else null
        val meterDrives = driveExposure() != null
        meter.paused = true
        if (meterStreaming) try { meterStreaming = false; s.setRepeatingRequest(previewRequest().build(), repeatCallback, camH) } catch (_: Throwable) {}
        val eq = baseEq * zoom; val focus = focusNorm.copyOf(); val z = zoom
        Shared.lensId = lens?.id ?: "planar50"; Shared.params = params.copy(view = 0)
        // RAW is the active sensor's full field; the picture is its centre 1/crop (the JPEG gets that from the ISP)
        // a logical RAW stream is always the main sensor; a physical / own-camera RAW is that lens' full field
        val native = if (phys != null) physTeleNative else if (camId != logicalId) curNative else 1f
        val crop = (z / native).coerceAtLeast(1f)
        val range = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
        val isoMin = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)?.lower ?: 50
        AppLog.log(this, String.format(Locale.US, (if (hdr) "HDR " else "") + (if (phys != null) "tele (physical $phys) " else if (camId != logicalId) "camera $camId " else "") + "RAW capture · zoom %.2f (crop %.2f) · preview AE %.2f ms ISO %d · live clip %.2f%% · manual %s",
            z, crop, lastExp / 1e6, lastIso, (live?.clipFrac ?: 0f) * 100, manualSensor))
        var jpeg: ByteArray? = null; var rawImg: Image? = null; var rawRes: TotalCaptureResult? = null
        var shot = 0                                   // RAW frames requested so far
        var under = 1f                                 // exposure of the current RAW frame: the first frame's / under
        var best: RawDevelop.Input? = null; var bestClip = 0f; var bestUnder = 1f; var bestRes: TotalCaptureResult? = null
        val done = java.util.concurrent.atomic.AtomicBoolean(false)
        var onRaw: () -> Unit = {}
        var watchdog = Runnable {}
        // HDR merge state: frames after the reference go straight to the merger (one worker, frames dropped once added)
        var merger: RawMerge? = null; var mergeWant = 0; var mergeGot = 0; var mergeU = 1f; var mergeRes: TotalCaptureResult? = null
        val mergeExec = java.util.concurrent.Executors.newSingleThreadExecutor()
        val mergeDone = java.util.concurrent.atomic.AtomicBoolean(false)
        // HDR: the editor opens on the phone's JPEG as soon as the burst is in (the camera may close then: the merge and
        // develop only need the copied frames), and the merged develop swaps in when ready
        var earlyPend: java.util.concurrent.CompletableFuture<Shared.Pending?>? = null
        // HDR, fast path: the whole burst goes in one request with the auto-exposed frame (no gap while that frame is
        // read and checked), at the preview's exposure split by motion metering; merged on the GPU (HdrBurst)
        val plan = if (hdr && manualSensor) (if (hdrPlus) planBracket(phys, rch, rr.width, rr.height) else planBurst(phys, rch, rr.width, rr.height)) else null
        var hb: HdrBurst? = null; var hbGot = 0; var hbMeta: RawDevelop.Input? = null; var hbRes: TotalCaptureResult? = null
        var imgIdx = 0; var aeTs = 0L
        val hbDone = java.util.concurrent.atomic.AtomicBoolean(false)
        // the phone's JPEG at a quarter of its size, decoded once, off the capture's way (in HDR beside the merge): its median
        // brightness sets the exposure, its colours the colour match, its look the phone look
        var small: java.util.concurrent.CompletableFuture<SmallJpeg>? = null
        fun smallJpeg(jb: ByteArray) = small ?: java.util.concurrent.CompletableFuture.supplyAsync { SmallJpeg.of(jb) }.also { small = it }
        fun openEarly() {
            val jb = jpeg ?: return
            smallJpeg(jb)
            if (earlyPend != null) return
            val pend = java.util.concurrent.CompletableFuture<Shared.Pending?>(); Shared.pending = pend; earlyPend = pend
            val fj = File(cacheDir, "capture.jpg").apply { writeBytes(jb) }
            ui.post { openEditor(Uri.fromFile(fj), eq, focus, true, pending = true, hdrPlus = hdrPlus) }
        }
        fun stopReaders() {
            camH.removeCallbacks(watchdog); jr.setOnImageAvailableListener(null, null); rr.setOnImageAvailableListener(null, null); rawImg?.close(); rawImg = null
            try { while (true) (rr.acquireNextImage() ?: break).close() } catch (_: Throwable) {}     // nothing stale for the next shot
            // meter frames again (a RAW reader in the repeating request must always be drained)
            meter.paused = false
            camH.post { if (device != null && session != null) { meterReader()?.let { installMeterListener(it) }; repeat() } }
        }
        fun openJpeg() {
            if (!done.compareAndSet(false, true)) return
            stopReaders()
            hb?.close()
            val jb = jpeg ?: run { ui.post { burstBusy = false }; toast("Capture failed"); return }
            val f = File(cacheDir, "capture.jpg"); f.writeBytes(jb)
            ui.post { burstBusy = false; openEditor(Uri.fromFile(f), eq, focus, true, hdrPlus = hdrPlus) }
        }
        /**
         * Develop [inp] (shot [u] times under auto-exposure, capture result [rres]): open the editor on the phone's JPEG,
         * swap the develop in when done. The RAW frame itself is saved as a DNG to Pictures/CamRaw.
         */
        fun finish(inp: RawDevelop.Input, u: Float, rres: TotalCaptureResult?, tag: String = "RAW") {
            val jb = jpeg ?: return
            if (!done.compareAndSet(false, true)) { inp.merged?.close(); return }
            try { stopReaders() } catch (_: Throwable) {}            // HDR: the camera may already be closed
            val early = earlyPend
            val pend = early ?: java.util.concurrent.CompletableFuture<Shared.Pending?>().also { Shared.pending = it }
            if (early == null) {
                val fj = File(cacheDir, "capture.jpg").apply { writeBytes(jb) }
                ui.post { openEditor(Uri.fromFile(fj), eq, focus, true, pending = true, hdrPlus = hdrPlus) }
            }
            /**
             * EV this frame's data is exposed at: its own result's N, t, S; a fast HDR merge is scaled to whichever frame it
             * picked as reference, so it is measured against frame 0 (auto-exposed, known EV) by the ratio of their levels.
             */
            fun captureEv(): Float {
                val r = rres ?: return Float.NaN
                val base = Meter.evOf(meta(r), rch)
                val m0 = hbMeta
                if (m0 == null || inp === m0) return base
                return try {
                    RawDevelop().use { d ->
                        val a = d.stats(inp, crop); val b = d.stats(m0, crop)
                        val nq = minOf(a.size, b.size) / 3; val ra = FloatArray(nq); val rb = FloatArray(nq); var k = 0
                        for (i in 0 until nq) {
                            val g = b[i * 3 + 1]
                            if (g > 0.003f && maxOf(b[i * 3], g, b[i * 3 + 2]) < 0.9f) { ra[k] = a[i * 3 + 1]; rb[k++] = g }
                        }
                        ra.sort(0, k); rb.sort(0, k)
                        if (k < 50) Float.NaN else base - kotlin.math.log2(ra[k / 2] / rb[k / 2])
                    }
                } catch (_: Throwable) { Float.NaN }
            }
            Thread {
                var prep: java.util.concurrent.Future<GpuDevelop>? = null; var kept = false
                try {
                    val t0 = System.currentTimeMillis()
                    val sj = smallJpeg(jb)
                    // the GPU does the develop's first half - all that no exposure or colour changes - while the CPU measures the
                    // exposure and colours (very large sensors: CPU develop, in superpixels)
                    if (inp.w * inp.h <= 20_000_000) prep = Gpu.submit { c -> RawDevelop().use { d -> GpuDevelop(c, inp, d.plan(inp, 0f, crop = crop, gpuStats = true)) } }
                    val evCap = captureEv()
                    if (meter.saveDng && rres != null) try { AppLog.log(this, "RAW saved " + saveMeteredDng(inp, meta(rres), rch, shotMeter, evCap)) } catch (t: Throwable) { AppLog.log(this, "DNG save failed: ${t.message}") }
                    val j = sj.get(); val target = j.median
                    // the HAL turns the JPEG's pixels by JPEG_ORIENTATION, or only tags it: a landscape JPEG was not turned
                    val jrot = if ((sensorOrientation == 90 || sensorOrientation == 270) && j.w > j.h) 0 else sensorOrientation
                    var matchInv: FloatArray? = null; var phone: PhoneLook.Map? = null
                    val rotJ = ((sensorOrientation - jrot) % 360 + 360) % 360
                    val out = RawDevelop().use { dev ->
                        val cm = try { dev.matchColour(inp, crop, j.linear(), j.w / 2, j.h / 2, jrot) } catch (t: Throwable) { RawDevelop.ColourMatch(floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f), "colour match failed: ${t.message}") }
                        AppLog.log(this, "RAW " + cm.info)
                        matchInv = RawDevelop.inverse3(cm.m)
                        val inpC = dev.withMatrix(inp, cm.m)
                        val st = dev.stats(inpC, crop)
                        // RAW EV: METER - the gain that puts the metered grey (EV_render) at 0.18 scene-linear (design doc
                        // "Using the meter in RAW processing"); else match the phone JPEG's median as before
                        val meterEv = shotMeter?.takeIf { meter.rawFromMeter && !evCap.isNaN() }?.let { kotlin.math.log2(LightMeter.renderGain(it.evRender, evCap, it.yTarget)) }
                        if (meterEv != null) AppLog.log(this, String.format(Locale.US, "RAW exposure from the meter: %s EV_render %.2f · EV_capture %.2f · Y_target %.4f%s -> %+.2f EV",
                            shotMeter.mode.label, shotMeter.evRender, evCap, shotMeter.yTarget, if (shotMeter.calMeasured) "" else " (uncalibrated)", meterEv))
                        val ev = meterEv ?: dev.solveExposure(st, FilmSim.cpu(this, FilmSim.PROVIA, true), target)
                        val wp = dev.whitePoint(st, ev)
                        var cpuIn: RawDevelop.Input? = null; var shot: GpuDevelop? = null
                        val gpu = prep?.let { pr -> try {
                            val g = pr.get(); val inv = PhoneLook.proviaInverse(this); val cells = j.cells(rotJ)
                            val o = Gpu.run { c ->
                                g.render(dev.replan(g.plan, ev, wp, ccm = inpC.ccm), sensorOrientation, crop)
                                // PHONE LOOK: the phone JPEG's large-scale look, registered to the develop (editor COLOR tab), from the
                                // picture where it is
                                try {
                                    val t1 = System.currentTimeMillis(); val cl = g.grid(PhoneLook.cell(g.size.first, g.size.second))
                                    try { phone = GpuLook(c).build(cl, cells.a, cells.w, cells.h, inv) } finally { c.del(cl) }
                                    AppLog.log(this, "RAW " + (phone?.info ?: "phone look: JPEG did not line up with the develop") + " · ${System.currentTimeMillis() - t1} ms")
                                } catch (t: Throwable) { AppLog.log(this, "RAW phone look failed: ${t.message}") }
                                g.read().also { g.dropPicture() }
                            }
                            shot = g; o
                        } catch (t: Throwable) {
                            AppLog.log(this, "GPU develop failed (${(t as? java.util.concurrent.ExecutionException)?.cause ?: t}) - CPU develop instead")
                            cpuIn = inpC.onCpu()            // the merged colours out of the GPU, if they can still be had
                            Gpu.reset(); null
                        } }
                        // HDR+ only: its exposure is set after the shot by developing the RAW again (the editor), from the half
                        // that is done; the other modes change exposure on the finished picture, at once
                        if (tag.startsWith("HDR+")) {
                            Shared.devShot = Shared.DevShot((cpuIn ?: inpC).mosaicOnly(), ev, st, sensorOrientation, crop).also { it.gpu = shot }
                            kept = shot != null
                        }
                        inp.merged?.close()
                        // the half-float copy needs ~100 MB of native memory more: if memory runs out, the 8-bit develop
                        gpu ?: (cpuIn ?: inpC).let { ci -> try { dev.develop(ci, ev, white = wp, crop = crop, hdr = true) }
                        catch (e: OutOfMemoryError) {
                            AppLog.log(this, "RAW develop: out of memory with the half-float copy - 8-bit develop instead"); System.gc()
                            dev.develop(ci, ev, white = wp, crop = crop, hdr = false)
                        } }
                    }
                    // the half-float develop (highlights above white kept) when there is one, else the 8-bit
                    fun framed(src: Bitmap): Bitmap {
                        var b = src
                        if (crop > 1.01f) {
                            val cw = (b.width / crop).toInt(); val ch = (b.height / crop).toInt()
                            val c = Bitmap.createBitmap(b, (b.width - cw) / 2, (b.height - ch) / 2, cw, ch); b.recycle(); b = c
                        }
                        if (sensorOrientation != 0) {
                            val rot = Bitmap.createBitmap(b, 0, 0, b.width, b.height, android.graphics.Matrix().apply { postRotate(sensorOrientation.toFloat()) }, true)
                            b.recycle(); b = rot
                        }
                        return b
                    }
                    // (the GPU develop writes it cropped and upright already: no bitmaps to crop and turn here)
                    fun fr(b: Bitmap) = if (out.upright) b else framed(b)
                    val bmp = fr(out.f16?.let { val b = LosslessImage.f16Bitmap(out.w, out.h, it); NativeMem.free(it); b } ?: Bitmap.createBitmap(out.argb, out.w, out.h, Bitmap.Config.ARGB_8888))
                    // (the CPU develop: the phone look from its 8-bit picture, on the CPU too)
                    if (!out.upright) try {
                        val t1 = System.currentTimeMillis()
                        val dv = if (out.f16 != null) fr(Bitmap.createBitmap(out.argb, out.w, out.h, Bitmap.Config.ARGB_8888)) else bmp
                        val fd = PhoneLook.cell(dv.width, dv.height); val cells = j.cells(rotJ)
                        val dc = PhoneLook.boxDown({ x, y, w, h, o -> dv.getPixels(o, 0, w, x, y, w, h) }, dv.width, dv.height, fd)
                        phone = PhoneLook.build(dc, dv.width / fd, dv.height / fd, cells.a, cells.w, cells.h, PhoneLook.proviaInverse(this))
                        if (dv !== bmp) dv.recycle()
                        AppLog.log(this, "RAW " + (phone?.info ?: "phone look: JPEG did not line up with the develop") + " · ${System.currentTimeMillis() - t1} ms")
                    } catch (t: Throwable) { AppLog.log(this, "RAW phone look failed: ${t.message}") }
                    val hl = (if (u > 1.2f) String.format(Locale.US, " · shot %.1f EV under for the highlights", -kotlin.math.log2(u)) else "") +
                        (shotMeter?.takeIf { meter.rawFromMeter && !evCap.isNaN() }?.let { String.format(Locale.US, " · metered %s EV %.1f", it.mode.label, it.evRender) } ?: "")
                    // every RAW-based shot keeps its light map, for metering in the editor afterwards. A fast HDR merge is read
                    // from its auto-exposed frame 0 (a real frame with its own result); the merged data's exposure is evCap
                    if (rres != null) try {
                        val m0 = hbMeta?.takeIf { inp !== it }
                        val g = meterGridOf(m0 ?: inp, meta(rres), rch, phys ?: camId, crop)
                        val evData = if (m0 != null) evCap + (g.evFrame - Meter.evOf(meta(rres), rch)) else g.evFrame
                        if (!evData.isNaN()) {
                            Shared.meterShot = Shared.MeterShot(g, evData, out.ev, sensorOrientation, crop)
                            AppLog.log(this, String.format(Locale.US, "Light map kept with the shot · EV of the developed data %.2f · matrix reads EV %.2f · developed at %+.2f EV · Y_target %.4f",
                                evData, LightMeter.read(g, LightMeter.Mode.MATRIX).ev, out.ev, g.yTarget))
                        }
                    } catch (t: Throwable) { AppLog.log(this, "No light map for this shot (${t.message})") }
                    pend.complete(Shared.Pending(bmp, out.whiteT, true,
                        String.format(Locale.US, "%s %dx%d · %+.1f EV%s · %d ms", tag, out.w, out.h, out.ev, hl, System.currentTimeMillis() - t0), matchInv, phone))
                    AppLog.log(this, String.format(Locale.US, "RAW developed %dx%d · target median %.3f · EV %+.2f · frame x%.2f under AE · zoom crop %.2f · %d ms · %s",
                        out.w, out.h, target, out.ev, u, crop, System.currentTimeMillis() - t0, out.info))
                    try { RawDevelop().use { AppLog.log(this, "RAW colour probe (linear sRGB, before exposure) · " + it.colourProbe(inp, crop)) } } catch (_: Throwable) {}
                } catch (t: Throwable) {
                    CrashLog.record(this, t, "RAW develop failed"); toast("RAW develop failed — keeping JPEG"); pend.complete(null)
                } finally {
                    ui.post { burstBusy = false }
                    inp.merged?.close()
                    if (!kept) prep?.let { p -> try { p.get().close() } catch (_: Throwable) {} }
                }
            }.start()
        }
        /** HDR: the merged burst, developed like a single RAW frame (merge worker thread). */
        fun mergedFinish() {
            if (!mergeDone.compareAndSet(false, true)) return
            val m = merger ?: return
            val inp = try { m.result() } catch (t: Throwable) { CrashLog.record(this, t, "RAW merge failed"); null } finally { m.close() }
            AppLog.log(this, String.format(Locale.US, "HDR merged %d RAW frames · average %.2f frames per pixel", m.frames, m.meanFrames()))
            inp?.let { finish(it, mergeU, mergeRes, "HDR ${m.frames}× RAW") } ?: run { toast("HDR merge failed"); earlyPend?.complete(null) }
            mergeExec.shutdown()
        }
        /** Fast HDR: all frames in (or [force]: timed out) and frame 0 read -> merge on the GPU, develop. */
        fun hbFinish(force: Boolean = false) {
            val b = hb ?: return; val meta = hbMeta ?: return; val p = plan ?: return
            if (!force && hbGot < p.frames) return
            if (!hbDone.compareAndSet(false, true)) return
            camH.removeCallbacks(watchdog)
            openEarly()
            val nFr = hbGot + 1
            val sk = stabKey()
            b.finish(meta).whenComplete { inp, _ ->
                stabLearn(sk, b.stabMeasured)
                b.close()
                if (inp == null) AppLog.log(this, "HDR merge failed - developing the auto-exposed frame alone")
                finish(inp ?: meta, if (inp != null) p.u else 1f, hbRes, if (inp != null) (if (p.bracket) "HDR+ ${nFr}× RAW bracket" else "HDR ${nFr}× RAW") else "RAW")
            }
        }
        /** The exposure is settled on [inp]: RAW develops it; HDR first shoots more frames like it and merges them. */
        fun settle(inp: RawDevelop.Input, u: Float, res: TotalCaptureResult?) {
            val mr = res?.let { meta(it) }                 // the RAW lens' own exposure (tele: its physical result)
            val e = mr?.get(CaptureResult.SENSOR_EXPOSURE_TIME); val iso = mr?.get(CaptureResult.SENSOR_SENSITIVITY)
            if (!hdr || !manualSensor || res == null || e == null || iso == null || e <= 0 || iso <= 0) { finish(inp, u, res); return }
            val n = if (e >= 33_000_000L || u >= 3.9f) RAW_HDR_MAX else RAW_HDR_N
            merger = RawMerge(inp); mergeWant = n - 1; mergeU = u; mergeRes = res
            AppLog.log(this, String.format(Locale.US, "HDR burst · %d more RAW frames at %.2f ms ISO %d", n - 1, e / 1e6, iso))
            toast("HDR · $n RAW frames")
            camH.removeCallbacks(watchdog); camH.postDelayed(watchdog, 4000L + n * 1500L)
            try {
                s.captureBurst(List(n - 1) {
                    d.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                        addTarget(rr.surface); common()
                        set(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE, CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE_ON)
                        set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                        set(CaptureRequest.SENSOR_EXPOSURE_TIME, e); set(CaptureRequest.SENSOR_SENSITIVITY, iso)
                        set(CaptureRequest.SENSOR_FRAME_DURATION, maxOf(e, 33_333_333L))
                        set(CaptureRequest.CONTROL_AWB_LOCK, true)
                        lastFocusDist?.let { fd -> set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF); set(CaptureRequest.LENS_FOCUS_DISTANCE, fd) }
                    }.build()
                }, null, camH)
            } catch (t: Throwable) {
                AppLog.log(this, "HDR burst not started: ${t.message}"); merger?.close(); merger = null; finish(inp, u, res)
            }
        }
        /** RAW frame number shot + 1: the first with the JPEG on auto-exposure, later ones RAW only at [e] ns, ISO [iso]. */
        fun shoot(e: Long, iso: Int) {
            shot++; val n = shot; val first = n == 1
            camH.removeCallbacks(watchdog); camH.postDelayed(watchdog, 5000)
            try {
                s.capture(d.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                    addTarget(rr.surface); common()
                    set(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE, CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE_ON)
                    if (first) {
                        addTarget(jr.surface)
                        set(CaptureRequest.JPEG_QUALITY, 97.toByte()); set(CaptureRequest.JPEG_ORIENTATION, sensorOrientation)
                    } else {
                        set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                        set(CaptureRequest.SENSOR_EXPOSURE_TIME, e); set(CaptureRequest.SENSOR_SENSITIVITY, iso)
                        set(CaptureRequest.SENSOR_FRAME_DURATION, maxOf(e, 33_333_333L))
                        set(CaptureRequest.CONTROL_AWB_LOCK, true)
                        lastFocusDist?.let { fd -> set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF); set(CaptureRequest.LENS_FOCUS_DISTANCE, fd) }
                    }
                }.build(), object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureCompleted(cs: CameraCaptureSession, rq: CaptureRequest, res: TotalCaptureResult) { if (n == shot) { rawRes = res; onRaw() } }
                    override fun onCaptureFailed(cs: CameraCaptureSession, rq: CaptureRequest, failure: android.hardware.camera2.CaptureFailure) {
                        if (n != shot || done.get()) return
                        AppLog.log(this@CameraActivity, "RAW frame $n failed (reason ${failure.reason})")
                        best?.let { finish(it, bestUnder, bestRes) } ?: openJpeg()
                    }
                }, camH)
            } catch (t: Throwable) {
                AppLog.log(this, "RAW frame $n not started: ${t.message}")
                best?.let { finish(it, bestUnder, bestRes) } ?: run { done.set(true); stopReaders(); burstBusy = false; toast("RAW: ${t.message}") }
            }
        }
        onRaw = fun() {
            val img = rawImg ?: return; val res = rawRes ?: return
            if (jpeg == null || done.get()) return
            rawImg = null; rawRes = null
            val inp = try { rawInput(img, meta(res), rch).let { i -> if (phys != null) teleWb(i, res, rch) else i } } catch (t: Throwable) { CrashLog.record(this, t, "RAW read failed"); null } finally { img.close() }
            if (inp == null) {
                best?.let { finish(it, bestUnder, bestRes) } ?: run { AppLog.log(this, "RAW unavailable, using JPEG"); toast("RAW unavailable — using JPEG"); openJpeg() }
                return
            }
            val expR = meta(res).get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L; val isoR = meta(res).get(CaptureResult.SENSOR_SENSITIVITY) ?: 0
            // saturated quads inside the picture: any colour, two or more colours, red, green, blue
            val c = try { RawDevelop().use { it.clipped(inp, crop) } } catch (t: Throwable) { FloatArray(5) }
            AppLog.log(this, String.format(Locale.US, "RAW frame %d %dx%d cfa %d · black %s white %.0f · WB gains %s · exp %.2f ms ISO %d (planned x%.2f under) · clipped in picture %.2f%% (2+ colours %.2f%%, R %.2f%% G %.2f%% B %.2f%%) · shading map %s",
                shot, inp.w, inp.h, inp.cfa, inp.black.joinToString("/") { "%.0f".format(it) }, inp.white, inp.gains.joinToString("/") { "%.2f".format(it) },
                expR / 1e6, isoR, under, c[0] * 100, c[1] * 100, c[2] * 100, c[3] * 100, c[4] * 100, if (inp.shading != null) "${inp.mapW}x${inp.mapH}" else "none"))
            if (shot == 1) AppLog.log(this, "RAW colour matrix " + inp.ccm.joinToString(" ") { "%.3f".format(it) })
            if (shot == 1 && phys != null) AppLog.log(this, "RAW from physical $phys · active lens ${res.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID)} · physical result ${if (res.physicalCameraResults.containsKey(phys)) "yes" else "no"}")
            hb?.let { b ->
                hbMeta = inp; hbRes = res
                b.noiseIso = isoR; b.burstIso = plan?.iso ?: isoR
                b.noiseProfile = meta(res).get(CaptureResult.SENSOR_NOISE_PROFILE)?.takeIf { it.isNotEmpty() }?.let { np ->
                    floatArrayOf(np.map { it.first }.average().toFloat(), np.map { it.second }.average().toFloat()) }
                AppLog.log(this, "HDR noise profile " + (b.noiseProfile?.let { String.format(Locale.US, "%.2e*x + %.2e (camera)", it[0], it[1]) } ?: "not reported - measuring"))
                b.frame(0, inp.data, aeTs, expR, isoR)
                hbFinish(); return
            }
            val prev = best
            if (prev != null && c[0] > 0.75f * bestClip) {
                // much less exposure, about as much saturated: a light source, not a lit surface. Keep the cleaner frame.
                AppLog.log(this, "RAW: under-exposing did not help (light source in frame), keeping the previous frame")
                settle(prev, bestUnder, bestRes); return
            }
            best = inp; bestClip = c[0]; bestUnder = under; bestRes = res
            val manual = manualSensor && expR > 0 && isoR > 0
            // the meter chose this exposure (ETTR protects highlights by itself): no automatic darker re-shoot
            if (!manual || meterDrives || shot >= 3 || under > 7.9f || c[0] < RAW_CLIP_OK) { settle(inp, under, res); return }
            // far over (large areas, or two colours gone): 2 EV at once, else 1 EV; at most 3 EV in total
            val f = minOf(8f / under, if (c[0] > 0.02f || c[1] > RAW_CLIP_OK) 4f else 2f)
            val iso = Math.round(isoR / f).coerceIn(minOf(isoMin, isoR), isoR)
            val lo = minOf(range?.lower ?: 1L, expR)
            val e = (expR * (isoR.toDouble() / f / iso)).toLong().coerceIn(lo, expR)
            val got = (expR.toDouble() * isoR / (e.toDouble() * iso)).toFloat()
            if (got < 1.3f) { AppLog.log(this, "RAW: sensor already at its minimum exposure"); settle(inp, under, res); return }
            under *= got
            toast(String.format(Locale.US, "Highlights clipped — RAW again %.0f EV darker", -kotlin.math.log2(under)))
            shoot(e, iso)
        }
        watchdog = Runnable {
            if (done.get()) return@Runnable
            if (hb != null) {
                if (hbMeta != null) { AppLog.log(this, "HDR: burst timed out after $hbGot of ${plan?.frames} frames, merging what arrived"); hbFinish(true); return@Runnable }
                AppLog.log(this, "HDR: the auto-exposed frame never arrived (jpeg ${jpeg != null} · image ${rawImg != null} · result ${rawRes != null})")
                if (jpeg != null) { toast("RAW timed out — using JPEG"); openJpeg() } else { done.set(true); hb?.close(); stopReaders(); burstBusy = false; toast("Capture timed out") }
                return@Runnable
            }
            if (merger != null) { AppLog.log(this, "HDR: burst timed out after $mergeGot of $mergeWant frames, merging what arrived"); openEarly(); if (!mergeExec.isShutdown) try { mergeExec.execute { mergedFinish() } } catch (_: java.util.concurrent.RejectedExecutionException) {}; return@Runnable }
            AppLog.log(this, "RAW timeout at frame $shot · jpeg ${jpeg != null} · image ${rawImg != null} · result ${rawRes != null}")
            if (phys != null && best == null) { physRawBroken = true; AppLog.log(this, "Tele physical RAW never arrived: from now on the optical tele without RAW") }
            val b = best
            if (b != null && jpeg != null) finish(b, bestUnder, bestRes)
            else if (jpeg != null) { toast("RAW timed out — using JPEG"); openJpeg() }
            else { done.set(true); stopReaders(); burstBusy = false; toast("Capture timed out") }
        }
        jr.setOnImageAvailableListener({ rd ->
            try { rd.acquireNextImage()?.use { img -> val b = img.planes[0].buffer; jpeg = ByteArray(b.remaining()).also { b.get(it) } } } catch (_: Throwable) {}
            onRaw()
        }, camH)
        rr.setOnImageAvailableListener({ rd ->
            val img = try { rd.acquireNextImage() } catch (_: Throwable) { null }
            if (img == null) return@setOnImageAvailableListener
            // a meter frame still in flight from the repeating request: never the capture's (matched by timestamp)
            if (meter.isMeterFrame(img.timestamp)) { meter.onImage(img); return@setOnImageAvailableListener }
            val fb = hb
            if (fb != null) {
                val idx = imgIdx++
                if (idx == 0) { aeTs = img.timestamp; rawImg?.close(); rawImg = img; onRaw(); return@setOnImageAvailableListener }
                val p = plan!!
                if (idx > p.frames || done.get() || hbDone.get()) { img.close(); return@setOnImageAvailableListener }
                val tsI = img.timestamp
                val data = try { rawData(img) } catch (t: Throwable) { null } finally { img.close() }
                hbGot++
                if (data != null) fb.frame(idx, data, tsI, p.es[idx - 1], p.isos[idx - 1])
                hbFinish()
                return@setOnImageAvailableListener
            }
            val m = merger
            if (m != null) {
                if (mergeGot >= mergeWant || done.get()) { img.close(); return@setOnImageAvailableListener }
                mergeGot++
                val data = try { rawData(img) } catch (t: Throwable) { null } finally { img.close() }
                val last = mergeGot == mergeWant
                if (last) openEarly()
                if (!mergeExec.isShutdown) try { mergeExec.execute {
                    if (data != null && !mergeDone.get()) try { AppLog.log(this, "HDR merge " + m.add(data)) } catch (t: Throwable) { AppLog.log(this, "HDR merge frame failed: ${t.message}") }
                    if (last) mergedFinish()
                } } catch (_: java.util.concurrent.RejectedExecutionException) {}     // a frame after the merge was finished
                return@setOnImageAvailableListener
            }
            rawImg?.close(); rawImg = img; onRaw()
        }, camH)
        if (plan != null) {
            val p = plan
            val black = rch.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)?.let { bp -> FloatArray(4) { bp.getOffsetForIndex(it and 1, it shr 1).toFloat() } } ?: FloatArray(4) { 64f }
            val white = (rch.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL) ?: 1023).toFloat()
            val sync = gyroSync(rch)
            hb = HdrBurst(p.frames + 1, rr.width, rr.height, rch.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT) ?: 0, black, white,
                if (sync) gyro else null, if (sync) geomOf(rch, rr.width) else null, p.u, { AppLog.log(this, it) }, p.bracket, p.nShort)
            AppLog.log(this, p.note + (if (sync) "" else " · gyroscope not synchronised with the camera clock") +
                " · settings applied " + when (val l = rch.get(CameraCharacteristics.SYNC_MAX_LATENCY)) { 0 -> "per frame"; null, -1 -> "after an unknown number of frames"; else -> "within $l frames" })
            toast(if (p.bracket) "HDR+ · ${p.nShort} short + ${p.frames - p.nShort} long RAW frames" else "HDR · ${p.frames + 1} RAW frames")
            shot = 1
            camH.removeCallbacks(watchdog); camH.postDelayed(watchdog, 5000L + p.frames * 1500L)
            try {
                val ae = d.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                    addTarget(rr.surface); common()
                    set(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE, CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE_ON)
                    addTarget(jr.surface)
                    set(CaptureRequest.JPEG_QUALITY, 97.toByte()); set(CaptureRequest.JPEG_ORIENTATION, sensorOrientation)
                }.build()
                val reqs = listOf(ae) + List(p.frames) { k ->
                    d.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                        addTarget(rr.surface); common()
                        set(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE, CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE_ON)
                        set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                        set(CaptureRequest.SENSOR_EXPOSURE_TIME, p.es[k]); set(CaptureRequest.SENSOR_SENSITIVITY, p.isos[k])
                        set(CaptureRequest.SENSOR_FRAME_DURATION, p.durs[k])
                        set(CaptureRequest.CONTROL_AWB_LOCK, true)
                        lastFocusDist?.let { fd -> set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF); set(CaptureRequest.LENS_FOCUS_DISTANCE, fd) }
                    }.build()
                }
                s.captureBurst(reqs, object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureCompleted(cs: CameraCaptureSession, rq: CaptureRequest, res: TotalCaptureResult) {
                        if (rq === ae) { rawRes = res; onRaw(); return }
                        // what the sensor says it used for this frame (not always what was asked for)
                        val m = meta(res); val t = m.get(CaptureResult.SENSOR_TIMESTAMP); val e = m.get(CaptureResult.SENSOR_EXPOSURE_TIME)
                        if (t != null && e != null) hb?.actual(t, e, m.get(CaptureResult.SENSOR_SENSITIVITY) ?: 0)
                    }
                    override fun onCaptureFailed(cs: CameraCaptureSession, rq: CaptureRequest, failure: android.hardware.camera2.CaptureFailure) {
                        if (rq === ae && !done.get()) { AppLog.log(this@CameraActivity, "HDR: auto-exposed frame failed (reason ${failure.reason})"); openJpeg() }
                        else if (rq !== ae && !failure.wasImageCaptured()) lost("reason ${failure.reason}")
                    }
                    override fun onCaptureBufferLost(cs: CameraCaptureSession, rq: CaptureRequest, target: Surface, frameNumber: Long) {
                        if (rq !== ae && target === rr.surface) lost("buffer lost")
                    }
                    /** A frame that will never come: counted as in, or the burst waits for the timeout (up to ~14 s). */
                    private fun lost(why: String) {
                        if (done.get() || hbDone.get()) return
                        AppLog.log(this@CameraActivity, "HDR: a burst frame was lost ($why) - merging the others"); hbGot++; hbFinish()
                    }
                }, camH)
            } catch (t: Throwable) {
                AppLog.log(this, "HDR burst not started (${t.message}) - the step-by-step capture instead")
                hb?.close(); hb = null; shot = 0; shoot(0L, 0)
            }
        } else shoot(0L, 0)
    }

    /** The RAW_SENSOR image's samples, row by row. */
    /**
     * The RAW frame as a DNG in Pictures/CamRaw (DngCreator: the camera's own matrices, WB and shading map) carrying the
     * metering (design doc "What to store with each DNG"): a JSON block in ImageDescription, and - patched in, as
     * DngCreator has no setter for them - BaselineExposure = EV_capture - EV_render (Lightroom / ACR shift their zero
     * point by it), EXIF ExposureBiasValue, MeteringMode and BrightnessValue (APEX, EV100 - 5).
     */
    private fun saveMeteredDng(inp: RawDevelop.Input, res: CaptureResult, ch: CameraCharacteristics, shot: Meter.Shot?, evCap: Float): String {
        val name = "CamRaw_" + java.text.SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(java.util.Date()) + ".dng"
        val buf = NativeMem.alloc(inp.w * inp.h * 2, "dng")
        if (inp.dngDiv > 1) { val sb = buf.asShortBuffer(); val d = inp.dngDiv; for (v in inp.data) sb.put((((v.toInt() and 0xFFFF) + d / 2) / d).toShort()) }
        else buf.asShortBuffer().put(inp.data)
        buf.rewind()
        val bos = java.io.ByteArrayOutputStream(inp.w * inp.h * 2 + 65536)
        android.hardware.camera2.DngCreator(ch, res).use { dng ->
            dng.setOrientation(when (sensorOrientation) { 90 -> android.media.ExifInterface.ORIENTATION_ROTATE_90; 180 -> android.media.ExifInterface.ORIENTATION_ROTATE_180
                270 -> android.media.ExifInterface.ORIENTATION_ROTATE_270; else -> android.media.ExifInterface.ORIENTATION_NORMAL })
            if (shot != null) dng.setDescription(meter.describe(shot, evCap))
            dng.writeByteBuffer(bos, android.util.Size(inp.w, inp.h), buf, 0)
        }
        var bytes = bos.toByteArray()
        // the centre's mean level per CFA position (black-subtracted, 0..1), to cross-check a reading of the DNG
        val cm = DoubleArray(4); val cn = IntArray(4)
        run {
            val x0 = inp.w * 2 / 5; val x1 = inp.w * 3 / 5; val y0 = inp.h * 2 / 5; val y1 = inp.h * 3 / 5
            for (y in y0 until y1 step 3) for (x in x0 until x1 step 3) {
                val p = (y and 1) * 2 + (x and 1)
                cm[p] += ((inp.data[y * inp.w + x].toInt() and 0xFFFF) - inp.black[p]) / (inp.white - inp.black[p]); cn[p]++
            }
        }
        AppLog.log(this, String.format(Locale.US, "DNG centre 20%% mean (0..1 per CFA position) %s · EV_capture %.2f · %s",
            (0 until 4).joinToString("/") { "%.4f".format(Locale.US, cm[it] / maxOf(1, cn[it])) }, evCap,
            "exp %.3f ms ISO %d".format(Locale.US, (res.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L) / 1e6, res.get(CaptureResult.SENSOR_SENSITIVITY) ?: 0)))
        var tags = ""
        val order = if (bytes[0] == 'I'.code.toByte()) java.nio.ByteOrder.LITTLE_ENDIAN else java.nio.ByteOrder.BIG_ENDIAN
        // the black / white levels of the data as stored (a merge's own scale, divided like the data by dngDiv)
        val d = maxOf(1, inp.dngDiv).toFloat()
        val levels = DngMeta.levelTags(order, FloatArray(4) { inp.black[it] / d }, inp.white / d)
        if (shot != null && !evCap.isNaN()) try {
            val (i0, ex) = DngMeta.meteringTags(order, evCap - shot.evRender, shot.comp, shot.mode.exif, shot.evMetered)
            bytes = DngMeta.addTags(bytes, i0 + levels, ex)
            tags = String.format(Locale.US, " · BaselineExposure %+.2f, %s, bias %+.1f", evCap - shot.evRender, shot.mode.label, shot.comp)
        } catch (t: Throwable) { tags = " · metering tags failed: ${t.message}" }
        else try { bytes = DngMeta.addTags(bytes, levels, emptyList()) } catch (t: Throwable) { tags = " · level tags failed: ${t.message}" }
        tags += String.format(Locale.US, " · black %.0f white %.0f", inp.black[0] / d, inp.white / d)
        val values = android.content.ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, "image/x-adobe-dng")
            put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/CamRaw")
        }
        val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: error("MediaStore insert failed")
        contentResolver.openOutputStream(uri)!!.use { it.write(bytes) }
        return "Pictures/CamRaw/$name$tags"
    }

    /**
     * The light map of a captured RAW frame ([inp], with its own result): the meter's 128 x 96 grid of absolute EV100,
     * as the live meter makes it. Cells outside the picture (zoom crop) are left out of the metering.
     */
    private fun meterGridOf(inp: RawDevelop.Input, res: CaptureResult, ch: CameraCharacteristics, key: String, crop: Float): LightMeter.Grid {
        val fm = ch.get(CameraCharacteristics.SENSOR_FORWARD_MATRIX1)
        val yW = fm?.let { m -> floatArrayOf(m.getElement(0, 1).toFloat(), m.getElement(1, 1).toFloat(), m.getElement(2, 1).toFloat()) }?.takeIf { it.sum() > 0.5f } ?: floatArrayOf(0.2126f, 0.7152f, 0.0722f)
        val gG = maxOf(1e-3f, 0.5f * (inp.gains[1] + inp.gains[2]))
        val w = inp.w; val data = inp.data
        val f = LightMeter.Frame(w, inp.h, LightMeter.Px { x, y -> data[y * w + x].toInt() and 0xFFFF }, inp.cfa, inp.black, inp.white,
            inp.shading, inp.mapW, inp.mapH, false, floatArrayOf(inp.gains[0] / gG, 1f, inp.gains[3] / gG), yW,
            res.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 1L, res.get(CaptureResult.SENSOR_SENSITIVITY) ?: 100,
            res.get(CaptureResult.LENS_APERTURE) ?: ch.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)?.firstOrNull() ?: 1.8f,
            noise = res.get(CaptureResult.SENSOR_NOISE_PROFILE)?.takeIf { it.isNotEmpty() }?.map { it.second }?.average()?.toFloat() ?: 0f)
        val g = LightMeter.grid(f, meter.cal(key))
        if (crop > 1.01f) {
            val lo = 0.5f - 0.5f / crop; val hi = 0.5f + 0.5f / crop
            for (y in 0 until LightMeter.GH) for (x in 0 until LightMeter.GW) {
                val u = (x + 0.5f) / LightMeter.GW; val v = (y + 0.5f) / LightMeter.GH
                if (u < lo || u > hi || v < lo || v > hi) g.flags[y * LightMeter.GW + x] = LightMeter.NOISY
            }
        }
        return g
    }

    private fun rawData(img: Image): ShortArray {
        val w = img.width; val h = img.height; val pl = img.planes[0]
        val buf = pl.buffer.order(java.nio.ByteOrder.nativeOrder()); val rs = pl.rowStride
        val data = ShortArray(w * h)
        for (y in 0 until h) { buf.position(y * rs); buf.asShortBuffer().get(data, y * w, w) }
        return data
    }

    private fun rawInput(img: Image, res: CaptureResult, chars: CameraCharacteristics = this.chars): RawDevelop.Input {
        val w = img.width; val h = img.height
        val data = rawData(img)
        val cfa = chars.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT) ?: 0
        require(cfa in 0..3) { "unsupported CFA $cfa" }
        val black = res.get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL)?.takeIf { it.size == 4 }
            ?: chars.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)?.let { p -> FloatArray(4) { p.getOffsetForIndex(it and 1, it shr 1).toFloat() } }
            ?: FloatArray(4) { 64f }
        val white = (res.get(CaptureResult.SENSOR_DYNAMIC_WHITE_LEVEL) ?: chars.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL) ?: 1023).toFloat()
        val g = res.get(CaptureResult.COLOR_CORRECTION_GAINS) ?: error("no WB gains")
        val gains = floatArrayOf(g.red, g.greenEven, g.greenOdd, g.blue)
        val t = res.get(CaptureResult.COLOR_CORRECTION_TRANSFORM)
        var ccm = t?.let { m -> FloatArray(9) { m.getElement(it % 3, it / 3).toFloat() } }
        // A physical sub-camera's result can carry no real matrix (Samsung's tele: identity). Then build it from that
        // sensor's own calibration, as a DNG reader would: forward matrix (white-balanced camera RGB -> XYZ D50),
        // interpolated between its two reference illuminants by how warm the light is, then XYZ D50 -> linear sRGB.
        if (ccm == null || ccm.indices.all { abs(ccm!![it] - (if (it % 4 == 0) 1f else 0f)) < 1e-3f }) {
            val cal = ccmFromCalibration(chars, gains)
            AppLog.log(this, "RAW colour matrix " + (if (cal != null) "from the sensor's calibration (the capture result had none)" else "missing, no calibration either: identity"))
            ccm = cal ?: floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)
        }
        val sm = res.get(CaptureResult.STATISTICS_LENS_SHADING_CORRECTION_MAP)
        var shading: FloatArray? = null; var mw = 0; var mh = 0
        if (sm != null && sm.columnCount >= 2 && sm.rowCount >= 2) {
            mw = sm.columnCount; mh = sm.rowCount; shading = FloatArray(mw * mh * 4)
            for (j in 0 until mh) for (i in 0 until mw) for (c in 0 until 4) shading[(j * mw + i) * 4 + c] = sm.getGainFactor(c, i, j)
        }
        return RawDevelop.Input(w, h, data, cfa, black, white, gains, ccm, shading, mw, mh)
    }

    /** Camera RGB (white balanced) -> linear sRGB from the DNG-style calibration in [c]; null without forward matrices. */
    /** How warm the light is from a camera's white balance (0 daylight .. 1 tungsten: ~2x more blue than red gain). */
    private fun warmWeight(gains: FloatArray) = (((gains[3] / maxOf(gains[0], 1e-3f)) - 1.1f) / 1.0f).coerceIn(0f, 1f)

    private fun m3(t: android.hardware.camera2.params.ColorSpaceTransform?) = t?.let { x -> FloatArray(9) { x.getElement(it % 3, it / 3).toFloat() } }
    private fun mul3(a: FloatArray, b: FloatArray) = FloatArray(9) { val r = it / 3; val k = it % 3; a[r * 3] * b[k] + a[r * 3 + 1] * b[3 + k] + a[r * 3 + 2] * b[6 + k] }
    private fun mulv(a: FloatArray, v: FloatArray) = FloatArray(3) { a[it * 3] * v[0] + a[it * 3 + 1] * v[1] + a[it * 3 + 2] * v[2] }

    /** XYZ -> camera RGB of [c] (DNG ColorMatrix times the unit's CalibrationMatrix), interpolated to warm weight [w]. */
    private fun xyzToCam(c: CameraCharacteristics, w: Float): FloatArray? {
        val il1 = c.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT1) ?: 0
        val il2 = c.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT2)?.toInt() ?: 0
        fun warmIll(i: Int) = i == CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT1_STANDARD_A || i == CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT1_TUNGSTEN
        fun pick(a: FloatArray?, b: FloatArray?): FloatArray? {
            val warm = if (warmIll(il1)) a else if (warmIll(il2)) b else null
            val cool = if (warm === a) b else a
            return when { warm == null -> cool; cool == null -> warm; else -> FloatArray(9) { cool[it] + w * (warm[it] - cool[it]) } }
        }
        val cm = pick(m3(c.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM1)), m3(c.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM2))) ?: return null
        val cc = pick(m3(c.get(CameraCharacteristics.SENSOR_CALIBRATION_TRANSFORM1)), m3(c.get(CameraCharacteristics.SENSOR_CALIBRATION_TRANSFORM2)))
        return if (cc != null) mul3(cc, cm) else cm
    }

    /**
     * Samsung's tele sub-camera result carries a fixed placeholder white balance (always 1.90/1.79, log) and no colour
     * matrix. Carry the active lens' auto white balance over instead, as DNG readers translate a neutral between
     * cameras: its neutral (1/gains) -> the light's XYZ through that sensor's ColorMatrix -> the tele's camera RGB
     * through the tele's. Then the colour matrix from the tele's calibration for those gains.
     */
    private fun teleWb(inp: RawDevelop.Input, logical: TotalCaptureResult, tele: CameraCharacteristics): RawDevelop.Input {
        val g = logical.get(CaptureResult.COLOR_CORRECTION_GAINS) ?: return inp
        val src = floatArrayOf(g.red, g.greenEven, g.greenOdd, g.blue)
        val activeId = logical.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID)
        val from = activeId?.let { try { mgr.getCameraCharacteristics(it) } catch (_: Throwable) { null } } ?: chars
        val w = warmWeight(src)
        val a = xyzToCam(from, w); val b = xyzToCam(tele, w)
        if (a == null || b == null) { AppLog.log(this, "Tele WB: no colour calibration, keeping the result's gains"); return inp }
        val gg = 0.5f * (src[1] + src[2])
        val xyz = mulv(RawDevelop.inverse3(a), floatArrayOf(gg / src[0], 1f, gg / src[3]))
        val nt = mulv(b, xyz)
        if (nt.any { it <= 1e-4f }) { AppLog.log(this, "Tele WB: carried-over neutral out of range, keeping the result's gains"); return inp }
        val gains = floatArrayOf(nt[1] / nt[0], 1f, 1f, nt[1] / nt[2])
        val ccm = ccmFromCalibration(tele, gains, w) ?: inp.ccm
        AppLog.log(this, String.format(Locale.US, "Tele WB from lens %s's AWB %.2f/%.2f via both calibrations: gains %.2f/%.2f (the tele result said %.2f/%.2f) · warm weight %.2f",
            activeId ?: "main", src[0], src[3], gains[0], gains[3], inp.gains[0], inp.gains[3], w))
        return RawDevelop.Input(inp.w, inp.h, inp.data, inp.cfa, inp.black, inp.white, gains, ccm, inp.shading, inp.mapW, inp.mapH, inp.dngDiv)
    }

    private fun ccmFromCalibration(c: CameraCharacteristics, gains: FloatArray, warm: Float? = null): FloatArray? {
        fun m(t: android.hardware.camera2.params.ColorSpaceTransform?) = t?.let { x -> FloatArray(9) { x.getElement(it % 3, it / 3).toFloat() } }
        val fm1 = m(c.get(CameraCharacteristics.SENSOR_FORWARD_MATRIX1)); val fm2 = m(c.get(CameraCharacteristics.SENSOR_FORWARD_MATRIX2))
        if (fm1 == null && fm2 == null) return null
        val il1 = c.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT1) ?: 0
        val il2 = c.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT2)?.toInt() ?: 0
        fun warmIll(i: Int) = i == CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT1_STANDARD_A || i == CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT1_TUNGSTEN
        val warmFm = if (warmIll(il1)) fm1 else if (warmIll(il2)) fm2 else null
        val coolFm = if (warmFm === fm1) fm2 else fm1
        // tungsten needs far more blue than red gain (here ~2 : 1); daylight about equal
        val w = warm ?: warmWeight(gains)
        val fm = when { warmFm == null -> coolFm!!; coolFm == null -> warmFm; else -> FloatArray(9) { coolFm[it] + w * (warmFm[it] - coolFm[it]) } }
        val toSrgb = floatArrayOf(3.1338561f, -1.6168667f, -0.4906146f, -0.9787684f, 1.9161415f, 0.0334540f, 0.0719453f, -0.2289914f, 1.4052427f)
        val out = FloatArray(9)
        for (r in 0..2) for (k in 0..2) out[r * 3 + k] = (0..2).sumOf { (toSrgb[r * 3 + it] * fm[it * 3 + k]).toDouble() }.toFloat()
        // rows sum to 1 so white stays white after the gains
        for (r in 0..2) { val sum = out[r * 3] + out[r * 3 + 1] + out[r * 3 + 2]; if (abs(sum) > 1e-3f) for (k in 0..2) out[r * 3 + k] /= sum }
        AppLog.log(this, String.format(Locale.US, "Calibration matrix · illuminants %d/%d · warm weight %.2f · %s", il1, il2, w, out.joinToString(" ") { "%.3f".format(it) }))
        return out
    }

    /**
     * Quick look at a burst frame while the merge runs: half resolution straight from YUV (BT.601 full range, as
     * camera YUV_420_888 is), brightened by the burst's under-exposure [gain] in linear light, rotated upright.
     */
    private fun quickLook(f: BurstMerge.Frame, gain: Float): File {
        val bmp = frameBitmap(f, gain, 2)
        val out = File(cacheDir, "capture_quick.jpg"); out.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 92, it) }; bmp.recycle()
        return out
    }

    /** A YUV frame as an upright bitmap at 1/[step] resolution, brightened by [gain] in linear light (1 = as captured). */
    private fun frameBitmap(f: BurstMerge.Frame, gain: Float, step: Int): Bitmap {
        val w = f.w / step; val h = f.h / step
        val lut = IntArray(256) { v -> (Math.pow(minOf(1.0, Math.pow(v / 255.0, 2.2) * gain), 1 / 2.2) * 255 + 0.5).toInt() }
        fun c(x: Float) = lut[x.toInt().coerceIn(0, 255)]
        val px = IntArray(w * h); val cw = f.w / 2
        for (j in 0 until h) for (i in 0 until w) {
            val x = i * step; val y = j * step
            val yy = f.y[y * f.w + x].toInt() and 255
            val ci = (y / 2) * cw + x / 2
            val u = (f.u[ci].toInt() and 255) - 128f; val v = (f.v[ci].toInt() and 255) - 128f
            px[j * w + i] = (0xFF shl 24) or (c(yy + 1.402f * v) shl 16) or (c(yy - 0.344136f * u - 0.714136f * v) shl 8) or c(yy + 1.772f * u)
        }
        var bmp = Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
        if (sensorOrientation != 0) {
            val rot = Bitmap.createBitmap(bmp, 0, 0, w, h, android.graphics.Matrix().apply { postRotate(sensorOrientation.toFloat()) }, true)
            bmp.recycle(); bmp = rot
        }
        return bmp
    }

    

    /** Copy a YUV_420_888 image into planar arrays (handles row/pixel strides) so the Image can be closed at once. */
    private fun toFrame(img: Image): BurstMerge.Frame {
        val w = img.width; val h = img.height
        val y = ByteArray(w * h); val u = ByteArray((w / 2) * (h / 2)); val v = ByteArray((w / 2) * (h / 2))
        val py = img.planes[0]; val by = py.buffer; val rs = py.rowStride
        for (j in 0 until h) { by.position(j * rs); by.get(y, j * w, w) }
        fun chroma(pl: Image.Plane, out: ByteArray) {
            val b = pl.buffer; val crs = pl.rowStride; val ps = pl.pixelStride; val cw = w / 2
            if (ps == 1) for (j in 0 until h / 2) { b.position(j * crs); b.get(out, j * cw, cw) }
            else { val row = ByteArray(crs); for (j in 0 until h / 2) { b.position(j * crs); val len = minOf(crs, b.remaining()); b.get(row, 0, len)
                for (i in 0 until cw) out[j * cw + i] = row[i * ps] } }
        }
        chroma(img.planes[1], u); chroma(img.planes[2], v)
        return BurstMerge.Frame(w, h, y, u, v)
    }

    private fun styleHdr() {
        hdrBtn.text = MODE_NAMES[mode]
        (hdrBtn.background as? GradientDrawable)?.setColor(if (mode != MODE_SINGLE) accent else Color.argb(120, 0, 0, 0))
    }


    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 7 && resultCode == RESULT_OK) data?.data?.let {
            Shared.dropShot()
            Shared.lensId = lens?.id ?: "planar50"; Shared.params = params.copy(view = 0); openEditor(it, 0f, null, true)
        }
    }

    private fun openEditor(uri: Uri, eq: Float, focus: FloatArray?, withSettings: Boolean, pending: Boolean = false, hdrPlus: Boolean = false) {
        if (!pending) Shared.pending = null
        startActivity(Intent(this, EditorActivity::class.java).setData(uri).putExtra("phoneEq", eq).putExtra("withSettings", withSettings)
            .apply { if (focus != null) putExtra("focus", focus); if (pending) putExtra("pending", true); if (hdrPlus) putExtra("hdrPlus", true) }
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
    }

    private fun closeCamera() {
        val (d, s) = synchronized(camLock) { camGen++; val p = device to session; device = null; session = null; p }
        try { s?.close() } catch (_: Throwable) {}
        meter.reset(); meterStreaming = false; meterSince = 0L
        try { d?.close() } catch (_: Throwable) {}
        // closing a reader frees its images' memory at once, also while someone reads them (a native crash): their users
        // are the camera thread (frames copied as they arrive) and the meter's worker, so it goes behind both
        val readers = listOfNotNull(jpegReader, rawReader, physRawReader, yuvReader)
        jpegReader = null; rawReader = null; physRawReader = null; yuvReader = null
        if (readers.isNotEmpty()) {
            val close = { meter.afterFrame { readers.forEach { try { it.close() } catch (_: Throwable) {} } } }
            if (!camH.post(close)) close()
        }
        liveSurface?.release(); liveSurface = null
    }

    private fun toast(s: String) = ui.post { Toast.makeText(this, s, Toast.LENGTH_SHORT).show() }

    override fun onDestroy() {
        // handed straight over to the crash screen in onCreate: nothing was set up, so there is nothing to tear down
        if (!started) { super.onDestroy(); return }
        ui.removeCallbacks(loadingPoll); stopLive(); camThread.quitSafely(); super.onDestroy()
    }
    private var started = false

    /** Focus square that appears where you tap and fades out. */
    private class Reticle(ctx: Context) : View(ctx) {
        private val dpx = ctx.resources.displayMetrics.density
        private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(255, 110, 60); style = Paint.Style.STROKE; strokeWidth = 1.6f * dpx }
        private val faint = Paint(p).apply { alpha = 80 }
        private val run = Paint(p).apply { strokeWidth = 2.6f * dpx; strokeCap = Paint.Cap.ROUND }
        private var x = -1f; private var y = -1f
        private val s = 30 * ctx.resources.displayMetrics.density
        private var loading = false
        private var autoShown = false                 // shown only for the loading animation (no tap): hide after
        private val path = android.graphics.Path()
        fun show(nx: Float, ny: Float) { x = nx; y = ny; autoShown = false; alpha = 1f; invalidate(); animate().cancel(); if (!loading) animate().alpha(0.35f).setStartDelay(1200).setDuration(600).start() }
        fun hide() { if (loading) return; x = -1f; invalidate() }
        /** Loading (the live lens view is waiting for its depth): a bright segment runs around the focus box. */
        fun setLoading(on: Boolean, nx: Float, ny: Float) {
            if (on == loading) { if (on && autoShown) { x = nx; y = ny }; return }
            loading = on
            animate().cancel()
            if (on) {
                if (x < 0) { autoShown = true }
                if (autoShown) { x = nx; y = ny }
                alpha = 1f; postInvalidateOnAnimation()
            } else if (autoShown) animate().alpha(0f).setStartDelay(150).setDuration(300).withEndAction { if (!loading) { x = -1f; autoShown = false; alpha = 1f; invalidate() } }.start()
            else { invalidate(); animate().alpha(0.35f).setStartDelay(600).setDuration(600).start() }
        }
        override fun onDraw(c: Canvas) {
            if (x < 0) return
            val cx = x * width; val cy = y * height
            if (!loading) { c.drawRect(cx - s, cy - s, cx + s, cy + s, p); return }
            c.drawRect(cx - s, cy - s, cx + s, cy + s, faint)
            // a segment a quarter of the perimeter long, once round in 1.1 s, clockwise from the top-left corner
            val per = 8 * s; val len = per * 0.25f
            val t = (android.os.SystemClock.uptimeMillis() % 1100L) / 1100f
            path.reset(); path.moveTo(cx - s, cy - s); path.lineTo(cx + s, cy - s); path.lineTo(cx + s, cy + s); path.lineTo(cx - s, cy + s); path.close()
            run.pathEffect = android.graphics.DashPathEffect(floatArrayOf(len, per - len), per - t * per)
            c.drawPath(path, run)
            postInvalidateOnAnimation()
        }
    }
}

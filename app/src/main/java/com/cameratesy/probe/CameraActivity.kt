package com.cameratesy.probe

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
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
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.util.concurrent.Executor
import kotlin.math.abs

/** Capture screen: preview over a live blurred backdrop, tap to focus, pinch / 0.6x·1x·3x zoom, gallery import. */
class CameraActivity : Activity() {

    private val ui = Handler(Looper.getMainLooper())
    private val camThread = HandlerThread("camera").apply { start() }
    private val camH = Handler(camThread.looper)
    private val exec = Executor { camH.post(it) }
    private lateinit var mgr: CameraManager
    private lateinit var chars: CameraCharacteristics
    private lateinit var preview: TextureView
    private lateinit var backdrop: ImageView          // fallback: periodic snapshot (if 3 streams aren't allowed)
    private lateinit var liveBackdrop: TextureView    // primary: second camera stream, GPU-stretched + blurred, every frame
    private var liveSurface: Surface? = null
    private var liveOk = true
    private var backdropSize = Size(320, 240)
    private var fpsRange: android.util.Range<Int>? = null
    private lateinit var reticle: Reticle
    private val zoomButtons = mutableListOf<TextView>()
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var jpegReader: ImageReader? = null
    private var previewSurface: Surface? = null
    @Volatile private var zoom = 1f
    private var zoomRange = 0.6f..10f
    private var baseEq = 23f
    private var sensorOrientation = 90
    private var afRegions: Array<MeteringRectangle>? = null
    private var focusNorm = floatArrayOf(0.5f, 0.5f)    // where the user focused, in upright photo coordinates
    private val camId = "0"
    private val dp by lazy { resources.displayMetrics.density }
    private val accent = Color.rgb(255, 110, 60)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        mgr = getSystemService(CameraManager::class.java)
        chars = mgr.getCameraCharacteristics(camId)
        baseEq = CameraProbe.equiv35(chars).takeIf { it > 0 } ?: 23f
        sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)?.let { zoomRange = it.lower..minOf(it.upper, 10f) }
        // 60 fps preview when the HAL offers it (lowest floor so AE can still slow down in the dark)
        fpsRange = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
            ?.filter { it.upper == 60 }?.minByOrNull { it.lower }
        chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)?.getOutputSizes(SurfaceTexture::class.java)
            ?.filter { it.width * 3 == it.height * 4 && it.width >= 160 }?.minByOrNull { it.width }?.let { backdropSize = it }
        buildUi()
        DepthEngine.warmUp(this)   // NPU compile / cache load starts now, in the background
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
        root.addView(backdrop, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        liveBackdrop = TextureView(this).apply {
            // tiny frames stretched over the whole screen, then blurred + dimmed on the GPU (RenderNode effect)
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
        root.addView(liveBackdrop, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))

        val w = resources.displayMetrics.widthPixels
        val box = FrameLayout(this)
        preview = TextureView(this)
        box.addView(preview, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        reticle = Reticle(this)
        box.addView(reticle, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        root.addView(box, FrameLayout.LayoutParams(w, w * 4 / 3, Gravity.TOP).apply { topMargin = (64 * dp).toInt() })
        preview.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, ww: Int, hh: Int) { st.setDefaultBufferSize(1440, 1080); openCamera() }
            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, ww: Int, hh: Int) {}
            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean { closeCamera(); return true }
            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
        }

        // gestures on the preview: tap = focus here, double tap = back to auto focus, pinch = zoom
        val scale = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(d: ScaleGestureDetector): Boolean {
                setZoom((zoom * d.scaleFactor).coerceIn(zoomRange.start, zoomRange.endInclusive)); return true
            }
        })
        val taps = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapUp(e: MotionEvent): Boolean { focusAt(e.x / preview.width, e.y / preview.height); return true }
            override fun onDoubleTap(e: MotionEvent): Boolean { resetFocus(); return true }
        })
        box.setOnTouchListener { _, e -> scale.onTouchEvent(e); if (!scale.isInProgress) taps.onTouchEvent(e); true }

        val bottom = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL }
        val zooms = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        for (z in listOf(0.6f, 1f, 3f).filter { it >= zoomRange.start - 0.01f && it <= zoomRange.endInclusive }) {
            val b = pill(if (z < 1f) ".6x" else "${z.toInt()}x", 12f) { setZoom(z) }
            b.tag = z; zoomButtons += b
            zooms.addView(b, LinearLayout.LayoutParams((44 * dp).toInt(), (30 * dp).toInt()).apply { setMargins((4 * dp).toInt(), 0, (4 * dp).toInt(), 0) })
        }
        bottom.addView(zooms)
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val gallery = pill("Gallery", 13f) { pickFromGallery() }
        val shutter = View(this).apply {
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.WHITE); setStroke((4 * dp).toInt(), Color.argb(160, 255, 255, 255)) }
            setOnClickListener { takePicture() }
        }
        val probe = pill("Probe", 13f) { startActivity(Intent(this, ProbeActivity::class.java)) }
        row.addView(gallery, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { setMargins((36 * dp).toInt(), 0, (28 * dp).toInt(), 0) })
        row.addView(shutter, LinearLayout.LayoutParams((64 * dp).toInt(), (64 * dp).toInt()))
        row.addView(probe, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { setMargins((28 * dp).toInt(), 0, (36 * dp).toInt(), 0) })
        bottom.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = (14 * dp).toInt() })
        root.addView(bottom, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM).apply { bottomMargin = (34 * dp).toInt() })
        setContentView(root)
        highlightZoom()
        refreshBackdrop()
    }

    /** Live blurred backdrop sampled from the preview (tiny bitmap; the blur hides the low resolution). */
    private fun refreshBackdrop() {
        if (isFinishing) return
        if (!liveOk && preview.isAvailable) preview.getBitmap(48, 64)?.let { backdrop.setImageBitmap(it) }
        ui.postDelayed({ refreshBackdrop() }, if (liveOk) 1000 else 120)
    }

    private fun highlightZoom() = zoomButtons.forEach { b ->
        val on = abs((b.tag as Float) - zoom) < 0.05f
        (b.background as GradientDrawable).setColor(if (on) accent else Color.argb(110, 0, 0, 0))
        b.text = if (on && abs(zoom - (b.tag as Float)) > 0.01f) String.format("%.1fx", zoom)
                 else if ((b.tag as Float) < 1f) ".6x" else "${(b.tag as Float).toInt()}x"
    }

    override fun onResume() {
        super.onResume()
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(arrayOf(Manifest.permission.CAMERA), 1)
        else if (preview.isAvailable && device == null) openCamera()
    }

    override fun onPause() { closeCamera(); super.onPause() }

    override fun onRequestPermissionsResult(rc: Int, p: Array<out String>, g: IntArray) {
        if (g.firstOrNull() == PackageManager.PERMISSION_GRANTED) { if (preview.isAvailable) openCamera() }
        else Toast.makeText(this, "Camera permission needed (Gallery still works)", Toast.LENGTH_LONG).show()
    }

    @SuppressLint("MissingPermission")
    private fun openCamera() {
        if (device != null || checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!
        val jpegSize = map.getOutputSizes(ImageFormat.JPEG).filter { it.width * 3 == it.height * 4 }
            .maxByOrNull { it.width.toLong() * it.height } ?: Size(4000, 3000)
        jpegReader = ImageReader.newInstance(jpegSize.width, jpegSize.height, ImageFormat.JPEG, 2)
        mgr.openCamera(camId, exec, object : CameraDevice.StateCallback() {
            override fun onOpened(d: CameraDevice) { device = d; startSession() }
            override fun onDisconnected(d: CameraDevice) { d.close(); device = null }
            override fun onError(d: CameraDevice, e: Int) { d.close(); device = null; toast("Camera error $e") }
        })
    }

    private fun startSession() {
        val d = device ?: return
        val st = preview.surfaceTexture ?: return
        try { session?.close() } catch (_: Throwable) {}
        session = null
        st.setDefaultBufferSize(1440, 1080)
        val surf = previewSurface ?: Surface(st).also { previewSurface = it }
        val live = if (liveOk) liveBackdrop.surfaceTexture?.let { lt ->
            lt.setDefaultBufferSize(backdropSize.width, backdropSize.height)
            liveSurface ?: Surface(lt).also { liveSurface = it }
        } else null
        val base = listOf(OutputConfiguration(surf), OutputConfiguration(jpegReader!!.surface))
        val cb = object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(s: CameraCaptureSession) { session = s; repeat() }
            override fun onConfigureFailed(s: CameraCaptureSession) {
                if (live != null) { liveOk = false; ui.post { liveBackdrop.visibility = View.GONE }; camH.post { startSession() } }
                else toast("Camera session failed")
            }
        }
        var cfg = SessionConfiguration(SessionConfiguration.SESSION_REGULAR,
            if (live != null) base + OutputConfiguration(live) else base, exec, cb)
        if (live != null && !(try { d.isSessionConfigurationSupported(cfg) } catch (_: Throwable) { true })) {
            liveOk = false; ui.post { liveBackdrop.visibility = View.GONE }
            cfg = SessionConfiguration(SessionConfiguration.SESSION_REGULAR, base, exec, cb)
        }
        d.createCaptureSession(cfg)
    }

    private fun CaptureRequest.Builder.common() = apply {
        val regions = afRegions
        if (regions != null) {
            set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
            set(CaptureRequest.CONTROL_AF_REGIONS, regions)
            set(CaptureRequest.CONTROL_AE_REGIONS, regions)
        } else set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
        set(CaptureRequest.CONTROL_ZOOM_RATIO, zoom)
    }

    private fun previewRequest() = device!!.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
        addTarget(previewSurface!!)
        if (liveOk) liveSurface?.let { addTarget(it) }
        fpsRange?.let { set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it) }
        common()
    }

    private fun repeat() {
        val s = session ?: return
        if (device == null || previewSurface == null) return
        try { s.setRepeatingRequest(previewRequest().build(), null, camH) } catch (t: Throwable) { toast("Preview: ${t.message}") }
    }

    private fun setZoom(z: Float) { zoom = z; highlightZoom(); camH.post { repeat() } }

    /** Tap-to-focus: (nx, ny) in the upright preview; converted to the (zoom-adjusted) active-array coordinates. */
    private fun focusAt(nx: Float, ny: Float) {
        focusNorm = floatArrayOf(nx, ny)
        reticle.show(nx, ny)
        val act = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return
        val (sx, sy) = when (sensorOrientation) {
            90 -> ny to (1f - nx); 270 -> (1f - ny) to nx; 180 -> (1f - nx) to (1f - ny); else -> nx to ny
        }
        val half = 0.07f
        val r = Rect(((sx - half).coerceIn(0f, 1f) * act.width()).toInt(), ((sy - half).coerceIn(0f, 1f) * act.height()).toInt(),
            ((sx + half).coerceIn(0f, 1f) * act.width()).toInt(), ((sy + half).coerceIn(0f, 1f) * act.height()).toInt())
        val canAf = (chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0) > 0
        if (!canAf) return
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
        afRegions = null; focusNorm = floatArrayOf(0.5f, 0.5f); reticle.hide()
        camH.post {
            try {
                session?.capture(previewRequest().apply { set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_CANCEL) }.build(), null, camH)
            } catch (_: Throwable) {}
            repeat()
        }
    }

    private fun takePicture() {
        val d = device ?: return; val s = session ?: return; val r = jpegReader ?: return
        val eq = baseEq * zoom
        val focus = focusNorm.copyOf()
        r.setOnImageAvailableListener({ rd ->
            rd.acquireNextImage()?.use { img ->
                val b = img.planes[0].buffer; val bytes = ByteArray(b.remaining()).also { b.get(it) }
                val f = File(cacheDir, "capture.jpg").apply { writeBytes(bytes) }
                ui.post { openEditor(Uri.fromFile(f), eq, focus) }
            }
        }, camH)
        s.capture(d.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
            addTarget(r.surface); common()
            set(CaptureRequest.JPEG_QUALITY, 97.toByte())
            set(CaptureRequest.JPEG_ORIENTATION, sensorOrientation)
        }.build(), null, camH)
    }

    private fun pickFromGallery() {
        startActivityForResult(Intent(MediaStore.ACTION_PICK_IMAGES).apply { type = "image/*" }, 7)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 7 && resultCode == RESULT_OK) data?.data?.let { openEditor(it, 0f, null) }
    }

    private fun openEditor(uri: Uri, eq: Float, focus: FloatArray?) {
        startActivity(Intent(this, EditorActivity::class.java).setData(uri).putExtra("phoneEq", eq)
            .apply { if (focus != null) putExtra("focus", focus) }
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
    }

    private fun closeCamera() {
        try { session?.close() } catch (_: Throwable) {}
        session = null; device?.close(); device = null; jpegReader?.close(); jpegReader = null
        previewSurface?.release(); previewSurface = null
        liveSurface?.release(); liveSurface = null
    }

    private fun toast(s: String) = ui.post { Toast.makeText(this, s, Toast.LENGTH_SHORT).show() }

    override fun onDestroy() { camThread.quitSafely(); super.onDestroy() }

    /** Focus square that appears where you tap and fades out. */
    private class Reticle(ctx: Context) : View(ctx) {
        private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(255, 110, 60); style = Paint.Style.STROKE; strokeWidth = 1.6f * ctx.resources.displayMetrics.density }
        private var x = -1f; private var y = -1f
        private val s = 30 * ctx.resources.displayMetrics.density
        fun show(nx: Float, ny: Float) { x = nx; y = ny; alpha = 1f; invalidate(); animate().cancel(); animate().alpha(0.35f).setStartDelay(1200).setDuration(600).start() }
        fun hide() { x = -1f; invalidate() }
        override fun onDraw(c: Canvas) {
            if (x < 0) return
            val cx = x * width; val cy = y * height
            c.drawRect(cx - s, cy - s, cx + s, cy + s, p)
        }
    }
}

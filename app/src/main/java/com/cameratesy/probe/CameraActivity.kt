package com.cameratesy.probe

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.ImageFormat
import android.graphics.drawable.GradientDrawable
import android.hardware.camera2.*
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
import android.view.Gravity
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.util.concurrent.Executor
import kotlin.math.abs

/** Capture screen: back camera preview, 0.6x/1x/3x lenses, shutter, gallery import. */
class CameraActivity : Activity() {

    private val ui = Handler(Looper.getMainLooper())
    private val camThread = HandlerThread("camera").apply { start() }
    private val camH = Handler(camThread.looper)
    private val exec = Executor { camH.post(it) }
    private lateinit var mgr: CameraManager
    private lateinit var surface: SurfaceView
    private lateinit var status: TextView
    private val zoomButtons = mutableListOf<TextView>()
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var jpegReader: ImageReader? = null
    private var zoom = 1f
    private var baseEq = 23f
    private var sensorOrientation = 90
    private var surfaceReady = false
    private val camId = "0"
    private val dp by lazy { resources.displayMetrics.density }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        mgr = getSystemService(CameraManager::class.java)
        val c = mgr.getCameraCharacteristics(camId)
        baseEq = CameraProbe.equiv35(c).takeIf { it > 0 } ?: 23f
        sensorOrientation = c.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        buildUi(c)
        DepthEngine.warmUp(this)       // start NPU compile/cache load in the background right away
        pollStatus()
    }

    private fun pill(text: String, onClick: () -> Unit) = TextView(this).apply {
        this.text = text; setTextColor(Color.WHITE); textSize = 14f; gravity = Gravity.CENTER
        setPadding((14 * dp).toInt(), (8 * dp).toInt(), (14 * dp).toInt(), (8 * dp).toInt())
        background = GradientDrawable().apply { cornerRadius = 40 * dp; setColor(Color.argb(150, 30, 30, 34)) }
        setOnClickListener { onClick() }
    }

    private fun buildUi(c: CameraCharacteristics) {
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        surface = SurfaceView(this)
        // 3:4 portrait preview box, centred.
        val w = resources.displayMetrics.widthPixels
        root.addView(surface, FrameLayout.LayoutParams(w, w * 4 / 3, Gravity.TOP).apply { topMargin = (90 * dp).toInt() })
        surface.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(hd: SurfaceHolder) { hd.setFixedSize(1440, 1080); }
            override fun surfaceChanged(hd: SurfaceHolder, f: Int, ww: Int, hh: Int) { if (!surfaceReady) { surfaceReady = true; openCamera() } }
            override fun surfaceDestroyed(hd: SurfaceHolder) { surfaceReady = false; closeCamera() }
        })

        status = TextView(this).apply {
            setTextColor(Color.rgb(200, 200, 205)); textSize = 12f; typeface = android.graphics.Typeface.MONOSPACE
            setPadding((16 * dp).toInt(), (44 * dp).toInt(), (16 * dp).toInt(), 0)
        }
        root.addView(status, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.TOP))

        val bottom = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL }
        val zooms = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        val range = c.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
        val options = listOf(0.6f, 1f, 3f).filter { range == null || (it >= range.lower - 0.01f && it <= range.upper) }
        for (z in options) {
            val b = pill(if (z < 1f) ".6x" else "${z.toInt()}x") { setZoom(z) }
            b.tag = z; zoomButtons += b
            zooms.addView(b, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { setMargins((6 * dp).toInt(), 0, (6 * dp).toInt(), 0) })
        }
        bottom.addView(zooms)

        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val gallery = pill("Gallery") { pickFromGallery() }
        val shutter = View(this).apply {
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.WHITE); setStroke((5 * dp).toInt(), Color.rgb(90, 90, 95)) }
            setOnClickListener { takePicture() }
        }
        val probe = pill("Probe") { startActivity(Intent(this, ProbeActivity::class.java)) }
        row.addView(gallery, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { setMargins((20 * dp).toInt(), 0, (20 * dp).toInt(), 0) })
        row.addView(shutter, LinearLayout.LayoutParams((76 * dp).toInt(), (76 * dp).toInt()))
        row.addView(probe, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { setMargins((20 * dp).toInt(), 0, (20 * dp).toInt(), 0) })
        bottom.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = (18 * dp).toInt() })
        root.addView(bottom, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM).apply { bottomMargin = (40 * dp).toInt() })
        setContentView(root)
        highlightZoom()
    }

    private fun highlightZoom() = zoomButtons.forEach { b ->
        val on = abs((b.tag as Float) - zoom) < 0.01f
        (b.background as GradientDrawable).setColor(if (on) Color.argb(230, 255, 110, 60) else Color.argb(150, 30, 30, 34))
    }

    private fun pollStatus() {
        val eq = baseEq * zoom
        status.text = "${DepthEngine.status}\nLens ${"%.0f".format(eq)}mm eq · JPEG 4:3"
        ui.postDelayed({ if (!isFinishing) pollStatus() }, 500)
    }

    override fun onResume() {
        super.onResume()
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(arrayOf(Manifest.permission.CAMERA), 1)
        else if (surfaceReady && device == null) openCamera()
    }

    override fun onPause() { closeCamera(); super.onPause() }

    override fun onRequestPermissionsResult(rc: Int, p: Array<out String>, g: IntArray) {
        if (g.firstOrNull() == PackageManager.PERMISSION_GRANTED) { if (surfaceReady) openCamera() }
        else Toast.makeText(this, "Camera permission needed (Gallery still works)", Toast.LENGTH_LONG).show()
    }

    @SuppressLint("MissingPermission")
    private fun openCamera() {
        if (device != null || checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return
        val map = mgr.getCameraCharacteristics(camId).get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!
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
        val outs = listOf(OutputConfiguration(surface.holder.surface), OutputConfiguration(jpegReader!!.surface))
        d.createCaptureSession(SessionConfiguration(SessionConfiguration.SESSION_REGULAR, outs, exec,
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) { session = s; repeat() }
                override fun onConfigureFailed(s: CameraCaptureSession) { toast("Camera session failed") }
            }))
    }

    private fun CaptureRequest.Builder.common() = apply {
        set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
        set(CaptureRequest.CONTROL_ZOOM_RATIO, zoom)
    }

    private fun repeat() {
        val d = device ?: return; val s = session ?: return
        try {
            s.setRepeatingRequest(d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(surface.holder.surface); common()
            }.build(), null, camH)
        } catch (t: Throwable) { toast("Preview: ${t.message}") }
    }

    private fun setZoom(z: Float) { zoom = z; highlightZoom(); camH.post { repeat() } }

    private fun takePicture() {
        val d = device ?: return; val s = session ?: return; val r = jpegReader ?: return
        val eq = baseEq * zoom
        r.setOnImageAvailableListener({ rd ->
            rd.acquireNextImage()?.use { img ->
                val b = img.planes[0].buffer; val bytes = ByteArray(b.remaining()).also { b.get(it) }
                val f = File(cacheDir, "capture.jpg").apply { writeBytes(bytes) }
                ui.post { openEditor(Uri.fromFile(f), eq) }
            }
        }, camH)
        s.capture(d.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
            addTarget(r.surface); common()
            set(CaptureRequest.JPEG_QUALITY, 97.toByte())
            set(CaptureRequest.JPEG_ORIENTATION, sensorOrientation)   // phone held upright
        }.build(), null, camH)
    }

    private fun pickFromGallery() {
        startActivityForResult(Intent(MediaStore.ACTION_PICK_IMAGES).apply { type = "image/*" }, 7)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 7 && resultCode == RESULT_OK) data?.data?.let { openEditor(it, 0f) }
    }

    private fun openEditor(uri: Uri, eq: Float) {
        startActivity(Intent(this, EditorActivity::class.java).setData(uri).putExtra("phoneEq", eq)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
    }

    private fun closeCamera() {
        try { session?.close() } catch (_: Throwable) {}
        session = null; device?.close(); device = null; jpegReader?.close(); jpegReader = null
    }

    private fun toast(s: String) = ui.post { Toast.makeText(this, s, Toast.LENGTH_SHORT).show() }

    override fun onDestroy() { camThread.quitSafely(); super.onDestroy() }
}

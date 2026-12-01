package com.cameratesy.probe

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.hardware.camera2.CameraManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class ProbeActivity : Activity() {

    private val ui = Handler(Looper.getMainLooper())
    private lateinit var logView: TextView
    private lateinit var scroll: ScrollView
    private lateinit var status: TextView
    private lateinit var photoView: ImageView
    private lateinit var depthView: ImageView
    private lateinit var runBtn: Button
    @Volatile private var running = false
    private val prefs by lazy { getSharedPreferences("probe", MODE_PRIVATE) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        buildUi()
        Report.listener = { s -> ui.post { logView.append(s + "\n"); scroll.post { scroll.fullScroll(ScrollView.FOCUS_DOWN) } } }
        recoverAfterCrash()
    }

    private fun buildUi() {
        val pad = (12 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(pad, pad * 3, pad, pad); setBackgroundColor(Color.rgb(14, 14, 16))
        }
        root.addView(TextView(this).apply {
            text = "CameraTesy Probe — Depth Pro 2 + RAW feasibility"
            setTextColor(Color.WHITE); textSize = 17f; typeface = Typeface.DEFAULT_BOLD
        })
        root.addView(TextView(this).apply {
            text = "Point the back camera at a subject 0.5–2 m away with some background, hold still, tap RUN. " +
                "Takes ~1–3 min. Then COPY LOG and paste it back."
            setTextColor(Color.LTGRAY); textSize = 13f; setPadding(0, pad / 2, 0, pad / 2)
        })
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fun btn(label: String, onClick: () -> Unit) = Button(this).apply {
            text = label; setOnClickListener { onClick() }
            layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
        }.also { row.addView(it) }
        runBtn = btn("RUN") { start() }
        runBtn.setOnLongClickListener {
            prefs.edit().remove("skip").apply(); toast("Cleared crashed-backend skip list"); true
        }
        btn("COPY LOG") { copy() }
        btn("SHARE") { share() }
        root.addView(row)
        status = TextView(this).apply { setTextColor(Color.rgb(255, 140, 90)); textSize = 13f; setPadding(0, pad / 2, 0, pad / 2) }
        root.addView(status)
        val imgs = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        val h = (190 * resources.displayMetrics.density).toInt()
        photoView = ImageView(this).apply { layoutParams = LinearLayout.LayoutParams(0, h, 1f); scaleType = ImageView.ScaleType.FIT_CENTER }
        depthView = ImageView(this).apply { layoutParams = LinearLayout.LayoutParams(0, h, 1f); scaleType = ImageView.ScaleType.FIT_CENTER }
        imgs.addView(photoView); imgs.addView(depthView)
        root.addView(imgs)
        scroll = ScrollView(this).apply { layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f) }
        logView = TextView(this).apply {
            typeface = Typeface.MONOSPACE; textSize = 9.5f; setTextColor(Color.rgb(210, 210, 210)); setTextIsSelectable(true)
        }
        scroll.addView(logView)
        root.addView(scroll)
        setContentView(root)
    }

    private fun recoverAfterCrash() {
        val stage = File(filesDir, "last_stage.txt").takeIf { it.exists() }?.readText()?.trim() ?: return
        if (stage == "DONE") return
        val log = File(filesDir, "last_log.txt").takeIf { it.exists() }?.readText() ?: ""
        val banner = "!!! The previous run was killed during: $stage\n" +
            "!!! (native crash, or the app was closed). Its partial log is below. Tap RUN to retry;\n" +
            "!!! a depth backend that crashed is skipped next time (long-press RUN to clear).\n"
        if (stage.startsWith("depth:")) {
            val skip = prefs.getStringSet("skip", emptySet())!!.toMutableSet().apply { add(stage.removePrefix("depth:")) }
            prefs.edit().putStringSet("skip", skip).apply()
        }
        logView.text = banner + "\n" + log + "\n" + banner
        status.text = "Previous run crashed at: $stage — COPY LOG works on it"
        File(filesDir, "last_stage.txt").writeText("DONE")
    }

    private fun start() {
        if (running) return
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), 1); return
        }
        running = true; runBtn.isEnabled = false
        logView.text = ""; photoView.setImageDrawable(null); depthView.setImageDrawable(null)
        Thread({ runAll() }, "probe").start()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) start() else toast("Camera permission is required")
    }

    private fun setStatus(s: String) = ui.post { status.text = s }

    private fun runAll() {
        Report.begin(filesDir)
        val t0 = System.currentTimeMillis()
        Report.line("CameraTesy Probe ${packageManager.getPackageInfo(packageName, 0).versionName} — " +
            SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date()))
        val mgr = getSystemService(CameraManager::class.java)
        val cap = CaptureTest(this, mgr)
        try {
            setStatus("1/5 Device info…"); Report.stage("device")
            try { DeviceProbe.run(this) } catch (t: Throwable) { Report.error("device probe", t) }

            setStatus("2/5 Camera inventory…"); Report.stage("cameras")
            val targets = try { CameraProbe.run(mgr) } catch (t: Throwable) { Report.error("camera inventory", t); emptyList() }

            setStatus("3/5 RAW capture on each camera…"); Report.stage("raw")
            try { cap.runRaw(targets) } catch (t: Throwable) { Report.error("raw test", t) }

            setStatus("4/5 Taking a photo for depth…"); Report.stage("depth-input")
            val input = try { cap.captureDepthInput(targets, DepthBench.W) } catch (t: Throwable) { Report.error("depth input", t); null }
            input?.let { i -> ui.post { photoView.setImageBitmap(i.bitmap.let { b -> android.graphics.Bitmap.createBitmap(b, 0, 0, b.width, b.height, android.graphics.Matrix().apply { postRotate(i.sensorOrientation.toFloat()) }, true) }) } }

            setStatus("5/5 Running Depth Pro 2 on CPU / GPU / NPU (first NPU compile can take a while)…")
            val skip = prefs.getStringSet("skip", emptySet())!!
            try {
                DepthBench(this).run(input, skip,
                    onStatus = { setStatus(it) },
                    onTimeout = { name ->
                        prefs.edit().putStringSet("skip", prefs.getStringSet("skip", emptySet())!! + name).apply()
                    },
                ) { name, depth: Bitmap, _ ->
                    ui.post { depthView.setImageBitmap(depth); status.text = "Depth map from: $name" }
                }
            } catch (t: Throwable) { Report.error("depth bench", t) }
        } finally {
            cap.close()
            Report.section("SUMMARY")
            Report.verdicts().forEach { Report.line("  * $it") }
            Report.line("  total time ${(System.currentTimeMillis() - t0) / 1000}s")
            Report.end()
            ui.post { running = false; runBtn.isEnabled = true; if (!status.text.startsWith("Depth map")) status.text = "Done. Tap COPY LOG." }
        }
    }

    private fun currentLog(): String = Report.text().ifEmpty { logView.text.toString() }

    private fun copy() {
        val text = currentLog()
        getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("CameraTesy log", text))
        toast("Copied ${text.length / 1024} KB")
    }

    private fun share() {
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"; putExtra(Intent.EXTRA_TEXT, currentLog().take(400_000))
        }, "Share log"))
    }

    private fun toast(s: String) = ui.post { Toast.makeText(this, s, Toast.LENGTH_SHORT).show() }
}

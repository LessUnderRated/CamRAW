package com.cameratesy.probe

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/**
 * The last crash, shown before anything else starts. Runs in its own process (":crash", see the manifest), and that
 * process loads nothing else (LensApp returns at once there), so it opens even when the camera, the depth model or a
 * GPU driver kills the main process within a second of launch. Opened by the crash handler at the moment of a Java
 * crash, and by CameraActivity at start when a log is waiting (native crashes, read from Android's exit record).
 */
class CrashActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val dp = resources.displayMetrics.density
        val text = CrashLog.text(this).ifEmpty { "(no log)" }
        CrashLog.clear(this)           // shown once, however this screen is left (Back included); Downloads keeps a copy
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.rgb(14, 14, 16))
            setPadding((14 * dp).toInt(), (40 * dp).toInt(), (14 * dp).toInt(), (14 * dp).toInt())
        }
        col.addView(TextView(this).apply {
            setText("CamRaw crashed last time"); setTextColor(Color.WHITE); textSize = 19f; typeface = Typeface.DEFAULT_BOLD
        })
        col.addView(TextView(this).apply {
            setText("Copy this and send it. SAFE MODE opens the camera without live lens effects, the light meter or the depth model, " +
                "so you can still shoot. A copy is in Files › Download › CamRaw › CamRaw-crash.txt.")
            setTextColor(Color.rgb(190, 190, 195)); textSize = 12.5f; setPadding(0, (6 * dp).toInt(), 0, (8 * dp).toInt())
        })
        val log = TextView(this).apply {
            setText(text); setTextColor(Color.rgb(230, 230, 230)); textSize = 10f; typeface = Typeface.MONOSPACE
            setTextIsSelectable(true); setPadding((8 * dp).toInt(), (8 * dp).toInt(), (8 * dp).toInt(), (8 * dp).toInt())
            setBackgroundColor(Color.rgb(28, 28, 32))
        }
        col.addView(ScrollView(this).apply { addView(log) }, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        fun btn(label: String, onClick: () -> Unit) = Button(this).apply { setText(label); isAllCaps = false; setOnClickListener { onClick() } }
        val row1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        row1.addView(btn("Copy") {
            getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("CamRaw crash", text))
            Toast.makeText(this, "Copied", Toast.LENGTH_SHORT).show()
        }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        row1.addView(btn("Share") {
            startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply { type = "text/plain"; putExtra(Intent.EXTRA_TEXT, text) }, "Send crash log"))
        }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        val row2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        row2.addView(btn("Open in SAFE MODE") { open(true) }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        row2.addView(btn("Open normally") { open(false) }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        col.addView(row1, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = (8 * dp).toInt() })
        col.addView(row2, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        setContentView(col)
    }

    private fun open(safe: Boolean) {
        CrashLog.clear(this)           // the Downloads copy stays
        startActivity(Intent(this, CameraActivity::class.java).putExtra(CameraActivity.EXTRA_SAFE, safe)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        finish()
    }
}

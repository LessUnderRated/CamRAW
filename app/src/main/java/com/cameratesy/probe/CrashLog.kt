package com.cameratesy.probe

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Persists crashes / caught render errors so they can be copied from the app on the next launch. */
object CrashLog {
    private fun file(ctx: Context) = File(ctx.filesDir, "crash.txt")

    fun install(ctx: Context) {
        val app = ctx.applicationContext
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            try { record(app, e, "CRASH on thread '${t.name}'") } catch (_: Throwable) {}
            prev?.uncaughtException(t, e)
        }
    }

    fun record(ctx: Context, e: Throwable, what: String) {
        val sw = StringWriter(); e.printStackTrace(PrintWriter(sw))
        val ver = try { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName } catch (_: Throwable) { "?" }
        val head = "CamRaw $ver · ${Build.MODEL} · Android ${Build.VERSION.RELEASE} · " +
            SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
        file(ctx).appendText("$head\n$what\n$sw\n\n")
        AppLog.log(ctx, "ERROR $what: ${e.javaClass.simpleName}: ${e.message}")
    }

    /** If a log exists, show it with a Copy button (then delete it). */
    fun showIfAny(a: Activity) {
        val f = file(a); if (!f.exists()) return
        val text = f.readText().takeLast(60_000); f.delete()
        val tv = TextView(a).apply { setText(text); textSize = 10f; setTextIsSelectable(true); setPadding(40, 20, 40, 20) }
        AlertDialog.Builder(a, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("CamRaw hit an error")
            .setView(ScrollView(a).apply { addView(tv) })
            .setPositiveButton("Copy") { _, _ ->
                a.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("CamRaw crash", text))
                Toast.makeText(a, "Copied", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Close", null)
            .show()
    }
}

/**
 * Running diagnostics log (captures, merges, RAW develops, errors) that can be copied from the app: long-press the
 * editor title or the camera's Gallery button.
 */
object AppLog {
    private const val MAX = 200_000
    private fun file(ctx: Context) = File(ctx.applicationContext.filesDir, "log.txt")

    @Synchronized fun log(ctx: Context, line: String) {
        try {
            val f = file(ctx)
            if (f.exists() && f.length() > MAX) f.writeText(f.readText().takeLast(MAX / 2))
            if (!f.exists() || f.length() == 0L) {
                val ver = try { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName } catch (_: Throwable) { "?" }
                f.appendText("CamRaw $ver · ${Build.MODEL} · Android ${Build.VERSION.RELEASE}\n")
            }
            f.appendText(SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date()) + "  " + line + "\n")
        } catch (_: Throwable) {}
    }

    fun show(a: Activity) {
        val f = file(a)
        val text = if (f.exists()) f.readText().takeLast(60_000) else "(log is empty)"
        val tv = TextView(a).apply { setText(text); textSize = 10f; setTextIsSelectable(true); setPadding(40, 20, 40, 20); typeface = android.graphics.Typeface.MONOSPACE }
        val sv = ScrollView(a).apply { addView(tv); post { fullScroll(android.view.View.FOCUS_DOWN) } }
        AlertDialog.Builder(a, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("CamRaw log")
            .setView(sv)
            .setPositiveButton("Copy") { _, _ ->
                a.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("CamRaw log", text))
                Toast.makeText(a, "Log copied", Toast.LENGTH_SHORT).show()
            }
            .setNeutralButton("Clear") { _, _ -> f.delete(); Toast.makeText(a, "Log cleared", Toast.LENGTH_SHORT).show() }
            .setNegativeButton("Close", null)
            .show()
    }
}

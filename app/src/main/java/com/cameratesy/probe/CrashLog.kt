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

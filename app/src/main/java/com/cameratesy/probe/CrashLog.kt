package com.cameratesy.probe

import android.app.Activity
import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.MediaStore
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
import kotlin.system.exitProcess

/** Persists crashes / caught render errors so they can be copied from the app on the next launch. */
object CrashLog {
    private fun file(ctx: Context) = File(ctx.filesDir, "crash.txt")

    fun install(ctx: Context) {
        val app = ctx.applicationContext
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            try { record(app, e, "CRASH on thread '${t.name}'", crashed = true) } catch (_: Throwable) {}
            // show it right away, from the separate ":crash" process, instead of the system's "keeps stopping" box
            val shown = try {
                app.startActivity(Intent(app, CrashActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)); true
            } catch (_: Throwable) { false }
            if (shown) { android.os.Process.killProcess(android.os.Process.myPid()); exitProcess(10) }
            prev?.uncaughtException(t, e)
        }
    }

    fun text(ctx: Context): String = try { file(ctx).readText().takeLast(60_000) } catch (_: Throwable) { "" }
    fun clear(ctx: Context) { file(ctx).delete(); marker(ctx).delete() }
    /** Exists only after a real crash (not after errors the app caught and carried on from): what opens the crash screen. */
    private fun marker(ctx: Context) = File(ctx.filesDir, "crashed")

    /** Appends [e] to the log; [crashed] = the app really died (uncaught, or Android's exit record), which makes the
     *  crash screen open at the next start. Caught errors are only logged. */
    fun record(ctx: Context, e: Throwable, what: String, crashed: Boolean = false) {
        if (crashed) try { marker(ctx).createNewFile() } catch (_: Throwable) {}
        val sw = StringWriter(); e.printStackTrace(PrintWriter(sw))
        val ver = try { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName } catch (_: Throwable) { "?" }
        val head = "CamRaw $ver · ${Build.MODEL} · Android ${Build.VERSION.RELEASE} · " +
            SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
        file(ctx).appendText("$head\n$what\n$sw\n\n")
        try { exportPublic(ctx, file(ctx).readText().takeLast(200_000)) } catch (_: Throwable) {}
        AppLog.log(ctx, "ERROR $what: ${e.javaClass.simpleName}: ${e.message}")
    }

    /** A copy in Downloads/CamRaw/CamRaw-crash.txt, readable in the Files app even when CamRaw can't start. */
    private fun exportPublic(ctx: Context, text: String) {
        val cr = ctx.contentResolver
        val coll = MediaStore.Downloads.EXTERNAL_CONTENT_URI
        val name = "CamRaw-crash.txt"
        var uri: Uri? = null
        cr.query(coll, arrayOf(MediaStore.MediaColumns._ID), "${MediaStore.MediaColumns.DISPLAY_NAME}=? AND ${MediaStore.MediaColumns.RELATIVE_PATH}=?",
            arrayOf(name, "Download/CamRaw/"), null)?.use { c -> if (c.moveToFirst()) uri = ContentUris.withAppendedId(coll, c.getLong(0)) }
        if (uri == null) uri = cr.insert(coll, ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name); put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
            put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/CamRaw")
        })
        uri?.let { u -> cr.openOutputStream(u, "wt")?.use { it.write(text.toByteArray()) } }
    }

    fun has(ctx: Context) = marker(ctx).exists()

    /** How the last run ended, from Android's own record (ApplicationExitInfo): a native crash (e.g. inside a GPU
     *  driver), an ANR or a Java crash is written to the log, each once. */
    fun checkLastExit(ctx: Context) {
        try {
            val am = ctx.getSystemService(ActivityManager::class.java)
            val sp = ctx.getSharedPreferences("crashlog", Context.MODE_PRIVATE)
            val seen = sp.getLong("exitSeen", 0L)
            // the main process only (the crash screen's own ":crash" process ends quietly in the background)
            val e = am.getHistoricalProcessExitReasons(ctx.packageName, 0, 16).firstOrNull { it.processName == ctx.packageName } ?: return
            val onScreen = e.importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_VISIBLE
            if (e.timestamp <= seen) return
            sp.edit().putLong("exitSeen", e.timestamp).apply()
            val kind = when (e.reason) {
                ApplicationExitInfo.REASON_CRASH_NATIVE -> "NATIVE CRASH (signal ${e.status})"
                ApplicationExitInfo.REASON_ANR -> "ANR (app froze)"
                ApplicationExitInfo.REASON_CRASH -> if (marker(ctx).exists()) return else "CRASH"
                ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "INITIALIZATION FAILURE"
                // kills count only while the app was on screen: in the background the system ends apps all the time
                ApplicationExitInfo.REASON_SIGNALED -> if (onScreen) "KILLED BY SIGNAL ${e.status} while on screen" else return
                ApplicationExitInfo.REASON_LOW_MEMORY -> if (onScreen) "KILLED FOR LOW MEMORY while on screen (pss ${e.pss / 1024} MB, rss ${e.rss / 1024} MB)" else return
                ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> if (onScreen) "KILLED FOR EXCESSIVE RESOURCE USE while on screen" else return
                ApplicationExitInfo.REASON_DEPENDENCY_DIED -> if (onScreen) "A DEPENDENCY DIED while on screen" else return
                ApplicationExitInfo.REASON_OTHER, ApplicationExitInfo.REASON_UNKNOWN ->
                    if (onScreen) "ENDED while on screen (reason ${e.reason}, status ${e.status})" else return
                else -> return       // user closed it, update, normal exit
            }
            val trace = if (e.reason == ApplicationExitInfo.REASON_ANR)
                try { e.traceInputStream?.bufferedReader()?.use { it.readText().take(20_000) } } catch (_: Throwable) { null } else null
            val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(e.timestamp))
            val gl = ctx.getSharedPreferences("crashlog", Context.MODE_PRIVATE).getString("glStep", null)
                ?: ctx.getSharedPreferences("crashlog", Context.MODE_PRIVATE).getString("step", null)
            val what = "Last run ended: $kind at $stamp - ${e.description ?: "no description"}" +
                (if (gl != null) "\nIn the middle of: $gl" else "") + (trace?.let { "\n$it" } ?: "")
            record(ctx, RuntimeException(what), "PREVIOUS RUN", crashed = true)
        } catch (_: Throwable) {}
    }

    /** Marks a risky GPU step (shader compile) so a native crash inside the driver can be named on the next start. */
    fun glStep(ctx: Context, step: String?) {
        ctx.getSharedPreferences("crashlog", Context.MODE_PRIVATE).edit().apply { if (step == null) remove("glStep") else putString("glStep", step) }.commit()
    }
    /** Marks any risky native step (depth model load, first live frames) the same way. */
    fun step(ctx: Context, step: String?) {
        ctx.getSharedPreferences("crashlog", Context.MODE_PRIVATE).edit().apply { if (step == null) remove("step") else putString("step", step) }.commit()
    }
    fun lastStep(ctx: Context): String? = ctx.getSharedPreferences("crashlog", Context.MODE_PRIVATE).getString("step", null)
    fun lastGlStep(ctx: Context): String? = ctx.getSharedPreferences("crashlog", Context.MODE_PRIVATE).getString("glStep", null)

    /** If a log exists, show it with a Copy button; it is deleted only once the dialog is dismissed (a crash right
     *  after the dialog opened used to take the log with it). [then] runs when it closes (or at once if there is none). */
    fun showIfAny(a: Activity, then: () -> Unit = {}) {
        val f = file(a); if (!f.exists()) { then(); return }
        val text = f.readText().takeLast(60_000)
        val tv = TextView(a).apply { setText(text); textSize = 10f; setTextIsSelectable(true); setPadding(40, 20, 40, 20) }
        AlertDialog.Builder(a, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("CamRaw hit an error")
            .setView(ScrollView(a).apply { addView(tv) })
            .setPositiveButton("Copy") { _, _ ->
                a.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("CamRaw crash", text))
                Toast.makeText(a, "Copied", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Close", null)
            .setOnDismissListener { f.delete(); then() }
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

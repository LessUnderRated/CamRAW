package com.cameratesy.probe

import java.io.File
import java.io.FileWriter
import java.io.PrintWriter
import java.io.StringWriter
import java.util.Locale

/** The single copyable log. Everything the tests find goes through here. */
object Report {
    private val sb = StringBuilder()
    private val verdicts = mutableListOf<String>()
    @Volatile var listener: ((String) -> Unit)? = null

    private var file: FileWriter? = null
    private var stageFile: File? = null

    /** Start a fresh run whose log is mirrored to disk line by line (survives native crashes). */
    @Synchronized fun begin(dir: File) {
        sb.setLength(0); verdicts.clear()
        file?.close()
        file = FileWriter(File(dir, "last_log.txt"), false)
        stageFile = File(dir, "last_stage.txt")
    }

    /** Record what we are about to do; if the process dies, the next launch knows where. */
    fun stage(name: String) { try { stageFile?.writeText(name) } catch (_: Throwable) {} }

    @Synchronized fun end() { stage("DONE"); file?.close(); file = null }

    fun line(s: String = "") {
        synchronized(this) {
            sb.append(s).append('\n')
            try { file?.apply { write(s); write("\n"); flush() } } catch (_: Throwable) {}
        }
        listener?.invoke(s)
    }

    fun section(title: String) { line(); line("=== $title ===") }

    fun kv(key: String, value: Any?) = line("  ${key.padEnd(28)}: ${value ?: "-"}")

    fun error(where: String, t: Throwable) {
        val sw = StringWriter(); t.printStackTrace(PrintWriter(sw))
        val trace = sw.toString().lines().take(14).joinToString("\n    ")
        line("  !! $where FAILED: ${t.javaClass.simpleName}: ${t.message}\n    $trace")
    }

    /** One-line conclusions, repeated in the summary at the end of the log. */
    @Synchronized fun verdict(s: String) { verdicts += s; line("  >> $s") }

    @Synchronized fun verdicts(): List<String> = verdicts.toList()

    @Synchronized fun text(): String = sb.toString()
}

fun Float.f(d: Int = 2) = String.format(Locale.US, "%.${d}f", this)
fun Double.f(d: Int = 2) = String.format(Locale.US, "%.${d}f", this)

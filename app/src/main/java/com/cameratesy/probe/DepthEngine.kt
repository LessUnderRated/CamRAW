package com.cameratesy.probe

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtLoggingLevel
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.system.Os
import android.util.Log
import java.io.File
import java.nio.FloatBuffer
import java.util.concurrent.Executors
import java.util.concurrent.Future
import kotlin.math.hypot
import kotlin.math.max

/**
 * Depth Pro 2 (S, 480x640) on the Snapdragon NPU via ONNX Runtime + QNN, with the compiled NPU graph
 * cached on disk (first launch compiles ~40 s, later launches load in ~1 s). Falls back to the CPU.
 * Other chips (Exynos, Tensor, MediaTek): the fastest correct of NNAPI / XNNPACK / CPU ([loadOther]).
 */
object DepthEngine {
    private const val TAG = "DepthEngine"
    const val MW = 640
    const val MH = 480
    private const val MODEL = "models/depthpro2-s_480x640.onnx"

    /** Upright depth map: [norm] is inverse depth / invMax; metric depth D = uDK / norm (meters). */
    class DepthMap(val w: Int, val h: Int, val norm: FloatArray, val uDK: Float, val ms: Long, val backend: String, val enhanced: Boolean = false, val fOverW: Float = 0f) {
        /** Centre crop by factor [c] (>= 1), keeping metric scale. */
        fun crop(c: Float): DepthMap {
            if (c <= 1.001f) return this
            val cw = maxOf(8, Math.round(w / c)); val ch = maxOf(8, Math.round(h / c))
            val x0 = (w - cw) / 2; val y0 = (h - ch) / 2
            val out = FloatArray(cw * ch)
            for (y in 0 until ch) System.arraycopy(norm, (y0 + y) * w + x0, out, y * cw, cw)
            return DepthMap(cw, ch, out, uDK, ms, backend, enhanced, fOverW)
        }
        fun metersAt(u: Float, v: Float): Float {
            val x = (u * (w - 1)).toInt().coerceIn(0, w - 1); val y = (v * (h - 1)).toInt().coerceIn(0, h - 1)
            val vals = ArrayList<Float>(25)
            for (j in -2..2) for (i in -2..2) vals += norm[(y + j).coerceIn(0, h - 1) * w + (x + i).coerceIn(0, w - 1)]
            vals.sort()
            return uDK / max(vals[12], 1e-6f)
        }
    }

    @Volatile var status: String = "Depth: not started"; private set
    @Volatile var backend: String = "?"; private set
    private val exec = Executors.newSingleThreadExecutor { r -> Thread(r, "depth").apply { isDaemon = true } }
    private var session: OrtSession? = null
    private var ready: Future<*>? = null
    private val env by lazy { OrtEnvironment.getEnvironment(OrtLoggingLevel.ORT_LOGGING_LEVEL_WARNING, "lens") }

    @Synchronized fun warmUp(ctx: Context): Future<*> {
        ready?.let { return it }
        val app = ctx.applicationContext
        return exec.submit { CrashLog.step(app, "loading the depth model (Depth Pro 2, QNN)"); try { load(app) } finally { CrashLog.step(app, null) }; try { AppLog.log(app, "$status · chip ${android.os.Build.SOC_MANUFACTURER} ${android.os.Build.SOC_MODEL}") } catch (_: Throwable) {} }.also { ready = it }
    }

    private fun modelFile(ctx: Context): File {
        val out = File(ctx.filesDir, MODEL)
        val len = ctx.assets.openFd(MODEL).use { it.length }
        if (!out.exists() || out.length() != len) {
            out.parentFile?.mkdirs()
            ctx.assets.open(MODEL).use { i -> out.outputStream().use { o -> i.copyTo(o, 1 shl 20) } }
        }
        return out
    }

    private fun qnnOptions(ctx: Context): OrtSession.SessionOptions {
        val lib = ctx.applicationInfo.nativeLibraryDir
        try { Os.setenv("ADSP_LIBRARY_PATH", "$lib;/vendor/lib/rfsa/adsp;/vendor/dsp/cdsp;/system/lib/rfsa/adsp;/dsp", true) } catch (_: Throwable) {}
        return OrtSession.SessionOptions().apply {
            addQnn(mapOf(
                "backend_path" to "$lib/libQnnHtp.so",
                "htp_performance_mode" to "burst",
                "enable_htp_fp16_precision" to "1",
                "htp_graph_finalization_optimization_mode" to "3",
            ))
        }
    }

    /** Snapdragon (the QNN NPU path exists only there; on Exynos / Tensor / MediaTek its libraries can crash). */
    fun isQualcomm(): Boolean {
        val s = (android.os.Build.SOC_MANUFACTURER + " " + android.os.Build.SOC_MODEL + " " + android.os.Build.HARDWARE).lowercase()
        return "qti" in s || "qualcomm" in s || "snapdragon" in s || Regex("\\bsm\\d{4}").containsMatchIn(s)
    }

    private fun load(ctx: Context) {
        val t0 = System.currentTimeMillis()
        val model = modelFile(ctx)
        if (!isQualcomm()) { loadOther(ctx, model, t0); return }
        // Cache key = model size + QNN HTP library size: app updates that don't change the model or the
        // QNN runtime reuse the compiled NPU graph (no 40 s recompile after every install).
        val htp = File(ctx.applicationInfo.nativeLibraryDir, "libQnnHtp.so").length()
        val cache = File(ctx.filesDir, "dp2s_qnn_ctx_${model.length()}_$htp.onnx")
        ctx.filesDir.listFiles { f -> f.name.startsWith("dp2s_qnn_ctx_") && f != cache }?.forEach { it.delete() }
        if (cache.exists()) {
            status = "Depth: loading cached NPU graph…"
            try {
                session = env.createSession(cache.absolutePath, qnnOptions(ctx)); backend = "NPU"
                status = "Depth: NPU ready (${System.currentTimeMillis() - t0} ms)"; return
            } catch (t: Throwable) { Log.w(TAG, "cached ctx failed", t); cache.delete() }
        }
        status = "Depth: compiling for NPU (first launch only, ~40 s)…"
        try {
            val o = qnnOptions(ctx).apply {
                addConfigEntry("ep.context_enable", "1")
                addConfigEntry("ep.context_embed_mode", "1")
                addConfigEntry("ep.context_file_path", cache.absolutePath)
            }
            session = env.createSession(model.absolutePath, o); backend = "NPU"
            status = "Depth: NPU ready (compiled in ${(System.currentTimeMillis() - t0) / 1000} s)"
            return
        } catch (t: Throwable) { Log.w(TAG, "QNN failed", t); cache.delete() }
        session = env.createSession(model.absolutePath, OrtSession.SessionOptions().apply { setIntraOpNumThreads(4) })
        backend = "CPU"; status = "Depth: CPU (NPU unavailable)"
    }

    private fun options(name: String): OrtSession.SessionOptions = OrtSession.SessionOptions().apply {
        when (name) {
            "NNAPI" -> addNnapi(java.util.EnumSet.of(ai.onnxruntime.providers.NNAPIFlags.USE_FP16))
            "XNNPACK" -> { addXnnpack(mapOf("intra_op_num_threads" to "4")); setIntraOpNumThreads(1) }
            else -> setIntraOpNumThreads(4)
        }
    }

    private fun floats(ctx: Context, name: String): FloatArray? = try {
        val b = ctx.assets.open(name).use { it.readBytes() }
        val bb = java.nio.ByteBuffer.wrap(b).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        FloatArray(bb.remaining() / 4).also { bb.asFloatBuffer().get(it) }
    } catch (_: Throwable) { null }

    private fun runOnce(s: OrtSession, chw: FloatArray): FloatArray =
        OnnxTensor.createTensor(env, FloatBuffer.wrap(chw), longArrayOf(1, 3, MH.toLong(), MW.toLong())).use { t ->
            s.run(mapOf("frame" to t)).use { r -> val fb = (r[0] as OnnxTensor).floatBuffer; FloatArray(fb.remaining()).also { fb.get(it) } }
        }

    /**
     * Not a Snapdragon: try NNAPI (the vendor NPU / GPU driver, fp16), ONNX Runtime's XNNPACK and plain CPU, each checked
     * against the reference output exported from PyTorch (mean relative error < 5%), and keep the fastest that is
     * right. The pick is remembered; a backend that crashed the app while being tried is never tried again.
     */
    private fun loadOther(ctx: Context, model: File, t0: Long) {
        val prefs = ctx.getSharedPreferences("camraw", Context.MODE_PRIVATE)
        val key = "depth_backend_${model.length()}"
        val trying = prefs.getString("depth_trying", null)
        if (trying != null) prefs.edit().putBoolean("depth_bad_$trying", true).remove("depth_trying").commit()
        val saved = prefs.getString(key, null)
        val all = listOf("NNAPI", "XNNPACK", "CPU").filter { it == "CPU" || !prefs.getBoolean("depth_bad_$it", false) }
        if (saved != null && saved in all) {
            try {
                status = "Depth: loading ($saved)…"
                session = env.createSession(model.absolutePath, options(saved)); backend = saved
                status = "Depth: $saved ready (${System.currentTimeMillis() - t0} ms)"; return
            } catch (t: Throwable) { Log.w(TAG, "$saved failed", t); prefs.edit().remove(key).apply() }
        }
        val refIn = floats(ctx, "models/ref_input.bin"); val refOut = floats(ctx, "models/ref_output.bin")
        var best: Pair<String, Long>? = null; var bestSession: OrtSession? = null
        val notes = ArrayList<String>()
        for (name in all) {
            status = "Depth: testing $name (first launch only)…"
            prefs.edit().putString("depth_trying", name).commit()
            try {
                val s = env.createSession(model.absolutePath, options(name))
                var ok = true; var ms = Long.MAX_VALUE
                if (refIn != null && refOut != null) {
                    val out = runOnce(s, refIn)
                    var num = 0.0; var den = 0.0
                    for (i in out.indices) { num += kotlin.math.abs(out[i] - refOut[i]); den += kotlin.math.abs(refOut[i]) }
                    val err = num / maxOf(den, 1e-12)
                    ok = err < 0.05
                    val tA = System.currentTimeMillis(); runOnce(s, refIn); ms = System.currentTimeMillis() - tA
                    notes += String.format(java.util.Locale.US, "%s %d ms err %.2f%%", name, ms, err * 100)
                }
                if (ok && (best == null || ms < best.second)) { bestSession?.close(); best = name to ms; bestSession = s } else s.close()
            } catch (t: Throwable) { notes += "$name failed (${t.javaClass.simpleName})"; Log.w(TAG, "$name failed", t) }
            prefs.edit().remove("depth_trying").commit()
        }
        val b = best
        if (b != null && bestSession != null) {
            session = bestSession; backend = b.first
            prefs.edit().putString(key, b.first).apply()
            status = "Depth: ${b.first} (${notes.joinToString(" · ")})"
        } else {
            session = env.createSession(model.absolutePath, OrtSession.SessionOptions().apply { setIntraOpNumThreads(4) })
            backend = "CPU"; status = "Depth: CPU (${notes.joinToString(" · ")})"
        }
    }

    /**
     * Estimate depth for [bmp] (upright). [phoneEq] is the 35mm-equivalent focal length of the photo.
     * Portrait photos are rotated to landscape for the model and the result rotated back.
     */
    /** Mean luminance (0..1) of a bitmap, sampled sparsely. */
    fun meanLuma(b: Bitmap): Float {
        val w = b.width; val h = b.height; var s = 0.0; var n = 0
        val px = IntArray(w * h).also { b.getPixels(it, 0, w, 0, 0, w, h) }
        var i = 0
        while (i < px.size) { val c = px[i]; s += (0.299 * ((c shr 16) and 255) + 0.587 * ((c shr 8) and 255) + 0.114 * (c and 255)) / 255.0; n++; i += 7 }
        return (s / n).toFloat()
    }

    /**
     * CLAHE (contrast-limited adaptive histogram equalisation) on luminance, 8x8 tiles, clip limit 2.5,
     * bilinear blend of tile mappings; colour is kept by scaling RGB with Y'/Y. Used to help the depth
     * model on dark scenes (CLAHE is the classical still-image low-light enhancement).
     */
    fun clahe(px: IntArray, w: Int, h: Int, tiles: Int = 8, clip: Float = 2.5f) {
        val y = IntArray(px.size) { i -> val c = px[i]; ((77 * ((c shr 16) and 255) + 150 * ((c shr 8) and 255) + 29 * (c and 255)) shr 8) }
        val tw = (w + tiles - 1) / tiles; val th = (h + tiles - 1) / tiles
        val maps = Array(tiles * tiles) { IntArray(256) }
        for (ty in 0 until tiles) for (tx in 0 until tiles) {
            val hist = IntArray(256); var n = 0
            for (yy in ty * th until minOf(h, (ty + 1) * th)) for (xx in tx * tw until minOf(w, (tx + 1) * tw)) { hist[y[yy * w + xx]]++; n++ }
            if (n == 0) continue
            val limit = maxOf(1, (clip * n / 256).toInt()); var excess = 0
            for (k in 0 until 256) if (hist[k] > limit) { excess += hist[k] - limit; hist[k] = limit }
            val add = excess / 256
            var cdf = 0; val m = maps[ty * tiles + tx]
            for (k in 0 until 256) { cdf += hist[k] + add; m[k] = minOf(255, cdf * 255 / n) }
        }
        for (yy in 0 until h) {
            val gy = (yy.toFloat() / th - 0.5f).coerceIn(0f, tiles - 1f); val y0 = gy.toInt().coerceAtMost(tiles - 2).coerceAtLeast(0); val fy = gy - y0
            for (xx in 0 until w) {
                val gx = (xx.toFloat() / tw - 0.5f).coerceIn(0f, tiles - 1f); val x0 = gx.toInt().coerceAtMost(tiles - 2).coerceAtLeast(0); val fx = gx - x0
                val i = yy * w + xx; val v = y[i]
                val a = maps[y0 * tiles + x0][v]; val b = maps[y0 * tiles + x0 + 1][v]
                val c = maps[(y0 + 1) * tiles + x0][v]; val d = maps[(y0 + 1) * tiles + x0 + 1][v]
                val ny = (a * (1 - fx) + b * fx) * (1 - fy) + (c * (1 - fx) + d * fx) * fy
                val g = if (v > 0) ny / v else 1f
                val p = px[i]
                val r = (((p shr 16) and 255) * g).toInt().coerceIn(0, 255)
                val gg = (((p shr 8) and 255) * g).toInt().coerceIn(0, 255)
                val bb = ((p and 255) * g).toInt().coerceIn(0, 255)
                px[i] = (0xff shl 24) or (r shl 16) or (gg shl 8) or bb
            }
        }
    }

    /** lowLight: 0 = auto (CLAHE when the scene is dark), 1 = off, 2 = always. */
    fun estimate(ctx: Context, bmp: Bitmap, phoneEq: Float, lowLight: Int = 0): DepthMap {
        warmUp(ctx).get()
        val s = session ?: throw IllegalStateException("depth session not loaded")
        val portrait = bmp.height > bmp.width
        val input = Bitmap.createBitmap(MW, MH, Bitmap.Config.ARGB_8888)
        Canvas(input).apply {
            if (portrait) { translate(MW.toFloat(), 0f); rotate(90f) }   // upright portrait -> landscape (CW)
            val dst = if (portrait) Rect(0, 0, MH, MW) else Rect(0, 0, MW, MH)
            drawBitmap(bmp, null, dst, Paint(Paint.FILTER_BITMAP_FLAG))
        }
        val px = IntArray(MW * MH).also { input.getPixels(it, 0, MW, 0, 0, MW, MH) }
        val dark = meanLuma(input) < 0.22f
        val enhanced = lowLight == 2 || (lowLight == 0 && dark)
        if (enhanced) clahe(px, MW, MH)
        val hw = MW * MH
        val chw = FloatArray(3 * hw)
        for (i in 0 until hw) {
            val c = px[i]
            chw[i] = ((c shr 16) and 255) / 255f; chw[hw + i] = ((c shr 8) and 255) / 255f; chw[2 * hw + i] = (c and 255) / 255f
        }
        val t0 = System.currentTimeMillis()
        val inv = OnnxTensor.createTensor(env, FloatBuffer.wrap(chw), longArrayOf(1, 3, MH.toLong(), MW.toLong())).use { t ->
            s.run(mapOf("frame" to t)).use { r ->
                val fb = (r[0] as OnnxTensor).floatBuffer; FloatArray(fb.remaining()).also { fb.get(it) }
            }
        }
        val ms = System.currentTimeMillis() - t0
        var invMax = 1e-6f
        for (v in inv) if (v > invMax) invMax = v
        // f in model pixels: equivalent focal over the 43.27 mm diagonal, scaled to the model's long side.
        val longSide = max(bmp.width, bmp.height).toFloat()
        val fpxModel = phoneEq * hypot(bmp.width.toFloat(), bmp.height.toFloat()) / 43.27f * (MW / longSide)
        val uDK = fpxModel / (MW * invMax)
        val w: Int; val h: Int; val norm = FloatArray(hw)
        if (portrait) {
            w = MH; h = MW
            // landscape (x,y) came from portrait (px=y', py=MH-1-x')... invert the CW rotation:
            for (y in 0 until MH) for (x in 0 until MW) {
                val pxp = y; val pyp = MW - 1 - x
                norm[pyp * w + pxp] = inv[y * MW + x] / invMax
            }
        } else {
            w = MW; h = MH
            for (i in 0 until hw) norm[i] = inv[i] / invMax
        }
        return DepthMap(w, h, norm, uDK, ms, backend, enhanced, fpxModel / MW)
    }
}

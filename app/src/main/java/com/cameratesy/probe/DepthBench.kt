package com.cameratesy.probe

import ai.onnxruntime.providers.NNAPIFlags
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtLoggingLevel
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.system.Os
import org.tensorflow.lite.Interpreter
import org.tensorflow.lite.gpu.GpuDelegate
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.EnumSet
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** Runs the exported Depth Pro 2 S on every Android backend we can reach and logs speed + accuracy. */
class DepthBench(private val ctx: Context) {

    companion object {
        const val H = 480
        const val W = 640
        const val ONNX = "models/depthpro2-s_480x640.onnx"
        const val TFLITE = "models/depthpro2-s_480x640.tflite"
        const val REF_IN = "models/ref_input.bin"
        const val REF_OUT = "models/ref_output.bin"
        const val TIMED_RUNS = 5
    }

    interface Runner : AutoCloseable { fun run(chw: FloatArray): FloatArray }

    data class Result(
        val name: String, val ok: Boolean, val loadMs: Long = 0, val firstMs: Long = 0,
        val avgMs: Double = 0.0, val minMs: Long = 0, val meanRelErr: Double = 0.0,
        val centerM: Double? = null, val error: String? = null, val depth: FloatArray? = null,
    )

    private val env by lazy { OrtEnvironment.getEnvironment(OrtLoggingLevel.ORT_LOGGING_LEVEL_WARNING, "probe") }
    private val nativeDir = ctx.applicationInfo.nativeLibraryDir

    fun asset(name: String): File? {
        val out = File(ctx.filesDir, name)
        return try {
            val len = ctx.assets.openFd(name).use { it.length }
            if (!out.exists() || out.length() != len) {
                out.parentFile?.mkdirs()
                ctx.assets.open(name).use { i -> out.outputStream().use { o -> i.copyTo(o, 1 shl 20) } }
            }
            out
        } catch (_: Throwable) { null }
    }

    private fun readFloats(f: File): FloatArray {
        val bb = ByteBuffer.wrap(f.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
        return FloatArray(bb.remaining() / 4).also { bb.asFloatBuffer().get(it) }
    }

    // ---------------- backends ----------------

    private fun ortRunner(opts: OrtSession.SessionOptions, model: File): Runner {
        val session = env.createSession(model.absolutePath, opts)
        val shape = longArrayOf(1, 3, H.toLong(), W.toLong())
        return object : Runner {
            override fun run(chw: FloatArray): FloatArray =
                OnnxTensor.createTensor(env, FloatBuffer.wrap(chw), shape).use { t ->
                    session.run(mapOf("frame" to t)).use { r ->
                        val fb = (r[0] as OnnxTensor).floatBuffer
                        FloatArray(fb.remaining()).also { fb.get(it) }
                    }
                }
            override fun close() { session.close(); opts.close() }
        }
    }

    private fun qnnOpts(backendLib: String, strict: Boolean, gpu: Boolean): OrtSession.SessionOptions {
        val o = OrtSession.SessionOptions()
        val qnn = hashMapOf("backend_path" to "$nativeDir/$backendLib")
        if (!gpu) {
            qnn["htp_performance_mode"] = "burst"
            qnn["enable_htp_fp16_precision"] = "1"
            qnn["htp_graph_finalization_optimization_mode"] = "3"
        }
        o.addQnn(qnn)
        if (strict) o.addConfigEntry("session.disable_cpu_ep_fallback", "1")
        return o
    }

    private fun tfliteRunner(model: File, gpu: Boolean): Runner {
        val opts = Interpreter.Options()
        var delegate: GpuDelegate? = null
        if (gpu) {
            delegate = GpuDelegate(GpuDelegate.Options().setPrecisionLossAllowed(true)
                .setInferencePreference(GpuDelegate.Options.INFERENCE_PREFERENCE_SUSTAINED_SPEED))
            opts.addDelegate(delegate)
        } else opts.setNumThreads(4)
        val interp = Interpreter(model, opts)
        val inShape = interp.getInputTensor(0).shape()
        val nhwc = inShape.size == 4 && inShape[3] == 3
        Report.kv("  tflite in/out", "${inShape.joinToString("x")} -> ${interp.getOutputTensor(0).shape().joinToString("x")}")
        val inBuf = ByteBuffer.allocateDirect(4 * 3 * H * W).order(ByteOrder.nativeOrder())
        val outBuf = ByteBuffer.allocateDirect(interp.getOutputTensor(0).numBytes()).order(ByteOrder.nativeOrder())
        return object : Runner {
            override fun run(chw: FloatArray): FloatArray {
                inBuf.rewind(); val fb = inBuf.asFloatBuffer()
                if (nhwc) { val hw = H * W; for (i in 0 until hw) { fb.put(chw[i]); fb.put(chw[hw + i]); fb.put(chw[2 * hw + i]) } }
                else fb.put(chw)
                outBuf.rewind(); interp.run(inBuf, outBuf); outBuf.rewind()
                val o = outBuf.asFloatBuffer(); return FloatArray(o.remaining()).also { o.get(it) }
            }
            override fun close() { interp.close(); delegate?.close() }
        }
    }

    // ---------------- main ----------------

    @Volatile private var phase = ""

    fun run(
        input: CaptureTest.DepthInput?, skip: Set<String>, onStatus: (String) -> Unit,
        onTimeout: (String) -> Unit, onDepth: (String, Bitmap, Bitmap?) -> Unit,
    ): List<Result> {
        Report.section("5. DEPTH PRO 2 (S, 480x640) ON-DEVICE BENCHMARK")
        val onnx = asset(ONNX); val tfl = asset(TFLITE)
        val refIn = asset(REF_IN)?.let(::readFloats); val refOut = asset(REF_OUT)?.let(::readFloats)
        Report.kv("ONNX model", onnx?.let { "${it.length() shr 20} MB" } ?: "MISSING")
        Report.kv("TFLite model", tfl?.let { "${it.length() shr 20} MB" } ?: "not bundled")
        Report.kv("Reference I/O", if (refIn != null && refOut != null) "present (PyTorch fp32 output)" else "MISSING")
        Report.kv("Native lib dir", nativeDir)
        Report.kv("QNN libs present", File(nativeDir).list()?.filter { it.startsWith("libQnn") }?.sorted()?.joinToString() ?: "?")
        try { Os.setenv("ADSP_LIBRARY_PATH", "$nativeDir;/vendor/lib/rfsa/adsp;/vendor/dsp/cdsp;/system/lib/rfsa/adsp;/dsp", true) } catch (_: Throwable) {}
        if (refIn == null || onnx == null) { Report.verdict("Depth test skipped: model not bundled"); return emptyList() }

        val camChw = input?.let { toChw(it.bitmap) }
        val plans = buildList<Pair<String, () -> Runner>> {
            add("ORT CPU fp32" to { ortRunner(OrtSession.SessionOptions().apply { setIntraOpNumThreads(4) }, onnx) })
            add("QNN NPU/HTP fp16 (strict, no CPU fallback)" to { ortRunner(qnnOpts("libQnnHtp.so", strict = true, gpu = false), onnx) })
            add("QNN NPU/HTP fp16 (CPU fallback allowed)" to { ortRunner(qnnOpts("libQnnHtp.so", strict = false, gpu = false), onnx) })
            add("QNN GPU" to { ortRunner(qnnOpts("libQnnGpu.so", strict = false, gpu = true), onnx) })
            add("NNAPI fp16 (deprecated API)" to { ortRunner(OrtSession.SessionOptions().apply { addNnapi(EnumSet.of(NNAPIFlags.USE_FP16)) }, onnx) })
            if (tfl != null) {
                add("LiteRT CPU (XNNPACK)" to { tfliteRunner(tfl, gpu = false) })
                add("LiteRT GPU fp16" to { tfliteRunner(tfl, gpu = true) })
            }
        }

        val results = mutableListOf<Result>()
        for ((name, make) in plans) {
            Report.line()
            Report.line("--- $name ---")
            if (name in skip) { Report.line("  SKIPPED: this backend crashed/hung the app on a previous run (long-press RUN to retry it)"); results += Result(name, false, error = "skipped (crashed/hung before)"); continue }
            if ("fallback" in name && results.any { it.ok && "strict" in it.name }) {
                Report.line("  not needed: the strict run already placed the whole graph on the NPU"); continue
            }
            Report.stage("depth:$name")
            val budget = if ("QNN" in name || "NNAPI" in name) 240L else 120L
            val r = guarded(name, budget, onStatus) { bench(name, make, refIn, refOut, camChw, input) }
            if (r.error?.startsWith("TIMEOUT") == true) onTimeout(name)
            results += r
            Report.kv("Thermal after", DeviceProbe.thermal(ctx))
            System.gc()
        }
        Report.stage("depth:done")

        Report.line()
        Report.line("  Depth summary (480x640, Depth Pro 2 S):")
        for (r in results) Report.line("    ${r.name.take(44).padEnd(44)} " + if (r.ok)
            "avg ${r.avgMs.f(0).padStart(5)} ms  min ${r.minMs.toString().padStart(5)}  load ${r.loadMs} ms  err ${(r.meanRelErr * 100).f(2)}%" + (r.centerM?.let { "  center ${it.f(2)} m" } ?: "")
            else "FAIL  ${r.error?.take(90)}")
        val good = results.filter { it.ok && it.meanRelErr < 0.05 }.minByOrNull { it.avgMs }
        if (good != null) {
            Report.verdict("Fastest correct depth backend: ${good.name} = ${good.avgMs.f(0)} ms/frame (${(1000 / good.avgMs).f(1)} fps) at 480x640")
            val bmp = good.depth?.let { colorize(it) }
            if (bmp != null && input != null) onDepth(good.name, rotate(bmp, input.sensorOrientation), rotate(input.bitmap, input.sensorOrientation))
        } else Report.verdict("No backend produced correct Depth Pro 2 output")
        results.filter { it.ok && it.meanRelErr >= 0.05 }.forEach { Report.verdict("WARNING ${it.name} ran but output is wrong (err ${(it.meanRelErr * 100).f(1)}%)") }
        return results
    }

    /** Run [body] on its own thread; give up (and say so) if it exceeds [budgetS] seconds. */
    private fun guarded(name: String, budgetS: Long, onStatus: (String) -> Unit, body: () -> Result): Result {
        var result: Result? = null
        phase = "starting"
        val th = Thread({
            result = try { body() } catch (t: Throwable) {
                Report.error(name, t); Result(name, false, error = "${t.javaClass.simpleName}: ${t.message}")
            }
        }, "bench").apply { isDaemon = true; start() }
        val t0 = System.currentTimeMillis()
        while (th.isAlive) {
            th.join(1000)
            val sec = (System.currentTimeMillis() - t0) / 1000
            onStatus("5/5 $name — $phase — ${sec}s (limit ${budgetS}s)")
            if (sec >= budgetS && th.isAlive) {
                Report.line("  !! TIMEOUT: still '$phase' after ${sec}s — abandoned; it will be skipped next run")
                return Result(name, false, error = "TIMEOUT after ${sec}s while $phase")
            }
        }
        return result ?: Result(name, false, error = "no result")
    }

    private fun bench(name: String, make: () -> Runner, refIn: FloatArray, refOut: FloatArray?, cam: FloatArray?, input: CaptureTest.DepthInput?): Result {
        return try {
            val t0 = System.nanoTime()
            phase = "loading / compiling graph"
            make().use { runner ->
                val loadMs = (System.nanoTime() - t0) / 1_000_000
                Report.kv("Load/compile", "$loadMs ms")
                phase = "first inference"
                val t1 = System.nanoTime()
                val out = runner.run(refIn)
                val firstMs = (System.nanoTime() - t1) / 1_000_000
                Report.kv("First inference", "$firstMs ms")
                val err = refOut?.let { meanRelErr(out, it) } ?: Double.NaN
                Report.kv("vs PyTorch reference", refOut?.let { "mean rel err ${(err * 100).f(3)}%, max rel err ${(maxRelErr(out, it) * 100).f(2)}%" })
                val times = LongArray(TIMED_RUNS) {
                    phase = "timed run ${it + 1}/$TIMED_RUNS"
                    val s = System.nanoTime(); runner.run(refIn); (System.nanoTime() - s) / 1_000_000
                }
                Report.kv("Timed runs (ms)", times.joinToString())
                var center: Double? = null; var depth: FloatArray? = null
                if (cam != null && input != null) {
                    phase = "depth on camera photo"
                    depth = runner.run(cam)
                    center = centerMeters(depth, input.fPx)
                    Report.kv("Camera photo: center depth", "${center.f(2)} m" + (input.focusM?.let { " (AF focus distance says ~${it.f(2)} m)" } ?: ""))
                    Report.kv("Camera photo: depth range", rangeMeters(depth, input.fPx))
                }
                Result(name, true, loadMs, firstMs, times.average(), times.min(), err, center, depth = depth)
            }
        } catch (t: Throwable) {
            Report.error(name, t)
            Result(name, false, error = "${t.javaClass.simpleName}: ${t.message?.lines()?.firstOrNull()}")
        }
    }

    // ---------------- helpers ----------------

    private fun meanRelErr(a: FloatArray, b: FloatArray): Double {
        var num = 0.0; var den = 0.0
        for (i in b.indices) { num += abs(a[i] - b[i]); den += abs(b[i]) }
        return num / max(den, 1e-12)
    }

    private fun maxRelErr(a: FloatArray, b: FloatArray): Double {
        var m = 0f; var peak = 0f
        for (i in b.indices) { m = max(m, abs(a[i] - b[i])); peak = max(peak, abs(b[i])) }
        return (m / max(peak, 1e-12f)).toDouble()
    }

    /** meters = f_px / (W * inverse_depth), median over the central 5%. */
    private fun centerMeters(inv: FloatArray, fPx: Float): Double {
        val vals = mutableListOf<Float>()
        for (y in (H * 0.475).toInt() until (H * 0.525).toInt()) for (x in (W * 0.475).toInt() until (W * 0.525).toInt()) vals += inv[y * W + x]
        vals.sort(); val m = vals[vals.size / 2]
        return if (m > 0) fPx / (W * m).toDouble() else Double.POSITIVE_INFINITY
    }

    private fun rangeMeters(inv: FloatArray, fPx: Float): String {
        val s = inv.copyOf().also { it.sort() }
        val near = s[(s.size * 0.98).toInt()]; val far = s[(s.size * 0.02).toInt()]
        fun m(v: Float) = if (v > 0) (fPx / (W * v)).toDouble().f(2) else "inf"
        return "nearest(2%) ${m(near)} m .. farthest(98%) ${m(far)} m"
    }

    private fun toChw(src: Bitmap): FloatArray {
        // Cover-crop to W x H (landscape sensor orientation, as the model was exported).
        val bmp = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888)
        val s = max(W.toFloat() / src.width, H.toFloat() / src.height)
        val dw = src.width * s; val dh = src.height * s
        Canvas(bmp).drawBitmap(src, null, RectF((W - dw) / 2, (H - dh) / 2, (W + dw) / 2, (H + dh) / 2), Paint(Paint.FILTER_BITMAP_FLAG))
        val px = IntArray(W * H).also { bmp.getPixels(it, 0, W, 0, 0, W, H) }
        val hw = W * H
        return FloatArray(3 * hw).also { o ->
            for (i in 0 until hw) {
                val c = px[i]
                o[i] = ((c shr 16) and 255) / 255f; o[hw + i] = ((c shr 8) and 255) / 255f; o[2 * hw + i] = (c and 255) / 255f
            }
        }
    }

    private fun colorize(inv: FloatArray): Bitmap {
        val s = inv.copyOf().also { it.sort() }
        val lo = s[(s.size * 0.02).toInt()]; val hi = s[(s.size * 0.98).toInt()]
        val px = IntArray(inv.size) { i -> turbo(((inv[i] - lo) / max(hi - lo, 1e-9f)).coerceIn(0f, 1f)) }
        return Bitmap.createBitmap(px, W, H, Bitmap.Config.ARGB_8888)
    }

    /** Google Turbo colormap (polynomial approximation); near = red, far = blue. */
    private fun turbo(x: Float): Int {
        val r = 0.13572138f + x * (4.6153926f + x * (-42.66032258f + x * (132.13108234f + x * (-152.94239396f + x * 59.28637943f))))
        val g = 0.09140261f + x * (2.19418839f + x * (4.84296658f + x * (-14.18503333f + x * (4.27729857f + x * 2.82956604f))))
        val b = 0.1066733f + x * (12.64194608f + x * (-60.58204836f + x * (110.36276771f + x * (-89.90310912f + x * 27.34824973f))))
        fun c(v: Float) = (min(max(v, 0f), 1f) * 255).toInt()
        return (0xff shl 24) or (c(r) shl 16) or (c(g) shl 8) or c(b)
    }

    private fun rotate(b: Bitmap, deg: Int): Bitmap =
        if (deg % 360 == 0) b else Bitmap.createBitmap(b, 0, 0, b.width, b.height, Matrix().apply { postRotate(deg.toFloat()) }, true)
}

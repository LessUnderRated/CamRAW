package com.cameratesy.probe

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.hardware.camera2.*
import android.hardware.camera2.CameraCharacteristics.*
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.provider.MediaStore
import android.util.Size
import android.view.Surface
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import kotlin.math.abs

class CaptureTest(private val ctx: Context, private val mgr: CameraManager) {

    private val thread = HandlerThread("cam").apply { start() }
    private val handler = Handler(thread.looper)
    private val executor = Executor { handler.post(it) }

    fun close() { thread.quitSafely() }

    data class RawOutcome(val ok: Boolean, val format: String, val size: Size?, val note: String)

    /** Try a real RAW capture on every target; returns results keyed by label. */
    fun runRaw(targets: List<CamTarget>): Map<String, RawOutcome> {
        Report.section("3. RAW CAPTURE TEST (real frames, third-party access)")
        Report.line("  DNGs are saved to Pictures/CameraTesy so you can inspect them / send them for prototyping.")
        val out = linkedMapOf<String, RawOutcome>()
        for (t in targets) {
            val rawFormats = listOf(ImageFormat.RAW_SENSOR, ImageFormat.RAW10, ImageFormat.RAW12)
                .filter { t.rawSizes(it).isNotEmpty() }
            Report.line()
            Report.line("--- ${t.label} [${t.facing}, ${t.focalMm.f(2)}mm, ~${t.equiv35.f(0)}mm eq${if (t.hidden) ", hidden" else ""}] ---")
            if (rawFormats.isEmpty()) {
                Report.line("  no RAW output sizes advertised -> skipped")
                out[t.label] = RawOutcome(false, "-", null, "not advertised"); continue
            }
            var result: RawOutcome? = null
            for (fmt in rawFormats) {
                result = try { captureRaw(t, fmt) } catch (e: Throwable) {
                    Report.error("${CameraProbe.FORMATS[fmt]} capture", e)
                    RawOutcome(false, CameraProbe.FORMATS[fmt]!!, null, "${e.javaClass.simpleName}: ${e.message}")
                }
                if (result.ok) break
            }
            out[t.label] = result!!
        }
        Report.line()
        Report.line("  RAW summary:")
        for ((k, v) in out) Report.line("    ${k.padEnd(26)} ${if (v.ok) "OK  " else "FAIL"} ${v.format} ${v.size ?: ""} ${v.note}")
        return out
    }

    @SuppressLint("MissingPermission")
    private fun open(id: String): CameraDevice {
        val latch = CountDownLatch(1)
        var dev: CameraDevice? = null; var err: String? = null
        mgr.openCamera(id, executor, object : CameraDevice.StateCallback() {
            override fun onOpened(c: CameraDevice) { dev = c; latch.countDown() }
            override fun onDisconnected(c: CameraDevice) { err = "disconnected"; c.close(); latch.countDown() }
            override fun onError(c: CameraDevice, e: Int) { err = "onError($e)"; c.close(); latch.countDown() }
        })
        if (!latch.await(6, TimeUnit.SECONDS)) throw RuntimeException("open($id) timed out")
        return dev ?: throw RuntimeException("open($id) failed: $err")
    }

    private fun session(dev: CameraDevice, outputs: List<OutputConfiguration>): CameraCaptureSession {
        val latch = CountDownLatch(1)
        var s: CameraCaptureSession? = null; var failed = false
        val cfg = SessionConfiguration(SessionConfiguration.SESSION_REGULAR, outputs, executor,
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(cs: CameraCaptureSession) { s = cs; latch.countDown() }
                override fun onConfigureFailed(cs: CameraCaptureSession) { failed = true; latch.countDown() }
            })
        try {
            Report.kv("Session config supported?", dev.isSessionConfigurationSupported(cfg))
        } catch (t: Throwable) { Report.kv("Session config supported?", "query failed: ${t.message}") }
        dev.createCaptureSession(cfg)
        if (!latch.await(6, TimeUnit.SECONDS)) throw RuntimeException("session configure timed out")
        if (failed) throw RuntimeException("onConfigureFailed (HAL refused this stream combination)")
        return s!!
    }

    private fun pickYuv(c: CameraCharacteristics): Size {
        val sizes = c.get(SCALER_STREAM_CONFIGURATION_MAP)!!.getOutputSizes(ImageFormat.YUV_420_888)
        return sizes.minByOrNull { abs(it.width * it.height - 640 * 480) + if (it.width * 3 == it.height * 4) 0 else 100000 }!!
    }

    private class Shot(val image: Image?, val result: TotalCaptureResult?, val err: String?)

    /**
     * Opens [t], runs a small YUV preview so AE/AF/AWB converge, then fires one still to [mainFormat].
     * Returns the image (caller closes) and capture result.
     */
    private fun shoot(
        t: CamTarget, mainFormat: Int, mainSize: Size, block: (Image, TotalCaptureResult) -> Unit,
    ) {
        val yuvSize = pickYuv(t.chars)
        val mainReader = ImageReader.newInstance(mainSize.width, mainSize.height, mainFormat, 2)
        val yuvReader = ImageReader.newInstance(yuvSize.width, yuvSize.height, ImageFormat.YUV_420_888, 4)
        yuvReader.setOnImageAvailableListener({ r -> r.acquireLatestImage()?.close() }, handler)
        var dev: CameraDevice? = null; var cs: CameraCaptureSession? = null
        try {
            val t0 = System.nanoTime()
            dev = open(t.openId)
            Report.kv("Open time", "${(System.nanoTime() - t0) / 1_000_000} ms")
            val outs = listOf(mainReader.surface, yuvReader.surface).map { s ->
                OutputConfiguration(s).also { oc -> t.physicalId?.let { oc.setPhysicalCameraId(it) } }
            }
            cs = session(dev, outs)

            var frames = 0
            val preview = dev.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(yuvReader.surface)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
            }.build()
            cs.setRepeatingRequest(preview, object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, res: TotalCaptureResult) { frames++ }
            }, handler)
            val warm = System.nanoTime()
            Thread.sleep(1500)
            val fps = frames / ((System.nanoTime() - warm) / 1e9)
            Report.kv("Preview fps (YUV ${yuvSize})", fps.f(1))

            val latch = CountDownLatch(2)
            var img: Image? = null; var res: TotalCaptureResult? = null; var fail: String? = null
            mainReader.setOnImageAvailableListener({ r -> if (img == null) { img = r.acquireNextImage(); latch.countDown() } }, handler)
            val still = dev.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                addTarget(mainReader.surface)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                if (mainFormat == ImageFormat.JPEG) set(CaptureRequest.JPEG_QUALITY, 95.toByte())
            }.build()
            val ts = System.nanoTime()
            cs.capture(still, object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, result: TotalCaptureResult) { res = result; latch.countDown() }
                override fun onCaptureFailed(s: CameraCaptureSession, r: CaptureRequest, f: CaptureFailure) {
                    fail = "onCaptureFailed(reason=${f.reason}, physical=${f.physicalCameraId})"; latch.countDown(); latch.countDown()
                }
            }, handler)
            if (!latch.await(8, TimeUnit.SECONDS)) throw RuntimeException("still capture timed out (image=${img != null}, result=${res != null})")
            fail?.let { throw RuntimeException(it) }
            Report.kv("Shutter -> frame", "${(System.nanoTime() - ts) / 1_000_000} ms")
            val r = res!!
            val physRes = t.physicalId?.let { r.physicalCameraTotalResults[it] } ?: r
            Report.kv("Exposure / ISO", "${((physRes.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L) / 1e6).f(2)} ms / ${physRes.get(CaptureResult.SENSOR_SENSITIVITY)}")
            val fd = physRes.get(CaptureResult.LENS_FOCUS_DISTANCE)
            Report.kv("Focus distance", fd?.let { if (it > 0) "${it.f(2)} dpt ~ ${(1f / it).f(2)} m" else "infinity" })
            Report.kv("Lens focal / aperture", "${physRes.get(CaptureResult.LENS_FOCAL_LENGTH)} mm / f/${physRes.get(CaptureResult.LENS_APERTURE)}")
            Report.kv("Active physical camera", r.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID) ?: "n/a")
            img!!.use { block(it, r) }
        } finally {
            try { cs?.stopRepeating() } catch (_: Throwable) {}
            cs?.close(); dev?.close(); mainReader.close(); yuvReader.close()
            Thread.sleep(300)
        }
    }

    private fun captureRaw(t: CamTarget, fmt: Int): RawOutcome {
        val name = CameraProbe.FORMATS[fmt]!!
        val size = t.rawSizes(fmt).maxByOrNull { it.width.toLong() * it.height }!!
        Report.line("  trying $name $size")
        var outcome = RawOutcome(false, name, size, "")
        shoot(t, fmt, size) { img, result ->
            val stats = rawStats(img, fmt, t.chars)
            Report.kv("RAW frame", "${img.width}x${img.height}, rowStride=${img.planes[0].rowStride}, $stats")
            var dng = "not saved"
            if (fmt == ImageFormat.RAW_SENSOR) dng = try { saveDng(t, img, result) } catch (e: Throwable) { "DNG failed: ${e.message}" }
            Report.kv("DNG", dng)
            outcome = RawOutcome(true, name, size, stats)
        }
        Report.verdict("RAW OK on ${t.label} (~${t.equiv35.f(0)}mm eq): $name $size")
        return outcome
    }

    private fun rawStats(img: Image, fmt: Int, c: CameraCharacteristics): String {
        if (fmt != ImageFormat.RAW_SENSOR) return "(packed format, stats skipped)"
        val buf = img.planes[0].buffer.order(ByteOrder.nativeOrder()).asShortBuffer()
        val stride = img.planes[0].rowStride / 2
        val white = c.get(SENSOR_INFO_WHITE_LEVEL) ?: 1023
        var sum = 0.0; var n = 0; var max = 0; var clipped = 0
        var y = 0
        while (y < img.height) {
            var x = 0
            while (x < img.width) {
                val v = buf.get(y * stride + x).toInt() and 0xffff
                sum += v; n++; if (v > max) max = v; if (v >= white * 0.98) clipped++
                x += 16
            }
            y += 16
        }
        return "mean=${(sum / n).f(0)}, max=$max/$white, clipped=${(100.0 * clipped / n).f(2)}%"
    }

    private fun saveDng(t: CamTarget, img: Image, result: TotalCaptureResult): String {
        val res: CaptureResult = t.physicalId?.let { result.physicalCameraTotalResults[it] } ?: result
        val name = "probe_${t.label.replace(Regex("[^A-Za-z0-9]+"), "_")}_${System.currentTimeMillis()}.dng"
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, "image/x-adobe-dng")
            put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/CameraTesy")
        }
        val uri = ctx.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw RuntimeException("MediaStore insert failed")
        DngCreator(t.chars, res).use { dng ->
            dng.setOrientation(android.media.ExifInterface.ORIENTATION_NORMAL)
            ctx.contentResolver.openOutputStream(uri)!!.use { dng.writeImage(it, img) }
        }
        return "Pictures/CameraTesy/$name"
    }

    data class DepthInput(val bitmap: Bitmap, val fPx: Float, val fNote: String, val sensorOrientation: Int, val focusM: Float?)

    /** One JPEG from the main back camera (logical, default zoom) to feed the depth model. */
    fun captureDepthInput(targets: List<CamTarget>, modelW: Int): DepthInput? {
        Report.section("4. DEPTH INPUT PHOTO (main back camera JPEG)")
        val t = targets.firstOrNull { it.facing == "BACK" && it.physicalId == null && !it.hidden } ?: run {
            Report.line("  no back camera"); return null
        }
        val jpegs = t.chars.get(SCALER_STREAM_CONFIGURATION_MAP)!!.getOutputSizes(ImageFormat.JPEG)
        val size = jpegs.filter { it.width * 3 == it.height * 4 }.minByOrNull { abs(it.width - 2048) } ?: jpegs.maxBy { it.width }
        Report.line("  ${t.label}, JPEG $size")
        var out: DepthInput? = null
        try {
            shoot(t, ImageFormat.JPEG, size) { img, res ->
                val b = img.planes[0].buffer; val bytes = ByteArray(b.remaining()).also { b.get(it) }
                val opts = BitmapFactory.Options().apply { inSampleSize = maxOf(1, size.width / 1600) }
                val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
                val focal = res.get(CaptureResult.LENS_FOCAL_LENGTH) ?: t.focalMm
                // Find the physical camera actually used so intrinsics match the lens that shot it.
                val activeId = res.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID)
                val chars = activeId?.let { id -> try { mgr.getCameraCharacteristics(id) } catch (_: Throwable) { null } } ?: t.chars
                val (fpx, note) = CameraProbe.focalPx(chars, focal, modelW)
                val fd = res.get(CaptureResult.LENS_FOCUS_DISTANCE)
                Report.kv("Decoded", "${bmp.width}x${bmp.height}")
                Report.kv("f_px @ ${modelW}px wide", "${fpx.f(1)} ($note)")
                out = DepthInput(bmp, fpx, note, t.chars.get(SENSOR_ORIENTATION) ?: 90, fd?.takeIf { it > 0 }?.let { 1f / it })
            }
        } catch (e: Throwable) { Report.error("depth input capture", e) }
        return out
    }
}

package com.cameratesy.probe

import android.graphics.ImageFormat
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraCharacteristics.*
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.util.Size
import kotlin.math.hypot

/** Something we can try to open: a camera ID, optionally routed to one physical sensor. */
data class CamTarget(
    val openId: String,
    val physicalId: String?,
    val chars: CameraCharacteristics,
    val hidden: Boolean,
) {
    val label: String get() = if (physicalId == null) "cam $openId" else "cam $openId -> physical $physicalId"
    val facing: String get() = facingName(chars.get(LENS_FACING))
    val focalMm: Float get() = chars.get(LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: 0f
    val equiv35: Float get() = CameraProbe.equiv35(chars)
    val hasRawCap: Boolean get() =
        chars.get(REQUEST_AVAILABLE_CAPABILITIES)?.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW) == true
    fun rawSizes(format: Int): List<Size> =
        chars.get(SCALER_STREAM_CONFIGURATION_MAP)?.getOutputSizes(format)?.toList().orEmpty()
}

fun facingName(f: Int?) = when (f) {
    CameraMetadata.LENS_FACING_BACK -> "BACK"
    CameraMetadata.LENS_FACING_FRONT -> "FRONT"
    CameraMetadata.LENS_FACING_EXTERNAL -> "EXTERNAL"
    else -> "?"
}

object CameraProbe {

    val FORMATS = linkedMapOf(
        ImageFormat.RAW_SENSOR to "RAW_SENSOR", ImageFormat.RAW10 to "RAW10", ImageFormat.RAW12 to "RAW12",
        ImageFormat.RAW_PRIVATE to "RAW_PRIVATE", ImageFormat.DEPTH16 to "DEPTH16",
        ImageFormat.DEPTH_POINT_CLOUD to "DEPTH_POINT_CLOUD", ImageFormat.DEPTH_JPEG to "DEPTH_JPEG",
        ImageFormat.JPEG to "JPEG", ImageFormat.JPEG_R to "JPEG_R (Ultra HDR)", ImageFormat.HEIC to "HEIC",
        ImageFormat.YUV_420_888 to "YUV_420_888", ImageFormat.PRIVATE to "PRIVATE",
    )

    private val CAPS = mapOf(
        0 to "BACKWARD_COMPAT", 1 to "MANUAL_SENSOR", 2 to "MANUAL_POST_PROC", 3 to "RAW",
        4 to "PRIVATE_REPROC", 5 to "READ_SENSOR_SETTINGS", 6 to "BURST", 7 to "YUV_REPROC",
        8 to "DEPTH_OUTPUT", 9 to "HIGH_SPEED_VIDEO", 10 to "MOTION_TRACKING", 11 to "LOGICAL_MULTI_CAMERA",
        12 to "MONOCHROME", 13 to "SECURE_IMAGE_DATA", 14 to "SYSTEM_CAMERA", 15 to "OFFLINE_PROC",
        16 to "ULTRA_HIGH_RES_SENSOR", 17 to "REMOSAIC_REPROC", 18 to "DYNAMIC_RANGE_TEN_BIT",
        19 to "STREAM_USE_CASE", 20 to "COLOR_SPACE_PROFILES",
    )

    private val HW_LEVEL = mapOf(0 to "LIMITED", 1 to "FULL", 2 to "LEGACY", 3 to "LEVEL_3", 4 to "EXTERNAL")

    fun equiv35(c: CameraCharacteristics): Float {
        val f = c.get(LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: return 0f
        val s = c.get(SENSOR_INFO_PHYSICAL_SIZE) ?: return 0f
        val diag = hypot(s.width, s.height)
        return if (diag > 0) f * 43.27f / diag else 0f
    }

    /** Enumerate every camera (listed, hidden, physical) and log what each exposes. */
    fun run(mgr: CameraManager): List<CamTarget> {
        Report.section("2. CAMERA INVENTORY (Camera2)")
        val listed = mgr.cameraIdList.toList()
        Report.kv("Listed camera IDs", listed.joinToString())
        val concurrent = try { mgr.concurrentCameraIds.joinToString { it.toString() } } catch (_: Throwable) { "?" }
        Report.kv("Concurrent combos", concurrent.ifEmpty { "none" })

        // Samsung (like other OEMs) can hide cameras from the list but still allow opening by ID.
        val hidden = (0..99).map { it.toString() }.filter { it !in listed }.filter {
            try { mgr.getCameraCharacteristics(it); true } catch (_: Throwable) { false }
        }
        Report.kv("Hidden-but-queryable IDs", hidden.ifEmpty { listOf("none") }.joinToString())

        val targets = mutableListOf<CamTarget>()
        val seenPhysical = mutableSetOf<String>()
        val physicalOfListed = listed.flatMap { id ->
            try { mgr.getCameraCharacteristics(id).physicalCameraIds } catch (_: Throwable) { emptySet() }
        }.toSet()
        for (id in listed + hidden) {
            // Hidden IDs that are just physical lenses of a listed logical camera can't be opened
            // directly on Samsung (CAMERA_DISCONNECTED); they're reached via the logical camera.
            if (id in hidden && id in physicalOfListed) continue
            val c = try { mgr.getCameraCharacteristics(id) } catch (t: Throwable) { Report.error("chars $id", t); continue }
            dump(id, c, hidden = id in hidden)
            targets += CamTarget(id, null, c, id in hidden)
            for (pid in c.physicalCameraIds) {
                val pc = try { mgr.getCameraCharacteristics(pid) } catch (t: Throwable) { Report.error("physical $pid", t); continue }
                if (seenPhysical.add(pid)) dump(pid, pc, hidden = pid !in listed, physicalOf = id)
                targets += CamTarget(id, pid, pc, id in hidden)
            }
        }

        val backRaw = targets.filter { it.facing == "BACK" && it.hasRawCap }
        Report.line()
        Report.verdict("Cameras advertising RAW capability: " +
            targets.filter { it.hasRawCap }.joinToString { "${it.label} (${it.equiv35.f(0)}mm eq)" }.ifEmpty { "NONE" })
        if (backRaw.isEmpty()) Report.verdict("WARNING: no back camera advertises RAW to third-party apps")
        return targets
    }

    private fun dump(id: String, c: CameraCharacteristics, hidden: Boolean, physicalOf: String? = null) {
        val tag = buildString {
            append("CAMERA $id")
            if (physicalOf != null) append(" (physical sub-camera of $physicalOf)")
            if (hidden) append(" [HIDDEN from list]")
        }
        Report.line(); Report.line("--- $tag ---")
        Report.kv("Facing", facingName(c.get(LENS_FACING)))
        Report.kv("HW level", HW_LEVEL[c.get(INFO_SUPPORTED_HARDWARE_LEVEL)])
        Report.kv("Capabilities", c.get(REQUEST_AVAILABLE_CAPABILITIES)?.joinToString { CAPS[it] ?: "$it" })
        if (c.physicalCameraIds.isNotEmpty()) Report.kv("Physical IDs", c.physicalCameraIds.joinToString())
        val focals = c.get(LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
        val apertures = c.get(LENS_INFO_AVAILABLE_APERTURES)
        val phys = c.get(SENSOR_INFO_PHYSICAL_SIZE)
        val pix = c.get(SENSOR_INFO_PIXEL_ARRAY_SIZE)
        val active = c.get(SENSOR_INFO_ACTIVE_ARRAY_SIZE)
        Report.kv("Focal length(s) mm", focals?.joinToString { it.f(2) })
        Report.kv("35mm equivalent", "${equiv35(c).f(1)} mm")
        Report.kv("Aperture(s)", apertures?.joinToString { "f/" + it.f(2) })
        Report.kv("Sensor size mm", phys?.let { "${it.width.f(2)} x ${it.height.f(2)} (diag ${hypot(it.width, it.height).f(2)})" })
        if (phys != null && pix != null) {
            val pitch = phys.width / pix.width * 1000f
            Report.kv("Pixel array / pitch", "${pix.width}x${pix.height} (${(pix.width * pix.height / 1e6).f(1)} MP), ${pitch.f(2)} um")
        }
        Report.kv("Active array", active?.let { "${it.width()}x${it.height()}" })
        c.get(SENSOR_INFO_PIXEL_ARRAY_SIZE_MAXIMUM_RESOLUTION)?.let { Report.kv("Max-res pixel array", "${it.width}x${it.height} (${(it.width * it.height / 1e6).f(0)} MP)") }
        Report.kv("Sensor orientation", c.get(SENSOR_ORIENTATION))
        Report.kv("CFA", when (c.get(SENSOR_INFO_COLOR_FILTER_ARRANGEMENT)) {
            0 -> "RGGB"; 1 -> "GRBG"; 2 -> "GBRG"; 3 -> "BGGR"; 4 -> "RGB"; 5 -> "MONO"; 6 -> "NIR"; else -> "?" })
        Report.kv("White level / black", "${c.get(SENSOR_INFO_WHITE_LEVEL)} / ${c.get(SENSOR_BLACK_LEVEL_PATTERN)}")
        Report.kv("ISO range", c.get(SENSOR_INFO_SENSITIVITY_RANGE))
        Report.kv("Exposure range (ms)", c.get(SENSOR_INFO_EXPOSURE_TIME_RANGE)?.let { "${(it.lower / 1e6).f(3)} .. ${(it.upper / 1e6).f(0)}" })
        val minFocus = c.get(LENS_INFO_MINIMUM_FOCUS_DISTANCE)
        Report.kv("Min focus distance", minFocus?.let { if (it > 0) "${it.f(2)} dpt = ${(100f / it).f(1)} cm" else "fixed focus" })
        Report.kv("Hyperfocal", c.get(LENS_INFO_HYPERFOCAL_DISTANCE)?.let { "${it.f(3)} dpt" })
        Report.kv("Focus calibration", when (c.get(LENS_INFO_FOCUS_DISTANCE_CALIBRATION)) {
            0 -> "UNCALIBRATED (focus distance not metric)"; 1 -> "APPROXIMATE"; 2 -> "CALIBRATED"; else -> "?" })
        Report.kv("OIS modes", c.get(LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)?.joinToString())
        Report.kv("Intrinsics fx,fy,cx,cy,s", c.get(LENS_INTRINSIC_CALIBRATION)?.joinToString { it.f(1) })
        Report.kv("Distortion", c.get(LENS_DISTORTION)?.joinToString { it.f(4) })
        Report.kv("Pose ref / translation", "${c.get(LENS_POSE_REFERENCE)} / ${c.get(LENS_POSE_TRANSLATION)?.joinToString { it.f(4) }}")
        Report.kv("Zoom ratio range", c.get(CONTROL_ZOOM_RATIO_RANGE))

        val map = c.get(SCALER_STREAM_CONFIGURATION_MAP)
        val maxMap = c.get(SCALER_STREAM_CONFIGURATION_MAP_MAXIMUM_RESOLUTION)
        if (map == null) { Report.kv("Stream map", "none"); return }
        for ((fmt, name) in FORMATS) {
            val sizes = try { map.getOutputSizes(fmt) } catch (_: Throwable) { null }
            if (sizes.isNullOrEmpty()) continue
            val sorted = sizes.sortedByDescending { it.width.toLong() * it.height }
            val shown = if (fmt == ImageFormat.YUV_420_888 || fmt == ImageFormat.PRIVATE || fmt == ImageFormat.JPEG)
                sorted.take(3).joinToString() + if (sorted.size > 3) " (+${sorted.size - 3})" else ""
            else sorted.joinToString()
            Report.kv("  $name", shown)
        }
        if (maxMap != null) for (fmt in listOf(ImageFormat.RAW_SENSOR, ImageFormat.RAW10, ImageFormat.JPEG)) {
            val s = try { maxMap.getOutputSizes(fmt) } catch (_: Throwable) { null }
            if (!s.isNullOrEmpty()) Report.kv("  ${FORMATS[fmt]} @max-res", s.joinToString())
        }
        val samsungKeys = c.keys.map { it.name }.filter { it.contains("samsung", true) }
        Report.kv("Samsung vendor keys", if (samsungKeys.isEmpty()) "0" else "${samsungKeys.size}: " + samsungKeys.take(12).joinToString())
    }

    /** f in pixels for an image that covers the full active-array width and is [widthPx] wide. */
    fun focalPx(c: CameraCharacteristics, focalMm: Float, widthPx: Int): Pair<Float, String> {
        val active = c.get(SENSOR_INFO_ACTIVE_ARRAY_SIZE)
        val intr = c.get(LENS_INTRINSIC_CALIBRATION)
        if (intr != null && intr[0] > 0 && active != null)
            return intr[0] * widthPx / active.width() to "lens intrinsics fx=${intr[0].f(1)}"
        val phys = c.get(SENSOR_INFO_PHYSICAL_SIZE); val pix = c.get(SENSOR_INFO_PIXEL_ARRAY_SIZE)
        if (phys != null && pix != null && active != null) {
            val activeWidthMm = phys.width * active.width() / pix.width
            return focalMm / activeWidthMm * widthPx to "focal ${focalMm.f(2)}mm / active width ${activeWidthMm.f(2)}mm"
        }
        return widthPx * 0.8f to "fallback guess"
    }
}

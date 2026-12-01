package com.cameratesy.probe

import android.app.ActivityManager
import android.content.Context
import android.content.pm.PackageManager
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.GLES30
import android.os.Build
import android.os.PowerManager

object DeviceProbe {

    fun run(ctx: Context) {
        Report.section("1. DEVICE")
        Report.kv("Model", "${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE})")
        Report.kv("Android", "${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT}), patch ${Build.VERSION.SECURITY_PATCH}")
        Report.kv("One UI", getprop("ro.build.version.oneui").ifEmpty { "?" })
        Report.kv("Build", Build.DISPLAY)
        Report.kv("SoC", "${Build.SOC_MANUFACTURER} ${Build.SOC_MODEL}")
        Report.kv("Board / platform", "${Build.BOARD} / ${getprop("ro.board.platform")}")
        Report.kv("ABIs", Build.SUPPORTED_ABIS.joinToString())
        val am = ctx.getSystemService(ActivityManager::class.java)
        val mi = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        Report.kv("RAM total / avail", "${mi.totalMem shr 20} MB / ${mi.availMem shr 20} MB")
        Report.kv("App heap (large)", "${am.largeMemoryClass} MB")
        Report.kv("CPU cores", Runtime.getRuntime().availableProcessors())
        Report.kv("Thermal status", thermal(ctx))

        val soc = (Build.SOC_MODEL + " " + Build.SOC_MANUFACTURER + " " + getprop("ro.board.platform")).lowercase()
        when {
            "qti" in soc || "qualcomm" in soc || soc.contains("sm8") || "sun" in soc || "canoe" in soc ->
                Report.verdict("Chip: Qualcomm Snapdragon (${Build.SOC_MODEL}) -> QNN NPU path applies")
            "samsung" in soc || "exynos" in soc || soc.contains("s5e") ->
                Report.verdict("Chip: Samsung Exynos (${Build.SOC_MODEL}) -> QNN NPU will NOT work; NNAPI/GPU paths matter")
            else -> Report.verdict("Chip: unrecognised (${Build.SOC_MODEL})")
        }

        Report.line("  -- GPU --")
        try { gles() } catch (t: Throwable) { Report.error("EGL/GLES probe", t) }
        val pm = ctx.packageManager
        val vk = pm.systemAvailableFeatures.firstOrNull { it.name == PackageManager.FEATURE_VULKAN_HARDWARE_VERSION }
        val vkLevel = pm.systemAvailableFeatures.firstOrNull { it.name == PackageManager.FEATURE_VULKAN_HARDWARE_LEVEL }
        val vkCompute = pm.systemAvailableFeatures.firstOrNull { it.name == PackageManager.FEATURE_VULKAN_HARDWARE_COMPUTE }
        Report.kv("Vulkan version", vk?.version?.let { "${it shr 22}.${(it shr 12) and 0x3ff}.${it and 0xfff}" })
        Report.kv("Vulkan level / compute", "${vkLevel?.version} / ${vkCompute?.version}")
        Report.kv("Vulkan dEQP level", pm.systemAvailableFeatures.firstOrNull { it.name == PackageManager.FEATURE_VULKAN_DEQP_LEVEL }?.version)
    }

    private fun gles() {
        val dpy = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val ver = IntArray(2)
        EGL14.eglInitialize(dpy, ver, 0, ver, 1)
        val attribs = intArrayOf(
            EGL14.EGL_RENDERABLE_TYPE, 0x40 /* EGL_OPENGL_ES3_BIT */,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT, EGL14.EGL_NONE
        )
        val cfgs = arrayOfNulls<EGLConfig>(1); val n = IntArray(1)
        EGL14.eglChooseConfig(dpy, attribs, 0, cfgs, 0, 1, n, 0)
        val ctx = EGL14.eglCreateContext(dpy, cfgs[0], EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0)
        val surf = EGL14.eglCreatePbufferSurface(dpy, cfgs[0],
            intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0)
        EGL14.eglMakeCurrent(dpy, surf, surf, ctx)
        Report.kv("GL renderer", GLES30.glGetString(GLES30.GL_RENDERER))
        Report.kv("GL vendor", GLES30.glGetString(GLES30.GL_VENDOR))
        Report.kv("GL version", GLES30.glGetString(GLES30.GL_VERSION))
        val ext = GLES30.glGetString(GLES30.GL_EXTENSIONS) ?: ""
        Report.kv("float color buffers", "EXT_color_buffer_float=${"EXT_color_buffer_float" in ext}, half=${"EXT_color_buffer_half_float" in ext}")
        val maxTex = IntArray(1); GLES30.glGetIntegerv(GLES30.GL_MAX_TEXTURE_SIZE, maxTex, 0)
        Report.kv("GL max texture", maxTex[0])
        EGL14.eglMakeCurrent(dpy, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
        EGL14.eglDestroySurface(dpy, surf); EGL14.eglDestroyContext(dpy, ctx); EGL14.eglTerminate(dpy)
    }

    fun thermal(ctx: Context): String {
        val pm = ctx.getSystemService(PowerManager::class.java)
        val s = pm.currentThermalStatus
        val name = listOf("NONE", "LIGHT", "MODERATE", "SEVERE", "CRITICAL", "EMERGENCY", "SHUTDOWN").getOrElse(s) { "$s" }
        val headroom = try { pm.getThermalHeadroom(10).f(2) } catch (_: Throwable) { "?" }
        return "$name (headroom in 10s: $headroom)"
    }

    fun getprop(key: String): String = try {
        val p = ProcessBuilder("getprop", key).redirectErrorStream(true).start()
        p.inputStream.bufferedReader().readText().trim().also { p.waitFor() }
    } catch (_: Throwable) { "" }
}

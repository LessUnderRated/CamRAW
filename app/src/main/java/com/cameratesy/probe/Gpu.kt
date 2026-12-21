package com.cameratesy.probe

import android.content.Context
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES30.*
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.Executors

/**
 * THE GPU's photo thread: one offscreen OpenGL ES 3 context for everything between the shutter and the finished picture -
 * burst merge ([GpuMerge], [GpuAlign]), RAW develop and re-exposure ([GpuDevelop]), phone look ([GpuLook]). It stays alive
 * between shots, so a photo merged here is developed here without leaving the GPU's memory, shaders are compiled once per
 * app start instead of once per shot, and a re-exposure in the editor finds the shot's prepared data still in place.
 * The viewfinder and the editor's lens renderer keep their own contexts and threads.
 */
object Gpu {
    @Volatile private var assets: android.content.res.AssetManager? = null
    @Volatile private var thread: Thread? = null
    private val exec = Executors.newSingleThreadExecutor { r -> Thread(r, "gpu-photo").also { thread = it } }
    /** The running context (GPU thread only); null until first use and after [reset]. */
    private var cur: Ctx? = null

    fun init(c: Context) { assets = c.applicationContext.assets }

    /** The context, created on first use. GPU thread only. Throws when this device has no usable one. */
    fun ctx(): Ctx {
        check(here()) { "GPU work off its thread" }
        cur?.let { if (it.current()) return it; it.close(); cur = null }        // lost (a GPU reset): start over
        return Ctx { n -> (assets ?: error("Gpu.init not called")).open("shaders/$n").bufferedReader().use { it.readText() } }.also { cur = it }
    }

    /** On the GPU thread? */
    fun here() = Thread.currentThread() === thread

    /** Queue [job] on the GPU thread. */
    fun post(job: () -> Unit) { exec.execute { try { job() } catch (t: Throwable) { android.util.Log.w("CamRaw", "gpu job", t) } } }

    /** Queue [job] on the GPU thread; the future gives its result or failure. */
    fun <T> submit(job: (Ctx) -> T): java.util.concurrent.Future<T> = exec.submit(java.util.concurrent.Callable { job(ctx()) })

    /** Run [job] on the GPU thread and wait for it. */
    fun <T> run(job: (Ctx) -> T): T {
        if (here()) return job(ctx())
        try { return submit(job).get() } catch (e: java.util.concurrent.ExecutionException) { throw e.cause ?: e }
    }

    /** Give up the context after an error; the next use makes a new one. What still lived in it is gone ([Ctx.alive]). */
    fun reset() {
        if (here()) { cur?.close(); cur = null } else post { cur?.close(); cur = null }
    }

    /** One texture of a context. */
    class Tex(val id: Int, val w: Int, val h: Int)

    class Ctx(private val src: (String) -> String) {
        private var dpy: EGLDisplay = EGL14.EGL_NO_DISPLAY
        private var ctx: EGLContext = EGL14.EGL_NO_CONTEXT
        private var surf: EGLSurface = EGL14.EGL_NO_SURFACE
        @Volatile var alive = true; private set
        var renderer = "?"; private set
        private val progs = HashMap<String, Int>()
        private var fbo = 0

        init {
            try {
                dpy = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
                val ver = IntArray(2)
                check(EGL14.eglInitialize(dpy, ver, 0, ver, 1)) { "eglInitialize failed" }
                val cfgs = arrayOfNulls<EGLConfig>(1); val n = IntArray(1)
                EGL14.eglChooseConfig(dpy, intArrayOf(EGL14.EGL_RENDERABLE_TYPE, 0x40 /* EGL_OPENGL_ES3_BIT */, EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT, EGL14.EGL_NONE), 0, cfgs, 0, 1, n, 0)
                check(n[0] > 0) { "no ES3 config" }
                ctx = EGL14.eglCreateContext(dpy, cfgs[0], EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0)
                check(ctx != EGL14.EGL_NO_CONTEXT) { "no ES3 context" }
                surf = EGL14.eglCreatePbufferSurface(dpy, cfgs[0], intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0)
                check(EGL14.eglMakeCurrent(dpy, surf, surf, ctx)) { "eglMakeCurrent failed" }
                renderer = glGetString(GL_RENDERER) ?: "?"
                check((glGetString(GL_EXTENSIONS) ?: "").contains("GL_EXT_color_buffer_float")) { "no float render targets (GL_EXT_color_buffer_float)" }
                fbo = IntArray(1).also { glGenFramebuffers(1, it, 0) }[0]
                err("setup")
            } catch (t: Throwable) { close(); throw t }
        }

        /** Made current for this thread again: false when the driver has lost it. */
        fun current() = alive && EGL14.eglMakeCurrent(dpy, surf, surf, ctx)

        fun err(where: String) { val e = glGetError(); check(e == GL_NO_ERROR) { "GL error 0x${Integer.toHexString(e)} at $where" } }

        /** Program [dir]/[name].frag behind that directory's common.glsl; compiled once, kept for the context's life. */
        fun program(dir: String, name: String): Int = progs.getOrPut("$dir/$name") {
            fun sh(type: Int, s: String): Int {
                val x = glCreateShader(type); glShaderSource(x, s); glCompileShader(x)
                val ok = IntArray(1); glGetShaderiv(x, GL_COMPILE_STATUS, ok, 0)
                if (ok[0] == 0) { val log = glGetShaderInfoLog(x); glDeleteShader(x); error("$dir/$name: $log") }
                return x
            }
            val v = sh(GL_VERTEX_SHADER, src("fullscreen.vert")); val f = sh(GL_FRAGMENT_SHADER, "#version 300 es\n" + src("$dir/common.glsl") + "\n" + src("$dir/$name.frag"))
            val p = glCreateProgram()
            glAttachShader(p, v); glAttachShader(p, f); glLinkProgram(p); glDeleteShader(v); glDeleteShader(f)
            val ok = IntArray(1); glGetProgramiv(p, GL_LINK_STATUS, ok, 0)
            if (ok[0] == 0) { val log = glGetProgramInfoLog(p); glDeleteProgram(p); error("$dir/$name link: $log") }
            p
        }

        fun tex(w: Int, h: Int, fmt: Int): Tex {
            val t = IntArray(1).also { glGenTextures(1, it, 0) }[0]
            glBindTexture(GL_TEXTURE_2D, t); glTexStorage2D(GL_TEXTURE_2D, 1, fmt, w, h); params(GL_TEXTURE_2D)
            err("texture ${w}x$h")
            return Tex(t, w, h)
        }

        /** A 2D array texture ([layers] of [w] x [h]). */
        fun array(w: Int, h: Int, layers: Int, fmt: Int): Tex {
            val t = IntArray(1).also { glGenTextures(1, it, 0) }[0]
            glBindTexture(GL_TEXTURE_2D_ARRAY, t); glTexStorage3D(GL_TEXTURE_2D_ARRAY, 1, fmt, w, h, layers); params(GL_TEXTURE_2D_ARRAY)
            err("texture array ${w}x${h}x$layers")
            return Tex(t, w, h)
        }

        private fun params(target: Int) {
            glTexParameteri(target, GL_TEXTURE_MIN_FILTER, GL_NEAREST); glTexParameteri(target, GL_TEXTURE_MAG_FILTER, GL_NEAREST)
            glTexParameteri(target, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE); glTexParameteri(target, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE)
        }

        fun del(vararg t: Tex?) { for (x in t) if (x != null) glDeleteTextures(1, intArrayOf(x.id), 0) }

        /**
         * [outs] on the framebuffer's colour attachments and nothing on the rest: every slot a pass can use (ES 3 has at
         * least 4), so no earlier pass's target stays attached. [layered]: the first is an array texture whose layers
         * take the first slots.
         */
        fun attach(outs: List<Tex>, layered: Int = 0) {
            glBindFramebuffer(GL_FRAMEBUFFER, fbo)
            val n = if (layered > 0) layered + outs.size - 1 else outs.size
            check(n in 1..MAX_OUT) { "$n render targets" }
            for (i in 0 until MAX_OUT) {
                if (i < layered) glFramebufferTextureLayer(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0 + i, outs[0].id, 0, i)
                else { val k = if (layered > 0) i - layered + 1 else i; glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0 + i, GL_TEXTURE_2D, if (k < outs.size) outs[k].id else 0, 0) }
            }
            glDrawBuffers(n, IntArray(n) { GL_COLOR_ATTACHMENT0 + it }, 0)
            val st = glCheckFramebufferStatus(GL_FRAMEBUFFER)
            check(st == GL_FRAMEBUFFER_COMPLETE) { "render target incomplete 0x${Integer.toHexString(st)}" }
        }

        fun bind(p: Int, unit: Int, name: String, t: Tex, target: Int = GL_TEXTURE_2D) {
            val l = glGetUniformLocation(p, name); if (l < 0) return
            glActiveTexture(GL_TEXTURE0 + unit); glBindTexture(target, t.id); glUniform1i(l, unit)
        }

        /** Pass [dir]/[name] over all of [outs] ([w] x [h] of them); [set] fills in uniforms and textures. */
        fun draw(dir: String, name: String, outs: List<Tex>, w: Int = outs[0].w, h: Int = outs[0].h, set: (Int) -> Unit) {
            val p = program(dir, name)
            attach(outs)
            // every pixel is written: a tile-based GPU need not load what was there first
            if (w == outs[0].w && h == outs[0].h) glInvalidateFramebuffer(GL_FRAMEBUFFER, outs.size, IntArray(outs.size) { GL_COLOR_ATTACHMENT0 + it }, 0)
            glViewport(0, 0, w, h); glUseProgram(p); set(p)
            glDrawArrays(GL_TRIANGLES, 0, 3)
            err("$dir/$name")
        }

        /** Float texture [t] read back as RGBA. */
        fun readRgba(t: Tex, w: Int = t.w, h: Int = t.h): FloatArray {
            attach(listOf(t)); glReadBuffer(GL_COLOR_ATTACHMENT0); glPixelStorei(GL_PACK_ALIGNMENT, 4)
            val b = ByteBuffer.allocateDirect(w * h * 16).order(ByteOrder.nativeOrder())
            glReadPixels(0, 0, w, h, GL_RGBA, GL_FLOAT, b); err("read ${w}x$h")
            return FloatArray(w * h * 4).also { b.asFloatBuffer().get(it) }
        }

        /** Half-float texture [t] into [out] (RGBA halves), straight from the driver where it hands them over. */
        fun readHalf(t: Tex, out: ByteBuffer) {
            attach(listOf(t)); glReadBuffer(GL_COLOR_ATTACHMENT0); glPixelStorei(GL_PACK_ALIGNMENT, 4)
            val fmt = IntArray(1); val typ = IntArray(1)
            glGetIntegerv(GL_IMPLEMENTATION_COLOR_READ_FORMAT, fmt, 0); glGetIntegerv(GL_IMPLEMENTATION_COLOR_READ_TYPE, typ, 0)
            val direct = fmt[0] == GL_RGBA && typ[0] == GL_HALF_FLOAT
            val strip = 512; var fb: ByteBuffer? = null
            try {
                var y = 0
                while (y < t.h) {
                    val n = minOf(strip, t.h - y)
                    if (direct) {
                        val d = out.duplicate(); d.position(y * t.w * 8); d.limit((y + n) * t.w * 8)
                        glReadPixels(0, y, t.w, n, GL_RGBA, GL_HALF_FLOAT, d.slice().order(ByteOrder.nativeOrder()))
                    } else {
                        val b = fb ?: NativeMem.alloc(t.w * strip * 16, "half").also { fb = it }
                        b.position(0); glReadPixels(0, y, t.w, n, GL_RGBA, GL_FLOAT, b)
                        val ff = b.asFloatBuffer(); val sb = out.asShortBuffer(); val o = y * t.w * 4
                        for (i in 0 until t.w * n * 4) sb.put(o + i, android.util.Half.toHalf(ff.get(i)))
                    }
                    err("read half-float rows $y")
                    y += n
                }
            } finally { NativeMem.free(fb) }
        }

        /** 16-bit integer texture [t] (or layer [layer] of an array) into [dst]. */
        fun readU16(t: Tex, dst: ShortArray, layer: Int = -1) {
            glBindFramebuffer(GL_FRAMEBUFFER, fbo)
            for (i in 1 until MAX_OUT) glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0 + i, GL_TEXTURE_2D, 0, 0)
            if (layer >= 0) glFramebufferTextureLayer(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, t.id, 0, layer)
            else glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, t.id, 0)
            glDrawBuffers(1, intArrayOf(GL_COLOR_ATTACHMENT0), 0); glReadBuffer(GL_COLOR_ATTACHMENT0)
            check(glCheckFramebufferStatus(GL_FRAMEBUFFER) == GL_FRAMEBUFFER_COMPLETE) { "16-bit read incomplete" }
            val fmt = IntArray(1); val typ = IntArray(1)
            glGetIntegerv(GL_IMPLEMENTATION_COLOR_READ_FORMAT, fmt, 0); glGetIntegerv(GL_IMPLEMENTATION_COLOR_READ_TYPE, typ, 0)
            val direct = fmt[0] == GL_RED_INTEGER && typ[0] == GL_UNSIGNED_SHORT
            val strip = 512; val b = NativeMem.alloc(t.w * strip * (if (direct) 2 else 16), "u16")
            try {
                glPixelStorei(GL_PACK_ALIGNMENT, if (direct) 2 else 4)
                var y = 0
                while (y < t.h) {
                    val n = minOf(strip, t.h - y); b.position(0)
                    if (direct) { glReadPixels(0, y, t.w, n, GL_RED_INTEGER, GL_UNSIGNED_SHORT, b); b.position(0); b.asShortBuffer().get(dst, y * t.w, t.w * n) }
                    else {     // the always-supported form: 4 x 32-bit per pixel
                        glReadPixels(0, y, t.w, n, GL_RGBA_INTEGER, GL_UNSIGNED_INT, b)
                        val ib = b.asIntBuffer(); for (i in 0 until t.w * n) dst[y * t.w + i] = ib.get(i * 4).toShort()
                    }
                    err("read 16-bit rows $y")
                    y += n
                }
            } finally { NativeMem.free(b) }
        }

        /** Upload [data] into the 16-bit texture [t], or into layer [layer] of an array. */
        fun putU16(t: Tex, data: ShortArray, layer: Int = -1) {
            val b = NativeMem.alloc(t.w * t.h * 2, "u16up")
            try {
                b.asShortBuffer().put(data, 0, t.w * t.h); b.position(0); glPixelStorei(GL_UNPACK_ALIGNMENT, 2)
                if (layer >= 0) { glBindTexture(GL_TEXTURE_2D_ARRAY, t.id); glTexSubImage3D(GL_TEXTURE_2D_ARRAY, 0, 0, 0, layer, t.w, t.h, 1, GL_RED_INTEGER, GL_UNSIGNED_SHORT, b) }
                else { glBindTexture(GL_TEXTURE_2D, t.id); glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, t.w, t.h, GL_RED_INTEGER, GL_UNSIGNED_SHORT, b) }
                err("16-bit upload")
            } finally { NativeMem.free(b) }
        }

        /** Upload float data into [t]; [format] GL_RED / GL_RGB / GL_RGBA. */
        fun putF(t: Tex, format: Int, a: FloatArray) {
            glBindTexture(GL_TEXTURE_2D, t.id); glPixelStorei(GL_UNPACK_ALIGNMENT, 4)
            glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, t.w, t.h, format, GL_FLOAT, floatBuf(a)); err("float upload")
        }

        fun close() {
            alive = false
            if (dpy != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(dpy, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                if (surf != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(dpy, surf)
                if (ctx != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(dpy, ctx)      // with everything created in it
            }
            surf = EGL14.EGL_NO_SURFACE; ctx = EGL14.EGL_NO_CONTEXT
        }
    }

    const val MAX_OUT = 4

    fun floatBuf(a: FloatArray): FloatBuffer = ByteBuffer.allocateDirect(a.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(a); position(0) }

    /**
     * A merged burst on the GPU, as [RawDevelop.Input] describes it: all three colours measured at every pixel ([rgb]: R, G,
     * B layers) and the mosaic of them, 16-bit. The develop uses the textures where they are; [planes] copies the colours
     * out, for the CPU develop when the GPU's fails.
     */
    class Photo(private val c: Ctx, val rgb: Tex, val mosaic: Tex) : RawDevelop.Merged {
        private var freed = false
        /** Usable in [on] (the GPU thread's current context)? */
        fun usable(on: Ctx) = !freed && c === on && c.alive
        override fun planes(): Array<ShortArray>? = try {
            run { on -> if (!usable(on)) null else Array(3) { k -> ShortArray(rgb.w * rgb.h).also { on.readU16(rgb, it, k) } } }
        } catch (_: Throwable) { null }
        override fun close() = post { if (!freed) { freed = true; if (c.alive) c.del(rgb, mosaic) } }
    }
}

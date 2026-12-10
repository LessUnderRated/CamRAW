package com.cameratesy.probe

import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES30.*
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.ShortBuffer

/**
 * GPU half of the handheld burst merge ([BurstAlign] is the CPU half): an offscreen OpenGL ES 3 context on the calling
 * thread (all calls must come from that thread), the burst in a 16-bit texture array, and the shaders in
 * assets/shaders/merge (shared with tools/harness/merge.html, which runs the same passes in WebGL2 for validation):
 *  - reference: local statistics (guide + biquadratic blur) and kernel shapes (precision)
 *  - per moving frame: its statistics, robustness against the reference along its flow, 5x5 minimum
 *  - fusion: every output pixel from every frame in one pass, read back in strips as linear RGB.
 */
class GpuMerge(private val src: (String) -> String, val w: Int, val h: Int, val maxFrames: Int, cfa: Int,
               private val black: FloatArray, private val white: Float) : AutoCloseable {

    val qw = w / 2; val qh = h / 2
    private val pat = when (cfa) { 1 -> intArrayOf(1, 0, 2, 1); 2 -> intArrayOf(1, 2, 0, 1); 3 -> intArrayOf(2, 1, 1, 0); else -> intArrayOf(0, 1, 1, 2) }
    private fun off(p: Int) = intArrayOf(p and 1, p shr 1)
    private val offR = off(pat.indexOf(0)); private val offB = off(pat.indexOf(2))
    private val offG1 = off(pat.indexOf(1)); private val offG2 = off(pat.lastIndexOf(1))

    private var dpy: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var ctx: EGLContext = EGL14.EGL_NO_CONTEXT
    private var surf: EGLSurface = EGL14.EGL_NO_SURFACE
    private val progs = HashMap<String, Int>()
    private val texs = ArrayList<Int>()
    private val fbo: Int
    private val tRaw: Int; private val tStatsRef: Int; private val tStatsBlur: Int; private val tStatsMov: Int
    private val tReject: Int; private val tRobust: Int; private val tPrec: Int
    private var tNoise = 0; private var noiseN = 0
    private var tUnblock = 0; private var ubScale = floatArrayOf(1f, 1f)
    private var tFlow = 0; private var flowN = intArrayOf(1, 1)
    private var upBuf: ShortBuffer? = null
    val renderer: String
    /** The burst aligner on the GPU (same context and raw frames); null if it could not start ([alignError]). */
    val align: GpuAlign?
    var alignError = ""; private set

    init {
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
        val vs = src("fullscreen.vert"); val common = src("merge/common.glsl")
        for (name in listOf("guide", "blurstats", "reject", "min5", "precision", "fusion", "encode", "rowsum", "ublr", "ubscore")) progs[name] = program(vs, "#version 300 es\n" + common + "\n" + src("merge/$name.frag"), name)
        fbo = IntArray(1).also { glGenFramebuffers(1, it, 0) }[0]
        tRaw = tex(GL_TEXTURE_2D_ARRAY, GL_R16UI, w, h, maxFrames, GL_NEAREST)
        tStatsRef = tex(GL_TEXTURE_2D, GL_RGBA16F, qw, qh, 1, GL_LINEAR)
        tStatsBlur = tex(GL_TEXTURE_2D, GL_RGBA16F, qw, qh, 1, GL_NEAREST)
        tStatsMov = tex(GL_TEXTURE_2D, GL_RGBA16F, qw, qh, 1, GL_LINEAR)
        tReject = tex(GL_TEXTURE_2D, GL_R16F, qw, qh, 1, GL_NEAREST)
        tRobust = tex(GL_TEXTURE_2D_ARRAY, GL_R16F, qw, qh, maxFrames, GL_LINEAR)
        tPrec = tex(GL_TEXTURE_2D, GL_RGBA16F, qw, qh, 1, GL_LINEAR)
        glErr("setup")
        align = try { GpuAlign(src, tRaw, w, h, black, white) } catch (t: Throwable) { alignError = t.toString(); null }
    }

    private fun glErr(where: String) { val e = glGetError(); check(e == GL_NO_ERROR) { "GL error 0x${Integer.toHexString(e)} at $where" } }

    private fun shader(type: Int, s: String, name: String): Int {
        val sh = glCreateShader(type); glShaderSource(sh, s); glCompileShader(sh)
        val ok = IntArray(1); glGetShaderiv(sh, GL_COMPILE_STATUS, ok, 0)
        check(ok[0] != 0) { "shader $name: " + glGetShaderInfoLog(sh) }
        return sh
    }

    private fun program(vs: String, fs: String, name: String): Int {
        val p = glCreateProgram()
        glAttachShader(p, shader(GL_VERTEX_SHADER, vs, "$name.vert")); glAttachShader(p, shader(GL_FRAGMENT_SHADER, fs, name)); glLinkProgram(p)
        val ok = IntArray(1); glGetProgramiv(p, GL_LINK_STATUS, ok, 0)
        check(ok[0] != 0) { "link $name: " + glGetProgramInfoLog(p) }
        return p
    }

    private fun tex(target: Int, fmt: Int, tw: Int, th: Int, layers: Int, filter: Int): Int {
        val t = IntArray(1).also { glGenTextures(1, it, 0) }[0]; texs += t
        glBindTexture(target, t)
        if (target == GL_TEXTURE_2D_ARRAY) glTexStorage3D(target, 1, fmt, tw, th, layers) else glTexStorage2D(target, 1, fmt, tw, th)
        glTexParameteri(target, GL_TEXTURE_MIN_FILTER, filter); glTexParameteri(target, GL_TEXTURE_MAG_FILTER, filter)
        glTexParameteri(target, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE); glTexParameteri(target, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE)
        return t
    }

    private fun floatBuf(a: FloatArray): FloatBuffer = ByteBuffer.allocateDirect(a.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(a); position(0) }

    /** Frame [layer] of the burst (raw sensor values, w x h). */
    fun upload(layer: Int, data: ShortArray) {
        require(data.size == w * h && layer < maxFrames)
        val b = upBuf ?: ByteBuffer.allocateDirect(w * h * 2).order(ByteOrder.nativeOrder()).asShortBuffer().also { upBuf = it }
        b.position(0); b.put(data); b.position(0)
        glBindTexture(GL_TEXTURE_2D_ARRAY, tRaw)
        glPixelStorei(GL_UNPACK_ALIGNMENT, 2)
        glTexSubImage3D(GL_TEXTURE_2D_ARRAY, 0, 0, 0, layer, w, h, 1, GL_RED_INTEGER, GL_UNSIGNED_SHORT, b)
        glErr("upload $layer")
    }

    private fun loc(p: Int, n: String) = glGetUniformLocation(p, n)

    private fun bind(p: Int, unit: Int, target: Int, t: Int, name: String) {
        glActiveTexture(GL_TEXTURE0 + unit); glBindTexture(target, t); glUniform1i(loc(p, name), unit)
    }

    /** Uniforms and textures every pass may use (unused ones are skipped by GL). */
    private fun common(p: Int) {
        glUniform4f(loc(p, "uBlack"), black[0], black[1], black[2], black[3])
        glUniform1f(loc(p, "uWhite"), white)
        glUniform4i(loc(p, "uCh"), pat[0], pat[1], pat[2], pat[3])
        glUniform2i(loc(p, "uOffR"), offR[0], offR[1]); glUniform2i(loc(p, "uOffG1"), offG1[0], offG1[1])
        glUniform2i(loc(p, "uOffG2"), offG2[0], offG2[1]); glUniform2i(loc(p, "uOffB"), offB[0], offB[1])
        glUniform2i(loc(p, "uRawSize"), w, h); glUniform2i(loc(p, "uQuadSize"), qw, qh)
        bind(p, 0, GL_TEXTURE_2D_ARRAY, tRaw, "uRaw")
        if (tNoise != 0) { bind(p, 1, GL_TEXTURE_2D, tNoise, "uNoise"); glUniform1i(loc(p, "uNoiseN"), noiseN) }
        if (tFlow != 0) { bind(p, 2, GL_TEXTURE_2D_ARRAY, tFlow, "uFlow"); glUniform2i(loc(p, "uFlowN"), flowN[0], flowN[1]) }
    }

    private fun draw(name: String, target: Int, tw: Int, th: Int, layer: Int = -1, setup: (Int) -> Unit) {
        val p = progs.getValue(name)
        glBindFramebuffer(GL_FRAMEBUFFER, fbo)
        if (layer >= 0) glFramebufferTextureLayer(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, target, 0, layer)
        else glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, target, 0)
        val st = glCheckFramebufferStatus(GL_FRAMEBUFFER)
        check(st == GL_FRAMEBUFFER_COMPLETE) { "$name target incomplete 0x${Integer.toHexString(st)}" }
        glViewport(0, 0, tw, th); glUseProgram(p); common(p); setup(p)
        glDrawArrays(GL_TRIANGLES, 0, 3)
        glErr(name)
    }

    /**
     * The reference frame [ref] and burst-wide data: noise table ([BurstAlign.noiseLut], [points] per row), kernel
     * parameters, unblocker map ([ubCols] x [ubRows] tiles of 8x8 raw pixels).
     */
    /** noise model (variance = a x + b) the GPU unblocker takes out of the fine texture */
    var noiseA = 0f; var noiseB = 0f

    fun prepare(ref: Int, lut: FloatArray, points: Int, prm: BurstAlign.Companion.Params, unblock: FloatArray, ubCols: Int, ubRows: Int) {
        if (tNoise == 0) tNoise = tex(GL_TEXTURE_2D, GL_RGBA32F, points, 2, 1, GL_NEAREST)
        noiseN = points
        glBindTexture(GL_TEXTURE_2D, tNoise); glPixelStorei(GL_UNPACK_ALIGNMENT, 4)
        glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, points, 2, GL_RGBA, GL_FLOAT, floatBuf(lut))
        if (tUnblock == 0) tUnblock = tex(GL_TEXTURE_2D, GL_R16F, maxOf(1, ubCols), maxOf(1, ubRows), 1, GL_LINEAR)
        if (unblock.isNotEmpty()) {
            glBindTexture(GL_TEXTURE_2D, tUnblock)
            glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, maxOf(1, ubCols), maxOf(1, ubRows), GL_RED, GL_FLOAT, floatBuf(unblock))
        } else {
            // the unblocker of the reference on the GPU (BurstAlign.unblocker; was ~0.5 s single-threaded on the CPU)
            val lr0 = tex(GL_TEXTURE_2D, GL_R32F, qw, qh, 1, GL_NEAREST); val lr = tex(GL_TEXTURE_2D, GL_R32F, qw, qh, 1, GL_NEAREST)
            draw("ublr", lr0, qw, qh) { p -> glUniform1i(loc(p, "uLayer"), ref); glUniform1i(loc(p, "uPass"), 0); bind(p, 3, GL_TEXTURE_2D, tStatsRef, "uSrc") }
            draw("ublr", lr, qw, qh) { p -> glUniform1i(loc(p, "uLayer"), ref); glUniform1i(loc(p, "uPass"), 1); bind(p, 3, GL_TEXTURE_2D, lr0, "uSrc") }
            draw("ubscore", tUnblock, maxOf(1, ubCols), maxOf(1, ubRows)) { p ->
                glUniform1i(loc(p, "uLayer"), ref); bind(p, 3, GL_TEXTURE_2D, lr, "uLr")
                glUniform2f(loc(p, "uNoiseAB"), noiseA, noiseB); glUniform3f(loc(p, "uTSF"), 0.05f, 5.33f, 0.2f)
            }
            glDeleteTextures(2, intArrayOf(lr0, lr), 0); texs.remove(lr0); texs.remove(lr)
        }
        ubScale = floatArrayOf(w / (8f * maxOf(1, ubCols)), h / (8f * maxOf(1, ubRows)))
        glErr("prepare uploads")
        draw("guide", tStatsRef, qw, qh) { p -> glUniform1i(loc(p, "uLayer"), ref); glUniform1f(loc(p, "uGain"), 1f); glUniform1f(loc(p, "uKGreen"), 2f) }
        draw("blurstats", tStatsBlur, qw, qh) { p -> bind(p, 3, GL_TEXTURE_2D, tStatsRef, "uStats") }
        draw("precision", tPrec, qw, qh) { p ->
            glUniform1i(loc(p, "uLayer"), ref)
            glUniform4f(loc(p, "uP1"), prm.kShrink / prm.sigmaDetail, 1f / (prm.kStretch * prm.sigmaDetail), prm.dTh, 1f / prm.sigmaDetail)
            glUniform4f(loc(p, "uP2"), 1f / (prm.sigmaDetail * prm.kDenoise), 1f / prm.dTr, 0f, 0f)
        }
    }

    /** Robustness of frame [layer] (brightness x[gain] to match the reference) along [flow] ([BurstAlign.flowTexture]). */
    fun robustness(layer: Int, flow: FloatArray, fw: Int, fh: Int, gain: Float) {
        if (tFlow == 0) { tFlow = tex(GL_TEXTURE_2D_ARRAY, GL_RGBA32F, fw, fh, maxFrames, GL_NEAREST); flowN = intArrayOf(fw, fh) }
        require(fw == flowN[0] && fh == flowN[1])
        glBindTexture(GL_TEXTURE_2D_ARRAY, tFlow); glPixelStorei(GL_UNPACK_ALIGNMENT, 4)
        glTexSubImage3D(GL_TEXTURE_2D_ARRAY, 0, 0, 0, layer, fw, fh, 1, GL_RGBA, GL_FLOAT, floatBuf(flow))
        draw("guide", tStatsMov, qw, qh) { p -> glUniform1i(loc(p, "uLayer"), layer); glUniform1f(loc(p, "uGain"), gain); glUniform1f(loc(p, "uKGreen"), 2f) }
        draw("reject", tReject, qw, qh) { p ->
            bind(p, 3, GL_TEXTURE_2D, tStatsBlur, "uRefStats"); bind(p, 4, GL_TEXTURE_2D, tStatsMov, "uMovStats"); bind(p, 5, GL_TEXTURE_2D, tUnblock, "uUnblock")
            glUniform2f(loc(p, "uUnblockScale"), ubScale[0], ubScale[1])
            glUniform1i(loc(p, "uLayer"), layer)
            glUniform4f(loc(p, "uRej"), 1f, 0f, 1e-4f, 5f); glUniform1f(loc(p, "uRBoost"), 6f); glUniform1f(loc(p, "uUbMotion"), 1e-4f)
            glUniform1f(loc(p, "uSnrGate"), if (gain < 0.95f) 1f else 0f)
        }
        draw("min5", tRobust, qw, qh, layer) { p -> bind(p, 3, GL_TEXTURE_2D, tReject, "uSrc") }
    }

    /**
     * Merge frames 0 until [n] (reference [ref]); [gains] / [clipSkip] per frame. Calls [sink] per strip of rows with
     * rgba floats (linear R, G, B of the sensor range; 1 + robustness sum).
     */
    fun fuse(n: Int, ref: Int, gains: FloatArray, clipSkip: BooleanArray, frameT: Float, boost: Float = 2f, strip: Int = 256,
             weights: FloatArray = FloatArray(n) { 1f }, sink: (y0: Int, rows: Int, data: FloatBuffer) -> Unit) {
        val tOut = tex(GL_TEXTURE_2D, GL_RGBA32F, w, strip, 1, GL_NEAREST)
        val buf = ByteBuffer.allocateDirect(w * strip * 16).order(ByteOrder.nativeOrder()).asFloatBuffer()
        try {
            var y0 = 0
            while (y0 < h) {
                val rows = minOf(strip, h - y0)
                draw("fusion", tOut, w, rows) { p ->
                    glUniform1i(loc(p, "uN"), n); glUniform1i(loc(p, "uRef"), ref)
                    glUniform1fv(loc(p, "uGain"), n, gains, 0)
                    glUniform1fv(loc(p, "uClipSkip"), n, FloatArray(n) { if (clipSkip[it]) 1f else 0f }, 0)
                    glUniform1fv(loc(p, "uWeight"), n, weights, 0)
                    bind(p, 3, GL_TEXTURE_2D_ARRAY, tRobust, "uRobust"); bind(p, 4, GL_TEXTURE_2D, tPrec, "uPrec")
                    glUniform1f(loc(p, "uFrameT"), frameT); glUniform1f(loc(p, "uFallbackBoost"), boost)
                    glUniform1i(loc(p, "uY0"), y0)
                }
                buf.position(0)
                glPixelStorei(GL_PACK_ALIGNMENT, 4)
                glReadPixels(0, 0, w, rows, GL_RGBA, GL_FLOAT, buf)
                glErr("read strip $y0")
                buf.position(0)
                sink(y0, rows, buf)
                y0 += rows
            }
        } finally {
            glDeleteTextures(1, intArrayOf(tOut), 0); texs.remove(tOut)
        }
    }

    /**
     * [fuse] finished on the GPU: the merged R, G, B planes and the mosaic encoded as HdrBurst.enc does (16-bit, black at
     * [b0], the sensor's white at [b0] + [range]) are read straight into [planes] / [mosaic] - no per-pixel loop on the
     * CPU (that loop took ~2.7 s at 12 MP). Returns the sum of the frames used per pixel (for the log).
     */
    fun fuseEncoded(n: Int, ref: Int, gains: FloatArray, clipSkip: BooleanArray, frameT: Float, b0: Float, range: Float,
                    planes: Array<ShortArray>, mosaic: ShortArray, boost: Float = 2f, strip: Int = 256,
                    weights: FloatArray = FloatArray(n) { 1f }): Double {
        val tOut = tex(GL_TEXTURE_2D, GL_RGBA32F, w, strip, 1, GL_NEAREST)
        val tEnc = IntArray(4) { tex(GL_TEXTURE_2D, GL_R16UI, w, strip, 1, GL_NEAREST) }
        val tRow = tex(GL_TEXTURE_2D, GL_R32F, 1, strip, 1, GL_NEAREST)
        val sb = ByteBuffer.allocateDirect(w * strip * 16).order(ByteOrder.nativeOrder())
        val rb = ByteBuffer.allocateDirect(strip * 16).order(ByteOrder.nativeOrder())
        var used = 0.0
        try {
            var y0 = 0
            while (y0 < h) {
                val rows = minOf(strip, h - y0)
                draw("fusion", tOut, w, rows) { p ->
                    glUniform1i(loc(p, "uN"), n); glUniform1i(loc(p, "uRef"), ref)
                    glUniform1fv(loc(p, "uGain"), n, gains, 0)
                    glUniform1fv(loc(p, "uClipSkip"), n, FloatArray(n) { if (clipSkip[it]) 1f else 0f }, 0)
                    glUniform1fv(loc(p, "uWeight"), n, weights, 0)
                    bind(p, 3, GL_TEXTURE_2D_ARRAY, tRobust, "uRobust"); bind(p, 4, GL_TEXTURE_2D, tPrec, "uPrec")
                    glUniform1f(loc(p, "uFrameT"), frameT); glUniform1f(loc(p, "uFallbackBoost"), boost)
                    glUniform1i(loc(p, "uY0"), y0)
                }
                // encode: 4 x R16UI (R, G, B, mosaic) in one pass
                glBindFramebuffer(GL_FRAMEBUFFER, fbo)
                for (i in 0 until 4) glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0 + i, GL_TEXTURE_2D, tEnc[i], 0)
                glDrawBuffers(4, intArrayOf(GL_COLOR_ATTACHMENT0, GL_COLOR_ATTACHMENT1, GL_COLOR_ATTACHMENT2, GL_COLOR_ATTACHMENT3), 0)
                check(glCheckFramebufferStatus(GL_FRAMEBUFFER) == GL_FRAMEBUFFER_COMPLETE) { "encode target incomplete" }
                glViewport(0, 0, w, rows)
                val pe = progs.getValue("encode"); glUseProgram(pe); common(pe)
                bind(pe, 3, GL_TEXTURE_2D, tOut, "uFused"); glUniform1f(loc(pe, "uB0"), b0); glUniform1f(loc(pe, "uRange"), range); glUniform1i(loc(pe, "uY0"), y0)
                glDrawArrays(GL_TRIANGLES, 0, 3); glErr("encode")
                for (c in 0 until 4) {
                    glReadBuffer(GL_COLOR_ATTACHMENT0 + c)
                    val dst = if (c < 3) planes[c] else mosaic
                    val fmt = IntArray(1); val typ = IntArray(1)
                    glGetIntegerv(GL_IMPLEMENTATION_COLOR_READ_FORMAT, fmt, 0); glGetIntegerv(GL_IMPLEMENTATION_COLOR_READ_TYPE, typ, 0)
                    sb.position(0); glPixelStorei(GL_PACK_ALIGNMENT, 2)
                    if (fmt[0] == GL_RED_INTEGER && typ[0] == GL_UNSIGNED_SHORT) {
                        glReadPixels(0, 0, w, rows, GL_RED_INTEGER, GL_UNSIGNED_SHORT, sb)
                        sb.position(0); sb.asShortBuffer().get(dst, y0 * w, w * rows)          // bulk copy
                    } else {
                        // the always-supported form: 4 x 32-bit per pixel
                        glPixelStorei(GL_PACK_ALIGNMENT, 4)
                        glReadPixels(0, 0, w, rows, GL_RGBA_INTEGER, GL_UNSIGNED_INT, sb)
                        val ib = sb.asIntBuffer(); for (i in 0 until w * rows) dst[y0 * w + i] = ib.get(i * 4).toShort()
                    }
                    glErr("read encoded $c strip $y0")
                }
                glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT1, GL_TEXTURE_2D, 0, 0)
                glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT2, GL_TEXTURE_2D, 0, 0)
                glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT3, GL_TEXTURE_2D, 0, 0)
                glDrawBuffers(1, intArrayOf(GL_COLOR_ATTACHMENT0), 0)
                // frames used per pixel: row sums
                draw("rowsum", tRow, 1, rows) { p -> bind(p, 3, GL_TEXTURE_2D, tOut, "uFused"); glUniform1i(loc(p, "uW"), w) }
                glReadBuffer(GL_COLOR_ATTACHMENT0); rb.position(0); glPixelStorei(GL_PACK_ALIGNMENT, 4)
                glReadPixels(0, 0, 1, rows, GL_RGBA, GL_FLOAT, rb); glErr("row sums")
                val fb = rb.asFloatBuffer(); for (r in 0 until rows) used += fb.get(r * 4)
                y0 += rows
            }
        } finally {
            val all = intArrayOf(tOut, tRow) + tEnc
            glDeleteTextures(all.size, all, 0); all.forEach { texs.remove(it) }
        }
        return used
    }

    override fun close() {
        try { align?.close() } catch (_: Throwable) {}
        try {
            if (texs.isNotEmpty()) glDeleteTextures(texs.size, texs.toIntArray(), 0)
            glDeleteFramebuffers(1, intArrayOf(fbo), 0)
            progs.values.forEach { glDeleteProgram(it) }
        } catch (_: Throwable) {}
        EGL14.eglMakeCurrent(dpy, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
        if (surf != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(dpy, surf)
        if (ctx != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(dpy, ctx)
        EGL14.eglReleaseThread()
    }
}

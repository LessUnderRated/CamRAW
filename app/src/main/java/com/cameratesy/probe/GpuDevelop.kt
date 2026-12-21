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
import kotlin.math.max
import kotlin.math.min

/**
 * RAW DEVELOP ON THE GPU: [RawDevelop.develop] as OpenGL ES 3.0 fragment passes (assets/shaders/develop; the same files
 * run in tools/harness/develop.html, validated there against the CPU develop on real phone RAW files). The CPU keeps
 * what is block-level or sampled ([RawDevelop.plan]: WB x shading grid, highlight colour statistics, noise model) and
 * the tone map's median correction (a few thousand samples read back). Everything per pixel - mosaic, highlight
 * rebuild, local tone-map pyramids, edge-directed green, colour ratios, median, 5 levels of edge-aware chroma denoise,
 * demosaic, colour matrix, shoulder - runs here: ~0.3 s instead of ~6.5 s on the CPU (Android's own guidance for
 * image processing after RenderScript: GPU compute through Vulkan or OpenGL ES).
 *
 * An offscreen ES 3 context on the calling thread, created and released per develop (each capture is developed on its
 * own thread). Quad textures are RGBA32F at (w/2) x (h/2): the 4 samples of a 2x2 Bayer quad per texel.
 */
class GpuDevelop(private val src: (String) -> String) : AutoCloseable {

    private var dpy: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var ctx: EGLContext = EGL14.EGL_NO_CONTEXT
    private var surf: EGLSurface = EGL14.EGL_NO_SURFACE
    private val progs = HashMap<String, Int>()
    private val texs = HashSet<Int>()
    private val fbo: Int
    val renderer: String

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
        val ext = glGetString(GL_EXTENSIONS) ?: ""
        check(ext.contains("GL_EXT_color_buffer_float")) { "no float render targets (GL_EXT_color_buffer_float)" }
        val vs = src("fullscreen.vert"); val common = src("develop/common.glsl")
        for (name in PASSES) progs[name] = program(vs, "#version 300 es\n" + common + "\n" + src("develop/$name.frag"), name)
        fbo = IntArray(1).also { glGenFramebuffers(1, it, 0) }[0]
        glErr("setup")
    }

    private fun glErr(where: String) { val e = glGetError(); check(e == GL_NO_ERROR) { "GL error 0x${Integer.toHexString(e)} at $where" } }

    private fun shader(type: Int, s: String, name: String): Int {
        val sh = glCreateShader(type); glShaderSource(sh, s); glCompileShader(sh)
        val ok = IntArray(1); glGetShaderiv(sh, GL_COMPILE_STATUS, ok, 0)
        if (ok[0] == 0) { val log = glGetShaderInfoLog(sh); glDeleteShader(sh); error("develop/$name: $log") }
        return sh
    }

    private fun program(vs: String, fs: String, name: String): Int {
        val p = glCreateProgram(); val v = shader(GL_VERTEX_SHADER, vs, name); val f = shader(GL_FRAGMENT_SHADER, fs, name)
        glAttachShader(p, v); glAttachShader(p, f); glLinkProgram(p)
        val ok = IntArray(1); glGetProgramiv(p, GL_LINK_STATUS, ok, 0)
        check(ok[0] != 0) { "develop/$name link: ${glGetProgramInfoLog(p)}" }
        glDeleteShader(v); glDeleteShader(f)
        return p
    }

    private class Tex(val id: Int, val w: Int, val h: Int)

    private fun tex(w: Int, h: Int, fmt: Int): Tex {
        val t = IntArray(1).also { glGenTextures(1, it, 0) }[0]; texs += t
        glBindTexture(GL_TEXTURE_2D, t)
        glTexStorage2D(GL_TEXTURE_2D, 1, fmt, w, h)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST); glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE); glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE)
        return Tex(t, w, h)
    }

    private fun del(t: Tex?) { if (t != null && texs.remove(t.id)) glDeleteTextures(1, intArrayOf(t.id), 0) }

    private fun floatBuf(a: FloatArray): FloatBuffer = ByteBuffer.allocateDirect(a.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(a); position(0) }

    private fun loc(p: Int, n: String) = glGetUniformLocation(p, n)

    /** Per-develop state the passes share. */
    private class Job(val inp: RawDevelop.Input, val plan: RawDevelop.Plan, val qw: Int, val qh: Int, val raw: Tex, val gains: Tex, val rgb: Int)

    private fun bindTex(p: Int, unit: Int, name: String, t: Int, target: Int = GL_TEXTURE_2D) {
        val l = loc(p, name); if (l < 0) return
        glActiveTexture(GL_TEXTURE0 + unit); glBindTexture(target, t); glUniform1i(l, unit)
    }

    /** [outs] on the framebuffer's colour attachments and nothing on the rest: every slot a pass can use (hlblock has 4
     *  outputs; ES 3 guarantees at least 4), so no earlier pass's target stays attached. */
    private fun attach(outs: List<Tex>) {
        check(outs.size <= MAX_OUT) { "${outs.size} render targets" }
        for (i in 0 until MAX_OUT) glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0 + i, GL_TEXTURE_2D, if (i < outs.size) outs[i].id else 0, 0)
    }

    /** One pass into [outs] (MRT when more than one); [setup] sets the pass's own uniforms and textures (units 3..). */
    private fun draw(name: String, j: Job, outs: List<Tex>, w: Int = outs[0].w, h: Int = outs[0].h, setup: (Int) -> Unit = {}) {
        val p = progs.getValue(name)
        glBindFramebuffer(GL_FRAMEBUFFER, fbo)
        attach(outs)
        glDrawBuffers(outs.size, IntArray(outs.size) { GL_COLOR_ATTACHMENT0 + it }, 0)
        val st = glCheckFramebufferStatus(GL_FRAMEBUFFER)
        check(st == GL_FRAMEBUFFER_COMPLETE) { "develop/$name target incomplete 0x${Integer.toHexString(st)}" }
        glViewport(0, 0, w, h); glUseProgram(p)
        val pl = j.plan; val inp = j.inp
        glUniform4f(loc(p, "uBlack"), inp.black[0], inp.black[1], inp.black[2], inp.black[3])
        glUniform4f(loc(p, "uScale"), pl.scale[0], pl.scale[1], pl.scale[2], pl.scale[3])
        glUniform4i(loc(p, "uPat"), pl.pat[0], pl.pat[1], pl.pat[2], pl.pat[3])
        glUniform2i(loc(p, "uSize"), inp.w, inp.h); glUniform2i(loc(p, "uQ"), j.qw, j.qh); glUniform2i(loc(p, "uGB"), pl.gbw, pl.gbh)
        bindTex(p, 0, "uRaw", j.raw.id); bindTex(p, 1, "uGains", j.gains.id)
        if (j.rgb != 0) bindTex(p, 2, "uRgb", j.rgb, GL_TEXTURE_2D_ARRAY)
        setup(p)
        glDrawArrays(GL_TRIANGLES, 0, 3)
        glErr("develop/$name")
    }

    private fun uf(p: Int, name: String, v: Float) = glUniform1f(loc(p, name), v)

    /**
     * Develop [inp] as planned ([RawDevelop.plan], same exposure / white / crop / denoise as the CPU call would get).
     * [hdr]: also the half-float picture (Output.f16), as RawDevelop.develop(hdr = true).
     */
    fun develop(inp: RawDevelop.Input, plan: RawDevelop.Plan, hdr: Boolean, orient: Int = 0, crop: Float = 1f): RawDevelop.Output {
        val t0 = System.currentTimeMillis()
        val w = inp.w; val h = inp.h; val qw = w / 2; val qh = h / 2
        // inputs: raw (R16UI), merged planes (R16UI array), gain grid (RGB32F)
        val raw = tex(w, h, GL_R16UI)
        run {
            val b = NativeMem.alloc(w * h * 2, "devraw")
            try {
                b.asShortBuffer().put(inp.data); b.position(0)
                glBindTexture(GL_TEXTURE_2D, raw.id); glPixelStorei(GL_UNPACK_ALIGNMENT, 2)
                glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, w, h, GL_RED_INTEGER, GL_UNSIGNED_SHORT, b)
            } finally { NativeMem.free(b) }
        }
        var rgb = 0
        if (inp.rgb == null) {
            // the chgreen pass declares the merged planes' sampler: something of its type must be bound (1 x 1 x 1)
            rgb = IntArray(1).also { glGenTextures(1, it, 0) }[0]; texs += rgb
            glBindTexture(GL_TEXTURE_2D_ARRAY, rgb); glTexStorage3D(GL_TEXTURE_2D_ARRAY, 1, GL_R16UI, 1, 1, 1)
            glTexParameteri(GL_TEXTURE_2D_ARRAY, GL_TEXTURE_MIN_FILTER, GL_NEAREST); glTexParameteri(GL_TEXTURE_2D_ARRAY, GL_TEXTURE_MAG_FILTER, GL_NEAREST)
        }
        inp.rgb?.let { pl ->
            rgb = IntArray(1).also { glGenTextures(1, it, 0) }[0]; texs += rgb
            glBindTexture(GL_TEXTURE_2D_ARRAY, rgb); glTexStorage3D(GL_TEXTURE_2D_ARRAY, 1, GL_R16UI, w, h, 3)
            glTexParameteri(GL_TEXTURE_2D_ARRAY, GL_TEXTURE_MIN_FILTER, GL_NEAREST); glTexParameteri(GL_TEXTURE_2D_ARRAY, GL_TEXTURE_MAG_FILTER, GL_NEAREST)
            val b = NativeMem.alloc(w * h * 2, "devrgb")
            try {
                for (c in 0 until 3) {
                    b.position(0); b.asShortBuffer().put(pl[c]); b.position(0)
                    glPixelStorei(GL_UNPACK_ALIGNMENT, 2)
                    glTexSubImage3D(GL_TEXTURE_2D_ARRAY, 0, 0, 0, c, w, h, 1, GL_RED_INTEGER, GL_UNSIGNED_SHORT, b)
                }
            } finally { NativeMem.free(b) }
        }
        val gains = tex(plan.gbw, plan.gbh, GL_RGB32F)
        glBindTexture(GL_TEXTURE_2D, gains.id); glPixelStorei(GL_UNPACK_ALIGNMENT, 4)
        glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, plan.gbw, plan.gbh, GL_RGB, GL_FLOAT, floatBuf(plan.gains))
        glErr("develop uploads")
        val j = Job(inp, plan, qw, qh, raw, gains, rgb)
        val tUp = System.currentTimeMillis()

        // mosaic, highlight reconstruction, rim
        var m = tex(qw, qh, GL_RGBA32F)
        draw("mosaic", j, listOf(m))
        // per-block highlight statistics on the GPU when the plan left them out (RawDevelop.plan(gpuStats = true)):
        // read back (a few hundred blocks), the fill pyramid on the CPU
        var hl = plan.hl; var fwA = plan.fw; var fsA = plan.fs; var clipped = plan.clipped
        if (plan.hl && plan.fw.isEmpty()) {
            val b = List(4) { tex(plan.gw, plan.gh, GL_RGBA32F) }
            draw("hlblock", j, b) { p -> glUniform1i(loc(p, "uBq"), plan.bq) }
            val fld = FloatArray(plan.gw * plan.gh * 12); var n = 0.0; var nb = 0.0
            val rb = ByteBuffer.allocateDirect(plan.gw * plan.gh * 16).order(ByteOrder.nativeOrder())
            for (k in 0 until 4) {
                glBindFramebuffer(GL_FRAMEBUFFER, fbo); attach(listOf(b[k]))
                glReadBuffer(GL_COLOR_ATTACHMENT0); rb.position(0)
                glReadPixels(0, 0, plan.gw, plan.gh, GL_RGBA, GL_FLOAT, rb); glErr("highlight blocks $k")
                val fb = rb.asFloatBuffer()
                for (i in 0 until plan.gw * plan.gh) {
                    if (k < 3) for (c in 0 until 4) fld[i * 12 + k * 4 + c] = fb.get(i * 4 + c)
                    else { n += fb.get(i * 4); nb += fb.get(i * 4 + 1) }
                }
            }
            b.forEach { del(it) }
            clipped = (n / (qw.toDouble() * qh)).toFloat()
            hl = nb > 0.0
            if (hl) { val (ew, es) = RawDevelop.fillField(fld, plan.gw, plan.gh); fwA = ew; fsA = es }
        }
        if (hl) {
            val fwT = tex(plan.gw * 6, plan.gh, GL_R32F); val fsT = tex(plan.gw * 6, plan.gh, GL_R32F)
            glPixelStorei(GL_UNPACK_ALIGNMENT, 4)
            glBindTexture(GL_TEXTURE_2D, fwT.id); glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, plan.gw * 6, plan.gh, GL_RED, GL_FLOAT, floatBuf(fwA))
            glBindTexture(GL_TEXTURE_2D, fsT.id); glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, plan.gw * 6, plan.gh, GL_RED, GL_FLOAT, floatBuf(fsA))
            val m2 = tex(qw, qh, GL_RGBA32F)
            draw("hlrebuild", j, listOf(m2)) { p ->
                bindTex(p, 3, "uM", m.id); bindTex(p, 4, "uFW", fwT.id); bindTex(p, 5, "uFS", fsT.id)
                glUniform2i(loc(p, "uGW"), plan.gw, plan.gh); glUniform1i(loc(p, "uBq"), plan.bq)
                glUniform4fv(loc(p, "uGlob4"), 48, plan.glob, 0)
            }
            del(fwT); del(fsT)
            draw("hlrim", j, listOf(m)) { p -> bindTex(p, 3, "uM", m2.id) }
            del(m2)
        }
        val tHl = System.currentTimeMillis()

        // local tone mapping: the gain per quad (and its overall factor)
        var gainT: Tex? = null; var ltmMul = 1f
        if (plan.ltm) { val r = toneMap(j, m); gainT = r.first; ltmMul = r.second }
        val tLtm = System.currentTimeMillis()

        // demosaic part 1, false colour, chroma denoise
        val dir = tex(qw, qh, GL_RG32F)
        draw("chdir", j, listOf(dir)) { p -> bindTex(p, 3, "uM", m.id); glUniform2f(loc(p, "uNoise"), plan.noise[0], plan.noise[1]) }
        var c = tex(qw, qh, GL_RGBA32F); val gpl = tex(qw, qh, GL_RGBA32F)
        draw("chgreen", j, listOf(c, gpl)) { p ->
            bindTex(p, 3, "uM", m.id); bindTex(p, 4, "uDir", dir.id)
            glUniform1i(loc(p, "uMerged"), if (inp.rgb != null) 1 else 0); uf(p, "uCe", plan.ce)
        }
        del(dir); del(m)
        var c2 = tex(qw, qh, GL_RGBA32F)
        draw("median", j, listOf(c2)) { p -> bindTex(p, 3, "uC", c.id) }
        run { val t = c; c = c2; c2 = t }
        if (plan.denoise > 0f) {
            val kc0 = 1f / (RawDevelop.Plan.KC_ * RawDevelop.Plan.KC_ * plan.denoise * plan.denoise)
            for (level in 0 until RawDevelop.Plan.LEVELS_) {
                draw("atrous", j, listOf(c2)) { p ->
                    bindTex(p, 3, "uC", c.id); glUniform1i(loc(p, "uS"), 1 shl level)
                    glUniform2f(loc(p, "uNoise"), plan.noise[0], plan.noise[1]); uf(p, "uCe", plan.ce)
                    uf(p, "uKy", 1f / (RawDevelop.Plan.KY_ * RawDevelop.Plan.KY_)); uf(p, "uKc", kc0 * (1 shl level))
                }
                run { val t = c; c = c2; c2 = t }
            }
        }
        del(c2)
        val tCh = System.currentTimeMillis()

        // demosaic part 2 + output, in strips read back as they finish - cropped to the zoom and turned upright as it
        // is written (the camera then has no bitmaps to crop and rotate)
        val cw = if (crop > 1.01f) (w / crop).toInt() else w; val chh = if (crop > 1.01f) (h / crop).toInt() else h
        val cx0 = (w - cw) / 2; val cy0 = (h - chh) / 2
        val rot = ((orient % 360) + 360) % 360
        val ow = if (rot == 90 || rot == 270) chh else cw; val oh = if (rot == 90 || rot == 270) cw else chh
        val argb = IntArray(ow * oh)
        val f16 = if (hdr) NativeMem.alloc(ow * oh * 8, "develop") else null
        val strip = 256
        val o8 = tex(ow, strip, GL_RGBA8); val o16 = tex(ow, strip, GL_RGBA16F)
        val b8 = NativeMem.alloc(ow * strip * 4, "dev8")
        var fBuf: ByteBuffer? = null
        try {
            var y0 = 0
            while (y0 < oh) {
                val rows = min(strip, oh - y0)
                draw("final", j, listOf(o8, o16), ow, rows) { p ->
                    bindTex(p, 3, "uG", gpl.id); bindTex(p, 4, "uC", c.id)
                    bindTex(p, 5, "uGain", (gainT ?: gpl).id)      // a float texture even when unused (GL checks the type)
                    glUniform1i(loc(p, "uLtm"), if (gainT != null) 1 else 0); uf(p, "uLtmMul", ltmMul)
                    glUniformMatrix3fv(loc(p, "uCcm"), 1, true, plan.ccm, 0)
                    uf(p, "uExpG", plan.g); glUniform2f(loc(p, "uNoise"), plan.noise[0], plan.noise[1]); uf(p, "uCe", plan.ce)
                    uf(p, "uWT", plan.wT); glUniform1i(loc(p, "uY0"), y0)
                    glUniform1i(loc(p, "uOrient"), rot); glUniform2i(loc(p, "uCropOrg"), cx0, cy0); glUniform2i(loc(p, "uCropN"), cw, chh)
                }
                glReadBuffer(GL_COLOR_ATTACHMENT0)
                b8.position(0); glPixelStorei(GL_PACK_ALIGNMENT, 4)
                glReadPixels(0, 0, ow, rows, GL_RGBA, GL_UNSIGNED_BYTE, b8)
                glErr("read 8-bit strip $y0")
                // RGBA bytes as little-endian ints (0xAABBGGRR) -> ARGB
                val ib = b8.order(ByteOrder.LITTLE_ENDIAN).asIntBuffer()
                for (i in 0 until ow * rows) { val v = ib.get(i); argb[y0 * ow + i] = -0x1000000 or ((v and 0xFF) shl 16) or (v and 0xFF00) or ((v ushr 16) and 0xFF) }
                if (f16 != null) {
                    glReadBuffer(GL_COLOR_ATTACHMENT1)
                    val fmt = IntArray(1); val typ = IntArray(1)
                    glGetIntegerv(GL_IMPLEMENTATION_COLOR_READ_FORMAT, fmt, 0); glGetIntegerv(GL_IMPLEMENTATION_COLOR_READ_TYPE, typ, 0)
                    if (fmt[0] == GL_RGBA && typ[0] == GL_HALF_FLOAT) {
                        // the driver hands half floats straight over: into the output buffer, no conversion
                        val dst = f16.duplicate().order(ByteOrder.nativeOrder()); dst.position(y0 * ow * 8); dst.limit((y0 + rows) * ow * 8)
                        glReadPixels(0, 0, ow, rows, GL_RGBA, GL_HALF_FLOAT, dst.slice().order(ByteOrder.nativeOrder()))
                    } else {
                        val fb = fBuf ?: NativeMem.alloc(ow * strip * 16, "dev16").also { fBuf = it }
                        fb.position(0); glReadPixels(0, 0, ow, rows, GL_RGBA, GL_FLOAT, fb)
                        val ff = fb.asFloatBuffer(); val sb = f16.asShortBuffer()
                        for (i in 0 until ow * rows * 4) sb.put(y0 * ow * 4 + i, android.util.Half.toHalf(ff.get(i)))
                    }
                    glErr("read half-float strip $y0")
                }
                y0 += rows
            }
        } finally { NativeMem.free(b8); fBuf?.let { NativeMem.free(it) } }
        del(o8); del(o16); del(gpl); del(c); del(gainT); del(raw); del(gains)
        if (rgb != 0) { glDeleteTextures(1, intArrayOf(rgb), 0); texs.remove(rgb) }
        val tOut = System.currentTimeMillis()
        val info = String.format(java.util.Locale.US, "GPU develop (%s) · plan %d ms · upload %d ms · highlights %s · local tone map %s · chroma %d ms · output %d ms",
            renderer, plan.ms, tUp - t0, if (hl) String.format(java.util.Locale.US, "%d ms (%.2f%% clipped quads)", tHl - tUp, clipped * 100) else "none", if (plan.ltm) String.format(java.util.Locale.US, "x%.1f %d ms", plan.ratio, tLtm - tHl) else "off",
            tCh - tLtm, tOut - tCh)
        return RawDevelop.Output(ow, oh, argb, kotlin.math.ln(plan.g) / kotlin.math.ln(2f), plan.ms + tOut - t0, info, f16, plan.wT, upright = true)
    }

    /**
     * Local tone mapping ([RawDevelop] localToneMap): exposure fusion of a short and a long exposure of the grey level
     * over Gaussian / Laplacian pyramids; then the median correction from a sample grid read back. Returns the gain
     * texture (gain, grey) and the factor the final pass multiplies it by (gl / g0).
     */
    private fun toneMap(j: Job, m: Tex): Pair<Tex, Float> {
        val pl = j.plan; val g0 = pl.g; var gl = g0
        val grid = RawDevelop.ltmSampleGrid(j.qw, j.qh, pl.crop)   // x0, y0, st, nx, ny
        var gain: Tex? = null
        for (iter in 0 until 2) {
            val l0 = tex(j.qw, j.qh, GL_RGBA32F)
            draw("ltmlevel0", j, listOf(l0)) { p ->
                bindTex(p, 3, "uM", m.id); glUniformMatrix3fv(loc(p, "uCcm"), 1, true, pl.ccm, 0)
                uf(p, "uGs", gl / pl.ratio); uf(p, "uGl", gl)
            }
            val pyr = arrayListOf(l0)
            while (pyr.last().w > 8 && pyr.last().h > 8) {
                val s = pyr.last(); val ow = (s.w + 1) / 2; val oh = (s.h + 1) / 2
                val tmp = tex(ow, s.h, GL_RGBA32F)
                draw("down", j, listOf(tmp)) { p -> bindTex(p, 3, "uSrc", s.id); glUniform2i(loc(p, "uSrcN"), s.w, s.h); glUniform2i(loc(p, "uDir"), 1, 0) }
                val d = tex(ow, oh, GL_RGBA32F)
                draw("down", j, listOf(d)) { p -> bindTex(p, 3, "uSrc", tmp.id); glUniform2i(loc(p, "uSrcN"), tmp.w, tmp.h); glUniform2i(loc(p, "uDir"), 0, 1) }
                del(tmp); pyr += d
            }
            val top = pyr.size - 1
            var acc = tex(pyr[top].w, pyr[top].h, GL_R32F)
            draw("ltmcollapse", j, listOf(acc)) { p -> bindTex(p, 3, "uFine", pyr[top].id); bindTex(p, 4, "uCoarse", pyr[top].id); bindTex(p, 5, "uPrev", pyr[top].id); glUniform1i(loc(p, "uTop"), 1) }
            for (l in top - 1 downTo 0) {
                val nx = tex(pyr[l].w, pyr[l].h, GL_R32F); val prev = acc; val coarse = pyr[l + 1]
                draw("ltmcollapse", j, listOf(nx)) { p ->
                    bindTex(p, 3, "uFine", pyr[l].id); bindTex(p, 4, "uCoarse", coarse.id); bindTex(p, 5, "uPrev", prev.id)
                    glUniform2i(loc(p, "uCoarseN"), coarse.w, coarse.h); glUniform1i(loc(p, "uTop"), 0)
                }
                del(prev); acc = nx
            }
            for (k in 1 until pyr.size) del(pyr[k])
            del(gain)
            val gT = tex(j.qw, j.qh, GL_RG32F)
            draw("ltmgain", j, listOf(gT)) { p -> bindTex(p, 3, "uFused", acc.id); bindTex(p, 4, "uLevel0", l0.id); uf(p, "uGl", gl); uf(p, "uRatio", pl.ratio) }
            del(acc); del(l0)
            gain = gT
            if (iter == 1) break
            // keep the picture's median grey level where the exposure solve put it
            val nx = grid[3]; val ny = grid[4]
            val sT = tex(nx, ny, GL_RGBA32F)
            draw("ltmsample", j, listOf(sT)) { p -> bindTex(p, 3, "uGain", gT.id); glUniform2i(loc(p, "uOrg"), grid[0], grid[1]); glUniform1i(loc(p, "uSt"), grid[2]) }
            val sb = ByteBuffer.allocateDirect(nx * ny * 16).order(ByteOrder.nativeOrder())
            glReadBuffer(GL_COLOR_ATTACHMENT0); glReadPixels(0, 0, nx, ny, GL_RGBA, GL_FLOAT, sb); glErr("ltm samples")
            del(sT)
            val fb = sb.asFloatBuffer()
            val before = FloatArray(nx * ny) { fb.get(it * 4 + 1) * gl }; val after = FloatArray(nx * ny) { fb.get(it * 4 + 1) * gl * fb.get(it * 4) }
            before.sort(); after.sort()
            val k = if (after[after.size / 2] > 1e-5f) (before[before.size / 2] / after[after.size / 2]).coerceIn(1f, 2f) else 1f
            if (k < 1.02f) break
            gl *= k
        }
        return gain!! to gl / g0
    }

    override fun close() {
        try {
            if (texs.isNotEmpty()) glDeleteTextures(texs.size, texs.toIntArray(), 0)
            glDeleteFramebuffers(1, intArrayOf(fbo), 0)
            for (p in progs.values) glDeleteProgram(p)
        } catch (_: Throwable) {}
        EGL14.eglMakeCurrent(dpy, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
        EGL14.eglDestroySurface(dpy, surf); EGL14.eglDestroyContext(dpy, ctx)
    }

    companion object {
        private const val MAX_OUT = 4
        val PASSES = listOf("mosaic", "hlblock", "hlrebuild", "hlrim", "ltmlevel0", "down", "ltmcollapse", "ltmgain", "ltmsample",
            "chdir", "chgreen", "median", "atrous", "final")
    }
}

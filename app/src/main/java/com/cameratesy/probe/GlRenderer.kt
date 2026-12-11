package com.cameratesy.probe

import android.content.Context
import android.graphics.Bitmap
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES30.*
import android.opengl.GLUtils
import android.os.Handler
import android.os.HandlerThread
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/**
 * Off-screen GLES 3 lens renderer. Same passes as tools/harness/harness.html (keep in sync):
 * prep -> tilemax -> dilate(x,y) -> bokeh -> bright -> blur(x,y) -> final.
 * All GL calls happen on one private thread; public methods are blocking and thread-safe.
 */
private val IDENTITY3 = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)

class GlRenderer(private val ctx: Context) {

    private val thread = HandlerThread("gl").apply { start() }
    private val h = Handler(thread.looper)
    private lateinit var dpy: EGLDisplay
    private lateinit var eglCtx: EGLContext
    private lateinit var surf: EGLSurface
    private val progs = HashMap<String, Int>()

    private class Tex(val id: Int, val w: Int, val h: Int, val fbo: Int = 0)

    private var image: Tex? = null
    private var guide: Tex? = null
    private var depth: Tex? = null
    private var depthMap: DepthEngine.DepthMap? = null
    private val targets = HashMap<String, Tex>()

    private fun <T> onGl(block: () -> T): T {
        var result: Result<T>? = null
        val latch = CountDownLatch(1)
        h.post { result = runCatching(block); latch.countDown() }
        latch.await()
        return result!!.getOrThrow()
    }

    init { onGl { initEgl(); compileAll() } }

    private fun initEgl() {
        dpy = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val v = IntArray(2); EGL14.eglInitialize(dpy, v, 0, v, 1)
        val cfgs = arrayOfNulls<EGLConfig>(1); val n = IntArray(1)
        EGL14.eglChooseConfig(dpy, intArrayOf(EGL14.EGL_RENDERABLE_TYPE, 0x40, EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT, EGL14.EGL_NONE), 0, cfgs, 0, 1, n, 0)
        eglCtx = EGL14.eglCreateContext(dpy, cfgs[0], EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0)
        surf = EGL14.eglCreatePbufferSurface(dpy, cfgs[0], intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0)
        check(EGL14.eglMakeCurrent(dpy, surf, surf, eglCtx)) { "eglMakeCurrent failed" }
        val ext = glGetString(GL_EXTENSIONS) ?: ""
        check("GL_EXT_color_buffer_half_float" in ext || "GL_EXT_color_buffer_float" in ext) { "GPU lacks float render targets" }
    }

    private fun asset(name: String) = ctx.assets.open("shaders/$name").bufferedReader().readText()

    private fun shader(type: Int, src: String, name: String): Int {
        val s = glCreateShader(type); glShaderSource(s, src); glCompileShader(s)
        val ok = IntArray(1); glGetShaderiv(s, GL_COMPILE_STATUS, ok, 0)
        check(ok[0] != 0) { "shader $name: ${glGetShaderInfoLog(s)}" }
        return s
    }

    private fun compileAll() {
        val vs = shader(GL_VERTEX_SHADER, asset("fullscreen.vert"), "fullscreen.vert")
        for (n in listOf("prep", "tilemax", "dilate", "bokeh", "bright", "blur", "final", "depthviz", "stats", "mip")) {
            val p = glCreateProgram()
            glAttachShader(p, vs); glAttachShader(p, shader(GL_FRAGMENT_SHADER, asset("$n.frag"), "$n.frag")); glLinkProgram(p)
            val ok = IntArray(1); glGetProgramiv(p, GL_LINK_STATUS, ok, 0)
            check(ok[0] != 0) { "link $n: ${glGetProgramInfoLog(p)}" }
            progs[n] = p
        }
        val vao = IntArray(1); glGenVertexArrays(1, vao, 0); glBindVertexArray(vao[0])
    }

    private val luts by lazy { FilmSim.Cache(ctx) }
    /** The photo is a linear RAW develop (absolute film LUTs, Provia base); see RawDevelop. */
    @Volatile var linearSrc = false
    /** RAW develop's shoulder white (RawDevelop.Output.whiteT); 1 for 8-bit sources. */
    @Volatile var whiteT = 1f

    /**
     * The RAW shoulder's white for this render: brightening (EXPOSURE + metering) raises the brightest value the
     * picture holds by the same factor, and the shoulder (final.frag rawShoulder: linear to 0.5, extended Reinhard
     * reaching white at 0.5 + 0.5 [whiteT]) is widened to match - what the picture held above the middle still fits
     * under white instead of clipping (tapping a dark spot blew the rest out). Darkening keeps the develop's shoulder.
     */
    fun whiteFor(p: LensParams): Float {
        val g = Math.pow(2.0, (p.exposure + p.meterShift).toDouble()).toFloat()
        if (!linearSrc || g <= 1f) return whiteT
        return maxOf(whiteT, (g * (0.5f + 0.5f * whiteT) - 0.5f) / 0.5f)
    }
    /** RAW develop: inverse of its colour-match matrix (row-major), null when there is none */
    @Volatile var matchInv: FloatArray? = null
    /** RAW develop: the phone JPEG's look as a low-res difference map + its guide (PhoneLook), null when there is none */
    private var phoneDiff: Tex? = null
    private var phoneGuide: Tex? = null
    /** Centre crop of the current image relative to the develop the phone map was made for (LENS FOV mapping). */
    @Volatile var phoneCrop = 1f
    val hasPhone get() = phoneDiff != null
    /** TAP: the guided-filter coefficients of the picture's log2 luma (TapTone.Map), frame coordinates. */
    private var tapTex: Tex? = null
    fun setTap(m: TapTone.Map?) = onGl {
        del(tapTex); tapTex = null
        if (m != null) tapTex = rgbTex(m.w, m.h, FloatArray(m.w * m.h * 3) { i -> if (i % 3 == 2) 0f else m.ab[i / 3 * 2 + i % 3] }).also {
            glBindTexture(GL_TEXTURE_2D, it.id); glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR); glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR)
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE); glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE)
        }
    }

    fun setPhone(m: PhoneLook.Map?) = onGl {
        del(phoneDiff); del(phoneGuide); phoneDiff = null; phoneGuide = null
        if (m != null) { phoneDiff = rgbTex(m.w, m.h, m.diff); phoneGuide = rgbTex(m.w, m.h, m.guide) }
    }

    private fun rgbTex(w: Int, h: Int, rgb: FloatArray): Tex {
        val id = newTex(w, h, GL_NEAREST)
        val fb = ByteBuffer.allocateDirect(w * h * 16).order(ByteOrder.nativeOrder()).asFloatBuffer()
        for (i in 0 until w * h) { fb.put(rgb[i * 3]); fb.put(rgb[i * 3 + 1]); fb.put(rgb[i * 3 + 2]); fb.put(0f) }
        fb.rewind()
        glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA16F, w, h, 0, GL_RGBA, GL_FLOAT, fb)
        return Tex(id, w, h)
    }
    private fun lutTex(p: LensParams): Tex = Tex(if (p.sim > 0) luts.texture(p.sim, linearSrc) else 0, 1024, 32)

    private fun newTex(w: Int, h: Int, filter: Int): Int {
        val t = IntArray(1); glGenTextures(1, t, 0); glBindTexture(GL_TEXTURE_2D, t[0])
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, filter); glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR.takeIf { filter != GL_NEAREST } ?: GL_NEAREST)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE); glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE)
        return t[0]
    }

    private fun del(t: Tex?) {
        if (t == null) return
        glDeleteTextures(1, intArrayOf(t.id), 0)
        if (t.fbo != 0) glDeleteFramebuffers(1, intArrayOf(t.fbo), 0)
    }

    private fun upload(bmp: Bitmap): Tex {
        val id = newTex(bmp.width, bmp.height, GL_LINEAR)
        if (bmp.config == Bitmap.Config.RGBA_F16) {
            // the half-float RAW develop (extended sRGB, highlights above 1): uploaded as is, 16-bit float
            val buf = NativeMem.alloc(bmp.byteCount, "upload")
            try {
                bmp.copyPixelsToBuffer(buf); buf.rewind()
                glPixelStorei(GL_UNPACK_ALIGNMENT, 1)
                glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA16F, bmp.width, bmp.height, 0, GL_RGBA, GL_HALF_FLOAT, buf)
            } finally { NativeMem.free(buf) }
        } else GLUtils.texImage2D(GL_TEXTURE_2D, 0, bmp, 0)
        return Tex(id, bmp.width, bmp.height)
    }

    /** Render target; [fmt] is GL_RGBA16F, GL_R16F or GL_RGBA8. Re-used across renders of the same size. */
    private fun target(key: String, w: Int, h: Int, fmt: Int, filter: Int): Tex {
        targets[key]?.let { if (it.w == w && it.h == h) return it; del(it) }
        val id = newTex(w, h, filter)
        when (fmt) {
            GL_RGBA8 -> glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8, w, h, 0, GL_RGBA, GL_UNSIGNED_BYTE, null)
            GL_R16F -> glTexImage2D(GL_TEXTURE_2D, 0, GL_R16F, w, h, 0, GL_RED, GL_HALF_FLOAT, null)
            else -> glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA16F, w, h, 0, GL_RGBA, GL_HALF_FLOAT, null)
        }
        val fb = IntArray(1); glGenFramebuffers(1, fb, 0); glBindFramebuffer(GL_FRAMEBUFFER, fb[0])
        glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, id, 0)
        check(glCheckFramebufferStatus(GL_FRAMEBUFFER) == GL_FRAMEBUFFER_COMPLETE) { "FBO $key incomplete" }
        return Tex(id, w, h, fb[0]).also { targets[key] = it }
    }

    private fun pass(name: String, out: Tex, texs: List<Pair<String, Tex>>, u: Map<String, Any>, scissorRows: Int = 0) {
        val p = progs[name]!!
        glUseProgram(p); glBindFramebuffer(GL_FRAMEBUFFER, out.fbo); glViewport(0, 0, out.w, out.h)
        texs.forEachIndexed { i, (n, t) ->
            glActiveTexture(GL_TEXTURE0 + i); glBindTexture(GL_TEXTURE_2D, t.id)
            glUniform1i(glGetUniformLocation(p, n), i)
        }
        for ((n, v) in u) {
            val loc = glGetUniformLocation(p, n); if (loc < 0) continue
            when (v) {
                is Int -> glUniform1i(loc, v)
                is Float -> glUniform1f(loc, v)
                is FloatArray -> when (v.size) { 2 -> glUniform2f(loc, v[0], v[1]); 3 -> glUniform3f(loc, v[0], v[1], v[2]); 4 -> glUniform4f(loc, v[0], v[1], v[2], v[3]); else -> glUniform1fv(loc, v.size, v, 0) }
                is UArr -> if (v.n == 4) glUniform4fv(loc, v.v.size / 4, v.v, 0) else glUniform3fv(loc, v.v.size / 3, v.v, 0)
                else -> error("uniform $n type")
            }
        }
        if (scissorRows <= 0) { glDrawArrays(GL_TRIANGLES, 0, 3); return }
        // Long passes are split into strips so no single GPU submission trips the driver watchdog.
        glEnable(GL_SCISSOR_TEST)
        var y = 0
        while (y < out.h) {
            glScissor(0, y, out.w, scissorRows); glDrawArrays(GL_TRIANGLES, 0, 3); glFinish(); y += scissorRows
        }
        glDisable(GL_SCISSOR_TEST)
    }

    private var grain: Tex? = null
    /** Light sources found in the last full render (a crop render reuses them: they are frame positions). */
    @Volatile private var sources: List<FlareSources.Src> = emptyList()
    /** The light sources of the last full render (frame uv). */
    val lightSources get() = sources

    private fun readFloats(t: Tex, w: Int, h: Int): FloatArray {
        glBindFramebuffer(GL_FRAMEBUFFER, t.fbo)
        val bb = ByteBuffer.allocateDirect(w * h * 16).order(ByteOrder.nativeOrder())
        glReadPixels(0, 0, w, h, GL_RGBA, GL_FLOAT, bb)
        val out = FloatArray(w * h * 4); bb.asFloatBuffer().get(out); return out
    }
    private var noise = NoiseProfile.NONE
    /** Width of the photo the noise was measured on / that the output stands for (export resolution). */
    @Volatile var srcWidth = 0

    fun setNoise(p: NoiseProfile.P) {
        val px = if (p.any) NoiseProfile.tile(p, GRAIN_N) else null          // CPU work off the GL thread
        onGl {
            noise = p; del(grain); grain = null
            if (px != null) {
                val bb = ByteBuffer.allocateDirect(px.size * 4).order(ByteOrder.nativeOrder())
                for (c in px) { bb.put((c shr 16).toByte()); bb.put((c shr 8).toByte()); bb.put(c.toByte()); bb.put(-1) }
                bb.rewind()
                val id = newTex(GRAIN_N, GRAIN_N, GL_LINEAR_MIPMAP_LINEAR)
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_REPEAT); glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_REPEAT)
                glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8, GRAIN_N, GRAIN_N, 0, GL_RGBA, GL_UNSIGNED_BYTE, bb)
                glGenerateMipmap(GL_TEXTURE_2D)
                grain = Tex(id, GRAIN_N, GRAIN_N)
            }
        }
    }

    /** Set the photo (upright). The depth guide is derived from it. */
    fun setImage(bmp: Bitmap) = onGl {
        del(image); image = upload(bmp)
        depthMap?.let { setGuide(bmp, it) }
    }

    private fun setGuide(bmp: Bitmap, d: DepthEngine.DepthMap) {
        del(guide); guide = upload(Bitmap.createScaledBitmap(bmp, d.w, d.h, true))
    }

    private var invLo = 0f
    private var invHi = 1f

    fun setDepth(d: DepthEngine.DepthMap, photo: Bitmap) = onGl {
        depthMap = d
        // (depth view now uses a fixed metric scale; no per-frame percentile sort needed)
        del(depth)
        val id = newTex(d.w, d.h, GL_LINEAR)
        val fb = ByteBuffer.allocateDirect(d.norm.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().put(d.norm).also { it.rewind() }
        glTexImage2D(GL_TEXTURE_2D, 0, GL_R16F, d.w, d.h, 0, GL_RED, GL_FLOAT, fb as FloatBuffer)
        depth = Tex(id, d.w, d.h)
        setGuide(photo, d)
    }

    class Frame(val bitmap: Bitmap, val ms: Long, val cocK: Float)

    /** Render the current photo with [lens]/[p]. [taps] controls quality; [strips] splits heavy passes. */
    fun render(lens: Lens, p: LensParams, phoneEq: Float, taps: Int, strips: Boolean = false, gain: Boolean = false): Frame = onGl {
        val img = image ?: error("no image"); val dep = depth ?: error("no depth"); val gd = guide!!; val dm = depthMap!!
        val t0 = System.nanoTime()
        val w = img.w; val hh = img.h
        val L = LensMath.uniforms(lens, p, phoneEq, max(w, hh))
        val res = floatArrayOf(w.toFloat(), hh.toFloat())
        val rows = if (strips) 192 else 0

        if (p.view != 0) {
            val fin = target("final", w, hh, GL_RGBA8, GL_NEAREST)
            pass("depthviz", fin, listOf("uImage" to img, "uDepth" to dep, "uGuide" to gd), mapOf(
                "uRes" to res, "uDepthRes" to floatArrayOf(dm.w.toFloat(), dm.h.toFloat()), "uEdge" to 80f * p.edges,
                "uSpatial" to 0.7f / (p.smooth * p.smooth), "uStride" to maxOf(1f, p.smooth * 1.5f), "uDK" to dm.uDK * p.depthScale, "uFocusD" to p.focusD,
                "uRange" to p.range, "uFarClip" to p.farClip,
                "uMix" to (if (p.view == 1) 1f else 0.55f), "uLo" to invLo, "uHi" to invHi))
            return@onGl Frame(readback(fin, w, hh), (System.nanoTime() - t0) / 1_000_000, L.cocK)
        }
        val fin = pipeline("", img, lens, p, L, null, floatArrayOf(w.toFloat(), hh.toFloat()), taps, rows, true)
        lastFinal = pipeFinal
        val bmp = readback(fin, w, hh)
        if (gain) gainmapOf(pipeFinal!!, w, hh)?.let { withGainmap(bmp, it) }
        Frame(bmp, (System.nanoTime() - t0) / 1_000_000, L.cocK)
    }

    /**
     * Effect infograph: render only [crop] (pixels of the full-resolution photo) that covers [frame] (x, y, w, h in uv of
     * the current image), at the crop's own pixel density - field-position effects (vignette, distortion, lateral CA,
     * swirl, cat's eye, field softness) as in the whole frame; bloom and flare from the last full render. Call render()
     * first with the same settings.
     */
    fun renderCrop(lens: Lens, p: LensParams, phoneEq: Float, crop: Bitmap, frame: FloatArray, taps: Int, gain: Boolean = false): Frame = onGl {
        val t0 = System.nanoTime()
        // the crop takes bloom, glow, flare and stats from the last whole-frame render; after trim() (save, infograph
        // closed) they are gone - render the frame first (was a NullPointerException: "Zoom detail render failed: null")
        if (targets["bloom3"] == null || targets["prep"] == null || targets["stats"] == null) {
            val fi = image ?: error("no image")
            val fL = LensMath.uniforms(lens, p, phoneEq, max(fi.w, fi.h))
            pipeline("", fi, lens, p, fL, null, floatArrayOf(fi.w.toFloat(), fi.h.toFloat()), taps, 0, true)
            lastFinal = pipeFinal
        }
        val img = upload(crop)
        try {
            val w = crop.width; val hh = crop.height
            val fr = floatArrayOf(w / frame[2], hh / frame[3])
            val L = LensMath.uniforms(lens, p, phoneEq, Math.round(max(fr[0], fr[1])))
            val fin = pipeline("crop_", img, lens, p, L, frame, fr, taps, 192, false)
            val bmp = readback(fin, w, hh)
            if (gain) gainmapOf(pipeFinal!!, w, hh)?.let { withGainmap(bmp, it) }
            Frame(bmp, (System.nanoTime() - t0) / 1_000_000, L.cocK)
        } finally { del(img) }
    }

    /** prep -> tiles -> bokeh -> (bloom / flare) -> final for [img]; [frame] = null: the whole frame. Returns the final target. */
    private fun pipeline(key: String, img: Tex, lens: Lens, p: LensParams, L: LensMath.U, frame: FloatArray?, frameRes: FloatArray,
                         taps: Int, rows: Int, ownFlare: Boolean): Tex {
        val dep = depth!!; val gd = guide!!; val dm = depthMap!!
        val w = img.w; val hh = img.h
        val res = floatArrayOf(w.toFloat(), hh.toFloat())
        val fu = mapOf("uFrame" to (frame ?: floatArrayOf(0f, 0f, 1f, 1f)), "uFrameRes" to frameRes)
        val prep = target(key + "prep", w, hh, GL_RGBA16F, GL_LINEAR_MIPMAP_LINEAR)
        val pd = phoneDiff; val pg = phoneGuide
        pass("prep", prep, listOf("uImage" to img, "uDepth" to dep, "uDepth2" to dep, "uGuide" to gd, "uPhoneDiff" to (pd ?: img), "uPhoneGuide" to (pg ?: img), "uTapAB" to (tapTex ?: img)), mapOf("uTap" to floatArrayOf(p.tapGain, p.tapBase, p.tapFar, if (tapTex != null && p.tapGain != 0f) 1f else 0f),
            "uRes" to res, "uDepthRes" to floatArrayOf(dm.w.toFloat(), dm.h.toFloat()), "uDK" to dm.uDK * p.depthScale, "uEdge" to 80f * p.edges,
            "uSpatial" to 0.7f / (p.smooth * p.smooth), "uStride" to maxOf(1f, p.smooth * 1.5f), "uFarClip" to p.farClip, "uRange" to p.range,
            "uFieldSoft" to L.fieldPx, "uDiffPx" to L.diffPx,
            "uFocusD" to p.focusD, "uCocK" to L.cocK, "uMaxCoc" to L.maxCoc, "uHighlights" to p.highlights, "uExposure" to p.exposure + p.meterShift,
            "uStepM" to L.stepM, "uMinFocus" to L.minFocus,
            "uMatchInv" to (matchInv ?: IDENTITY3), "uMatchAmt" to (if (matchInv != null) 1f - p.colorMatch.coerceIn(0f, 1f) else 0f),
            "uPhoneAmt" to (if (pd != null) p.phoneLook else 0f), "uPhoneRes" to floatArrayOf((pd?.w ?: 1).toFloat(), (pd?.h ?: 1).toFloat()), "uPhoneCrop" to phoneCrop) + fu)
        mips(prep)

        val tw = ceil(w / 8.0).toInt(); val th = ceil(hh / 8.0).toInt()
        val t1 = target(key + "tile1", tw, th, GL_R16F, GL_NEAREST); val t2 = target(key + "tile2", tw, th, GL_R16F, GL_NEAREST)
        pass("tilemax", t1, listOf("uSrc" to prep), mapOf("uSrcRes" to res))
        val rad = ceil(L.maxCoc / 8f).toInt() + 1
        pass("dilate", t2, listOf("uSrc" to t1), mapOf("uRes" to floatArrayOf(tw.toFloat(), th.toFloat()), "uDir" to floatArrayOf(1f, 0f), "uRadius" to rad))
        pass("dilate", t1, listOf("uSrc" to t2), mapOf("uRes" to floatArrayOf(tw.toFloat(), th.toFloat()), "uDir" to floatArrayOf(0f, 1f), "uRadius" to rad))

        // the whole frame's bokeh is mipmapped: the FILTER ghost reads it, mirrored and defocused, also for crops
        val bok = target(key + "bokeh", w, hh, GL_RGBA16F, if (ownFlare) GL_LINEAR_MIPMAP_LINEAR else GL_LINEAR)
        pass("bokeh", bok, listOf("uSrc" to prep, "uTileMax" to t1), mapOf(
            "uRes" to res, "uTaps" to taps, "uSeed" to 1.7f, "uBlades" to p.blades, "uRot" to Math.toRadians(p.rot.toDouble()).toFloat(),
            "uRound" to L.round, "uCat" to L.cat, "uSwirl" to p.swirl, "uRim" to p.rim, "uDisp" to L.disp,
            "uOnion" to p.onion, "uApod" to p.apod, "uSqueeze" to p.squeeze, "uGrainA" to grainAreaPx(frameRes[0].toInt())) + fu + bokehShape(L), rows)

        if (ownFlare) {
            // flare sources at quarter resolution (sunstar spikes need it); the soft copies (ghosts, bloom, streak) on a
            // buffer of fixed size, 360 px on the long side, so their blur is the same share of the frame at any resolution
            val bw = ceil(w / 4.0).toInt(); val bh = ceil(hh / 4.0).toInt()
            val sk = 360f / max(w, hh); val sw = max(1, Math.round(w * sk)); val sh = max(1, Math.round(hh * sk))
            val b1 = target("bloom1", bw, bh, GL_RGBA16F, GL_LINEAR_MIPMAP_LINEAR)
            val b2 = target("bloom2", sw, sh, GL_RGBA16F, GL_LINEAR); val b3 = target("bloom3", sw, sh, GL_RGBA16F, GL_LINEAR)
            val bres = floatArrayOf(bw.toFloat(), bh.toFloat()); val sres = floatArrayOf(sw.toFloat(), sh.toFloat())
            mips(bok)
            pass("bright", b1, listOf("uSrc" to bok, "uSharp" to prep), mapOf("uRes" to bres))
            mips(b1)
            val lod = kotlin.math.log2(max(1f, bw.toFloat() / sw))
            pass("blur", b2, listOf("uSrc" to b1), mapOf("uRes" to sres, "uDir" to floatArrayOf(1f, 0f), "uLod" to lod, "uStep" to 1f))
            pass("blur", b3, listOf("uSrc" to b2), mapOf("uRes" to sres, "uDir" to floatArrayOf(0f, 1f), "uLod" to 0f, "uStep" to 1f))
            // the lens glow (BLOOM): the frame itself blurred on the same fixed buffer, sigma 1% and 2.5% of the long side
            val gB = target("glowB", sw, sh, GL_RGBA16F, GL_LINEAR)
            glowPasses(prep, max(w, hh), b2, target("glowA", sw, sh, GL_RGBA16F, GL_LINEAR), gB, sres)
            pass("stats", target("stats", 1, 1, GL_RGBA16F, GL_NEAREST), listOf("uSrc" to gB),
                mapOf("uVignette" to L.vignette, "uVigNat" to L.vigNat, "uAspect" to w.toFloat() / hh))
            // the light sources: connected bright regions of the bright pass (small read-back)
            sources = try { FlareSources.find(readFloats(b1, bw, bh), bw, bh) } catch (_: Throwable) { emptyList() }
            // ghosts are drawn per pixel in final.frag (ghostsFx): a quarter-res flare buffer upscaled them with stair-stepped rims
        }
        val b3 = targets["bloom3"]!!; val framePrep = targets["prep"]!!
        val ga = targets["glowA"]!!; val gb = targets["glowB"]!!; val frameBok = targets["bokeh"]!!; val frameBright = targets["bloom1"]!!

        val fin = target(key + "final", w, hh, GL_RGBA8, GL_NEAREST)
        val finTex = listOf("uBokeh" to bok, "uSrc" to prep, "uBloom" to b3, "uLut" to lutTex(p),
            "uLutBase" to Tex(if (linearSrc) luts.texture(FilmSim.PROVIA, true) else 0, 1024, 32),
            "uGrainTex" to (grain ?: img), "uFrameSrc" to framePrep, "uGlowA" to ga, "uGlowB" to gb, "uFrameBok" to frameBok, "uFrameBright" to frameBright, "uStats" to targets["stats"]!!)
        val finU = mapOf(
            "uAbs" to (if (linearSrc) 1f else 0f), "uSimAmt" to (if (p.sim > 0) p.simAmt else 0f), "uChrome" to p.chrome, "uChromeBlue" to p.chromeBlue,
            "uFlareAmt" to (if (lens.isNative) 0f else 1f), "uHaze" to p.haze, "uWarm" to p.warm, "uDistort" to L.distortK,
            "uRes" to res, "uLateral" to p.lateral, "uBloomAmt" to L.bloom, "uVignette" to L.vignette, "uVigNat" to L.vigNat,
            "uGrain" to p.filmGrain, "uSeed" to 3.1f) + accessoryUniforms(p, L) + noiseUniforms(frameRes[0].toInt(), p.photoGrain) + fu + lightUniforms(p, L, sources) + ghostUniforms(lens, p, L) + mapOf("uWhiteT" to whiteFor(p), "uGainOut" to 0f, "uHdrMax" to HDR_MAX)
        pass("final", fin, finTex, finU, rows)
        pipeFinal = Triple(finTex, finU, rows)
        return fin
    }

    /**
     * The mip chain of [t] (RGBA16F), each level the exact mean of the area it covers (mip.frag), at any size.
     * glGenerateMipmap halves odd sizes by dropping or resampling rows / columns, so a single bright pixel (a light
     * boosted ~70x for its bokeh disc) could be missing from the coarse levels the gather reads large discs from: a big
     * out-of-focus light kept 5% of its energy at 1080 x 810 and all of it at 1024 x 768. glGenerateMipmap here only
     * allocates the levels; a level can't be rendered while the texture is sampled (the attached level must lie in
     * [base, max], and sampling it would be a feedback loop), so each is made in a scratch texture with [t] limited to
     * the level above, then blitted into place.
     */
    private fun mips(t: Tex) {
        glBindTexture(GL_TEXTURE_2D, t.id); glGenerateMipmap(GL_TEXTURE_2D)
        val sw = max(1, t.w / 2); val sh = max(1, t.h / 2)
        val scr = target("mipScratch${sw}x$sh", sw, sh, GL_RGBA16F, GL_NEAREST)     // one per size: prep, bokeh and bright pass differ
        if (mipFb == 0) { val f = IntArray(1); glGenFramebuffers(1, f, 0); mipFb = f[0] }
        val p = progs["mip"]!!
        var w = t.w; var h = t.h; var k = 0
        while (w > 1 || h > 1) {
            val nw = max(1, w / 2); val nh = max(1, h / 2)
            glUseProgram(p); glBindFramebuffer(GL_FRAMEBUFFER, scr.fbo); glViewport(0, 0, nw, nh)
            glActiveTexture(GL_TEXTURE0); glBindTexture(GL_TEXTURE_2D, t.id); glUniform1i(glGetUniformLocation(p, "uSrc"), 0)
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_BASE_LEVEL, k); glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAX_LEVEL, k)
            glDrawArrays(GL_TRIANGLES, 0, 3)
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_BASE_LEVEL, 0); glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAX_LEVEL, 1000)
            glBindFramebuffer(GL_READ_FRAMEBUFFER, scr.fbo); glBindFramebuffer(GL_DRAW_FRAMEBUFFER, mipFb)
            glFramebufferTexture2D(GL_DRAW_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, t.id, k + 1)
            glBlitFramebuffer(0, 0, nw, nh, 0, 0, nw, nh, GL_COLOR_BUFFER_BIT, GL_NEAREST)
            glBindFramebuffer(GL_FRAMEBUFFER, 0)
            w = nw; h = nh; k++
        }
    }
    private var mipFb = 0

    /** The final pass' inputs of the last [render] (whole frame) and of the last [pipeline] run (frame or zoom crop). */
    private var lastFinal: Triple<List<Pair<String, Tex>>, Map<String, Any>, Int>? = null
    private var pipeFinal: Triple<List<Pair<String, Tex>>, Map<String, Any>, Int>? = null

    /**
     * ULTRA HDR gain map for the picture just rendered by [render] (same settings): the final pass again with uGainOut,
     * reusing every input of that render, read back and averaged 4 x 4 (the spec's 1/4-resolution gain map) into an
     * ALPHA_8 bitmap - log2(HDR / SDR) / log2(HDR_MAX). Null if nothing over white (no gain map worth writing).
     */
    fun renderGainmap(): Bitmap? = onGl {
        val fin = lastFinal ?: return@onGl null
        val w = image?.w ?: return@onGl null; val hh = image?.h ?: return@onGl null
        gainmapOf(fin, w, hh)
    }

    private fun gainmapOf(fin: Triple<List<Pair<String, Tex>>, Map<String, Any>, Int>, w: Int, hh: Int): Bitmap? {
        val (texs, u, rows) = fin
        val g = target("gainmap", w, hh, GL_RGBA8, GL_NEAREST)
        pass("final", g, texs, u + mapOf("uGainOut" to 1f), rows)
        val full = readback(g, w, hh)
        val gw = max(1, w / 4); val gh = max(1, hh / 4)
        // four rows at a time (a whole-frame IntArray is 50 MB of Java heap at 12 MP)
        val px = IntArray(w * 4)
        val a = ByteArray(gw * gh); var any = false
        for (y in 0 until gh) {
            val y0 = y * 4; val rr = min(4, hh - y0)
            full.getPixels(px, 0, w, 0, y0, w, rr)
            for (x in 0 until gw) {
                var sum = 0; var n = 0
                for (j in 0 until rr) for (i in 0 until 4) {
                    val xx = min(w - 1, x * 4 + i); sum += (px[j * w + xx] shr 16) and 255; n++
                }
                val v = (sum + n / 2) / n; if (v > 2) any = true
                a[y * gw + x] = v.toByte()
            }
        }
        full.recycle()
        if (!any) return null
        return Bitmap.createBitmap(gw, gh, Bitmap.Config.ALPHA_8).apply { copyPixelsFromBuffer(ByteBuffer.wrap(a)) }
    }

    /**
     * 10-bit output of the picture just rendered by [render]: the final pass again into a half-float target (uGainOut 2:
     * the SDR picture undithered, sRGB-encoded, and the HDR / SDR ratio in alpha), read back [STRIP] rows at a time as
     * RGBA floats and handed to [sink] (first row, row count, data). Returns false if there is nothing to render.
     */
    fun renderHdr16(sink: (y0: Int, rows: Int, data: java.nio.FloatBuffer) -> Unit): Boolean = onGl {
        val (texs, u, rows) = lastFinal ?: return@onGl false
        val w = image?.w ?: return@onGl false; val hh = image?.h ?: return@onGl false
        val t = target("hdr16", w, hh, GL_RGBA16F, GL_NEAREST)
        pass("final", t, texs, u + mapOf("uGainOut" to 2f), rows)
        val buf = ByteBuffer.allocateDirect(w * STRIP * 16).order(ByteOrder.nativeOrder())
        val fb = buf.asFloatBuffer()
        glBindFramebuffer(GL_FRAMEBUFFER, t.fbo)
        var y = 0
        while (y < hh) {
            val n = min(STRIP, hh - y)
            buf.clear()
            glReadPixels(0, y, w, n, GL_RGBA, GL_FLOAT, buf)
            val err = glGetError()
            check(err == GL_NO_ERROR) { "GL error 0x${Integer.toHexString(err)} reading the half-float picture" }
            fb.clear(); fb.limit(w * n * 4)
            sink(y, n, fb)
            y += n
        }
        glBindFramebuffer(GL_FRAMEBUFFER, 0)
        true
    }

    /** BLOOM's glow: [src] (mipmapped, long side [srcLong] px) blurred into [a] (sigma 1% of the long side) and [b] (2.5%)
     *  on the fixed-size soft buffers ([tmp], [a], [b] all [sres], long side 360). */
    private fun glowPasses(src: Tex, srcLong: Int, tmp: Tex, a: Tex, b: Tex, sres: FloatArray) {
        val lod = kotlin.math.log2(max(1f, srcLong / max(sres[0], sres[1])))
        pass("blur", tmp, listOf("uSrc" to src), mapOf("uRes" to sres, "uDir" to floatArrayOf(1f, 0f), "uLod" to lod, "uStep" to GLOW_STEP_A))
        pass("blur", a, listOf("uSrc" to tmp), mapOf("uRes" to sres, "uDir" to floatArrayOf(0f, 1f), "uLod" to 0f, "uStep" to GLOW_STEP_A))
        pass("blur", tmp, listOf("uSrc" to a), mapOf("uRes" to sres, "uDir" to floatArrayOf(1f, 0f), "uLod" to 0f, "uStep" to GLOW_STEP_B))
        pass("blur", b, listOf("uSrc" to tmp), mapOf("uRes" to sres, "uDir" to floatArrayOf(0f, 1f), "uLod" to 0f, "uStep" to GLOW_STEP_B))
    }

    /** Correlation area of the photo's luma grain in render pixels (the bokeh pass's grain bookkeeping). */
    private fun grainAreaPx(w: Int): Float {
        val srcPx = if (srcWidth > 0) srcWidth.toFloat() / w else 1f
        return maxOf(1f, 4f * Math.PI.toFloat() * noise.ySize * noise.ySize) / (srcPx * srcPx)
    }

    private fun noiseUniforms(w: Int, amt: Float): Map<String, Any> {
        val srcPx = if (srcWidth > 0) srcWidth.toFloat() / w else 1f
        val area = { s: Float -> maxOf(1f, 4f * Math.PI.toFloat() * s * s) }
        return mapOf("uNoiseAmt" to (if (grain != null) amt else 0f), "uNoiseY" to noise.y, "uNoiseC" to noise.c,
            "uSrcPx" to srcPx, "uGrainScale" to srcPx / GRAIN_N, "uGrainArea" to floatArrayOf(area(noise.ySize), area(noise.cSize)))
    }

    private fun readback(fin: Tex, w: Int, hh: Int): Bitmap {
        val buf = NativeMem.alloc(w * hh * 4, "readback")       // 50 MB at 12 MP: off the Java heap
        try {
            glBindFramebuffer(GL_FRAMEBUFFER, fin.fbo)
            glReadPixels(0, 0, w, hh, GL_RGBA, GL_UNSIGNED_BYTE, buf)
            val err = glGetError()
            check(err == GL_NO_ERROR) { "GL error 0x${Integer.toHexString(err)}" }
            return Bitmap.createBitmap(w, hh, Bitmap.Config.ARGB_8888).apply { buf.rewind(); copyPixelsFromBuffer(buf) }
        } finally { NativeMem.free(buf) }
    }

    companion object {
        /** HOOD and FILTER (see [Accessory]): filter ghost share, colour, defocus (2K, frame px) and veil; hood flag. */
        fun accessoryUniforms(p: LensParams, L: LensMath.U): Map<String, Any> = mapOf(
            "uFilterR" to Accessory.ghost(p.filter), "uFilterTint" to Accessory.tint(p.filter), "uFilterVeil" to Accessory.veil(p.filter),
            "uGhostBlur" to minOf(2f * L.cocK, L.maxCoc), "uHood" to p.hood.toFloat(), "uLightGain" to 72f * p.highlights)   // prep.frag: up to 1 + 12 + 60 for an isolated pinpoint
        /** blur.frag tap spacing for the glow on the 360 px buffer (sigma = 4 * step texels): 1% of the long side, then
         *  a second Gaussian on top of it to 2.5% (sqrt(9^2 - 3.6^2) = 8.25 texels). */
        /** Largest HDR / SDR ratio written into an Ultra HDR gain map (2 stops: bright lights and the highlights the
         *  shoulder compressed, without flattening the SDR picture's look). */
        const val HDR_MAX = 4f
        /** rows per half-float read-back strip (renderHdr16); even, so 4:2:0 chroma pairs never straddle strips */
        const val STRIP = 64

        /** Attach an Ultra HDR gain map ([gm]: ALPHA_8, log2(HDR / SDR) / log2(HDR_MAX)) to [b]; Android 14+, else nothing. */
        fun withGainmap(b: Bitmap, gm: Bitmap) {
            if (android.os.Build.VERSION.SDK_INT < 34) return
            val H = HDR_MAX
            b.gainmap = android.graphics.Gainmap(gm).apply {
                setRatioMin(1f, 1f, 1f); setRatioMax(H, H, H); setGamma(1f, 1f, 1f)
                setEpsilonSdr(0f, 0f, 0f); setEpsilonHdr(0f, 0f, 0f)
                setMinDisplayRatioForHdrTransition(1f); setDisplayRatioForFullHdr(H)
            }
        }
        const val GLOW_STEP_A = 0.9f
        const val GLOW_STEP_B = 2.06f
        private const val GRAIN_N = 512
        /** The bokeh pass' lens-shape uniforms from [LensMath.U]. */
        fun bokehShape(L: LensMath.U): Map<String, Any> = mapOf("uCatN" to L.catN, "uAstigPx" to L.astigPx, "uApodA" to L.apodA,
            "uDiffRim" to L.diffRim, "uSaC0" to L.saC0)

        /** The lens' ghosts and halo, drawn per pixel for each light in final.frag (ghostsFx). Coating: a single-layer
         *  coat reflects several times more than a multicoat (Zeiss), and purple. */
        fun ghostUniforms(lens: Lens, p: LensParams, L: LensMath.U): Map<String, Any> {
            val (gn, ga, gc) = FlareSources.ghosts(lens.id, Math.round(p.ghosts), p.halo, p.coat, p.fNumber, haloColor = lens.haloColor)
            return mapOf("uGhostN" to gn, "uGhost" to UArr(4, ga), "uGhostCol" to UArr(3, gc),
                "uGhostAmt" to p.flare * (1f + 3f * p.coat), "uHaloAmt" to (1f + 3f * p.coat),
                "uGhostShape" to floatArrayOf(p.blades, Math.toRadians(p.rot.toDouble()).toFloat(), L.round, L.fade))
        }

        /** Sunstar, streak and near-source glare per light (final.frag lightsFx). */
        fun lightUniforms(p: LensParams, L: LensMath.U, src: List<FlareSources.Src>): Map<String, Any> {
            val (sn, sa, sc) = FlareSources.uniforms(src)
            return mapOf("uLightN" to sn, "uLight" to UArr(4, sa), "uLightCol" to UArr(3, sc),
                "uStars" to L.starAmt, "uStarN" to L.starN, "uStarLen" to L.starLen,
                // spikes run at right angles to the blade edges: an even-bladed polygon's edges sit half a blade from its corners
                "uStarRot" to (Math.toRadians(p.rot.toDouble()) + (Math.round(p.blades).let { n -> if (n >= 4 && n % 2 == 0) Math.PI / n else 0.0 })).toFloat(),
                "uStreak" to p.streak)
        }
    }

    /** Free the big full-resolution targets after an export. */
    fun trim() = onGl { targets.values.forEach { del(it) }; targets.clear() }

    fun release() {
        onGl {
            targets.values.forEach { del(it) }; del(image); del(guide); del(depth); del(grain)
            EGL14.eglMakeCurrent(dpy, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            EGL14.eglDestroySurface(dpy, surf); EGL14.eglDestroyContext(dpy, eglCtx)
        }
        thread.quitSafely()
    }
}

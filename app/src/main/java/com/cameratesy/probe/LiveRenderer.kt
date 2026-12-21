package com.cameratesy.probe

import android.content.Context
import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES30.*
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors
import kotlin.math.ceil
import kotlin.math.max

/**
 * Live lens preview. Camera frames (OES) are copied into a GPU ring buffer at full frame rate; Depth Pro 2
 * runs on the NPU in the background (~10/s) on the newest frame. Every displayed frame is rendered through
 * the same lens pipeline as the editor, using
 *   - a display DELAY so the shown camera frame lines up in time with the depth maps, and
 *   - temporal INTERPOLATION between the two depth maps that bracket the displayed frame.
 * Auto delay = depth latency + half a depth interval (most frames then have depth on both sides).
 */
class LiveRenderer(
    private val ctx: Context,
    private val output: SurfaceTexture, private var outW: Int, private var outH: Int,
    @Volatile var rect: FloatArray,      // viewfinder rect in the window: x, top, w, h (px)
    private val onCameraSurface: (Surface) -> Unit,
) {
    // ---- state shared with the UI thread
    @Volatile var lens: Lens? = null
    @Volatile var params: LensParams = LensParams()
    @Volatile var phoneEq = 23f
    @Volatile var focusNorm = floatArrayOf(0.5f, 0.5f)
    @Volatile var enabled = true                 // lens processing on/off (off = passthrough)
    @Volatile var delayOverrideMs = -1f          // <0 = auto
    @Volatile var statsListener: ((String) -> Unit)? = null
    @Volatile var latestDepth: DepthEngine.DepthMap? = null; private set
    // lens-switch smoothing inputs (from the camera's per-frame metadata)
    @Volatile var zoom = 1f
    /** Share of the live frame at the clip point (any channel >= 250/255), for HDR+ exposure metering. */
    @Volatile var clipFrac = 0f
    /** Share of the live frame in deep shadow (every channel < 20/255): how much an HDR+ long frame has to lift. */
    @Volatile var darkFrac = 0f
    @Volatile var aeSettled = true
    /** Extra centre crop of the camera frame (a physical stream that does not apply the app's zoom itself). */
    @Volatile var previewCrop = 1f
    fun notifyLensSwitch() { if (sw == Sw.IDLE) smoother.notifySwitch() }

    // ---- Camera switch hand-over (the app closes one camera and opens another: the two can't stream at once).
    // The screen never shows the gap or the new camera's warm-up frames:
    //  1. from the tap, the picture plays at 40% speed (Handover.rate), banking old-camera frames in the ring (pre-roll, sized so the
    //     bank covers the expected gap); then the old camera closes,
    //  2. through the gap the banked frames keep playing at that speed (held on the last one if they run out),
    //  3. a new-camera frame is only accepted once its brightness is close to the old camera's and steady over
    //     consecutive frames (a camera's first frames after opening are black / far off), or after a timeout,
    //  4. then the frame on screen crossfades into the live new camera. The old depth maps stay in use (the new camera
    //     opens at the same view) until the first one computed on a new-camera frame replaces them.
    private enum class Sw { IDLE, PREROLL, GAP }
    @Volatile private var sw = Sw.IDLE
    private val ho = Handover()
    private val ringValid = BooleanArray(48)
    private var playT = 0L; private var lastTickNs = 0L
    private var swStart = 0L; private var gapStart = 0L; private var lastOldNs = 0L
    private var shownIdx = -1
    private var lumaLast = 0f
    private var dropDepthBefore = 0L
    private var swKind = 0                            // 0 another camera, 1 a new session on the same camera
    private var effDelayNs = 0.0
    private var lastDrawNs = 0L
    /** UI thread: the hand-over is done (new camera on screen), with timings for the log. */
    @Volatile var onSwitchDone: ((String) -> Unit)? = null

    /** Start a hand-over; returns (on [cb], UI side) how long to keep the old camera running (the pre-roll), in ms. */
    fun beginSwitch(kind: Int, cb: (Long) -> Unit) = h.post {
        val now = System.nanoTime()
        if (count == 0 || released) { cb(0L); return@post }
        sw = Sw.PREROLL; swStart = now; lastTickNs = now; swKind = kind
        lastOldNs = ringTime[(head - 1 + RING) % RING]
        playT = now - effDelayNs.toLong()
        // bank needed at the gap: rate * gap; banked by then: current delay + (1 - rate) * preroll
        val pre = ho.prerollNs(ho.gapEstimate(kind), effDelayNs)
        h.removeCallbacks(tick); h.post(tick)
        cb((pre / 1e6).toLong())
    }
    /** The old camera is about to close: frames from now on are the new camera's. */
    fun cameraClosing() = h.post {
        if (sw != Sw.PREROLL) return@post
        sw = Sw.GAP; gapStart = System.nanoTime(); ho.startGap(lumaLast)
    }
    private val tick = object : Runnable {
        override fun run() {
            if (released || sw == Sw.IDLE) return
            val now = System.nanoTime()
            if (now - swStart > 5_000_000_000L) { finishSwitch(now, "timeout"); return }
            playT = ho.advance(playT, now - lastTickNs); lastTickNs = now
            // the old camera frame for playT (never a new-camera frame; past the bank, the newest old one)
            for (i in 0 until RING) ringValid[i] = ring[i] != null
            val best = ho.pick(ringTime, ringValid, playT, lastOldNs)
            if (best >= 0) {
                shownIdx = best
                val p = params; val l = lens
                try { render(best, enabled && effectsOk && l != null && (!l.isNative || p.view != 0), p, l) } catch (_: Throwable) {}
            }
            h.postDelayed(this, 16)
        }
    }
    private fun finishSwitch(now: Long, why: String) {
        val prerollMs = ((if (gapStart > 0) gapStart else now) - swStart) / 1e6
        val gapMs = if (gapStart > 0) (now - gapStart) / 1e6 else 0.0
        val bankMs = (lastOldNs - playT).coerceAtLeast(0L) / 1e6
        if (gapStart > 0) ho.record(swKind, (now - gapStart).toDouble())
        // crossfade from the frame on screen into the live camera
        if (shownIdx >= 0) ring[shownIdx]?.let { shown ->
            val fz = frozen ?: newTex(RW, RH, GL_RGBA8, GL_LINEAR).also { frozen = it }
            pass("copy", fz.fbo, RW, RH, listOf("uSrc" to shown.id), mapOf("uRes" to floatArrayOf(RW.toFloat(), RH.toFloat()), "uFlipY" to 0f))
            frozenZoom = zoom; framesAfterSwitch = 0; fadeStartNs = now
        }
        sw = Sw.IDLE; gapStart = 0L; shownIdx = -1
        effDelayNs = 0.0
        dropDepthBefore = now
        h.removeCallbacks(tick)
        val info = String.format(java.util.Locale.US, "Camera hand-over (%s): pre-roll %.0f ms, gap %.0f ms (%s after %d new frames), bank left %.0f ms, next gap estimate %.0f ms",
            if (swKind == 0) "camera" else "session", prerollMs, gapMs, why, ho.newFrames, bankMs, ho.gapEstimate(swKind) / 1e6)
        onSwitchDone?.invoke(info)
    }

    /** Lens processing is on but no depth map has arrived yet (the viewfinder shows the plain camera image). */
    @Volatile var depthPending = false; private set
    /** Drop the depth maps (another camera: its view differs); the effect waits for this camera's first depth. */
    fun resetDepth() = h.post {
        for (d in depths) { glDeleteTextures(1, intArrayOf(d.tex.id), 0); if (d.tex.fbo != 0) glDeleteFramebuffers(1, intArrayOf(d.tex.fbo), 0) }
        depths.clear(); latestDepth = null
    }
    private val smoother = LensSwitchSmoother()
    private var frozen: Tex? = null
    private var frozenZoom = 1f
    private var framesAfterSwitch = -1
    private var fadeStartNs = 0L

    private val thread = HandlerThread("live-gl").apply { start() }
    private val h = Handler(thread.looper)
    private val depthExec = Executors.newSingleThreadExecutor { r -> Thread(r, "live-depth").apply { isDaemon = true } }
    private lateinit var dpy: EGLDisplay
    private lateinit var eglCtx: EGLContext
    private var winSurf: EGLSurface = EGL14.EGL_NO_SURFACE
    private var pbuf: EGLSurface = EGL14.EGL_NO_SURFACE
    private val progs = HashMap<String, Int>()
    private var oesTex = 0
    private lateinit var camST: SurfaceTexture
    private var camSurface: Surface? = null
    @Volatile private var released = false

    private class Tex(val id: Int, val w: Int, val h: Int, val fbo: Int = 0)
    private val targets = HashMap<String, Tex>()

    // ring buffer of upright camera frames
    private val RW = 720; private val RH = 960; private val RING = 48
    private val ring = arrayOfNulls<Tex>(RING)
    private val ringTime = LongArray(RING)     // arrival time (ns, System.nanoTime)
    private var head = 0; private var count = 0

    // recent depth maps (oldest first), uploaded as raw inverse depth so they can be blended
    private class DepthTex(val tex: Tex, val time: Long, val fOverW: Float, val map: DepthEngine.DepthMap)
    private val depths = ArrayDeque<DepthTex>()
    @Volatile private var depthBusy = false
    /** Without an NPU (depth on the CPU: Exynos, Tensor...) the next depth waits as long as the last one took, so the
     *  camera, the UI and the HDR merge keep half the CPU. */
    @Volatile private var nextDepthNs = 0L
    private var liveSources: List<FlareSources.Src> = emptyList()
    private var liveSrcAge = 0
    private val flareRead = GlRead(); private var flarePx = FloatArray(0)
    private val ATTACHMENT = intArrayOf(GL_COLOR_ATTACHMENT0); private val SCREEN = intArrayOf(GL_COLOR)
    private var latencyNs = 120e6; private var periodNs = 120e6; private var lastDepthDone = 0L
    private var frames = 0; private var lastStat = System.nanoTime()

    init { h.post { initGl() } }

    private fun initGl() {
        dpy = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val v = IntArray(2); EGL14.eglInitialize(dpy, v, 0, v, 1)
        val cfgs = arrayOfNulls<EGLConfig>(1); val n = IntArray(1)
        EGL14.eglChooseConfig(dpy, intArrayOf(EGL14.EGL_RENDERABLE_TYPE, 0x40, EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8, EGL14.EGL_NONE), 0, cfgs, 0, 1, n, 0)
        eglCtx = EGL14.eglCreateContext(dpy, cfgs[0], EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0)
        winSurf = EGL14.eglCreateWindowSurface(dpy, cfgs[0], output, intArrayOf(EGL14.EGL_NONE), 0)
        EGL14.eglMakeCurrent(dpy, winSurf, winSurf, eglCtx)
        EGL14.eglSwapInterval(dpy, 0)
        try { compile() } catch (t: Throwable) { CrashLog.record(ctx, t, "Viewfinder GL setup failed"); throw t }
        val t = IntArray(1); glGenTextures(1, t, 0); oesTex = t[0]
        glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex)
        glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_MIN_FILTER, GL_LINEAR)
        glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_MAG_FILTER, GL_LINEAR)
        camST = SurfaceTexture(oesTex).apply {
            setDefaultBufferSize(1440, 1080)
            setOnFrameAvailableListener({ onFrame() }, h)
        }
        camSurface = Surface(camST).also { onCameraSurface(it) }
    }

    private fun asset(name: String) = ctx.assets.open("shaders/$name").bufferedReader().readText()

    /** False when a lens-effect shader failed on this GPU: the viewfinder then runs as plain passthrough. */
    @Volatile var effectsOk = true; private set

    private fun compile() {
        fun sh(type: Int, src: String, name: String): Int {
            val s = glCreateShader(type); glShaderSource(s, src); glCompileShader(s)
            val ok = IntArray(1); glGetShaderiv(s, GL_COMPILE_STATUS, ok, 0)
            check(ok[0] != 0) { "shader $name: ${glGetShaderInfoLog(s)}" }; return s
        }
        val vs = sh(GL_VERTEX_SHADER, asset("fullscreen.vert"), "vert")
        // each program on its own: a lens-effect shader the GPU's compiler rejects is logged (with the compiler's
        // message) and turns the live effects off; only the passthrough programs the viewfinder needs are fatal
        val essential = setOf("copy_oes", "copy", "compose", "ambient")
        // a step still marked from the last run means the driver died natively inside it: skip the lens effects this time
        // (kept off for this app version: retrying would crash every other start)
        val ver = try { ctx.packageManager.getPackageInfo(ctx.packageName, 0).longVersionCode } catch (_: Throwable) { 0L }
        val sp = ctx.getSharedPreferences("crashlog", Context.MODE_PRIVATE)
        val died = CrashLog.lastGlStep(ctx)?.takeIf { it.startsWith("live shader") }
            ?: CrashLog.lastStep(ctx)?.takeIf { it.startsWith("the first viewfinder frames (lens effects on") }?.also { CrashLog.step(ctx, null) }
        if (died != null) {
            CrashLog.record(ctx, IllegalStateException("the app died natively during: $died"), "Live lens effects turned off for this version")
            CrashLog.glStep(ctx, null); sp.edit().putLong("effectsOffVersion", ver).commit()
        }
        if (sp.getLong("effectsOffVersion", -1L) == ver || Shared.safeMode) effectsOk = false
        for (n in listOf("copy_oes", "copy", "compose", "ambient", "prep", "tilemax", "dilate", "bokeh", "bright", "blur", "final", "depthviz", "stats", "mip", "area")) {
            if (!effectsOk && n !in essential) continue
            CrashLog.glStep(ctx, "live shader $n (version code $ver)")
            try {
                val p = glCreateProgram(); glAttachShader(p, vs); glAttachShader(p, sh(GL_FRAGMENT_SHADER, GlRenderer.source(ctx, n), n)); glLinkProgram(p)
                val ok = IntArray(1); glGetProgramiv(p, GL_LINK_STATUS, ok, 0); check(ok[0] != 0) { "link $n: ${glGetProgramInfoLog(p)}" }
                progs[n] = p
            } catch (t: Throwable) {
                CrashLog.record(ctx, t, "Live shader '$n' failed on this GPU (${glGetString(GL_RENDERER)} / ${glGetString(GL_VERSION)})")
                if (n in essential) { CrashLog.glStep(ctx, null); throw t }
                effectsOk = false
            }
        }
        CrashLog.glStep(ctx, null)
        if (!effectsOk) IllegalStateException("lens effects are off on this GPU for this version - see the crash log").let { e ->
            errorListener?.invoke(e) ?: run { pendingErr = e } }
        val vao = IntArray(1); glGenVertexArrays(1, vao, 0); glBindVertexArray(vao[0])
    }

    private val luts by lazy { FilmSim.Cache(ctx) }

    private fun newTex(w: Int, h: Int, fmt: Int, filter: Int, mag: Int = GL_LINEAR): Tex {
        val t = IntArray(1); glGenTextures(1, t, 0); glBindTexture(GL_TEXTURE_2D, t[0])
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, filter); glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, mag)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE); glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE)
        glTexStorage2D(GL_TEXTURE_2D, if (filter == GL_LINEAR_MIPMAP_LINEAR) GlRenderer.levels(w, h) else 1, fmt, w, h)   // [mips] fills the levels
        val fb = IntArray(1); glGenFramebuffers(1, fb, 0); glBindFramebuffer(GL_FRAMEBUFFER, fb[0])
        glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, t[0], 0)
        // defined contents from the start: the final pass samples the glow's buffers (times 0) also while they aren't drawn
        glClearColor(0f, 0f, 0f, 0f); glClear(GL_COLOR_BUFFER_BIT)
        return Tex(t[0], w, h, fb[0])
    }

    private fun target(key: String, w: Int, h: Int, fmt: Int, filter: Int) =
        targets.getOrPut(key) { newTex(w, h, fmt, filter) }

    private fun pass(name: String, fbo: Int, w: Int, h: Int, texs: List<Pair<String, Int>>, u: Map<String, Any>, oes: Int = 0) {
        val p = progs[name]!!
        glUseProgram(p); glBindFramebuffer(GL_FRAMEBUFFER, fbo); glViewport(0, 0, w, h)
        // every pixel is overwritten: without this a tiling GPU first loads the old picture into its tile memory
        glInvalidateFramebuffer(GL_FRAMEBUFFER, 1, if (fbo == 0) SCREEN else ATTACHMENT, 0)
        var unit = 0
        for ((n, id) in texs) { glActiveTexture(GL_TEXTURE0 + unit); glBindTexture(GL_TEXTURE_2D, id); glUniform1i(loc(p, n), unit); unit++ }
        if (oes != 0) { glActiveTexture(GL_TEXTURE0 + unit); glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oes); glUniform1i(loc(p, "uCam"), unit) }
        for ((n, v) in u) {
            val loc = loc(p, n); if (loc < 0) continue
            when (v) { is Int -> glUniform1i(loc, v); is Float -> glUniform1f(loc, v)
                is FloatArray -> when (v.size) { 16 -> glUniformMatrix4fv(loc, 1, false, v, 0); 4 -> glUniform4f(loc, v[0], v[1], v[2], v[3]); 3 -> glUniform3f(loc, v[0], v[1], v[2]); else -> glUniform2f(loc, v[0], v[1]) }
                is UArr -> if (v.n == 4) glUniform4fv(loc, v.v.size / 4, v.v, 0) else glUniform3fv(loc, v.v.size / 3, v.v, 0) }
        }
        glDrawArrays(GL_TRIANGLES, 0, 3)
    }

    private val locs = HashMap<Int, HashMap<String, Int>>()
    private fun loc(p: Int, n: String) = locs.getOrPut(p) { HashMap() }.getOrPut(n) { glGetUniformLocation(p, n) }

    // ------------------------------------------------------------------ per camera frame

    private val texM = FloatArray(16)
    private val thumbBuf = ByteBuffer.allocateDirect(LensSwitchSmoother.TW * LensSwitchSmoother.TH * 4).order(ByteOrder.nativeOrder())
    private val thumbBytes = ByteArray(LensSwitchSmoother.TW * LensSwitchSmoother.TH * 4)

    @Volatile private var pendingErr: Throwable? = null
    /** Told of live-preview errors; one raised before it was set (shader setup runs as the renderer is created) is passed on when it is. */
    @Volatile var errorListener: ((Throwable) -> Unit)? = null
        set(v) { field = v; pendingErr?.let { e -> pendingErr = null; v?.invoke(e) } }

    private var framesDone = 0
    private fun onFrame() {
        if (released) return
        // the first frames are where a GPU driver would fall over drawing a new shader: named in the log if it dies there
        if (framesDone == 0) CrashLog.step(ctx, "the first viewfinder frames (lens effects ${if (enabled && effectsOk) "on" else "off"})")
        if (++framesDone == 30) CrashLog.step(ctx, null)
        try { frame() } catch (t: Throwable) {
            CrashLog.record(ctx, t, "Live preview frame failed (LIVE turned off)")
            enabled = false
            errorListener?.invoke(t)
        }
    }

    private fun frame() {
        camST.updateTexImage(); camST.getTransformMatrix(texM)
        val pc = previewCrop
        if (pc > 1.001f) {   // crop the frame about its centre before the camera's own transform
            android.opengl.Matrix.translateM(texM, 0, 0.5f, 0.5f, 0f); android.opengl.Matrix.scaleM(texM, 0, 1f / pc, 1f / pc, 1f)
            android.opengl.Matrix.translateM(texM, 0, -0.5f, -0.5f, 0f)
        }
        val now = System.nanoTime()
        // 0) tiny thumbnail of the raw frame -> photometric + spatial alignment state
        val thumb = target("thumb", LensSwitchSmoother.TW, LensSwitchSmoother.TH, GL_RGBA8, GL_LINEAR)
        val anyTex = ring.firstOrNull { it != null }?.id ?: thumb.id
        pass("copy_oes", thumb.fbo, thumb.w, thumb.h, listOf("uOld" to anyTex), mapOf("uTexM" to texM,
            "uRes" to floatArrayOf(thumb.w.toFloat(), thumb.h.toFloat()), "uGain" to floatArrayOf(1f, 1f, 1f),
            "uShift" to floatArrayOf(0f, 0f), "uOldMix" to 0f, "uOldScale" to 1f), oesTex)
        thumbBuf.rewind(); glReadPixels(0, 0, thumb.w, thumb.h, GL_RGBA, GL_UNSIGNED_BYTE, thumbBuf)
        thumbBuf.rewind(); thumbBuf.get(thumbBytes)
        var clipped = 0; var dark = 0
        for (i in 0 until thumbBytes.size / 4) {
            val o = i * 4
            val r = thumbBytes[o].toInt() and 255; val g = thumbBytes[o + 1].toInt() and 255; val b = thumbBytes[o + 2].toInt() and 255
            if (r >= 250 || g >= 250 || b >= 250) clipped++
            if (r < 20 && g < 20 && b < 20) dark++
        }
        // (the clip share was counted but never stored: the HDR plan always saw 0% and never under-exposed)
        clipFrac = clipped.toFloat() / (thumbBytes.size / 4); darkFrac = dark.toFloat() / (thumbBytes.size / 4)
        var lsum = 0L
        for (i in 0 until thumbBytes.size / 4) { val o = i * 4; lsum += (thumbBytes[o].toInt() and 255) * 54 + (thumbBytes[o + 1].toInt() and 255) * 183 + (thumbBytes[o + 2].toInt() and 255) * 19 }
        val luma = lsum / (thumbBytes.size / 4 * 256f * 255f)
        if (sw == Sw.GAP) {
            // a new-camera frame: only its brightness is checked (not stored: the ring still holds the old frames playing out)
            ho.accept(luma, now - gapStart)?.let { finishSwitch(now, it) }
            return
        }
        lumaLast = luma
        if (sw == Sw.IDLE) smoother.update(thumbBytes, now)
        // 1) lens switch: freeze the last old-lens frame (it keeps following the zoom) and crossfade from it
        //    once the new lens' auto-exposure has settled (or after 8 frames), over 260 ms with smoothstep
        val prevIdx = (head - 1 + RING) % RING
        if (smoother.switchedThisFrame && count > 0) ring[prevIdx]?.let { prev ->
            val fz = frozen ?: newTex(RW, RH, GL_RGBA8, GL_LINEAR).also { frozen = it }
            pass("copy", fz.fbo, RW, RH, listOf("uSrc" to prev.id), mapOf("uRes" to floatArrayOf(RW.toFloat(), RH.toFloat()), "uFlipY" to 0f))
            frozenZoom = zoom; framesAfterSwitch = 0; fadeStartNs = 0L
        }
        var frozenAlpha = 0f
        if (framesAfterSwitch >= 0) {
            framesAfterSwitch++
            if (fadeStartNs == 0L && ((framesAfterSwitch >= 2 && aeSettled) || framesAfterSwitch >= 8)) fadeStartNs = now
            frozenAlpha = if (fadeStartNs == 0L) 1f else {
                val t = ((now - fadeStartNs) / 260e6f).coerceIn(0f, 1f); 1f - t * t * (3f - 2f * t)
            }
            if (fadeStartNs != 0L && frozenAlpha <= 0f) framesAfterSwitch = -1
        }
        val slot = ring[head] ?: newTex(RW, RH, GL_RGBA8, GL_LINEAR).also { ring[head] = it }
        pass("copy_oes", slot.fbo, RW, RH, listOf("uOld" to (frozen?.id ?: anyTex)), mapOf("uTexM" to texM,
            "uRes" to floatArrayOf(RW.toFloat(), RH.toFloat()), "uGain" to smoother.gain, "uShift" to smoother.shift,
            "uOldMix" to frozenAlpha, "uOldScale" to (zoom / frozenZoom)), oesTex)
        ringTime[head] = now
        val newest = head
        head = (head + 1) % RING; count = minOf(count + 1, RING)
        if (sw == Sw.PREROLL) { lastOldNs = now; return }      // banked for the play-out; the tick draws
        // 2) kick depth on the newest frame when the NPU is free
        val p = params; val l = lens
        val needDepth = enabled && effectsOk && l != null && (!l.isNative || p.view != 0)
        if (needDepth && !depthBusy && now >= nextDepthNs && DepthEngine.warmUp(ctx).isDone) requestDepth(slot, now)
        // 3) draw the delayed, depth-interpolated frame
        draw(now, needDepth, p, l)
        frames++
        if (now - lastStat > 1_000_000_000L) {
            val fps = frames * 1e9 / (now - lastStat); frames = 0; lastStat = now
            statsListener?.invoke(String.format("%.0f fps · depth %.0f ms · delay %.0f ms", fps, latencyNs / 1e6, currentDelayNs() / 1e6))
        }
    }

    private fun requestDepth(slot: Tex, t: Long) {
        depthBusy = true
        val small = target("depthIn", 480, 640, GL_RGBA8, GL_LINEAR)
        pass("copy", small.fbo, 480, 640, listOf("uSrc" to slot.id), mapOf("uRes" to floatArrayOf(480f, 640f), "uFlipY" to 0f))
        depthRead.start(small.fbo, 480, 640, GL_UNSIGNED_BYTE); depthReadT = t
        h.post(collectDepth)       // runs after this frame is drawn: the small copy is done by then
    }

    private val depthRead = GlRead(); private var depthReadT = 0L
    private val collectDepth = object : Runnable {
        override fun run() {
            if (released) return
            val bmp = depthRead.take { px -> Bitmap.createBitmap(480, 640, Bitmap.Config.ARGB_8888).apply { copyPixelsFromBuffer(px) } }
            if (bmp != null) estimateDepth(bmp, depthReadT) else if (depthRead.busy) h.postDelayed(this, 2) else depthBusy = false
        }
    }

    private fun estimateDepth(bmp: Bitmap, t: Long) {
        val eq = phoneEq; val ll = params.lowLight
        depthExec.execute {
            val d = try { DepthEngine.estimate(ctx, bmp, eq, ll) } catch (_: Throwable) { null }
            h.post {
                depthBusy = false
                val done = System.nanoTime()
                nextDepthNs = if (DepthEngine.backend == "NPU" || d == null) 0L else done + d.ms * 1_000_000L
                if (d == null || released) return@post
                latencyNs = latencyNs * 0.8 + (done - t) * 0.2
                if (lastDepthDone != 0L) periodNs = periodNs * 0.8 + (done - lastDepthDone) * 0.2
                lastDepthDone = done
                uploadDepth(d, t)
            }
        }
    }

    private fun uploadDepth(d: DepthEngine.DepthMap, t: Long) {
        val invMax = d.fOverW / d.uDK
        val raw = FloatArray(d.norm.size) { d.norm[it] * invMax }
        val reuse = if (depths.size >= 3) depths.removeFirst().tex else null
        val tex = if (reuse != null && reuse.w == d.w && reuse.h == d.h) reuse else {
            reuse?.let { glDeleteTextures(1, intArrayOf(it.id), 0); glDeleteFramebuffers(1, intArrayOf(it.fbo), 0) }
            newTex(d.w, d.h, GL_R16F, GL_LINEAR)
        }
        glBindTexture(GL_TEXTURE_2D, tex.id)
        val fb = ByteBuffer.allocateDirect(raw.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().put(raw).also { it.rewind() }
        glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, d.w, d.h, GL_RED, GL_FLOAT, fb)
        if (dropDepthBefore > 0L && t >= dropDepthBefore) {
            // first depth of the new camera: the old camera's maps (kept across the hand-over) go
            while (depths.isNotEmpty() && depths.first().time < dropDepthBefore) depths.removeFirst().tex.let { glDeleteTextures(1, intArrayOf(it.id), 0); glDeleteFramebuffers(1, intArrayOf(it.fbo), 0) }
            dropDepthBefore = 0L
        }
        depths.addLast(DepthTex(tex, t, d.fOverW, d))
        latestDepth = d
    }

    /** Mipmapped offscreen viewfinder (rect-sized); composed to the full window each frame. */
    private fun viewTarget(): Tex {
        val w = maxOf(16, rect[2].toInt()); val hh = maxOf(16, rect[3].toInt())
        targets["view"]?.let { if (it.w == w && it.h == hh) return it; glDeleteTextures(1, intArrayOf(it.id), 0); glDeleteFramebuffers(1, intArrayOf(it.fbo), 0) }
        return newTex(w, hh, GL_RGBA8, GL_LINEAR_MIPMAP_LINEAR).also { targets["view"] = it }
    }

    private var ambFlip = false

    /** The mip chain with each level the exact mean of the area it covers (see GlRenderer.mips: glGenerateMipmap lost
     *  big out-of-focus lights at odd sizes); glGenerateMipmap alone if the mip shader didn't compile on this GPU. */
    private fun mips(t: Tex) {
        val p = progs["mip"] ?: run { glBindTexture(GL_TEXTURE_2D, t.id); glGenerateMipmap(GL_TEXTURE_2D); return }
        val sw = max(1, t.w / 2); val sh = max(1, t.h / 2)
        val scr = target("mipScratch${sw}x$sh", sw, sh, GL_RGBA16F, GL_NEAREST)
        if (mipFb == 0) { val f = IntArray(1); glGenFramebuffers(1, f, 0); mipFb = f[0] }
        var w = t.w; var h = t.h; var k = 0
        while (w > 1 || h > 1) {
            val nw = max(1, w / 2); val nh = max(1, h / 2)
            glUseProgram(p); glBindFramebuffer(GL_FRAMEBUFFER, scr.fbo); glViewport(0, 0, nw, nh)
            glInvalidateFramebuffer(GL_FRAMEBUFFER, 1, ATTACHMENT, 0)
            glActiveTexture(GL_TEXTURE0); glBindTexture(GL_TEXTURE_2D, t.id); glUniform1i(loc(p, "uSrc"), 0)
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

    private fun present(view: Tex) {
        glBindTexture(GL_TEXTURE_2D, view.id); glGenerateMipmap(GL_TEXTURE_2D)
        // ambient colour field: 16x24 dominant colours, temporally smoothed (ping-pong)
        val aw = 16; val ah = 24
        val a = target("amb0", aw, ah, GL_RGBA8, GL_LINEAR); val b = target("amb1", aw, ah, GL_RGBA8, GL_LINEAR)
        val (dst, prev) = if (ambFlip) a to b else b to a; ambFlip = !ambFlip
        val lod = (Math.log((view.w / aw.toDouble())) / Math.log(2.0)).toFloat()
        pass("ambient", dst.fbo, aw, ah, listOf("uView" to view.id, "uPrev" to prev.id), mapOf(
            "uRes" to floatArrayOf(aw.toFloat(), ah.toFloat()), "uLod" to lod, "uMix" to 0.12f))
        pass("compose", 0, outW, outH, listOf("uView" to view.id, "uAmb" to dst.id), mapOf(
            "uRes" to floatArrayOf(outW.toFloat(), outH.toFloat()), "uRect" to rect, "uOpacity" to 0.8f))
        EGL14.eglSwapBuffers(dpy, winSurf)
    }

    fun currentDelayNs(): Double =
        if (delayOverrideMs >= 0f) delayOverrideMs * 1e6 else (latencyNs + 0.5 * periodNs).coerceIn(0.0, 250e6)

    private fun draw(now: Long, useDepth: Boolean, p: LensParams, l: Lens?) {
        EGL14.eglMakeCurrent(dpy, winSurf, winSurf, eglCtx)
        // pick the ring frame closest to (now - delay)
        // effective delay: held through a camera switch's play-out; drops at once (a cut forward), grows back slowly
        // (30% slower playback) so the picture never jumps back in time
        val dtNs = if (lastDrawNs == 0L) 0.0 else (now - lastDrawNs).toDouble(); lastDrawNs = now
        val target = if (useDepth && depths.isNotEmpty()) currentDelayNs() else 0.0
        effDelayNs = if (target <= effDelayNs) target else minOf(target, effDelayNs + dtNs * 0.3)
        val td = now - effDelayNs.toLong()
        var best = (head - 1 + RING) % RING; var bestErr = Long.MAX_VALUE
        for (k in 0 until count) {
            val i = (head - 1 - k + RING) % RING
            val e = kotlin.math.abs(ringTime[i] - td)
            if (e < bestErr) { bestErr = e; best = i }
        }
        render(best, useDepth, p, l)
    }

    /** The lens pipeline on ring frame [idx], presented. */
    private fun render(idx: Int, useDepth: Boolean, p: LensParams, l: Lens?) {
        EGL14.eglMakeCurrent(dpy, winSurf, winSurf, eglCtx)
        val frame = ring[idx] ?: return
        val ft = ringTime[idx]
        depthPending = useDepth && l != null && depths.isEmpty()
        if (!useDepth || depths.isEmpty() || l == null) {
            val v = viewTarget()
            // no lens processing (Native, or effects off): a plain copy - with the EV dial's exposure, which otherwise
            // only the lens pipeline (prep.frag) applied, so with Native it did nothing on the viewfinder
            pass("copy", v.fbo, v.w, v.h, listOf("uSrc" to frame.id), mapOf("uRes" to floatArrayOf(v.w.toFloat(), v.h.toFloat()), "uFlipY" to 0f, "uExposure" to p.exposure))
            present(v); return
        }
        // depth maps bracketing the frame time -> blend weight
        var a = depths.first(); var b = depths.first(); var w = 0f
        for (dt in depths) { if (dt.time <= ft) a = dt }
        val after = depths.firstOrNull { it.time > ft }
        if (after != null && after !== a && after.time > a.time) { b = after; w = ((ft - a.time).toFloat() / (after.time - a.time)).coerceIn(0f, 1f) }
        else { b = a; if (a.time > ft) w = 0f }
        val dm = (if (w > 0.5f) b else a).map
        val focusD = dm.metersAt(focusNorm[0], focusNorm[1]) * p.depthScale
        val pp = p.copy(focusD = focusD)
        val res = floatArrayOf(RW.toFloat(), RH.toFloat())
        val dres = floatArrayOf(a.tex.w.toFloat(), a.tex.h.toFloat())
        val uDK = a.fOverW * pp.depthScale

        if (pp.view != 0) {
            val v = viewTarget()
            pass("depthviz", v.fbo, v.w, v.h, listOf("uImage" to frame.id, "uDepth" to a.tex.id, "uGuide" to frame.id), mapOf(
                "uRes" to floatArrayOf(v.w.toFloat(), v.h.toFloat()), "uDepthRes" to dres, "uEdge" to 80f * pp.edges,
                "uSpatial" to 0.7f / (pp.smooth * pp.smooth), "uStride" to maxOf(1f, pp.smooth * 1.5f), "uDK" to uDK,
                "uFocusD" to focusD, "uRange" to pp.range, "uFarClip" to pp.farClip, "uMix" to (if (pp.view == 1) 1f else 0.55f),
                "uLo" to 0f, "uHi" to 1f, "uFlipY" to 0f))
            present(v); return
        }
        val L = LensMath.uniforms(l, pp, phoneEq, max(RW, RH))
        val prep = target("prep", RW, RH, GL_RGBA16F, GL_LINEAR_MIPMAP_LINEAR)
        pass("prep", prep.fbo, RW, RH, listOf("uImage" to frame.id, "uDepth" to a.tex.id, "uDepth2" to b.tex.id, "uGuide" to frame.id), mapOf(
            "uRes" to res, "uDepthRes" to dres, "uDK" to uDK, "uDepthMix" to w, "uFocusD" to focusD, "uCocK" to L.cocK, "uMaxCoc" to L.maxCoc,
            "uStepM" to L.stepM, "uMinFocus" to L.minFocus,
            "uHighlights" to pp.highlights, "uExposure" to pp.exposure, "uEdge" to 80f * pp.edges, "uSpatial" to 0.7f / (pp.smooth * pp.smooth),
            "uStride" to maxOf(1f, pp.smooth * 1.5f), "uFarClip" to pp.farClip, "uRange" to pp.range,
            "uFieldSoft" to L.fieldPx, "uDiffPx" to L.diffPx))
        mips(prep)
        val tw = ceil(RW / 8.0).toInt(); val th = ceil(RH / 8.0).toInt()
        val t1 = target("tile1", tw, th, GL_R16F, GL_NEAREST); val t2 = target("tile2", tw, th, GL_R16F, GL_NEAREST)
        pass("tilemax", t1.fbo, tw, th, listOf("uSrc" to prep.id), mapOf("uSrcRes" to res))
        val rad = ceil(L.maxCoc / 8f).toInt() + 1
        pass("dilate", t2.fbo, tw, th, listOf("uSrc" to t1.id), mapOf("uRes" to floatArrayOf(tw.toFloat(), th.toFloat()), "uDir" to floatArrayOf(1f, 0f), "uRadius" to rad))
        pass("dilate", t1.fbo, tw, th, listOf("uSrc" to t2.id), mapOf("uRes" to floatArrayOf(tw.toFloat(), th.toFloat()), "uDir" to floatArrayOf(0f, 1f), "uRadius" to rad))
        val bok = target("bokeh", RW, RH, GL_RGBA16F, GL_LINEAR_MIPMAP_LINEAR)   // mipmapped for the FILTER ghost
        val shape = mapOf<String, Any>(
            "uFrameRes" to res, "uTaps" to 64, "uSeed" to 1.7f, "uBlades" to pp.blades, "uRot" to Math.toRadians(pp.rot.toDouble()).toFloat(),
            "uRound" to L.round, "uCat" to L.cat, "uSwirl" to pp.swirl, "uRim" to pp.rim, "uDisp" to L.disp,
            "uOnion" to pp.onion, "uApod" to pp.apod, "uSqueeze" to pp.squeeze) + GlRenderer.bokehShape(L)
        // the disc's area share over the field (with astigmatism the gather works it out itself)
        val area = target("area", GlRenderer.AREA_W, GlRenderer.AREA_H, GL_RGBA16F, GL_LINEAR)
        if (L.astigPx <= 0f) pass("area", area.fbo, area.w, area.h, emptyList(), shape + mapOf("uRes" to floatArrayOf(area.w.toFloat(), area.h.toFloat())))
        pass("bokeh", bok.fbo, RW, RH, listOf("uSrc" to prep.id, "uTileMax" to t1.id, "uArea" to area.id), shape + mapOf("uRes" to res))
        // what the final pass reads of these depends on the lens: only that is drawn
        val flare = GlRenderer.flareFx(pp); val filter = Accessory.ghost(pp.filter) > 0f; val bloom = L.bloom > 0f
        val bw = ceil(RW / 4.0).toInt(); val bh = ceil(RH / 4.0).toInt()
        val b1 = target("bloom1", bw, bh, GL_RGBA16F, GL_LINEAR)
        val bres = floatArrayOf(bw.toFloat(), bh.toFloat())
        if (filter) mips(bok)
        if (bloom || flare || filter) pass("bright", b1.fbo, bw, bh, listOf("uSrc" to bok.id, "uSharp" to prep.id), mapOf("uRes" to bres))
        // soft copies (bloom, ghosts) and the lens glow on a buffer 360 px on the long side, as GlRenderer: their blur is
        // then the same share of the frame as in the editor and the saved photo (on the quarter-res 180 x 240 buffer it
        // was 1.5x wider)
        val sk = 360f / max(RW, RH); val sw = Math.round(RW * sk); val sh = Math.round(RH * sk); val sres = floatArrayOf(sw.toFloat(), sh.toFloat())
        val b2 = target("bloom2", sw, sh, GL_RGBA16F, GL_LINEAR); val b3 = target("bloom3", sw, sh, GL_RGBA16F, GL_LINEAR)
        if (bloom) {
            pass("blur", b2.fbo, sw, sh, listOf("uSrc" to b1.id), mapOf("uRes" to sres, "uDir" to floatArrayOf(1f, 0f), "uLod" to 0f, "uStep" to 1f))
            pass("blur", b3.fbo, sw, sh, listOf("uSrc" to b2.id), mapOf("uRes" to sres, "uDir" to floatArrayOf(0f, 1f), "uLod" to 0f, "uStep" to 1f))
        }
        val ga = target("glowA", sw, sh, GL_RGBA16F, GL_LINEAR); val gb = target("glowB", sw, sh, GL_RGBA16F, GL_LINEAR)
        if (bloom || pp.haze > 0f || filter) {
            val glod = kotlin.math.log2(max(1f, max(RW, RH) / 360f))
            pass("blur", b2.fbo, sw, sh, listOf("uSrc" to prep.id), mapOf("uRes" to sres, "uDir" to floatArrayOf(1f, 0f), "uLod" to glod, "uStep" to GlRenderer.GLOW_STEP_A))
            pass("blur", ga.fbo, sw, sh, listOf("uSrc" to b2.id), mapOf("uRes" to sres, "uDir" to floatArrayOf(0f, 1f), "uLod" to 0f, "uStep" to GlRenderer.GLOW_STEP_A))
            pass("blur", b2.fbo, sw, sh, listOf("uSrc" to ga.id), mapOf("uRes" to sres, "uDir" to floatArrayOf(1f, 0f), "uLod" to 0f, "uStep" to GlRenderer.GLOW_STEP_B))
            pass("blur", gb.fbo, sw, sh, listOf("uSrc" to b2.id), mapOf("uRes" to sres, "uDir" to floatArrayOf(0f, 1f), "uLod" to 0f, "uStep" to GlRenderer.GLOW_STEP_B))
        }
        val stats = target("stats", 1, 1, GL_RGBA16F, GL_NEAREST)
        if (pp.haze > 0f || filter) pass("stats", stats.fbo, 1, 1, listOf("uSrc" to gb.id), mapOf("uVignette" to L.vignette, "uVigNat" to L.vigNat, "uAspect" to RW.toFloat() / RH))
        // light sources for the flare: the bright pass read back every 4th frame (they move slowly) and searched when the
        // next frame comes, so nothing waits for the GPU
        flareRead.take { px ->
            val f = flarePx.takeIf { it.size == bw * bh * 4 } ?: FloatArray(bw * bh * 4).also { flarePx = it }
            px.asFloatBuffer().get(f); liveSources = try { FlareSources.find(f, bw, bh) } catch (_: Throwable) { emptyList() }
        }
        if (!flare) liveSources = emptyList()
        else if (liveSrcAge++ % 4 == 0 && !flareRead.busy) flareRead.start(b1.fbo, bw, bh, GL_FLOAT)
        val v = viewTarget()
        pass("final", v.fbo, v.w, v.h, listOf("uBokeh" to bok.id, "uSrc" to prep.id, "uBloom" to b3.id, "uLut" to (if (pp.sim > 0) luts.texture(pp.sim) else 0), "uFrameSrc" to prep.id, "uGlowA" to ga.id, "uGlowB" to gb.id, "uFrameBok" to bok.id, "uFrameBright" to b1.id, "uStats" to stats.id), mapOf(
            "uSimAmt" to (if (pp.sim > 0) pp.simAmt else 0f), "uChrome" to pp.chrome, "uChromeBlue" to pp.chromeBlue,
            "uFlareAmt" to (if (l.isNative) 0f else 1f), "uHaze" to pp.haze, "uWarm" to pp.warm, "uDistort" to L.distortK,
            "uRes" to floatArrayOf(v.w.toFloat(), v.h.toFloat()), "uLateral" to pp.lateral, "uBloomAmt" to L.bloom,
            "uVignette" to L.vignette, "uVigNat" to L.vigNat, "uGrain" to 0f, "uSeed" to 3.1f, "uFlipY" to 0f) + GlRenderer.lightUniforms(pp, L, liveSources) + GlRenderer.accessoryUniforms(pp, L) + GlRenderer.ghostUniforms(l, pp, L))
        present(v)
    }

    fun resize(nw: Int, nh: Int) { h.post { outW = nw; outH = nh } }

    fun release() {
        released = true
        h.post {
            try {
                camSurface?.release(); camST.release()
                EGL14.eglMakeCurrent(dpy, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                EGL14.eglDestroySurface(dpy, winSurf); EGL14.eglDestroyContext(dpy, eglCtx)
            } catch (_: Throwable) {}
            thread.quitSafely()
        }
        depthExec.shutdown()
    }
}

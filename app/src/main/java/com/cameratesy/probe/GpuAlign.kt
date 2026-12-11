package com.cameratesy.probe

import android.opengl.GLES30.*
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.max

/**
 * BURST ALIGNMENT ON THE GPU: [BurstAlign]'s pyramid block matching and inverse-compositional Lucas-Kanade as OpenGL
 * ES 3.0 fragment passes (assets/shaders/align; tools/harness/align.html runs the same files in WebGL2 against the CPU
 * aligner). Lives in [GpuMerge]'s context (same thread) and reads the burst from its raw texture array - frames are
 * uploaded once. The CPU gets the finished flow (a few hundred x a few hundred tiles) for the rigid check and the
 * merge's flow texture, and two small read-backs per frame (half-size grey for the brightness match, row sums for
 * sharpness).
 */
class GpuAlign(src: (String) -> String, private val rawTex: Int, private val w: Int, private val h: Int,
               private val black: FloatArray, private val white: Float) : AutoCloseable {

    val qw = w / 2; val qh = h / 2
    private val progs = HashMap<String, Int>()
    private val fbo: Int
    private val texs = HashSet<Int>()

    class T(val id: Int, val w: Int, val h: Int)
    /** A flow on the GPU: [tx] x [ty] tiles of [ts] px every [stride] px. */
    class FlowT(val t: T, val tx: Int, val ty: Int, val ts: Int, val stride: Int)
    class Ref(val cfg: BurstAlign.Config, val img: List<T>, val grad: List<T>, val hess: List<T>)

    init {
        val vs = src("fullscreen.vert"); val common = src("align/common.glsl")
        for (n in PASSES) {
            val p = glCreateProgram()
            for ((type, s) in listOf(GL_VERTEX_SHADER to vs, GL_FRAGMENT_SHADER to "#version 300 es\n$common\n${src("align/$n.frag")}")) {
                val sh = glCreateShader(type); glShaderSource(sh, s); glCompileShader(sh)
                val ok = IntArray(1); glGetShaderiv(sh, GL_COMPILE_STATUS, ok, 0)
                check(ok[0] != 0) { "align/$n: ${glGetShaderInfoLog(sh)}" }
                glAttachShader(p, sh); glDeleteShader(sh)
            }
            glLinkProgram(p)
            val ok = IntArray(1); glGetProgramiv(p, GL_LINK_STATUS, ok, 0)
            check(ok[0] != 0) { "align/$n link: ${glGetProgramInfoLog(p)}" }
            progs[n] = p
        }
        fbo = IntArray(1).also { glGenFramebuffers(1, it, 0) }[0]
    }

    private fun glErr(where: String) { val e = glGetError(); check(e == GL_NO_ERROR) { "GL error 0x${Integer.toHexString(e)} at $where" } }

    fun tex(tw: Int, th: Int, fmt: Int): T {
        val t = IntArray(1).also { glGenTextures(1, it, 0) }[0]; texs += t
        glBindTexture(GL_TEXTURE_2D, t); glTexStorage2D(GL_TEXTURE_2D, 1, fmt, tw, th)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST); glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE); glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE)
        return T(t, tw, th)
    }
    fun del(t: T?) { if (t != null && texs.remove(t.id)) glDeleteTextures(1, intArrayOf(t.id), 0) }
    fun del(f: FlowT?) = del(f?.t)
    fun del(r: Ref?) { r ?: return; r.img.forEach { del(it) }; r.grad.forEach { del(it) }; r.hess.forEach { del(it) } }

    private fun loc(p: Int, n: String) = glGetUniformLocation(p, n)

    /** One pass into [out]; [texs] (uniform name, texture) on units 0.. (the raw array on unit 7). */
    private fun draw(name: String, out: T, texs: List<Pair<String, T>> = emptyList(), set: (Int) -> Unit = {}) {
        val p = progs.getValue(name)
        glBindFramebuffer(GL_FRAMEBUFFER, fbo)
        glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, out.id, 0)
        glDrawBuffers(1, intArrayOf(GL_COLOR_ATTACHMENT0), 0)
        val st = glCheckFramebufferStatus(GL_FRAMEBUFFER)
        check(st == GL_FRAMEBUFFER_COMPLETE) { "align/$name target incomplete 0x${Integer.toHexString(st)}" }
        glViewport(0, 0, out.w, out.h); glUseProgram(p)
        texs.forEachIndexed { i, (n, t) -> glActiveTexture(GL_TEXTURE0 + i); glBindTexture(GL_TEXTURE_2D, t.id); glUniform1i(loc(p, n), i) }
        set(p)
        glDrawArrays(GL_TRIANGLES, 0, 3)
        glErr("align/$name")
    }

    private fun readRgba(t: T): FloatArray {
        glBindFramebuffer(GL_FRAMEBUFFER, fbo); glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, t.id, 0)
        glReadBuffer(GL_COLOR_ATTACHMENT0)
        val b = ByteBuffer.allocateDirect(t.w * t.h * 16).order(ByteOrder.nativeOrder())
        glReadPixels(0, 0, t.w, t.h, GL_RGBA, GL_FLOAT, b); glErr("align read")
        return FloatArray(t.w * t.h * 4).also { b.asFloatBuffer().get(it) }
    }

    /** Grey of frame [layer] (qw x qh, BurstAlign.grey), brightness x [gain] (at most 1) when [apply]. */
    fun grey(layer: Int, gain: Float = 1f, apply: Boolean = false): T {
        val g0 = tex(qw, qh, GL_R32F)
        draw("grey", g0) { p ->
            glActiveTexture(GL_TEXTURE7); glBindTexture(GL_TEXTURE_2D_ARRAY, rawTex); glUniform1i(loc(p, "uRaw"), 7)
            glUniform1i(loc(p, "uLayer"), layer)
            glUniform4f(loc(p, "uBlack"), black[0], black[1], black[2], black[3])
            val k = FloatArray(4) { 0.25f / max(1f, white - black[it]) }
            glUniform4f(loc(p, "uK"), k[0], k[1], k[2], k[3])
        }
        val g = tex(qw, qh, GL_R32F)
        draw("blur121", g, listOf("uSrc" to g0)) { p -> glUniform2i(loc(p, "uN"), qw, qh); glUniform1f(loc(p, "uGain"), gain); glUniform1i(loc(p, "uApply"), if (apply) 1 else 0) }
        del(g0)
        return g
    }

    /** A copy of [src] limited to [c] (align/clamp.frag). */
    fun clamped(src: T, c: Float): T {
        val o = tex(src.w, src.h, GL_R32F)
        draw("clamp", o, listOf("uSrc" to src)) { p -> glUniform1f(loc(p, "uC"), c) }
        return o
    }

    /** Half-size grey for the brightness match (BurstAlign.gain on it: a median of mid-tones, size hardly matters). */
    fun half(g: T): BurstAlign.Plane {
        val d = tex((g.w + 1) / 2, (g.h + 1) / 2, GL_R32F)
        draw("down2", d, listOf("uSrc" to g)) { p -> glUniform2i(loc(p, "uN"), g.w, g.h) }
        val a = readRgba(d); del(d)
        return BurstAlign.Plane(d.w, d.h, FloatArray(d.w * d.h) { a[it * 4] })
    }

    /** BurstAlign.sharpness: mean squared gradient (row sums on the GPU). */
    fun sharpness(g: T): Double {
        val r = tex(1, g.h, GL_R32F)
        draw("sharp", r, listOf("uSrc" to g)) { p -> glUniform2i(loc(p, "uN"), g.w, g.h) }
        val a = readRgba(r); del(r)
        var s = 0.0; for (y in 0 until g.h) s += a[y * 4]
        return s / (g.w.toDouble() * g.h)
    }

    private fun down(s: T, f: Int): T {
        var p = s; var r = f; var own = false
        while (r > 1) {
            val d = tex((p.w + 1) / 2, (p.h + 1) / 2, GL_R32F); val src = p
            draw("down2", d, listOf("uSrc" to src)) { pp -> glUniform2i(loc(pp, "uN"), src.w, src.h) }
            if (own) del(src)
            p = d; own = true; r = r shr 1
        }
        return p
    }

    private fun levels(grey: T, cfg: BurstAlign.Config): List<T> {
        val l = arrayListOf(grey); for (f in cfg.factors) l += down(l.last(), f); return l
    }

    /** The reference's pyramid, gradients and per-tile Hessians (BurstAlign.reference). Owns [grey]. */
    fun reference(grey: T, cfg: BurstAlign.Config): Ref {
        val img = levels(grey, cfg)
        val grad = ArrayList<T>(); val hess = ArrayList<T>()
        img.forEachIndexed { lv, im ->
            val g = tex(im.w, im.h, GL_RG32F)
            draw("grad", g, listOf("uSrc" to im)) { p -> glUniform2i(loc(p, "uN"), im.w, im.h) }
            val ts = cfg.tiles[lv]
            val hs = tex(max(1, im.w / ts), max(1, im.h / ts), GL_RGBA32F)
            draw("hess", hs, listOf("uGrad" to g)) { p -> glUniform1i(loc(p, "uTs"), ts) }
            grad += g; hess += hs
        }
        return Ref(cfg, img, grad, hess)
    }

    @Volatile var priorUsed = 0; private set

    private fun blockMatch(ref: T, mov: T, init: FlowT, ts: Int, r: Int, l2: Boolean): FlowT {
        val tx = ref.w / ts; val ty = ref.h / ts
        require(init.tx == tx && init.ty == ty)
        val o = tex(tx, ty, GL_RGBA32F)
        draw("bm", o, listOf("uRef" to ref, "uMov" to mov, "uInit" to init.t)) { p ->
            glUniform2i(loc(p, "uMovN"), mov.w, mov.h); glUniform1i(loc(p, "uTs"), ts); glUniform1i(loc(p, "uR"), r); glUniform1i(loc(p, "uL2"), if (l2) 1 else 0)
        }
        return FlowT(o, tx, ty, ts, ts)
    }

    private fun ica(ref: Ref, lv: Int, mov: T, flow: FlowT, n: Int): FlowT {
        var f = flow
        repeat(n) {
            val o = tex(f.tx, f.ty, GL_RGBA32F); val cur = f
            draw("ica", o, listOf("uRef" to ref.img[lv], "uGrad" to ref.grad[lv], "uHess" to ref.hess[lv], "uMov" to mov, "uFlow" to cur.t)) { p ->
                glUniform2i(loc(p, "uMovN"), mov.w, mov.h); glUniform1i(loc(p, "uTs"), cur.ts)
            }
            del(cur); f = FlowT(o, cur.tx, cur.ty, cur.ts, cur.stride)
        }
        return f
    }

    private fun transfer(src: FlowT, ref: T, mov: T, ts: Int, stride: Int, ratio: Float, scale: Float, off: Float, tx: Int, ty: Int): FlowT {
        val o = tex(tx, ty, GL_RGBA32F)
        draw("transfer", o, listOf("uSrc" to src.t, "uRef" to ref, "uMov" to mov)) { p ->
            glUniform2i(loc(p, "uSrcN"), src.tx, src.ty); glUniform2i(loc(p, "uRefN"), ref.w, ref.h); glUniform2i(loc(p, "uMovN"), mov.w, mov.h)
            glUniform1i(loc(p, "uTs"), ts); glUniform1i(loc(p, "uStride"), stride)
            glUniform1f(loc(p, "uRatio"), ratio); glUniform1f(loc(p, "uScale"), scale); glUniform1f(loc(p, "uOff"), off)
        }
        return FlowT(o, tx, ty, ts, stride)
    }

    private fun upload(tx: Int, ty: Int, dx: FloatArray, dy: FloatArray): T {
        val t = tex(tx, ty, GL_RGBA32F)
        val a = FloatArray(tx * ty * 4); for (i in 0 until tx * ty) { a[i * 4] = dx[i]; a[i * 4 + 1] = dy[i] }
        glBindTexture(GL_TEXTURE_2D, t.id); glPixelStorei(GL_UNPACK_ALIGNMENT, 4)
        glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, tx, ty, GL_RGBA, GL_FLOAT, ByteBuffer.allocateDirect(a.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().put(a).also { it.position(0) })
        return t
    }

    /**
     * Flow of [movGrey] against [ref] (BurstAlign.align, same steps and parameters): 16 x 16 tiles every 8 grey px,
     * 3x3 median filtered, read back. [prior]: the gyroscope's expected flow at the coarsest level (searched as well,
     * the better match kept). Owns [movGrey].
     */
    fun align(ref: Ref, movGrey: T, prior: ((Float, Float) -> FloatArray)? = null): BurstAlign.Flow {
        val cfg = ref.cfg
        val mov = levels(movGrey, cfg)
        val top = mov.size - 1
        val ts0 = cfg.tiles[top]
        var flow = FlowT(upload(ref.img[top].w / ts0, ref.img[top].h / ts0, FloatArray((ref.img[top].w / ts0) * (ref.img[top].h / ts0)), FloatArray((ref.img[top].w / ts0) * (ref.img[top].h / ts0))),
            ref.img[top].w / ts0, ref.img[top].h / ts0, ts0, ts0)
        var lv = top
        priorUsed = 0
        try {
            while (true) {
                val ts = cfg.tiles[lv]
                if (lv == top && prior != null) {
                    // both starts at the coarsest level (a handful of tiles): the lower cost per tile wins, picked on the CPU
                    val scale = cfg.factors.take(top).fold(1) { a, b -> a * b }.toFloat()
                    val n = flow.tx * flow.ty
                    val px = FloatArray(n); val py = FloatArray(n)
                    for (t in 0 until flow.ty) for (s in 0 until flow.tx) {
                        val pr = prior((s * ts + ts / 2f) * scale, (t * ts + ts / 2f) * scale)
                        px[t * flow.tx + s] = pr[0] / scale; py[t * flow.tx + s] = pr[1] / scale
                    }
                    val init = FlowT(upload(flow.tx, flow.ty, px, py), flow.tx, flow.ty, ts, ts)
                    val a = blockMatch(ref.img[lv], mov[lv], flow, ts, cfg.radii[lv], cfg.l2[lv])
                    val b = blockMatch(ref.img[lv], mov[lv], init, ts, cfg.radii[lv], cfg.l2[lv])
                    val ra = readRgba(a.t); val rb = readRgba(b.t)
                    val dx = FloatArray(n); val dy = FloatArray(n)
                    for (i in 0 until n) { if (rb[i * 4 + 2] < ra[i * 4 + 2]) { dx[i] = rb[i * 4]; dy[i] = rb[i * 4 + 1]; priorUsed++ } else { dx[i] = ra[i * 4]; dy[i] = ra[i * 4 + 1] } }
                    del(a); del(b); del(init); del(flow)
                    flow = FlowT(upload(flow.tx, flow.ty, dx, dy), flow.tx, flow.ty, ts, ts)
                } else { val nf = blockMatch(ref.img[lv], mov[lv], flow, ts, cfg.radii[lv], cfg.l2[lv]); del(flow); flow = nf }
                if (cfg.ica > 0) flow = ica(ref, lv, mov[lv], flow, cfg.ica)
                if (lv == 0) break
                val tgt = lv - 1; val tts = cfg.tiles[tgt]; val f = cfg.factors[tgt].toFloat()
                val ratio = f * flow.stride / tts
                val off = flow.ts * f / 2f - tts / 2f
                val ti = ref.img[tgt]
                val nf = transfer(flow, ti, mov[tgt], tts, tts, ratio, f, off, ti.w / tts, ti.h / tts)
                del(flow); flow = nf
                lv = tgt
            }
            val g = ref.img[0]
            val fw = (g.w - 16) / 8 + 1; val fh = (g.h - 16) / 8 + 1
            val nf = transfer(flow, g, mov[0], 16, 8, flow.stride / 8f, 1f, flow.ts / 2f - 8f, fw, fh)
            del(flow); flow = nf
            val md = tex(fw, fh, GL_RGBA32F)
            draw("median3", md, listOf("uSrc" to flow.t)) { p -> glUniform2i(loc(p, "uN"), fw, fh) }
            val a = readRgba(md); del(md)
            return BurstAlign.Flow(fw, fh, 16, 8, FloatArray(fw * fh) { a[it * 4] }, FloatArray(fw * fh) { a[it * 4 + 1] })
        } finally {
            del(flow); mov.forEach { del(it) }
        }
    }

    override fun close() {
        if (texs.isNotEmpty()) glDeleteTextures(texs.size, texs.toIntArray(), 0)
        texs.clear()
        glDeleteFramebuffers(1, intArrayOf(fbo), 0)
        for (p in progs.values) glDeleteProgram(p)
    }

    companion object {
        val PASSES = listOf("grey", "blur121", "down2", "grad", "hess", "bm", "ica", "transfer", "median3", "sharp", "clamp")
        /** Brightness ratio as the CPU computes it, on any two planes of the same size. */
        fun gainOf(ref: BurstAlign.Plane, mov: BurstAlign.Plane) = BurstAlign.gain(ref, mov)
        @Suppress("unused") private fun same(a: Float, b: Float) = abs(a - b) < 1e-6f
    }
}

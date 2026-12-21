package com.cameratesy.probe

import android.opengl.GLES30.*
import java.nio.ByteBuffer
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min

/**
 * RAW DEVELOP ON THE GPU: [RawDevelop.develop] as OpenGL ES 3.0 fragment passes (assets/shaders/develop; the same files
 * run in tools/harness/develop.html, validated there against the CPU develop on real phone RAW files). The CPU keeps
 * what is block-level or sampled ([RawDevelop.plan]: WB x shading grid, highlight colour statistics, noise model) and
 * the tone map's median correction (a few thousand samples read back). Everything per pixel runs here.
 *
 * One of these is ONE SHOT, in two halves:
 *  - made once, whatever the exposure and the colour matrix: mosaic, highlight rebuild, edge-directed green, colour ratios.
 *    The input is uploaded, or taken where it is when it was merged on the GPU ([Gpu.Photo]).
 *  - [render], per exposure: the local tone map, the colour denoise (only when its strength changed), demosaic part 2 with
 *    matrix, exposure and framing. The picture stays here ([read], [readHalf], [grid]) until the next one.
 *
 * Lives on the photo GPU thread ([Gpu]); every call from there, except [close]. "Quad" textures are (w/2) x (h/2): the 4
 * samples of a 2x2 Bayer quad per texel. They are half floats (develop.html: no difference to full floats on the 8-bit
 * picture, half the memory traffic) except up to the highlight rebuild, whose clip thresholds need the full ones.
 */
class GpuDevelop(private val c: Gpu.Ctx, inp: RawDevelop.Input, val plan: RawDevelop.Plan) : AutoCloseable {

    private val w = inp.w; private val h = inp.h; private val qw = w / 2; private val qh = h / 2
    private val black = inp.black
    private val texs = HashSet<Gpu.Tex>()
    private val gains: Gpu.Tex
    private val mosaic: Gpu.Tex          // white-balanced, highlights rebuilt
    private val green: Gpu.Tex           // green at every pixel
    private val ratios: Gpu.Tex          // (g, R ratio, B ratio) per quad, before the denoise
    private var raw: Gpu.Tex? = null; private var rgb: Gpu.Tex? = null      // while the first half runs
    private var clean: Gpu.Tex? = null; private var cleanAt = Float.NaN     // the ratios denoised at this strength
    private var out: Gpu.Tex? = null     // the picture last rendered: upright, extended sRGB
    private var wT = 1f; private var ev = 0f; private var note = ""; private var ms = 0L
    private val prepNote: String
    private var closed = false

    /** Still there for the GPU thread to use? */
    fun usable() = !closed && c.alive

    private fun tex(w: Int, h: Int, fmt: Int) = c.tex(w, h, fmt).also { texs += it }
    private fun del(t: Gpu.Tex?) { if (t != null && texs.remove(t)) c.del(t) }
    private fun loc(p: Int, n: String) = glGetUniformLocation(p, n)
    private fun uf(p: Int, name: String, v: Float) = glUniform1f(loc(p, name), v)

    /** One pass into [outs]; [set]: the pass's own uniforms and textures (units 3..). */
    private fun draw(name: String, outs: List<Gpu.Tex>, set: (Int) -> Unit = {}) = c.draw("develop", name, outs) { p ->
        glUniform4f(loc(p, "uBlack"), black[0], black[1], black[2], black[3])
        glUniform4f(loc(p, "uScale"), plan.scale[0], plan.scale[1], plan.scale[2], plan.scale[3])
        glUniform4i(loc(p, "uPat"), plan.pat[0], plan.pat[1], plan.pat[2], plan.pat[3])
        glUniform2i(loc(p, "uSize"), w, h); glUniform2i(loc(p, "uQ"), qw, qh); glUniform2i(loc(p, "uGB"), plan.gbw, plan.gbh)
        raw?.let { c.bind(p, 0, "uRaw", it) }; c.bind(p, 1, "uGains", gains)
        rgb?.let { c.bind(p, 2, "uRgb", it, GL_TEXTURE_2D_ARRAY) }
        set(p)
    }

    init {
        val t0 = System.currentTimeMillis()
        var ok = false
        try {
            // inputs: raw (R16UI), merged planes (R16UI array), gain grid (RGB32F)
            val photo = (inp.merged as? Gpu.Photo)?.takeIf { it.usable(c) }
            raw = photo?.mosaic ?: tex(w, h, GL_R16UI).also { c.putU16(it, inp.data) }
            val planes = if (photo == null) inp.rgb else null
            // (the chgreen pass declares the merged planes' sampler: something of its type must be bound)
            rgb = photo?.rgb ?: if (planes == null) c.array(1, 1, 1, GL_R16UI).also { texs += it }
                else c.array(w, h, 3, GL_R16UI).also { t -> texs += t; for (k in 0 until 3) c.putU16(t, planes[k], k) }
            gains = tex(plan.gbw, plan.gbh, GL_RGB32F); c.putF(gains, GL_RGB, plan.gains)
            val tUp = System.currentTimeMillis()

            // mosaic, highlight reconstruction, rim
            var m = tex(qw, qh, GL_RGBA32F)
            draw("mosaic", listOf(m))
            var hl = plan.hl; var fw = plan.fw; var fs = plan.fs; var clipped = plan.clipped
            if (plan.hl && plan.fw.isEmpty()) {
                // per-block highlight statistics (RawDevelop.plan(gpuStats = true) leaves them out): a few thousand blocks
                // read back, the fill pyramid on the CPU
                val b = List(4) { tex(plan.gw, plan.gh, GL_RGBA32F) }
                draw("hlblock", b) { p -> glUniform1i(loc(p, "uBq"), plan.bq) }
                val fld = FloatArray(plan.gw * plan.gh * 12); var n = 0.0; var nb = 0.0
                for (k in 0 until 4) {
                    val r = c.readRgba(b[k])
                    for (i in 0 until plan.gw * plan.gh)
                        if (k < 3) for (e in 0 until 4) fld[i * 12 + k * 4 + e] = r[i * 4 + e] else { n += r[i * 4]; nb += r[i * 4 + 1] }
                }
                b.forEach { del(it) }
                clipped = (n / (qw.toDouble() * qh)).toFloat()
                hl = nb > 0.0
                if (hl) { val (ew, es) = RawDevelop.fillField(fld, plan.gw, plan.gh); fw = ew; fs = es }
            }
            if (hl) {
                val fwT = tex(plan.gw * 6, plan.gh, GL_R32F); val fsT = tex(plan.gw * 6, plan.gh, GL_R32F)
                c.putF(fwT, GL_RED, fw); c.putF(fsT, GL_RED, fs)
                val m2 = tex(qw, qh, GL_RGBA32F); val m0 = m
                draw("hlrebuild", listOf(m2)) { p ->
                    c.bind(p, 3, "uM", m0); c.bind(p, 4, "uFW", fwT); c.bind(p, 5, "uFS", fsT)
                    glUniform2i(loc(p, "uGW"), plan.gw, plan.gh); glUniform1i(loc(p, "uBq"), plan.bq)
                    glUniform4fv(loc(p, "uGlob4"), 48, plan.glob, 0)
                }
                del(fwT); del(fsT); del(m0)
                m = tex(qw, qh, GL_RGBA16F)
                draw("hlrim", listOf(m)) { p -> c.bind(p, 3, "uM", m2) }
                del(m2)
            }
            mosaic = m

            // demosaic part 1, false colour
            val dir = tex(qw, qh, GL_RG16F)
            draw("chdir", listOf(dir)) { p -> c.bind(p, 3, "uM", m); glUniform2f(loc(p, "uNoise"), plan.noise[0], plan.noise[1]) }
            val c0 = tex(qw, qh, GL_RGBA16F); green = tex(qw, qh, GL_RGBA16F)
            draw("chgreen", listOf(c0, green)) { p ->
                c.bind(p, 3, "uM", m); c.bind(p, 4, "uDir", dir)
                glUniform1i(loc(p, "uMerged"), if (inp.colours && (photo != null || planes != null)) 1 else 0); uf(p, "uCe", plan.ce)
            }
            del(dir)
            ratios = tex(qw, qh, GL_RGBA16F)
            draw("median", listOf(ratios)) { p -> c.bind(p, 3, "uC", c0) }
            del(c0); del(raw); del(rgb)          // (a photo's own textures are not ours: del leaves them)
            raw = null; rgb = null
            glFlush()
            prepNote = String.format(java.util.Locale.US, "plan %d ms · %s · highlights %s · prepared in %d ms", plan.ms,
                if (photo != null) "merged on the GPU" else "uploaded in ${tUp - t0} ms",
                if (hl) String.format(java.util.Locale.US, "%.2f%% clipped quads", clipped * 100) else "none", System.currentTimeMillis() - t0)
            ms = plan.ms + System.currentTimeMillis() - t0
            ok = true
        } finally { if (!ok) close() }
    }

    /**
     * The picture at [pl] (this shot's plan, [RawDevelop.replan]ned: exposure, white point, matrix, denoise), turned upright
     * by [orient] and cut to the zoom [crop].
     */
    fun render(pl: RawDevelop.Plan, orient: Int, crop: Float) {
        val t0 = System.currentTimeMillis()
        val (gain, mul) = if (pl.ltm) toneMap(pl) else null to 1f
        val col = denoised(pl)
        val cw = if (crop > 1.01f) (w / crop).toInt() else w; val ch = if (crop > 1.01f) (h / crop).toInt() else h
        val rot = ((orient % 360) + 360) % 360
        val ow = if (rot == 90 || rot == 270) ch else cw; val oh = if (rot == 90 || rot == 270) cw else ch
        val o = out?.takeIf { it.w == ow && it.h == oh } ?: run { del(out); out = null; tex(ow, oh, GL_RGBA16F).also { out = it } }
        draw("final", listOf(o)) { p ->
            c.bind(p, 3, "uG", green); c.bind(p, 4, "uC", col); c.bind(p, 5, "uGain", gain ?: green)     // (bound even when unused: GL checks)
            glUniform1i(loc(p, "uLtm"), if (gain != null) 1 else 0); uf(p, "uLtmMul", mul)
            glUniformMatrix3fv(loc(p, "uCcm"), 1, true, pl.ccm, 0)
            uf(p, "uExpG", pl.g); glUniform2f(loc(p, "uNoise"), pl.noise[0], pl.noise[1]); uf(p, "uCe", pl.ce)
            glUniform1i(loc(p, "uOrient"), rot); glUniform2i(loc(p, "uCropOrg"), (w - cw) / 2, (h - ch) / 2); glUniform2i(loc(p, "uCropN"), cw, ch)
        }
        del(gain); glFlush()
        wT = pl.wT; ev = ln(pl.g) / ln(2f)
        note = String.format(java.util.Locale.US, "GPU develop (%s) · %s · local tone map %s", c.renderer, prepNote,
            if (pl.ltm) String.format(java.util.Locale.US, "x%.1f", pl.ratio) else "off")
        ms += System.currentTimeMillis() - t0
    }

    /** The colour ratios after 5 levels of edge-aware denoise at [pl]'s strength. */
    private fun denoised(pl: RawDevelop.Plan): Gpu.Tex {
        if (pl.denoise <= 0f) return ratios
        clean?.let { if (cleanAt == pl.denoise) return it }
        var a = clean ?: tex(qw, qh, GL_RGBA16F); var b = tex(qw, qh, GL_RGBA16F); clean = null
        val kc0 = 1f / (RawDevelop.Plan.KC_ * RawDevelop.Plan.KC_ * pl.denoise * pl.denoise)
        for (level in 0 until RawDevelop.Plan.LEVELS_) {
            val s = if (level == 0) ratios else a
            draw("atrous", listOf(b)) { p ->
                c.bind(p, 3, "uC", s); glUniform1i(loc(p, "uS"), 1 shl level)
                glUniform2f(loc(p, "uNoise"), pl.noise[0], pl.noise[1]); uf(p, "uCe", pl.ce)
                uf(p, "uKy", 1f / (RawDevelop.Plan.KY_ * RawDevelop.Plan.KY_)); uf(p, "uKc", kc0 * (1 shl level))
            }
            val t = a; a = b; b = t
        }
        del(b); clean = a; cleanAt = pl.denoise
        return a
    }

    /** The picture read back. [half]: at half the size (made here from the full one). */
    fun read(half: Boolean = false): RawDevelop.Output {
        val o = out ?: error("nothing rendered"); val t0 = System.currentTimeMillis()
        val s = if (half) tex(o.w / 2, o.h / 2, GL_RGBA16F).also { t -> draw("half", listOf(t)) { p -> c.bind(p, 3, "uPic", o) } } else o
        val f16 = NativeMem.alloc(s.w * s.h * 8, "develop")
        try { c.readHalf(s, f16) } catch (t: Throwable) { NativeMem.free(f16); throw t } finally { if (s !== o) del(s) }
        val t1 = System.currentTimeMillis() - t0
        return RawDevelop.Output(s.w, s.h, IntArray(0), ev, ms + t1, "$note · read back in $t1 ms", f16, wT, upright = true)
    }

    /** The picture as shown in 8 bits (through the shoulder), averaged over [f] x [f] pixels, luma in alpha: the caller's to
     *  delete ([Gpu.Ctx.del]). */
    fun grid(f: Int): Gpu.Tex {
        val o = out ?: error("nothing rendered")
        val g = c.tex(o.w / f, o.h / f, GL_RGBA32F)
        draw("box", listOf(g)) { p -> c.bind(p, 3, "uPic", o); glUniform1i(loc(p, "uF"), f); uf(p, "uWT", wT) }
        return g
    }

    /** Size of the picture last rendered. */
    val size get() = (out?.w ?: 0) to (out?.h ?: 0)

    /** Is the picture here the one at [e] EV? */
    fun holds(e: Float) = out != null && kotlin.math.abs(e - ev) < 1e-3f

    /** The last picture given up (~100 MB at 12 MP); [render] makes the next. */
    fun dropPicture() { del(out); out = null }

    /**
     * Local tone mapping ([RawDevelop] localToneMap): exposure fusion of a short and a long exposure of the grey level
     * over Gaussian / Laplacian pyramids; then the median correction from a sample grid read back. Returns the gain
     * texture (gain, grey) and the factor the final pass multiplies it by (gl / g0).
     */
    private fun toneMap(pl: RawDevelop.Plan): Pair<Gpu.Tex, Float> {
        val g0 = pl.g; var gl = g0
        val grid = RawDevelop.ltmSampleGrid(qw, qh, pl.crop)   // x0, y0, st, nx, ny
        var gain: Gpu.Tex? = null
        for (iter in 0 until 2) {
            val l0 = tex(qw, qh, GL_RGBA16F)
            draw("ltmlevel0", listOf(l0)) { p ->
                c.bind(p, 3, "uM", mosaic); glUniformMatrix3fv(loc(p, "uCcm"), 1, true, pl.ccm, 0)
                uf(p, "uGs", gl / pl.ratio); uf(p, "uGl", gl)
            }
            val pyr = arrayListOf(l0)
            while (pyr.last().w > 8 && pyr.last().h > 8) {
                val s = pyr.last(); val ow = (s.w + 1) / 2; val oh = (s.h + 1) / 2
                val tmp = tex(ow, s.h, GL_RGBA16F)
                draw("down", listOf(tmp)) { p -> c.bind(p, 3, "uSrc", s); glUniform2i(loc(p, "uSrcN"), s.w, s.h); glUniform2i(loc(p, "uDir"), 1, 0) }
                val d = tex(ow, oh, GL_RGBA16F)
                draw("down", listOf(d)) { p -> c.bind(p, 3, "uSrc", tmp); glUniform2i(loc(p, "uSrcN"), tmp.w, tmp.h); glUniform2i(loc(p, "uDir"), 0, 1) }
                del(tmp); pyr += d
            }
            val top = pyr.size - 1
            var acc = tex(pyr[top].w, pyr[top].h, GL_R16F)
            draw("ltmcollapse", listOf(acc)) { p -> c.bind(p, 3, "uFine", pyr[top]); c.bind(p, 4, "uCoarse", pyr[top]); c.bind(p, 5, "uPrev", pyr[top]); glUniform1i(loc(p, "uTop"), 1) }
            for (l in top - 1 downTo 0) {
                val nx = tex(pyr[l].w, pyr[l].h, GL_R16F); val prev = acc; val coarse = pyr[l + 1]
                draw("ltmcollapse", listOf(nx)) { p ->
                    c.bind(p, 3, "uFine", pyr[l]); c.bind(p, 4, "uCoarse", coarse); c.bind(p, 5, "uPrev", prev)
                    glUniform2i(loc(p, "uCoarseN"), coarse.w, coarse.h); glUniform1i(loc(p, "uTop"), 0)
                }
                del(prev); acc = nx
            }
            for (k in 1 until pyr.size) del(pyr[k])
            del(gain)
            val gT = tex(qw, qh, GL_RG16F)
            draw("ltmgain", listOf(gT)) { p -> c.bind(p, 3, "uFused", acc); c.bind(p, 4, "uLevel0", l0); uf(p, "uGl", gl); uf(p, "uRatio", pl.ratio) }
            del(acc); del(l0)
            gain = gT
            if (iter == 1) break
            // keep the picture's median grey level where the exposure solve put it
            val nx = grid[3]; val ny = grid[4]
            val sT = tex(nx, ny, GL_RGBA32F)
            draw("ltmsample", listOf(sT)) { p -> c.bind(p, 3, "uGain", gT); glUniform2i(loc(p, "uOrg"), grid[0], grid[1]); glUniform1i(loc(p, "uSt"), grid[2]) }
            val s = c.readRgba(sT); del(sT)
            val before = FloatArray(nx * ny) { s[it * 4 + 1] * gl }; val after = FloatArray(nx * ny) { s[it * 4 + 1] * gl * s[it * 4] }
            before.sort(); after.sort()
            val k = if (after[after.size / 2] > 1e-5f) (before[before.size / 2] / after[after.size / 2]).coerceIn(1f, 2f) else 1f
            if (k < 1.02f) break
            gl *= k
        }
        return gain!! to gl / g0
    }

    /** From any thread. */
    override fun close() = if (Gpu.here()) free() else Gpu.post { free() }

    private fun free() {
        if (closed) return
        closed = true
        if (c.alive) c.del(*texs.toTypedArray())
        texs.clear()
    }
}

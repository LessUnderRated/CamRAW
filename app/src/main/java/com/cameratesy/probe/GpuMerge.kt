package com.cameratesy.probe

import android.opengl.GLES30.*
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.ShortBuffer

/**
 * GPU half of the handheld burst merge ([BurstAlign] is the CPU half): runs on the photo GPU thread in its context
 * ([Gpu]; all calls must come from that thread), the burst in a 16-bit texture array, and the shaders in
 * assets/shaders/merge (shared with tools/harness/merge.html, which runs the same passes in WebGL2 for validation):
 *  - reference: local statistics (guide + biquadratic blur) and kernel shapes (precision)
 *  - per moving frame: its statistics, robustness against the reference along its flow, 5x5 minimum
 *  - fusion: every output pixel from every frame in one pass, written as a [Gpu.Photo] the develop takes over on the GPU.
 */
class GpuMerge(private val c: Gpu.Ctx, val w: Int, val h: Int, val maxFrames: Int, cfa: Int,
               private val black: FloatArray, private val white: Float) : AutoCloseable {

    val qw = w / 2; val qh = h / 2
    private val pat = when (cfa) { 1 -> intArrayOf(1, 0, 2, 1); 2 -> intArrayOf(1, 2, 0, 1); 3 -> intArrayOf(2, 1, 1, 0); else -> intArrayOf(0, 1, 1, 2) }
    private fun off(p: Int) = intArrayOf(p and 1, p shr 1)
    private val offR = off(pat.indexOf(0)); private val offB = off(pat.indexOf(2))
    private val offG1 = off(pat.indexOf(1)); private val offG2 = off(pat.lastIndexOf(1))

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
        renderer = c.renderer
        for (name in listOf("guide", "blurstats", "reject", "min5", "precision", "fusion", "encode", "rowsum", "ublr", "ubscore")) c.program("merge", name)
        fbo = IntArray(1).also { glGenFramebuffers(1, it, 0) }[0]
        tRaw = tex(GL_TEXTURE_2D_ARRAY, GL_R16UI, w, h, maxFrames, GL_NEAREST)
        tStatsRef = tex(GL_TEXTURE_2D, GL_RGBA16F, qw, qh, 1, GL_LINEAR)
        tStatsBlur = tex(GL_TEXTURE_2D, GL_RGBA16F, qw, qh, 1, GL_NEAREST)
        tStatsMov = tex(GL_TEXTURE_2D, GL_RGBA16F, qw, qh, 1, GL_LINEAR)
        tReject = tex(GL_TEXTURE_2D, GL_R16F, qw, qh, 1, GL_NEAREST)
        tRobust = tex(GL_TEXTURE_2D_ARRAY, GL_R16F, qw, qh, maxFrames, GL_LINEAR)
        tPrec = tex(GL_TEXTURE_2D, GL_RGBA16F, qw, qh, 1, GL_LINEAR)
        glErr("setup")
        align = try { GpuAlign(c, tRaw, w, h, black, white) } catch (t: Throwable) { alignError = t.toString(); null }
    }

    private fun glErr(where: String) { val e = glGetError(); check(e == GL_NO_ERROR) { "GL error 0x${Integer.toHexString(e)} at $where" } }

    private fun tex(target: Int, fmt: Int, tw: Int, th: Int, layers: Int, filter: Int): Int {
        val t = IntArray(1).also { glGenTextures(1, it, 0) }[0]; texs += t
        glBindTexture(target, t)
        if (target == GL_TEXTURE_2D_ARRAY) glTexStorage3D(target, 1, fmt, tw, th, layers) else glTexStorage2D(target, 1, fmt, tw, th)
        glTexParameteri(target, GL_TEXTURE_MIN_FILTER, filter); glTexParameteri(target, GL_TEXTURE_MAG_FILTER, filter)
        glTexParameteri(target, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE); glTexParameteri(target, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE)
        return t
    }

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

    private fun draw(name: String, target: Int, tw: Int, th: Int, layer: Int = -1, y0: Int = 0, setup: (Int) -> Unit) {
        val p = c.program("merge", name)
        glBindFramebuffer(GL_FRAMEBUFFER, fbo)
        if (layer >= 0) glFramebufferTextureLayer(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, target, 0, layer)
        else glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, target, 0)
        val st = glCheckFramebufferStatus(GL_FRAMEBUFFER)
        check(st == GL_FRAMEBUFFER_COMPLETE) { "$name target incomplete 0x${Integer.toHexString(st)}" }
        glViewport(0, y0, tw, th); glUseProgram(p); common(p); setup(p)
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
        glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, points, 2, GL_RGBA, GL_FLOAT, Gpu.floatBuf(lut))
        if (tUnblock == 0) tUnblock = tex(GL_TEXTURE_2D, GL_R16F, maxOf(1, ubCols), maxOf(1, ubRows), 1, GL_LINEAR)
        if (unblock.isNotEmpty()) {
            glBindTexture(GL_TEXTURE_2D, tUnblock)
            glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, maxOf(1, ubCols), maxOf(1, ubRows), GL_RED, GL_FLOAT, Gpu.floatBuf(unblock))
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
        glTexSubImage3D(GL_TEXTURE_2D_ARRAY, 0, 0, 0, layer, fw, fh, 1, GL_RGBA, GL_FLOAT, Gpu.floatBuf(flow))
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
                fusion(tOut, y0, rows, n, ref, gains, clipSkip, frameT, boost, weights)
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
     * [b0], the sensor's white at [b0] + [range]), left there for the develop. The mosaic is also read into [mosaic] (the
     * exposure and colour statistics, the DNG). Returns the photo and the sum of the frames used per pixel (for the log).
     */
    fun fuseOnGpu(n: Int, ref: Int, gains: FloatArray, clipSkip: BooleanArray, frameT: Float, b0: Float, range: Float,
                  mosaic: ShortArray, boost: Float = 2f, strip: Int = 256, weights: FloatArray = FloatArray(n) { 1f }): Pair<Gpu.Photo, Double> {
        val tOut = tex(GL_TEXTURE_2D, GL_RGBA32F, w, strip, 1, GL_NEAREST)
        val tRow = tex(GL_TEXTURE_2D, GL_R32F, 1, h, 1, GL_NEAREST)
        var rgb: Gpu.Tex? = null; var mos: Gpu.Tex? = null; var ok = false
        try {
            val planes = c.array(w, h, 3, GL_R16UI).also { rgb = it }; val m = c.tex(w, h, GL_R16UI).also { mos = it }
            var y0 = 0
            while (y0 < h) {
                val rows = minOf(strip, h - y0)
                fusion(tOut, y0, rows, n, ref, gains, clipSkip, frameT, boost, weights)
                // encode: R, G, B (the photo's layers) and the mosaic in one pass, into the photo's rows
                c.attach(listOf(planes, m), layered = 3)
                val pe = c.program("merge", "encode"); glUseProgram(pe); common(pe); glViewport(0, y0, w, rows)
                bind(pe, 3, GL_TEXTURE_2D, tOut, "uFused"); glUniform1f(loc(pe, "uB0"), b0); glUniform1f(loc(pe, "uRange"), range); glUniform1i(loc(pe, "uY0"), y0)
                glDrawArrays(GL_TRIANGLES, 0, 3); glErr("encode")
                draw("rowsum", tRow, 1, rows, y0 = y0) { p -> bind(p, 3, GL_TEXTURE_2D, tOut, "uFused"); glUniform1i(loc(p, "uW"), w); glUniform1i(loc(p, "uY0"), y0) }
                glFlush()
                y0 += rows
            }
            c.readU16(m, mosaic)
            val r = c.readRgba(Gpu.Tex(tRow, 1, h)); var used = 0.0
            for (y in 0 until h) used += r[y * 4]
            ok = true
            return Gpu.Photo(c, planes, m) to used
        } finally {
            glDeleteTextures(2, intArrayOf(tOut, tRow), 0); texs.remove(tOut); texs.remove(tRow)
            if (!ok) c.del(rgb, mos)
        }
    }

    private fun fusion(tOut: Int, y0: Int, rows: Int, n: Int, ref: Int, gains: FloatArray, clipSkip: BooleanArray, frameT: Float, boost: Float, weights: FloatArray) =
        draw("fusion", tOut, w, rows) { p ->
            glUniform1i(loc(p, "uN"), n); glUniform1i(loc(p, "uRef"), ref)
            glUniform1fv(loc(p, "uGain"), n, gains, 0)
            glUniform1fv(loc(p, "uClipSkip"), n, FloatArray(n) { if (clipSkip[it]) 1f else 0f }, 0)
            glUniform1fv(loc(p, "uWeight"), n, weights, 0)
            bind(p, 3, GL_TEXTURE_2D_ARRAY, tRobust, "uRobust"); bind(p, 4, GL_TEXTURE_2D, tPrec, "uPrec")
            glUniform1f(loc(p, "uFrameT"), frameT); glUniform1f(loc(p, "uFallbackBoost"), boost)
            glUniform1i(loc(p, "uY0"), y0)
        }

    override fun close() {
        try { align?.close() } catch (_: Throwable) {}
        if (!c.alive) return             // the context went, and everything in it
        if (texs.isNotEmpty()) glDeleteTextures(texs.size, texs.toIntArray(), 0)
        texs.clear()
        glDeleteFramebuffers(1, intArrayOf(fbo), 0)
    }
}

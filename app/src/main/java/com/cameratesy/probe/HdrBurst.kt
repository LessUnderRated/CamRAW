package com.cameratesy.probe

import android.content.Context
import java.util.Locale
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * One HDR burst from capture to merged frame. Frames come in as they arrive ([frame], camera thread, any order); the
 * work runs on one thread of its own (it owns the GPU context):
 *  - reference: of the first frames, the sharpest (image gradient energy), discounted by the gyroscope's turning
 *    during its exposure (HDR+ picks the sharpest of the first frames; frame 0, whose JPEG the editor uses, wins ties)
 *  - each other frame: brightness ratio, alignment ([BurstAlign], gyroscope shift as a candidate), robustness (GPU)
 *  - [finish]: kernel-regression fusion of all of them ([GpuMerge]) into a RawDevelop input with real R, G, B at every
 *    pixel. Without a usable GPU, or when it fails part way: the earlier CPU merge ([RawMerge]).
 */
class HdrBurst(
    private val ctx: Context,
    val n: Int, val w: Int, val h: Int, private val cfa: Int, private val black: FloatArray, private val white: Float,
    private val gyro: Gyro?, private val geom: Geom?,
    /** frame 0 (auto-exposed, with the JPEG) is this much brighter than the rest; its clipped samples are not merged */
    private val aeBright: Float,
    private val log: (String) -> Unit,
    /**
     * HDR+ (exposure bracketing): frames 1..[nShort] are short (the highlights unclipped; the reference is one of them),
     * the rest long (the shadows). Brightness ratios come from each frame's exposure x ISO instead of the pictures
     * (the frames' mid-tones are different parts of the scene), and a long frame counts as much more as it collected
     * light: its shadows have that much less noise. Google's "HDR+ with Bracketing" (2021) shoots this way.
     */
    private val bracket: Boolean = false,
    private val nShort: Int = 0,
) : AutoCloseable {
    /** Camera geometry for the gyroscope: focal length in raw pixels, SENSOR_ORIENTATION, optical stabilisation on. */
    class Geom(val fPx: Float, val orient: Int, val ois: Boolean)

    private val exec = Executors.newSingleThreadExecutor()
    private val threads = Runtime.getRuntime().availableProcessors().coerceIn(2, 8)
    private val pool = Executors.newFixedThreadPool(threads)
    private val al = BurstAlign(pool, threads)
    private val pat = when (cfa) { 1 -> intArrayOf(1, 0, 2, 1); 2 -> intArrayOf(1, 2, 0, 1); 3 -> intArrayOf(2, 1, 1, 0); else -> intArrayOf(0, 1, 1, 2) }
    private var gpu: GpuMerge? = null
    private var cpu: RawMerge? = null
    private val datas = arrayOfNulls<ShortArray>(n)
    /** a copy of every frame outside the Java heap (25 MB each at 12 MP) until the merge is done: if the GPU fails part way,
     *  the CPU merge starts over from them instead of losing the burst */
    private val stash = arrayOfNulls<java.nio.ByteBuffer>(n)
    private val greys = arrayOfNulls<BurstAlign.Plane>(n)
    private val ts = LongArray(n); private val exps = LongArray(n); private val isos = IntArray(n)
    /** fusion weight per frame (HDR+: exposure over the reference's) */
    private val weights = FloatArray(n) { 1f }
    private val have = BooleanArray(n); private val done = BooleanArray(n)
    private val gains = FloatArray(n); private val clipSkip = BooleanArray(n)
    /** each aligned frame's overall shift at the frame centre (grey px, from [BurstAlign.rigidify]) for the frame check */
    private val rigidShift = arrayOfNulls<FloatArray>(n)
    private var ref = -1
    private var refGrey: BurstAlign.Plane? = null
    private var refPyr: BurstAlign.RefPyramid? = null
    // GPU alignment (GpuAlign, in the merge's context): greys on the GPU, the reference pyramid, its half-size grey
    private val ggreys = arrayOfNulls<GpuAlign.T>(n)
    private var gRef: GpuAlign.Ref? = null
    private var refHalf: BurstAlign.Plane? = null
    private val ga get() = gpu?.align
    var info = ""; private set
    /** Picture motion / gyroscope-predicted motion over this burst (median; NaN: too little turning to tell). After [finish]. */
    @Volatile var stabMeasured = Float.NaN; private set
    private val stabA = FloatArray(n); private val stabG = FloatArray(n)
    /** camera noise profile (variance = a * x + b, x normalised; SENSOR_NOISE_PROFILE); null: measured from the reference */
    @Volatile var noiseProfile: FloatArray? = null
    /** ISO the noise profile was reported at (frame 0, auto-exposed) and the burst frames' ISO: the merge works in the
     *  reference frame's units, so the profile is moved to its gain - shot noise ~ gain, read noise ~ gain^2. */
    @Volatile var noiseIso = 0
    @Volatile var burstIso = 0
    private val t0 = System.currentTimeMillis()

    init {
        exec.execute {
            try {
                gpu = GpuMerge({ ctx.assets.open("shaders/$it").bufferedReader().readText() }, w, h, n, cfa, black, white)
                log("HDR GPU merge on ${gpu!!.renderer}" + if (gpu!!.align != null) " · alignment on the GPU" else " · alignment on the CPU (${gpu!!.alignError})")
            } catch (t: Throwable) { gpu = null; log("HDR GPU merge unavailable (${t.message}), CPU merge instead") }
        }
    }

    /** Reference candidates: the first manual frames (frame 0 comes with the JPEG, often hundreds of ms later). */
    private fun candidates() = if (bracket && nShort > 0) (1..minOf(nShort, n - 1)).take(3) else (if (n > 1) (1 until n) else (0 until n)).take(3)

    /** Frame [k] of the burst: raw samples, SENSOR_TIMESTAMP and exposure time (ns). */
    /** Queue on the burst's thread; a camera frame arriving after [close] is dropped, not a RejectedExecutionException. */
    private fun onExec(job: () -> Unit) { if (exec.isShutdown) return; try { exec.execute(job) } catch (_: java.util.concurrent.RejectedExecutionException) {} }

    /** What the sensor reports it used for the frame with SENSOR_TIMESTAMP [tsNs] (its capture result; the frame itself
     *  may arrive before or after): replaces the settings asked for. */
    fun actual(tsNs: Long, expNs: Long, iso: Int) = onExec {
        val k = (0 until n).firstOrNull { have[it] && ts[it] == tsNs }
        if (k == null) pendingActual[tsNs] = expNs to iso else applyActual(k, expNs, iso)
    }
    private val pendingActual = HashMap<Long, Pair<Long, Int>>()
    private fun applyActual(k: Int, e: Long, i: Int) {
        if (e > 0 && (kotlin.math.abs(e - exps[k]) > exps[k] / 50 || (i > 0 && kotlin.math.abs(i - isos[k]) > max(1, isos[k] / 50))))
            log(String.format(Locale.US, "HDR frame %d: the sensor reports %.2f ms ISO %d (asked for %.2f ms ISO %d)", k, e / 1e6, i, exps[k] / 1e6, isos[k]))
        if (e > 0) exps[k] = e; if (i > 0) isos[k] = i
    }

    fun frame(k: Int, data: ShortArray, tsNs: Long, expNs: Long, iso: Int = 0) = onExec {
        try {
            if (k !in 0 until n || have[k]) return@onExec
            have[k] = true; ts[k] = tsNs; exps[k] = expNs; isos[k] = iso
            if (gpu != null) stash[k] = try { NativeMem.alloc(w * h * 2, "burst").also { it.asShortBuffer().put(data) } } catch (_: Throwable) { null }
            pendingActual.remove(tsNs)?.let { applyActual(k, it.first, it.second) }
            gpu?.let { g -> try { g.upload(k, data) } catch (t: Throwable) { log("HDR GPU upload failed: ${t.message}"); gpuFailed() } }
            if (gpu != null && ga == null) greys[k] = al.grey(data, w, h, black, white)
            if (ref < 0) {
                datas[k] = data
                if (candidates().all { have[it] }) chooseRef()
            } else process(k, data)
        } catch (t: Throwable) { log("HDR frame $k failed: ${t.message}") }
    }

    private fun unstash(k: Int): ShortArray? = datas[k] ?: stash[k]?.let { b -> ShortArray(w * h).also { b.asShortBuffer().get(it) } }
    private fun dropStash() { for (k in 0 until n) { NativeMem.free(stash[k]); stash[k] = null } }

    /** The GPU is out for this burst. With the reference already chosen, the CPU merge takes over from the start: the frames
     *  so far again from their copies, the later ones as they come. */
    private fun gpuFailed() {
        try { gpu?.close() } catch (_: Throwable) {}
        gpu = null; gRef = null; refHalf = null; refPyr = null; ggreys.fill(null)
        if (ref >= 0 && cpu == null) {
            val rd = unstash(ref) ?: run { log("HDR: no copy of the reference frame left"); return }
            log("HDR: merging the burst on the CPU instead")
            startCpu(rd)
            for (k in 0 until n) if (k != ref && have[k] && done[k]) unstash(k)?.let { cpuAdd(k, it) }
        }
    }

    private fun startCpu(rd: ShortArray) {
        cpu = RawMerge(RawDevelop.Input(w, h, rd, cfa, black, white, floatArrayOf(1f, 1f, 1f, 1f), floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)))
    }

    private fun cpuAdd(k: Int, data: ShortArray) {
        // the CPU merge matches a frame's brightness but doesn't know a clipped sample of a much brighter one: HDR+'s long
        // frames stay out, the short ones (the reference's exposure) are merged
        val mg = if (bracket) metaGain(k) else null
        if (mg != null && mg !in 0.4f..2.5f) { log(String.format(Locale.US, "HDR frame %d left out of the CPU merge: x%.2f of the reference's exposure", k, 1f / mg)); return }
        log("HDR merge (CPU) " + cpu!!.add(data)); gains[k] = 1f
    }

    private fun mid(k: Int) = ts[k] + exps[k] / 2

    private fun chooseRef() {
        val cand = candidates().filter { have[it] }.ifEmpty { (0 until n).filter { have[it] } }
        if (cand.isEmpty()) return
        val scores = cand.associateWith { k ->
            val sharp = ga?.let { a -> a.sharpness(ggreys[k] ?: a.grey(k).also { ggreys[k] = it }) } ?: greys[k]?.let { al.sharpness(it) } ?: 1.0
            val blur = geom?.let { gm -> gyro?.speedDuring(ts[k], exps[k])?.let { it * gm.fPx * exps[k] * 1e-9f * (if (gm.ois) 0.3f else 1f) } } ?: 0f
            sharp / (1.0 + (blur / 1.5) * (blur / 1.5)) to blur
        }
        ref = scores.maxByOrNull { it.value.first }!!.key
        log("HDR reference frame $ref of " + scores.entries.joinToString(", ") { (k, v) -> String.format(Locale.US, "%d: sharp %.3g blur %.1f px", k, v.first, v.second) })
        val rd = datas[ref]!!
        gains[ref] = 1f
        val g0 = if (ref == 0 || noiseIso <= 0 || burstIso <= 0) 1f else burstIso.toFloat() / noiseIso
        val noise = noiseProfile?.let { floatArrayOf(it[0] * g0, it[1] * g0 * g0) }
        if (g0 != 1f) log(String.format(Locale.US, "HDR noise profile moved to the reference's gain: ISO %d -> %d (x%.2f)", noiseIso, burstIso, g0))
        val nm = noise ?: RawDevelop().use { it.noiseModel(RawDevelop.Input(w, h, rd, cfa, black, white, floatArrayOf(1f, 1f, 1f, 1f), floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f))) }
        val snr = BurstAlign.snr(rd, w, h, black, white, nm[0], nm[1])
        val prm = BurstAlign.Companion.Params(snr)
        val g = gpu
        if (g != null) {
            try {
                val a = ga
                val cfg: BurstAlign.Config
                if (a != null) {
                    val rgT = ggreys[ref] ?: a.grey(ref); ggreys[ref] = null
                    refHalf = a.half(rgT)
                    cfg = al.config(BurstAlign.Plane(a.qw, a.qh, FloatArray(0)), prm.tile)
                    refGrey = BurstAlign.Plane(a.qw, a.qh, FloatArray(0))      // sizes only
                    gRef = a.reference(rgT, cfg)
                } else {
                    val rg = greys[ref]!!; refGrey = rg
                    cfg = al.config(rg, prm.tile)
                    refPyr = al.reference(rg, cfg)
                }
                val lut = BurstAlign.noiseLut(nm[0], nm[1])
                // the unblocker is computed on the GPU from the reference already there (empty array)
                g.noiseA = nm[0]; g.noiseB = nm[1]
                g.prepare(ref, lut, 10, prm, FloatArray(0), w / 8, h / 8)
                info = String.format(Locale.US, "noise %.2e*x+%.2e (%s) · SNR %.1f · tiles %s · kernel %.2f px x%.1f",
                    nm[0], nm[1], if (noise != null) "camera profile" else "measured", snr, cfg.tiles.joinToString("/"), prm.sigmaDetail, prm.kDenoise)
                log("HDR $info")
            } catch (t: Throwable) { log("HDR GPU prepare failed: ${t.message}"); gpuFailed() }
        }
        if (gpu == null && cpu == null) startCpu(rd)
        for (k in 0 until n) if (k != ref && have[k] && !done[k]) datas[k]?.let { process(k, it) }
        for (k in 0 until n) if (k != ref) datas[k] = null
        datas[ref] = null
    }

    private fun process(k: Int, data: ShortArray) {
        if (done[k] || k == ref) return
        done[k] = true
        if (cpu != null) { cpuAdd(k, data); return }
        val g = gpu ?: return
        try { gpuProcess(g, k) } catch (t: Throwable) { log("HDR frame $k failed on the GPU: ${t.message}"); gpuFailed() }
    }

    private fun gpuProcess(g: GpuMerge, k: Int) {
        val tA = System.currentTimeMillis()
        val rg = refGrey!!
        val a = ga
        // brightness match + alignment: on the GPU (greys from the uploaded raw frame), else on the CPU
        val gain: Float
        var mg: BurstAlign.Plane? = null; var mgT: GpuAlign.T? = null
        // The frame's brightness against the reference is MEASURED from the two pictures (BurstAlign.pairGain); the
        // settings (exposure x ISO) only say what was asked for - a sensor can take frames to apply a new exposure, and
        // a frame scaled by the wrong factor is rejected by the merge or bends the result. Settings are the fallback.
        val meta = metaGain(k)
        val pg: BurstAlign.Companion.PairGain?
        if (a != null) {
            var t = ggreys[k] ?: a.grey(k); ggreys[k] = null
            val mh = a.half(t)
            pg = BurstAlign.pairGain(refHalf!!, mh)
            gain = (pg?.gain ?: meta ?: BurstAlign.gain(refHalf!!, mh)).coerceIn(1f / 256f, 16f)
            if (pg?.split == true) a.del(t)
            else { if (kotlin.math.abs(gain - 1f) > 0.02f) { a.del(t); t = a.grey(k, gain, true) }; mgT = t }
        } else {
            var p = greys[k]!!
            pg = BurstAlign.pairGain(rg, p)
            gain = (pg?.gain ?: meta ?: BurstAlign.gain(rg, p)).coerceIn(1f / 256f, 16f)
            if (kotlin.math.abs(gain - 1f) > 0.02f) p = BurstAlign.Plane(p.w, p.h, FloatArray(p.p.size) { (p.p[it] * gain).coerceAtMost(1f) })
            mg = p
        }
        val gNote = String.format(Locale.US, "brightness x%.3f", gain) + when {
            pg == null -> if (meta != null) " (from the settings: too little of the pictures to measure)" else " (mid-tones)"
            meta != null -> String.format(Locale.US, " measured on %d blocks (settings say x%.3f%s)", pg.blocks, meta,
                if (kotlin.math.abs(pg.gain / meta - 1f) > 0.15f) " - THE SENSOR DID NOT DO WHAT WAS ASKED" else "")
            else -> String.format(Locale.US, " measured on %d blocks", pg.blocks)
        }
        if (pg?.split == true) {
            // top and bottom of the frame at different brightness: the exposure changed while the frame was read out
            log(String.format(Locale.US, "HDR frame %d left out: %s, but x%.3f in its upper half and x%.3f in its lower - the exposure changed during the frame", k, gNote, pg.top, pg.bottom))
            greys[k] = null; return
        }
        // gyroscope: how the picture moved between the reference and this frame, as a candidate start for the search
        val rot = if (geom != null && gyro != null) gyro.rotation(mid(ref), mid(k)) else null
        val prior: ((Float, Float) -> FloatArray)? = rot?.let { r -> { gx, gy -> Gyro.imageShift(r, 2 * gx, 2 * gy, w, h, geom!!.fPx, geom.orient).let { s -> floatArrayOf(s[0] / 2, s[1] / 2) } } }
        // HDR+: a brighter frame (gain < 1) is clipped at [gain] in the reference's units - where it clipped (a lamp, a
        // screen) it is flat while the reference still has detail, and the block matching locked onto that mismatch
        // (400-800 px off on the phone). Aligned against the reference clipped at the same level instead.
        val clampRef = gain < 0.95f
        val f = if (a != null) {
            val r = if (clampRef) a.reference(a.clamped(gRef!!.img[0], gain), gRef!!.cfg) else gRef!!
            try { a.align(r, mgT!!, prior) } finally { if (r !== gRef) a.del(r) }
        } else {
            val r = if (clampRef) al.reference(BurstAlign.Plane(rg.w, rg.h, FloatArray(rg.p.size) { min(rg.p[it], gain) }), refPyr!!.cfg) else refPyr!!
            al.align(r, mg!!, prior)
        }
        val rig = al.rigidify(f)
        rigidShift[k] = floatArrayOf(rig.cx, rig.cy)
        val fl = al.flowTexture(f, rg.w, rg.h)
        g.robustness(k, fl, f.tx, f.ty, gain)
        gains[k] = gain; clipSkip[k] = gain < 0.95f
        greys[k] = null
        val cs = al.centreShift(f)
        val pr = prior?.invoke(rg.w / 2f, rg.h / 2f)
        if (pr != null) { stabA[k] = 2f * kotlin.math.hypot(rig.cx, rig.cy); stabG[k] = 2f * kotlin.math.hypot(pr[0], pr[1]) }
        log(String.format(Locale.US, "HDR frame %d · %+.1f ms after ref · shift %+.2f/%+.2f px (frame %+.2f/%+.2f%s) · gyro %s · %s · %d ms",
            k, (ts[k] - ts[ref]) / 1e6, cs[0] * 2, cs[1] * 2, rig.cx * 2, rig.cy * 2,
            if (rig.snapped > 0) String.format(Locale.US, ", %d of %d tiles off it snapped", rig.snapped, rig.tiles) else "",
            if (pr != null) String.format(Locale.US, "%+.1f/%+.1f px (start used on %d tiles)", pr[0] * 2, pr[1] * 2, a?.priorUsed ?: al.priorUsed) else "n/a",
            gNote, System.currentTimeMillis() - tA))
    }

    /** Merge what arrived; [meta] supplies WB gains, colour matrix and shading (frame 0's capture). */
    fun finish(meta: RawDevelop.Input): CompletableFuture<RawDevelop.Input?> {
        val out = CompletableFuture<RawDevelop.Input?>()
        if (exec.isShutdown) { out.complete(null); return out }
        onExec {
            try { out.complete(merge(meta)) } catch (t: Throwable) { log("HDR merge failed: ${t.message}"); out.complete(null) }
            finally { try { gpu?.close() } catch (_: Throwable) {}; gpu = null; dropStash() }
        }
        return out
    }

    private fun merge(meta: RawDevelop.Input): RawDevelop.Input? {
        if (ref < 0) chooseRef()
        if (ref < 0) return null
        for (k in 0 until n) if (k != ref && have[k] && !done[k]) datas[k]?.let { process(k, it) }
        val used = (0 until n).count { have[it] }
        cpu?.let { return cpuResult(it, meta) }
        val g = gpu ?: return null
        return try { gpuMerge(g, meta, used) }
        catch (t: Throwable) { log("HDR GPU fusion failed: $t"); gpuFailed(); cpu?.let { cpuResult(it, meta) } }
    }

    private fun cpuResult(c: RawMerge, meta: RawDevelop.Input): RawDevelop.Input {
        val r = c.result(); c.close(); cpu = null
        log(String.format(Locale.US, "HDR merged %d frames on the CPU · %.2f frames per pixel · %d ms", c.frames, c.meanFrames(), System.currentTimeMillis() - t0))
        return RawDevelop.Input(w, h, r.data, cfa, r.black, r.white, meta.gains, meta.ccm, meta.shading, meta.mapW, meta.mapH, r.dngDiv)
    }

    private fun gpuMerge(g: GpuMerge, meta: RawDevelop.Input, used: Int): RawDevelop.Input {
        val tF = System.currentTimeMillis()
        val gl = FloatArray(n) { if (it == ref) 1f else if (done[it] && gains[it] > 0f) gains[it] else 0f }
        for (k in outliers(gl)) gl[k] = 0f
        // STABILISATION, measured: how far the picture really moved between frames (the alignment) against what the
        // gyroscope's turning alone would move it. Well under 1 = the lens / sensor is stabilised (also when the camera
        // does not say so: the S26 reports no OIS mode, its frames moved 0.17x the gyro's prediction). From frames at the
        // reference's exposure that passed the frame check and turned at least 1.5 px.
        (0 until n).filter { it != ref && gl[it] > 0f && kotlin.math.abs(gl[it] - 1f) < 0.05f && stabG[it] >= 1.5f }.map { stabA[it] / stabG[it] }.sorted().let { r ->
            if (r.size >= 2) { stabMeasured = r[r.size / 2]; log(String.format(Locale.US, "HDR stabilisation: the picture moved x%.2f of the gyroscope's turning (%d frames)", stabMeasured, r.size)) }
        }
        val planes = Array(3) { ShortArray(w * h) }; val data = ShortArray(w * h)
        val nOther = (0 until n).count { it != ref && gl[it] > 0f }
        // fused and encoded on the GPU, read straight into the planes and the mosaic
        val frameT = min(4f, max(0.5f, 0.6f * nOther))
        // Each frame weighted by the inverse of its noise variance in the reference's units. Shot noise depends only on
        // the light gathered (Google, "HDR+ with Bracketing": N frames of E seconds have the shot noise of one frame of
        // N x E), so that is the frame's exposure TIME over the reference's - not time x ISO: a frame at the same time
        // and a higher ISO has no more light, and weighting two such frames 4.6x cut the merge to the noise of ~3.8
        // frames out of 6 (v1.0-1.0.8: HDR+ grainier than HDR).
        // (never more than the frame measured brighter: a frame that reports a long exposure but came out like a short
        // one - a sensor still on the old settings - counts as a short one)
        val wts = FloatArray(n) { if (gl[it] > 0f && exps[ref] > 0 && exps[it] > 0) minOf(exps[it].toFloat() / exps[ref], 1f / gl[it]).coerceIn(0.125f, 64f) else 1f }
        log((if (bracket) "HDR+" else "HDR") + " frames " + (0 until n).filter { gl[it] > 0f }.joinToString(", ") { String.format(Locale.US, "%d: %.2f ms ISO %d x%.2f weight %.1f", it, exps[it] / 1e6, isos[it], gl[it], wts[it]) })
        val usedSum = try { g.fuseEncoded(n, ref, gl, clipSkip, frameT = frameT, b0 = B0, range = RANGE, planes = planes, mosaic = data, weights = wts) }
        catch (t: Throwable) {
            // the read-back of the encoded strips failed on this driver: the float strips and the CPU encoding (slower)
            log("HDR GPU encoding failed ($t) - CPU encoding")
            var used = 0.0
            g.fuse(n, ref, gl, clipSkip, frameT = frameT, weights = wts) { y0, rows, buf ->
                for (r in 0 until rows) {
                    val y = y0 + r
                    for (x in 0 until w) {
                        val o = (r * w + x) * 4; val i = y * w + x
                        for (c in 0 until 3) planes[c][i] = enc(buf.get(o + c))
                        used += buf.get(o + 3)
                        data[i] = planes[pat[(y and 1) * 2 + (x and 1)]][i]
                    }
                }
            }
            used
        }
        // the GPU's aligner and greys are done with
        ga?.let { a -> a.del(gRef); gRef = null; for (k in 0 until n) { a.del(ggreys[k]); ggreys[k] = null } }
        info += String.format(Locale.US, " · %d frames, %.2f used per pixel", used, usedSum / (w.toDouble() * h))
        log(String.format(Locale.US, "HDR merged %d frames on the GPU (reference %d) · %.2f frames per pixel · fusion %d ms · total %d ms",
            used, ref, usedSum / (w.toDouble() * h), System.currentTimeMillis() - tF, System.currentTimeMillis() - t0))
        return RawDevelop.Input(w, h, data, cfa, FloatArray(4) { B0 }, B0 + RANGE, meta.gains, meta.ccm, meta.shading, meta.mapW, meta.mapH, rgb = planes)
    }

    /**
     * FRAME CHECK: a burst frame's overall shift follows the hand's motion, smooth over the burst's ~0.1-0.2 s - a straight
     * line in time through the reference (shift 0) and the other frames. A frame far off the line that the others make
     * (frame 0, the auto-exposed frame shot at other settings, was aligned 236 px off on a checked blanket) is a failed
     * alignment: left out of the merge rather than ghosting into it.
     */
    /** HDR+: frame [k]'s brightness relative to the reference from the exposures (exposure time x ISO); null: not bracketing. */
    private fun metaGain(k: Int): Float? {
        val pr = exps[ref].toDouble() * isos[ref]; val pk = exps[k].toDouble() * isos[k]
        return if (pr > 0 && pk > 0) (pr / pk).toFloat().coerceIn(1f / 256f, 8f) else null
    }

    private fun outliers(gl: FloatArray): List<Int> {
        val pts = (0 until n).filter { it == ref || (gl[it] > 0f && rigidShift[it] != null) }
        if (pts.size < 4) return emptyList()
        // HDR+: the line from the frames at the reference's exposure only - two brighter frames aligned off by the same
        // amount (both clipped alike) made the line's scatter, and so the tolerance, hundreds of pixels wide
        val same = if (bracket) pts.filter { it == ref || kotlin.math.abs(gl[it] - 1f) < 0.05f } else pts
        val out = ArrayList<Int>()
        for (k in pts) {
            if (k == ref) continue
            val others = (if (same.count { it != k } >= 3) same else pts).filter { it != k }
            val t = others.map { (ts[it] - ts[ref]) / 1e9 }
            val sx = others.map { if (it == ref) 0.0 else rigidShift[it]!![0].toDouble() }; val sy = others.map { if (it == ref) 0.0 else rigidShift[it]!![1].toDouble() }
            val tm = t.average(); val vt = t.sumOf { (it - tm) * (it - tm) }
            fun line(v: List<Double>): Pair<Double, Double> { val m = v.average(); val b = if (vt > 1e-12) t.indices.sumOf { (t[it] - tm) * (v[it] - m) } / vt else 0.0; return m to b }
            val (mx, bx) = line(sx); val (my, by) = line(sy)
            val tk = (ts[k] - ts[ref]) / 1e9
            // how well the others fit their own line: the tolerance grows with that scatter
            val scatter = others.indices.maxOf { kotlin.math.hypot(sx[it] - (mx + bx * (t[it] - tm)), sy[it] - (my + by * (t[it] - tm))) }
            val dev = kotlin.math.hypot(rigidShift[k]!![0] - (mx + bx * (tk - tm)), rigidShift[k]!![1] - (my + by * (tk - tm)))
            if (dev > FRAME_TOL + 2 * scatter) {
                out += k
                log(String.format(Locale.US, "HDR frame %d left out: shift %+.1f/%+.1f px, %.1f px off the other frames' motion (allowed %.1f)",
                    k, rigidShift[k]!![0] * 2, rigidShift[k]!![1] * 2, dev * 2, (FRAME_TOL + 2 * scatter) * 2))
            }
        }
        return out
    }

    override fun close() {
        onExec { try { gpu?.close() } catch (_: Throwable) {}; gpu = null; cpu?.close(); cpu = null; dropStash() }
        exec.shutdown(); pool.shutdown()
    }

    companion object {
        /** Merged output encoding: black at B0, the sensor's white at B0 + RANGE (16 bits, room below black and over white). */
        const val B0 = 4096f
        /** FRAME CHECK base tolerance, grey px (x2 raw px) */
        const val FRAME_TOL = 6.0
        const val RANGE = 57344f
        fun enc(v: Float): Short = (B0 + v * RANGE).roundToInt().coerceIn(0, 65535).toShort()
    }
}

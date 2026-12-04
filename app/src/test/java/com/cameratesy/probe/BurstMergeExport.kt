package com.cameratesy.probe

import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors

/**
 * Writes a synthetic handheld burst and everything the GPU merge needs (flows, noise table, parameters) to
 * build/mergeharness, plus the ground truth and the old CPU merge (RawMerge), for tools/harness/merge.html.
 */
class BurstMergeExport {
    private fun f32(f: File, a: FloatArray) = f.writeBytes(ByteBuffer.allocate(a.size * 4).order(ByteOrder.LITTLE_ENDIAN).apply { asFloatBuffer().put(a) }.array())

    @Test fun export() {
        val dir = listOf(File("build/mergeharness"), File("app/build/mergeharness")).first { it.parentFile.exists() }.apply { mkdirs() }
        val w = 1024; val h = 768; val pat = intArrayOf(1, 2, 0, 1); val cfa = 2
        val black = FloatArray(4) { 256f }; val white = 4095f
        val a = 4e-4f; val b = 2e-5f
        // handheld: drift of a few px per frame, a larger jump, a little roll; a disc moving across the scene
        val tx = floatArrayOf(0f, 2.6f, 5.3f, 7.1f, 19.8f, 22.4f)
        val ty = floatArrayOf(0f, -1.7f, -2.2f, -4.9f, -3.6f, -6.3f)
        val rot = floatArrayOf(0f, 0.04f, 0.09f, 0.11f, 0.2f, 0.18f).map { it * Math.PI.toFloat() / 180f }
        val n = tx.size
        val frames = Array(n) { k -> SynthBurst.bayer(w, h, pat, tx[k], ty[k], rot[k], a, b, 100L + k, mover = floatArrayOf(700f, 450f, 70f, 9f * k, -4f * k)) }
        // ground truth: the reference view without noise, all three colours per pixel
        val truth = FloatArray(w * h * 3); val c = FloatArray(3)
        for (y in 0 until h) for (x in 0 until w) {
            for (j in 0 until 2) for (i in 0 until 2) {
                val qx = x + 0.25f + 0.5f * i; val qy = y + 0.25f + 0.5f * j
                SynthBurst.scene(qx, qy, c)
                val ddx = qx - 700f; val ddy = qy - 450f; if (ddx * ddx + ddy * ddy < 70f * 70f) { c[0] = 0.1f; c[1] = 0.6f; c[2] = 0.7f }
                for (k in 0 until 3) truth[(y * w + x) * 3 + k] += 0.25f * c[k]
            }
        }
        f32(File(dir, "truth.f32"), truth)
        val pool = Executors.newFixedThreadPool(4); val al = BurstAlign(pool, 4)
        val refInp = RawDevelop.Input(w, h, frames[0], cfa, black, white, floatArrayOf(1f, 1f, 1f, 1f), floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f))
        val nmEst = RawDevelop().use { it.noiseModel(refInp) }
        println("estimated noise a %.3g b %.3g".format(nmEst[0], nmEst[1]))
        val nm = floatArrayOf(a, b)      // the camera's SENSOR_NOISE_PROFILE, as on the phone
        val snr = BurstAlign.snr(frames[0], w, h, black, white, nm[0], nm[1])
        val prm = BurstAlign.Companion.Params(snr)
        println("noise model a %.3g b %.3g (true %.3g %.3g) · SNR %.1f · tile %d".format(nm[0], nm[1], a, b, snr, prm.tile))
        val greys = frames.map { al.grey(it, w, h, black, white) }
        val cfg = al.config(greys[0], prm.tile)
        val refPyr = al.reference(greys[0], cfg)
        val flows = ArrayList<FloatArray>(); var fw = 0; var fh = 0
        val gains = FloatArray(n) { 1f }
        for (k in 0 until n) {
            val f = if (k == 0) null else al.align(refPyr, greys[k])
            if (f != null) { fw = f.tx; fh = f.ty; gains[k] = BurstAlign.gain(greys[0], greys[k]); println("frame $k centre shift ${al.centreShift(f).joinToString { "%.2f".format(it) }} gain %.3f".format(gains[k])) }
            flows += f?.let { al.flowTexture(it, greys[0].w, greys[0].h) } ?: FloatArray(0)
        }
        flows[0] = FloatArray(fw * fh * 4)
        f32(File(dir, "flows.f32"), flows.flatMap { it.asList() }.toFloatArray())
        val lut = BurstAlign.noiseLut(nm[0], nm[1]); f32(File(dir, "lut.f32"), lut)
        val ub = BurstAlign.unblocker(frames[0], w, h, black, white, intArrayOf(pat.indexOf(1), pat.lastIndexOf(1)), nm[0], nm[1]); f32(File(dir, "unblock.f32"), ub)
        File(dir, "frames.u16").writeBytes(ByteBuffer.allocate(n * w * h * 2).order(ByteOrder.LITTLE_ENDIAN).apply { val sb = asShortBuffer(); frames.forEach { sb.put(it) } }.array())
        // the old CPU merge, as Bayer normalised to the sensor range
        val old = RawMerge(refInp).use { m -> for (k in 1 until n) println("old " + m.add(frames[k])); m.result() }
        f32(File(dir, "old.f32"), FloatArray(w * h) { i -> val p = ((i / w) and 1) * 2 + ((i % w) and 1); ((old.data[i].toInt() and 0xFFFF) - old.black[p]) / (old.white - old.black[p]) })
        File(dir, "meta.json").writeText("""{"w":$w,"h":$h,"n":$n,"ref":0,"cfa":$cfa,"pat":[${pat.joinToString()}],"black":[${black.joinToString()}],"white":$white,
"fw":$fw,"fh":$fh,"gains":[${gains.joinToString()}],"lutN":10,"ubCols":${w / 8},"ubRows":${h / 8},
"sigmaDetail":${prm.sigmaDetail},"kDenoise":${prm.kDenoise},"dTh":${prm.dTh},"dTr":${prm.dTr},"kStretch":${prm.kStretch},"kShrink":${prm.kShrink},
"frameT":${minOf(4f, 0.6f * (n - 1))},"mover":[700,450,70,9,-4]}""")
        pool.shutdown()
        println("exported to ${dir.absolutePath}")
    }
}

package com.cameratesy.probe

import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Runs RawDevelop on the harness data (single frame, old merge, new GPU merge) -> build/mergeharness/dev_*.rgb (8-bit). */
class BurstDevelopExport {
    @Test fun develop() {
        val dir = listOf(File("build/mergeharness"), File("app/build/mergeharness")).firstOrNull { File(it, "meta.json").exists() }
        org.junit.Assume.assumeTrue("run BurstMergeExport first", dir != null); dir!!
        val w = 1024; val h = 768; val n = 6
        val id = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f); val g = floatArrayOf(1f, 1f, 1f, 1f)
        val fb = ByteBuffer.wrap(File(dir, "frames.u16").readBytes()).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val ref = ShortArray(w * h).also { fb.get(it) }
        val single = RawDevelop.Input(w, h, ref, 2, FloatArray(4) { 256f }, 4095f, g, id)
        val inputs = mutableListOf("single" to single)
        File(dir, "new.f32").takeIf { it.exists() }?.let { f ->
            val nb = ByteBuffer.wrap(f.readBytes()).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
            val pat = intArrayOf(1, 2, 0, 1)
            val planes = Array(3) { ShortArray(w * h) }
            for (i in 0 until w * h) for (c in 0 until 3) planes[c][i] = HdrBurst.enc(nb.get(i * 4 + c))
            val data = ShortArray(w * h) { i -> planes[pat[((i / w) and 1) * 2 + ((i % w) and 1)]][i] }
            val black = FloatArray(4) { HdrBurst.B0 }; val white = HdrBurst.B0 + HdrBurst.RANGE
            inputs += "new" to RawDevelop.Input(w, h, data, 2, black, white, g, id, rgb = planes)
            inputs += "newbayer" to RawDevelop.Input(w, h, data, 2, black, white, g, id)
        }
        File(dir, "old.f32").takeIf { it.exists() }?.let { f ->
            val ob = ByteBuffer.wrap(f.readBytes()).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
            val data = ShortArray(w * h) { HdrBurst.enc(ob.get(it)) }
            inputs += "old" to RawDevelop.Input(w, h, data, 2, FloatArray(4) { HdrBurst.B0 }, HdrBurst.B0 + HdrBurst.RANGE, g, id)
        }
        RawDevelop().use { d ->
            for ((name, inp) in inputs) {
                val o = d.develop(inp, 0.4f, half = false)
                val b = ByteArray(w * h * 3)
                for (i in 0 until w * h) { val p = o.argb[i]; b[i * 3] = (p shr 16).toByte(); b[i * 3 + 1] = (p shr 8).toByte(); b[i * 3 + 2] = p.toByte() }
                File(dir, "dev_$name.rgb").writeBytes(b)
                println("developed $name: ${o.info}")
            }
        }
    }
}

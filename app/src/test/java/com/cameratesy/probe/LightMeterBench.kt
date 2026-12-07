package com.cameratesy.probe

import org.junit.Test

/** Timing of one meter pass on a 4080 x 3060 frame (rows copied from a buffer, as from the RAW Image). */
class LightMeterBench {
    @Test fun timing() {
        val w = 4080; val h = 3060
        // a direct ByteBuffer read per sample, as Meter reads the RAW Image's plane
        val buf = java.nio.ByteBuffer.allocateDirect(w * h * 2).order(java.nio.ByteOrder.nativeOrder())
        for (i in 0 until w * h) buf.putShort(i * 2, (256 + (i * 7919) % 3000).toShort())
        val px = LightMeter.Px { x, y -> buf.getShort(y * w * 2 + 2 * x).toInt() and 0xFFFF }
        val f = LightMeter.Frame(w, h, px, 2, FloatArray(4) { 256f }, 4095f, FloatArray(17 * 13 * 4) { 1.2f }, 17, 13, false,
            floatArrayOf(1.9f, 1f, 1.6f), floatArrayOf(0.25f, 0.68f, 0.07f), 8_000_000L, 100, 1.8f)
        val cal = LightMeter.Cal()
        repeat(20) { LightMeter.grid(f, cal); LightMeter.spot(f, cal, 0.5f, 0.5f, 60f) }       // warm up the JIT
        val n = 30; val t0 = System.nanoTime()
        repeat(n) { val g = LightMeter.grid(f, cal); LightMeter.spot(f, cal, 0.5f, 0.5f, 60f); LightMeter.read(g, LightMeter.Mode.MATRIX) }
        println(String.format("meter pass (grid + spot + matrix): %.2f ms on this JVM", (System.nanoTime() - t0) / 1e6 / n))
        var g: LightMeter.Grid? = null
        val a = System.nanoTime(); repeat(n) { g = LightMeter.grid(f, cal) }
        val b = System.nanoTime(); repeat(n) { LightMeter.spot(f, cal, 0.5f, 0.5f, 60f) }
        val c = System.nanoTime(); repeat(n) { LightMeter.read(g!!, LightMeter.Mode.MATRIX) }
        val d = System.nanoTime(); repeat(n) { LightMeter.read(g!!, LightMeter.Mode.ETTR) }
        val e = System.nanoTime(); repeat(n) { LightMeter.read(g!!, LightMeter.Mode.CENTER) }
        val z = System.nanoTime()
        println(String.format("grid %.2f · spot %.2f · matrix %.2f · ettr %.2f · center %.2f ms", (b - a) / 1e6 / n, (c - b) / 1e6 / n, (d - c) / 1e6 / n, (e - d) / 1e6 / n, (z - e) / 1e6 / n))
    }
}

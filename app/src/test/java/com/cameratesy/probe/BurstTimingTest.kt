package com.cameratesy.probe

import org.junit.Test
import java.util.concurrent.Executors

/** CPU cost of the burst preparation at the phone's frame size (12.5 MP), for the log of what the phone will spend. */
class BurstTimingTest {
    @Test fun fullSizeTiming() {
        val w = 4080; val h = 3060; val pat = intArrayOf(1, 2, 0, 1); val black = FloatArray(4) { 256f }
        val r = java.util.Random(3)
        val base = ShortArray(w * h) { (300 + r.nextInt(2000)).toShort() }
        val mov = ShortArray(w * h) { i -> base[(i + 7 * w + 5) % base.size] }
        val pool = Executors.newFixedThreadPool(8); val al = BurstAlign(pool, 8)
        var t = System.currentTimeMillis()
        val g0 = al.grey(base, w, h, black, 4095f); val g1 = al.grey(mov, w, h, black, 4095f)
        println("grey x2 ${System.currentTimeMillis() - t} ms"); t = System.currentTimeMillis()
        val cfg = al.config(g0, 16); val ref = al.reference(g0, cfg)
        println("reference pyramid ${System.currentTimeMillis() - t} ms, levels ${cfg.tiles.size}"); t = System.currentTimeMillis()
        val f = al.align(ref, g1)
        println("align ${System.currentTimeMillis() - t} ms, centre ${al.centreShift(f).joinToString()}"); t = System.currentTimeMillis()
        al.flowTexture(f, g0.w, g0.h)
        val lut = BurstAlign.noiseLut(4e-4f, 2e-5f)
        println("lut ${System.currentTimeMillis() - t} ms"); t = System.currentTimeMillis()
        BurstAlign.unblocker(base, w, h, black, 4095f, intArrayOf(0, 3), 4e-4f, 2e-5f)
        println("unblocker ${System.currentTimeMillis() - t} ms"); t = System.currentTimeMillis()
        al.sharpness(g0)
        println("sharpness ${System.currentTimeMillis() - t} ms")
        pool.shutdown()
    }
}

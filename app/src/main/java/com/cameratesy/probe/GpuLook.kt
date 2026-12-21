package com.cameratesy.probe

import android.opengl.GLES30.*

/**
 * [PhoneLook.build] on the GPU (assets/shaders/look; tools/harness/look.html runs the same passes against the CPU's): the
 * phone's JPEG registered to the develop, taken through the inverse film LUT, their difference smoothed. The CPU tried one
 * fit after another along one parameter at a time, up to 600 correlations of 100,000 cells; here a draw correlates all 81
 * neighbours of the best fit so far (a step up, none or down in each of the 4 parameters at once), and the steps halve
 * when none is better.
 * On the photo GPU thread ([Gpu]).
 */
class GpuLook(private val c: Gpu.Ctx) {

    /** [dev]: the develop's cells ([GpuDevelop.grid]). [jpg]: the JPEG's, upright, sRGB-encoded rgb, [bw] x [bh]. */
    fun build(dev: Gpu.Tex, jpg: FloatArray, bw: Int, bh: Int, inv: CpuLut): PhoneLook.Map? {
        val gw = dev.w; val gh = dev.h; val texs = ArrayList<Gpu.Tex>()
        fun tex(w: Int, h: Int, fmt: Int) = c.tex(w, h, fmt).also { texs += it }
        fun loc(p: Int, n: String) = glGetUniformLocation(p, n)
        fun sizes(p: Int) { glUniform2i(loc(p, "uG"), gw, gh); glUniform2i(loc(p, "uB"), bw, bh) }
        try {
            val j = tex(bw, bh, GL_RGBA32F)
            c.putF(j, GL_RGBA, FloatArray(bw * bh * 4).also { a -> for (i in 0 until bw * bh) {
                val r = jpg[i * 3]; val g = jpg[i * 3 + 1]; val b = jpg[i * 3 + 2]
                a[i * 4] = r; a[i * 4 + 1] = g; a[i * 4 + 2] = b; a[i * 4 + 3] = 0.2126f * r + 0.7152f * g + 0.0722f * b } })
            val rows = List(2) { tex(MAX_K, gh, GL_RGBA32F) }; val sums = List(2) { tex(MAX_K, 1, GL_RGBA32F) }
            val (p, best) = register { fits ->
                val k = fits.size / 4
                c.draw("look", "nccrow", rows, w = k) { pr -> sizes(pr); c.bind(pr, 0, "uDev", dev); c.bind(pr, 1, "uJpg", j); glUniform4fv(loc(pr, "uP"), k, fits, 0) }
                c.draw("look", "nccsum", sums, w = k) { pr -> sizes(pr); c.bind(pr, 0, "uS0", rows[0]); c.bind(pr, 1, "uS1", rows[1]) }
                val a = c.readRgba(sums[0]); val b = c.readRgba(sums[1])
                FloatArray(k) { PhoneLook.correlation(a[it * 4].toDouble(), a[it * 4 + 1].toDouble(), a[it * 4 + 2].toDouble(), a[it * 4 + 3].toDouble(), b[it * 4].toDouble(), b[it * 4 + 1].toDouble()) }
            }
            if (best < PhoneLook.MIN_CORRELATION) return null
            val lut = tex(CpuLut.N * CpuLut.N, CpuLut.N, GL_RGB32F); c.putF(lut, GL_RGB, inv.strip())
            val raw = tex(gw, gh, GL_RGBA32F); val diff = tex(gw, gh, GL_RGBA32F)
            c.draw("look", "diff", listOf(raw)) { pr -> sizes(pr); c.bind(pr, 0, "uDev", dev); c.bind(pr, 1, "uJpg", j); c.bind(pr, 2, "uInv", lut); glUniform4f(loc(pr, "uP1"), p[0], p[1], p[2], p[3]) }
            c.draw("look", "smooth", listOf(diff)) { pr -> sizes(pr); c.bind(pr, 0, "uDev", dev); c.bind(pr, 1, "uDiff", raw) }
            fun rgb(a: FloatArray) = FloatArray(gw * gh * 3) { a[it / 3 * 4 + it % 3] }
            return PhoneLook.map(gw, gh, rgb(c.readRgba(diff)), rgb(c.readRgba(dev)), p, best)
        } finally { c.del(*texs.toTypedArray()) }
    }

    companion object {
        const val MAX_K = 81

        /** The fit with the highest correlation, from (1, 0, 0, 0): [score] correlates a batch of up to [MAX_K] fits (4 numbers each). */
        fun register(score: (FloatArray) -> FloatArray): Pair<FloatArray, Float> {
            var p = floatArrayOf(1f, 0f, 0f, 0f); var best = -2f
            val st = floatArrayOf(0.02f, 0.02f, 0.01f, 0.01f)
            var rounds = 0
            while (st[0] >= 0.0002f && rounds++ < 40) {
                val fits = FloatArray(MAX_K * 4)
                for (k in 0 until MAX_K) { var q = k; for (i in 0..3) { fits[k * 4 + i] = p[i] + (q % 3 - 1) * st[i]; q /= 3 } }
                val v = score(fits)
                val here = v[MAX_K / 2]; var top = MAX_K / 2
                for (k in 0 until MAX_K) if (v[k] > v[top] + 1e-6f) top = k
                best = maxOf(here, v[top])
                if (top == MAX_K / 2) for (i in 0..3) st[i] *= 0.5f else p = fits.copyOfRange(top * 4, top * 4 + 4)
            }
            return p to best
        }
    }
}

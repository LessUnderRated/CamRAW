package com.cameratesy.probe

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.view.View
import kotlin.math.abs
import kotlin.math.max

/**
 * HDR waits for a steady hand: while the phone moves too much this glows at the screen edges, brightest on the side
 * the camera is turning towards, as strong as the motion is over the limit. Fades out when steady.
 */
class ShakeGlow(ctx: Context) : View(ctx) {
    private val dpx = ctx.resources.displayMetrics.density
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private var dx = 0f; private var dy = 0f; private var level = 0f; private var shown = 0f
    private var on = false

    /** Turning direction on screen ([sx] right, [sy] up) and how far over the steadiness limit ([over] >= 1 = over). */
    fun update(active: Boolean, sx: Float, sy: Float, over: Float) {
        on = active; dx = sx; dy = sy; level = ((over - 0.6f) / 1.4f).coerceIn(0f, 1f)
        postInvalidateOnAnimation()
    }

    override fun onDraw(c: Canvas) {
        val target = if (on) 0.35f + 0.65f * level else 0f
        shown += (target - shown) * 0.2f
        if (shown < 0.01f && !on) { shown = 0f; return }
        val w = width.toFloat(); val h = height.toFloat(); val band = 46 * dpx
        val m = max(1e-6f, max(abs(dx), abs(dy)))
        val pulse = 0.75f + 0.25f * kotlin.math.sin(android.os.SystemClock.uptimeMillis() / 90.0).toFloat()
        // each edge: a base glow, plus more on the side the phone turns towards
        fun edge(weight: Float, x0: Float, y0: Float, x1: Float, y1: Float, l: Float, t: Float, r: Float, b: Float) {
            val a = (shown * pulse * (0.25f + 0.75f * weight.coerceIn(0f, 1f)) * 255).toInt().coerceIn(0, 255)
            if (a <= 0) return
            p.shader = LinearGradient(x0, y0, x1, y1, Color.argb(a, 255, 120, 60), Color.argb(0, 255, 120, 60), Shader.TileMode.CLAMP)
            c.drawRect(l, t, r, b, p)
        }
        edge(dx / m, w, 0f, w - band, 0f, w - band, 0f, w, h)       // right
        edge(-dx / m, 0f, 0f, band, 0f, 0f, 0f, band, h)            // left
        edge(dy / m, 0f, 0f, 0f, band, 0f, 0f, w, band)             // top
        edge(-dy / m, 0f, h, 0f, h - band, 0f, h - band, w, h)      // bottom
        postInvalidateOnAnimation()
    }
}

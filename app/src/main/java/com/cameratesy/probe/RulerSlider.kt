package com.cameratesy.probe

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Ruler-style slider: fine ticks, labelled major ticks, orange fill from the anchor (usually 0) to the value.
 * Supports continuous values or a discrete list of [steps] (e.g. f-stops).
 */
class RulerSlider(ctx: Context) : View(ctx) {
    var min = 0f; private set
    var max = 1f; private set
    var anchor = 0f; private set
    var value = 0f; private set
    private var steps: List<Float>? = null
    private var labels: List<String> = emptyList()
    var onChange: ((Float) -> Unit)? = null
    var onRelease: (() -> Unit)? = null

    private val dp = resources.displayMetrics.density
    private val accent = Color.rgb(255, 110, 60)
    private val tick = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(150, 255, 255, 255); strokeWidth = 1f * dp }
    private val major = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(230, 255, 255, 255); strokeWidth = 1.3f * dp }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = accent; strokeWidth = 3f * dp }
    private val thumb = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = accent }
    private val thumbRing = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(120, 0, 0, 0); style = Paint.Style.STROKE; strokeWidth = 2f * dp }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(170, 170, 175); textSize = 9.5f * dp; textAlign = Paint.Align.CENTER }
    private var lastMajor = -1

    /** Continuous range. */
    fun setRange(min: Float, max: Float, anchor: Float, value: Float, labels: List<String>) {
        this.min = min; this.max = max; this.anchor = anchor; this.steps = null; this.labels = labels
        this.value = value.coerceIn(min, max); invalidate()
    }

    /** Discrete steps (value snaps to one of them); labels drawn under each step. */
    fun setSteps(steps: List<Float>, value: Float, labels: List<String>) {
        this.steps = steps; this.min = 0f; this.max = (steps.size - 1).toFloat(); this.anchor = 0f; this.labels = labels
        this.value = steps.indices.minByOrNull { abs(steps[it] - value) }!!.toFloat(); invalidate()
    }

    fun current(): Float = steps?.get(value.roundToInt().coerceIn(0, steps!!.size - 1)) ?: value

    private val padX get() = 18f * dp
    private fun xOf(v: Float) = padX + (v - min) / (max - min) * (width - 2 * padX)
    private fun vOf(x: Float) = min + ((x - padX) / (width - 2 * padX)).coerceIn(0f, 1f) * (max - min)

    override fun onMeasure(w: Int, h: Int) = setMeasuredDimension(MeasureSpec.getSize(w), (58 * dp).toInt())

    override fun onDraw(c: Canvas) {
        val top = 8 * dp; val bottom = 34 * dp; val mid = (top + bottom) / 2
        val n = 60
        for (i in 0..n) {
            val x = padX + i * (width - 2 * padX) / n
            val isMajor = i % 15 == 0
            val len = if (isMajor) (bottom - top) else (bottom - top) * 0.55f
            c.drawLine(x, mid - len / 2, x, mid + len / 2, if (isMajor) major else tick)
        }
        val xa = xOf(anchor); val xv = xOf(value)
        c.drawRect(RectF(minOf(xa, xv), top + 6 * dp, maxOf(xa, xv), bottom - 6 * dp), fill.apply { alpha = 210 })
        fill.alpha = 255
        val r = RectF(xv - 3.5f * dp, top - 2 * dp, xv + 3.5f * dp, bottom + 2 * dp)
        c.drawRoundRect(r, 4 * dp, 4 * dp, thumbRing)
        c.drawRoundRect(r, 4 * dp, 4 * dp, thumb)
        if (labels.isNotEmpty()) {
            val y = bottom + 17 * dp
            labels.forEachIndexed { i, s ->
                val x = padX + i * (width - 2 * padX) / (labels.size - 1).coerceAtLeast(1)
                c.drawText(s, x, y, text)
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                var v = vOf(e.x)
                if (steps != null) v = v.roundToInt().toFloat()
                if (v != value) {
                    value = v
                    val m = ((value - min) / (max - min) * 4).roundToInt()
                    if (m != lastMajor && abs((value - min) / (max - min) * 4 - m) < 0.03f) {
                        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK); lastMajor = m
                    }
                    if (steps != null) performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    invalidate(); onChange?.invoke(current())
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { onRelease?.invoke(); return true }
        }
        return super.onTouchEvent(e)
    }
}

package com.cameratesy.probe

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.widget.OverScroller
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Rotating arc dial: a white arc with ticks that spins under the thumb (drag or fling), a fixed
 * centre index, haptic ticks (stronger on major ticks). Drop-in for RulerSlider (same API).
 */
class ArcDial(ctx: Context) : View(ctx) {
    var min = 0f; private set
    var max = 1f; private set
    var anchor = 0f; private set
    var value = 0f; private set
    private var steps: List<Float>? = null
    private var labels: List<String> = emptyList()
    var onChange: ((Float) -> Unit)? = null
    var onRelease: (() -> Unit)? = null
    var title: String = ""
    var valueText: (Float) -> String = { String.format("%.2f", it) }

    private val dp = resources.displayMetrics.density
    private val accent = Color.rgb(255, 110, 60)
    private val arcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(220, 255, 255, 255); style = Paint.Style.STROKE; strokeWidth = 1.6f * dp; strokeCap = Paint.Cap.ROUND }
    private val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; strokeCap = Paint.Cap.ROUND }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 10f * dp; textAlign = Paint.Align.CENTER }
    private val valuePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 13f * dp; textAlign = Paint.Align.CENTER; isFakeBoldText = true }
    private val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(170, 255, 255, 255); textSize = 9.5f * dp; textAlign = Paint.Align.CENTER; letterSpacing = 0.12f }
    private val indexPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = accent }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = accent; style = Paint.Style.STROKE; strokeWidth = 3f * dp; strokeCap = Paint.Cap.ROUND }

    private val scroller = OverScroller(ctx)
    private var velocity: VelocityTracker? = null
    private var lastX = 0f
    private var lastTickIndex = Int.MIN_VALUE
    private var lastHaptic = 0L
    private val vibrator: Vibrator? = (ctx.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
    private val richHaptics = vibrator?.areAllPrimitivesSupported(VibrationEffect.Composition.PRIMITIVE_LOW_TICK, VibrationEffect.Composition.PRIMITIVE_TICK) == true

    // geometry
    private val radius get() = width * 1.15f
    private val tickDeg get() = if (steps != null) 7f else 3.2f          // angular spacing between ticks
    private val ticksPerUnit get() = if (steps != null) 1f else 40f / (max - min)   // continuous: 40 ticks over the range
    private val majorEvery get() = if (steps != null) 1 else 10

    fun setRange(min: Float, max: Float, anchor: Float, value: Float, labels: List<String>) {
        this.min = min; this.max = max; this.anchor = anchor; this.steps = null; this.labels = labels
        this.value = value.coerceIn(min, max); lastTickIndex = Int.MIN_VALUE; invalidate()
    }

    fun setSteps(steps: List<Float>, value: Float, labels: List<String>) {
        this.steps = steps; this.min = 0f; this.max = (steps.size - 1).toFloat(); this.anchor = 0f; this.labels = labels
        this.value = steps.indices.minByOrNull { abs(steps[it] - value) }!!.toFloat(); lastTickIndex = Int.MIN_VALUE; invalidate()
    }

    fun current(): Float = steps?.get(value.roundToInt().coerceIn(0, steps!!.size - 1)) ?: value

    override fun onMeasure(w: Int, h: Int) = setMeasuredDimension(MeasureSpec.getSize(w), (104 * dp).toInt())

    private fun tickToValue(t: Float) = min + t / ticksPerUnit
    private fun valueToTick(v: Float) = (v - min) * ticksPerUnit

    override fun onDraw(c: Canvas) {
        val w = width.toFloat(); val R = radius
        val cx = w / 2f; val top = 40 * dp; val cy = top + R
        val half = Math.toDegrees(asin((w / 2f - 6 * dp) / R).toDouble()).toFloat()
        // arc
        val path = Path()
        for (k in 0..60) {
            val a = Math.toRadians((-half + 2 * half * k / 60f).toDouble())
            val x = cx + R * sin(a).toFloat(); val y = cy - R * cos(a).toFloat()
            if (k == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        c.drawPath(path, arcPaint)
        // filled segment from anchor to value (continuous ranges)
        val cur = valueToTick(value)
        if (steps == null) {
            val aDeg = (valueToTick(anchor) - cur) * tickDeg
            val from = aDeg.coerceIn(-half, half)
            if (abs(from) > 0.5f) {
                val p2 = Path()
                for (k in 0..24) {
                    val a = Math.toRadians((from * k / 24f).toDouble())
                    val x = cx + R * sin(a).toFloat(); val y = cy - R * cos(a).toFloat()
                    if (k == 0) p2.moveTo(x, y) else p2.lineTo(x, y)
                }
                c.drawPath(p2, fillPaint)
            }
        }
        // ticks (rotate with value)
        val totalTicks = valueToTick(max).roundToInt()
        val first = floor(cur - half / tickDeg).toInt().coerceAtLeast(0)
        val last = (cur + half / tickDeg).toInt().coerceAtMost(totalTicks)
        for (i in first..last) {
            val deg = (i - cur) * tickDeg
            if (abs(deg) > half) continue
            val fade = (1f - abs(deg) / half).coerceIn(0f, 1f)
            val isMajor = i % majorEvery == 0
            val a = Math.toRadians(deg.toDouble())
            val len = (if (isMajor) 13f else 7f) * dp
            val x0 = cx + R * sin(a).toFloat(); val y0 = cy - R * cos(a).toFloat()
            val x1 = cx + (R - len) * sin(a).toFloat(); val y1 = cy - (R - len) * cos(a).toFloat()
            tickPaint.alpha = (60 + 195 * fade).toInt(); tickPaint.strokeWidth = (if (isMajor) 1.8f else 1.1f) * dp
            c.drawLine(x0, y0 + 3 * dp, x1, y1 + 3 * dp, tickPaint)
            if (isMajor) {
                val lbl = majorLabel(i) ?: continue
                val lx = cx + (R - 27 * dp) * sin(a).toFloat(); val ly = cy - (R - 27 * dp) * cos(a).toFloat()
                labelPaint.alpha = (40 + 215 * fade).toInt()
                c.drawText(lbl, lx, ly + 4 * dp, labelPaint)
            }
        }
        // fixed centre index + value/title
        val ix = cx; val iy = top - 1 * dp
        val tri = Path().apply { moveTo(ix - 4.5f * dp, iy - 6 * dp); lineTo(ix + 4.5f * dp, iy - 6 * dp); lineTo(ix, iy); close() }
        c.drawPath(tri, indexPaint)
        c.drawText(valueText(current()), cx, iy - 10 * dp, valuePaint)
        if (title.isNotEmpty()) c.drawText(title, cx, iy - 26 * dp, titlePaint)
    }

    private fun majorLabel(tick: Int): String? {
        if (steps != null) return labels.getOrNull(tick)
        if (labels.isEmpty()) return null
        val idx = tick / majorEvery          // 0..4 for 40 ticks
        return labels.getOrNull(idx * (labels.size - 1) / 4)?.takeIf { (idx * (labels.size - 1)) % 4 == 0 }
    }

    // ---------------------------------------------------------------- input

    private fun moveBy(dxPx: Float) {
        val dDeg = Math.toDegrees((dxPx / radius).toDouble()).toFloat()
        var v = value - dDeg / tickDeg / ticksPerUnit
        v = v.coerceIn(min, max)
        setValueInternal(v)
    }

    private fun setValueInternal(v: Float) {
        val nv = if (steps != null) v else v
        if (nv == value) return
        value = nv
        val ti = floor(valueToTick(if (steps != null) value + 0.5f else value)).toInt()
        if (ti != lastTickIndex) {
            if (lastTickIndex != Int.MIN_VALUE) haptic(ti % majorEvery == 0)
            lastTickIndex = ti
            if (steps != null) onChange?.invoke(current())
        }
        if (steps == null) onChange?.invoke(current())
        invalidate()
    }

    private fun haptic(major: Boolean) {
        val now = System.currentTimeMillis(); if (now - lastHaptic < 14) return; lastHaptic = now
        try {
            if (richHaptics) { vibrator?.vibrate(VibrationEffect.startComposition()
                .addPrimitive(if (major) VibrationEffect.Composition.PRIMITIVE_TICK else VibrationEffect.Composition.PRIMITIVE_LOW_TICK, if (major) 0.9f else 0.55f).compose()); return }
        } catch (_: Throwable) { /* fall through to the view haptic, never crash on feedback */ }
        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                scroller.forceFinished(true); parent?.requestDisallowInterceptTouchEvent(true)
                velocity = VelocityTracker.obtain(); velocity?.addMovement(e); lastX = e.x
                if (lastTickIndex == Int.MIN_VALUE) lastTickIndex = floor(valueToTick(value)).toInt()
            }
            MotionEvent.ACTION_MOVE -> { velocity?.addMovement(e); moveBy(e.x - lastX); lastX = e.x }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                velocity?.addMovement(e); velocity?.computeCurrentVelocity(1000)
                val vx = velocity?.xVelocity ?: 0f; velocity?.recycle(); velocity = null
                if (abs(vx) > 300) { scroller.fling(0, 0, vx.toInt(), 0, Int.MIN_VALUE, Int.MAX_VALUE, 0, 0); lastX = 0f; postOnAnimation(flingStep) }
                else settle()
            }
        }
        return true
    }

    private val flingStep = object : Runnable {
        override fun run() {
            if (scroller.computeScrollOffset()) {
                val x = scroller.currX.toFloat(); moveBy(x - lastX); lastX = x
                if (value <= min || value >= max) { scroller.forceFinished(true); settle(); return }
                postOnAnimation(this)
            } else settle()
        }
    }

    private fun settle() {
        if (steps != null) { val snapped = value.roundToInt().toFloat(); if (snapped != value) { value = snapped; invalidate() }; onChange?.invoke(current()) }
        onRelease?.invoke()
    }
}

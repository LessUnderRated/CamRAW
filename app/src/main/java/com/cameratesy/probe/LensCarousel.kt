package com.cameratesy.probe

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.animation.ValueAnimator
import android.widget.OverScroller
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Horizontal lens wheel: the lens under the centre index is the selection. Drag or fling; every lens that
 * crosses the centre ticks the haptic motor and is reported via [onSelect] immediately (so the live view
 * updates while scrolling); on release it snaps to the nearest lens.
 */
class LensCarousel(ctx: Context) : View(ctx) {
    class Item(val title: String, val sub: String, val image: Bitmap?)

    var items: List<Item> = emptyList(); private set
    var onSelect: ((Int) -> Unit)? = null
    var selected = 0; private set

    private val dp = resources.displayMetrics.density
    private val spacing get() = 74 * dp
    private var pos = 0f                       // fractional item index at the centre
    private val scroller = OverScroller(ctx)
    private var velocity: VelocityTracker? = null
    private var lastX = 0f; private var downX = 0f; private var dragging = false
    private var snapAnim: ValueAnimator? = null
    private var lastHaptic = 0L

    private val accent = Color.rgb(255, 110, 60)
    private val imgPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 12f * dp; textAlign = Paint.Align.CENTER; isFakeBoldText = true }
    private val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(170, 255, 255, 255); textSize = 10f * dp; textAlign = Paint.Align.CENTER }
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1.5f * dp; color = Color.argb(150, 255, 255, 255) }
    private val indexPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = accent }
    private val vibrator: Vibrator? = (ctx.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
    private val richHaptics = try { vibrator?.areAllPrimitivesSupported(VibrationEffect.Composition.PRIMITIVE_TICK) == true } catch (_: Throwable) { false }

    fun setItems(list: List<Item>, sel: Int) {
        items = list; selected = sel.coerceIn(0, (list.size - 1).coerceAtLeast(0)); pos = selected.toFloat(); invalidate()
    }

    fun setSelected(i: Int) { snapAnim?.cancel(); selected = i; pos = i.toFloat(); invalidate() }

    override fun onMeasure(w: Int, h: Int) = setMeasuredDimension(MeasureSpec.getSize(w), (108 * dp).toInt())

    override fun onDraw(c: Canvas) {
        if (items.isEmpty()) return
        val cx = width / 2f; val cy = 44 * dp
        val base = 58 * dp
        // centre ring + index
        c.drawCircle(cx, cy, base / 2f + 6 * dp, ringPaint)
        c.drawCircle(cx, cy - base / 2f - 10 * dp, 2.5f * dp, indexPaint)
        // draw far items first so the centre one sits on top
        val order = items.indices.sortedByDescending { abs(it - pos) }
        for (i in order) {
            val d = i - pos
            val x = cx + d * spacing
            if (x < -spacing || x > width + spacing) continue
            val ad = abs(d)
            val s = (1f - 0.22f * ad.coerceAtMost(2f)) * base
            val edge = (1f - ((abs(x - cx) - (width / 2f - spacing)) / spacing).coerceIn(0f, 1f))   // fade at the sides
            imgPaint.alpha = ((1f - 0.45f * ad.coerceAtMost(1.5f)) * 255 * edge).toInt().coerceIn(0, 255)
            items[i].image?.let { c.drawBitmap(it, null, RectF(x - s / 2, cy - s / 2, x + s / 2, cy + s / 2), imgPaint) }
        }
        val it = items[pos.roundToInt().coerceIn(0, items.size - 1)]
        c.drawText(it.title, cx, cy + base / 2f + 22 * dp, titlePaint)
        c.drawText(it.sub, cx, cy + base / 2f + 36 * dp, subPaint)
    }

    // ------------------------------------------------------------------ input

    private fun setPos(p: Float) {
        pos = p.coerceIn(-0.45f, items.size - 1 + 0.45f)
        val idx = pos.roundToInt().coerceIn(0, items.size - 1)
        if (idx != selected) { selected = idx; tick(); onSelect?.invoke(idx) }
        invalidate()
    }

    private fun tick() {
        val now = System.currentTimeMillis(); if (now - lastHaptic < 25) return; lastHaptic = now
        try {
            if (richHaptics) { vibrator?.vibrate(VibrationEffect.startComposition().addPrimitive(VibrationEffect.Composition.PRIMITIVE_TICK, 0.8f).compose()); return }
        } catch (_: Throwable) { }
        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (items.isEmpty()) return false
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                scroller.forceFinished(true); snapAnim?.cancel(); parent?.requestDisallowInterceptTouchEvent(true)
                velocity = VelocityTracker.obtain(); velocity?.addMovement(e); lastX = e.x; downX = e.x; dragging = false
            }
            MotionEvent.ACTION_MOVE -> {
                velocity?.addMovement(e)
                if (abs(e.x - downX) > 6 * dp) dragging = true
                setPos(pos - (e.x - lastX) / spacing); lastX = e.x
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                velocity?.addMovement(e); velocity?.computeCurrentVelocity(1000)
                val vx = velocity?.xVelocity ?: 0f; velocity?.recycle(); velocity = null
                if (!dragging && e.actionMasked == MotionEvent.ACTION_UP) {
                    // tap: jump to the tapped lens
                    val target = (pos + (e.x - width / 2f) / spacing).roundToInt().coerceIn(0, items.size - 1)
                    snapTo(target.toFloat())
                } else if (abs(vx) > 400) {
                    scroller.fling(0, 0, vx.toInt(), 0, Int.MIN_VALUE, Int.MAX_VALUE, 0, 0); lastX = 0f; postOnAnimation(flingStep)
                } else snapTo(pos.roundToInt().toFloat())
            }
        }
        return true
    }

    private val flingStep = object : Runnable {
        override fun run() {
            if (scroller.computeScrollOffset()) {
                val x = scroller.currX.toFloat(); setPos(pos - (x - lastX) / spacing); lastX = x
                if (pos <= -0.4f || pos >= items.size - 1 + 0.4f || abs(scroller.currVelocity) < 250f) { scroller.forceFinished(true); snapTo(pos.roundToInt().toFloat()); return }
                postOnAnimation(this)
            } else snapTo(pos.roundToInt().toFloat())
        }
    }

    private fun snapTo(target: Float) {
        val t = target.coerceIn(0f, (items.size - 1).toFloat())
        snapAnim?.cancel()
        snapAnim = ValueAnimator.ofFloat(pos, t).apply {
            duration = (120 + 160 * abs(t - pos)).toLong().coerceAtMost(420); interpolator = DecelerateInterpolator(1.6f)
            addUpdateListener { setPos(it.animatedValue as Float) }
            start()
        }
    }
}

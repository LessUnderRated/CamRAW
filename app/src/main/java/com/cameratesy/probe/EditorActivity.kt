package com.cameratesy.probe

import android.annotation.SuppressLint
import android.app.Activity
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.ExifInterface
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.min

/** Lens editor: presets + BLUR / CHROMA / SWIRL / SHAPE / LIGHT controls, tap-to-focus, hold to compare, save. */
class EditorActivity : Activity() {

    private val ui = Handler(Looper.getMainLooper())
    private val work = Executors.newSingleThreadExecutor()
    private val dp by lazy { resources.displayMetrics.density }
    private val accent = Color.rgb(255, 110, 60)

    private lateinit var lenses: List<Lens>
    private var lens: Lens? = null
    private val params = LensParams()
    private var phoneEq = 26f
    private var full: Bitmap? = null
    private var preview: Bitmap? = null
    private var depth: DepthEngine.DepthMap? = null
    private var renderer: GlRenderer? = null
    private var focusUv = floatArrayOf(0.5f, 0.5f)
    private var lastFrame: Bitmap? = null
    private var lastRenderMs = 0L
    private var comparing = false

    // views
    private lateinit var title: TextView
    private lateinit var subtitle: TextView
    private lateinit var image: ImageView
    private lateinit var overlay: Overlay
    private lateinit var pillText: TextView
    private lateinit var tabRow: LinearLayout
    private lateinit var panel: FrameLayout
    private var currentTab = "PRESET"
    private val subSel = HashMap<String, Int>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        lenses = Lens.loadAll(this)
        buildUi()
        val uri = intent.data ?: run { finish(); return }
        phoneEq = intent.getFloatExtra("phoneEq", 0f)
        setPill("Loading photo…")
        work.execute { load(uri) }
    }

    // ------------------------------------------------------------------ loading

    private fun load(uri: Uri) {
        try {
            val (bmp, eqFromExif) = decode(uri)
            if (phoneEq <= 0f) phoneEq = eqFromExif
            full = bmp
            val s = 1440f / max(bmp.width, bmp.height)
            val pv = if (s < 1f) Bitmap.createScaledBitmap(bmp, (bmp.width * s).toInt(), (bmp.height * s).toInt(), true) else bmp
            preview = pv
            ui.post { image.setImageBitmap(pv) }
            setPill("${DepthEngine.status}")
            val waitStart = System.currentTimeMillis()
            while (!DepthEngine.warmUp(this).isDone) {
                setPill("${DepthEngine.status} ${(System.currentTimeMillis() - waitStart) / 1000}s"); Thread.sleep(250)
            }
            setPill("Estimating depth…")
            val d = DepthEngine.estimate(this, pv, phoneEq)
            depth = d
            renderer = GlRenderer(this).also { it.setImage(pv); it.setDepth(d, pv) }
            params.focusD = d.metersAt(focusUv[0], focusUv[1])
            ui.post { selectLens(lenses.firstOrNull { it.id == "planar50" } ?: lenses[0]) }
        } catch (t: Throwable) {
            setPill("Error: ${t.message}")
            ui.post { Toast.makeText(this, "Failed: ${t.message}", Toast.LENGTH_LONG).show() }
        }
    }

    private fun decode(uri: Uri): Pair<Bitmap, Float> {
        val bytes = contentResolver.openInputStream(uri)!!.use { it.readBytes() }
        val exif = ExifInterface(bytes.inputStream())
        val eq = exif.getAttributeInt(ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM, 0).toFloat().takeIf { it > 0 } ?: 26f
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        var sample = 1
        while (max(bounds.outWidth, bounds.outHeight) / sample > 4096) sample *= 2
        var bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply {
            inSampleSize = sample; inPreferredConfig = Bitmap.Config.ARGB_8888
        })
        val rot = when (exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
            ExifInterface.ORIENTATION_ROTATE_90 -> 90f; ExifInterface.ORIENTATION_ROTATE_180 -> 180f
            ExifInterface.ORIENTATION_ROTATE_270 -> 270f; else -> 0f
        }
        if (rot != 0f) bmp = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, Matrix().apply { postRotate(rot) }, true)
        return bmp to eq
    }

    // ------------------------------------------------------------------ rendering

    private val renderLock = Object()
    private var generation = 0
    private var renderRunning = false

    private fun requestRender() {
        synchronized(renderLock) {
            generation++
            if (renderRunning) return
            renderRunning = true
        }
        work.execute { renderLoop() }
    }

    private fun renderLoop() {
        while (true) {
            val gen: Int
            synchronized(renderLock) { gen = generation }
            val r = renderer; val l = lens
            if (r == null || l == null) { synchronized(renderLock) { renderRunning = false }; return }
            try {
                val f = r.render(l, params.copy(), phoneEq, 96)
                lastRenderMs = f.ms
                ui.post { lastFrame = f.bitmap; if (!comparing) image.setImageBitmap(f.bitmap); updatePill() }
            } catch (t: Throwable) { setPill("Render error: ${t.message}") }
            synchronized(renderLock) {
                if (generation == gen) {
                    renderRunning = false
                    // idle: refine with more samples after a short pause
                    ui.postDelayed({ refine(gen) }, 450)
                    return
                }
            }
        }
    }

    private fun refine(gen: Int) {
        synchronized(renderLock) { if (generation != gen || renderRunning) return; renderRunning = true }
        work.execute {
            try {
                val r = renderer; val l = lens
                if (r != null && l != null) {
                    val f = r.render(l, params.copy(), phoneEq, 288)
                    synchronized(renderLock) { if (generation == gen) ui.post { lastFrame = f.bitmap; if (!comparing) image.setImageBitmap(f.bitmap) } }
                }
            } finally {
                synchronized(renderLock) { renderRunning = false }
                synchronized(renderLock) { if (generation != gen) ui.post { requestRender() } }
            }
        }
    }

    private fun save() {
        val r = renderer ?: return; val l = lens ?: return; val f = full ?: return; val pv = preview ?: return
        setPill("Rendering full resolution ${f.width}×${f.height}…")
        work.execute {
            try {
                r.setImage(f)
                val t0 = System.currentTimeMillis()
                val out = r.render(l, params.copy(), phoneEq, 384, strips = true).bitmap
                r.trim(); r.setImage(pv)
                val name = "CameraTesy_${l.id}_${System.currentTimeMillis()}.jpg"
                val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, name); put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                    put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/CameraTesy")
                })!!
                contentResolver.openOutputStream(uri)!!.use { out.compress(Bitmap.CompressFormat.JPEG, 95, it) }
                setPill("Saved ${out.width}×${out.height} in ${(System.currentTimeMillis() - t0) / 1000.0}s → Pictures/CameraTesy")
                ui.post { Toast.makeText(this, "Saved to Pictures/CameraTesy", Toast.LENGTH_SHORT).show() }
            } catch (t: Throwable) {
                setPill("Save failed: ${t.message}")
                try { r.trim(); r.setImage(pv) } catch (_: Throwable) {}
            }
        }
    }

    // ------------------------------------------------------------------ UI

    private fun setPill(s: String) = ui.post { pillText.text = s }

    private fun updatePill() {
        val d = depth ?: return
        pillText.text = String.format(Locale.US, "● %s %d ms · %.2f m · %d ms", d.backend, d.ms, params.focusD, lastRenderMs)
    }

    private fun updateTitle() {
        val l = lens ?: return
        title.text = if (l.isNative) "NATIVE" else String.format(Locale.US, "%s · f/%s", l.name.uppercase(Locale.US), fmtF(params.fNumber))
        subtitle.text = if (l.isNative) "NO LENS EMULATION" else "${l.maker.uppercase(Locale.US)} · ${l.focal.toInt()}MM · ${l.format} · ${if (params.equiv) "EQUIV MAG" else "REAL DIST"}"
    }

    private fun fmtF(f: Float) = if (f < 10f) String.format(Locale.US, "%.1f", f) else f.toInt().toString()

    private fun text(s: String, size: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
        text = s; textSize = size; setTextColor(color); if (bold) typeface = Typeface.DEFAULT_BOLD
    }

    private fun roundBg(color: Int, radius: Float, stroke: Int = 0, strokeColor: Int = 0) = GradientDrawable().apply {
        cornerRadius = radius * dp; setColor(color); if (stroke > 0) setStroke((stroke * dp).toInt(), strokeColor)
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.rgb(10, 10, 12)) }

        // top bar
        val bar = FrameLayout(this).apply { setPadding((14 * dp).toInt(), (40 * dp).toInt(), (14 * dp).toInt(), (10 * dp).toInt()) }
        val back = text("‹", 30f, Color.WHITE).apply {
            gravity = Gravity.CENTER; background = roundBg(Color.rgb(28, 28, 31), 30f); setOnClickListener { finish() }
        }
        bar.addView(back, FrameLayout.LayoutParams((52 * dp).toInt(), (52 * dp).toInt(), Gravity.START or Gravity.CENTER_VERTICAL))
        val titles = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL }
        title = text("", 17f, Color.WHITE, true).apply { typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD) }
        subtitle = text("", 10.5f, Color.rgb(150, 150, 155)).apply { typeface = Typeface.MONOSPACE; letterSpacing = 0.12f }
        titles.addView(title); titles.addView(subtitle)
        bar.addView(titles, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.CENTER))
        val saveBtn = text("Save", 16f, accent, true).apply {
            gravity = Gravity.CENTER; background = roundBg(Color.rgb(28, 28, 31), 30f); setOnClickListener { save() }
        }
        bar.addView(saveBtn, FrameLayout.LayoutParams((72 * dp).toInt(), (52 * dp).toInt(), Gravity.END or Gravity.CENTER_VERTICAL))
        root.addView(bar)

        // image
        val box = FrameLayout(this)
        image = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
        box.addView(image, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        overlay = Overlay(this)
        box.addView(overlay, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        pillText = text("", 12f, Color.WHITE).apply {
            typeface = Typeface.MONOSPACE; background = roundBg(Color.argb(190, 18, 18, 20), 8f, 1, Color.rgb(60, 60, 64))
            setPadding((10 * dp).toInt(), (5 * dp).toInt(), (10 * dp).toInt(), (5 * dp).toInt())
        }
        box.addView(pillText, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.TOP or Gravity.START).apply {
            setMargins((12 * dp).toInt(), (8 * dp).toInt(), 0, 0) })
        root.addView(box, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))

        // tabs
        val tabScroll = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false }
        tabRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding((10 * dp).toInt(), (14 * dp).toInt(), (10 * dp).toInt(), (6 * dp).toInt()) }
        for (t in listOf("PRESET", "BLUR", "CHROMA", "SWIRL", "SHAPE", "LIGHT")) {
            tabRow.addView(text(t, 15f, Color.rgb(170, 170, 175), true).apply {
                tag = t; setPadding((16 * dp).toInt(), (8 * dp).toInt(), (16 * dp).toInt(), (8 * dp).toInt())
                setOnClickListener { selectTab(t) }
            })
        }
        tabScroll.addView(tabRow)
        root.addView(tabScroll)

        panel = FrameLayout(this).apply { setPadding(0, (6 * dp).toInt(), 0, (28 * dp).toInt()) }
        root.addView(panel, LinearLayout.LayoutParams(MATCH_PARENT, (210 * dp).toInt()))
        setContentView(root)
        selectTab("PRESET")
    }

    private fun selectTab(t: String) {
        currentTab = t
        for (i in 0 until tabRow.childCount) {
            val v = tabRow.getChildAt(i) as TextView
            val on = v.tag == t
            v.setTextColor(if (on) Color.WHITE else Color.rgb(160, 160, 165))
            v.background = if (on) roundBg(Color.rgb(36, 36, 40), 20f, 1, Color.rgb(70, 70, 75)) else null
        }
        panel.removeAllViews()
        if (t == "PRESET") panel.addView(lensStrip()) else panel.addView(controlPanel(t))
    }

    private fun selectLens(l: Lens) {
        lens = l
        params.applyLens(l)
        updateTitle()
        if (currentTab == "PRESET") { panel.removeAllViews(); panel.addView(lensStrip()) }
        requestRender()
    }

    private fun lensStrip(): View {
        val sc = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false }
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding((12 * dp).toInt(), (10 * dp).toInt(), (12 * dp).toInt(), 0) }
        for (l in lenses) {
            val on = l.id == lens?.id
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
                setPadding((14 * dp).toInt(), (12 * dp).toInt(), (14 * dp).toInt(), (12 * dp).toInt())
                background = roundBg(if (on) Color.rgb(34, 34, 38) else Color.rgb(20, 20, 23), 14f, if (on) 2 else 1,
                    if (on) accent else Color.rgb(48, 48, 52))
                setOnClickListener { selectLens(l) }
            }
            card.addView(LensGlyph(this, l, on), LinearLayout.LayoutParams((78 * dp).toInt(), (78 * dp).toInt()))
            card.addView(text(l.maker.uppercase(Locale.US), 10.5f, Color.rgb(150, 150, 155)).apply { letterSpacing = 0.1f; setPadding(0, (8 * dp).toInt(), 0, 0) })
            card.addView(text(l.name, 14.5f, Color.WHITE, true))
            card.addView(text(if (l.isNative) "phone" else "${l.focal.toInt()}mm", 12.5f, if (on) accent else Color.rgb(170, 170, 175)))
            card.addView(text(if (l.isNative) "no effect" else "f/${fmtF(l.maxF)} · ${l.format}", 12.5f, if (on) accent else Color.rgb(170, 170, 175)))
            row.addView(card, LinearLayout.LayoutParams((128 * dp).toInt(), WRAP_CONTENT).apply { setMargins((5 * dp).toInt(), 0, (5 * dp).toInt(), 0) })
        }
        sc.addView(row)
        return sc
    }

    // A control on a tab: either a slider bound to a param, a stepped slider, or a two-way toggle.
    private class Ctl(
        val label: String, val min: Float = 0f, val max: Float = 1f, val anchor: Float = 0f,
        val labels: List<String> = listOf("0", "0.25", "0.5", "0.75", "1"),
        val get: (LensParams) -> Float = { 0f }, val set: (LensParams, Float) -> Unit = { _, _ -> },
        val steps: ((Lens) -> List<Float>)? = null, val fmt: (Float) -> String = { String.format(Locale.US, "%.2f", it) },
        val toggle: Pair<String, String>? = null,
    )

    private val pm5 = listOf("-1", "-0.5", "0", "+0.5", "+1")

    private fun controls(tab: String): List<Ctl> = when (tab) {
        "BLUR" -> listOf(
            Ctl("APERTURE", get = { it.fNumber }, set = { p, v -> p.fNumber = v }, steps = { LensMath.apertures(it.maxF) }, fmt = { "f/" + fmtF(it) }),
            Ctl("STRENGTH", 0f, 2f, 1f, listOf("0", "0.5", "1×", "1.5", "2×"), { it.strength }, { p, v -> p.strength = v }, fmt = { String.format(Locale.US, "%.2f×", it) }),
            Ctl("MAPPING", toggle = "EQUIV MAG" to "REAL DIST"),
        )
        "CHROMA" -> listOf(
            Ctl("DISPERSION", get = { it.disp }, set = { p, v -> p.disp = v }),
            Ctl("LATERAL", -1f, 1f, 0f, pm5, { it.lateral }, { p, v -> p.lateral = v }),
        )
        "SWIRL" -> listOf(
            Ctl("SWIRL", get = { it.swirl }, set = { p, v -> p.swirl = v }),
            Ctl("CAT'S EYE", get = { it.cat }, set = { p, v -> p.cat = v }),
        )
        "SHAPE" -> listOf(
            Ctl("BLADES", 0f, 16f, 0f, listOf("○", "4", "8", "12", "16"), { it.blades }, { p, v -> p.blades = if (v < 2.5f) 0f else Math.round(v).toFloat() },
                fmt = { if (it < 2.5f) "round" else "${Math.round(it)} blades" }),
            Ctl("ROUNDNESS", get = { it.round }, set = { p, v -> p.round = v }),
            Ctl("ROTATION", 0f, 60f, 0f, listOf("0°", "15°", "30°", "45°", "60°"), { it.rot }, { p, v -> p.rot = v }, fmt = { "${Math.round(it)}°" }),
            Ctl("RIM", -1f, 1f, 0f, pm5, { it.rim }, { p, v -> p.rim = v }),
        )
        "LIGHT" -> listOf(
            Ctl("EXPOSURE", -2f, 2f, 0f, listOf("-2", "-1", "0", "+1", "+2"), { it.exposure }, { p, v -> p.exposure = v }, fmt = { String.format(Locale.US, "%+.1f EV", it) }),
            Ctl("HIGHLIGHTS", get = { it.highlights }, set = { p, v -> p.highlights = v }),
            Ctl("BLOOM", get = { it.bloom }, set = { p, v -> p.bloom = v }),
            Ctl("VIGNETTE", get = { it.vignette }, set = { p, v -> p.vignette = v }),
            Ctl("GRAIN", get = { it.grain }, set = { p, v -> p.grain = v }),
        )
        else -> emptyList()
    }

    private fun controlPanel(tab: String): View {
        val ctls = controls(tab)
        val sel = (subSel[tab] ?: 0).coerceIn(0, ctls.size - 1)
        val c = ctls[sel]
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val valueLabel = text("", 14f, accent, true).apply { typeface = Typeface.MONOSPACE; gravity = Gravity.END; setPadding(0, 0, (22 * dp).toInt(), 0) }
        col.addView(valueLabel, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        if (c.toggle != null) {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding((20 * dp).toInt(), (14 * dp).toInt(), (20 * dp).toInt(), (14 * dp).toInt()) }
            for ((i, lbl) in listOf(c.toggle.first, c.toggle.second).withIndex()) {
                val on = (i == 0) == params.equiv
                row.addView(text(lbl, 15f, if (on) Color.WHITE else Color.rgb(160, 160, 165), true).apply {
                    gravity = Gravity.CENTER
                    background = roundBg(if (on) Color.rgb(36, 36, 40) else Color.rgb(20, 20, 23), 10f, if (on) 2 else 1, if (on) accent else Color.rgb(48, 48, 52))
                    setOnClickListener { params.equiv = i == 0; updateTitle(); requestRender(); selectTab(tab) }
                }, LinearLayout.LayoutParams(0, (52 * dp).toInt(), 1f).apply { setMargins((4 * dp).toInt(), 0, (4 * dp).toInt(), 0) })
            }
            valueLabel.text = if (params.equiv) "same framing as the real lens" else "physical distances, phone FOV"
            col.addView(row)
        } else {
            val s = RulerSlider(this)
            val l = lens
            if (c.steps != null && l != null) {
                val st = c.steps.invoke(l)
                s.setSteps(st, c.get(params), st.map { fmtF(it) })
            } else s.setRange(c.min, c.max, c.anchor, c.get(params), c.labels)
            valueLabel.text = c.fmt(c.get(params))
            s.onChange = { v -> c.set(params, v); valueLabel.text = c.fmt(c.get(params)); updateTitle(); requestRender() }
            col.addView(s, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        val subs = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        ctls.forEachIndexed { i, k ->
            subs.addView(LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
                setPadding((12 * dp).toInt(), (6 * dp).toInt(), (12 * dp).toInt(), 0)
                addView(text(k.label, 13.5f, if (i == sel) Color.WHITE else Color.rgb(150, 150, 155), i == sel))
                addView(View(this@EditorActivity).apply { setBackgroundColor(if (i == sel) accent else Color.TRANSPARENT) },
                    LinearLayout.LayoutParams((22 * dp).toInt(), (3 * dp).toInt()).apply { topMargin = (6 * dp).toInt() })
                setOnClickListener { subSel[tab] = i; selectTab(tab) }
            })
        }
        val subScroll = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(subs) }
        col.addView(subScroll, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { gravity = Gravity.CENTER_HORIZONTAL })
        return col
    }

    // ------------------------------------------------------------------ overlay: focus reticle, tap, hold-to-compare

    private fun imageRect(): RectF? {
        val d = image.drawable ?: return null
        val bw = d.intrinsicWidth.toFloat(); val bh = d.intrinsicHeight.toFloat()
        val s = min(image.width / bw, image.height / bh)
        val w = bw * s; val h = bh * s
        return RectF((image.width - w) / 2, (image.height - h) / 2, (image.width + w) / 2, (image.height + h) / 2)
    }

    private inner class Overlay(ctx: Context) : View(ctx) {
        private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = accent; style = Paint.Style.STROKE; strokeWidth = 2.2f * dp }
        private val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = accent }
        private var downAt = 0L
        private var downX = 0f; private var downY = 0f; private var dragging = false

        override fun onDraw(c: Canvas) {
            val r = imageRect() ?: return
            if (comparing) return
            val x = r.left + focusUv[0] * r.width(); val y = r.top + focusUv[1] * r.height()
            val s = 24 * dp
            c.drawRect(x - s, y - s, x + s, y + s, p)
            c.drawCircle(x, y, 3.2f * dp, dot)
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downAt = System.currentTimeMillis(); downX = e.x; downY = e.y; dragging = false
                    postDelayed(holdCheck, 350)
                    return true
                }
                MotionEvent.ACTION_MOVE -> if (!comparing) {
                    if (!dragging && Math.hypot((e.x - downX).toDouble(), (e.y - downY).toDouble()) > 12 * dp) dragging = true
                    if (dragging) setFocus(e.x, e.y)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    removeCallbacks(holdCheck)
                    if (comparing) { comparing = false; lastFrame?.let { image.setImageBitmap(it) }; invalidate() }
                    else if (System.currentTimeMillis() - downAt < 350) setFocus(e.x, e.y)
                }
            }
            return true
        }

        private val holdCheck = Runnable {
            comparing = true; preview?.let { image.setImageBitmap(it) }
            pillText.text = "ORIGINAL"; invalidate()
        }

        private var lastMoveFocus = 0L
        private fun setFocus(x: Float, y: Float) {
            removeCallbacks(holdCheck)
            val r = imageRect() ?: return; val d = depth ?: return
            focusUv = floatArrayOf(((x - r.left) / r.width()).coerceIn(0f, 1f), ((y - r.top) / r.height()).coerceIn(0f, 1f))
            invalidate()
            val now = System.currentTimeMillis()
            if (now - lastMoveFocus < 60) return
            lastMoveFocus = now
            params.focusD = d.metersAt(focusUv[0], focusUv[1])
            updatePill(); requestRender()
        }
    }

    /** Simple drawn lens icon (front element with coloured coating reflections). */
    private class LensGlyph(ctx: Context, val l: Lens, val on: Boolean) : View(ctx) {
        private val p = Paint(Paint.ANTI_ALIAS_FLAG)
        override fun onDraw(c: Canvas) {
            val cx = width / 2f; val cy = height / 2f; val r = min(width, height) / 2f
            p.style = Paint.Style.FILL; p.color = Color.rgb(24, 24, 26); c.drawCircle(cx, cy, r, p)
            p.color = Color.rgb(48, 48, 52); c.drawCircle(cx, cy, r * 0.86f, p)
            p.color = Color.rgb(10, 12, 16); c.drawCircle(cx, cy, r * 0.62f, p)
            val hue = (l.id.hashCode() and 0xff) / 255f * 360f
            p.color = Color.HSVToColor(140, floatArrayOf(hue, 0.6f, 0.9f)); c.drawCircle(cx - r * 0.18f, cy - r * 0.16f, r * 0.2f, p)
            p.color = Color.HSVToColor(110, floatArrayOf((hue + 140) % 360, 0.6f, 0.9f)); c.drawCircle(cx + r * 0.16f, cy + r * 0.14f, r * 0.13f, p)
            p.style = Paint.Style.STROKE; p.strokeWidth = r * 0.04f; p.color = if (on) Color.rgb(255, 110, 60) else Color.rgb(80, 80, 86)
            c.drawCircle(cx, cy, r * 0.94f, p)
        }
    }

    override fun onDestroy() {
        work.execute { renderer?.release() }
        work.shutdown()
        super.onDestroy()
    }
}

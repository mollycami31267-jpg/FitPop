package com.dayue.earbudpopup

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.RadialGradient
import android.graphics.Shader
import android.view.View
import kotlin.math.min

/** Palette shared by main UI and popup. */
object Palette {
    // classic (glass-off) palette, unchanged
    val INDIGO = Color.parseColor("#2A1B5E")
    val VIOLET = Color.parseColor("#7C5CFF")
    val VIOLET_DEEP = Color.parseColor("#5B3DF0")
    val PINK = Color.parseColor("#FF8FC0")
    val BG = Color.parseColor("#F4F2FB")
    val INK = Color.parseColor("#211A3D")
    val MUTED = Color.parseColor("#756E94")
    val GREEN = Color.parseColor("#30D158")
    // iOS-like neutral palette for liquid-glass mode (v1.3.2)
    val ACCENT = Color.parseColor("#6D5DF6")
    val INK2 = Color.parseColor("#1C1C1E")
    val SECONDARY = Color.parseColor("#6E6E73")
}

/**
 * Premium silver-white over-ear headphone render (v1.3.3): bundled
 * transparent-background product image (res/drawable-nodpi/headphone.webp)
 * with a soft elliptical drop shadow under the cups. Replaces the old
 * Canvas-drawn illustration everywhere (popup, main header, preview).
 */
class EarbudView(context: Context) : android.widget.FrameLayout(context) {
    init {
        // soft ground shadow under the cups
        val shadow = object : View(context) {
            private val p = Paint(Paint.ANTI_ALIAS_FLAG)
            private var shadowShader: RadialGradient? = null
            private var cachedW = -1
            private var cachedH = -1
            override fun onDraw(canvas: Canvas) {
                if (width == 0 || height == 0) return
                val cx = width / 2f
                val cy = height * 0.90f
                val rx = width * 0.38f
                val ry = height * 0.055f
                // v2.0.3: cache gradient (redrawn with every GIF frame)
                if (width != cachedW || height != cachedH) {
                    cachedW = width; cachedH = height
                    shadowShader = RadialGradient(cx, cy, rx,
                        intArrayOf(Color.argb(66, 20, 24, 34), Color.argb(0, 20, 24, 34)),
                        null, Shader.TileMode.CLAMP)
                }
                p.shader = shadowShader
                canvas.save()
                canvas.scale(1f, ry / rx, cx, cy)
                canvas.drawCircle(cx, cy, rx, p)
                canvas.restore()
                p.shader = null
            }
        }
        addView(shadow, LayoutParams(
            LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(android.widget.ImageView(context).apply {
            setImageResource(R.drawable.headphone)
            scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
            contentDescription = "耳机"
        }, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }
}

/** Circular battery ring with percentage in the middle. level < 0 = unknown. */
class BatteryRingView(context: Context) : View(context) {
    var level: Int = -1
        set(v) {
            if (field != v) {
                field = v
                if (displayLevel < 0f) displayLevel = v.toFloat()
                invalidate()
            }
        }
    /** v2.0.4: animated sweep value; arc + number follow this. */
    var displayLevel: Float = -1f
        set(v) { if (field != v) { field = v; invalidate() } }
    private var sweepAnim: android.animation.ValueAnimator? = null

    /** Sweep the ring (and its number) from [from] to [to]. */
    fun animateLevel(from: Float, to: Int, delayMs: Long = 0, durationMs: Long = 750) {
        level = to
        sweepAnim?.cancel()
        if (to !in 0..100) { displayLevel = to.toFloat(); return }
        displayLevel = from
        sweepAnim = android.animation.ValueAnimator.ofFloat(from, to.toFloat()).apply {
            duration = durationMs
            startDelay = delayMs
            interpolator = Motion.springSoft
            addUpdateListener { displayLevel = it.animatedValue as Float }
            start()
        }
    }

    /** v2.0.15: hard-stop halo during island snapshot morph;
     *  onDraw restarts it when the card is visible again. */
    fun stopHalo() {
        haloAnim?.cancel(); haloAnim = null
    }

    override fun onDetachedFromWindow() {
        sweepAnim?.cancel(); sweepAnim = null
        haloAnim?.cancel(); haloAnim = null
        super.onDetachedFromWindow()
    }

    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val arcRect = RectF()
    // v2.0.9: near-full rings breathe a soft green halo
    private var haloPhase = 0f
    private var haloAnim: android.animation.ValueAnimator? = null

    private fun ensureHalo() {
        if (haloAnim != null || level < 95) return
        haloAnim = android.animation.ValueAnimator.ofFloat(
            0f, (Math.PI * 2).toFloat()).apply {
            duration = 2200
            repeatCount = android.animation.ValueAnimator.INFINITE
            interpolator = android.view.animation.LinearInterpolator()
            addUpdateListener {
                haloPhase = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        ensureHalo()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        ensureHalo()
        val s = min(width, height).toFloat()
        val cx = width / 2f
        val cy = height / 2f
        val r = s / 2f - s * 0.07f
        val rect = arcRect.apply { set(cx - r, cy - r, cx + r, cy + r) }
        p.style = Paint.Style.STROKE
        p.strokeCap = Paint.Cap.ROUND
        p.strokeWidth = s * 0.09f
        p.color = Color.argb(60, 255, 255, 255)
        canvas.drawArc(rect, 0f, 360f, false, p)
        if (level in 0..100) {
            p.color = when {
                level <= 20 -> Color.parseColor("#FF6B6B")
                level <= 50 -> Color.parseColor("#FFC24B")
                else -> Palette.GREEN
            }
            val shown = displayLevel.coerceIn(0f, 100f)
            if (level >= 95) {
                val breathe = 0.5f + 0.5f * kotlin.math.sin(haloPhase)
                p.color = Color.argb((40 + 55 * breathe).toInt(), 80, 255, 160)
                p.strokeWidth = s * (0.13f + 0.035f * breathe)
                canvas.drawArc(rect, -90f, 360f * shown / 100f, false, p)
                p.color = Palette.GREEN
                p.strokeWidth = s * 0.09f
            }
            canvas.drawArc(rect, -90f, 360f * shown / 100f, false, p)
            // v2.0.9: bright tip dot rides the sweep head
            if (shown > 1f && shown < 99.5f) {
                val ang = Math.toRadians((-90f + 360f * shown / 100f).toDouble())
                p.style = Paint.Style.FILL
                p.color = Color.WHITE
                canvas.drawCircle(
                    cx + (r * kotlin.math.cos(ang)).toFloat(),
                    cy + (r * kotlin.math.sin(ang)).toFloat(),
                    s * 0.045f, p)
                p.style = Paint.Style.STROKE
            }
        }
        p.style = Paint.Style.FILL
        p.color = Color.WHITE
        p.textAlign = Paint.Align.CENTER
        p.isFakeBoldText = true
        p.textSize = s * 0.26f
        val text = if (level in 0..100)
            "${kotlin.math.round(displayLevel.coerceIn(0f, 100f)).toInt()}%" else "—"
        canvas.drawText(text, cx, cy + p.textSize * 0.36f, p)
    }
}

/** Small animated check badge: circle scales in, check draws. */
class CheckView(context: Context) : View(context) {
    var progress: Float = 0f
        set(v) { if (field != v) { field = v; invalidate() } }
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val checkPath = Path()

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val s = min(width, height).toFloat()
        val cx = width / 2f
        val cy = height / 2f
        val scale = 0.6f + 0.4f * progress.coerceIn(0f, 1f)
        p.style = Paint.Style.FILL
        p.color = Palette.GREEN
        canvas.drawCircle(cx, cy, s * 0.48f * scale, p)
        if (progress > 0.35f) {
            val t = ((progress - 0.35f) / 0.65f).coerceIn(0f, 1f)
            p.style = Paint.Style.STROKE
            p.color = Color.WHITE
            p.strokeWidth = s * 0.11f
            p.strokeCap = Paint.Cap.ROUND
            p.strokeJoin = Paint.Join.ROUND
            val x1 = cx - s * 0.22f; val y1 = cy + s * 0.01f
            val x2 = cx - s * 0.06f; val y2 = cy + s * 0.17f
            val x3 = cx + s * 0.24f; val y3 = cy - s * 0.17f
            val path = checkPath.apply { reset() }
            path.moveTo(x1, y1)
            if (t < 0.45f) {
                val f = t / 0.45f
                path.lineTo(x1 + (x2 - x1) * f, y1 + (y2 - y1) * f)
            } else {
                val f = (t - 0.45f) / 0.55f
                path.lineTo(x2, y2)
                path.lineTo(x2 + (x3 - x2) * f, y2 + (y3 - y2) * f)
            }
            canvas.drawPath(path, p)
        }
    }
}

/** Bluetooth rune icon. */
class BluetoothView(context: Context) : View(context) {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat(); val h = height.toFloat()
        p.style = Paint.Style.STROKE
        p.color = Color.WHITE
        p.strokeWidth = min(w, h) * 0.11f
        p.strokeCap = Paint.Cap.ROUND
        p.strokeJoin = Paint.Join.ROUND
        p.setShadowLayer(min(w, h) * 0.06f, 0f, min(w, h) * 0.03f, Color.argb(64, 0, 0, 0))
        val cx = w * 0.5f
        val path = Path().apply {
            moveTo(w * 0.30f, h * 0.28f)
            lineTo(w * 0.72f, h * 0.62f)
            lineTo(cx, h * 0.82f)
            lineTo(cx, h * 0.18f)
            lineTo(w * 0.72f, h * 0.38f)
            lineTo(w * 0.30f, h * 0.72f)
        }
        canvas.drawPath(path, p)
        p.clearShadowLayer()
    }
}

/** Horizontal battery icon with fill level. level < 0 = unknown (empty). */
class BatteryIconView(context: Context) : View(context) {
    var level: Int = -1
        set(v) {
            if (field != v) {
                field = v
                if (displayLevel < 0f) displayLevel = v.toFloat()
                invalidate()
            }
        }
    /** v2.0.4: animated fill value for the entrance sweep. */
    var displayLevel: Float = -1f
        set(v) { if (field != v) { field = v; invalidate() } }
    private var fillAnim: android.animation.ValueAnimator? = null

    fun animateLevel(from: Float, to: Int, delayMs: Long = 0, durationMs: Long = 750) {
        level = to
        fillAnim?.cancel()
        if (to !in 0..100) { displayLevel = to.toFloat(); return }
        displayLevel = from
        fillAnim = android.animation.ValueAnimator.ofFloat(from, to.toFloat()).apply {
            duration = durationMs
            startDelay = delayMs
            interpolator = Motion.springSoft
            addUpdateListener { displayLevel = it.animatedValue as Float }
            start()
        }
    }

    override fun onDetachedFromWindow() {
        fillAnim?.cancel(); fillAnim = null
        super.onDetachedFromWindow()
    }

    var lowThreshold: Int = 20
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val tmpRect = RectF()
    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat(); val h = height.toFloat()
        val bodyW = w * 0.86f
        val r = h * 0.28f
        p.setShadowLayer(h * 0.08f, 0f, h * 0.04f, Color.argb(100, 0, 0, 0))
        p.style = Paint.Style.STROKE
        p.strokeWidth = h * 0.09f
        p.color = Color.argb(220, 255, 255, 255)
        canvas.drawRoundRect(tmpRect.apply { set(p.strokeWidth, p.strokeWidth, bodyW, h - p.strokeWidth) }, r, r, p)
        p.style = Paint.Style.FILL
        canvas.drawRoundRect(tmpRect.apply { set(bodyW + w * 0.03f, h * 0.32f, w, h * 0.68f) }, r * 0.5f, r * 0.5f, p)
        if (level in 0..100) {
            p.color = when {
                level <= maxOf(20, lowThreshold) -> Color.parseColor("#FF5252")
                level <= 50 -> Color.parseColor("#FFC24B")
                else -> Palette.GREEN
            }
            val inset = h * 0.16f
            val fillW = (bodyW - inset * 2) *
                displayLevel.coerceIn(0f, 100f) / 100f
            if (fillW > 0) canvas.drawRoundRect(
                tmpRect.apply { set(inset, inset, inset + fillW, h - inset) }, r * 0.6f, r * 0.6f, p)
        }
        p.clearShadowLayer()
    }
}

/** Built-in gradient themes for the default popup background. */
object Themes {
    data class Theme(val name: String, val colors: IntArray)
    val all = listOf(
        Theme("靛蓝紫", intArrayOf(Color.parseColor("#241056"), Color.parseColor("#5B3DF0"), Color.parseColor("#9D7BFF"))),
        Theme("樱花粉", intArrayOf(Color.parseColor("#FF9EBB"), Color.parseColor("#FF6FA5"))),
        Theme("薄荷绿", intArrayOf(Color.parseColor("#1F9D8A"), Color.parseColor("#5FD68B"))),
        Theme("落日橙", intArrayOf(Color.parseColor("#FF8A5C"), Color.parseColor("#FF5E7A"))),
        Theme("深海蓝", intArrayOf(Color.parseColor("#123A6D"), Color.parseColor("#1E90C7")))
    )
    fun colors(index: Int): IntArray = all[index.coerceIn(0, all.size - 1)].colors
}

/** Media control icon: 0=previous, 1=play, 2=pause, 3=next. Original drawing. */
class MediaIconView(context: Context, kind: Int,
                    var color: Int = Color.WHITE) : View(context) {
    var kind: Int = kind
        set(v) { if (field != v) { field = v; morphFrom = -1; invalidate() } }
    // v2.0.4: play/pause morph — old glyph shrinks+fades while the
    // new one grows in, instead of an instant swap.
    private var morphFrom: Int = -1
    private var morphT: Float = 1f
    private var morphAnim: android.animation.ValueAnimator? = null

    fun setKindAnimated(v: Int) {
        if (v == kind) return
        val from = kind
        kind = v
        morphFrom = from
        morphAnim?.cancel()
        morphT = 0f
        morphAnim = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 300
            interpolator = Motion.easeOut
            addUpdateListener {
                morphT = it.animatedValue as Float
                invalidate()
            }
            start()
        }
        invalidate()
    }

    override fun onDetachedFromWindow() {
        morphAnim?.cancel(); morphAnim = null
        super.onDetachedFromWindow()
    }

    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val tmpRect = RectF()
    private val triPath = Path()

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (morphFrom >= 0 && morphT < 1f) {
            drawKind(canvas, morphFrom, 1f - morphT, 1f - 0.35f * morphT)
            val grow = 0.65f + 0.35f * morphT
            drawKind(canvas, kind, morphT, grow)
        } else {
            drawKind(canvas, kind, 1f, 1f)
        }
    }

    private fun drawKind(canvas: Canvas, kind: Int, alphaF: Float, scaleF: Float) {
        val w = width.toFloat(); val h = height.toFloat()
        val s = min(w, h) * scaleF
        val cx = w / 2f; val cy = h / 2f
        p.style = Paint.Style.FILL
        p.color = color
        p.alpha = (255 * alphaF.coerceIn(0f, 1f)).toInt()
        p.setShadowLayer(s * 0.05f, 0f, s * 0.02f, Color.argb(64, 0, 0, 0))
        fun tri(x: Float, dir: Float) {
            val path = triPath.apply { reset()
                moveTo(x - dir * s * 0.16f, cy - s * 0.22f)
                lineTo(x + dir * s * 0.20f, cy)
                lineTo(x - dir * s * 0.16f, cy + s * 0.22f)
                close()
            }
            canvas.drawPath(path, p)
        }
        when (kind) {
            0 -> { // previous: bar + two left triangles
                canvas.drawRoundRect(tmpRect.apply { set(cx - s * 0.34f, cy - s * 0.22f,
                    cx - s * 0.24f, cy + s * 0.22f) }, s * 0.04f, s * 0.04f, p)
                tri(cx - s * 0.02f, -1f); tri(cx + s * 0.26f, -1f)
            }
            1 -> tri(cx + s * 0.03f, 1f)
            2 -> { // pause: two bars
                canvas.drawRoundRect(tmpRect.apply { set(cx - s * 0.20f, cy - s * 0.24f,
                    cx - s * 0.05f, cy + s * 0.24f) }, s * 0.05f, s * 0.05f, p)
                canvas.drawRoundRect(tmpRect.apply { set(cx + s * 0.05f, cy - s * 0.24f,
                    cx + s * 0.20f, cy + s * 0.24f) }, s * 0.05f, s * 0.05f, p)
            }
            else -> { // next
                tri(cx - s * 0.26f, 1f); tri(cx + s * 0.02f, 1f)
                canvas.drawRoundRect(tmpRect.apply { set(cx + s * 0.24f, cy - s * 0.22f,
                    cx + s * 0.34f, cy + s * 0.22f) }, s * 0.04f, s * 0.04f, p)
            }
        }
        p.clearShadowLayer()
        p.alpha = 255
    }
}

/**
 * Type-appropriate headphone illustration (v2.0 universal).
 * Over-ear keeps the premium silver render; TWS / neckband / wired /
 * on-ear / speaker get clean silver-white vector silhouettes drawn to
 * match. Original drawings, no brand assets.
 */
class DeviceIllustrationView(context: Context, private val type: DeviceType) :
    android.widget.FrameLayout(context) {
    init {
        if (type == DeviceType.OVER_EAR || type == DeviceType.UNKNOWN) {
            addView(EarbudView(context), LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        } else {
            addView(object : View(context) {
                private val p = Paint(Paint.ANTI_ALIAS_FLAG)
                private val tmpRect = RectF()
                private val wirePath = Path()
                private val silver = Color.parseColor("#F4F6F9")
                private val shade = Color.parseColor("#C9D1DC")
                private val dark = Color.parseColor("#5B6572")

                private fun bud(c: Canvas, cx: Float, cy: Float, s: Float, flip: Float) {
                    // earbud body: rounded blob + stem + silicone tip
                    p.style = Paint.Style.FILL
                    p.color = silver
                    c.drawRoundRect(tmpRect.apply { set(cx - s * 0.20f, cy - s * 0.30f,
                        cx + s * 0.20f, cy + s * 0.16f) }, s * 0.18f, s * 0.18f, p)
                    c.drawRoundRect(tmpRect.apply { set(cx + flip * s * 0.02f - s * 0.07f,
                        cy + s * 0.05f, cx + flip * s * 0.02f + s * 0.07f,
                        cy + s * 0.46f) }, s * 0.07f, s * 0.07f, p)
                    p.color = shade
                    c.drawCircle(cx - flip * s * 0.20f, cy - s * 0.10f, s * 0.11f, p)
                    p.color = dark
                    c.drawCircle(cx - flip * s * 0.20f, cy - s * 0.10f, s * 0.045f, p)
                }

                override fun onDraw(c: Canvas) {
                    if (width == 0 || height == 0) return
                    val w = width.toFloat(); val h = height.toFloat()
                    val s = min(w, h)
                    val cx = w / 2f; val cy = h / 2f
                    // soft shadow
                    p.style = Paint.Style.FILL
                    p.color = Color.argb(46, 20, 24, 34)
                    c.drawOval(tmpRect.apply { set(cx - s * 0.36f, h * 0.86f, cx + s * 0.36f, h * 0.95f) }, p)
                    when (type) {
                        DeviceType.TWS -> {
                            // open case behind, two buds in front
                            p.color = Color.argb(190, 244, 246, 249)
                            c.drawRoundRect(tmpRect.apply { set(cx - s * 0.34f, cy - s * 0.02f,
                                cx + s * 0.34f, cy + s * 0.40f) }, s * 0.14f, s * 0.14f, p)
                            p.color = shade
                            c.drawRoundRect(tmpRect.apply { set(cx - s * 0.34f, cy - s * 0.02f,
                                cx + s * 0.34f, cy + s * 0.08f) }, s * 0.05f, s * 0.05f, p)
                            bud(c, cx - s * 0.20f, cy - s * 0.14f, s * 0.72f, -1f)
                            bud(c, cx + s * 0.20f, cy - s * 0.14f, s * 0.72f, 1f)
                        }
                        DeviceType.NECKBAND -> {
                            p.style = Paint.Style.STROKE
                            p.strokeCap = Paint.Cap.ROUND
                            p.strokeWidth = s * 0.09f
                            p.color = silver
                            c.drawArc(tmpRect.apply { set(cx - s * 0.34f, cy - s * 0.42f,
                                cx + s * 0.34f, cy + s * 0.30f) }, 20f, 140f, false, p)
                            p.style = Paint.Style.FILL
                            bud(c, cx - s * 0.34f, cy + s * 0.16f, s * 0.5f, -1f)
                            bud(c, cx + s * 0.34f, cy + s * 0.16f, s * 0.5f, 1f)
                        }
                        DeviceType.WIRED -> {
                            p.style = Paint.Style.STROKE
                            p.strokeCap = Paint.Cap.ROUND
                            p.strokeWidth = s * 0.035f
                            p.color = shade
                            val path = wirePath.apply { reset()
                                moveTo(cx - s * 0.22f, cy + s * 0.10f)
                                cubicTo(cx - s * 0.30f, cy + s * 0.42f,
                                    cx + s * 0.10f, cy + s * 0.30f,
                                    cx + s * 0.05f, cy + s * 0.48f)
                                moveTo(cx + s * 0.22f, cy + s * 0.10f)
                                cubicTo(cx + s * 0.28f, cy + s * 0.38f,
                                    cx + s * 0.12f, cy + s * 0.34f,
                                    cx + s * 0.05f, cy + s * 0.48f)
                            }
                            c.drawPath(path, p)
                            p.style = Paint.Style.FILL
                            bud(c, cx - s * 0.22f, cy - s * 0.16f, s * 0.66f, -1f)
                            bud(c, cx + s * 0.22f, cy - s * 0.16f, s * 0.66f, 1f)
                        }
                        DeviceType.ON_EAR -> {
                            p.style = Paint.Style.STROKE
                            p.strokeCap = Paint.Cap.ROUND
                            p.strokeWidth = s * 0.07f
                            p.color = silver
                            c.drawArc(tmpRect.apply { set(cx - s * 0.32f, cy - s * 0.44f,
                                cx + s * 0.32f, cy + s * 0.24f) }, 180f, 180f, false, p)
                            p.style = Paint.Style.FILL
                            for (side in listOf(-1f, 1f)) {
                                val ex = cx + side * s * 0.32f
                                p.color = silver
                                c.drawRoundRect(tmpRect.apply { set(ex - s * 0.11f, cy - s * 0.14f,
                                    ex + s * 0.11f, cy + s * 0.26f) }, s * 0.10f, s * 0.10f, p)
                                p.color = shade
                                c.drawRoundRect(tmpRect.apply { set(ex - side * s * 0.11f - s * 0.035f,
                                    cy - s * 0.08f, ex - side * s * 0.11f + s * 0.035f,
                                    cy + s * 0.20f) }, s * 0.035f, s * 0.035f, p)
                            }
                        }
                        DeviceType.SPEAKER -> {
                            p.style = Paint.Style.FILL
                            p.color = silver
                            c.drawRoundRect(tmpRect.apply { set(cx - s * 0.26f, cy - s * 0.42f,
                                cx + s * 0.26f, cy + s * 0.42f) }, s * 0.12f, s * 0.12f, p)
                            p.color = shade
                            c.drawCircle(cx, cy - s * 0.16f, s * 0.13f, p)
                            c.drawCircle(cx, cy + s * 0.18f, s * 0.18f, p)
                            p.color = dark
                            c.drawCircle(cx, cy - s * 0.16f, s * 0.055f, p)
                            c.drawCircle(cx, cy + s * 0.18f, s * 0.085f, p)
                        }
                        else -> { /* over-ear handled by render above */ }
                    }
                }
            }, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        }
        contentDescription = type.label
    }
}

/**
 * v2.0.4: dancing equalizer bars for now-playing. Bars bounce on
 * offset sine waves while playing; pausing lets them sink smoothly
 * to rest. The frame animator only runs while attached + playing
 * (plus a short settle), so it never spins in the background.
 */
class EqualizerView(context: Context) : View(context) {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.WHITE
        strokeCap = Paint.Cap.ROUND
    }
    private val barRect = RectF()
    private var playing = false
    private var energy = 0f // 0 = rest, 1 = full dance
    private var phase = 0f
    private var anim: android.animation.ValueAnimator? = null
    private val speeds = floatArrayOf(2.6f, 3.9f, 3.1f, 4.6f, 3.4f)
    private val offsets = floatArrayOf(0f, 1.7f, 3.4f, 0.9f, 2.5f)
    private val peaks = FloatArray(5)

    fun setPlaying(v: Boolean) {
        if (playing == v && anim != null) return
        playing = v
        startLoop()
    }

    /** v2.0.15: hard-stop for the island snapshot morph — no
     *  energy-decay animator invalidating during the morph. */
    fun stopNow() {
        playing = false
        energy = 0f
        anim?.cancel(); anim = null
    }

    private fun startLoop() {
        if (anim != null) return
        anim = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1000
            repeatCount = android.animation.ValueAnimator.INFINITE
            interpolator = android.view.animation.LinearInterpolator()
            var last = 0L
            addUpdateListener {
                val now = android.os.SystemClock.uptimeMillis()
                val dt = if (last == 0L) 16f else (now - last).toFloat().coerceAtMost(50f)
                last = now
                phase += dt / 1000f
                val target = if (playing) 1f else 0f
                energy += (target - energy) * (dt / 220f).coerceAtMost(1f)
                if (!playing && energy < 0.01f) {
                    energy = 0f
                    anim?.cancel(); anim = null
                }
                invalidate()
            }
            start()
        }
    }

    override fun onDetachedFromWindow() {
        anim?.cancel(); anim = null
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat(); val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val bars = 5
        val barW = w / (bars * 2 - 1)
        val restH = h * 0.16f
        for (i in 0 until bars) {
            // v2.0.9: two stacked sines per bar = less metronomic,
            // more like real music; peak dots fall slowly above
            val wave = (0.62f * (0.5f + 0.5f * kotlin.math.sin(
                    phase * speeds[i] * Math.PI.toFloat() + offsets[i])) +
                0.38f * (0.5f + 0.5f * kotlin.math.sin(
                    phase * speeds[i] * 2.7f * Math.PI.toFloat() +
                        offsets[i] * 1.9f))).coerceIn(0f, 1f)
            val bh = restH + (h - restH) * wave * energy
            if (bh > peaks[i]) peaks[i] = bh
            else peaks[i] = maxOf(restH, peaks[i] - h * 0.012f)
            val x = i * barW * 2
            p.alpha = (130 + 125 * energy * (0.55f + 0.45f * wave)).toInt()
            canvas.drawRoundRect(barRect.apply {
                set(x, h - bh, x + barW, h)
            }, barW / 2f, barW / 2f, p)
            if (energy > 0.05f && peaks[i] > bh + barW * 0.8f) {
                p.alpha = (200 * energy).toInt()
                canvas.drawCircle(x + barW / 2f,
                    h - peaks[i] - barW * 0.35f, barW * 0.32f, p)
            }
        }
        p.alpha = 255
    }
}

/**
 * v2.0.4: one-shot highlight sweep (Welcome pill). A soft diagonal
 * band crosses once after the entrance, then rests invisible.
 */
class ShimmerView(context: Context, private val radiusDp: Int) : View(context) {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val clip = Path()
    private val rect = RectF()
    private var progress = -1f // -1 idle, 0..1 sweeping
    private var anim: android.animation.ValueAnimator? = null

    init { isClickable = false; isFocusable = false }

    fun sweep(delayMs: Long = 0, durationMs: Long = 750, repeats: Int = 1) {
        anim?.cancel()
        anim = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
            duration = durationMs
            startDelay = delayMs
            // v2.0.7: optional second pass after a rest gap
            if (repeats > 1) {
                repeatCount = repeats - 1
                repeatMode = android.animation.ValueAnimator.RESTART
            }
            interpolator = Motion.easeOut
            addUpdateListener {
                progress = it.animatedValue as Float
                invalidate()
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(a: android.animation.Animator) {
                    progress = -1f; invalidate()
                }
            })
            start()
        }
    }

    override fun onDetachedFromWindow() {
        anim?.cancel(); anim = null
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (progress < 0f || width <= 0 || height <= 0) return
        val w = width.toFloat(); val h = height.toFloat()
        val r = radiusDp * resources.displayMetrics.density
        rect.set(0f, 0f, w, h)
        clip.reset()
        clip.addRoundRect(rect, r, r, Path.Direction.CW)
        canvas.save()
        canvas.clipPath(clip)
        val bandW = w * 0.55f
        val cx = -bandW + (w + bandW * 2) * progress
        p.shader = android.graphics.LinearGradient(
            cx - bandW, h, cx + bandW, 0f,
            intArrayOf(Color.argb(0, 255, 255, 255),
                Color.argb(110, 255, 255, 255),
                Color.argb(0, 255, 255, 255)),
            floatArrayOf(0f, 0.5f, 1f), Shader.TileMode.CLAMP)
        canvas.drawRect(rect, p)
        p.shader = null
        canvas.restore()
    }
}

/**
 * v2.0.4: one-shot glow pulse around the popup card edge on connect
 * — a soft ring that brightens and expands slightly, then fades.
 */
class GlowPulseView(context: Context, private val radiusDp: Int) : View(context) {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }
    private val rect = RectF()
    private var progress = -1f
    private var anim: android.animation.ValueAnimator? = null

    init { isClickable = false; isFocusable = false }

    fun pulse(delayMs: Long = 0, durationMs: Long = 950) {
        anim?.cancel()
        anim = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
            duration = durationMs
            startDelay = delayMs
            interpolator = Motion.easeOut
            addUpdateListener {
                progress = it.animatedValue as Float
                invalidate()
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(a: android.animation.Animator) {
                    progress = -1f; invalidate()
                }
            })
            start()
        }
    }

    override fun onDetachedFromWindow() {
        anim?.cancel(); anim = null
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (progress < 0f || width <= 0 || height <= 0) return
        val density = resources.displayMetrics.density
        val expand = progress * 7f * density
        val alpha = (150 * (1f - progress)).toInt().coerceIn(0, 255)
        val r = radiusDp * density + expand
        rect.set(-expand, -expand, width + expand, height + expand)
        p.color = Color.argb(alpha, 255, 255, 255)
        p.strokeWidth = (2.6f - 1.6f * progress) * density
        canvas.drawRoundRect(rect, r, r, p)
        // inner soft echo
        p.color = Color.argb(alpha / 2, 160, 200, 255)
        p.strokeWidth = 5f * density
        rect.set(1f, 1f, width - 1f, height - 1f)
        canvas.drawRoundRect(rect, radiusDp * density, radiusDp * density, p)
        // v2.0.9: violet second wave trailing the white one
        val echo = ((progress - 0.30f) / 0.70f).coerceIn(0f, 1f)
        if (echo > 0f) {
            val e2 = echo * 10f * density
            p.color = Color.argb((95 * (1f - echo)).toInt(), 167, 139, 250)
            p.strokeWidth = (2.2f - 1.3f * echo) * density
            rect.set(-e2, -e2, width + e2, height + e2)
            canvas.drawRoundRect(rect, radiusDp * density + e2,
                radiusDp * density + e2, p)
        }
    }
}

/**
 * v2.0.7: one-shot sparkle burst on connect — a dozen soft dots
 * drift out from the headphone illustration and fade, like the
 * connection "popped". Restrained: small, slow, gone in <1s.
 * Precomputed particle table, zero allocation per frame.
 */
class SparkleBurstView(context: Context) : View(context) {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private var progress = -1f
    private var anim: android.animation.ValueAnimator? = null
    private var originX = 0f
    private var originY = 0f
    // angle(rad), distance(dp), radius(dp), colorIdx, speed factor
    private val parts = arrayOf(
        floatArrayOf(-2.6f, 46f, 2.6f, 0f, 1.0f), floatArrayOf(-2.1f, 62f, 2.0f, 1f, 0.85f),
        floatArrayOf(-1.6f, 54f, 3.0f, 2f, 1.1f), floatArrayOf(-1.1f, 68f, 2.2f, 0f, 0.9f),
        floatArrayOf(-0.6f, 50f, 2.8f, 1f, 1.05f), floatArrayOf(-0.15f, 64f, 2.0f, 2f, 0.8f),
        floatArrayOf(0.35f, 48f, 2.4f, 0f, 1.0f), floatArrayOf(0.85f, 58f, 1.8f, 1f, 0.9f),
        floatArrayOf(1.35f, 44f, 2.2f, 2f, 1.1f), floatArrayOf(1.9f, 52f, 1.7f, 0f, 0.85f),
        floatArrayOf(2.45f, 42f, 2.0f, 1f, 1.0f), floatArrayOf(-2.95f, 56f, 1.8f, 2f, 0.95f),
        // v2.0.9: second, wider wave of smaller sparks
        floatArrayOf(-2.35f, 84f, 1.5f, 2f, 0.7f), floatArrayOf(-1.85f, 92f, 1.3f, 0f, 0.65f),
        floatArrayOf(-1.3f, 80f, 1.6f, 1f, 0.75f), floatArrayOf(-0.85f, 96f, 1.2f, 2f, 0.6f),
        floatArrayOf(-0.35f, 86f, 1.5f, 0f, 0.7f), floatArrayOf(0.12f, 90f, 1.3f, 1f, 0.65f),
        floatArrayOf(0.6f, 78f, 1.6f, 2f, 0.75f), floatArrayOf(1.1f, 82f, 1.2f, 0f, 0.6f)
    )
    private val colors = intArrayOf(
        Color.WHITE, Palette.GREEN, Color.parseColor("#FFD9EC"))

    init { isClickable = false; isFocusable = false }

    fun burst(originXPx: Float, originYPx: Float, delayMs: Long = 0) {
        originX = originXPx; originY = originYPx
        anim?.cancel()
        anim = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 980
            startDelay = delayMs
            interpolator = Motion.easeOut
            addUpdateListener {
                progress = it.animatedValue as Float
                invalidate()
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(a: android.animation.Animator) {
                    progress = -1f; invalidate()
                }
            })
            start()
        }
    }

    override fun onDetachedFromWindow() {
        anim?.cancel(); anim = null
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (progress < 0f) return
        val density = resources.displayMetrics.density
        for (part in parts) {
            val t = (progress * part[4]).coerceIn(0f, 1f)
            val dist = part[1] * density * t
            val x = originX + kotlin.math.cos(part[0]) * dist
            // slight upward drift + gravity sag as they fade
            val y = originY + kotlin.math.sin(part[0]) * dist -
                10f * density * t + 16f * density * t * t
            val fade = if (t < 0.25f) t / 0.25f else 1f - (t - 0.25f) / 0.75f
            p.color = colors[part[3].toInt()]
            p.alpha = (215 * fade.coerceIn(0f, 1f)).toInt()
            val pr = part[2] * density * (1f - 0.4f * t)
            canvas.drawCircle(x, y, pr, p)
            // v2.0.9: bigger sparks twinkle with a 4-point star cross
            if (part[2] >= 2.4f && t in 0.15f..0.85f) {
                val tw = kotlin.math.sin((t - 0.15f) / 0.7f *
                    Math.PI.toFloat())
                val arm = pr * (1.6f + 1.5f * tw)
                p.alpha = (150 * fade * tw).toInt().coerceIn(0, 255)
                val sw = 1.1f * density
                canvas.drawRoundRect(x - arm, y - sw / 2f,
                    x + arm, y + sw / 2f, sw / 2f, sw / 2f, p)
                canvas.drawRoundRect(x - sw / 2f, y - arm,
                    x + sw / 2f, y + arm, sw / 2f, sw / 2f, p)
            }
        }
        p.alpha = 255
    }
}

/**
 * v2.0.7: tap ripple ring for the round media buttons — one soft
 * ring expands from the center and fades. Sits as a non-clickable
 * overlay inside the button frame.
 */
class RingBurstView(context: Context) : View(context) {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private var progress = -1f
    private var anim: android.animation.ValueAnimator? = null

    init { isClickable = false; isFocusable = false }

    fun burst() {
        anim?.cancel()
        anim = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 420
            interpolator = Motion.easeOut
            addUpdateListener {
                progress = it.animatedValue as Float
                invalidate()
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(a: android.animation.Animator) {
                    progress = -1f; invalidate()
                }
            })
            start()
        }
    }

    override fun onDetachedFromWindow() {
        anim?.cancel(); anim = null
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (progress < 0f || width <= 0 || height <= 0) return
        val density = resources.displayMetrics.density
        val maxR = min(width, height) / 2f - density
        val r = maxR * (0.30f + 0.70f * progress)
        p.color = Color.argb((170 * (1f - progress)).toInt(), 255, 255, 255)
        p.strokeWidth = (2.4f - 1.5f * progress) * density
        canvas.drawCircle(width / 2f, height / 2f, r, p)
        // v2.0.9: trailing echo ring chasing the first
        val echo = ((progress - 0.22f) / 0.78f).coerceIn(0f, 1f)
        if (echo > 0f) {
            val r2 = maxR * (0.30f + 0.70f * echo)
            p.color = Color.argb((110 * (1f - echo)).toInt(), 210, 195, 255)
            p.strokeWidth = (1.8f - 1.1f * echo) * density
            canvas.drawCircle(width / 2f, height / 2f, r2, p)
        }
    }
}

/**
 * v2.0.7: speaker + sound-wave arcs beside the volume slider.
 * Arc count follows the volume level; every change sends one wave
 * pulse travelling outward, so dragging / headphone volume keys
 * feel connected to the sound.
 */
class VolumeWavesView(context: Context) : View(context) {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        color = Color.WHITE
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.WHITE
    }
    private val arcRect = RectF()
    private val spkPath = Path()
    /** 0..1 volume fraction; controls how many arcs are lit. */
    var level: Float = 0.5f
        set(v) { val nv = v.coerceIn(0f, 1f); if (field != nv) { field = nv; invalidate() } }
    private var pulseT = -1f
    private var anim: android.animation.ValueAnimator? = null

    /** One outward wave pulse; safe to call on every volume tick. */
    fun pulse() {
        anim?.cancel()
        anim = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 480
            interpolator = Motion.easeOut
            addUpdateListener {
                pulseT = it.animatedValue as Float
                invalidate()
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(a: android.animation.Animator) {
                    pulseT = -1f; invalidate()
                }
            })
            start()
        }
    }

    override fun onDetachedFromWindow() {
        anim?.cancel(); anim = null
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat(); val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val cy = h / 2f
        val s = min(w, h)
        // speaker glyph: box + cone
        val path = spkPath.apply {
            reset()
            moveTo(s * 0.06f, cy - s * 0.13f)
            lineTo(s * 0.20f, cy - s * 0.13f)
            lineTo(s * 0.40f, cy - s * 0.30f)
            lineTo(s * 0.40f, cy + s * 0.30f)
            lineTo(s * 0.20f, cy + s * 0.13f)
            lineTo(s * 0.06f, cy + s * 0.13f)
            close()
        }
        fill.alpha = if (level <= 0.01f) 110 else 235
        canvas.drawPath(path, fill)
        fill.alpha = 255
        // three arcs; lit count by level, pulse brightens in sequence
        p.strokeWidth = s * 0.07f
        val lit = when {
            level <= 0.01f -> 0
            level < 0.34f -> 1
            level < 0.72f -> 2
            else -> 3
        }
        for (i in 0 until 3) {
            var r = s * (0.24f + i * 0.17f)
            var alpha = if (i < lit) 225 else 55
            if (pulseT >= 0f) {
                val wavePos = pulseT * 3.4f
                val d = kotlin.math.abs(wavePos - i)
                if (d < 1f) {
                    alpha = maxOf(alpha, (255 * (1f - d)).toInt())
                    // v2.0.9: arc swells outward as the wave passes
                    r += s * 0.045f * (1f - d)
                }
            }
            p.alpha = alpha.coerceIn(0, 255)
            arcRect.set(s * 0.40f - r, cy - r, s * 0.40f + r, cy + r)
            canvas.drawArc(arcRect, -42f, 84f, false, p)
        }
        p.alpha = 255
    }
}

/**
 * v2.0.18: neon light ring around the Dynamic Island capsule
 * while music plays (replaces the beat-groove bounce). A
 * pink/violet/blue/green sweep gradient rotates around the
 * capsule edge with a soft outer glow; pausing dims it to a
 * static faint ring. One small view, one animator, cancelled
 * on detach.
 */
class NeonBorderView(context: Context) : View(context) {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val rect = RectF()
    private val matrix = android.graphics.Matrix()
    private var shader: android.graphics.SweepGradient? = null
    private var shaderW = 0; private var shaderH = 0
    private var angle = 0f
    private var glow = 0f // 0 dim/paused, 1 full neon
    private var active = false
    private var anim: android.animation.ValueAnimator? = null
    var cornerDp: Float = 24f

    fun setActive(v: Boolean) {
        if (active == v && anim != null) return
        active = v
        startLoop()
    }

    private fun startLoop() {
        if (anim != null) return
        anim = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1000
            repeatCount = android.animation.ValueAnimator.INFINITE
            interpolator = android.view.animation.LinearInterpolator()
            var last = 0L
            addUpdateListener {
                val now = android.os.SystemClock.uptimeMillis()
                val dt = if (last == 0L) 16f
                    else (now - last).toFloat().coerceAtMost(50f)
                last = now
                val target = if (active) 1f else 0f
                glow += (target - glow) * (dt / 260f).coerceAtMost(1f)
                if (active) angle = (angle + dt * 0.14f) % 360f
                if (!active && glow < 0.01f) {
                    glow = 0f
                    anim?.cancel(); anim = null
                }
                invalidate()
            }
            start()
        }
    }

    override fun onDetachedFromWindow() {
        anim?.cancel(); anim = null
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat(); val h = height.toFloat()
        if (w <= 0f || h <= 0f || glow <= 0.01f) return
        val d = resources.displayMetrics.density
        if (shader == null || shaderW != width || shaderH != height) {
            shaderW = width; shaderH = height
            shader = android.graphics.SweepGradient(w / 2f, h / 2f,
                intArrayOf(
                    Color.parseColor("#FF3CB4"),
                    Color.parseColor("#8B5CFF"),
                    Color.parseColor("#00C8FF"),
                    Color.parseColor("#00FFAA"),
                    Color.parseColor("#FF3CB4")),
                null)
        }
        matrix.setRotate(angle, w / 2f, h / 2f)
        shader?.setLocalMatrix(matrix)
        p.shader = shader
        val r = cornerDp * d
        // outer glow passes, then the bright core line
        for ((inset, sw, alpha) in listOf(
                Triple(3.5f * d, 5f * d, 46f),
                Triple(2f * d, 3.2f * d, 90f),
                Triple(1.2f * d, 2f * d, 235f))) {
            p.strokeWidth = sw
            p.alpha = (alpha * glow).toInt().coerceIn(0, 255)
            rect.set(inset, inset, w - inset, h - inset)
            canvas.drawRoundRect(rect,
                (r - inset).coerceAtLeast(2f),
                (r - inset).coerceAtLeast(2f), p)
        }
        p.shader = null
        p.alpha = 255
    }
}

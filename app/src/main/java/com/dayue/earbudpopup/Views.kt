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
    val INDIGO = Color.parseColor("#3B2E7A")
    val VIOLET = Color.parseColor("#7C5CFF")
    val PINK = Color.parseColor("#FF7EB6")
    val BG = Color.parseColor("#F2F0FA")
    val INK = Color.parseColor("#241E3F")
    val MUTED = Color.parseColor("#7A7396")
    val GREEN = Color.parseColor("#30D158")
    // iOS-like neutral palette for liquid-glass mode (v1.3.2)
    val ACCENT = Color.parseColor("#0A84FF")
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
            override fun onDraw(canvas: Canvas) {
                if (width == 0 || height == 0) return
                val cx = width / 2f
                val cy = height * 0.90f
                val rx = width * 0.38f
                val ry = height * 0.055f
                p.shader = RadialGradient(cx, cy, rx,
                    intArrayOf(Color.argb(66, 20, 24, 34), Color.argb(0, 20, 24, 34)),
                    null, Shader.TileMode.CLAMP)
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
        set(v) { field = v; invalidate() }
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val s = min(width, height).toFloat()
        val cx = width / 2f
        val cy = height / 2f
        val r = s / 2f - s * 0.07f
        val rect = RectF(cx - r, cy - r, cx + r, cy + r)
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
            canvas.drawArc(rect, -90f, 360f * level / 100f, false, p)
        }
        p.style = Paint.Style.FILL
        p.color = Color.WHITE
        p.textAlign = Paint.Align.CENTER
        p.isFakeBoldText = true
        p.textSize = s * 0.26f
        val text = if (level in 0..100) "$level%" else "—"
        canvas.drawText(text, cx, cy + p.textSize * 0.36f, p)
    }
}

/** Small animated check badge: circle scales in, check draws. */
class CheckView(context: Context) : View(context) {
    var progress: Float = 0f
        set(v) { field = v; invalidate() }
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)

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
            val path = Path()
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
        set(v) { field = v; invalidate() }
    var lowThreshold: Int = 20
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat(); val h = height.toFloat()
        val bodyW = w * 0.86f
        val r = h * 0.28f
        p.setShadowLayer(h * 0.08f, 0f, h * 0.04f, Color.argb(100, 0, 0, 0))
        p.style = Paint.Style.STROKE
        p.strokeWidth = h * 0.09f
        p.color = Color.argb(220, 255, 255, 255)
        canvas.drawRoundRect(RectF(p.strokeWidth, p.strokeWidth, bodyW, h - p.strokeWidth), r, r, p)
        p.style = Paint.Style.FILL
        canvas.drawRoundRect(RectF(bodyW + w * 0.03f, h * 0.32f, w, h * 0.68f), r * 0.5f, r * 0.5f, p)
        if (level in 0..100) {
            p.color = when {
                level <= maxOf(20, lowThreshold) -> Color.parseColor("#FF5252")
                level <= 50 -> Color.parseColor("#FFC24B")
                else -> Palette.GREEN
            }
            val inset = h * 0.16f
            val fillW = (bodyW - inset * 2) * level / 100f
            if (fillW > 0) canvas.drawRoundRect(
                RectF(inset, inset, inset + fillW, h - inset), r * 0.6f, r * 0.6f, p)
        }
        p.clearShadowLayer()
    }
}

/** Built-in gradient themes for the default popup background. */
object Themes {
    data class Theme(val name: String, val colors: IntArray)
    val all = listOf(
        Theme("靛蓝紫", intArrayOf(Color.parseColor("#3B2E7A"), Color.parseColor("#7C5CFF"))),
        Theme("樱花粉", intArrayOf(Color.parseColor("#FF9EBB"), Color.parseColor("#FF6FA5"))),
        Theme("薄荷绿", intArrayOf(Color.parseColor("#1F9D8A"), Color.parseColor("#5FD68B"))),
        Theme("落日橙", intArrayOf(Color.parseColor("#FF8A5C"), Color.parseColor("#FF5E7A"))),
        Theme("深海蓝", intArrayOf(Color.parseColor("#123A6D"), Color.parseColor("#1E90C7")))
    )
    fun colors(index: Int): IntArray = all[index.coerceIn(0, all.size - 1)].colors
}

/** Media control icon: 0=previous, 1=play, 2=pause, 3=next. Original drawing. */
class MediaIconView(context: Context, var kind: Int,
                    var color: Int = Color.WHITE) : View(context) {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat(); val h = height.toFloat()
        val s = min(w, h)
        val cx = w / 2f; val cy = h / 2f
        p.style = Paint.Style.FILL
        p.color = color
        p.setShadowLayer(s * 0.05f, 0f, s * 0.02f, Color.argb(64, 0, 0, 0))
        fun tri(x: Float, dir: Float) {
            val path = Path().apply {
                moveTo(x - dir * s * 0.16f, cy - s * 0.22f)
                lineTo(x + dir * s * 0.20f, cy)
                lineTo(x - dir * s * 0.16f, cy + s * 0.22f)
                close()
            }
            canvas.drawPath(path, p)
        }
        when (kind) {
            0 -> { // previous: bar + two left triangles
                canvas.drawRoundRect(RectF(cx - s * 0.34f, cy - s * 0.22f,
                    cx - s * 0.24f, cy + s * 0.22f), s * 0.04f, s * 0.04f, p)
                tri(cx - s * 0.02f, -1f); tri(cx + s * 0.26f, -1f)
            }
            1 -> tri(cx + s * 0.03f, 1f)
            2 -> { // pause: two bars
                canvas.drawRoundRect(RectF(cx - s * 0.20f, cy - s * 0.24f,
                    cx - s * 0.05f, cy + s * 0.24f), s * 0.05f, s * 0.05f, p)
                canvas.drawRoundRect(RectF(cx + s * 0.05f, cy - s * 0.24f,
                    cx + s * 0.20f, cy + s * 0.24f), s * 0.05f, s * 0.05f, p)
            }
            else -> { // next
                tri(cx - s * 0.26f, 1f); tri(cx + s * 0.02f, 1f)
                canvas.drawRoundRect(RectF(cx + s * 0.24f, cy - s * 0.22f,
                    cx + s * 0.34f, cy + s * 0.22f), s * 0.04f, s * 0.04f, p)
            }
        }
        p.clearShadowLayer()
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
                private val silver = Color.parseColor("#F4F6F9")
                private val shade = Color.parseColor("#C9D1DC")
                private val dark = Color.parseColor("#5B6572")

                private fun bud(c: Canvas, cx: Float, cy: Float, s: Float, flip: Float) {
                    // earbud body: rounded blob + stem + silicone tip
                    p.style = Paint.Style.FILL
                    p.color = silver
                    c.drawRoundRect(RectF(cx - s * 0.20f, cy - s * 0.30f,
                        cx + s * 0.20f, cy + s * 0.16f), s * 0.18f, s * 0.18f, p)
                    c.drawRoundRect(RectF(cx + flip * s * 0.02f - s * 0.07f,
                        cy + s * 0.05f, cx + flip * s * 0.02f + s * 0.07f,
                        cy + s * 0.46f), s * 0.07f, s * 0.07f, p)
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
                    c.drawOval(RectF(cx - s * 0.36f, h * 0.86f, cx + s * 0.36f, h * 0.95f), p)
                    when (type) {
                        DeviceType.TWS -> {
                            // open case behind, two buds in front
                            p.color = Color.argb(190, 244, 246, 249)
                            c.drawRoundRect(RectF(cx - s * 0.34f, cy - s * 0.02f,
                                cx + s * 0.34f, cy + s * 0.40f), s * 0.14f, s * 0.14f, p)
                            p.color = shade
                            c.drawRoundRect(RectF(cx - s * 0.34f, cy - s * 0.02f,
                                cx + s * 0.34f, cy + s * 0.08f), s * 0.05f, s * 0.05f, p)
                            bud(c, cx - s * 0.20f, cy - s * 0.14f, s * 0.72f, -1f)
                            bud(c, cx + s * 0.20f, cy - s * 0.14f, s * 0.72f, 1f)
                        }
                        DeviceType.NECKBAND -> {
                            p.style = Paint.Style.STROKE
                            p.strokeCap = Paint.Cap.ROUND
                            p.strokeWidth = s * 0.09f
                            p.color = silver
                            c.drawArc(RectF(cx - s * 0.34f, cy - s * 0.42f,
                                cx + s * 0.34f, cy + s * 0.30f), 20f, 140f, false, p)
                            p.style = Paint.Style.FILL
                            bud(c, cx - s * 0.34f, cy + s * 0.16f, s * 0.5f, -1f)
                            bud(c, cx + s * 0.34f, cy + s * 0.16f, s * 0.5f, 1f)
                        }
                        DeviceType.WIRED -> {
                            p.style = Paint.Style.STROKE
                            p.strokeCap = Paint.Cap.ROUND
                            p.strokeWidth = s * 0.035f
                            p.color = shade
                            val path = Path().apply {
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
                            c.drawArc(RectF(cx - s * 0.32f, cy - s * 0.44f,
                                cx + s * 0.32f, cy + s * 0.24f), 180f, 180f, false, p)
                            p.style = Paint.Style.FILL
                            for (side in listOf(-1f, 1f)) {
                                val ex = cx + side * s * 0.32f
                                p.color = silver
                                c.drawRoundRect(RectF(ex - s * 0.11f, cy - s * 0.14f,
                                    ex + s * 0.11f, cy + s * 0.26f), s * 0.10f, s * 0.10f, p)
                                p.color = shade
                                c.drawRoundRect(RectF(ex - side * s * 0.11f - s * 0.035f,
                                    cy - s * 0.08f, ex - side * s * 0.11f + s * 0.035f,
                                    cy + s * 0.20f), s * 0.035f, s * 0.035f, p)
                            }
                        }
                        DeviceType.SPEAKER -> {
                            p.style = Paint.Style.FILL
                            p.color = silver
                            c.drawRoundRect(RectF(cx - s * 0.26f, cy - s * 0.42f,
                                cx + s * 0.26f, cy + s * 0.42f), s * 0.12f, s * 0.12f, p)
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

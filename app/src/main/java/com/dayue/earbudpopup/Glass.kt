package com.dayue.earbudpopup

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.ClipDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.view.MotionEvent
import android.view.View
import android.view.animation.OvershootInterpolator
import android.widget.FrameLayout
import android.widget.SeekBar
import kotlin.math.max
import kotlin.math.min

/**
 * Liquid Glass material, iOS 26 "clear" style — deliberately SUBTLE.
 *
 * v1.3.2 redesign after user feedback ("太明显了，没有 iOS 那种感觉"):
 * the glass is now nearly clear. Fill is white at ~8-14% alpha, the
 * rim is a single hairline that is brightest (~35% white) along the
 * top edge and fades away, there is no chromatic fringe, no specular
 * band and no shimmer sweep. The content underneath (the user's GIF)
 * is the hero; controls just float quietly on top of it.
 *
 * Variants:
 *  - CLEAR:  near-transparent, for the popup bar / pill over art
 *  - TINTED: translucent color (primary buttons, selected chips,
 *            disconnect card) — still glassy, not solid paint
 *  - LIGHT:  milky white ~55% for cards on the calm main backdrop,
 *            hairline dark border like iOS grouped lists
 */
enum class GlassVariant { CLEAR, TINTED, LIGHT }

class GlassDrawable(
    private val radiusPx: Float,
    private val variant: GlassVariant = GlassVariant.CLEAR,
    private val tint: Int = Palette.ACCENT,
    private val fillAlphaScale: Float = 1f
) : Drawable() {
    /** Kept for API compatibility; shimmer is gone in v1.3.2 (no-op). */
    var shimmer: Float = -1f
    /** 0..1 slight brightening while pressed. */
    var boost: Float = 0f
        set(v) { field = v; invalidateSelf() }

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var alpha = 255
    private var colorFilter: ColorFilter? = null

    override fun draw(canvas: Canvas) {
        val b = bounds
        if (b.width() <= 0 || b.height() <= 0) return
        val rect = RectF(b)
        val r = min(radiusPx, min(b.width(), b.height()) / 2f)
        val boostA = (boost * 26).toInt()

        // Nearly-clear fill. CLEAR tops out around 14% white.
        val (topA, midA, botA) = when (variant) {
            GlassVariant.CLEAR -> Triple(36, 22, 30)
            GlassVariant.TINTED -> Triple(196, 178, 188)
            GlassVariant.LIGHT -> Triple(150, 134, 144)
        }
        fun fillColor(a0: Int): Int {
            val a = ((a0 * fillAlphaScale).toInt() + boostA).coerceAtMost(255)
            return when (variant) {
                GlassVariant.CLEAR, GlassVariant.LIGHT ->
                    Color.argb(a, 255, 255, 255)
                GlassVariant.TINTED -> Color.argb(
                    a, Color.red(tint), Color.green(tint), Color.blue(tint))
            }
        }

        val clip = Path().apply { addRoundRect(rect, r, r, Path.Direction.CW) }
        canvas.save()
        canvas.clipPath(clip)

        paint.style = Paint.Style.FILL
        paint.shader = LinearGradient(
            0f, rect.top, 0f, rect.bottom,
            intArrayOf(fillColor(topA), fillColor(midA), fillColor(botA)),
            floatArrayOf(0f, 0.5f, 1f), Shader.TileMode.CLAMP)
        canvas.drawRect(rect, paint)
        paint.shader = null

        // Faint top sheen — just a hint of light, not a band.
        if (variant != GlassVariant.TINTED) {
            val sheenH = max(rect.height() * 0.4f, 4f)
            paint.shader = LinearGradient(
                0f, rect.top, 0f, rect.top + sheenH,
                intArrayOf(
                    Color.argb((26 * fillAlphaScale).toInt(), 255, 255, 255),
                    Color.argb(0, 255, 255, 255)),
                null, Shader.TileMode.CLAMP)
            canvas.drawRect(rect.left, rect.top, rect.right, rect.top + sheenH, paint)
            paint.shader = null
        }
        canvas.restore()

        // Hairline rim: brightest on the top edge, fading down.
        // No chromatic fringe — plain white (or faint dark on LIGHT).
        val inset = 0.5f
        val rim = RectF(rect.left + inset, rect.top + inset,
            rect.right - inset, rect.bottom - inset)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 1f
        paint.shader = LinearGradient(
            0f, rim.top, 0f, rim.bottom,
            if (variant == GlassVariant.LIGHT) intArrayOf(
                Color.argb(160, 255, 255, 255),
                Color.argb(28, 60, 60, 67),
                Color.argb(20, 60, 60, 67))
            else intArrayOf(
                Color.argb(92, 255, 255, 255),
                Color.argb(38, 255, 255, 255),
                Color.argb(22, 255, 255, 255)),
            floatArrayOf(0f, 0.45f, 1f), Shader.TileMode.CLAMP)
        canvas.drawRoundRect(rim, r, r, paint)
        paint.shader = null
        paint.style = Paint.Style.FILL
    }

    override fun setAlpha(alpha: Int) { this.alpha = alpha; invalidateSelf() }
    override fun getAlpha(): Int = alpha
    override fun setColorFilter(colorFilter: ColorFilter?) {
        this.colorFilter = colorFilter; invalidateSelf()
    }
    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

object Glass {
    fun dp(context: Context, v: Int): Int =
        (v * context.resources.displayMetrics.density).toInt()

    fun drawable(context: Context, radiusDp: Int,
                 variant: GlassVariant = GlassVariant.CLEAR,
                 tint: Int = Palette.ACCENT): GlassDrawable =
        GlassDrawable(dp(context, radiusDp).toFloat(), variant, tint)

    /** Press feedback: gentle 0.96 scale, slight brighten, soft return. */
    fun pressMorph(view: View) {
        view.setOnTouchListener { v, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.animate().scaleX(0.96f).scaleY(0.96f).setDuration(120).start()
                    (v.background as? GlassDrawable)?.boost = 1f
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.animate().scaleX(1f).scaleY(1f).setDuration(280)
                        .setInterpolator(OvershootInterpolator(1.4f)).start()
                    (v.background as? GlassDrawable)?.boost = 0f
                }
            }
            false // never consume: clicks / seek / dismiss still work
        }
    }

    /** Quiet iOS-style volume slider: thin track, white fill, plain thumb. */
    fun styleSeekBar(context: Context, seek: SeekBar) {
        val density = context.resources.displayMetrics.density
        fun dpf(v: Float) = v * density
        val track = GradientDrawable().apply {
            cornerRadius = dpf(3f)
            setColor(Color.argb(52, 255, 255, 255))
        }
        val fill = GradientDrawable().apply {
            cornerRadius = dpf(3f)
            setColor(Color.argb(225, 255, 255, 255))
        }
        val clip = ClipDrawable(
            fill, android.view.Gravity.START, ClipDrawable.HORIZONTAL)
        val layers = LayerDrawable(arrayOf(track, clip)).apply {
            setId(0, android.R.id.background)
            setId(1, android.R.id.progress)
            setLayerHeight(0, dpf(5f).toInt())
            setLayerHeight(1, dpf(5f).toInt())
            setLayerGravity(0, android.view.Gravity.CENTER_VERTICAL)
            setLayerGravity(1, android.view.Gravity.CENTER_VERTICAL)
        }
        seek.progressDrawable = layers
        seek.thumb = GlassThumbDrawable(dpf(9f))
        seek.splitTrack = false
    }
}

/** Plain white round thumb with a soft shadow (iOS slider style). */
class GlassThumbDrawable(private val radius: Float) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    override fun draw(canvas: Canvas) {
        val b = bounds
        val cx = b.exactCenterX(); val cy = b.exactCenterY()
        paint.style = Paint.Style.FILL
        paint.setShadowLayer(radius * 0.45f, 0f, radius * 0.14f,
            Color.argb(70, 0, 0, 0))
        paint.color = Color.WHITE
        canvas.drawCircle(cx, cy, radius, paint)
        paint.clearShadowLayer()
    }
    override fun getIntrinsicWidth(): Int = (radius * 2).toInt()
    override fun getIntrinsicHeight(): Int = (radius * 2).toInt()
    override fun setAlpha(alpha: Int) {}
    override fun setColorFilter(colorFilter: ColorFilter?) {}
    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

/**
 * Hairline rim overlay for the whole popup card. Rim only — no fill,
 * no shimmer — so the artwork underneath is untouched.
 */
class GlassRimView(context: Context, private val radiusDp: Int) : View(context) {
    var shimmer: Float = -1f // kept for compatibility; no-op in v1.3.2
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

    init { isClickable = false; isFocusable = false }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width <= 0 || height <= 0) return
        val r = radiusDp * resources.displayMetrics.density
        val rim = RectF(0.5f, 0.5f, width - 0.5f, height - 0.5f)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 1f
        paint.shader = LinearGradient(
            0f, rim.top, 0f, rim.bottom,
            intArrayOf(
                Color.argb(80, 255, 255, 255),
                Color.argb(26, 255, 255, 255),
                Color.argb(16, 255, 255, 255)),
            floatArrayOf(0f, 0.5f, 1f), Shader.TileMode.CLAMP)
        canvas.drawRoundRect(rim, r, r, paint)
        paint.shader = null
    }
}

/**
 * A liquid-glass panel that WRAPS its content tightly.
 *
 * History: v1.3 put a MATCH_PARENT blurred-snapshot ImageView inside
 * this FrameLayout and the panel ballooned to half the card (fixed in
 * v1.3.1 by removing the snapshot). v1.3.2 keeps that fix and makes
 * the material nearly clear — no backdrop bitmap, no blur layer, the
 * panel can never be inflated and the GIF shows through live.
 */
class GlassPanel(context: Context, radiusDp: Int) : FrameLayout(context) {
    init {
        background = Glass.drawable(context, radiusDp, GlassVariant.CLEAR)
        clipToOutline = true
        outlineProvider = object : android.view.ViewOutlineProvider() {
            override fun getOutline(v: View, outline: android.graphics.Outline) {
                val r = radiusDp * context.resources.displayMetrics.density
                outline.setRoundRect(0, 0, v.width, v.height, r)
            }
        }
    }
}

/**
 * Calm backdrop for the main UI: soft neutral gradient with two very
 * faint color washes. Replaces the garish purple/pink blob backdrop —
 * light glass cards sit on top, iOS Settings style.
 */
class CalmBackdropView(context: Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat(); val h = height.toFloat()
        paint.style = Paint.Style.FILL
        paint.shader = LinearGradient(0f, 0f, 0f, h,
            intArrayOf(
                Color.parseColor("#F4F6FA"),
                Color.parseColor("#E9EDF4"),
                Color.parseColor("#E2E8F1")),
            floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP)
        canvas.drawRect(0f, 0f, w, h, paint)
        paint.shader = null
        fun wash(cx: Float, cy: Float, r: Float, color: Int, alpha: Int) {
            paint.shader = android.graphics.RadialGradient(cx, cy, r,
                intArrayOf(
                    Color.argb(alpha, Color.red(color), Color.green(color),
                        Color.blue(color)),
                    Color.argb(0, Color.red(color), Color.green(color),
                        Color.blue(color))),
                null, Shader.TileMode.CLAMP)
            canvas.drawCircle(cx, cy, r, paint)
            paint.shader = null
        }
        wash(w * 0.08f, h * 0.06f, w * 0.7f, Color.parseColor("#B9D2F2"), 64)
        wash(w * 0.95f, h * 0.30f, w * 0.65f, Color.parseColor("#F2CFE0"), 48)
    }
}

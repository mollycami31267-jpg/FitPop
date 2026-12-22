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
import android.view.animation.PathInterpolator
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

/**
 * Shared motion curves (v2.0.3 smoothness pass). easeOut is the
 * iOS-like cubic-bezier(0.22, 1, 0.36, 1): fast start, long soft
 * landing — entrances feel responsive without overshoot wobble.
 * easeIn accelerates away for exits so dismissal feels decisive.
 */
object Motion {
    val easeOut = PathInterpolator(0.22f, 1f, 0.36f, 1f)
    val easeIn = PathInterpolator(0.4f, 0f, 1f, 1f)
    /** v2.0.4: small elastic settle for pop-ins (landing moment only). */
    val pop = OvershootInterpolator(1.6f)
    val popSoft = OvershootInterpolator(1.1f)

    /**
     * v2.0.7: damped-spring curve for the card landing. Overshoots
     * ~7% once, then settles without wobbling forever (unlike a big
     * OvershootInterpolator). f(0)=0, f(1)=1 exactly, so the card
     * always ends precisely at rest. Use for translation/scale only,
     * never alpha (values briefly exceed 1).
     */
    val spring = android.view.animation.Interpolator { t ->
        if (t <= 0f) 0f else if (t >= 1f) 1f
        else 1f - kotlin.math.exp(-5.2f * t) *
            kotlin.math.cos(7.6f * t)
    }
    /** v2.0.7: gentler spring (one ~3% overshoot) for layers. */
    val springSoft = android.view.animation.Interpolator { t ->
        if (t <= 0f) 0f else if (t >= 1f) 1f
        else 1f - kotlin.math.exp(-6.4f * t) *
            kotlin.math.cos(6.8f * t)
    }

    // v2.0.4: registry for looping animators (float / pulse / ken
    // burns) so they can be cancelled as a tree when a popup or page
    // goes away — no background spinning, no battery drain.
    private val loops = java.util.WeakHashMap<View, MutableList<android.animation.ValueAnimator>>()

    fun registerLoop(view: View, anim: android.animation.ValueAnimator) {
        loops.getOrPut(view) { mutableListOf() }.add(anim)
        view.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {}
            override fun onViewDetachedFromWindow(v: View) {
                cancelLoops(v)
                v.removeOnAttachStateChangeListener(this)
            }
        })
    }

    fun cancelLoops(view: View) {
        loops.remove(view)?.forEach { it.cancel() }
    }

    fun cancelTree(root: View) {
        cancelLoops(root)
        root.animate().cancel()
        if (root is android.view.ViewGroup) {
            for (i in 0 until root.childCount) cancelTree(root.getChildAt(i))
        }
    }

    /** Staggered rise+fade entrance for a layer of the popup / page.
     *  v2.0.7: layers also scale 0.965 -> 1 on the soft spring, so
     *  they feel like they settle into place instead of sliding. */
    fun riseIn(view: View, delayMs: Long, risePx: Float, durationMs: Long = 520) {
        view.alpha = 0f
        view.translationY = risePx
        view.scaleX = 0.965f
        view.scaleY = 0.965f
        view.animate().alpha(1f).translationY(0f).scaleX(1f).scaleY(1f)
            .setStartDelay(delayMs).setDuration(durationMs)
            .setInterpolator(springSoft).start()
    }

    /**
     * v2.0.7: slow scale breathing loop (background art, cover art).
     * Sine-driven so there is no direction-change kink; registered
     * for tree/detach cancellation like every other loop.
     */
    fun breatheLoop(view: View, fromScale: Float, toScale: Float,
                    periodMs: Long = 6000, startDelayMs: Long = 0) {
        // NOTE: no cancelLoops here — breathing (scale) is meant to
        // compose with floatLoop (translation/rotation) on one view
        val anim = android.animation.ValueAnimator.ofFloat(0f, (Math.PI * 2).toFloat()).apply {
            duration = periodMs
            startDelay = startDelayMs
            repeatCount = android.animation.ValueAnimator.INFINITE
            interpolator = android.view.animation.LinearInterpolator()
            addUpdateListener {
                val phase = it.animatedValue as Float
                val f = 0.5f - 0.5f * kotlin.math.cos(phase)
                val s = fromScale + (toScale - fromScale) * f
                view.scaleX = s; view.scaleY = s
            }
            start()
        }
        registerLoop(view, anim)
    }

    /** Scale pop-in with a small elastic settle. */
    fun popIn(view: View, delayMs: Long, fromScale: Float = 0.6f,
              durationMs: Long = 520) {
        view.alpha = 0f
        view.scaleX = fromScale
        view.scaleY = fromScale
        view.animate().alpha(1f).scaleX(1f).scaleY(1f)
            .setStartDelay(delayMs).setDuration(durationMs)
            .setInterpolator(pop).start()
    }

    /** Gentle sine float loop (headphone illustration breathing). */
    fun floatLoop(view: View, ampPx: Float, periodMs: Long = 2400,
                  startDelayMs: Long = 0) {
        val anim = android.animation.ValueAnimator.ofFloat(0f, (Math.PI * 2).toFloat()).apply {
            duration = periodMs
            startDelay = startDelayMs
            repeatCount = android.animation.ValueAnimator.INFINITE
            interpolator = android.view.animation.LinearInterpolator()
            addUpdateListener {
                val phase = it.animatedValue as Float
                view.translationY = kotlin.math.sin(phase) * ampPx
                // v2.0.7: tiny sway so the float feels alive, not
                // like an elevator (phase-shifted from the bob)
                view.rotation = kotlin.math.sin(phase + 1.2f) * 1.6f
            }
            start()
        }
        registerLoop(view, anim)
    }

    /** Soft alpha/scale pulse loop (status dot, low battery). */
    fun pulseLoop(view: View, minAlpha: Float = 0.45f, maxScale: Float = 1f,
                  periodMs: Long = 1100, startDelayMs: Long = 0) {
        val anim = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
            duration = periodMs
            startDelay = startDelayMs
            repeatCount = android.animation.ValueAnimator.INFINITE
            repeatMode = android.animation.ValueAnimator.REVERSE
            interpolator = android.view.animation.AccelerateDecelerateInterpolator()
            addUpdateListener {
                val t = it.animatedValue as Float
                view.alpha = minAlpha + (1f - minAlpha) * t
                val s = 1f + (maxScale - 1f) * t
                view.scaleX = s; view.scaleY = s
            }
            start()
        }
        registerLoop(view, anim)
    }

    /** Slow Ken Burns zoom for static backgrounds (never for GIFs).
     *  v2.0.7: starts at 1.02 (the entrance settle point) and drifts
     *  diagonally a few px while zooming, sine-driven, no kink. */
    fun kenBurns(view: View, toScale: Float = 1.07f, periodMs: Long = 9000) {
        cancelLoops(view)
        val drift = 6f * view.resources.displayMetrics.density
        val anim = android.animation.ValueAnimator.ofFloat(0f, (Math.PI * 2).toFloat()).apply {
            duration = periodMs
            repeatCount = android.animation.ValueAnimator.INFINITE
            interpolator = android.view.animation.LinearInterpolator()
            addUpdateListener {
                val phase = it.animatedValue as Float
                val f = 0.5f - 0.5f * kotlin.math.cos(phase)
                val s = 1.02f + (toScale - 1.02f) * f
                view.scaleX = s; view.scaleY = s
                view.translationX = (f - 0.5f) * drift
                view.translationY = (0.5f - f) * drift * 0.6f
            }
            start()
        }
        registerLoop(view, anim)
    }
}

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
    // v2.0.3: cached geometry/shaders. This drawable sits over the
    // animated GIF, so draw() runs on every GIF frame; allocating
    // Path/RectF/gradients per frame caused GC jank during the
    // entrance animation. Rebuild only when bounds/boost change.
    private val rect = RectF()
    private val rimRect = RectF()
    private val clipPath = Path()
    private var fillShader: LinearGradient? = null
    private var sheenShader: LinearGradient? = null
    private var rimShader: LinearGradient? = null
    private var cachedW = -1
    private var cachedH = -1
    private var cachedBoost = -1f
    private var cachedRadius = 0f

    override fun draw(canvas: Canvas) {
        val b = bounds
        if (b.width() <= 0 || b.height() <= 0) return
        if (b.width() != cachedW || b.height() != cachedH || boost != cachedBoost) {
            cachedW = b.width(); cachedH = b.height(); cachedBoost = boost
            rect.set(b)
            cachedRadius = min(radiusPx, min(b.width(), b.height()) / 2f)
            val boostA = (boost * 26).toInt()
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
            clipPath.reset()
            clipPath.addRoundRect(rect, cachedRadius, cachedRadius, Path.Direction.CW)
            fillShader = LinearGradient(
                0f, rect.top, 0f, rect.bottom,
                intArrayOf(fillColor(topA), fillColor(midA), fillColor(botA)),
                floatArrayOf(0f, 0.5f, 1f), Shader.TileMode.CLAMP)
            sheenShader = if (variant != GlassVariant.TINTED) {
                val sheenH = max(rect.height() * 0.4f, 4f)
                LinearGradient(
                    0f, rect.top, 0f, rect.top + sheenH,
                    intArrayOf(
                        Color.argb((26 * fillAlphaScale).toInt(), 255, 255, 255),
                        Color.argb(0, 255, 255, 255)),
                    null, Shader.TileMode.CLAMP)
            } else null
            val inset = 0.5f
            rimRect.set(rect.left + inset, rect.top + inset,
                rect.right - inset, rect.bottom - inset)
            rimShader = LinearGradient(
                0f, rimRect.top, 0f, rimRect.bottom,
                if (variant == GlassVariant.LIGHT) intArrayOf(
                    Color.argb(160, 255, 255, 255),
                    Color.argb(34, 91, 61, 240),
                    Color.argb(22, 91, 61, 240))
                else intArrayOf(
                    Color.argb(120, 255, 255, 255),
                    Color.argb(44, 255, 255, 255),
                    Color.argb(22, 255, 255, 255)),
                floatArrayOf(0f, 0.45f, 1f), Shader.TileMode.CLAMP)
        }
        canvas.save()
        canvas.clipPath(clipPath)
        paint.style = Paint.Style.FILL
        paint.shader = fillShader
        canvas.drawRect(rect, paint)
        paint.shader = null
        if (sheenShader != null) {
            val sheenH = max(rect.height() * 0.4f, 4f)
            paint.shader = sheenShader
            canvas.drawRect(rect.left, rect.top, rect.right, rect.top + sheenH, paint)
            paint.shader = null
        }
        canvas.restore()
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 1f
        paint.shader = rimShader
        canvas.drawRoundRect(rimRect, cachedRadius, cachedRadius, paint)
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
                    // v2.0.3: quicker, shallower press (90ms to 0.965)
                    // so taps feel instant; cancel any return animation
                    // first so rapid taps never fight each other.
                    v.animate().cancel()
                    // v2.0.4: deeper press + elastic rebound so taps
                    // feel alive, still instant on the way down
                    v.animate().scaleX(0.94f).scaleY(0.94f).setDuration(90)
                        .setInterpolator(Motion.easeOut).start()
                    (v.background as? GlassDrawable)?.boost = 1f
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.animate().cancel()
                    v.animate().scaleX(1f).scaleY(1f).setDuration(340)
                        .setInterpolator(OvershootInterpolator(2.4f)).start()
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
        val fill = GradientDrawable(
            GradientDrawable.Orientation.LEFT_RIGHT,
            intArrayOf(Color.argb(235, 197, 181, 255),
                Color.argb(245, 255, 255, 255))).apply {
            cornerRadius = dpf(3f)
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
    /** v2.0.4: grows while the volume slider is being dragged. */
    var scale: Float = 1f
        set(v) { if (field != v) { field = v; invalidateSelf() } }
    override fun draw(canvas: Canvas) {
        val b = bounds
        val cx = b.exactCenterX(); val cy = b.exactCenterY()
        paint.style = Paint.Style.FILL
        paint.setShadowLayer(radius * 0.45f, 0f, radius * 0.14f,
            Color.argb(70, 0, 0, 0))
        paint.color = Color.WHITE
        canvas.drawCircle(cx, cy, radius * scale, paint)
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
    private val rim = RectF()
    private var rimShader: LinearGradient? = null
    private var cachedW = -1
    private var cachedH = -1

    init { isClickable = false; isFocusable = false }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width <= 0 || height <= 0) return
        // v2.0.3: cache shader/rect — redrawn on every GIF frame.
        if (width != cachedW || height != cachedH) {
            cachedW = width; cachedH = height
            rim.set(0.5f, 0.5f, width - 0.5f, height - 0.5f)
            rimShader = LinearGradient(
                0f, rim.top, 0f, rim.bottom,
                intArrayOf(
                    Color.argb(110, 255, 255, 255),
                    Color.argb(26, 255, 255, 255),
                    Color.argb(16, 255, 255, 255)),
                floatArrayOf(0f, 0.5f, 1f), Shader.TileMode.CLAMP)
        }
        val r = radiusDp * resources.displayMetrics.density
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 1f
        paint.shader = rimShader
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
    private var bgShader: LinearGradient? = null
    private var wash1: android.graphics.RadialGradient? = null
    private var wash2: android.graphics.RadialGradient? = null
    private var cachedW = -1
    private var cachedH = -1

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width <= 0 || height <= 0) return
        // v2.0.3: build shaders once per size instead of every draw
        // (this backdrop is redrawn while the settings list scrolls).
        if (width != cachedW || height != cachedH) {
            cachedW = width; cachedH = height
            val w = width.toFloat(); val h = height.toFloat()
            bgShader = LinearGradient(0f, 0f, 0f, h,
                intArrayOf(
                    Color.parseColor("#F7F5FD"),
                    Color.parseColor("#EEEAF9"),
                    Color.parseColor("#E6E0F5")),
                floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP)
            fun wash(cx: Float, cy: Float, r: Float, color: Int, alpha: Int) =
                android.graphics.RadialGradient(cx, cy, r,
                    intArrayOf(
                        Color.argb(alpha, Color.red(color), Color.green(color),
                            Color.blue(color)),
                        Color.argb(0, Color.red(color), Color.green(color),
                            Color.blue(color))),
                    null, Shader.TileMode.CLAMP)
            wash1 = wash(w * 0.08f, h * 0.06f, w * 0.7f, Color.parseColor("#B7A6FF"), 72)
            wash2 = wash(w * 0.95f, h * 0.30f, w * 0.65f, Color.parseColor("#FFC7DE"), 52)
        }
        val w = width.toFloat(); val h = height.toFloat()
        paint.style = Paint.Style.FILL
        paint.shader = bgShader
        canvas.drawRect(0f, 0f, w, h, paint)
        paint.shader = wash1
        canvas.drawCircle(w * 0.08f, h * 0.06f, w * 0.7f, paint)
        paint.shader = wash2
        canvas.drawCircle(w * 0.95f, h * 0.30f, w * 0.65f, paint)
        paint.shader = null
    }
}

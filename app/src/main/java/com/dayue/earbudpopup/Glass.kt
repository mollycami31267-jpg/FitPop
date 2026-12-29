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
    /** v2.0.15: easeOutQuint for the island snapshot morph —
     *  very fast start, long soft landing, no overshoot. */
    val easeOutQuint = PathInterpolator(0.23f, 1f, 0.32f, 1f)
    val easeIn = PathInterpolator(0.4f, 0f, 1f, 1f)
    /** v2.0.4: small elastic settle for pop-ins (landing moment only). */
    val pop = OvershootInterpolator(2.35f)
    val popSoft = OvershootInterpolator(1.75f)

    /**
     * v2.0.7: damped-spring curve for the card landing. Overshoots
     * ~7% once, then settles without wobbling forever (unlike a big
     * OvershootInterpolator). f(0)=0, f(1)=1 exactly, so the card
     * always ends precisely at rest. Use for translation/scale only,
     * never alpha (values briefly exceed 1).
     */
    val spring = android.view.animation.Interpolator { t ->
        if (t <= 0f) 0f else if (t >= 1f) 1f
        else 1f - kotlin.math.exp(-4.6f * t) *
            kotlin.math.cos(8.4f * t)
    }
    /** v2.0.7: gentler spring (one ~3% overshoot) for layers. */
    val springSoft = android.view.animation.Interpolator { t ->
        if (t <= 0f) 0f else if (t >= 1f) 1f
        else 1f - kotlin.math.exp(-5.6f * t) *
            kotlin.math.cos(7.4f * t)
    }
    /**
     * v2.0.9: livelier spring for the card landing / snap-back —
     * ~11% overshoot with a visible second settle, still ending
     * exactly at rest. Translation/scale/rotation only, never alpha.
     */
    val springBouncy = android.view.animation.Interpolator { t ->
        if (t <= 0f) 0f else if (t >= 1f) 1f
        else 1f - kotlin.math.exp(-3.5f * t) *
            kotlin.math.cos(10.2f * t)
    }
    /** v2.3.0: liquid landing — ~14% overshoot with a visible
     *  second settle, ends exactly at rest. Popup card landing
     *  only (translation/scale/rotation, never alpha). */
    val springLiquid = android.view.animation.Interpolator { t ->
        if (t <= 0f) 0f else if (t >= 1f) 1f
        else 1f - kotlin.math.exp(-3.1f * t) *
            kotlin.math.cos(11.0f * t)
    }

    /** v2.2.0 preset spring: Smooth/Snappy/Bouncy. */
    fun presetSpring(context: Context): android.view.animation.Interpolator =
        when (Prefs.animPreset(context)) {
            0 -> springSoft
            1 -> spring
            else -> springBouncy
        }
    fun presetDuration(context: Context, baseMs: Long): Long =
        when (Prefs.animPreset(context)) {
            0 -> (baseMs * 1.18f).toLong()
            1 -> (baseMs * 0.78f).toLong()
            else -> baseMs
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

    /** v2.0.14: freeze every looping animator in the tree (island
     *  morph runs alone); resumeTree thaws exactly those paused. */
    fun pauseTree(root: View) {
        loops[root]?.forEach {
            if (it.isStarted && !it.isPaused) it.pause()
        }
        if (root is android.view.ViewGroup) {
            for (i in 0 until root.childCount) pauseTree(root.getChildAt(i))
        }
    }

    fun resumeTree(root: View) {
        loops[root]?.forEach { if (it.isPaused) it.resume() }
        if (root is android.view.ViewGroup) {
            for (i in 0 until root.childCount) resumeTree(root.getChildAt(i))
        }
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
    fun riseIn(view: View, delayMs: Long, risePx: Float, durationMs: Long = 520,
               slidePx: Float = 0f) {
        view.alpha = 0f
        view.translationY = risePx
        view.translationX = slidePx
        view.scaleX = 0.94f
        view.scaleY = 0.94f
        view.animate().alpha(1f).translationY(0f).translationX(0f)
            .scaleX(1f).scaleY(1f)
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
              durationMs: Long = 520, fromRotation: Float = 0f) {
        view.alpha = 0f
        view.scaleX = fromScale
        view.scaleY = fromScale
        view.rotation = fromRotation
        view.animate().alpha(1f).scaleX(1f).scaleY(1f).rotation(0f)
            .setStartDelay(delayMs).setDuration(durationMs)
            .setInterpolator(pop).start()
    }

    /**
     * v2.0.9: gentle rotation sway loop (album cover). Composes with
     * breatheLoop (scale) on the same view; registered for cancel.
     */
    fun swayLoop(view: View, ampDeg: Float = 1.4f,
                 periodMs: Long = 3600, startDelayMs: Long = 0) {
        val anim = android.animation.ValueAnimator.ofFloat(
            0f, (Math.PI * 2).toFloat()).apply {
            duration = periodMs
            startDelay = startDelayMs
            repeatCount = android.animation.ValueAnimator.INFINITE
            interpolator = android.view.animation.LinearInterpolator()
            addUpdateListener {
                val phase = it.animatedValue as Float
                view.rotation = kotlin.math.sin(phase) * ampDeg
            }
            start()
        }
        registerLoop(view, anim)
    }

    /**
     * v2.0.9: beat groove for the headphone illustration while music
     * plays — a soft double-thump scale pulse (~118 BPM feel) with
     * energy easing in/out so play/pause never snaps. Runs on an
     * inner wrapper view so it composes with float/breathe outside.
     * The animator self-cancels once energy reaches rest.
     */
    fun grooveLoop(view: View, amp: Float = 0.055f,
                   playing: () -> Boolean) {
        val anim = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1000
            repeatCount = android.animation.ValueAnimator.INFINITE
            interpolator = android.view.animation.LinearInterpolator()
            var last = 0L
            var energy = 0f
            var phase = 0f
            addUpdateListener {
                val now = android.os.SystemClock.uptimeMillis()
                val dt = if (last == 0L) 16f
                    else (now - last).toFloat().coerceAtMost(50f)
                last = now
                phase += dt / 508f // ~118 BPM beat
                val target = if (playing()) 1f else 0f
                energy += (target - energy) * (dt / 260f).coerceAtMost(1f)
                if (!playing() && energy < 0.01f) {
                    // rest exactly; animator stays registered so a
                    // later resume grooves again with no restart race
                    view.scaleX = 1f; view.scaleY = 1f
                    view.translationY = 0f
                } else {
                    // main thump + softer echo half a beat later
                    val b1 = kotlin.math.exp(
                        -3.2f * (phase % 1f))
                    val b2 = 0.45f * kotlin.math.exp(
                        -3.2f * ((phase + 0.5f) % 1f))
                    val s = 1f + amp * energy * (b1 + b2 - 0.35f)
                    view.scaleX = s; view.scaleY = s
                    view.translationY = -2.2f * energy * b1 *
                        view.resources.displayMetrics.density
                }
            }
            start()
        }
        registerLoop(view, anim)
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
                view.rotation = kotlin.math.sin(phase + 1.2f) * 2.3f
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
    private val fillAlphaScale: Float = 1f,
    /** v2.0.31: liquid intensity multiplier for the refraction
     *  bevel, chromatic fringe, sheen and specular flow. 1 = the
     *  v2.0.29/30 material (popup keeps this); main-UI chrome
     *  passes 1.5-1.8 for a wetter, more refractive edge. */
    private val liquid: Float = 1f
) : Drawable() {
    /** Kept for API compatibility; shimmer is gone in v1.3.2 (no-op). */
    var shimmer: Float = -1f
    /** 0..1 slight brightening while pressed. */
    var boost: Float = 0f
        set(v) { field = v; invalidateSelf() }
    /** v2.0.26: 0..1 travelling specular flow (nav pill/capsule).
     *  -1 = off. Driven by a slow animator in MainActivity. */
    var flow: Float = -1f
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
    private var chromaShader: LinearGradient? = null
    private var innerGlowShader: LinearGradient? = null
    private var specShader: LinearGradient? = null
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
                GlassVariant.CLEAR -> Triple(28, 14, 22)
                GlassVariant.TINTED -> Triple(176, 152, 168)
                GlassVariant.LIGHT -> Triple(172, 154, 164)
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
            val sheenH = max(rect.height() * 0.45f, 4f)
            val sheenA = (when (variant) {
                GlassVariant.CLEAR -> 112
                GlassVariant.TINTED -> 150
                GlassVariant.LIGHT -> 118
            } * liquid).toInt().coerceAtMost(235)
            sheenShader = LinearGradient(
                0f, rect.top, 0f, rect.top + sheenH,
                intArrayOf(
                    Color.argb((sheenA * fillAlphaScale).toInt() +
                        (boost * 36).toInt(), 255, 255, 255),
                    Color.argb(8, 255, 255, 255),
                    Color.argb(0, 255, 255, 255)),
                floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP)
            val inset = 0.5f
            rimRect.set(rect.left + inset, rect.top + inset,
                rect.right - inset, rect.bottom - inset)
            rimShader = LinearGradient(
                0f, rimRect.top, 0f, rimRect.bottom,
                if (variant == GlassVariant.LIGHT) intArrayOf(
                    Color.argb(235, 255, 255, 255),
                    Color.argb(70, 120, 140, 185),
                    Color.argb(95, 255, 255, 255))
                else intArrayOf(
                    Color.argb(235, 255, 255, 255),
                    Color.argb(96, 255, 255, 255),
                    Color.argb(94, 255, 255, 255)),
                floatArrayOf(0f, 0.45f, 1f), Shader.TileMode.CLAMP)
            // v2.0.24 static liquid glass: chromatic refraction
            // fringe (cyan left / pink right), inner bottom glow
            // and a diagonal specular band — all cached shaders,
            // no RenderEffect / backdrop sampling (that crashed).
            val chromaA = (82 * liquid).toInt().coerceAtMost(242)
            chromaShader = LinearGradient(
                rect.left, 0f, rect.right, 0f,
                intArrayOf(
                    Color.argb(chromaA, 70, 190, 255), Color.TRANSPARENT,
                    Color.TRANSPARENT,
                    Color.argb(chromaA, 255, 130, 200)),
                floatArrayOf(0f, 0.16f, 0.84f, 1f), Shader.TileMode.CLAMP)
            innerGlowShader = LinearGradient(
                0f, rect.bottom - rect.height() * 0.38f, 0f, rect.bottom,
                intArrayOf(Color.TRANSPARENT,
                    Color.argb((38 * liquid).toInt().coerceAtMost(120),
                        150, 185, 255)),
                null, Shader.TileMode.CLAMP)
            specShader = LinearGradient(
                rect.left, rect.top, rect.right, rect.bottom,
                intArrayOf(Color.TRANSPARENT,
                    Color.argb((56 * liquid).toInt().coerceAtMost(145),
                        255, 255, 255), Color.TRANSPARENT,
                    Color.argb((24 * liquid).toInt().coerceAtMost(90),
                        255, 255, 255), Color.TRANSPARENT),
                floatArrayOf(0f, 0.28f, 0.46f, 0.72f, 1f),
                Shader.TileMode.CLAMP)
        }
        canvas.save()
        canvas.clipPath(clipPath)
        paint.style = Paint.Style.FILL
        paint.shader = fillShader
        canvas.drawRect(rect, paint)
        paint.shader = null
        if (sheenShader != null) {
            val sheenH = max(rect.height() * 0.45f, 4f)
            paint.shader = sheenShader
            canvas.drawRect(rect.left, rect.top, rect.right, rect.top + sheenH, paint)
            paint.shader = null
        }
        paint.shader = innerGlowShader
        canvas.drawRect(rect, paint)
        paint.shader = specShader
        canvas.drawRect(rect, paint)
        paint.shader = null
        canvas.restore()
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 1f
        paint.shader = rimShader
        canvas.drawRoundRect(rimRect, cachedRadius, cachedRadius, paint)
        paint.shader = chromaShader
        paint.strokeWidth = 2.2f * liquid
        canvas.drawRoundRect(rimRect, cachedRadius, cachedRadius, paint)
        paint.shader = null
        // v2.0.25 refraction bevel: concentric inset rim bands,
        // brightest at top (light side), fading inward so the
        // centre stays clean — static fake of edge lensing.
        // v2.0.31: band alphas scale with `liquid`.
        val bevelSteps = intArrayOf(104, 72, 46, 26, 13)
            .map { (it * liquid).toInt().coerceAtMost(248) }
            .toIntArray()
        for (i in bevelSteps.indices) {
            val insetPx = 1.5f + i * 2.8f
            if (rect.width() <= insetPx * 4 || rect.height() <= insetPx * 4) break
            val br = RectF(rect.left + insetPx, rect.top + insetPx,
                rect.right - insetPx, rect.bottom - insetPx)
            val rr = max(cachedRadius - insetPx, 0f)
            paint.shader = LinearGradient(0f, br.top, 0f, br.bottom,
                intArrayOf(
                    Color.argb(bevelSteps[i] + (boost * 40).toInt(), 255, 255, 255),
                    Color.argb(bevelSteps[i] / 4, 255, 255, 255),
                    Color.argb(bevelSteps[i] / 2, 200, 215, 255)),
                floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP)
            paint.strokeWidth = 2.6f * liquid
            canvas.drawRoundRect(br, rr, rr, paint)
        }
        paint.shader = null
        // dark outer hairline (iOS 27 style) for edge separation
        paint.color = Color.argb(34, 20, 30, 60)
        paint.strokeWidth = 1f
        canvas.drawRoundRect(RectF(rect.left - 0.5f, rect.top - 0.5f,
            rect.right + 0.5f, rect.bottom + 0.5f),
            cachedRadius + 0.5f, cachedRadius + 0.5f, paint)
        paint.style = Paint.Style.FILL
        // v2.0.26: slow travelling specular flow — light glides
        // across the glass even at rest (nav capsule + pill).
        if (flow >= 0f) {
            canvas.save()
            canvas.clipPath(clipPath)
            val fx = rect.left + rect.width() * (flow * 1.5f - 0.25f)
            val fw = rect.width() * 0.38f
            paint.shader = LinearGradient(
                fx - fw, rect.top, fx + fw, rect.bottom,
                intArrayOf(Color.TRANSPARENT,
                    Color.argb((84 * liquid).toInt().coerceAtMost(185),
                        255, 255, 255),
                    Color.argb((26 * liquid).toInt().coerceAtMost(100),
                        170, 215, 255),
                    Color.TRANSPARENT),
                floatArrayOf(0f, 0.45f, 0.62f, 1f), Shader.TileMode.CLAMP)
            canvas.drawRect(rect, paint)
            paint.shader = null
            canvas.restore()
        }
        // press highlight sweep travelling diagonally
        if (boost > 0.01f) {
            canvas.save()
            canvas.clipPath(clipPath)
            val cx = rect.left + rect.width() * (boost * 1.4f - 0.2f)
            val sw = rect.width() * 0.45f
            paint.shader = LinearGradient(
                cx - sw, rect.top, cx + sw, rect.bottom,
                intArrayOf(Color.TRANSPARENT,
                    Color.argb((92 * boost).toInt(), 255, 255, 255),
                    Color.TRANSPARENT),
                floatArrayOf(0f, 0.5f, 1f), Shader.TileMode.CLAMP)
            canvas.drawRect(rect, paint)
            paint.shader = null
            canvas.restore()
        }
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
                 tint: Int = Palette.ACCENT,
                 fillAlphaScale: Float = 1f,
                 liquid: Float = 1f): GlassDrawable =
        GlassDrawable(dp(context, radiusDp).toFloat(), variant, tint,
            fillAlphaScale, liquid)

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
                    // v2.3.0: anisotropic liquid squash —
                    // wider than tall, like pressing a gel
                    v.animate().scaleX(0.955f).scaleY(0.885f)
                        .setDuration(90)
                        .setInterpolator(Motion.easeOut).start()
                    (v.background as? GlassDrawable)?.let { gd ->
                        android.animation.ValueAnimator.ofFloat(
                            gd.boost, 1f).apply {
                            duration = 340
                            interpolator = Motion.easeOut
                            addUpdateListener {
                                gd.boost = it.animatedValue as Float
                            }
                            start()
                        }
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.animate().cancel()
                    v.animate().scaleX(1f).scaleY(1f).setDuration(500)
                        .setInterpolator(OvershootInterpolator(4.1f)).start()
                    (v.background as? GlassDrawable)?.let { gd ->
                        android.animation.ValueAnimator.ofFloat(
                            gd.boost, 0f).apply {
                            duration = 420
                            interpolator = Motion.easeOut
                            addUpdateListener {
                                gd.boost = it.animatedValue as Float
                            }
                            start()
                        }
                    }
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
            setColor(Color.argb(46, 30, 45, 80))
        }
        val fill = GradientDrawable(
            GradientDrawable.Orientation.LEFT_RIGHT,
            intArrayOf(Color.argb(240, 80, 120, 250),
                Color.argb(245, 46, 124, 246))).apply {
            cornerRadius = dpf(3f)
        }
        val clip = ClipDrawable(
            fill, android.view.Gravity.START, ClipDrawable.HORIZONTAL)
        val layers = LayerDrawable(arrayOf(track, clip)).apply {
            setId(0, android.R.id.background)
            setId(1, android.R.id.progress)
            setLayerHeight(0, dpf(7f).toInt())
            setLayerHeight(1, dpf(7f).toInt())
            setLayerGravity(0, android.view.Gravity.CENTER_VERTICAL)
            setLayerGravity(1, android.view.Gravity.CENTER_VERTICAL)
        }
        seek.progressDrawable = layers
        seek.thumb = GlassThumbDrawable(dpf(11f))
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
        paint.shader = android.graphics.RadialGradient(
            cx - radius * 0.35f, cy - radius * 0.4f, radius * 1.5f,
            intArrayOf(Color.WHITE, Color.argb(235, 230, 228, 255),
                Color.argb(210, 190, 185, 230)),
            floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP)
        canvas.drawCircle(cx, cy, radius * scale, paint)
        paint.shader = null
        paint.clearShadowLayer()
        // specular dot + rim
        paint.color = Color.argb(200, 255, 255, 255)
        canvas.drawCircle(cx - radius * 0.34f, cy - radius * 0.38f,
            radius * 0.22f * scale, paint)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 1f
        paint.color = Color.argb(120, 255, 255, 255)
        canvas.drawCircle(cx, cy, radius * scale - 0.5f, paint)
        paint.style = Paint.Style.FILL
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
    /** v2.3.0: 0..1 travelling specular highlight along the
     *  top rim; -1 = off. One-shot sweep on popup entrance. */
    var flow: Float = -1f
        set(v) { field = v; invalidate() }
    fun sweep(delayMs: Long = 0, durationMs: Long = 1500) {
        val anim = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
            duration = durationMs; startDelay = delayMs
            interpolator = Motion.easeOut
            addUpdateListener { flow = it.animatedValue as Float }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(a: android.animation.Animator) { flow = -1f }
                override fun onAnimationCancel(a: android.animation.Animator) { flow = -1f }
            })
            start()
        }
        Motion.registerLoop(this, anim)
    }
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rim = RectF()
    private var rimShader: LinearGradient? = null
    private var chromaShader: LinearGradient? = null
    private var innerGlowShader: LinearGradient? = null
    private var specShader: LinearGradient? = null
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
                    Color.argb(150, 255, 255, 255),
                    Color.argb(34, 255, 255, 255),
                    Color.argb(22, 255, 255, 255)),
                floatArrayOf(0f, 0.5f, 1f), Shader.TileMode.CLAMP)
            // v2.3.0 chromatic fringe: cyan left / pink right
            chromaShader = LinearGradient(
                rim.left, 0f, rim.right, 0f,
                intArrayOf(
                    Color.argb(72, 80, 200, 255), Color.TRANSPARENT,
                    Color.TRANSPARENT,
                    Color.argb(72, 255, 140, 205)),
                floatArrayOf(0f, 0.18f, 0.82f, 1f), Shader.TileMode.CLAMP)
        }
        val r = radiusDp * resources.displayMetrics.density
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 1.2f
        paint.shader = rimShader
        canvas.drawRoundRect(rim, r, r, paint)
        paint.shader = chromaShader
        paint.strokeWidth = 2f
        canvas.drawRoundRect(rim, r, r, paint)
        paint.shader = null
        // v2.3.0 flowing specular: bright segment glides
        // along the top rim, fading in/out at the ends
        if (flow in 0f..1f) {
            val cx = width * (0.08f + 0.84f * flow)
            val seg = width * 0.22f
            val a = (kotlin.math.sin(flow * Math.PI) * 220).toInt()
                .coerceIn(0, 255)
            paint.strokeWidth = 2.4f
            paint.shader = LinearGradient(
                cx - seg, 0f, cx + seg, 0f,
                intArrayOf(Color.TRANSPARENT,
                    Color.argb(a, 255, 255, 255),
                    Color.argb(a / 2, 190, 225, 255),
                    Color.TRANSPARENT),
                floatArrayOf(0f, 0.5f, 0.68f, 1f), Shader.TileMode.CLAMP)
            canvas.drawLine(
                max(r, cx - seg), 1.2f,
                min(width - r, cx + seg), 1.2f, paint)
            paint.shader = null
        }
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


/**
 * v2.0.21 dashboard backdrop: deep gradient with static soft
 * violet/pink/blue glows that show through the translucent
 * glass cards. Static (no drift animation, no sampling) —
 * the v2.0.22 drifting-orb + RenderEffect sampler version
 * crashed on launch on the user's Honor phone and was
 * rolled back in v2.0.24.
 */
class DashBackdropView(context: Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var bgShader: LinearGradient? = null
    private var glows: List<Pair<FloatArray, android.graphics.RadialGradient>> =
        emptyList()
    private var cachedW = -1
    private var cachedH = -1
    /** v2.0.31: slow drift phase (radians), driven by a 28s
     *  animator in MainActivity. Glow centres orbit a few % of
     *  the screen so the colour behind the glass slowly moves —
     *  the glass has something living to refract. Cheap: cached
     *  radial shaders, one canvas translate per glow. */
    var phase: Float = 0f

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width <= 0 || height <= 0) return
        if (width != cachedW || height != cachedH) {
            cachedW = width; cachedH = height
            val w = width.toFloat(); val h = height.toFloat()
            bgShader = LinearGradient(0f, 0f, 0f, h,
                intArrayOf(
                    Color.parseColor("#F6F8FB"),
                    Color.parseColor("#EDF0F6"),
                    Color.parseColor("#F1F4F9")),
                floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP)
            fun glow(cx: Float, cy: Float, r: Float,
                     color: Int, alpha: Int):
                Pair<FloatArray, android.graphics.RadialGradient> =
                floatArrayOf(cx, cy, r) to android.graphics.RadialGradient(
                    cx, cy, r,
                    intArrayOf(
                        Color.argb(alpha, Color.red(color),
                            Color.green(color), Color.blue(color)),
                        Color.argb(0, Color.red(color),
                            Color.green(color), Color.blue(color))),
                    null, Shader.TileMode.CLAMP)
            // v2.0.31: glows ~2.2x stronger and more saturated
            // so colour genuinely shows through the more
            // transparent cards / shared blurred backdrop.
            glows = listOf(
                glow(w * 0.12f, h * 0.04f, w * 0.75f,
                    Color.parseColor("#6E8CFF"), 118),
                glow(w * 0.95f, h * 0.28f, w * 0.65f,
                    Color.parseColor("#FF8FB8"), 100),
                glow(w * 0.20f, h * 0.85f, w * 0.70f,
                    Color.parseColor("#6FA8FF"), 112),
                glow(w * 0.88f, h * 0.68f, w * 0.55f,
                    Color.parseColor("#5FD8C4"), 82),
                glow(w * 0.55f, h * 0.48f, w * 0.50f,
                    Color.parseColor("#A78BFA"), 86),
                glow(w * 0.05f, h * 0.55f, w * 0.45f,
                    Color.parseColor("#FFBE82"), 68))
        }
        val w = width.toFloat(); val h = height.toFloat()
        paint.style = Paint.Style.FILL
        paint.shader = bgShader
        canvas.drawRect(0f, 0f, w, h, paint)
        glows.forEachIndexed { i, (geo, shader) ->
            paint.shader = shader
            // v2.0.31 drift: each glow orbits slowly on its own
            // phase offset (shader moves with the canvas, so the
            // gradient centre tracks the circle exactly)
            val dx = kotlin.math.sin(phase + i * 1.7f) * w * 0.035f
            val dy = kotlin.math.cos(phase * 0.8f + i * 2.3f) *
                h * 0.028f
            canvas.save()
            canvas.translate(dx, dy)
            canvas.drawCircle(geo[0], geo[1], geo[2], paint)
            canvas.restore()
        }
        paint.shader = null
    }
}

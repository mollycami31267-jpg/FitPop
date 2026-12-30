package com.dayue.earbudpopup

import android.animation.ValueAnimator
import android.content.BroadcastReceiver
import android.content.ComponentCallbacks
import android.content.res.Configuration
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.Outline
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.AnimatedImageDrawable
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.media.AudioManager
import android.os.VibrationEffect
import android.os.Vibrator
import android.provider.Settings
import android.util.TypedValue
import android.view.KeyEvent
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewOutlineProvider
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import java.io.File
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min


/**
 * v2.0.11 Dynamic Island anchor: where the capsule lives.
 * Default = centred on the display cutout (punch-hole camera),
 * capsule vertically centred on the hole like iPhone's island;
 * no cutout = top-centre below the status bar (v2.0.10 spot).
 * User offsets (dp, from settings sliders / drag positioning)
 * shift from that auto anchor. Cutout geometry comes from, in
 * order: live WindowManager metrics insets (API 30+, works from
 * the service), the cache MainActivity records from its own
 * window insets, else top-centre.
 */
object IslandAnchor {
    data class Anchor(
        val cx: Int, val top: Int,
        val baseCx: Int, val baseTop: Int,
        val cutout: Boolean
    )

    fun statusBarH(context: Context): Int {
        val density = context.resources.displayMetrics.density
        return try {
            val id = context.resources.getIdentifier(
                "status_bar_height", "dimen", "android")
            if (id > 0) context.resources.getDimensionPixelSize(id)
            else (24 * density).toInt()
        } catch (t: Throwable) { (24 * density).toInt() }
    }

    /** Record cutout centre from a full-screen window's insets. */
    fun record(context: Context, insets: WindowInsets?) {
        if (Build.VERSION.SDK_INT < 28 || insets == null) return
        val dm = context.resources.displayMetrics
        val cut = try { insets.displayCutout } catch (t: Throwable) { null }
        val rect = cut?.boundingRects
            ?.filter { it.width() > 0 && it.height() > 0 &&
                it.top < dm.heightPixels / 4 &&
                it.width() < dm.widthPixels / 2 }
            ?.minByOrNull { it.top }
        if (rect == null) {
            // Insets arrived but no top cutout: remember that, so we
            // stop expecting one (still re-checked every record()).
            if (Prefs.islandCutoutCx(context) >= 0 ||
                !Prefs.islandCutoutChecked(context) ||
                Prefs.islandCutoutScreenW(context) != dm.widthPixels)
                Prefs.setIslandCutout(context, -1, -1, dm.widthPixels)
            return
        }
        if (Prefs.islandCutoutCx(context) != rect.centerX() ||
            Prefs.islandCutoutCy(context) != rect.centerY() ||
            Prefs.islandCutoutScreenW(context) != dm.widthPixels)
            Prefs.setIslandCutout(context, rect.centerX(),
                rect.centerY(), dm.widthPixels)
    }

    /** Live cutout via WindowManager metrics (API 30+); caches hit. */
    private fun liveCutout(context: Context): Pair<Int, Int>? {
        if (Build.VERSION.SDK_INT < 30) return null
        return try {
            val wm = context.getSystemService(Context.WINDOW_SERVICE)
                as WindowManager
            val insets = wm.currentWindowMetrics.windowInsets
            val dm = context.resources.displayMetrics
            val rect = insets.displayCutout?.boundingRects
                ?.filter { it.width() > 0 && it.height() > 0 &&
                    it.top < dm.heightPixels / 4 &&
                    it.width() < dm.widthPixels / 2 }
                ?.minByOrNull { it.top } ?: return null
            Prefs.setIslandCutout(context, rect.centerX(),
                rect.centerY(), dm.widthPixels)
            rect.centerX() to rect.centerY()
        } catch (t: Throwable) { null }
    }

    fun resolve(context: Context, capsuleH: Int): Anchor {
        val dm = context.resources.displayMetrics
        val density = dm.density
        fun dp(v: Int) = (v * density).toInt()
        val live = liveCutout(context)
        val cachedCx = Prefs.islandCutoutCx(context)
        val cachedCy = Prefs.islandCutoutCy(context)
        val cacheValid = cachedCx in 0..dm.widthPixels &&
            Prefs.islandCutoutScreenW(context) == dm.widthPixels
        val cutCx = live?.first ?: if (cacheValid) cachedCx else -1
        val cutCy = live?.second ?: if (cacheValid) cachedCy else -1
        val hasCutout = cutCx >= 0
        val baseCx = if (hasCutout) cutCx else dm.widthPixels / 2
        val baseTop = if (hasCutout)
            (cutCy - capsuleH / 2).coerceAtLeast(dp(2))
        else statusBarH(context) + dp(4)
        val cx = (baseCx + dp(Prefs.islandOffsetX(context)))
            .coerceIn(dp(36), max(dp(36), dm.widthPixels - dp(36)))
        val top = (baseTop + dp(Prefs.islandOffsetY(context)))
            .coerceIn(dp(2), max(dp(2), dm.heightPixels - dp(96)))
        return Anchor(cx, top, baseCx, baseTop, hasCutout)
    }
}

/**
 * Bottom overlay card shown when earbuds connect.
 * Card width is fixed (independent of background image); height is
 * measured from content (v1.7.1). Background fills the card exactly
 * and is center-cropped to it — the card never resizes to fit the image.
 */
object Popup {
    private var view: View? = null
    private var ring: BatteryRingView? = null
    private var batteryIcon: BatteryIconView? = null
    private var batteryLabel: TextView? = null
    private var airRings: List<BatteryRingView>? = null
    private var airLabels: List<TextView>? = null
    private var animatedBg: AnimatedImageDrawable? = null
    @Volatile var showing: Boolean = false
        private set
    private val handler = Handler(Looper.getMainLooper())
    // v2.1.8: popup latency — when already on the main thread
    // (broadcast receiver / test button), run immediately instead
    // of queueing behind whatever the main looper is doing.
    private inline fun postNow(crossinline block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block()
        else handler.post { block() }
    }
    private var dismissRunnable: Runnable? = null
    @Volatile var currentAddress: String? = null
        private set
    private var appCtx: Context? = null
    private var npWatcher: NowPlaying.Watcher? = null
    private var headerBatterySlot: LinearLayout? = null
    private var npTicker: Runnable? = null
    private var volReceiver: BroadcastReceiver? = null
    private var exitingView: View? = null
    // v2.0.4 animation state
    private var batteryCountAnim: ValueAnimator? = null
    private var shownBattery: Float = -1f
    private var exitSink = false
    // v2.0.16: bottom card and top island capsule COEXIST as two
    // independent windows (Dayue's call after three morph engines
    // all janked). No morph/snapshot/clip: card = classic v2.0.9
    // bottom popup, capsule = resident top pill with its own
    // pop/widen/shrink scale+alpha only.
    private var capsuleView: View? = null
    private var capsulePill: View? = null
    private var capsuleWm: WindowManager? = null
    private var capsuleParams: WindowManager.LayoutParams? = null
    private var capsuleBatteryLabel: TextView? = null
    private var capsuleEq: EqualizerView? = null
    private var capsuleTitle: TextView? = null
    private var capsuleCover: ImageView? = null
    private var capsulePlaying = false
    // v2.3.0 priority fix: disconnect capsule is brief (2.2s)
    // and blocks live only for that flash; connect/paused
    // capsules yield to live. capsuleShownAtMs lets live tell
    // "live arrived after connect" (take over now) from
    // "connect arrived over live" (connect shows briefly,
    // then live returns).
    private var capsuleDisconnect = false
    private var capsuleShownAtMs = 0L
    private var capsuleVisualW = 0
    private var capsuleWidthAnim: ValueAnimator? = null
    private var capsuleHideRunnable: Runnable? = null
    private var capsuleWatcher: NowPlaying.Watcher? = null
    private var capsuleTicker: Runnable? = null
    private var capsuleGen = 0
    // v2.0.17 capsule animation state
    private var capsuleIcon: View? = null
    private var capsuleDot: View? = null
    private var capsuleBg: GradientDrawable? = null
    private var capsuleBatteryValue = -1
    // v2.0.18 scheme C playing layout + neon ring + auto-show
    private var capsuleSubLabel: TextView? = null
    private var capsulePlayBattLabel: TextView? = null
    private var capsulePlayBattIcon: BatteryIconView? = null
    private var capsuleNeon: NeonBorderView? = null
    private var capsuleVisualH = 0
    private var capsuleArgsType: DeviceType? = null
    private var capsuleArgsBattery = -1
    private var capsuleArgsAirPods: AirPodsData? = null
    private var connectedForIsland = false
    private var playbackWatcher: NowPlaying.Watcher? = null
    private var playbackTicker: Runnable? = null
    private var wasPlayingGlobal = false
    private var capsuleCountAnim: ValueAnimator? = null
    private var capsuleGlowAnim: ValueAnimator? = null
    private var viewWm: WindowManager? = null
    // last connect args, so tapping the capsule can re-show the
    // bottom card (tap toggles card visibility)
    private var lastShow: (() -> Unit)? = null
    private var islandGen = 0
    // v2.0.21: landscape hides the island capsule entirely
    // (resident / playing / disconnect / position preview).
    // The bottom card is untouched. Rotating back to portrait
    // restores the capsule if earbuds are still connected and
    // it was showing before the rotation, or music is playing.
    @Volatile private var islandLandscape = false
    private var islandRestoreOnPortrait = false
    private var orientationWatcherOn = false

    /**
     * v2.1.8 prewarm: decode the likely background into cache and
     * touch prefs/now-playing permission paths while idle, so the
     * connect->popup path does no first-time work. Best-effort.
     */
    fun prewarm(context: Context) {
        try {
            val ctx = context.applicationContext
            val w = cardWidth(ctx)
            val h = (w * 1.05f).toInt().coerceAtLeast(1)
            val file = BgLoader.pickFile(ctx, Prefs.lastDeviceAddress(ctx))
            if (file != null && BgLoader.cached(ctx, file, w, h) == null)
                BgLoader.loadAsync(ctx, file, w, h) { }
            Prefs.liquidGlass(ctx); Prefs.dynamicIsland(ctx)
            Prefs.nowPlaying(ctx); Prefs.theme(ctx)
            NowPlaying.hasPermission(ctx)
            ensureOrientationWatcher(ctx)
            LiveActivity.ensure(ctx)
        } catch (t: Throwable) { /* prewarm is best-effort */ }
    }

    fun canShow(context: Context): Boolean =
        try { Settings.canDrawOverlays(context) }
        catch (t: Throwable) { false }

    /**
     * v2.0.21: landscape = Configuration orientation first,
     * window/display size as fallback when orientation is
     * undefined. Never throws.
     */
    private fun isLandscape(context: Context,
                            config: Configuration? = null): Boolean {
        return try {
            val o = (config ?: context.resources.configuration).orientation
            when (o) {
                Configuration.ORIENTATION_LANDSCAPE -> true
                Configuration.ORIENTATION_PORTRAIT -> false
                else -> {
                    val dm = context.resources.displayMetrics
                    dm.widthPixels > dm.heightPixels
                }
            }
        } catch (t: Throwable) { false }
    }

    /** Register once on the application; config changes then
     *  arrive even while only the foreground service is alive. */
    private fun ensureOrientationWatcher(context: Context) {
        if (orientationWatcherOn) return
        try {
            val ctx = context.applicationContext
            appCtx = ctx
            ctx.registerComponentCallbacks(object : ComponentCallbacks {
                override fun onConfigurationChanged(newConfig: Configuration) {
                    onOrientationChanged(ctx, newConfig)
                }
                @Deprecated("deprecated in Java")
                override fun onLowMemory() {}
            })
            orientationWatcherOn = true
            islandLandscape = isLandscape(ctx)
        } catch (t: Throwable) {
            noteIslandError(context, "orientation-watch", t)
        }
    }

    /** Service / activity config callback entry point. */
    fun onOrientationChanged(context: Context,
                             config: Configuration? = null) {
        val ctx = context.applicationContext
        handler.post {
            try { applyOrientation(ctx, isLandscape(ctx, config)) }
            catch (t: Throwable) {
                noteIslandError(ctx, "orientation", t)
            }
        }
    }

    private fun applyOrientation(ctx: Context, landscape: Boolean) {
        if (landscape) {
            val wasLandscape = islandLandscape
            islandLandscape = true
            if (!wasLandscape && capsuleView != null &&
                connectedForIsland && Prefs.dynamicIsland(ctx))
                islandRestoreOnPortrait = true
            // fade/shrink away; preview likewise. Bottom card
            // is deliberately not touched.
            if (capsuleView != null) closeCapsule(ctx,
                notifyLive = false)
            if (previewView != null) closeIslandPreview(ctx)
            return
        }
        val wasLandscape = islandLandscape
        islandLandscape = false
        if (!wasLandscape) return
        val restore = islandRestoreOnPortrait
        islandRestoreOnPortrait = false
        if (!connectedForIsland || !Prefs.dynamicIsland(ctx) ||
            capsuleView != null) return
        val playing = wasPlayingGlobal || try {
            Prefs.nowPlaying(ctx) && NowPlaying.hasPermission(ctx) &&
                NowPlaying.info(
                    NowPlaying.activeController(ctx))?.playing == true
        } catch (t: Throwable) { false }
        // Playing: always come back (playing layout + neon via
        // showCapsule's own now-playing sync). Not playing:
        // only if the capsule was actually showing when the
        // phone rotated; a capsule that had already shrunk
        // away / been swiped up stays hidden, per old rhythm.
        if (!playing && !restore) return
        val t = capsuleArgsType ?: return
        showCapsule(ctx, t, capsuleArgsBattery, capsuleArgsAirPods)
    }

    /** v2.3.0 live priority: only playing (highest) and the
     *  brief disconnect flash block live activities. The
     *  connect / paused capsule yields instead of queueing
     *  live behind a manual swipe. */
    internal fun capsuleBlocksLive(): Boolean =
        capsuleView != null && (capsulePlaying || capsuleDisconnect)
    internal fun capsuleTransientPresent(): Boolean =
        capsuleView != null && !capsulePlaying && !capsuleDisconnect
    internal fun capsuleShownAtMs(): Long = capsuleShownAtMs
    internal fun yieldCapsuleToLive(context: Context): Boolean {
        if (!capsuleTransientPresent()) return false
        closeCapsule(context, notifyLive = false)
        return true
    }
    internal fun isLandscapeNow(context: Context): Boolean =
        isLandscape(context)

    /** v2.0.13: record island failures for settings diagnosis. */
    internal fun noteIslandError(context: Context, where: String,
                                 t: Throwable) {
        try {
            Prefs.setLastIslandError(context,
                "$where: ${t.javaClass.simpleName}: ${t.message}")
        } catch (e: Throwable) { /* best effort */ }
    }

    /** Accessibility service unbound/destroyed: drop the capsule
     *  (it may live on that layer); the bottom card is a normal
     *  overlay and stays. */
    fun onAccessibilityServiceGone() {
        handler.post {
            try {
                val ctx = appCtx ?: return@post
                closeCapsule(ctx, immediate = true,
                    notifyLive = false)
                closeIslandPreview(ctx)
            } catch (t: Throwable) { /* never crash the service */ }
        }
    }

    /**
     * v2.0.13: add an island window, falling back from the
     * accessibility layer to the normal overlay layer on ANY
     * failure (BadToken/SecurityException on some ROMs when the
     * service was just enabled/disabled). Returns the manager that
     * actually added the view, or null. Never throws.
     */
    internal fun addIslandWindow(
        context: Context, view: View,
        params: WindowManager.LayoutParams,
        preferredWm: WindowManager
    ): WindowManager? {
        try {
            preferredWm.addView(view, params)
            return preferredWm
        } catch (t: Throwable) {
            noteIslandError(context, "addView", t)
            // view may be half-attached after a failed add on some
            // ROMs; detach before retrying with the fallback layer
            try { preferredWm.removeViewImmediate(view) }
            catch (e: Throwable) { /* not attached */ }
        }
        if (!canShow(context)) return null
        return try {
            params.type =
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            val wm = context.applicationContext
                .getSystemService(Context.WINDOW_SERVICE) as WindowManager
            wm.addView(view, params)
            wm
        } catch (t: Throwable) {
            noteIslandError(context, "addView-fallback", t)
            try {
                (context.applicationContext
                    .getSystemService(Context.WINDOW_SERVICE)
                    as WindowManager).removeViewImmediate(view)
            } catch (e: Throwable) { /* not attached */ }
            null
        }
    }

    /**
     * Card width in px (user scale 0.85/1.0/1.1).
     * v1.7.1: height is NOT a fixed ratio anymore — the old 1:0.86
     * card was shorter than its own content stack, so the Welcome
     * pill got clipped at the bottom edge. Height is measured from
     * the actual content in show(), so every row (and the pill with
     * its bottom padding) always fits, in every state.
     */
    fun cardWidth(context: Context): Int {
        val dm = context.resources.displayMetrics
        val density = dm.density
        val baseW = dm.widthPixels - (32 * density).toInt()
        return (baseW * Prefs.sizeScale(context)).toInt()
            .coerceAtMost(dm.widthPixels - (16 * density).toInt())
    }

    private fun scheduleDismiss(context: Context) {
        dismissRunnable?.let { handler.removeCallbacks(it) }
        val sec = Prefs.dismissSec(context)
        if (sec <= 0) { dismissRunnable = null; return }
        dismissRunnable = Runnable { view?.let { animateOut(context, it) } }
        handler.postDelayed(dismissRunnable!!, sec * 1000L)
    }

    private fun vibrate(context: Context) {
        if (!Prefs.vibrate(context)) return
        try {
            val v = context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator ?: return
            if (Build.VERSION.SDK_INT >= 26) {
                v.vibrate(VibrationEffect.createOneShot(60, VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                @Suppress("DEPRECATION") v.vibrate(60)
            }
        } catch (t: Throwable) { /* vibration is best-effort */ }
    }

    private fun isLow(context: Context, battery: Int): Boolean {
        val th = Prefs.lowBattThreshold(context)
        return th > 0 && battery in 0..100 && battery <= th
    }

    fun show(context: Context, deviceName: String, battery: Int, address: String? = null, airPods: AirPodsData? = null, test: Boolean = false, profile: DeviceProfile? = null, refreshCapsule: Boolean = true) {
        // island can draw via the accessibility layer even when
        // the normal overlay permission is missing
        if (!canShow(context)) {
            // no overlay permission: island capsule can still draw
            // via the accessibility layer; bottom card cannot
            if (Prefs.dynamicIsland(context) &&
                IslandAccessibilityService.isActive()) {
                lastShow = { show(context, deviceName, battery,
                    address, airPods, test, profile,
                    refreshCapsule = false) }
                val prof = profile ?: Universal.profile(deviceName, address)
                ensureOrientationWatcher(context)
                handler.post {
                    rememberCapsuleArgs(prof.type, battery, airPods)
                    startPlaybackAutoShow(context.applicationContext)
                    showCapsule(context.applicationContext,
                        prof.type, battery, airPods)
                }
            }
            return
        }
        postNow {
          try {
            islandGen++
            closeIslandPreview(context, immediate = true)
            dismissNow(context)
            lastShow = { show(context, deviceName, battery, address,
                airPods, test, profile, refreshCapsule = false) }
            currentAddress = address
            // v2.0 capability profile: explicit > stored per-device >
            // detected from the (raw or display) name. Test popup uses
            // the last real device so its controls match reality.
            val prof: DeviceProfile = profile
                ?: Universal.loadProfile(context, address?.takeIf { it.contains(':') })
                ?: if (test) Universal.lastProfile(context)
                    ?: Universal.profile(deviceName, address)
                   else Universal.profile(
                       Prefs.lastDeviceRawName(context)
                           ?.takeIf { address != null && address == Prefs.lastDeviceAddress(context) }
                           ?: deviceName, address)
            val ctx = context.applicationContext
            appCtx = ctx
            val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val density = ctx.resources.displayMetrics.density
            fun dp(v: Int) = (v * density).toInt()
            val cardW = cardWidth(ctx)
            var cardH = 0 // measured from content below, before adding window
            val glass = Prefs.liquidGlass(ctx)
            // v2.0.16: card is ALWAYS the classic bottom popup
            // (full v2.0.9 choreography); the island capsule is a
            // separate resident window shown alongside below.
            val islandOn = Prefs.dynamicIsland(ctx)
            ensureOrientationWatcher(ctx)
            fun glassPanel(radiusDp: Int, child: View, padH: Int, padV: Int,
                           wrapChild: Boolean = false): GlassPanel {
                val panel = GlassPanel(ctx, radiusDp)
                panel.setPadding(dp(padH), dp(padV), dp(padH), dp(padV))
                panel.addView(child, FrameLayout.LayoutParams(
                    if (wrapChild) FrameLayout.LayoutParams.WRAP_CONTENT
                    else FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT))
                return panel
            }

            fun shadowText(tv: TextView): TextView = tv.apply {
                setShadowLayer(dp(6).toFloat(), 0f, dp(1).toFloat(), Color.argb(105, 0, 0, 0))
            }
            // iOS-like semibold
            val semibold = Typeface.create("sans-serif-medium", Typeface.NORMAL)

            // ---- content column (fills the fixed card) ----
            val content = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                if (glass) setPadding(dp(12), dp(10), dp(12), dp(10))
                else setPadding(dp(14), dp(10), dp(14), dp(10))
            }

            // device name + status.
            // Glass (v1.3.2): clean centered text, no pill — name in
            // semibold, small green dot + 已连接 under it, iOS style.
            // Classic: name + bluetooth/check row as before.
            var check: CheckView? = null
            var illustrationView: View? = null
            var illustrationInner: View? = null
            var grooveStarted = false
            var statusDot: View? = null
            val topCol = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_VERTICAL
            }
            topCol.addView(shadowText(TextView(ctx).apply {
                text = deviceName
                textSize = if (glass) 17f else 20f
                setTextColor(Color.WHITE)
                typeface = if (glass) semibold else Typeface.DEFAULT_BOLD
                if (glass) letterSpacing = 0.01f
                gravity = Gravity.START
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                // shrink long names to fit instead of "漫步者 Fit900NB (示…"
                setAutoSizeTextTypeUniformWithConfiguration(
                    12, if (glass) 17 else 20, 1, TypedValue.COMPLEX_UNIT_SP)
            }), LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT))
            val statusRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            if (glass) {
                statusDot = View(ctx).apply {
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(Palette.GREEN)
                    }
                }
                statusRow.addView(statusDot, LinearLayout.LayoutParams(dp(7), dp(7)))
                statusRow.addView(shadowText(TextView(ctx).apply {
                    text = "已连接"
                    textSize = 12f
                    setTextColor(Color.argb(238, 255, 255, 255))
                    typeface = semibold
                    letterSpacing = 0.04f
                }), LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(6) })
            } else {
                statusRow.addView(BluetoothView(ctx),
                    LinearLayout.LayoutParams(dp(20), dp(20)))
                check = CheckView(ctx)
                statusRow.addView(check, LinearLayout.LayoutParams(dp(18), dp(18)).apply {
                    leftMargin = dp(6)
                })
                statusRow.addView(shadowText(TextView(ctx).apply {
                    text = " 已连接"
                    textSize = 14f
                    setTextColor(Color.WHITE)
                    typeface = Typeface.DEFAULT_BOLD
                }))
            }
            topCol.addView(statusRow, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(1) })
            // v1.6 slim header: small headphone thumb + name/status
            // side by side instead of a big centered illustration.
            val headerRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            if (Prefs.showIllustration(ctx)) {
                // v2.0.9: inner wrapper carries the beat groove while
                // the outer view floats/breathes — transforms compose
                val inner = DeviceIllustrationView(ctx, prof.type)
                illustrationInner = inner
                val wrap = FrameLayout(ctx)
                wrap.addView(inner, FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT))
                illustrationView = wrap
                headerRow.addView(wrap,
                    LinearLayout.LayoutParams(dp(40), dp(40)).apply {
                        rightMargin = dp(10) })
            }
            headerRow.addView(topCol, LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            // battery sits in the header now (v1.6 slim); AirPods rings
            // are added later with the control bar instead.
            headerBatterySlot = headerRow
            content.addView(headerRow, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT))
            // small fixed gap: a sliver of GIF art between header and
            // the control panel (v1.7.1 de-bloat; no flexible spacer,
            // so measured height == content height exactly)
            content.addView(View(ctx), LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(8)))

            // battery block / AirPods rings. In glass mode this goes
            // INSIDE the single bottom control bar (below); in classic
            // mode it is its own row as before.
            val batteryBlock: View = if (airPods != null) {
                val row = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER
                }
                val rings = mutableListOf<BatteryRingView>()
                val labels = mutableListOf<TextView>()
                val parts = listOf(
                    Triple("左耳", airPods.left, airPods.leftCharging),
                    Triple("右耳", airPods.right, airPods.rightCharging),
                    Triple("盒", airPods.case, airPods.caseCharging)
                )
                val ringDp = if (glass) 40 else 46
                for ((label, level, charging) in parts) {
                    val col = LinearLayout(ctx).apply {
                        orientation = LinearLayout.VERTICAL
                        gravity = Gravity.CENTER_HORIZONTAL
                        setPadding(dp(10), 0, dp(10), 0)
                    }
                    val r = BatteryRingView(ctx).apply {
                        this.level = level
                        displayLevel = if (level in 0..100) 0f else level.toFloat()
                    }
                    rings.add(r)
                    col.addView(r, LinearLayout.LayoutParams(dp(ringDp), dp(ringDp)))
                    val lab = shadowText(TextView(ctx).apply {
                        text = label + if (charging) " ⚡" else ""
                        textSize = 12f
                        setTextColor(Color.argb(225, 255, 255, 255))
                        gravity = Gravity.CENTER
                    })
                    labels.add(lab)
                    col.addView(lab)
                    row.addView(col)
                }
                airRings = rings
                airLabels = labels
                batteryLabel = shadowText(TextView(ctx).apply {
                    text = airPodsText(airPods)
                    textSize = 13f
                    setTextColor(Color.argb(220, 255, 255, 255))
                    gravity = Gravity.CENTER
                })
                LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER_HORIZONTAL
                    addView(row)
                    addView(batteryLabel, LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(2) })
                }
            } else {
                val battRow = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER
                }
                batteryIcon = BatteryIconView(ctx).apply {
                    level = battery
                    displayLevel = if (battery in 0..100) 0f else battery.toFloat()
                    lowThreshold = Prefs.lowBattThreshold(ctx)
                }
                battRow.addView(batteryIcon, LinearLayout.LayoutParams(
                    dp(if (glass) 30 else 34), dp(if (glass) 15 else 17)))
                batteryLabel = shadowText(TextView(ctx).apply {
                    // v2.0.4: counts up from 0 during entrance
                    text = if (battery in 0..100) "0%"
                        else batteryText(battery)
                    textSize = if (glass) 15f else 17f
                    setTextColor(if (isLow(ctx, battery)) Color.parseColor("#FF6B60") else Color.WHITE)
                    typeface = if (glass) semibold else Typeface.DEFAULT_BOLD
                })
                battRow.addView(batteryLabel, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(8) })
                battRow
            }
            if (airPods == null) {
                headerBatterySlot?.addView(batteryBlock, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    leftMargin = dp(8) })
            } else if (!glass) {
                content.addView(batteryBlock, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    gravity = Gravity.CENTER_HORIZONTAL; topMargin = dp(2) })
            }


            // ---- now playing (v1.4): cover + title/artist + progress ----
            // Row ONLY when a media session actually has a song (playing
            // or paused with metadata). Test popup with nothing playing
            // gets one slim hint line instead of the old fat placeholder
            // card (v1.7.1 de-bloat).
            val npEnabled = Prefs.nowPlaying(ctx)
            val npPerm = NowPlaying.hasPermission(ctx)
            var npController: android.media.session.MediaController? =
                if (npEnabled && npPerm) NowPlaying.activeController(ctx) else null
            var npInfo: NowPlaying.Info? = NowPlaying.info(npController)
            var npPlaying = npInfo?.playing == true
            val npArt = ImageView(ctx).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                clipToOutline = true
                outlineProvider = object : ViewOutlineProvider() {
                    override fun getOutline(v: View, o: Outline) {
                        o.setRoundRect(0, 0, v.width, v.height, dp(9).toFloat())
                    }
                }
            }
            val npTitle = shadowText(TextView(ctx).apply {
                textSize = 13f
                setTextColor(Color.WHITE)
                typeface = semibold
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.MARQUEE
                marqueeRepeatLimit = -1
                isSelected = true
            })
            val npArtist = shadowText(TextView(ctx).apply {
                textSize = 11f
                setTextColor(Color.argb(205, 255, 255, 255))
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            })
            val npProgress = ProgressLineView(ctx)
            // v2.0.4: dancing equalizer beside the progress line
            val npEqualizer = EqualizerView(ctx)
            var npArtWrapRef: View? = null
            val npTime = shadowText(TextView(ctx).apply {
                textSize = 10f
                setTextColor(Color.argb(190, 255, 255, 255))
            })
            var lastArt: android.graphics.Bitmap? = null
            var lastSongKey: String? = null
            fun updateNp(info: NowPlaying.Info?) {
                if (info == null) return // keep last song frozen; no placeholder row
                npInfo = info
                npPlaying = info.playing
                npEqualizer.setPlaying(info.playing)
                // v2.0.9: headphone grooves to the beat while playing
                if (info.playing && !grooveStarted) {
                    grooveStarted = true
                    illustrationInner?.let { Motion.grooveLoop(it) { npPlaying } }
                }
                // v2.0.4: track change = cover crossfade+scale,
                // title slides in from the right
                val songKey = info.title + "|" + info.artist
                val songChanged = lastSongKey != null &&
                    lastSongKey != songKey
                lastSongKey = songKey
                // v2.0.3: this runs every second; only touch views
                // whose content actually changed (setImageBitmap /
                // setText force redraw + layout work each tick).
                if (info.art !== lastArt) {
                    lastArt = info.art
                    if (songChanged) {
                        // v2.0.9: cover flips in like a card
                        npArt.animate().cancel()
                        npArt.cameraDistance = 9000f
                        npArt.alpha = 0.2f
                        npArt.rotationY = -72f
                        npArt.scaleX = 0.92f; npArt.scaleY = 0.92f
                        npArt.setImageBitmap(info.art)
                        npArt.animate().alpha(1f).rotationY(0f)
                            .scaleX(1f).scaleY(1f)
                            .setDuration(560)
                            .setInterpolator(Motion.springSoft).start()
                    } else npArt.setImageBitmap(info.art)
                }
                if (npTitle.text?.toString() != info.title) {
                    npTitle.text = info.title
                    if (songChanged) {
                        npTitle.animate().cancel()
                        npTitle.alpha = 0f
                        npTitle.translationX = dp(30).toFloat()
                        npTitle.animate().alpha(1f).translationX(0f)
                            .setDuration(420).setInterpolator(Motion.easeOut).start()
                        npArtist.animate().cancel()
                        npArtist.alpha = 0f
                        npArtist.translationX = dp(20).toFloat()
                        npArtist.animate().alpha(1f).translationX(0f)
                            .setStartDelay(60).setDuration(420)
                            .setInterpolator(Motion.easeOut).start()
                    }
                }
                val artist = info.artist.ifBlank { "未知歌手" }
                if (npArtist.text?.toString() != artist) npArtist.text = artist
                val progFrac =
                    if (info.durationMs > 0 && info.positionMs >= 0)
                        info.positionMs.toFloat() / info.durationMs else 0f
                npProgress.animateTo(progFrac, info.playing)
                val time = if (info.durationMs > 0)
                    "${NowPlaying.fmtTime(info.positionMs)} / ${NowPlaying.fmtTime(info.durationMs)}"
                else ""
                if (npTime.text?.toString() != time) npTime.text = time
            }
            val npRowView: View? = if (npEnabled && npInfo != null) {
                val row = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                val artWrap = FrameLayout(ctx).apply {
                    background = GradientDrawable(
                        GradientDrawable.Orientation.TL_BR,
                        intArrayOf(Color.argb(90, 255, 255, 255),
                            Color.argb(45, 255, 255, 255))
                    ).apply { cornerRadius = dp(9).toFloat() }
                    clipToOutline = true
                    outlineProvider = object : ViewOutlineProvider() {
                        override fun getOutline(v: View, o: Outline) {
                            o.setRoundRect(0, 0, v.width, v.height, dp(10).toFloat())
                        }
                    }
                }
                artWrap.addView(TextView(ctx).apply {
                    text = "♪"
                    textSize = 20f
                    setTextColor(Color.argb(220, 255, 255, 255))
                    gravity = Gravity.CENTER
                }, FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT))
                artWrap.addView(npArt, FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT))
                npArtWrapRef = artWrap
                row.addView(artWrap, LinearLayout.LayoutParams(dp(36), dp(36)))
                val texts = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                texts.addView(npTitle, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT))
                texts.addView(npArtist, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT))
                val progRow = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                progRow.addView(npEqualizer, LinearLayout.LayoutParams(dp(20), dp(14)).apply {
                    rightMargin = dp(8) })
                progRow.addView(npProgress, LinearLayout.LayoutParams(0, dp(3), 1f))
                progRow.addView(npTime, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(8) })
                texts.addView(progRow, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(3) })
                row.addView(texts, LinearLayout.LayoutParams(0,
                    LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    leftMargin = dp(10) })
                updateNp(npInfo)
                row // lives inside the single control panel (v1.7.1)
            } else null
            // test-only slim hint when nothing is playing / not authorized
            val npHintView: View? = if (test && npEnabled && npInfo == null) {
                shadowText(TextView(ctx).apply {
                    text = if (!npPerm) "♪ 未授权通知使用权，授权后弹窗显示歌名和封面"
                        else "♪ 未在播放，播放音乐后这里显示歌名和封面"
                    textSize = 11f
                    setTextColor(Color.argb(190, 255, 255, 255))
                    gravity = Gravity.CENTER
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                })
            } else null


            val deviceAddress = if (test) Prefs.lastDeviceAddress(ctx) else address

            // ---- music controls: prev / play-pause / next + volume ----
            val audio = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            fun mediaKey(code: Int) {
                try {
                    audio?.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
                    audio?.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
                } catch (t: Throwable) { /* no media session etc. */ }
                scheduleDismiss(ctx)
            }
            // Prefer the media session's transport controls (exact app,
            // reliable play state); fall back to media keys.
            fun transport(action: (android.media.session.MediaController.TransportControls) -> Unit,
                          fallbackKey: Int) {
                val c = npController
                if (c != null) {
                    try {
                        action(c.transportControls)
                        scheduleDismiss(ctx)
                        return
                    } catch (t: Throwable) { /* fall through to media key */ }
                }
                mediaKey(fallbackKey)
            }
            val ctrlRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
            }
            fun ctrlButton(kind: Int, big: Boolean, dir: Float = 0f,
                           onClick: () -> Unit): FrameLayout {
                val size = dp(if (big) 40 else 38)
                return FrameLayout(ctx).apply {
                    // glass: plain glyphs inside the one control bar,
                    // no per-button glass circles (iOS toolbar style)
                    background = if (glass) null
                    else GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(Color.argb(70, 255, 255, 255))
                        setStroke(dp(1), Color.argb(90, 255, 255, 255))
                    }
                    isClickable = true
                    if (glass) Glass.pressMorph(this)
                    val iconDp = if (big) 26 else 23
                    val icon = MediaIconView(ctx, kind)
                    addView(icon,
                        FrameLayout.LayoutParams(dp(iconDp), dp(iconDp), Gravity.CENTER))
                    // v2.0.7: tap ripple ring overlay
                    val ringBurst = RingBurstView(ctx)
                    addView(ringBurst, FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.MATCH_PARENT))
                    tag = ringBurst
                    layoutParams = LinearLayout.LayoutParams(size, size).apply {
                        leftMargin = dp(10)
                        rightMargin = dp(10)
                    }
                    setOnClickListener {
                        (tag as? RingBurstView)?.burst()
                        // v2.0.4: directional nudge toward the skip
                        if (dir != 0f) {
                            icon.animate().cancel()
                            icon.translationX = 0f
                            icon.animate().translationX(dir * dp(7))
                                .setDuration(110).setInterpolator(Motion.easeOut)
                                .withEndAction {
                                    icon.animate().translationX(0f)
                                        .setDuration(300)
                                        .setInterpolator(Motion.pop).start()
                                }.start()
                        }
                        onClick()
                    }
                }
            }
            val playIcon = MediaIconView(ctx,
                if (npPlaying || audio?.isMusicActive == true) 2 else 1)
            val playBtn = FrameLayout(ctx).apply {
                background = if (glass) null
                else GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.argb(70, 255, 255, 255))
                    setStroke(dp(1), Color.argb(90, 255, 255, 255))
                }
                isClickable = true
                if (glass) Glass.pressMorph(this)
                val playIconDp = 26
                addView(playIcon, FrameLayout.LayoutParams(dp(playIconDp), dp(playIconDp), Gravity.CENTER))
                val playRing = RingBurstView(ctx)
                addView(playRing, FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT))
                tag = playRing
                val playSize = dp(40)
                layoutParams = LinearLayout.LayoutParams(playSize, playSize).apply {
                    leftMargin = dp(10)
                    rightMargin = dp(10)
                }
                setOnClickListener {
                    (tag as? RingBurstView)?.burst()
                    transport({ tc -> if (npPlaying) tc.pause() else tc.play() },
                        KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
                    // optimistic morph right away, corrected below
                    playIcon.setKindAnimated(if (npPlaying) 1 else 2)
                    handler.postDelayed({
                        playIcon.setKindAnimated(
                            if (npPlaying || audio?.isMusicActive == true) 2 else 1)
                    }, 350)
                }
            }
            ctrlRow.addView(ctrlButton(0, false, -1f) {
                transport({ it.skipToPrevious() }, KeyEvent.KEYCODE_MEDIA_PREVIOUS)
            })
            ctrlRow.addView(playBtn)
            ctrlRow.addView(ctrlButton(3, false, 1f) {
                transport({ it.skipToNext() }, KeyEvent.KEYCODE_MEDIA_NEXT)
            })

            // volume slider (STREAM_MUSIC, exact index units, v2.0.1)
            // Root cause of the old mismatch: the slider was only set
            // once at popup creation and never synced, so headphone /
            // system-button volume changes (incl. Bluetooth absolute
            // volume) left it stale; there was also no % readout.
            // Now: max/progress are raw stream indices, a
            // VOLUME_CHANGED receiver syncs external changes live,
            // and a % label shows index/max.
            val volRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(4), 0, dp(4), 0)
            }
            volRow.addView(shadowText(TextView(ctx).apply {
                text = "音量"
                textSize = 11f
                setTextColor(Color.argb(if (glass) 205 else 255, 255, 255, 255))
            }))
            // v2.0.7: speaker waves that pulse on every volume change
            val volWaves = VolumeWavesView(ctx)
            volRow.addView(volWaves, LinearLayout.LayoutParams(dp(26), dp(18)).apply {
                leftMargin = dp(4) })
            val volPct = shadowText(TextView(ctx).apply {
                textSize = 11f
                gravity = Gravity.END
                setTextColor(Color.argb(215, 255, 255, 255))
            })
            // v2.0.3: cache stream max (was an AudioManager IPC on
            // every seek event); refreshed in syncVolume().
            var cachedStreamMax = try {
                audio?.getStreamMaxVolume(AudioManager.STREAM_MUSIC) ?: 15
            } catch (t: Throwable) { 15 }
            fun streamMax(): Int = cachedStreamMax
            fun streamCur(): Int = try {
                audio?.getStreamVolume(AudioManager.STREAM_MUSIC) ?: 0
            } catch (t: Throwable) { 0 }
            var volTracking = false
            var volAnim: ValueAnimator? = null
            var volSyncedOnce = false
            val seek = SeekBar(ctx).apply {
                minimumHeight = dp(24); setPadding(dp(6), 0, dp(6), 0)
                max = streamMax()
                progress = streamCur()
            }
            fun syncVolume() {
                cachedStreamMax = try {
                    audio?.getStreamMaxVolume(AudioManager.STREAM_MUSIC) ?: cachedStreamMax
                } catch (t: Throwable) { cachedStreamMax }
                val max = streamMax()
                val cur = streamCur().coerceIn(0, max)
                if (seek.max != max) seek.max = max
                volWaves.level = if (max > 0) cur.toFloat() / max else 0f
                if (volSyncedOnce && !volTracking && seek.progress != cur)
                    volWaves.pulse()
                if (!volTracking && seek.progress != cur) {
                    // v2.0.4: external volume keys glide the slider
                    // to the new index instead of teleporting
                    volAnim?.cancel()
                    if (volSyncedOnce && kotlin.math.abs(cur - seek.progress) <= max) {
                        val from = seek.progress
                        volAnim = ValueAnimator.ofInt(from, cur).apply {
                            duration = 280
                            interpolator = Motion.easeOut
                            addUpdateListener {
                                seek.progress = it.animatedValue as Int
                                val m = streamMax()
                                val pct = if (m > 0)
                                    "${seek.progress * 100 / m}%" else ""
                                if (volPct.text?.toString() != pct) volPct.text = pct
                            }
                            start()
                        }
                    } else seek.progress = cur
                }
                volSyncedOnce = true
                val pct = if (max > 0) "${cur * 100 / max}%" else ""
                if (volPct.text?.toString() != pct) volPct.text = pct
            }
            var lastVolDismissAt = 0L
            var lastWaveAt = 0L
            seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, v: Int, fromUser: Boolean) {
                    if (fromUser) {
                        try {
                            audio?.setStreamVolume(AudioManager.STREAM_MUSIC,
                                v.coerceIn(0, streamMax()), 0)
                        } catch (t: Throwable) { /* ignore */ }
                        val max = streamMax()
                        val pct = if (max > 0) "${v * 100 / max}%" else ""
                        if (volPct.text?.toString() != pct) volPct.text = pct
                        volWaves.level = if (max > 0) v.toFloat() / max else 0f
                        val nowMs = android.os.SystemClock.uptimeMillis()
                        if (nowMs - lastWaveAt > 120) {
                            lastWaveAt = nowMs
                            volWaves.pulse()
                        }
                        // v2.0.3: rescheduling dismiss reads prefs;
                        // once a second while dragging is plenty.
                        val now = android.os.SystemClock.uptimeMillis()
                        if (now - lastVolDismissAt > 1000) {
                            lastVolDismissAt = now
                            scheduleDismiss(ctx)
                        }
                    }
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {
                    volTracking = true
                    volAnim?.cancel()
                    // v2.0.4: thumb grows, % number pops while dragging
                    (seek.thumb as? GlassThumbDrawable)?.let { thumb ->
                        ValueAnimator.ofFloat(thumb.scale, 1.62f).apply {
                            duration = 180; interpolator = Motion.popSoft
                            addUpdateListener { thumb.scale = it.animatedValue as Float }
                            start()
                        }
                    }
                    volPct.animate().cancel()
                    volPct.scaleX = 1f; volPct.scaleY = 1f; volPct.rotation = 0f
                    volPct.animate().scaleX(1.45f).scaleY(1.45f).rotation(-4f)
                        .setDuration(220).setInterpolator(Motion.pop).start()
                    // v2.0.9: whole volume row leans in while dragging
                    volRow.animate().cancel()
                    volRow.animate().scaleX(1.025f).scaleY(1.06f)
                        .setDuration(200).setInterpolator(Motion.easeOut).start()
                }
                override fun onStopTrackingTouch(sb: SeekBar?) {
                    volTracking = false
                    (seek.thumb as? GlassThumbDrawable)?.let { thumb ->
                        ValueAnimator.ofFloat(thumb.scale, 1f).apply {
                            duration = 260; interpolator = Motion.pop
                            addUpdateListener { thumb.scale = it.animatedValue as Float }
                            start()
                        }
                    }
                    volPct.animate().scaleX(1f).scaleY(1f).rotation(0f)
                        .setDuration(340).setInterpolator(Motion.pop).start()
                    volRow.animate().scaleX(1f).scaleY(1f)
                        .setDuration(420).setInterpolator(Motion.springSoft).start()
                    syncVolume() // settle on the system's real index
                    scheduleDismiss(ctx)
                }
            })
            if (glass) Glass.styleSeekBar(ctx, seek)
            volRow.addView(seek, LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                leftMargin = dp(8); rightMargin = dp(6) })
            volRow.addView(volPct, LinearLayout.LayoutParams(
                dp(36), LinearLayout.LayoutParams.WRAP_CONTENT))
            syncVolume()
            // live sync: headphone buttons / system UI / absolute volume
            val volRecv = object : BroadcastReceiver() {
                override fun onReceive(c: Context?, intent: Intent?) {
                    val stream = intent?.getIntExtra(
                        "android.media.EXTRA_VOLUME_STREAM_TYPE", -1) ?: -1
                    if (stream == AudioManager.STREAM_MUSIC || stream == -1) {
                        handler.post { syncVolume() }
                    }
                }
            }
            volReceiver = volRecv
            try {
                ctx.registerReceiver(volRecv,
                    IntentFilter("android.media.VOLUME_CHANGED_ACTION"))
            } catch (t: Throwable) { /* sync on show still applies */ }
            // v1.7.1: ONE panel for now-playing + music controls.
            // Three stacked glass panels (each with own padding/margins)
            // were most of the bloat; rows inside one panel are compact.
            val bar = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
            }
            if (airPods != null && glass) {
                bar.addView(batteryBlock, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(6) })
            }
            val npView = npRowView ?: npHintView
            if (npView != null) bar.addView(npView,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT))
            bar.addView(ctrlRow, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(4) })
            bar.addView(volRow, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT))
            val barPanel: View =
                if (glass) glassPanel(24, bar, 10, 10)
                else bar.apply {
                    setPadding(dp(10), dp(10), dp(10), dp(10))
                    background = GradientDrawable().apply {
                        cornerRadius = dp(20).toFloat()
                        setColor(Color.argb(64, 255, 255, 255))
                        setStroke(dp(1), Color.argb(70, 255, 255, 255))
                    }
                }
            content.addView(barPanel,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT))

            // frosted Welcome pill at very bottom (tap dismisses)
            val pill = shadowText(TextView(ctx).apply {
                text = Prefs.welcomeText(ctx)
                textSize = 13f
                setTextColor(Color.WHITE)
                if (glass) { typeface = semibold; letterSpacing = 0.03f }
                gravity = Gravity.CENTER
                setPadding(dp(24), 0, dp(24), 0)
                background = if (glass) Glass.drawable(ctx, 22)
                else GradientDrawable().apply {
                    cornerRadius = dp(24).toFloat()
                    setColor(Color.argb(80, 255, 255, 255))
                    setStroke(dp(1), Color.argb(90, 255, 255, 255))
                }
            })
            pill.minimumWidth = dp(120)
            pill.isClickable = true
            if (glass) Glass.pressMorph(pill)
            // v2.0.4: shimmer overlay clipped to the pill shape;
            // one highlight sweep after the entrance settles
            val pillShimmer = ShimmerView(ctx, 22)
            val pillWrap = FrameLayout(ctx).apply {
                clipToOutline = true
                outlineProvider = object : ViewOutlineProvider() {
                    override fun getOutline(v: View, o: Outline) {
                        o.setRoundRect(0, 0, v.width, v.height, dp(22).toFloat())
                    }
                }
                addView(pill, FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT, dp(30)))
                addView(pillShimmer, FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT))
            }
            content.addView(pillWrap, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(6) })

            // ---- card height = measured content height (v1.7.1) ----
            // Guarantees Welcome + bottom padding are inside the card in
            // every state (NP row or not, test or real, any size scale).
            content.measure(
                View.MeasureSpec.makeMeasureSpec(cardW, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
            val maxCardH = ctx.resources.displayMetrics.heightPixels -
                dp(40)
            cardH = min(content.measuredHeight, maxCardH).coerceAtLeast(dp(120))
            if (content.measuredHeight > maxCardH) {
                // pathological short screen (landscape): scale content
                // down rather than clip the pill off the bottom
                val k = maxCardH.toFloat() / content.measuredHeight
                content.pivotX = cardW / 2f
                content.pivotY = 0f
                content.scaleX = k
                content.scaleY = k
            }
            // v2.0.3: never decode the background on the main thread
            // before showing — that was the main popup-appear delay
            // and entrance jank with big GIFs. Cache hit shows
            // instantly; cache miss shows the theme gradient first
            // and fades the art in when the background decode lands.
            val bgFile = BgLoader.pickFile(ctx, deviceAddress)
            val bgDrawable = bgFile?.let { BgLoader.cached(ctx, it, cardW, cardH) }

            // ---- root card: background fills it exactly ----
            val rootBg = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                Themes.colors(Prefs.theme(ctx))
            ).apply { cornerRadius = dp(28).toFloat() }
            val root = FrameLayout(ctx).apply {
                elevation = dp(12).toFloat()
                background = rootBg
                clipToOutline = true
                outlineProvider = object : ViewOutlineProvider() {
                    override fun getOutline(v: View, outline: Outline) {
                        outline.setRoundRect(0, 0, v.width, v.height, dp(28).toFloat())
                    }
                }
            }
            var bgView: ImageView? = null
            var bgScrim: View? = null
            if (bgFile != null) {
                // background = exactly card size, center-crop fill, no letterbox
                bgView = ImageView(ctx).apply {
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    if (bgDrawable != null) setImageDrawable(bgDrawable)
                    else alpha = 0f
                }
                root.addView(bgView, FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT))
                // light scrim: darker at top/bottom edges only, art stays visible
                val scrim = View(ctx).apply {
                    if (bgDrawable == null) alpha = 0f
                    background = GradientDrawable(
                        GradientDrawable.Orientation.TOP_BOTTOM,
                        intArrayOf(
                            Color.argb(if (glass) 56 else 96, 24, 12, 64),
                            Color.argb(0, 24, 12, 64),
                            Color.argb(0, 24, 12, 64),
                            Color.argb(if (glass) 72 else 118, 24, 12, 64)
                        )
                    )
                }
                bgScrim = scrim
                root.addView(scrim, FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT))
                if (bgDrawable is AnimatedImageDrawable) animatedBg = bgDrawable
            }
            root.addView(content, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT))
            var rim: GlassRimView? = null // hairline rim only
            if (glass) {
                rim = GlassRimView(ctx, 28)
                root.addView(rim, FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT))
            }
            // v2.0.7: connect sparkle burst from the illustration
            val sparkles = SparkleBurstView(ctx)
            root.addView(sparkles, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT))
            // v2.0.4: connect glow pulse around the card edge
            val glow = GlowPulseView(ctx, 28)
            root.addView(glow, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT))
            val margin = if (glass) dp(12) else 0
            pill.setOnClickListener { animateOut(ctx, root) }
            // classic bottom window (glass: small transparent margin
            // so the drop shadow shows; NO blur-behind, v1.3 lesson)
            val windowRoot: View = if (glass) {
                FrameLayout(ctx).apply {
                    addView(root, FrameLayout.LayoutParams(
                        cardW, cardH,
                        Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
                        bottomMargin = dp(6)
                    })
                }
            } else root
            val params = WindowManager.LayoutParams(
                (cardW + margin * 2).coerceAtLeast(1),
                (cardH + margin + if (glass) dp(6) else 0)
                    .coerceAtLeast(1),
                if (Build.VERSION.SDK_INT >= 26)
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                else @Suppress("DEPRECATION")
                    WindowManager.LayoutParams.TYPE_PHONE,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                x = 0
                y = if (glass) dp(10) else dp(16)
            }

            // tap to dismiss, swipe down to dismiss (v2.0.3: grabbing
            // the card cancels the entrance animation so finger and
            // animator never fight; release uses distance OR fling
            // velocity; snap-back uses the iOS ease-out curve)
            var downY = 0f
            var downX = 0f
            var downTime = 0L
            var startTransY = 0f
            var lastMoveY = 0f
            var lastMoveTime = 0L
            var velocityY = 0f
            val popupTouch = View.OnTouchListener { v, e ->
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        v.animate().cancel()
                        downY = e.rawY; downX = e.rawX; downTime = e.eventTime
                        startTransY = v.translationY
                        lastMoveY = e.rawY; lastMoveTime = e.eventTime
                        velocityY = 0f
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dy = e.rawY - downY
                        val dt = (e.eventTime - lastMoveTime).coerceAtLeast(1)
                        // v2.0.7: smoothed velocity — one jittery
                        // sample no longer decides fling vs snap-back
                        val instV = (e.rawY - lastMoveY) * 1000f / dt
                        velocityY = velocityY * 0.65f + instV * 0.35f
                        lastMoveY = e.rawY; lastMoveTime = e.eventTime
                        val ty = startTransY + dy
                        v.translationY = if (ty > 0) ty else ty * 0.25f
                        v.alpha = (1f - (abs(v.translationY) /
                            dp(220).toFloat()).coerceIn(0f, 0.55f))
                        // v2.0.4: parallax tilt/shrink while dragging
                        val dragF = (v.translationY / dp(220).toFloat())
                            .coerceIn(0f, 1f)
                        v.pivotY = v.height.toFloat()
                        // v2.0.9: card also leans with horizontal
                        // finger drift, like it's held by one corner
                        val dx = e.rawX - downX
                        v.translationX = (dx * 0.16f)
                            .coerceIn(-dp(26).toFloat(), dp(26).toFloat())
                        v.rotation = -3.0f * dragF +
                            (dx / dp(160).toFloat()).coerceIn(-2f, 2f)
                        val sc = 1f - 0.045f * dragF
                        v.scaleX = sc; v.scaleY = sc
                        // v2.0.7/2.0.9: inner parallax — background
                        // lags most, header a little, control panel
                        // and pill lead, so layers separate in hand
                        if (bgDrawable == null ||
                            bgDrawable is AnimatedImageDrawable)
                            bgView?.translationY = -v.translationY * 0.30f
                        headerRow.translationY = -v.translationY * 0.05f
                        barPanel.translationY = v.translationY * 0.13f
                        pillWrap.translationY = v.translationY * 0.20f
                        true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        val dy = e.rawY - downY
                        when {
                            dy > dp(56) || (dy > dp(18) && velocityY > 900f) -> {
                                animateOut(ctx, v, velocityY)
                            }
                            abs(dy) < dp(12) && e.eventTime - downTime < 350 ->
                                animateOut(ctx, v)
                            else -> {
                                // v2.0.7: spring snap-back, layers
                                // settle back in sequence
                                // v2.0.9: bouncier snap-back, layers
                                // settle in sequence with tiny delays
                                v.animate().translationY(0f).translationX(0f)
                                    .alpha(1f)
                                    .scaleX(1f).scaleY(1f).rotation(0f)
                                    .setDuration(640)
                                    .setInterpolator(Motion.springBouncy).start()
                                if (bgDrawable == null ||
                                    bgDrawable is AnimatedImageDrawable)
                                    bgView?.animate()?.translationY(0f)
                                        ?.setDuration(640)
                                        ?.setInterpolator(Motion.spring)?.start()
                                headerRow.animate().translationY(0f)
                                    .setStartDelay(30).setDuration(560)
                                    .setInterpolator(Motion.springSoft).start()
                                barPanel.animate().translationY(0f)
                                    .setStartDelay(60).setDuration(540)
                                    .setInterpolator(Motion.springSoft).start()
                                pillWrap.animate().translationY(0f)
                                    .setStartDelay(100).setDuration(560)
                                    .setInterpolator(Motion.springSoft).start()
                            }
                        }
                        true
                    }
                    else -> false
                }
            }
            root.setOnTouchListener(popupTouch)

            // v2.0.4/v2.0.9 entrance choreography (Dayue:
            // "多加点动画"): spring landing + layer stagger.
            var startEntranceRef: (Boolean) -> Unit = {}
            startEntranceRef = entrance@{ _: Boolean ->
            run {
                // v2.0.7: spring landing — card rises, overshoots a
                // touch, settles; alpha on its own quicker curve
                // v2.3.0: liquid spring landing (more
                // overshoot + second settle), same start
                // time and duration — no added delay
                root.animate()
                    .translationY(0f).scaleX(1f).scaleY(1f).rotation(0f)
                    .setDuration(760)
                    .setInterpolator(Motion.springLiquid)
                    .start()
                rim?.sweep(delayMs = 180, durationMs = 1500)
                ValueAnimator.ofFloat(0f, 1f).apply {
                    duration = 240
                    interpolator = Motion.easeOut
                    addUpdateListener { root.alpha = it.animatedValue as Float }
                    start()
                }
            }
            glow.pulse(delayMs = 110, durationMs = 1250)
            sparkles.burst(dp(52).toFloat(), dp(44).toFloat(), delayMs = 260)
            // v2.0.7: background settles from a slight zoom, then
            // breathes gently (GIFs too — scale only, decode untouched)
            bgView?.let { bv ->
                if (bgDrawable != null) {
                    bv.scaleX = 1.18f; bv.scaleY = 1.18f
                    bv.animate().scaleX(1.02f).scaleY(1.02f)
                        .setDuration(1100)
                        .setInterpolator(Motion.easeOut)
                        .withEndAction {
                            if (view === windowRoot) {
                                if (bgDrawable is AnimatedImageDrawable)
                                    Motion.breatheLoop(bv, 1.02f, 1.06f,
                                        periodMs = 6400)
                                else Motion.kenBurns(bv)
                            }
                        }.start()
                }
            }
            // layer stagger
            illustrationView?.let { iv ->
                // v2.0.9: spins in from a tilt, elastic landing
                Motion.popIn(iv, delayMs = 40, fromScale = 0.35f,
                    durationMs = 640, fromRotation = -16f)
                // breathing float once it has landed
                Motion.floatLoop(iv, ampPx = dp(4).toFloat(),
                    periodMs = 2200, startDelayMs = 780)
                // v2.0.7: scale breathing composes with the float
                Motion.breatheLoop(iv, 1f, 1.06f,
                    periodMs = 2800, startDelayMs = 840)
            }
            // v2.0.9: name slides in from the left, battery from
            // the right — layers arrive from different directions
            Motion.riseIn(topCol, delayMs = 70, risePx = dp(14).toFloat(),
                durationMs = 600, slidePx = -dp(26).toFloat())
            statusDot?.let {
                Motion.popIn(it, delayMs = 190, fromScale = 0.2f,
                    durationMs = 480)
                Motion.pulseLoop(it, minAlpha = 0.4f, maxScale = 1.6f,
                    periodMs = 950, startDelayMs = 850)
            }
            if (airPods == null) {
                Motion.riseIn(batteryBlock, delayMs = 150,
                    risePx = dp(10).toFloat(), durationMs = 580,
                    slidePx = dp(24).toFloat())
            }
            Motion.riseIn(barPanel, delayMs = 160, risePx = dp(26).toFloat(),
                durationMs = 640)
            // v2.0.9: inside the panel, rows stagger too — song
            // row slides, buttons pop one by one, volume rises last
            npView?.let {
                Motion.riseIn(it, delayMs = 290, risePx = dp(12).toFloat(),
                    durationMs = 560, slidePx = -dp(18).toFloat())
            }
            for (i in 0 until ctrlRow.childCount) {
                Motion.popIn(ctrlRow.getChildAt(i),
                    delayMs = 320L + i * 65L, fromScale = 0.4f,
                    durationMs = 520,
                    fromRotation = if (i == 1) 0f else if (i == 0) -14f else 14f)
            }
            Motion.riseIn(volRow, delayMs = 450, risePx = dp(14).toFloat(),
                durationMs = 560)
            // v2.0.7/2.0.9: album cover breathes + sways while up
            npArtWrapRef?.let {
                Motion.breatheLoop(it, 1f, 1.05f,
                    periodMs = 3000, startDelayMs = 1000)
                Motion.swayLoop(it, ampDeg = 1.5f,
                    periodMs = 3600, startDelayMs = 1000)
            }
            Motion.riseIn(pillWrap, delayMs = 400, risePx = dp(18).toFloat(),
                durationMs = 580)
            welcomeReveal(pill, delayMs = 500)
            pillShimmer.sweep(delayMs = 980, durationMs = 850, repeats = 2)
            // battery sweep + count-up
            shownBattery = if (battery in 0..100) 0f else -1f
            if (airPods != null) {
                val levels = listOf(airPods.left, airPods.right, airPods.case)
                airRings?.forEachIndexed { i, r ->
                    r.animateLevel(0f, levels[i],
                        delayMs = 360L + i * 130L, durationMs = 900)
                }
                airLabels?.forEachIndexed { i, lab ->
                    Motion.riseIn(lab, delayMs = 520L + i * 130L,
                        risePx = dp(8).toFloat(), durationMs = 480)
                }
                if (isLow(ctx, listOf(airPods.left, airPods.right)
                        .filter { it in 0..100 }.minOrNull() ?: 100)) {
                    Motion.pulseLoop(batteryBlock, minAlpha = 0.55f,
                        periodMs = 900, startDelayMs = 1100)
                }
            } else if (battery in 0..100) {
                batteryIcon?.animateLevel(0f, battery,
                    delayMs = 320, durationMs = 900)
                batteryCountAnim?.cancel()
                batteryCountAnim = ValueAnimator.ofFloat(0f, battery.toFloat()).apply {
                    duration = 900
                    startDelay = 320
                    interpolator = Motion.springSoft
                    addUpdateListener {
                        val v = it.animatedValue as Float
                        shownBattery = v
                        batteryLabel?.text =
                            "${kotlin.math.round(v).toInt()}%"
                    }
                    addListener(object : android.animation.AnimatorListenerAdapter() {
                        override fun onAnimationEnd(a: android.animation.Animator) {
                            // v2.0.7: number lands with a tiny pop
                            batteryLabel?.let { lab ->
                                lab.animate().cancel()
                                lab.scaleX = 1.32f; lab.scaleY = 1.32f
                                lab.rotation = -3f
                                lab.animate().scaleX(1f).scaleY(1f).rotation(0f)
                                    .setDuration(420)
                                    .setInterpolator(Motion.pop).start()
                            }
                        }
                    })
                    start()
                }
                if (isLow(ctx, battery)) {
                    Motion.pulseLoop(batteryBlock, minAlpha = 0.45f,
                        periodMs = 800, startDelayMs = 1300)
                } else if (battery >= 95) {
                    // v2.0.9: full battery breathes contentedly
                    Motion.pulseLoop(batteryBlock, minAlpha = 0.75f,
                        maxScale = 1.07f, periodMs = 1700,
                        startDelayMs = 1400)
                }
            }
            // (background settle + breathe/Ken Burns starts above)
            ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 620
                startDelay = 260
                interpolator = Motion.easeOut
                addUpdateListener { check?.progress = it.animatedValue as Float }
                start()
            }
            // background cache miss: decode off-thread, fade in
            if (bgFile != null && bgDrawable == null) {
                val bv = bgView
                val scrim = bgScrim
                BgLoader.loadAsync(ctx, bgFile, cardW, cardH) { d ->
                    if (d != null && view === windowRoot && bv != null) {
                        bv.setImageDrawable(d)
                        if (d is AnimatedImageDrawable) {
                            animatedBg = d
                            d.start()
                        }
                        bv.scaleX = 1.14f; bv.scaleY = 1.14f
                        bv.animate().alpha(1f).scaleX(1.02f).scaleY(1.02f)
                            .setDuration(1000)
                            .setInterpolator(Motion.easeOut)
                            .withEndAction {
                                if (view === windowRoot) {
                                    if (d is AnimatedImageDrawable)
                                        Motion.breatheLoop(bv, 1.02f, 1.06f,
                                            periodMs = 6400)
                                    else Motion.kenBurns(bv)
                                }
                            }.start()
                        scrim?.animate()?.alpha(1f)?.setDuration(200)
                            ?.setInterpolator(Motion.easeOut)?.start()
                    }
                }
            }

            } // end startEntranceRef

            // ---- initial appearance: classic bottom card ----
            root.alpha = 0f
            root.translationY = dp(108).toFloat()
            root.pivotX = cardW / 2f
            root.pivotY = cardH.toFloat()
            root.scaleX = 0.905f
            root.scaleY = 0.905f
            root.rotation = -2.0f
            val addedWm = addIslandWindow(ctx, windowRoot, params, wm)
                ?: return@postNow
            view = windowRoot
            viewWm = addedWm
            showing = true
            exitSink = false
            animatedBg?.start()
            startEntranceRef(false)
            // v2.0.16: resident island capsule alongside (its own
            // window; card coming/going never touches it)
            if (islandOn) {
                rememberCapsuleArgs(prof.type, battery, airPods)
                startPlaybackAutoShow(ctx)
            }
            if (islandOn && refreshCapsule)
                showCapsule(ctx, prof.type, battery, airPods)

            // live now-playing updates while popup is visible
            if (npRowView != null && npPerm) {
                val watcher = NowPlaying.Watcher(ctx) { controller, info ->
                    npController = controller
                    if (info != null) {
                        updateNp(info)
                        playIcon.setKindAnimated(
                            if (info.playing) 2 else 1)
                    } // song ended: keep last track frozen, no empty row
                }
                npWatcher = watcher
                watcher.start()
                val ticker = object : Runnable {
                    override fun run() {
                        if (npWatcher !== watcher) return
                        watcher.refresh()
                        handler.postDelayed(this, 1000)
                    }
                }
                npTicker = ticker
                handler.postDelayed(ticker, 1000)
            }

            vibrate(ctx)
            scheduleDismiss(ctx)
          } catch (t: Throwable) {
            // v2.0.13: a popup/island failure must never crash the
            // app (test popup crashed on device in v2.0.12). Drop
            // whatever was added, reset state, record for settings.
            noteIslandError(context, "show", t)
            try {
                view?.let { remove(context, it) }
            } catch (e: Throwable) { /* already gone */ }
            view = null; viewWm = null; showing = false
          }
        }
    }

    /** Update battery on the currently shown popup (e.g. GATT read finished). */
    fun updateBattery(address: String?, battery: Int) {
        if (battery !in 0..100) return
        capsuleArgsBattery = battery
        if (address != null && currentAddress != null && address != currentAddress) return
        handler.post {
            if (capsuleBatteryLabel != null) {
                val prev = capsuleBatteryValue
                if (prev in 0..100 && prev != battery) {
                    capsuleRollBattery(battery, prev)
                    capsuleIconPop()
                } else {
                    capsuleBatteryValue = battery
                    capsuleBatteryLabel?.text = "$battery%"
                    capsulePlayBattLabel?.text = "$battery%"
                    capsulePlayBattIcon?.level = battery
                    capsulePlayBattIcon?.displayLevel = battery.toFloat()
                    refreshCapsuleGlow()
                }
            }
            ring?.level = battery
            // v2.0.4: late battery reads sweep/count to the new
            // value instead of snapping (classic popup only)
            val from = if (shownBattery >= 0f) shownBattery else 0f
            batteryIcon?.animateLevel(from, battery, durationMs = 650)
            if (airRings == null) {
                batteryCountAnim?.cancel()
                batteryCountAnim = ValueAnimator.ofFloat(from, battery.toFloat()).apply {
                    duration = 650
                    interpolator = Motion.easeOut
                    addUpdateListener {
                        val v = it.animatedValue as Float
                        shownBattery = v
                        batteryLabel?.text = "${kotlin.math.round(v).toInt()}%"
                    }
                    start()
                }
            } else {
                batteryLabel?.text = batteryText(battery)
            }
            val ctx = appCtx
            if (ctx != null && airRings == null) {
                batteryLabel?.setTextColor(
                    if (isLow(ctx, battery)) Color.parseColor("#FF5252") else Color.WHITE)
            }
        }
    }

    /** Update L/R/Case levels on the shown popup; returns false if not showing. */
    fun updateAirPods(data: AirPodsData): Boolean {
        // Only an AirPods popup may be updated by advertisements;
        // never overwrite another brand's popup (v2.0 cross-talk fix).
        if (!showing || airRings == null) return false
        handler.post {
            val levels = listOf(data.left, data.right, data.case)
            val chargings = listOf(data.leftCharging, data.rightCharging, data.caseCharging)
            val names = listOf("左耳", "右耳", "盒")
            airRings?.forEachIndexed { i, r ->
                if (levels[i] in 0..100 && r.level != levels[i]) {
                    r.animateLevel(
                        r.displayLevel.coerceAtLeast(0f), levels[i],
                        durationMs = 600)
                }
            }
            airLabels?.forEachIndexed { i, lab ->
                lab.text = names[i] + if (chargings[i]) " ⚡" else ""
            }
            batteryLabel?.text = airPodsText(data)
            capsuleBatteryLabel?.text = airPodsText(data)
            capsulePlayBattLabel?.text = airPodsText(data)
            capsuleArgsAirPods = data
            capsuleIconPop()
            val single = listOf(data.left, data.right).filter { it in 0..100 }.minOrNull()
            if (single != null) {
                ring?.level = single
                batteryIcon?.level = single
            }
        }
        return true
    }

    private fun airPodsText(d: AirPodsData): String {
        fun f(v: Int, charging: Boolean) =
            (if (v in 0..100) "$v%" else "—") + if (charging) "⚡" else ""
        return "左 ${f(d.left, d.leftCharging)} · 右 ${f(d.right, d.rightCharging)} · 盒 ${f(d.case, d.caseCharging)}"
    }

    private fun batteryText(battery: Int): String =
        if (battery in 0..100) "$battery%" else "电量未知"

    /**
     * v2.0.7: Welcome text reveals letter by letter (alpha wave
     * left to right) as the pill lands. Ends fully opaque; the
     * animator is registered so popup removal cancels it.
     */
    private fun welcomeReveal(pill: TextView, delayMs: Long) {
        val text = pill.text?.toString() ?: return
        if (text.length < 2 || text.length > 28) return
        val span = android.text.SpannableString(text)
        fun applyWave(t: Float) {
            for (i in text.indices) {
                val local = ((t * (text.length + 3)) - i)
                    .coerceIn(0f, 1f)
                val a = (40 + 215 * local).toInt()
                span.setSpan(
                    android.text.style.ForegroundColorSpan(
                        Color.argb(a, 255, 255, 255)),
                    i, i + 1,
                    android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            pill.text = span
        }
        applyWave(0f)
        val anim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 720
            startDelay = delayMs
            interpolator = Motion.easeOut
            addUpdateListener { applyWave(it.animatedValue as Float) }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(a: android.animation.Animator) {
                    pill.text = text
                }
                override fun onAnimationCancel(a: android.animation.Animator) {
                    pill.text = text
                }
            })
            start()
        }
        Motion.registerLoop(pill, anim)
    }


    // ---- v2.0.17 capsule animation helpers ----
    /** Edge glow sweep / flash on the capsule stroke. One-shot. */
    private fun capsuleGlowFlash(color: Int, delayMs: Long = 0,
                                 peakAlpha: Int = 200) {
        val bg = capsuleBg ?: return
        val pill = capsulePill ?: return
        val d = pill.resources.displayMetrics.density
        val anim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 720; startDelay = delayMs
            interpolator = Motion.easeOut
            addUpdateListener {
                val t = it.animatedValue as Float
                val wave = kotlin.math.sin(t * Math.PI).toFloat()
                try {
                    bg.setStroke((1 + 2.2f * wave * d).toInt()
                        .coerceAtLeast(1),
                        Color.argb((46 + (peakAlpha - 46) * wave)
                            .toInt().coerceIn(0, 255),
                            Color.red(color), Color.green(color),
                            Color.blue(color)))
                } catch (e: Throwable) {}
            }
            addListener(object :
                android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(a: android.animation.Animator) {
                    refreshCapsuleGlow()
                }
            })
            start()
        }
        Motion.registerLoop(pill, anim)
    }

    /** Low battery = red breathing edge; otherwise resting stroke. */
    private fun refreshCapsuleGlow() {
        val bg = capsuleBg ?: return
        val pill = capsulePill ?: return
        val ctx = appCtx
        val low = ctx != null && capsuleBatteryValue in 0..100 &&
            isLow(ctx, capsuleBatteryValue)
        capsuleGlowAnim?.cancel(); capsuleGlowAnim = null
        val d = pill.resources.displayMetrics.density
        if (!low) {
            try { bg.setStroke((1 * d).toInt().coerceAtLeast(1),
                Color.argb(46, 255, 255, 255)) } catch (e: Throwable) {}
            return
        }
        capsuleGlowAnim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 900
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            interpolator =
                android.view.animation.AccelerateDecelerateInterpolator()
            addUpdateListener {
                val t = it.animatedValue as Float
                try {
                    bg.setStroke(((1 + 1.6f * t) * d).toInt()
                        .coerceAtLeast(1),
                        Color.argb((70 + 150 * t).toInt(),
                            255, 82, 82))
                } catch (e: Throwable) {}
            }
            start()
        }
        Motion.registerLoop(pill, capsuleGlowAnim!!)
    }

    /** Battery number roll + icon pop (entrance & late updates). */
    private fun capsuleRollBattery(to: Int, from: Int,
                                   delayMs: Long = 0) {
        val label = capsuleBatteryLabel ?: return
        capsuleCountAnim?.cancel()
        capsuleBatteryValue = to
        capsuleCountAnim = ValueAnimator.ofFloat(
            from.toFloat(), to.toFloat()).apply {
            duration = 760; startDelay = delayMs
            interpolator = Motion.springSoft
            addUpdateListener {
                val v = it.animatedValue as Float
                val t = "${kotlin.math.round(v).toInt()}%"
                label.text = t
                capsulePlayBattLabel?.text = t
                capsulePlayBattIcon?.displayLevel = v
            }
            addListener(object :
                android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(a: android.animation.Animator) {
                    label.text = "$to%"
                    capsulePlayBattLabel?.text = "$to%"
                    capsulePlayBattIcon?.level = to
                    capsulePlayBattIcon?.displayLevel = to.toFloat()
                    // v2.3.0 number lands with a small pop
                    label.animate().cancel()
                    label.scaleX = 1.28f; label.scaleY = 1.28f
                    label.animate().scaleX(1f).scaleY(1f)
                        .setDuration(380)
                        .setInterpolator(Motion.pop).start()
                    refreshCapsuleGlow()
                    if (to >= 95) capsuleGlowFlash(
                        Palette.GREEN, peakAlpha = 220)
                }
            })
            start()
        }
        Motion.registerLoop(label, capsuleCountAnim!!)
    }

    private fun capsuleIconPop() {
        val icon = capsuleIcon ?: return
        icon.animate().cancel()
        icon.scaleX = 0.72f; icon.scaleY = 0.72f
        icon.rotation = -10f
        icon.animate().scaleX(1f).scaleY(1f).rotation(0f)
            .setDuration(460).setInterpolator(Motion.pop).start()
    }

    // ---- v2.0.16 resident island capsule (independent window) ----
    // Black pill at the cutout anchor, alongside the bottom card.
    // Only its own pop / widen / shrink scale+alpha+width anims —
    // it never morphs into the card. Tap toggles the bottom card,
    // swipe up closes the capsule. Playing music widens it
    // (cover + equalizer + title); it stays while playing and
    // shrinks away ~4s after connect, ~12s after pause.
    private fun closeCapsule(context: Context,
                             immediate: Boolean = false,
                             exitX: Float = 0f,
                             exitY: Float = -12f,
                             notifyLive: Boolean = true) {
        capsuleHideRunnable?.let { handler.removeCallbacks(it) }
        capsuleHideRunnable = null
        capsuleTicker?.let { handler.removeCallbacks(it) }
        capsuleTicker = null
        try { capsuleWatcher?.stop() } catch (t: Throwable) {}
        capsuleWatcher = null
        capsuleWidthAnim?.cancel(); capsuleWidthAnim = null
        val v = capsuleView ?: return
        val pill = capsulePill
        val wm = capsuleWm
        capsuleView = null; capsulePill = null; capsuleWm = null
        capsuleParams = null; capsuleBatteryLabel = null
        capsuleEq = null; capsuleTitle = null; capsuleCover = null
        capsuleSubLabel = null; capsulePlayBattLabel = null
        capsulePlayBattIcon = null; capsuleNeon = null
        capsuleIcon = null; capsuleDot = null; capsuleBg = null
        capsuleCountAnim?.cancel(); capsuleCountAnim = null
        capsuleGlowAnim?.cancel(); capsuleGlowAnim = null
        capsuleBatteryValue = -1
        capsulePlaying = false
        capsuleDisconnect = false
        capsuleShownAtMs = 0L
        Motion.cancelTree(v)
        val mgr = wm ?: context.applicationContext
            .getSystemService(Context.WINDOW_SERVICE) as WindowManager
        if (immediate || pill == null) {
            try { mgr.removeViewImmediate(v) }
            catch (t: Throwable) { /* already gone */ }
            if (notifyLive) handler.postDelayed({
                try { LiveActivity.refreshExternal(context) }
                catch (t: Throwable) {}
            }, 60)
            return
        }
        pill.animate().cancel()
        val dens = context.resources.displayMetrics.density
        // v2.2.0 particle dispersal: coloured dots burst from
        // the capsule rim as it leaves (cosmetic, non-touchable)
        try {
            val parent = pill.parent as? FrameLayout
            if (parent != null && pill.width > 0) {
                val cols = intArrayOf(
                    Color.parseColor("#8B7CFF"),
                    Color.parseColor("#FF8FC0"),
                    Color.parseColor("#22D3EE"),
                    Color.parseColor("#FFD166"))
                repeat(16) { i ->
                    val dot = View(context).apply {
                        background = GradientDrawable().apply {
                            shape = GradientDrawable.OVAL
                            setColor(cols[i % cols.size])
                        }
                        isClickable = false
                    }
                    val sz = (4 + (i % 3) * 2) * dens
                    parent.addView(dot, FrameLayout.LayoutParams(
                        sz.toInt(), sz.toInt(),
                        Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
                        topMargin = (pill.top + pill.height / 2)
                    })
                    val ang = (i / 16f) * Math.PI * 2
                    dot.animate()
                        .translationX((kotlin.math.cos(ang) * 56 * dens).toFloat() + exitX * dens * 0.4f)
                        .translationY((kotlin.math.sin(ang) * 26 * dens).toFloat() - 10 * dens)
                        .alpha(0f).scaleX(0.3f).scaleY(0.3f)
                        .setDuration(420)
                        .setInterpolator(Motion.easeOut).start()
                }
            }
        } catch (t: Throwable) { /* cosmetic only */ }
        pill.animate().alpha(0f)
            .translationX(pill.translationX + exitX * dens)
            .translationY(pill.translationY + exitY * dens)
            .scaleX(0.68f).scaleY(0.82f)
            .rotation(pill.rotation +
                (exitX / 40f).coerceIn(-6f, 6f))
            .setDuration(320).setInterpolator(Motion.easeIn)
            .withEndAction {
                try { mgr.removeView(v) }
                catch (t: Throwable) { /* already gone */ }
            }.start()
        // queued live activity takes the top back once the
        // earbud capsule is gone (auto-hide / swipe / pause)
        if (notifyLive) handler.postDelayed({
            try { LiveActivity.refreshExternal(context) }
            catch (t: Throwable) {}
        }, 360)
    }

    private fun scheduleCapsuleHide(context: Context,
                                    delayMs: Long = 4000) {
        capsuleHideRunnable?.let { handler.removeCallbacks(it) }
        capsuleHideRunnable = null
        if (capsulePlaying) return // playing capsule stays
        val r = Runnable {
            capsuleHideRunnable = null
            if (!capsulePlaying) closeCapsule(context)
        }
        capsuleHideRunnable = r
        handler.postDelayed(r, delayMs)
    }

    private fun cancelCapsuleHide() {
        capsuleHideRunnable?.let { handler.removeCallbacks(it) }
        capsuleHideRunnable = null
    }


    /**
     * v2.0.18: while earbuds are connected, every playback start
     * brings the island capsule back automatically (even if it
     * shrank away or was swiped up), as long as the island switch
     * is on. Disconnect stops the watcher; no earbuds, no island.
     */
    private fun startPlaybackAutoShow(context: Context) {
        val ctx = context.applicationContext
        if (!Prefs.nowPlaying(ctx) ||
            !NowPlaying.hasPermission(ctx)) return
        if (playbackWatcher != null) return
        try {
            val watcher = NowPlaying.Watcher(ctx) { _, info ->
                val playing = info?.playing == true
                if (playing && !wasPlayingGlobal &&
                    capsuleView == null && connectedForIsland &&
                    Prefs.dynamicIsland(ctx) &&
                    !isLandscape(ctx)) {
                    val t = capsuleArgsType
                    if (t != null) showCapsule(ctx, t,
                        capsuleArgsBattery, capsuleArgsAirPods)
                }
                wasPlayingGlobal = playing
            }
            playbackWatcher = watcher
            watcher.start()
            val ticker = object : Runnable {
                override fun run() {
                    if (playbackWatcher !== watcher) return
                    watcher.refresh()
                    handler.postDelayed(this, 1000)
                }
            }
            playbackTicker = ticker
            handler.postDelayed(ticker, 1000)
        } catch (t: Throwable) {
            noteIslandError(ctx, "auto-show", t)
        }
    }

    private fun stopPlaybackAutoShow() {
        playbackTicker?.let { handler.removeCallbacks(it) }
        playbackTicker = null
        try { playbackWatcher?.stop() } catch (t: Throwable) {}
        playbackWatcher = null
        wasPlayingGlobal = false
        connectedForIsland = false
        islandRestoreOnPortrait = false
    }

    private fun rememberCapsuleArgs(type: DeviceType, battery: Int,
                                    airPods: AirPodsData?) {
        capsuleArgsType = type
        if (battery in 0..100) capsuleArgsBattery = battery
        if (airPods != null) capsuleArgsAirPods = airPods
        connectedForIsland = true
    }

    private fun showCapsule(context: Context, type: DeviceType,
                            battery: Int, airPods: AirPodsData?) {
        val ctx = context.applicationContext
        ensureOrientationWatcher(ctx)
        if (isLandscape(ctx)) {
            // v2.0.21: no island in landscape. Remember the
            // args so rotating back can restore it; the
            // playback watcher likewise stays silent here.
            islandLandscape = true
            rememberCapsuleArgs(type, battery, airPods)
            if (Prefs.dynamicIsland(ctx))
                islandRestoreOnPortrait = true
            return
        }
        islandLandscape = false
        try {
            // connect/playing capsule takes the top briefly;
            // live window hides but its activity is kept and
            // returns when this capsule yields/auto-hides
            LiveActivity.onEarbudCapsuleShown(ctx)
            closeCapsule(ctx, immediate = true, notifyLive = false)
            val gen = ++capsuleGen
            val density = ctx.resources.displayMetrics.density
            fun dp(v: Int) = (v * density).toInt()
            val narrowH = dp(40) // v2.2.0 unified non-playing size
            val playH = dp(47)
            val margin = dp(12)
            val anchor = IslandAnchor.resolve(ctx, narrowH)
            val screenW = ctx.resources.displayMetrics.widthPixels
            val narrowW = dp(188).coerceAtMost(screenW - dp(48)) // v2.2.0 unified
            // v2.0.20: playing capsule shrunk again (~276x47dp)
            val wideW = min(screenW - dp(24), dp(276))
                .coerceAtLeast(narrowW)
            val semibold = Typeface.create(
                "sans-serif-medium", Typeface.NORMAL)
            val pill = FrameLayout(ctx).apply {
                elevation = dp(10).toFloat()
                background = GradientDrawable().apply {
                    cornerRadius = dp(22).toFloat()
                    setColor(Color.BLACK)
                    setStroke(dp(1), Color.argb(46, 255, 255, 255))
                }.also { capsuleBg = it }
            }
            // ---- normal (non-playing) row: v2.0.17 look ----
            val normalRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                setPadding(dp(14), 0, dp(14), 0)
            }
            val capIcon = DeviceIllustrationView(ctx, type)
            capsuleIcon = capIcon
            normalRow.addView(capIcon,
                LinearLayout.LayoutParams(dp(24), dp(24)))
            val dot = View(ctx).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Palette.GREEN)
                }
            }
            capsuleDot = dot
            normalRow.addView(dot, LinearLayout.LayoutParams(dp(7), dp(7))
                .apply { leftMargin = dp(7) })
            val battText = if (battery in 0..100) "$battery%"
                else if (airPods != null) airPodsText(airPods)
                else "已连接"
            val batt = TextView(ctx).apply {
                fontFeatureSettings = "tnum" // v2.2.0 tabular
                ellipsize = android.text.TextUtils.TruncateAt.END
                text = battText
                textSize = 13f
                setTextColor(Color.WHITE)
                typeface = semibold
                maxLines = 1
            }
            capsuleBatteryLabel = batt
            normalRow.addView(batt, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                leftMargin = dp(6) })
            pill.addView(normalRow, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT))
            // ---- playing layout (scheme C, v2.0.20 compact) ----
            // cover far left, headphone icon small at bottom-right,
            // battery small at top-right, lyric centred and as
            // complete as possible, cutout area left empty
            val playLayout = FrameLayout(ctx).apply {
                visibility = View.GONE
                alpha = 0f
            }
            val cover = ImageView(ctx).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                clipToOutline = true
                outlineProvider = object : ViewOutlineProvider() {
                    override fun getOutline(v: View, o: Outline) {
                        o.setRoundRect(0, 0, v.width, v.height,
                            dp(10).toFloat())
                    }
                }
                background = GradientDrawable(
                    GradientDrawable.Orientation.TL_BR,
                    intArrayOf(Color.parseColor("#7C5CFF"),
                        Color.parseColor("#FF8FC0"))).apply {
                    cornerRadius = dp(10).toFloat()
                }
            }
            capsuleCover = cover
            playLayout.addView(cover, FrameLayout.LayoutParams(
                dp(32), dp(32),
                Gravity.START or Gravity.CENTER_VERTICAL).apply {
                leftMargin = dp(8)
            })
            val lyricCol = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                // top padding keeps text below the cutout zone
                setPadding(0, dp(7), 0, dp(0))
            }
            val lyric = TextView(ctx).apply {
                textSize = 13f
                setTextColor(Color.WHITE)
                typeface = semibold
                gravity = Gravity.CENTER
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.MARQUEE
                marqueeRepeatLimit = -1
                isSelected = true
            }
            capsuleTitle = lyric
            lyricCol.addView(lyric, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT))
            val sub = TextView(ctx).apply {
                textSize = 10f
                setTextColor(Color.argb(175, 255, 255, 255))
                gravity = Gravity.CENTER
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            }
            capsuleSubLabel = sub
            lyricCol.addView(sub, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(2) })
            playLayout.addView(lyricCol, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT).apply {
                leftMargin = dp(46); rightMargin = dp(44)
            })
            val playBattRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val playBatt = TextView(ctx).apply {
                fontFeatureSettings = "tnum"
                text = battText
                textSize = 10f
                setTextColor(Color.argb(235, 255, 255, 255))
                typeface = semibold
                maxLines = 1
            }
            capsulePlayBattLabel = playBatt
            playBattRow.addView(playBatt, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT))
            val playBattIcon = BatteryIconView(ctx).apply {
                level = battery
            }
            capsulePlayBattIcon = playBattIcon
            playBattRow.addView(playBattIcon, LinearLayout.LayoutParams(
                dp(22), dp(12)).apply { leftMargin = dp(4) })
            playLayout.addView(playBattRow, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.END or Gravity.TOP).apply {
                rightMargin = dp(13); topMargin = dp(6)
            })
            // v2.0.20: headphone icon small
            // bottom-right badge with a green status dot
            val playIconWrap = FrameLayout(ctx)
            val playIcon = DeviceIllustrationView(ctx, type)
            playIconWrap.addView(playIcon, FrameLayout.LayoutParams(
                dp(16), dp(16), Gravity.CENTER))
            val playDot = View(ctx).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Palette.GREEN)
                    setStroke(dp(1), Color.BLACK)
                }
            }
            playIconWrap.addView(playDot, FrameLayout.LayoutParams(
                dp(6), dp(6), Gravity.END or Gravity.BOTTOM))
            playLayout.addView(playIconWrap, FrameLayout.LayoutParams(
                dp(20), dp(19),
                Gravity.END or Gravity.BOTTOM).apply {
                rightMargin = dp(9); bottomMargin = dp(4)
            })
            pill.addView(playLayout, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT))
            // v2.3.0 music live: real-time playback progress line
            val playProgress = ProgressLineView(ctx)
            playLayout.addView(playProgress, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, dp(3),
                Gravity.BOTTOM).apply {
                leftMargin = dp(46); rightMargin = dp(44)
                bottomMargin = dp(4)
            })
            // neon ring overlay (playing only, replaces groove)
            val neon = NeonBorderView(ctx).apply {
                cornerDp = 22f
                isClickable = false
            }
            capsuleNeon = neon
            pill.addView(neon, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT))
            // v2.2.0 specular top rim line
            pill.addView(View(ctx).apply {
                background = GradientDrawable(
                    GradientDrawable.Orientation.LEFT_RIGHT,
                    intArrayOf(Color.TRANSPARENT,
                        Color.argb(190, 255, 255, 255),
                        Color.argb(190, 191, 227, 255),
                        Color.TRANSPARENT))
                isClickable = false
            }, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, dp(1),
                Gravity.TOP).apply {
                leftMargin = dp(22); rightMargin = dp(22)
                topMargin = dp(1)
            })
            // v2.2.0 quick-alert badge (low / full battery)
            val alertBadge = TextView(ctx).apply {
                textSize = 9f
                setTextColor(Color.WHITE)
                typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(7), dp(2), dp(7), dp(2))
                alpha = 0f
                isClickable = false
            }
            pill.addView(alertBadge, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.END or Gravity.TOP).apply {
                rightMargin = dp(8); topMargin = dp(3)
            })
            val ripple = View(ctx).apply {
                background = GradientDrawable().apply {
                    cornerRadius = dp(22).toFloat()
                    setColor(Color.TRANSPARENT)
                    setStroke(dp(2), Color.argb(160, 255, 255, 255))
                }
                alpha = 0f
                isClickable = false
            }
            val wrap = FrameLayout(ctx).apply {
                addView(pill, FrameLayout.LayoutParams(
                    narrowW, narrowH,
                    Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
                    topMargin = margin
                })
                addView(ripple, FrameLayout.LayoutParams(
                    narrowW, narrowH,
                    Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
                    topMargin = margin
                })
            }
            fun capsuleRipple() {
                val lp = ripple.layoutParams
                lp.width = capsuleVisualW; lp.height = capsuleVisualH
                ripple.layoutParams = lp
                ripple.animate().cancel()
                ripple.alpha = 0.85f
                ripple.scaleX = 1f; ripple.scaleY = 1f
                ripple.animate().alpha(0f)
                    .scaleX(1.08f).scaleY(1.3f)
                    .setDuration(480)
                    .setInterpolator(Motion.easeOut).start()
            }
            val (prefWm, winType) =
                IslandAccessibilityService.islandWindow(ctx)
            val params = WindowManager.LayoutParams(
                narrowW + margin * 2, narrowH + margin * 2, winType,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                    WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = (anchor.cx - (narrowW + margin * 2) / 2)
                    .coerceIn(0, max(0, screenW - narrowW - margin * 2))
                y = anchor.top - margin
                if (Build.VERSION.SDK_INT >= 28)
                    layoutInDisplayCutoutMode =
                        if (Build.VERSION.SDK_INT >= 30)
                            WindowManager.LayoutParams
                                .LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                        else WindowManager.LayoutParams
                            .LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
            capsuleVisualW = narrowW
            capsuleVisualH = narrowH
            // size change: spring animate pill w/h, window resized
            // once at the switch so the anchor centre never moves
            fun setCapsuleSize(targetW: Int, targetH: Int) {
                if (capsuleView !== wrap) return
                val fromW = capsuleVisualW
                val fromH = capsuleVisualH
                if (fromW == targetW && fromH == targetH) return
                capsuleWidthAnim?.cancel()
                val growing = targetW > fromW || targetH > fromH
                fun resizeWindow(w: Int, h: Int) {
                    if (params.width >= screenW) {
                        // v2.1.9: swipe-expanded window; keep
                        // full width, re-centre pill on anchor
                        params.height = h + margin * 2
                        val lp = pill.layoutParams as
                            FrameLayout.LayoutParams
                        lp.leftMargin =
                            (anchor.cx - w / 2).coerceAtLeast(0)
                        pill.layoutParams = lp
                    } else {
                        params.width = w + margin * 2
                        params.height = h + margin * 2
                        params.x = (anchor.cx - params.width / 2)
                            .coerceIn(0,
                                max(0, screenW - params.width))
                    }
                    try {
                        capsuleWm?.updateViewLayout(wrap, params)
                    } catch (t: Throwable) {
                        noteIslandError(ctx, "capsule-resize", t)
                    }
                }
                if (growing) resizeWindow(targetW, targetH)
                capsuleWidthAnim = ValueAnimator.ofFloat(0f, 1f).apply {
                    duration = Motion.presetDuration(ctx,
                        if (growing) 540 else 480)
                    interpolator = Motion.presetSpring(ctx)
                    addUpdateListener {
                        val f = it.animatedValue as Float
                        val w = (fromW + (targetW - fromW) * f).toInt()
                            .coerceIn(dp(110), wideW + dp(8))
                        val h = (fromH + (targetH - fromH) * f).toInt()
                            .coerceIn(dp(34), playH + dp(6))
                        capsuleVisualW = w
                        capsuleVisualH = h
                        val lp = pill.layoutParams
                        lp.width = w; lp.height = h
                        pill.layoutParams = lp
                        // v2.3.0 liquid bulge mid-morph: the
                        // capsule swells sideways and squashes
                        // vertically like a gel drop, then
                        // settles; corner radius tracks height
                        val bulge = kotlin.math.sin(
                            f.coerceIn(0f, 1f) * Math.PI).toFloat()
                        pill.scaleX = 1f + 0.035f * bulge
                        pill.scaleY = 1f - 0.05f * bulge
                        try {
                            capsuleBg?.cornerRadius = h / 2f
                        } catch (t: Throwable) { /* cosmetic */ }
                    }
                    addListener(object :
                        android.animation.AnimatorListenerAdapter() {
                        private var cancelled = false
                        override fun onAnimationCancel(
                            a: android.animation.Animator) {
                            cancelled = true
                        }
                        override fun onAnimationEnd(
                            a: android.animation.Animator) {
                            if (cancelled) return
                            capsuleVisualW = targetW
                            capsuleVisualH = targetH
                            pill.scaleX = 1f; pill.scaleY = 1f
                            try {
                                capsuleBg?.cornerRadius =
                                    targetH / 2f
                            } catch (t: Throwable) { /* cosmetic */ }
                            val lp = pill.layoutParams
                            lp.width = targetW; lp.height = targetH
                            pill.layoutParams = lp
                            if (!growing) resizeWindow(targetW, targetH)
                        }
                    })
                    start()
                }
            }
            var lastCapTitle: String? = null
            fun syncCapsuleNp(info: NowPlaying.Info?) {
                if (gen != capsuleGen || capsuleView !== wrap) return
                val playing = info?.playing == true
                val wasPlaying = capsulePlaying
                capsulePlaying = playing
                if (playing && info != null) {
                    // scheme C: cover left, lyric centred whole,
                    // battery top-right, icon hidden, neon ring on
                    val main = info.lyric.ifBlank { info.title }
                    val subText = when {
                        info.lyric.isNotBlank() &&
                            info.lyricNext.isNotBlank() -> info.lyricNext
                        info.artist.isNotBlank() -> info.artist
                        else -> info.title
                    }
                    if (lyric.text?.toString() != main) {
                        // v2.2.0 lyric line slides up into place
                        if (wasPlaying) {
                            lyric.translationY = dp(10).toFloat()
                            lyric.alpha = 0.15f
                            lyric.scaleX = 0.94f; lyric.scaleY = 0.94f
                            lyric.animate().translationY(0f).alpha(1f)
                                .scaleX(1f).scaleY(1f)
                                .setDuration(400)
                                .setInterpolator(Motion.springSoft).start()
                            sub.translationY = dp(7).toFloat()
                            sub.alpha = 0.3f
                            sub.animate().translationY(0f).alpha(1f)
                                .setDuration(420)
                                .setStartDelay(55)
                                .setInterpolator(Motion.springSoft).start()
                        }
                        lyric.text = main
                        lyric.isSelected = true
                        // shrink long lines to fit whole; marquee
                        // only as the last resort
                        lyric.textSize = when {
                            main.length <= 12 -> 13f
                            main.length <= 18 -> 12f
                            main.length <= 24 -> 10.5f
                            else -> 9.5f
                        }
                    }
                    if (sub.text?.toString() != subText) sub.text = subText
                    val newTrack = lastCapTitle != null &&
                        lastCapTitle != info.title
                    lastCapTitle = info.title
                    if (info.art != null) cover.setImageBitmap(info.art)
                    else cover.setImageDrawable(null)
                    if (newTrack && wasPlaying) {
                        cover.rotationY = -90f
                        cover.animate().rotationY(0f)
                            .setDuration(460)
                            .setInterpolator(Motion.springSoft)
                            .start()
                    }
                    if (!wasPlaying) {
                        batt.text = battText
                        try { (dot.background as? GradientDrawable)
                            ?.setColor(Palette.GREEN) }
                        catch (t: Throwable) {}
                        playIconWrap.scaleX = 0.4f
                        playIconWrap.scaleY = 0.4f
                        playIconWrap.rotation = -18f
                        playIconWrap.animate().scaleX(1f).scaleY(1f)
                            .rotation(0f).setStartDelay(160)
                            .setDuration(420)
                            .setInterpolator(Motion.springSoft).start()
                        playLayout.visibility = View.VISIBLE
                        playLayout.animate().cancel()
                        playLayout.scaleX = 0.94f
                        playLayout.scaleY = 0.94f
                        playLayout.translationY = dp(4).toFloat()
                        playLayout.animate().alpha(1f)
                            .scaleX(1f).scaleY(1f).translationY(0f)
                            .setDuration(420)
                            .setInterpolator(Motion.springSoft).start()
                        normalRow.animate().cancel()
                        normalRow.animate().alpha(0f)
                            .scaleX(0.92f).scaleY(0.92f)
                            .translationY(-dp(3).toFloat())
                            .setDuration(240)
                            .withEndAction {
                                if (capsulePlaying)
                                    normalRow.visibility = View.GONE
                            }.start()
                    }
                    neon.setActive(true)
                    if (info.durationMs > 0 && info.positionMs >= 0)
                        playProgress.animateTo(
                            info.positionMs.toFloat() / info.durationMs,
                            true)
                    setCapsuleSize(wideW, playH)
                } else if (wasPlaying) {
                    // v2.3.0 paused live capsule: small capsule
                    // shows 已暂停 for a while (scheduleCapsuleHide)
                    neon.setActive(false)
                    playProgress.stopNow()
                    batt.text = "⏸ 已暂停"
                    try { (dot.background as? GradientDrawable)
                        ?.setColor(Color.parseColor("#FFD166")) }
                    catch (t: Throwable) {}
                    normalRow.visibility = View.VISIBLE
                    normalRow.animate().cancel()
                    normalRow.scaleX = 0.92f; normalRow.scaleY = 0.92f
                    normalRow.translationY = -dp(3).toFloat()
                    normalRow.animate().alpha(1f)
                        .scaleX(1f).scaleY(1f).translationY(0f)
                        .setDuration(400)
                        .setInterpolator(Motion.springSoft).start()
                    playLayout.animate().cancel()
                    playLayout.animate().alpha(0f)
                        .scaleX(0.94f).scaleY(0.94f)
                        .translationY(dp(4).toFloat())
                        .setDuration(280)
                        .withEndAction {
                            if (!capsulePlaying)
                                playLayout.visibility = View.GONE
                        }.start()
                    setCapsuleSize(narrowW, narrowH)
                }
                // v2.3.0 priority fix: schedule hide ONLY on
                // transitions. The 1s ticker re-syncs constantly;
                // rescheduling on every sync kept the connect
                // capsule up forever, covering live activities.
                when {
                    playing -> cancelCapsuleHide()
                    wasPlaying -> {
                        // paused capsule ~12s, but queued live
                        // yields it within a second (see
                        // LiveActivity) so live shows on pause
                        scheduleCapsuleHide(ctx, 12000)
                        handler.postDelayed({
                            try { LiveActivity.refreshExternal(ctx) }
                            catch (t: Throwable) {}
                        }, 650)
                    }
                    // initial connect sync: the 4s auto-hide
                    // scheduled at show time stands
                }
            }
            // v2.1.9 gestures: tap toggles the bottom card;
            // swipe LEFT / RIGHT / UP closes the capsule
            // (follow + fade + tilt, fling velocity counts);
            // swipe down (re)shows the bottom card. Playing
            // capsule behaves the same. Window widens once
            // on touch-down so horizontal follow is not
            // clipped, restores on release.
            var downX = 0f
            var downY = 0f
            var downTime = 0L
            var lastX = 0f
            var lastY = 0f
            var lastT = 0L
            var velX = 0f // px per ms, smoothed
            var velY = 0f
            var swipeExpanded = false
            fun expandForSwipe() {
                if (swipeExpanded) return
                swipeExpanded = true
                try {
                    params.width = screenW
                    params.x = 0
                    val lp = pill.layoutParams as
                        FrameLayout.LayoutParams
                    lp.gravity = Gravity.TOP or Gravity.START
                    lp.leftMargin =
                        (anchor.cx - capsuleVisualW / 2)
                            .coerceAtLeast(0)
                    pill.layoutParams = lp
                    capsuleWm?.updateViewLayout(wrap, params)
                } catch (t: Throwable) {
                    noteIslandError(ctx, "capsule-swipe-expand", t)
                }
            }
            fun restoreAfterSwipe() {
                if (!swipeExpanded) return
                swipeExpanded = false
                try {
                    params.width = capsuleVisualW + margin * 2
                    params.height = capsuleVisualH + margin * 2
                    params.x = (anchor.cx - params.width / 2)
                        .coerceIn(0, max(0, screenW - params.width))
                    val lp = pill.layoutParams as
                        FrameLayout.LayoutParams
                    lp.gravity = Gravity.TOP or
                        Gravity.CENTER_HORIZONTAL
                    lp.leftMargin = 0
                    pill.layoutParams = lp
                    capsuleWm?.updateViewLayout(wrap, params)
                } catch (t: Throwable) {
                    noteIslandError(ctx, "capsule-swipe-restore", t)
                }
            }
            fun dragGlow(progress: Float) {
                // free-play: rim brightens violet as the
                // capsule is dragged toward dismissal
                try {
                    val a = (46 + 170 * progress).toInt()
                        .coerceIn(46, 216)
                    capsuleBg?.setStroke(dp(1),
                        Color.argb(a, 167, 139, 250))
                } catch (t: Throwable) { /* cosmetic only */ }
            }
            fun springBack() {
                dragGlow(0f)
                pill.animate().translationX(0f).translationY(0f)
                    .rotation(0f).alpha(1f)
                    .scaleX(1f).scaleY(1f)
                    .setDuration(Motion.presetDuration(ctx, 460))
                    .setInterpolator(Motion.presetSpring(ctx))
                    .withEndAction { restoreAfterSwipe() }
                    .start()
            }
            pill.setOnTouchListener { _, e ->
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        downX = e.rawX; downY = e.rawY
                        lastX = e.rawX; lastY = e.rawY
                        lastT = e.eventTime
                        downTime = e.eventTime
                        velX = 0f; velY = 0f
                        expandForSwipe()
                        pill.animate().cancel()
                        pill.animate().scaleX(0.97f).scaleY(0.97f)
                            .setDuration(130)
                            .setInterpolator(Motion.easeOut).start()
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dt = (e.eventTime - lastT)
                            .coerceAtLeast(1)
                        velX = velX * 0.6f +
                            (e.rawX - lastX) / dt * 0.4f
                        velY = velY * 0.6f +
                            (e.rawY - lastY) / dt * 0.4f
                        lastX = e.rawX; lastY = e.rawY
                        lastT = e.eventTime
                        val dx = e.rawX - downX
                        val dy = e.rawY - downY
                        val adx = kotlin.math.abs(dx)
                        val ady = kotlin.math.abs(dy)
                        when {
                            // horizontal: close drag
                            adx > ady * 1.15f -> {
                                pill.translationX = dx.coerceIn(
                                    -dp(150).toFloat(),
                                    dp(150).toFloat())
                                pill.translationY = dy * 0.25f
                                pill.rotation =
                                    (dx / dp(28)).coerceIn(-5f, 5f)
                                val prog = (adx / dp(130))
                                    .coerceIn(0f, 1f)
                                pill.alpha = 1f - 0.55f * prog
                                val s = 0.97f - 0.10f * prog
                                pill.scaleX = s; pill.scaleY = s
                                dragGlow(prog)
                            }
                            // up: close drag
                            dy < 0 -> {
                                pill.translationY = dy.coerceIn(
                                    -dp(52).toFloat(), 0f)
                                pill.translationX = dx * 0.3f
                                pill.rotation =
                                    (dx / dp(40)).coerceIn(-3f, 3f)
                                val prog = (-dy / dp(70))
                                    .coerceIn(0f, 1f)
                                pill.alpha = 1f - 0.6f * prog
                                val s = 0.97f - 0.08f * prog
                                pill.scaleX = s; pill.scaleY = s
                                dragGlow(prog)
                            }
                            // down: summon-card stretch
                            else -> {
                                pill.translationY = dy.coerceIn(
                                    0f, dp(30).toFloat())
                                pill.translationX = dx * 0.2f
                                pill.rotation = 0f
                                pill.alpha = 1f
                                val stretch = 1f +
                                    (dy / dp(300))
                                        .coerceAtMost(0.08f)
                                pill.scaleX = 0.97f * stretch
                                pill.scaleY = 0.97f * stretch
                                dragGlow(0f)
                            }
                        }
                        true
                    }
                    MotionEvent.ACTION_UP,
                    MotionEvent.ACTION_CANCEL -> {
                        val dx = e.rawX - downX
                        val dy = e.rawY - downY
                        val adx = kotlin.math.abs(dx)
                        val ady = kotlin.math.abs(dy)
                        val cancelled =
                            e.actionMasked ==
                                MotionEvent.ACTION_CANCEL
                        val horizClose = !cancelled &&
                            adx > ady * 1.15f &&
                            (adx > dp(56) ||
                                (adx > dp(26) &&
                                    kotlin.math.abs(velX) > 0.55f &&
                                    (velX > 0) == (dx > 0)))
                        val upClose = !cancelled &&
                            ady >= adx * 0.85f &&
                            (dy < -dp(28) ||
                                (dy < -dp(14) && velY < -0.55f))
                        when {
                            horizClose -> {
                                dragGlow(0f)
                                closeCapsule(ctx,
                                    exitX = if (dx > 0) 190f
                                        else -190f,
                                    exitY = pill.translationY /
                                        ctx.resources
                                            .displayMetrics.density)
                            }
                            upClose -> {
                                dragGlow(0f)
                                closeCapsule(ctx,
                                    exitX = pill.translationX /
                                        ctx.resources
                                            .displayMetrics.density,
                                    exitY = -64f)
                            }
                            !cancelled && dy > dp(20) &&
                                ady > adx -> {
                                restoreAfterSwipe()
                                dragGlow(0f)
                                capsuleRipple()
                                pill.animate()
                                    .translationX(0f).rotation(0f)
                                    .alpha(1f)
                                    .scaleX(1f).scaleY(1f)
                                    .translationY(-dp(7).toFloat())
                                    .setDuration(180)
                                    .setInterpolator(Motion.easeOut)
                                    .withEndAction {
                                        pill.animate()
                                            .translationY(0f)
                                            .setDuration(380)
                                            .setInterpolator(
                                                Motion.springBouncy)
                                            .start()
                                    }.start()
                                lastShow?.invoke()
                            }
                            // tap: small movement + short
                            // press only (anti-mis-touch)
                            !cancelled &&
                                adx < dp(12) && ady < dp(12) &&
                                e.eventTime - downTime < 400 -> {
                                restoreAfterSwipe()
                                dragGlow(0f)
                                capsuleRipple()
                                val card = view
                                if (showing && card != null) {
                                    pill.animate()
                                        .translationX(0f)
                                        .translationY(0f)
                                        .rotation(0f).alpha(1f)
                                        .scaleX(1f).scaleY(1f)
                                        .setDuration(420)
                                        .setInterpolator(
                                            Motion.springBouncy)
                                        .start()
                                    animateOut(ctx, card)
                                } else {
                                    pill.animate()
                                        .translationX(0f)
                                        .rotation(0f).alpha(1f)
                                        .scaleX(1f).scaleY(1f)
                                        .translationY(-dp(7).toFloat())
                                        .setDuration(180)
                                        .setInterpolator(Motion.easeOut)
                                        .withEndAction {
                                            pill.animate()
                                                .translationY(0f)
                                                .setDuration(380)
                                                .setInterpolator(
                                                    Motion.springBouncy)
                                                .start()
                                        }.start()
                                    lastShow?.invoke()
                                }
                            }
                            else -> springBack()
                        }
                        true
                    }
                    else -> false
                }
            }
            pill.alpha = 0f
            pill.scaleX = 0.6f; pill.scaleY = 0.6f
            pill.translationY = -dp(10).toFloat()
            val addedWm = addIslandWindow(ctx, wrap, params, prefWm)
                ?: return
            capsuleView = wrap
            capsulePill = pill
            capsuleWm = addedWm
            capsuleDisconnect = false
            capsuleShownAtMs = System.currentTimeMillis()
            capsuleParams = params
            pill.animate().alpha(1f).translationY(0f)
                .scaleX(1f).scaleY(1f)
                .setDuration(Motion.presetDuration(ctx, 560))
                .setInterpolator(Motion.presetSpring(ctx)).start()
            // v2.2.0 bluetooth/device icon slides INTO capsule
            capIcon.translationX = -dp(30).toFloat()
            capIcon.alpha = 0f
            capIcon.animate().translationX(0f).alpha(1f)
                .setStartDelay(70)
                .setDuration(Motion.presetDuration(ctx, 520))
                .setInterpolator(Motion.presetSpring(ctx)).start()
            Motion.popIn(capIcon, delayMs = 90, fromScale = 0.4f,
                durationMs = 540, fromRotation = -18f)
            Motion.popIn(dot, delayMs = 230, fromScale = 0.2f,
                durationMs = 460)
            Motion.pulseLoop(dot, minAlpha = 0.45f, maxScale = 1.5f,
                periodMs = 1100, startDelayMs = 700)
            Motion.breatheLoop(capIcon, 1f, 1.09f,
                periodMs = 2600, startDelayMs = 750)
            Motion.swayLoop(capIcon, ampDeg = 3.2f,
                periodMs = 3200, startDelayMs = 750)
            Motion.breatheLoop(cover, 1f, 1.05f,
                periodMs = 2800, startDelayMs = 400)
            if (battery in 0..100) {
                batt.text = "0%"
                playBatt.text = "0%"
                capsuleRollBattery(battery, 0, delayMs = 140)
            } else {
                capsuleBatteryValue = -1
                refreshCapsuleGlow()
            }
            val lowBatt = battery in 0..Prefs.lowBattThreshold(ctx) &&
                Prefs.lowBattThreshold(ctx) > 0
            capsuleGlowFlash(
                if (lowBatt) Color.parseColor("#FF5A5A")
                else Color.parseColor("#8B7CFF"),
                delayMs = 200, peakAlpha = 210)
            if (Prefs.quickAlerts(ctx) &&
                (lowBatt || battery >= 95)) {
                alertBadge.text = if (lowBatt) "电量低" else "已充满"
                alertBadge.background = GradientDrawable().apply {
                    cornerRadius = dp(9).toFloat()
                    setColor(if (lowBatt)
                        Color.parseColor("#E5484D")
                        else Color.parseColor("#30A46C"))
                }
                alertBadge.scaleX = 0.3f; alertBadge.scaleY = 0.3f
                alertBadge.rotation = -8f
                alertBadge.animate().alpha(1f).scaleX(1f).scaleY(1f)
                    .rotation(0f)
                    .setStartDelay(420)
                    .setDuration(Motion.presetDuration(ctx, 460))
                    .setInterpolator(Motion.presetSpring(ctx))
                    .withEndAction {
                        // v2.3.0 exit shrinks away, not just fades
                        alertBadge.animate().alpha(0f)
                            .scaleX(0.55f).scaleY(0.55f)
                            .translationY(-dp(4).toFloat())
                            .setStartDelay(1900).setDuration(340)
                            .setInterpolator(Motion.easeIn)
                            .start()
                    }.start()
            }
            scheduleCapsuleHide(ctx)
            if (Prefs.nowPlaying(ctx) && NowPlaying.hasPermission(ctx)) {
                syncCapsuleNp(
                    NowPlaying.info(NowPlaying.activeController(ctx)))
                val watcher = NowPlaying.Watcher(ctx) { _, info ->
                    syncCapsuleNp(info)
                }
                capsuleWatcher = watcher
                watcher.start()
                val ticker = object : Runnable {
                    override fun run() {
                        if (capsuleWatcher !== watcher) return
                        watcher.refresh()
                        handler.postDelayed(this, 1000)
                    }
                }
                capsuleTicker = ticker
                handler.postDelayed(ticker, 1000)
            }
        } catch (t: Throwable) {
            noteIslandError(ctx, "capsule", t)
            try { closeCapsule(ctx, immediate = true) }
            catch (e: Throwable) { /* already gone */ }
        }
    }

    // ---- island position preview / drag positioning ----
    // v2.0.12: fixed full-width window (accessibility layer when
    // enabled, above the status bar); the capsule moves by
    // translation inside it — slider ticks and drag moves never
    // call updateViewLayout.
    private var previewView: View? = null
    private var previewCapsule: View? = null
    private var previewWm: WindowManager? = null
    private var previewHide: Runnable? = null
    private var previewDraggable = false

    private fun closeIslandPreview(context: Context,
                                   immediate: Boolean = false) {
        previewHide?.let { handler.removeCallbacks(it) }
        previewHide = null
        val v = previewView ?: return
        val capsule = previewCapsule
        val wm = previewWm
        previewView = null
        previewCapsule = null
        previewWm = null
        previewDraggable = false
        Motion.cancelTree(v)
        if (immediate) {
            // v2.0.14: a real popup is taking over — the preview
            // capsule must vanish NOW, not fade over the island
            try {
                (wm ?: context.applicationContext
                    .getSystemService(Context.WINDOW_SERVICE)
                    as WindowManager).removeViewImmediate(v)
            } catch (t: Throwable) { /* already gone */ }
            return
        }
        (capsule ?: v).animate().cancel()
        (capsule ?: v).animate().alpha(0f).scaleX(0.85f).scaleY(0.85f)
            .setDuration(240).setInterpolator(Motion.easeIn)
            .withEndAction {
                try {
                    (wm ?: context.applicationContext
                        .getSystemService(Context.WINDOW_SERVICE)
                        as WindowManager).removeView(v)
                } catch (t: Throwable) { /* already gone */ }
            }.start()
    }

    /**
     * Show the island capsule at its current anchor for position
     * tuning. Non-draggable = live preview while settings sliders
     * move (touch-transparent, auto-hides). Draggable = drag the
     * capsule onto the punch hole, release to save the offset;
     * tapping outside the capsule cancels.
     */
    fun previewIslandPosition(context: Context, draggable: Boolean) {
        ensureOrientationWatcher(context)
        if (isLandscape(context)) {
            // v2.0.21: position preview is island too — hidden
            // in landscape (tune position in portrait).
            islandLandscape = true
            handler.post {
                try { closeIslandPreview(context.applicationContext) }
                catch (t: Throwable) {}
            }
            return
        }
        if (!canShow(context) &&
            !IslandAccessibilityService.isActive()) return
        handler.post {
          try {
            islandGen++
            val ctx = context.applicationContext
            closeCapsule(ctx, immediate = true, notifyLive = false)
            val density = ctx.resources.displayMetrics.density
            fun dp(v: Int) = (v * density).toInt()
            val capsuleH = dp(40)
            val anchor = IslandAnchor.resolve(ctx, capsuleH)
            val screenW = ctx.resources.displayMetrics.widthPixels
            val screenH = ctx.resources.displayMetrics.heightPixels
            val capW = if (draggable) dp(238) else dp(196)
            val (wm, winType) =
                IslandAccessibilityService.islandWindow(ctx)

            // live preview already up: just translate + reset timer
            val existing = previewView
            val existingCapsule = previewCapsule
            if (existing != null && existingCapsule != null &&
                !draggable && !previewDraggable) {
                existingCapsule.translationX =
                    (anchor.cx - capW / 2).toFloat()
                existingCapsule.translationY = anchor.top.toFloat()
                previewHide?.let { handler.removeCallbacks(it) }
                val r = Runnable { closeIslandPreview(ctx) }
                previewHide = r
                handler.postDelayed(r, 2200)
                return@post
            }
            if (existing != null) closeIslandPreview(ctx)

            val capsule = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                setPadding(dp(14), 0, dp(14), 0)
                elevation = dp(10).toFloat()
                background = GradientDrawable().apply {
                    cornerRadius = dp(20).toFloat()
                    setColor(Color.BLACK)
                    setStroke(dp(1), Color.argb(90, 255, 255, 255))
                }
            }
            capsule.addView(
                DeviceIllustrationView(ctx, DeviceType.OVER_EAR),
                LinearLayout.LayoutParams(dp(24), dp(24)))
            val dot = View(ctx).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Palette.GREEN)
                }
            }
            capsule.addView(dot, LinearLayout.LayoutParams(dp(7), dp(7))
                .apply { leftMargin = dp(7) })
            capsule.addView(TextView(ctx).apply {
                text = if (draggable) "拖动我对准挖孔，松手保存"
                    else "灵动岛位置预览"
                textSize = 13f
                setTextColor(Color.WHITE)
                typeface = Typeface.create(
                    "sans-serif-medium", Typeface.NORMAL)
                maxLines = 1
            }, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                leftMargin = dp(7) })
            // window tall enough for the full slider range
            // (baseTop + 160dp offset + capsule + shadow margin)
            val winH = min(screenH,
                anchor.baseTop + dp(160) + capsuleH + dp(24))
                .coerceAtLeast(capsuleH + dp(24))
            val wrap = FrameLayout(ctx).apply {
                addView(capsule, FrameLayout.LayoutParams(
                    capW, capsuleH, Gravity.TOP or Gravity.START))
            }
            capsule.translationX = (anchor.cx - capW / 2).toFloat()
            capsule.translationY = anchor.top.toFloat()
            val params = WindowManager.LayoutParams(
                screenW, winH, winType,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                    WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED or
                    if (draggable) 0
                    else WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = 0; y = 0
                if (Build.VERSION.SDK_INT >= 28)
                    layoutInDisplayCutoutMode =
                        if (Build.VERSION.SDK_INT >= 30)
                            WindowManager.LayoutParams
                                .LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                        else WindowManager.LayoutParams
                            .LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
            capsule.alpha = 0f
            capsule.scaleX = 0.8f; capsule.scaleY = 0.8f
            val addedWm = addIslandWindow(ctx, wrap, params, wm)
                ?: return@post
            previewView = wrap
            previewCapsule = capsule
            previewWm = addedWm
            previewDraggable = draggable
            Motion.pulseLoop(dot, minAlpha = 0.45f, maxScale = 1.5f,
                periodMs = 1100)
            capsule.animate().alpha(1f).scaleX(1f).scaleY(1f)
                .setDuration(420)
                .setInterpolator(Motion.springBouncy).start()

            if (draggable) {
                var downRawX = 0f; var downRawY = 0f
                var startCx = anchor.cx; var startTop = anchor.top
                var curCx = anchor.cx; var curTop = anchor.top
                capsule.setOnTouchListener { _, e ->
                    when (e.actionMasked) {
                        MotionEvent.ACTION_DOWN -> {
                            previewHide?.let { handler.removeCallbacks(it) }
                            downRawX = e.rawX; downRawY = e.rawY
                            startCx = curCx; startTop = curTop
                            capsule.animate().scaleX(1.04f).scaleY(1.04f)
                                .setDuration(160)
                                .setInterpolator(Motion.easeOut).start()
                            true
                        }
                        MotionEvent.ACTION_MOVE -> {
                            curCx = (startCx + (e.rawX - downRawX).toInt())
                                .coerceIn(dp(36), screenW - dp(36))
                            curTop = (startTop + (e.rawY - downRawY).toInt())
                                .coerceIn(dp(2), screenH - dp(96))
                            capsule.translationX =
                                (curCx - capW / 2).toFloat()
                            capsule.translationY = curTop.toFloat()
                            true
                        }
                        MotionEvent.ACTION_UP,
                        MotionEvent.ACTION_CANCEL -> {
                            val offX = ((curCx - anchor.baseCx) / density)
                                .toInt()
                            val offY = ((curTop - anchor.baseTop) / density)
                                .toInt()
                            Prefs.setIslandOffset(ctx, offX, offY)
                            Toast.makeText(ctx,
                                "灵动岛位置已保存（横 $offX dp，纵 $offY dp）",
                                Toast.LENGTH_SHORT).show()
                            closeIslandPreview(ctx)
                            true
                        }
                        else -> false
                    }
                }
                // tap outside the capsule cancels positioning
                wrap.setOnTouchListener { _, e ->
                    if (e.actionMasked == MotionEvent.ACTION_DOWN)
                        closeIslandPreview(ctx)
                    true
                }
                val r = Runnable { closeIslandPreview(ctx) }
                previewHide = r
                handler.postDelayed(r, 20000)
            } else {
                val r = Runnable { closeIslandPreview(ctx) }
                previewHide = r
                handler.postDelayed(r, 2200)
            }
          } catch (t: Throwable) {
            noteIslandError(context, "preview", t)
            try { closeIslandPreview(context) } catch (e: Throwable) {}
          }
        }
    }

    private fun animateOut(context: Context, v: View, flingVelocity: Float = 0f) {
        if (exitingView === v) return // already leaving; don't restart
        exitingView = v
        dismissRunnable?.let { handler.removeCallbacks(it) }
        val windowView = view ?: v
        // v2.0.3: cancel entrance/swipe animation first so exit
        // starts from the current transform (no jump), then a
        // shorter ease-in exit (210ms, was 260ms default curve).
        v.animate().cancel()
        // v2.0.4: disconnect card exits with a slight sink+tilt;
        // connect card keeps the decisive ease-in drop
        // v2.0.7: a hard fling exits faster and travels further,
        // so the card leaves at the speed the finger gave it
        val flingF = (flingVelocity / 2600f).coerceIn(0f, 1f)
        v.animate().alpha(0f)
            .translationY(max(v.translationY,
                v.height.toFloat() *
                    (if (exitSink) 0.75f else 0.55f + 0.35f * flingF)))
            .scaleX(if (exitSink) 0.90f else 0.945f)
            .scaleY(if (exitSink) 0.90f else 0.935f)
            .rotation(if (exitSink) -2.8f else v.rotation - 1.3f)
            .setDuration(
                if (exitSink) 360
                else (260 - 110 * flingF).toLong().coerceAtLeast(140))
            .setInterpolator(Motion.easeIn)
            .withEndAction {
                if (exitingView === v) exitingView = null
                remove(context, windowView)
            }
            .start()
    }

    private fun dismissNow(context: Context) {
        dismissRunnable?.let { handler.removeCallbacks(it) }
        view?.let { remove(context, it) }
    }

    /** Small bottom card shown on disconnect, auto-dismiss 2.5s. */
    fun showDisconnected(context: Context, deviceName: String) {
        handler.post { stopPlaybackAutoShow() }
        if ((!canShow(context) && !(Prefs.dynamicIsland(context) &&
                IslandAccessibilityService.isActive())) ||
            !Prefs.disconnectFeedback(context)) return
        handler.post {
          try {
            // v2.0.19: capture the live capsule so disconnect can
            // shrink from its exact size (playing 276x47 included)
            // instead of jump-cutting to the disconnect capsule
            val prevCapW = capsuleVisualW
            val prevCapH = capsuleVisualH
            val prevPlaying = capsulePlaying
            val hadCapsule = capsuleView != null && prevCapW > 0
            dismissNow(context)
            LiveActivity.onEarbudCapsuleShown(
                context.applicationContext)
            closeCapsule(context, immediate = true,
                notifyLive = false)
            // v2.0.16: disconnect shows as a top island capsule
            // (✕ + name + 已断开) that shrinks away, island mode only
            // v2.0.21: in landscape no island at all, so the
            // disconnect feedback falls back to the bottom card
            // below (bottom popup behaviour unchanged).
            ensureOrientationWatcher(context)
            if (Prefs.dynamicIsland(context) &&
                !isLandscape(context)) {
                val ctx = context.applicationContext
                appCtx = ctx
                val (wm, winType) =
                    IslandAccessibilityService.islandWindow(ctx)
                val density = ctx.resources.displayMetrics.density
                fun dp(v: Int) = (v * density).toInt()
                val anchor = IslandAnchor.resolve(ctx, dp(40))
                val discBg = GradientDrawable().apply {
                    cornerRadius = dp(20).toFloat()
                    setColor(Color.BLACK)
                    setStroke(dp(1), Color.argb(46, 255, 255, 255))
                }
                val capsule = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER
                    setPadding(dp(16), 0, dp(16), 0)
                    elevation = dp(10).toFloat()
                    background = discBg
                }
                val discIcon = DeviceIllustrationView(ctx, DeviceType.OVER_EAR)
                    .apply {
                        val cm = android.graphics.ColorMatrix()
                            .apply { setSaturation(0f) }
                        setLayerType(View.LAYER_TYPE_HARDWARE,
                            android.graphics.Paint().apply {
                                colorFilter =
                                    android.graphics.ColorMatrixColorFilter(cm)
                            })
                        alpha = 0.8f
                    }
                capsule.addView(discIcon,
                    LinearLayout.LayoutParams(dp(24), dp(24)))
                val discX = TextView(ctx).apply {
                    text = "✕"
                    textSize = 14f
                    setTextColor(Color.parseColor("#FF8A8A"))
                    typeface = Typeface.DEFAULT_BOLD
                }
                capsule.addView(discX, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    leftMargin = dp(8) })
                capsule.addView(TextView(ctx).apply {
                    text = "$deviceName 已断开"
                    textSize = 13f
                    setTextColor(Color.WHITE)
                    typeface = Typeface.create(
                        "sans-serif-medium", Typeface.NORMAL)
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                }, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    leftMargin = dp(7) })
                // v2.2.0 unified non-playing capsule size
                val capW = dp(188).coerceAtMost(
                    ctx.resources.displayMetrics.widthPixels - dp(48))
                // window must fit the previous (possibly playing)
                // capsule size so the shrink is never clipped
                val winW = max(capW, if (hadCapsule) prevCapW else 0) + dp(24)
                val winH = max(dp(40), if (hadCapsule) prevCapH else 0) + dp(24)
                val params = WindowManager.LayoutParams(
                    winW, winH, winType,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                        WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                        WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
                    PixelFormat.TRANSLUCENT
                ).apply {
                    // disconnect capsule at the island anchor,
                    // above the status bar when accessibility is on
                    gravity = Gravity.TOP or Gravity.START
                    x = (anchor.cx - winW / 2).coerceIn(0,
                        max(0, ctx.resources.displayMetrics.widthPixels -
                            winW))
                    y = anchor.top - dp(12)
                    if (Build.VERSION.SDK_INT >= 28)
                        layoutInDisplayCutoutMode =
                            if (Build.VERSION.SDK_INT >= 30)
                                WindowManager.LayoutParams
                                    .LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                            else WindowManager.LayoutParams
                                .LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
                // v2.0.12: fixed-size capsule; entrance/exit are
                // scale transforms, never per-frame layout width
                // neon overlay carries over from the playing
                // capsule, then extinguishes; red border flashes
                val discNeon = NeonBorderView(ctx).apply {
                    cornerDp = 20f; isClickable = false
                }
                val discWrap = FrameLayout(ctx).apply {
                    addView(capsule, FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.MATCH_PARENT))
                    addView(discNeon, FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.MATCH_PARENT))
                }
                val wrap = FrameLayout(ctx).apply {
                    addView(discWrap, FrameLayout.LayoutParams(
                        capW, dp(40),
                        Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
                        topMargin = dp(12)
                    })
                }
                if (hadCapsule) {
                    // start exactly where the live capsule was:
                    // cover/lyric are gone, content fades in while
                    // the shell elastically shrinks to disconnect size
                    discWrap.alpha = 1f
                    discWrap.scaleX = prevCapW.toFloat() / capW
                    discWrap.scaleY = prevCapH.toFloat() / dp(40)
                    capsule.alpha = 0f
                } else {
                    discWrap.alpha = 0f
                    discWrap.scaleX = dp(96).toFloat() / capW
                    discWrap.scaleY = 0.72f
                    discWrap.translationY = -dp(10).toFloat()
                }
                val addedWm = addIslandWindow(ctx, wrap, params, wm)
                    ?: return@post
                capsuleView = wrap
                capsulePill = capsule
                capsuleWm = addedWm
                capsuleParams = params
                capsuleDisconnect = true
                capsuleShownAtMs = System.currentTimeMillis()
                currentAddress = null
                fun closeDisc(exitX: Float = 0f,
                              exitY: Float = -12f) {
                    if (capsuleView !== wrap) return
                    discWrap.animate().alpha(0f)
                        .translationX(discWrap.translationX +
                            exitX * ctx.resources
                                .displayMetrics.density)
                        .translationY(discWrap.translationY +
                            exitY * ctx.resources
                                .displayMetrics.density)
                        .scaleX(dp(76).toFloat() / capW).scaleY(0.82f)
                        .setDuration(300)
                        .setInterpolator(Motion.easeIn)
                        .withEndAction {
                            closeCapsule(ctx, immediate = true)
                        }.start()
                }
                // v2.1.9: disconnect capsule also closes by
                // left / right / up swipe, tap still closes
                var dDownX = 0f; var dDownY = 0f
                var dDownT = 0L
                discWrap.setOnTouchListener { _, e ->
                    when (e.actionMasked) {
                        MotionEvent.ACTION_DOWN -> {
                            dDownX = e.rawX; dDownY = e.rawY
                            dDownT = e.eventTime
                            discWrap.animate().cancel()
                            true
                        }
                        MotionEvent.ACTION_MOVE -> {
                            val dx = e.rawX - dDownX
                            val dy = e.rawY - dDownY
                            if (kotlin.math.abs(dx) >
                                kotlin.math.abs(dy)) {
                                discWrap.translationX =
                                    dx.coerceIn(-dp(90).toFloat(),
                                        dp(90).toFloat())
                                discWrap.translationY = dy * 0.25f
                                discWrap.alpha = 1f - 0.5f *
                                    (kotlin.math.abs(dx) / dp(110))
                                        .coerceIn(0f, 1f)
                            } else if (dy < 0) {
                                discWrap.translationY =
                                    dy.coerceIn(-dp(44).toFloat(),
                                        0f)
                                discWrap.alpha = 1f - 0.55f *
                                    (-dy / dp(60)).coerceIn(0f, 1f)
                            }
                            true
                        }
                        MotionEvent.ACTION_UP,
                        MotionEvent.ACTION_CANCEL -> {
                            val dx = e.rawX - dDownX
                            val dy = e.rawY - dDownY
                            val adx = kotlin.math.abs(dx)
                            val ady = kotlin.math.abs(dy)
                            when {
                                adx > dp(48) && adx > ady ->
                                    closeDisc(
                                        exitX = if (dx > 0) 170f
                                            else -170f, exitY = 0f)
                                dy < -dp(26) && ady >= adx ->
                                    closeDisc(exitY = -56f)
                                adx < dp(12) && ady < dp(12) &&
                                    e.eventTime - dDownT < 400 ->
                                    closeDisc()
                                else -> discWrap.animate()
                                    .translationX(0f)
                                    .translationY(0f).alpha(1f)
                                    .scaleX(1f).scaleY(1f)
                                    .setDuration(420)
                                    .setInterpolator(
                                        Motion.springBouncy)
                                    .start()
                            }
                            true
                        }
                        else -> false
                    }
                }
                discWrap.animate().alpha(1f).translationY(0f)
                    .scaleX(1f).scaleY(1f)
                    .setDuration(if (hadCapsule) 580 else 460)
                    .setInterpolator(Motion.springBouncy).start()
                if (hadCapsule) capsule.animate().alpha(1f)
                    .setStartDelay(180).setDuration(320)
                    .setInterpolator(Motion.easeOut).start()
                if (prevPlaying) {
                    // neon dies out as the disconnect lands
                    discNeon.setActive(true)
                    handler.postDelayed({ discNeon.setActive(false) }, 140)
                }
                // red border flash x3, settling to the faint rim
                ValueAnimator.ofFloat(0f, 1f).apply {
                    duration = 1050; startDelay = 120
                    interpolator =
                        android.view.animation.LinearInterpolator()
                    addUpdateListener {
                        val t = it.animatedValue as Float
                        val pulse = kotlin.math.abs(
                            kotlin.math.sin(t * Math.PI * 3))
                            .toFloat() * (1f - t)
                        discBg.setStroke(dp(2), Color.argb(
                            (46 + 190 * pulse).toInt().coerceIn(0, 255),
                            255, 90, 90))
                    }
                    addListener(object :
                        android.animation.AnimatorListenerAdapter() {
                        override fun onAnimationEnd(
                            a: android.animation.Animator) {
                            discBg.setStroke(dp(1),
                                Color.argb(46, 255, 255, 255))
                        }
                    })
                    start()
                }.also { Motion.registerLoop(discWrap, it) }
                Motion.popIn(discIcon, delayMs = 120, fromScale = 0.5f,
                    durationMs = 520, fromRotation = -12f)
                // v2.0.17: ✕ spins in + capsule shake (disconnect
                // reads as a little head-shake, then it shrinks)
                Motion.popIn(discX, delayMs = 200, fromScale = 0.2f,
                    durationMs = 520, fromRotation = 120f)
                ValueAnimator.ofFloat(0f, 1f).apply {
                    duration = 460; startDelay = 260
                    interpolator =
                        android.view.animation.LinearInterpolator()
                    addUpdateListener {
                        val t = it.animatedValue as Float
                        discWrap.translationX =
                            kotlin.math.sin(t * Math.PI * 4)
                                .toFloat() * dp(4) * (1f - t)
                        discIcon.translationX =
                            kotlin.math.sin(t * Math.PI * 6)
                                .toFloat() * dp(3) * (1f - t)
                    }
                    addListener(object :
                        android.animation.AnimatorListenerAdapter() {
                        override fun onAnimationEnd(
                            a: android.animation.Animator) {
                            discWrap.translationX = 0f
                            discIcon.translationX = 0f
                        }
                    })
                    start()
                }.also { Motion.registerLoop(discWrap, it) }
                capsuleHideRunnable?.let { handler.removeCallbacks(it) }
                capsuleHideRunnable = Runnable { closeDisc() }
                handler.postDelayed(capsuleHideRunnable!!, 2200)
                return@post
            }
            val ctx = context.applicationContext
            appCtx = ctx
            val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val density = ctx.resources.displayMetrics.density
            fun dp(v: Int) = (v * density).toInt()
            val cardW = ctx.resources.displayMetrics.widthPixels - dp(48)
            val glass = Prefs.liquidGlass(ctx)
            val root = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(20), dp(16), dp(20), dp(16))
                elevation = dp(10).toFloat()
                background = if (glass) GlassDrawable(
                    dp(24).toFloat(), GlassVariant.TINTED, Color.parseColor("#3A3A3C"))
                else GradientDrawable(
                    GradientDrawable.Orientation.TL_BR,
                    intArrayOf(Color.parseColor("#3A3A4A"), Color.parseColor("#55556B"))
                ).apply { cornerRadius = dp(24).toFloat() }
            }
            // v2.0.4: grayed headphone that sinks as the card settles
            val discIcon = DeviceIllustrationView(ctx, DeviceType.OVER_EAR).apply {
                val cm = android.graphics.ColorMatrix().apply { setSaturation(0f) }
                // grayscale via layer paint on the whole illustration
                setLayerType(View.LAYER_TYPE_HARDWARE,
                    android.graphics.Paint().apply {
                        colorFilter = android.graphics.ColorMatrixColorFilter(cm)
                    })
                alpha = 0.75f
            }
            root.addView(discIcon, LinearLayout.LayoutParams(dp(42), dp(42)).apply {
                rightMargin = dp(12) })
            val discX = TextView(ctx).apply {
                text = "✕"; textSize = 18f; setTextColor(Color.parseColor("#FF8A8A"))
                typeface = Typeface.DEFAULT_BOLD
            }
            root.addView(discX)
            val col = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), 0, 0, 0)
            }
            col.addView(TextView(ctx).apply {
                text = deviceName; textSize = 16f; setTextColor(Color.WHITE)
                typeface = Typeface.DEFAULT_BOLD; maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            })
            col.addView(TextView(ctx).apply {
                text = "已断开连接"; textSize = 13f
                setTextColor(Color.argb(210, 255, 255, 255))
            })
            root.addView(col, LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            val params = WindowManager.LayoutParams(
                cardW, WindowManager.LayoutParams.WRAP_CONTENT,
                if (Build.VERSION.SDK_INT >= 26)
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                y = dp(16)
            }
            root.setOnClickListener { animateOut(ctx, root) }
            // v2.0.3: initial transform before addView, iOS curve
            root.alpha = 0f
            root.translationY = dp(84).toFloat()
            root.scaleX = 0.94f
            root.scaleY = 0.94f
            root.rotation = 1.5f
            val addedWm = addIslandWindow(ctx, root, params, wm)
                ?: return@post
            view = root
            viewWm = addedWm
            showing = true
            currentAddress = null
            exitSink = true
            // v2.0.7: soft-spring settle + text layers stagger in
            root.animate().translationY(0f).scaleX(1f).scaleY(1f).rotation(0f)
                .setDuration(660)
                .setInterpolator(Motion.springBouncy).start()
            ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 300
                interpolator = Motion.easeOut
                addUpdateListener { root.alpha = it.animatedValue as Float }
                start()
            }
            Motion.popIn(discIcon, delayMs = 80, fromScale = 0.5f,
                durationMs = 560, fromRotation = -12f)
            Motion.popIn(discX, delayMs = 220, fromScale = 0.2f,
                durationMs = 520, fromRotation = 50f)
            for (i in 0 until col.childCount) {
                Motion.riseIn(col.getChildAt(i), delayMs = 160L + i * 110L,
                    risePx = dp(10).toFloat(), durationMs = 520,
                    slidePx = dp(18).toFloat())
            }
            // then the grayed headphone slowly sinks + tilts away
            discIcon.animate().translationY(dp(6).toFloat()).alpha(0.5f)
                .rotation(-5f)
                .setStartDelay(720).setDuration(800)
                .setInterpolator(Motion.easeOut).start()
            dismissRunnable?.let { handler.removeCallbacks(it) }
            dismissRunnable = Runnable { view?.let { animateOut(ctx, it) } }
            handler.postDelayed(dismissRunnable!!, 2500)
          } catch (t: Throwable) {
            noteIslandError(context, "disconnected", t)
            try { view?.let { remove(context, it) } }
            catch (e: Throwable) {}
            view = null; viewWm = null; showing = false
          }
        }
    }

    private fun remove(context: Context, v: View) {
        // bottom card only — the resident capsule is independent
        // and survives the card coming/going (v2.0.16)
        // v2.0.4: stop every looping/choreography animator in the
        // tree (float, pulse, ken burns, equalizer via detach)
        Motion.cancelTree(v)
        batteryCountAnim?.cancel()
        batteryCountAnim = null
        volReceiver?.let {
            try { context.applicationContext.unregisterReceiver(it) }
            catch (t: Throwable) { /* already gone */ }
        }
        volReceiver = null
        npTicker?.let { handler.removeCallbacks(it) }
        npTicker = null
        try { npWatcher?.stop() } catch (t: Throwable) {}
        npWatcher = null
        try { animatedBg?.stop() } catch (t: Throwable) {}
        animatedBg = null
        try {
            // remove through the manager that added the view
            // (accessibility service WM for island windows)
            val wm = (if (view === v) viewWm else null)
                ?: context.applicationContext
                    .getSystemService(Context.WINDOW_SERVICE)
                    as WindowManager
            wm.removeView(v)
        } catch (t: Throwable) { /* already removed */ }
        if (view === v) viewWm = null
        if (exitingView != null && view === v) exitingView = null
        if (view === v) {
            view = null
            ring = null
            batteryIcon = null
            batteryLabel = null
            airRings = null
            airLabels = null
            currentAddress = null
            showing = false
        }
    }
}

/** Loads the user-chosen popup background (GIF/image) from app-private storage. */
object BgLoader {
    // v2.0.3: small drawable cache + background decode thread.
    // Key includes file mtime/length and target size, so a replaced
    // background or a different card size never serves stale art.
    // Animated drawables are cached per size, so the popup instance
    // and the settings-preview instance stay independent.
    private val cache = object : LinkedHashMap<String, Drawable>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Drawable>) =
            size > 8
    }
    private val decodeExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "fitpop-bg-decode").apply { isDaemon = true }
    }
    private val mainHandler = Handler(Looper.getMainLooper())

    private fun cacheKey(file: File, targetW: Int, targetH: Int) =
        "${file.absolutePath}|${file.lastModified()}|${file.length()}|${targetW}x$targetH"

    fun cached(context: Context, file: File, targetW: Int, targetH: Int): Drawable? =
        synchronized(cache) { cache[cacheKey(file, targetW, targetH)] }

    /** Decode on a background thread; [cb] runs on the main thread. */
    fun loadAsync(context: Context, file: File, targetW: Int, targetH: Int,
                  cb: (Drawable?) -> Unit) {
        cached(context, file, targetW, targetH)?.let { cb(it); return }
        val appCtx = context.applicationContext
        decodeExecutor.execute {
            val d = loadFile(appCtx, file, targetW, targetH)
            mainHandler.post { cb(d) }
        }
    }

    /**
     * Decode scaled to COVER the target card size (aspect preserved),
     * so ImageView CENTER_CROP fills the fixed card exactly with no
     * letterboxing and no distortion.
     */
    fun load(context: Context, targetW: Int = 1080, targetH: Int = 1134,
             address: String? = null): Drawable? {
        val file = pickFile(context, address) ?: return null
        return loadFile(context, file, targetW, targetH)
    }

    /**
     * Per-device bound background wins (v2.0); else selected background,
     * or a random library entry in random mode.
     */
    fun pickFile(context: Context, address: String? = null): File? {
        val bound = Prefs.bgPathFor(context, address)?.let { File(it) }
        if (bound != null && bound.exists() && bound.length() > 0) return bound
        val lib = Prefs.bgLibrary(context)
        if (Prefs.bgRandom(context) && lib.isNotEmpty()) return lib.random()
        val selected = Prefs.bgPath(context)?.let { File(it) }
        if (selected != null && selected.exists() && selected.length() > 0) return selected
        return null // no selection = default theme gradient
    }

    fun loadFile(context: Context, file: File, targetW: Int = 1080, targetH: Int = 1134): Drawable? {
        val path = file.absolutePath
        if (!file.exists() || file.length() == 0L) return null
        cached(context, file, targetW, targetH)?.let { return it }
        val decoded = try {
            if (Build.VERSION.SDK_INT >= 28) {
                val source = ImageDecoder.createSource(file)
                ImageDecoder.decodeDrawable(source) { decoder, info, _ ->
                    val iw = info.size.width.coerceAtLeast(1)
                    val ih = info.size.height.coerceAtLeast(1)
                    // scale so decoded image covers the card on both
                    // axes; v2.0.3 cap at 1x card size (was 2x = 4x
                    // the pixels to decode/upload per GIF frame)
                    var scale = max(targetW.toFloat() / iw, targetH.toFloat() / ih)
                    val maxDim = max(targetW, targetH).toFloat()
                    if (max(iw, ih) * scale > maxDim) scale = maxDim / max(iw, ih)
                    decoder.setTargetSize(
                        (iw * scale).toInt().coerceAtLeast(1),
                        (ih * scale).toInt().coerceAtLeast(1))
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                }
            } else {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(path, bounds)
                var sample = 1
                while (bounds.outWidth / (sample * 2) >= targetW &&
                    bounds.outHeight / (sample * 2) >= targetH) sample *= 2
                val opts = BitmapFactory.Options().apply { inSampleSize = sample }
                val bmp = BitmapFactory.decodeFile(path, opts) ?: return null
                BitmapDrawable(context.resources, bmp)
            }
        } catch (t: Throwable) {
            null
        } catch (e: OutOfMemoryError) {
            null
        }
        if (decoded != null) {
            synchronized(cache) { cache[cacheKey(file, targetW, targetH)] = decoded }
        }
        return decoded
    }
}

package com.dayue.earbudpopup

import android.app.Notification
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.BatteryManager
import android.os.Handler
import android.os.Looper
import android.service.notification.StatusBarNotification
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.abs
import kotlin.math.max

/**
 * v2.3.0 实况 (Live Activities): ongoing-notification progress /
 * elapsed-time capsule + charging capsule on the Dynamic Island.
 * Only app name / notification title / progress are shown — never
 * notification body text. Requires notification-listener access
 * (same grant as now-playing) to see other apps' ongoing
 * notifications; accessibility high layer only lifts the capsule
 * above the status bar, it never reads window content.
 * Priority: playing > live > connect/paused capsule.
 * Connect capsule auto-hides ~4s and yields the moment a
 * live activity arrives after it; a connect event over a
 * showing live capsule flashes briefly (~2.5s) and then
 * live returns. Disconnect flash (2.2s) blocks live only
 * for its flash. Live is never queued behind a manual swipe.
 */
object LiveActivity {
    private val handler = Handler(Looper.getMainLooper())

    data class Live(
        val key: String,
        val appName: String,
        val title: String,
        val progress: Int,          // -1 = elapsed-time mode
        val indeterminate: Boolean,
        val sinceMs: Long,          // postTime for elapsed mode
        val charging: Boolean = false,
        val done: Boolean = false,
        // when this activity first appeared; compared with
        // the earbud capsule's shown-at time for priority
        val firstSeenMs: Long = System.currentTimeMillis()
    )

    private val active = LinkedHashMap<String, Live>()
    private val dismissedAt = HashMap<String, Int>() // key -> progress
    private var chargingLive: Live? = null
    private var chargeReceiver: BroadcastReceiver? = null
    private var appCtx: Context? = null

    private var wrap: View? = null
    private var pill: FrameLayout? = null
    private var wm: WindowManager? = null
    private var titleView: TextView? = null
    private var valueView: TextView? = null
    private var barView: ProgressLineView? = null
    private var shownKey: String? = null
    private var ticker: Runnable? = null
    private var hideRunnable: Runnable? = null
    private var yieldUntilMs = 0L

    private val liveCategories = setOf(
        Notification.CATEGORY_PROGRESS, Notification.CATEGORY_SERVICE,
        Notification.CATEGORY_CALL, Notification.CATEGORY_ALARM,
        Notification.CATEGORY_NAVIGATION, Notification.CATEGORY_EVENT,
        Notification.CATEGORY_STOPWATCH)

    fun ensure(context: Context) {
        val ctx = context.applicationContext
        appCtx = ctx
        if (chargeReceiver != null) return
        val r = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                try { onBattery(c, i) } catch (t: Throwable) {}
            }
        }
        chargeReceiver = r
        try {
            val f = IntentFilter().apply {
                addAction(Intent.ACTION_BATTERY_CHANGED)
                addAction(Intent.ACTION_POWER_CONNECTED)
                addAction(Intent.ACTION_POWER_DISCONNECTED)
            }
            ctx.registerReceiver(r, f)
        } catch (t: Throwable) { /* best effort */ }
    }

    private fun onBattery(context: Context, intent: Intent) {
        val ctx = context.applicationContext
        if (intent.action == Intent.ACTION_POWER_DISCONNECTED) {
            chargingLive = null
            refresh(ctx)
            return
        }
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
        val plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
        val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        val pct = if (level >= 0 && scale > 0) level * 100 / scale else -1
        val charging = plugged != 0 &&
            status != BatteryManager.BATTERY_STATUS_FULL
        chargingLive = if (charging && pct in 0..100 &&
            Prefs.liveActivity(ctx) && Prefs.chargingLive(ctx))
            Live("charging", "充电", "充电中", pct, false,
                chargingLive?.sinceMs ?: System.currentTimeMillis(),
                charging = true,
                firstSeenMs = chargingLive?.firstSeenMs
                    ?: System.currentTimeMillis())
        else null
        refresh(ctx)
    }

    /** Called from MediaListenerService for every notification. */
    fun onNotification(context: Context, sbn: StatusBarNotification,
                       removed: Boolean) {
        val ctx = context.applicationContext
        appCtx = ctx
        ensure(ctx)
        val key = sbn.key ?: (sbn.packageName + ":" + sbn.id)
        if (removed) {
            val was = active.remove(key)
            dismissedAt.remove(key)
            if (was != null && was.progress in 0..99 &&
                Prefs.liveActivity(ctx)) {
                // completion flash, then gone
                active[key] = was.copy(progress = 100, done = true,
                    title = was.title.ifBlank { was.appName })
                refresh(ctx)
                handler.postDelayed({
                    active.remove(key); refresh(ctx)
                }, 2200)
            } else refresh(ctx)
            return
        }
        if (!Prefs.liveActivity(ctx)) return
        if (sbn.packageName == ctx.packageName) return
        val n = sbn.notification ?: return
        if (n.category == Notification.CATEGORY_TRANSPORT ||
            n.extras.containsKey(Notification.EXTRA_MEDIA_SESSION)) return
        val ongoing = sbn.isOngoing ||
            (n.flags and Notification.FLAG_ONGOING_EVENT) != 0
        val maxP = n.extras.getInt(Notification.EXTRA_PROGRESS_MAX, 0)
        val prog = n.extras.getInt(Notification.EXTRA_PROGRESS, 0)
        val indet = n.extras.getBoolean(
            Notification.EXTRA_PROGRESS_INDETERMINATE, false)
        val hasProgress = maxP > 0 || indet
        if (!ongoing && !hasProgress) return
        if (!hasProgress && n.category !in liveCategories &&
            !n.extras.getBoolean(Notification.EXTRA_SHOW_CHRONOMETER, false))
            return
        val pct = when {
            indet -> -2
            maxP > 0 -> (prog * 100 / maxP).coerceIn(0, 100)
            else -> -1
        }
        // dismissed suppression is enforced in current():
        // keep tracking progress here so a >=25 jump or
        // completion can bring the capsule back
        val title = n.extras.getCharSequence(Notification.EXTRA_TITLE)
            ?.toString()?.trim().orEmpty()
        val appName = try {
            val pm = ctx.packageManager
            pm.getApplicationLabel(
                pm.getApplicationInfo(sbn.packageName, 0)).toString()
        } catch (t: Throwable) { sbn.packageName }
        val since = if (n.`when` > 0) n.`when` else sbn.postTime
        active[key] = Live(key, appName,
            title.ifBlank { appName }, pct, indet, since,
            done = pct >= 100,
            firstSeenMs = active[key]?.firstSeenMs
                ?: System.currentTimeMillis())
        if (pct >= 100) handler.postDelayed({
            if (active[key]?.done == true) {
                active.remove(key); refresh(ctx)
            }
        }, 2200)
        refresh(ctx)
    }

    fun onSettingsChanged(context: Context) {
        val ctx = context.applicationContext
        if (!Prefs.liveActivity(ctx)) {
            active.clear(); chargingLive = null
            close(ctx, immediate = true)
            return
        }
        if (!Prefs.chargingLive(ctx)) chargingLive = null
        refresh(ctx)
    }

    private fun current(): Live? {
        // skip swipe-dismissed activities until progress
        // jumps >=25 or they complete; elapsed-time ones
        // stay away until their notification ends
        fun visible(l: Live): Boolean {
            val dis = dismissedAt[l.key] ?: return true
            val moved = l.done ||
                (l.progress >= 0 && l.progress - dis >= 25)
            if (moved) dismissedAt.remove(l.key)
            return moved
        }
        return active.values.lastOrNull { !it.done && visible(it) }
            ?: active.values.lastOrNull { visible(it) }
            ?: chargingLive
    }

    private fun refresh(context: Context) {
        handler.post {
            try { refreshNow(context.applicationContext) }
            catch (t: Throwable) {
                Popup.noteIslandError(context, "live", t)
            }
        }
    }

    private fun refreshNow(ctx: Context) {
        val live = if (Prefs.liveActivity(ctx) &&
            Prefs.dynamicIsland(ctx)) current() else null
        if (live == null) { close(ctx); return }
        if (Popup.isLandscapeNow(ctx)) { close(ctx); return }
        // playing capsule (and the 2.2s disconnect flash) keep
        // the top; live queues and re-checks every second, so
        // it comes up right after pause/stop/disconnect-end
        if (Popup.capsuleBlocksLive()) {
            if (wrap != null) close(ctx, immediate = true)
            scheduleRecheck(ctx)
            return
        }
        if (Popup.capsuleTransientPresent()) {
            val shownAt = Popup.capsuleShownAtMs()
            val age = System.currentTimeMillis() - shownAt
            // live was already here when the connect capsule
            // flashed over it: let connect show briefly, then
            // live takes the top back (activity not lost)
            if (!live.done && live.firstSeenMs <= shownAt &&
                age < 2500) {
                if (wrap != null) close(ctx, immediate = true)
                scheduleRecheck(ctx, 500)
                return
            }
            // live arrived after the connect/paused capsule:
            // take over now, no manual swipe needed
            if (Popup.yieldCapsuleToLive(ctx)) {
                yieldUntilMs = System.currentTimeMillis() + 340
                scheduleRecheck(ctx, 340)
                return
            }
        }
        if (System.currentTimeMillis() < yieldUntilMs) {
            scheduleRecheck(ctx, 340)
            return
        }
        if (wrap == null) show(ctx, live) else update(ctx, live)
    }

    private fun scheduleRecheck(ctx: Context,
                                delayMs: Long = 1000) {
        ticker?.let { handler.removeCallbacks(it) }
        val r = object : Runnable {
            override fun run() {
                if (current() == null) return
                refreshNow(ctx)
                if (wrap == null && current() != null)
                    handler.postDelayed(this, 1000)
            }
        }
        ticker = r
        handler.postDelayed(r, delayMs)
    }

    /** Earbud capsule (connect/playing/disconnect) is taking
     *  the top: hide the live window, keep the activity, and
     *  re-check so live returns when the capsule yields. */
    fun onEarbudCapsuleShown(context: Context) {
        val ctx = context.applicationContext
        appCtx = ctx
        handler.post {
            try {
                if (wrap != null) close(ctx, immediate = true)
                if (current() != null) scheduleRecheck(ctx, 500)
            } catch (t: Throwable) {}
        }
    }

    /** Capsule gone / paused: queued live may take the top. */
    fun refreshExternal(context: Context) {
        refresh(context.applicationContext)
    }

    private fun fmtElapsed(sinceMs: Long): String {
        val sec = max(0L, (System.currentTimeMillis() - sinceMs) / 1000)
        val h = sec / 3600; val m = (sec % 3600) / 60; val s = sec % 60
        return if (h > 0) String.format("%d:%02d:%02d", h, m, s)
        else String.format("%02d:%02d", m, s)
    }

    private fun valueText(live: Live): String = when {
        live.done -> "完成 ✓"
        live.charging -> "${live.progress}%"
        live.progress >= 0 -> "${live.progress}%"
        live.indeterminate -> "进行中"
        else -> fmtElapsed(live.sinceMs)
    }

    private fun show(ctx: Context, live: Live) {
        val density = ctx.resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()
        val screenW = ctx.resources.displayMetrics.widthPixels
        val capW = dp(188).coerceAtMost(screenW - dp(48))
        val capH = dp(40)
        val margin = dp(12)
        val anchor = IslandAnchor.resolve(ctx, capH)
        val semibold = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        val pillView = FrameLayout(ctx).apply {
            elevation = dp(10).toFloat()
            background = GradientDrawable().apply {
                cornerRadius = dp(20).toFloat()
                setColor(Color.BLACK)
                setStroke(dp(1), Color.argb(46, 255, 255, 255))
            }
        }
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), 0, dp(14), dp(5))
        }
        val dot = View(ctx).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#22D3EE"))
            }
        }
        row.addView(dot, LinearLayout.LayoutParams(dp(7), dp(7)))
        val title = TextView(ctx).apply {
            textSize = 12.5f; setTextColor(Color.WHITE)
            typeface = semibold; maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        titleView = title
        row.addView(title, LinearLayout.LayoutParams(
            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            leftMargin = dp(8) })
        val value = TextView(ctx).apply {
            fontFeatureSettings = "tnum"
            textSize = 13f; setTextColor(Color.WHITE)
            typeface = semibold; maxLines = 1
        }
        valueView = value
        row.addView(value, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            leftMargin = dp(8) })
        pillView.addView(row, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT))
        val bar = ProgressLineView(ctx)
        barView = bar
        pillView.addView(bar, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, dp(3),
            Gravity.BOTTOM).apply {
            leftMargin = dp(16); rightMargin = dp(16)
            bottomMargin = dp(5)
        })
        val wrapView = FrameLayout(ctx).apply {
            addView(pillView, FrameLayout.LayoutParams(
                capW, capH, Gravity.TOP or Gravity.CENTER_HORIZONTAL)
                .apply { topMargin = margin })
        }
        // three-direction swipe close (same as earbud capsule)
        var downX = 0f; var downY = 0f; var downT = 0L
        pillView.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX; downY = e.rawY; downT = e.eventTime
                    pillView.animate().cancel(); true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downX; val dy = e.rawY - downY
                    if (abs(dx) > abs(dy)) {
                        pillView.translationX = dx
                        pillView.alpha = 1f - 0.5f *
                            (abs(dx) / dp(110)).coerceIn(0f, 1f)
                    } else if (dy < 0) {
                        pillView.translationY = dy
                        pillView.alpha = 1f - 0.5f *
                            (abs(dy) / dp(60)).coerceIn(0f, 1f)
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val dx = e.rawX - downX; val dy = e.rawY - downY
                    val dt = max(1L, e.eventTime - downT)
                    val flingX = abs(dx) / dt > 0.9f && abs(dx) > dp(24)
                    val flingY = dy < 0 && abs(dy) / dt > 0.9f &&
                        abs(dy) > dp(14)
                    when {
                        abs(dx) > dp(56) || flingX ->
                            dismissCurrent(ctx, if (dx > 0) 90f else -90f, 0f)
                        dy < -dp(28) || flingY ->
                            dismissCurrent(ctx, 0f, -40f)
                        else -> pillView.animate().translationX(0f)
                            .translationY(0f).alpha(1f).scaleX(1f)
                            .scaleY(1f)
                            .setDuration(Motion.presetDuration(ctx, 460))
                            .setInterpolator(Motion.presetSpring(ctx))
                            .start()
                    }
                    true
                }
                else -> false
            }
        }
        val (prefWm, winType) = IslandAccessibilityService.islandWindow(ctx)
        val params = WindowManager.LayoutParams(
            capW + margin * 2, capH + margin * 2, winType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (anchor.cx - (capW + margin * 2) / 2)
                .coerceIn(0, max(0, screenW - capW - margin * 2))
            y = anchor.top - margin
            if (android.os.Build.VERSION.SDK_INT >= 28)
                layoutInDisplayCutoutMode =
                    if (android.os.Build.VERSION.SDK_INT >= 30)
                        WindowManager.LayoutParams
                            .LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                    else WindowManager.LayoutParams
                        .LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        try { prefWm.addView(wrapView, params) }
        catch (t: Throwable) {
            Popup.noteIslandError(ctx, "live-add", t); return
        }
        wrap = wrapView; pill = pillView; wm = prefWm
        pillView.alpha = 0f
        pillView.scaleX = 0.82f; pillView.scaleY = 0.82f
        pillView.translationY = -dp(8).toFloat()
        pillView.animate().alpha(1f).scaleX(1f).scaleY(1f)
            .translationY(0f)
            .setDuration(Motion.presetDuration(ctx, 480))
            .setInterpolator(Motion.presetSpring(ctx)).start()
        update(ctx, live)
        startTicker(ctx)
    }

    private fun update(ctx: Context, live: Live) {
        shownKey = live.key
        titleView?.text = when {
            live.charging -> "充电中"
            live.done -> live.title
            else -> live.title
        }
        valueView?.text = valueText(live)
        val frac = when {
            live.done -> 1f
            live.progress >= 0 -> live.progress / 100f
            else -> 0f
        }
        barView?.visibility =
            if (live.progress >= 0 || live.done) View.VISIBLE else View.GONE
        barView?.animateTo(frac, !live.done)
        // charging capsule is a short hint, not resident
        hideRunnable?.let { handler.removeCallbacks(it) }
        if (live.charging) {
            val r = Runnable { close(ctx) }
            hideRunnable = r
            handler.postDelayed(r, 6000)
        }
    }

    private fun startTicker(ctx: Context) {
        ticker?.let { handler.removeCallbacks(it) }
        val r = object : Runnable {
            override fun run() {
                if (wrap == null) return
                val live = current()
                if (live == null) { close(ctx); return }
                if (Popup.isLandscapeNow(ctx) ||
                    Popup.capsuleBlocksLive() ||
                    Popup.capsuleTransientPresent()) {
                    refreshNow(ctx); return
                }
                update(ctx, live)
                handler.postDelayed(this, 1000)
            }
        }
        ticker = r
        handler.postDelayed(r, 1000)
    }

    private fun dismissCurrent(ctx: Context, exitX: Float, exitY: Float) {
        val live = current()
        if (live != null && !live.charging)
            dismissedAt[live.key] = live.progress.coerceAtLeast(0)
        if (live?.charging == true) chargingLive = null
        close(ctx, exitX, exitY)
        // next queued live (if any) shows after the exit
        handler.postDelayed({ refreshNow(ctx) }, 380)
    }

    private fun close(ctx: Context, exitX: Float = 0f,
                      exitY: Float = -12f, immediate: Boolean = false) {
        ticker?.let { handler.removeCallbacks(it) }; ticker = null
        hideRunnable?.let { handler.removeCallbacks(it) }
        hideRunnable = null
        val v = wrap ?: return
        val p = pill; val mgr = wm
        wrap = null; pill = null; wm = null
        titleView = null; valueView = null; barView = null
        shownKey = null
        if (immediate || p == null || mgr == null) {
            try { mgr?.removeViewImmediate(v) } catch (t: Throwable) {}
            return
        }
        val dens = ctx.resources.displayMetrics.density
        p.animate().cancel()
        p.animate().alpha(0f)
            .translationX(p.translationX + exitX * dens)
            .translationY(p.translationY + exitY * dens)
            .scaleX(0.68f).scaleY(0.82f)
            .setDuration(320).setInterpolator(Motion.easeIn)
            .withEndAction {
                try { mgr.removeView(v) } catch (t: Throwable) {}
            }.start()
    }
}

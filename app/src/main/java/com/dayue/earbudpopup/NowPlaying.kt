package com.dayue.earbudpopup

import android.content.ComponentName
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.app.Notification
import android.view.View

/**
 * "正在播放" support (v1.4).
 *
 * Reading other apps' media sessions requires the user to grant this app
 * notification-listener access; the listener itself does nothing with
 * notifications — it only unlocks MediaSessionManager.getActiveSessions()
 * so the popup can show the current song title / artist / cover / progress.
 * Nothing is uploaded or stored.
 */
class MediaListenerService : NotificationListenerService() {
    override fun onListenerConnected() {
        super.onListenerConnected()
        NowPlaying.listenerConnected = true
        try { activeNotifications?.forEach { NowPlaying.noteNotification(it); LiveActivity.onNotification(this, it, false) } }
        catch (t: Throwable) { /* best effort */ }
    }

    // v2.0.18: some music apps put the current lyric line only in
    // their media notification text. Capture title/text/subText of
    // media notifications (read-only, in-memory) as a lyric source.
    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        try { sbn?.let { NowPlaying.noteNotification(it); LiveActivity.onNotification(this, it, false) } }
        catch (t: Throwable) { /* best effort */ }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        try { sbn?.let { NowPlaying.forgetNotification(it.packageName); LiveActivity.onNotification(this, it, true) } }
        catch (t: Throwable) { /* best effort */ }
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        NowPlaying.listenerConnected = false
        // Ask the system to rebind us (e.g. after an app update) so
        // now-playing keeps working without toggling the permission.
        try {
            requestRebind(ComponentName(this, MediaListenerService::class.java))
        } catch (t: Throwable) { /* best effort */ }
    }
}

object NowPlaying {
    @Volatile var listenerConnected: Boolean = false

    data class Info(
        val title: String,
        val artist: String,
        val art: Bitmap?,
        val durationMs: Long,
        val positionMs: Long,
        val playing: Boolean,
        val packageName: String,
        // v2.0.18: current lyric line + next line when the music
        // app exposes them (metadata lyric field / LRC / media
        // notification text); empty when it does not - never faked.
        val lyric: String = "",
        val lyricNext: String = ""
    )

    private data class NotifText(val title: String, val text: String,
                                 val sub: String, val big: String)
    private val notifByPkg =
        java.util.concurrent.ConcurrentHashMap<String, NotifText>()

    fun noteNotification(sbn: StatusBarNotification) {
        val n = sbn.notification ?: return
        val isMedia = n.category == Notification.CATEGORY_TRANSPORT ||
            n.extras.containsKey(Notification.EXTRA_MEDIA_SESSION)
        if (!isMedia) return
        fun str(key: String) = n.extras.getCharSequence(key)
            ?.toString()?.trim().orEmpty()
        notifByPkg[sbn.packageName] = NotifText(
            str(Notification.EXTRA_TITLE), str(Notification.EXTRA_TEXT),
            str(Notification.EXTRA_SUB_TEXT),
            str(Notification.EXTRA_BIG_TEXT))
    }

    fun forgetNotification(pkg: String) { notifByPkg.remove(pkg) }

    /** Parse LRC / plain multiline lyric text at [positionMs]. */
    private fun lyricAt(raw: String, positionMs: Long): Pair<String, String> {
        val stamp = Regex("""\[(\d+):(\d+)(?:[.:](\d+))?]""")
        val meta = Regex("""\[[a-zA-Z]+:[^]]*]""")
        val timed = ArrayList<Pair<Long, String>>()
        val plain = ArrayList<String>()
        for (line in raw.lines()) {
            val times = stamp.findAll(line).toList()
            val text = meta.replace(stamp.replace(line, ""), "").trim()
            if (text.isBlank()) continue
            if (times.isEmpty()) plain.add(text)
            else for (m in times) {
                val ms = m.groupValues[1].toLong() * 60000 +
                    m.groupValues[2].toLong() * 1000 +
                    (m.groupValues[3].padEnd(3, '0').take(3)
                        .toLongOrNull() ?: 0L)
                timed.add(ms to text)
            }
        }
        if (timed.isNotEmpty()) {
            timed.sortBy { it.first }
            var idx = timed.indexOfLast { it.first <= positionMs + 300 }
            if (idx < 0) idx = 0
            return timed[idx].second to
                (timed.getOrNull(idx + 1)?.second ?: "")
        }
        if (plain.isEmpty()) return "" to ""
        return plain[0] to (plain.getOrNull(1) ?: "")
    }

    private fun extractLyric(md: MediaMetadata?, pkg: String,
                             title: String, artist: String,
                             positionMs: Long): Pair<String, String> {
        try {
            if (md != null) {
                for (key in md.keySet()) {
                    val k = key.lowercase()
                    if ("lyric" in k || "lrc" in k) {
                        val v = try { md.getString(key) }
                            catch (t: Throwable) { null }
                        if (!v.isNullOrBlank()) {
                            val r = lyricAt(v, positionMs)
                            if (r.first.isNotBlank()) return r
                        }
                    }
                }
                for (key in listOf(
                        MediaMetadata.METADATA_KEY_DISPLAY_DESCRIPTION,
                        "android.media.metadata.DESCRIPTION")) {
                    val v = md.getString(key)?.trim().orEmpty()
                    if (v.isNotBlank() && v != title && v != artist &&
                        v.length in 2..200) {
                        val r = lyricAt(v, positionMs)
                        if (r.first.isNotBlank() && r.first != title)
                            return r
                    }
                }
            }
        } catch (t: Throwable) { /* fall through */ }
        val nt = notifByPkg[pkg]
        if (nt != null) {
            for (cand in listOf(nt.text, nt.sub, nt.big)) {
                val v = cand.trim()
                if (v.length in 2..120 && v != title && v != artist &&
                    !v.contains(title)) {
                    val r = lyricAt(v, positionMs)
                    if (r.first.isNotBlank()) return r
                }
            }
        }
        return "" to ""
    }

    /** Has the user granted notification-listener access to this app? */
    fun hasPermission(context: Context): Boolean {
        return try {
            val enabled = Settings.Secure.getString(
                context.contentResolver, "enabled_notification_listeners")
                ?: return false
            enabled.split(':').any {
                ComponentName.unflattenFromString(it)?.packageName == context.packageName
            }
        } catch (t: Throwable) {
            false
        }
    }

    private fun manager(context: Context): MediaSessionManager? =
        context.getSystemService(Context.MEDIA_SESSION_SERVICE) as? MediaSessionManager

    private fun listenerComponent(context: Context) =
        ComponentName(context, MediaListenerService::class.java)

    /**
     * Best active media session: a playing one first, then one with a
     * title, then any. Null when no permission / nothing playing.
     */
    fun activeController(context: Context): MediaController? {
        if (!hasPermission(context)) return null
        val sessions = try {
            manager(context)?.getActiveSessions(listenerComponent(context))
        } catch (t: Throwable) {
            null // SecurityException if permission was just revoked, etc.
        } ?: return null
        if (sessions.isEmpty()) return null
        fun isPlaying(c: MediaController) =
            c.playbackState?.state == PlaybackState.STATE_PLAYING
        fun hasTitle(c: MediaController) =
            !c.metadata?.getString(MediaMetadata.METADATA_KEY_TITLE).isNullOrBlank() ||
            !c.metadata?.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE).isNullOrBlank()
        return sessions.firstOrNull { isPlaying(it) && hasTitle(it) }
            ?: sessions.firstOrNull { isPlaying(it) }
            ?: sessions.firstOrNull { hasTitle(it) }
            ?: sessions.firstOrNull()
    }

    /** Snapshot of what [controller] is playing; null if it has no title. */
    fun info(controller: MediaController?): Info? {
        controller ?: return null
        val md = try { controller.metadata } catch (t: Throwable) { null }
        val title = md?.getString(MediaMetadata.METADATA_KEY_TITLE)
            ?.takeIf { it.isNotBlank() }
            ?: md?.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE)
                ?.takeIf { it.isNotBlank() }
            ?: return null
        val artist = md?.getString(MediaMetadata.METADATA_KEY_ARTIST)
            ?.takeIf { it.isNotBlank() }
            ?: md?.getString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE)
                ?.takeIf { it.isNotBlank() }
            ?: md?.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)
                ?.takeIf { it.isNotBlank() }
            ?: ""
        val rawArt = try {
            md?.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
                ?: md?.getBitmap(MediaMetadata.METADATA_KEY_ART)
                ?: md?.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON)
        } catch (t: Throwable) { null }
        val duration = md?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: -1L
        val state = try { controller.playbackState } catch (t: Throwable) { null }
        val playing = state?.state == PlaybackState.STATE_PLAYING
        var position = state?.position ?: -1L
        if (playing && state != null && position >= 0) {
            // Extrapolate from the last state update so the progress
            // bar moves smoothly between callbacks.
            val elapsed = SystemClock.elapsedRealtime() - state.lastPositionUpdateTime
            if (elapsed in 0..60_000) {
                position += (elapsed * state.playbackSpeed).toLong()
            }
        }
        if (duration > 0 && position > duration) position = duration
        val pkg = controller.packageName ?: ""
        val (lyric, lyricNext) =
            extractLyric(md, pkg, title, artist, position)
        return Info(
            title = title,
            artist = artist,
            art = downscale(rawArt, 240),
            durationMs = duration,
            positionMs = position,
            playing = playing,
            packageName = pkg,
            lyric = lyric,
            lyricNext = lyricNext
        )
    }

    // v2.0.3: cache the downscaled cover by source identity. info()
    // runs every second for the progress tick; re-scaling the same
    // album art each time was pure main-thread waste + GC churn.
    @Volatile private var lastArtSrc: Bitmap? = null
    @Volatile private var lastArtScaled: Bitmap? = null

    private fun downscale(bmp: Bitmap?, maxPx: Int): Bitmap? {
        bmp ?: return null
        if (bmp === lastArtSrc) return lastArtScaled
        val scaled = downscaleUncached(bmp, maxPx)
        lastArtSrc = bmp
        lastArtScaled = scaled
        return scaled
    }

    private fun downscaleUncached(bmp: Bitmap, maxPx: Int): Bitmap? {
        val w = bmp.width; val h = bmp.height
        if (w <= 0 || h <= 0) return null
        val longest = maxOf(w, h)
        if (longest <= maxPx) return bmp
        val scale = maxPx.toFloat() / longest
        return try {
            Bitmap.createScaledBitmap(
                bmp, (w * scale).toInt().coerceAtLeast(1),
                (h * scale).toInt().coerceAtLeast(1), true)
        } catch (t: Throwable) {
            bmp
        }
    }

    fun fmtTime(ms: Long): String {
        if (ms < 0) return "--:--"
        val totalSec = ms / 1000
        val h = totalSec / 3600
        val m = (totalSec % 3600) / 60
        val s = totalSec % 60
        return if (h > 0) String.format("%d:%02d:%02d", h, m, s)
        else String.format("%d:%02d", m, s)
    }

    /**
     * Watches the active session while a popup / card is visible:
     * session switches (another music app takes over), metadata and
     * playback-state changes. Call [stop] when the UI goes away.
     */
    class Watcher(
        private val context: Context,
        private val onChange: (MediaController?, Info?) -> Unit
    ) {
        private val handler = Handler(Looper.getMainLooper())
        var controller: MediaController? = null
            private set
        private var stopped = false

        private val callback = object : MediaController.Callback() {
            override fun onMetadataChanged(metadata: MediaMetadata?) = emit()
            override fun onPlaybackStateChanged(state: PlaybackState?) = emit()
            override fun onSessionDestroyed() { rebind() }
        }

        private val sessionsListener =
            MediaSessionManager.OnActiveSessionsChangedListener { rebind() }

        fun start() {
            stopped = false
            try {
                manager(context)?.addOnActiveSessionsChangedListener(
                    sessionsListener, listenerComponent(context), handler)
            } catch (t: Throwable) { /* no permission etc. */ }
            rebind()
        }

        fun stop() {
            stopped = true
            try {
                manager(context)?.removeOnActiveSessionsChangedListener(sessionsListener)
            } catch (t: Throwable) { /* ignore */ }
            try { controller?.unregisterCallback(callback) } catch (t: Throwable) {}
            controller = null
        }

        /** Re-pick the best session (also used for the 1s progress tick). */
        fun refresh() {
            if (stopped) return
            val best = activeController(context)
            if (best?.sessionToken != controller?.sessionToken) {
                swapTo(best)
            }
            emit()
        }

        private fun rebind() {
            if (stopped) return
            swapTo(activeController(context))
            emit()
        }

        private fun swapTo(next: MediaController?) {
            if (next?.sessionToken == controller?.sessionToken) {
                controller = next
                return
            }
            try { controller?.unregisterCallback(callback) } catch (t: Throwable) {}
            controller = next
            try { controller?.registerCallback(callback, handler) }
            catch (t: Throwable) { /* session may already be gone */ }
        }

        private fun emit() {
            if (stopped) return
            val c = controller
            handler.post { if (!stopped) onChange(c, info(c)) }
        }
    }
}

/** Thin rounded progress line for the now-playing row. */
class ProgressLineView(context: Context) : View(context) {
    var fraction: Float = 0f
        set(v) {
            val nv = v.coerceIn(0f, 1f)
            if (kotlin.math.abs(field - nv) > 0.0005f) {
                field = nv
                invalidate()
            }
        }
    var trackColor: Int = Color.argb(56, 255, 255, 255)
    var fillColor: Int = Color.WHITE

    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val tmpRect = RectF()
    private var animator: android.animation.ValueAnimator? = null
    // v2.0.7: glowing playhead + shimmer band while playing
    private var playingNow = false
    private var shimmerPhase = 0f

    /**
     * v2.0.3: glide to [target] over ~1s (the tick interval) while
     * playing, so the bar moves continuously instead of jumping once
     * a second. Paused / track change snaps immediately.
     */
    fun animateTo(target: Float, playing: Boolean) {
        val t = target.coerceIn(0f, 1f)
        playingNow = playing
        animator?.cancel()
        animator = null
        if (!playing || t < fraction - 0.02f || kotlin.math.abs(t - fraction) < 0.0005f) {
            fraction = t
            invalidate()
            return
        }
        animator = android.animation.ValueAnimator.ofFloat(fraction, t).apply {
            duration = 1050
            interpolator = android.view.animation.LinearInterpolator()
            addUpdateListener {
                fraction = it.animatedValue as Float
                // shimmer travels along the filled part as it glides
                shimmerPhase = (shimmerPhase + 0.016f) % 1f
                invalidate()
            }
            start()
        }
    }

    /** v2.0.15: hard-stop glide during island snapshot morph. */
    fun stopNow() {
        animator?.cancel()
        animator = null
        playingNow = false
    }

    override fun onDetachedFromWindow() {
        animator?.cancel()
        animator = null
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat(); val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val r = h / 2f
        p.style = Paint.Style.FILL
        p.color = trackColor
        canvas.drawRoundRect(tmpRect.apply { set(0f, 0f, w, h) }, r, r, p)
        if (fraction > 0f) {
            val fw = maxOf(h, w * fraction)
            // v2.0.9: violet-to-white gradient fill (brand accent)
            p.shader = android.graphics.LinearGradient(
                0f, 0f, fw, 0f,
                intArrayOf(android.graphics.Color.argb(235, 167, 139, 250),
                    android.graphics.Color.argb(245, 255, 255, 255)),
                null, android.graphics.Shader.TileMode.CLAMP)
            canvas.drawRoundRect(tmpRect.apply { set(0f, 0f, fw, h) }, r, r, p)
            p.shader = null
            if (playingNow) {
                // v2.0.7: soft shimmer band sweeping the fill +
                // a breathing glow dot riding the playhead
                val bandW = w * 0.22f
                val bx = -bandW + (fw + bandW * 2) * shimmerPhase
                p.shader = android.graphics.LinearGradient(
                    bx - bandW, 0f, bx + bandW, 0f,
                    intArrayOf(android.graphics.Color.argb(0, 255, 255, 255),
                        android.graphics.Color.argb(120, 255, 255, 255),
                        android.graphics.Color.argb(0, 255, 255, 255)),
                    floatArrayOf(0f, 0.5f, 1f),
                    android.graphics.Shader.TileMode.CLAMP)
                canvas.save()
                canvas.clipRect(0f, 0f, fw, h)
                canvas.drawRect(tmpRect.apply { set(0f, 0f, fw, h) }, p)
                canvas.restore()
                p.shader = null
                val pulse = 0.5f + 0.5f *
                    kotlin.math.sin(shimmerPhase * Math.PI.toFloat() * 4f)
                // v2.0.9: wider two-layer halo around the playhead
                p.color = android.graphics.Color.argb(
                    (45 + 45 * pulse).toInt(), 197, 181, 255)
                canvas.drawCircle(fw, h / 2f, h * (1.35f + 0.55f * pulse), p)
                p.color = android.graphics.Color.argb(
                    (95 + 95 * pulse).toInt(), 255, 255, 255)
                canvas.drawCircle(fw, h / 2f, h * (0.9f + 0.4f * pulse), p)
                p.color = android.graphics.Color.WHITE
                canvas.drawCircle(fw, h / 2f, h * 0.62f, p)
            }
        }
    }
}

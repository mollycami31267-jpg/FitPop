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
        val packageName: String
    )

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
        return Info(
            title = title,
            artist = artist,
            art = downscale(rawArt, 240),
            durationMs = duration,
            positionMs = position,
            playing = playing,
            packageName = controller.packageName ?: ""
        )
    }

    private fun downscale(bmp: Bitmap?, maxPx: Int): Bitmap? {
        bmp ?: return null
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
            field = v.coerceIn(0f, 1f)
            invalidate()
        }
    var trackColor: Int = Color.argb(56, 255, 255, 255)
    var fillColor: Int = Color.WHITE

    private val p = Paint(Paint.ANTI_ALIAS_FLAG)

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat(); val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val r = h / 2f
        p.style = Paint.Style.FILL
        p.color = trackColor
        canvas.drawRoundRect(RectF(0f, 0f, w, h), r, r, p)
        if (fraction > 0f) {
            p.color = fillColor
            val fw = maxOf(h, w * fraction)
            canvas.drawRoundRect(RectF(0f, 0f, fw, h), r, r, p)
        }
    }
}

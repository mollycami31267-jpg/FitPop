package com.dayue.earbudpopup

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.provider.Settings
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent

/**
 * v2.0.12 optional high-layer host for the Dynamic Island.
 *
 * Why this exists: TYPE_APPLICATION_OVERLAY windows sit BELOW the
 * status bar in Android's window layering, so when the island
 * capsule wraps the punch-hole camera the status-bar icons
 * (notification icons, battery %, NFC, signal…) draw on top of the
 * capsule and cover its content (Dayue's real-device screenshot).
 * TYPE_ACCESSIBILITY_OVERLAY windows are layered above the status
 * bar, which is how Dynamic-Island style apps get a clean capsule.
 *
 * Scope is deliberately minimal and stated to the user in the
 * settings UI and the system accessibility description: this
 * service only lends its WindowManager so the island can be drawn
 * above the status bar. It does not read screen content
 * (canRetrieveWindowContent=false in the config), does not perform
 * gestures or clicks, and collects/uploads nothing (the app has no
 * INTERNET permission). It is optional: without it the island
 * falls back to the normal overlay layer.
 */
class IslandAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        try { super.onServiceConnected() } catch (t: Throwable) {}
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Intentionally empty: we never inspect other apps' UI.
    }

    override fun onInterrupt() {
        // Nothing to interrupt; no feedback is produced.
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        if (instance === this) instance = null
        // v2.0.13: never leave an accessibility-overlay window
        // orphaned when the service goes away (later update/remove
        // through a dead manager can crash on some ROMs)
        try { Popup.onAccessibilityServiceGone() } catch (t: Throwable) {}
        return try { super.onUnbind(intent) } catch (t: Throwable) { false }
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        try { Popup.onAccessibilityServiceGone() } catch (t: Throwable) {}
        try { super.onDestroy() } catch (t: Throwable) {}
    }

    companion object {
        @Volatile
        var instance: IslandAccessibilityService? = null
            private set

        /** True when the user has enabled the service and it is bound. */
        fun isActive(): Boolean = instance != null

        /**
         * True when the service is switched on in system settings
         * (may briefly be true before binding completes). Used only
         * for the settings status line.
         */
        fun isEnabledInSettings(context: Context): Boolean {
            if (instance != null) return true
            return try {
                val enabled = Settings.Secure.getString(
                    context.contentResolver,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
                ) ?: return false
                val needle = "${context.packageName}/" +
                    IslandAccessibilityService::class.java.name
                val needleShort = "${context.packageName}/." +
                    IslandAccessibilityService::class.java.simpleName
                enabled.split(':').any {
                    it.equals(needle, ignoreCase = true) ||
                        it.equals(needleShort, ignoreCase = true)
                }
            } catch (t: Throwable) {
                false
            }
        }

        /**
         * WindowManager + type for island windows. When the
         * accessibility service is bound, its WindowManager with
         * TYPE_ACCESSIBILITY_OVERLAY puts the capsule above the
         * status bar; otherwise the app WindowManager with the
         * normal overlay type (below status-bar icons).
         */
        fun islandWindow(context: Context): Pair<WindowManager, Int> {
            // v2.0.13: any failure here falls back to the normal
            // overlay layer; the island must never crash the app
            val svc = instance
            if (svc != null) {
                try {
                    val wm = svc.getSystemService(Context.WINDOW_SERVICE)
                        as? WindowManager
                    if (wm != null) return wm to
                        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
                } catch (t: Throwable) { /* fall through */ }
            }
            val wm = context.applicationContext
                .getSystemService(Context.WINDOW_SERVICE) as WindowManager
            return wm to
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        }
    }
}

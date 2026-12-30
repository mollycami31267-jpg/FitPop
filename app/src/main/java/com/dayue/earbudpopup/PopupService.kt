package com.dayue.earbudpopup

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.os.ParcelUuid
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import java.util.UUID

object Prefs {
    private const val NAME = "earbud_popup"

    @Volatile private var legacyPrefsCleared = false

    private fun sp(context: Context): SharedPreferences {
        val prefs = context.getSharedPreferences(NAME, Context.MODE_PRIVATE)
        if (!legacyPrefsCleared) {
            legacyPrefsCleared = true
            // v2.0.2 removed all mode-adjustment features; drop their
            // persisted state left over from older versions, once.
            val stale = prefs.all.keys.filter {
                it.startsWith("anc_") || it.startsWith("scene_") ||
                    it.startsWith("eq_")
            }
            if (stale.isNotEmpty()) {
                val e = prefs.edit()
                stale.forEach { e.remove(it) }
                e.apply()
            }
        }
        return prefs
    }

    fun enabled(context: Context): Boolean = sp(context).getBoolean("enabled", true)
    fun setEnabled(context: Context, v: Boolean) =
        sp(context).edit().putBoolean("enabled", v).apply()

    // ---- background library (v1.2) ----
    fun bgPath(context: Context): String? = sp(context).getString("bg_path", null)
    fun setBgPath(context: Context, path: String?) =
        sp(context).edit().putString("bg_path", path).apply()
    fun bgRandom(context: Context): Boolean = sp(context).getBoolean("bg_random", false)
    fun setBgRandom(context: Context, v: Boolean) =
        sp(context).edit().putBoolean("bg_random", v).apply()

    fun bgLibDir(context: Context): java.io.File =
        java.io.File(context.filesDir, "bg_lib").apply { mkdirs() }

    /** Library files, newest first. Migrates the v1.1 single background once. */
    fun bgLibrary(context: Context): List<java.io.File> {
        val dir = bgLibDir(context)
        var files = dir.listFiles()?.filter { it.isFile && it.length() > 0 }
            ?.sortedByDescending { it.lastModified() } ?: emptyList()
        if (files.isEmpty()) {
            val old = bgPath(context)?.let { java.io.File(it) }
            if (old != null && old.exists() && old.length() > 0 &&
                old.parentFile?.absolutePath != dir.absolutePath) {
                try {
                    val dest = java.io.File(dir, "bg_migrated." + old.extension.ifBlank { "gif" })
                    old.copyTo(dest, overwrite = true)
                    setBgPath(context, dest.absolutePath)
                    files = listOf(dest)
                } catch (t: Throwable) { /* keep old path as fallback */ }
            }
        }
        return files
    }

    // ---- personalization (v1.2) ----
    fun welcomeText(context: Context): String =
        sp(context).getString("welcome_text", "Welcome")?.takeIf { it.isNotBlank() } ?: "Welcome"
    fun setWelcomeText(context: Context, v: String) =
        sp(context).edit().putString("welcome_text", v.trim().take(24)).apply()

    /** Auto-dismiss seconds; 0 = never. */
    fun dismissSec(context: Context): Int = sp(context).getInt("dismiss_sec", 5)
    fun setDismissSec(context: Context, v: Int) =
        sp(context).edit().putInt("dismiss_sec", v).apply()

    /** Popup width scale 0.85 / 1.0 / 1.1 (height measured from content). */
    fun sizeScale(context: Context): Float = sp(context).getFloat("size_scale", 1.0f)
    fun setSizeScale(context: Context, v: Float) =
        sp(context).edit().putFloat("size_scale", v).apply()

    fun showIllustration(context: Context): Boolean =
        sp(context).getBoolean("show_illus", true)
    fun setShowIllustration(context: Context, v: Boolean) =
        sp(context).edit().putBoolean("show_illus", v).apply()

    fun vibrate(context: Context): Boolean = sp(context).getBoolean("vibrate", false)
    fun setVibrate(context: Context, v: Boolean) =
        sp(context).edit().putBoolean("vibrate", v).apply()

    /** Low-battery threshold %; 0 = off. */
    fun lowBattThreshold(context: Context): Int = sp(context).getInt("low_batt", 20)
    fun setLowBattThreshold(context: Context, v: Int) =
        sp(context).edit().putInt("low_batt", v).apply()

    fun disconnectFeedback(context: Context): Boolean =
        sp(context).getBoolean("disconnect_feedback", true)
    fun setDisconnectFeedback(context: Context, v: Boolean) =
        sp(context).edit().putBoolean("disconnect_feedback", v).apply()

    /** Built-in gradient theme index (used when no custom background). */
    fun theme(context: Context): Int = sp(context).getInt("theme", 0)
    fun setTheme(context: Context, v: Int) =
        sp(context).edit().putInt("theme", v).apply()

    /** Liquid Glass design (v1.3); off = classic v1.2 look. */
    fun liquidGlass(context: Context): Boolean =
        sp(context).getBoolean("liquid_glass", true)
    fun setLiquidGlass(context: Context, v: Boolean) =
        sp(context).edit().putBoolean("liquid_glass", v).apply()

    /** Show now-playing song in the popup (v1.4); needs notification access. */
    fun nowPlaying(context: Context): Boolean =
        sp(context).getBoolean("now_playing", true)
    fun setNowPlaying(context: Context, v: Boolean) =
        sp(context).edit().putBoolean("now_playing", v).apply()

    /** Dynamic Island morph animation (v2.0.10); default on. */
    fun dynamicIsland(context: Context): Boolean =
        sp(context).getBoolean("dynamic_island", true)
    fun setDynamicIsland(context: Context, v: Boolean) =
        sp(context).edit().putBoolean("dynamic_island", v).apply()

    /** v2.2.0 animation preset: 0 Smooth / 1 Snappy / 2 Bouncy (default, existing feel). */
    fun animPreset(context: Context): Int =
        sp(context).getInt("anim_preset", 2).coerceIn(0, 2)
    fun setAnimPreset(context: Context, v: Int) =
        sp(context).edit().putInt("anim_preset", v.coerceIn(0, 2)).apply()

    /** v2.2.0 adaptive glass quality (LiquidGlass renderScale idea). */
    fun adaptiveGlass(context: Context): Boolean =
        sp(context).getBoolean("adaptive_glass", true)
    fun setAdaptiveGlass(context: Context, v: Boolean) =
        sp(context).edit().putBoolean("adaptive_glass", v).apply()

    /** v2.2.0 quick-alert short capsule hints (low battery / full). */
    fun quickAlerts(context: Context): Boolean =
        sp(context).getBoolean("quick_alerts", true)
    fun setQuickAlerts(context: Context, v: Boolean) =
        sp(context).edit().putBoolean("quick_alerts", v).apply()

    /** v2.3.0 live activities (实况) master switch. */
    fun liveActivity(context: Context): Boolean =
        sp(context).getBoolean("live_activity", true)
    fun setLiveActivity(context: Context, v: Boolean) =
        sp(context).edit().putBoolean("live_activity", v).apply()
    fun chargingLive(context: Context): Boolean =
        sp(context).getBoolean("charging_live", true)
    fun setChargingLive(context: Context, v: Boolean) =
        sp(context).edit().putBoolean("charging_live", v).apply()

    /** v2.0.13: last island/popup exception, shown in settings so a
     *  failure is diagnosable from a screenshot instead of a crash. */
    fun lastIslandError(context: Context): String? =
        try { sp(context).getString("island_last_error", null) }
        catch (t: Throwable) { null }
    fun setLastIslandError(context: Context, v: String?) {
        try {
            sp(context).edit().putString("island_last_error", v).apply()
        } catch (t: Throwable) { /* best effort */ }
    }

    // ---- Dynamic Island position (v2.0.11) ----
    // Offsets in dp from the auto anchor (display cutout centre when
    // the phone has one, else top-centre below the status bar).
    // 0/0 = pure auto alignment with the punch-hole camera.
    fun islandOffsetX(context: Context): Int =
        sp(context).getInt("island_off_x", 0)
    fun islandOffsetY(context: Context): Int =
        sp(context).getInt("island_off_y", 0)
    fun setIslandOffset(context: Context, xDp: Int, yDp: Int) =
        sp(context).edit()
            .putInt("island_off_x", xDp.coerceIn(-160, 160))
            .putInt("island_off_y", yDp.coerceIn(-40, 220))
            .apply()

    /**
     * Cached display-cutout geometry (px), recorded from window
     * insets by MainActivity / the island overlay itself, so the
     * capsule can align to the punch hole before its window is
     * attached. cutoutCx < 0 with checked=true means "this screen
     * has no cutout" (or none reported); screenW guards against
     * stale values after a display/rotation change.
     */
    fun islandCutoutCx(context: Context): Int =
        sp(context).getInt("island_cut_cx", -1)
    fun islandCutoutCy(context: Context): Int =
        sp(context).getInt("island_cut_cy", -1)
    fun islandCutoutScreenW(context: Context): Int =
        sp(context).getInt("island_cut_sw", 0)
    fun islandCutoutChecked(context: Context): Boolean =
        sp(context).getBoolean("island_cut_checked", false)
    fun setIslandCutout(context: Context, cx: Int, cy: Int, screenW: Int) =
        sp(context).edit()
            .putInt("island_cut_cx", cx)
            .putInt("island_cut_cy", cy)
            .putInt("island_cut_sw", screenW)
            .putBoolean("island_cut_checked", true)
            .apply()

    /** Hide the app task from the recents list (v2.0.5); default off. */
    fun hideFromRecents(context: Context): Boolean =
        sp(context).getBoolean("hide_from_recents", false)
    fun setHideFromRecents(context: Context, v: Boolean) =
        sp(context).edit().putBoolean("hide_from_recents", v).apply()

    // ---- custom device name (v1.3.3) ----
    // Per-device mapping keyed by Bluetooth address, plus a global
    // fallback. Empty/absent = real device name (prettified).
    fun customNameFor(context: Context, address: String?): String? =
        address?.let { sp(context).getString("custom_name_$it", null) }
            ?.takeIf { it.isNotBlank() }
    fun customNameGlobal(context: Context): String? =
        sp(context).getString("custom_name_global", null)?.takeIf { it.isNotBlank() }

    /** Save [name] for [address] (if known) and as the global fallback. */
    fun setCustomName(context: Context, address: String?, name: String) {
        val v = name.trim().take(32)
        val e = sp(context).edit()
        if (v.isBlank()) {
            if (address != null) e.remove("custom_name_$address")
            e.remove("custom_name_global")
        } else {
            if (address != null) e.putString("custom_name_$address", v)
            e.putString("custom_name_global", v)
        }
        e.apply()
    }

    fun clearCustomName(context: Context, address: String?) =
        setCustomName(context, address, "")

    /** Last connected device, so settings can name it / show its real name. */
    fun lastDeviceAddress(context: Context): String? =
        sp(context).getString("last_device_addr", null)
    fun lastDeviceRawName(context: Context): String? =
        sp(context).getString("last_device_raw", null)?.takeIf { it.isNotBlank() }
    fun setLastDevice(context: Context, address: String?, rawName: String) {
        sp(context).edit()
            .putString("last_device_addr", address)
            .putString("last_device_raw", rawName)
            .apply()
    }

    /**
     * Built-in prettifying for every brand (v2.0): raw BT names like
     * "DaYue-EDIFIER-Fit900NB" display as "漫步者 Fit900NB";
     * "HUAWEI FreeBuds Pro" as "华为 FreeBuds Pro", etc.
     */
    fun prettify(raw: String): String =
        Universal.prettify(raw, Universal.detectBrand(raw))

    // ---- per-device background binding (v2.0, optional) ----
    fun bgPathFor(context: Context, address: String?): String? =
        address?.let { sp(context).getString("bg_path_$it", null) }
            ?.takeIf { it.isNotBlank() }
    fun setBgPathFor(context: Context, address: String?, path: String?) {
        if (address.isNullOrBlank()) return
        val e = sp(context).edit()
        if (path.isNullOrBlank()) e.remove("bg_path_$address")
        else e.putString("bg_path_$address", path)
        e.apply()
    }

    /** True for names that are really the raw BT name, not a chosen nickname. */
    private fun looksLikeRawName(name: String): Boolean =
        name.contains("EDIFIER", true) && name.contains("Fit900NB", true)

    /**
     * Name shown everywhere (popup, disconnect card, notifications,
     * history): per-device custom name > global custom name > real name.
     * A "custom" name that is just the raw BT name (saved by accident)
     * still gets prettified; any real nickname always wins.
     */
    fun resolveName(context: Context, rawName: String, address: String? = null): String {
        // v2.0: the legacy global nickname belongs to the device it was
        // set for (the last device at the time); it must not leak onto
        // every other brand the user connects. Per-device names win.
        val globalApplies = address == null || address == "test" ||
            address == lastDeviceAddress(context)
        val custom = customNameFor(context, address)
            ?: if (globalApplies) customNameGlobal(context) else null
        return when {
            custom == null -> prettify(rawName)
            looksLikeRawName(custom) -> prettify(custom)
            else -> custom
        }
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED && Prefs.enabled(context)) {
            PopupService.start(context)
        }
    }
}

class PopupService : Service() {
    private val handler = Handler(Looper.getMainLooper())
    private val recent = HashMap<String, Long>()
    private var gatt: BluetoothGatt? = null
    private var scanner: BluetoothLeScanner? = null
    private var scanning = false
    private var lastAirPodsPopupAt = 0L
    private var lastAirPodsSeenAt = 0L
    // address -> display name for devices we showed/tracked this session
    private val tracked = HashMap<String, String>()
    private val lowBattNotified = HashSet<String>()
    private var wiredTracked = false
    @Volatile private var lastAirPods: AirPodsData? = null

    private val periodicScan = object : Runnable {
        override fun run() {
            // Short low-power burst every 45s so opening the AirPods case
            // (lid-open advertisement) can pop up even without a connect event.
            startScanBurst(6000)
            handler.postDelayed(this, 45_000)
        }
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val data = result.scanRecord
                ?.getManufacturerSpecificData(0x004C) ?: return
            val airPods = AirPodsParser.parse(data) ?: return
            lastAirPods = airPods
            lastAirPodsSeenAt = System.currentTimeMillis()
            listOf(airPods.left, airPods.right).filter { it in 0..100 }.minOrNull()
                ?.let { checkLowBattery("airpods", Prefs.resolveName(this@PopupService, airPods.modelName, "airpods"), it) }
            if (Popup.updateAirPods(airPods)) return
            // Not showing: only auto-pop for lid-open when the user actually
            // has AirPods/Beats bonded (avoid strangers' AirPods nearby),
            // and at most once a minute.
            val now = System.currentTimeMillis()
            if (airPods.lidOpen && now - lastAirPodsPopupAt > 60_000 &&
                hasBondedAirPods() && !Popup.showing) {
                lastAirPodsPopupAt = now
                val prof = Universal.profile(airPods.modelName, "airpods")
                Universal.saveProfile(this@PopupService, prof)
                Popup.show(this@PopupService, Prefs.resolveName(this@PopupService, airPods.modelName, "airpods"), -1, "airpods", airPods, profile = prof)
            }
        }

        override fun onScanFailed(errorCode: Int) {
            scanning = false
        }
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                BluetoothDevice.ACTION_ACL_CONNECTED -> {
                    val device = deviceFrom(intent) ?: return
                    if (isAudioDevice(device)) onConnected(device)
                }
                BluetoothDevice.ACTION_ACL_DISCONNECTED -> {
                    deviceFrom(intent)?.let { onDisconnected(it) }
                }
                BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED -> {
                    val state = intent.getIntExtra(BluetoothProfile.EXTRA_STATE, -1)
                    if (state == BluetoothProfile.STATE_CONNECTED) {
                        deviceFrom(intent)?.let { onConnected(it) }
                    } else if (state == BluetoothProfile.STATE_DISCONNECTED) {
                        deviceFrom(intent)?.let { onDisconnected(it) }
                    }
                }
                Intent.ACTION_HEADSET_PLUG -> {
                    val rawWired = intent.getStringExtra("name")?.takeIf { it.isNotBlank() } ?: "有线耳机"
                    val name = Prefs.resolveName(this@PopupService, rawWired, "wired")
                    if (intent.getIntExtra("state", 0) == 1) {
                        if (!debounced("wired")) {
                            wiredTracked = true
                            val prof = Universal.profile(rawWired, "wired", wired = true)
                            Popup.show(this@PopupService, name, -1, "wired", profile = prof)
                            handler.post {
                                History.add(this@PopupService, true, name, -1)
                                Universal.saveProfile(this@PopupService, prof)
                            }
                        }
                    } else if (wiredTracked) {
                        wiredTracked = false
                        History.add(this@PopupService, false, name, -1)
                        Popup.showDisconnected(this@PopupService, name)
                    }
                }
                // Hidden API broadcast some ROMs send with battery level.
                "android.bluetooth.device.action.BATTERY_LEVEL_CHANGED" -> {
                    val level = intent.getIntExtra("android.bluetooth.device.extra.BATTERY_LEVEL", -1)
                    val device = deviceFrom(intent)
                    if (level in 0..100) {
                        val name = device?.let { Prefs.resolveName(this@PopupService, deviceName(this@PopupService, it), try { it.address } catch (t: Throwable) { null }) }
                        onBattery(device?.address, name, level)
                    }
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        startForegroundWithNotification()
        val filter = IntentFilter().apply {
            addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
            addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
            addAction(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED)
            addAction(Intent.ACTION_HEADSET_PLUG)
            addAction("android.bluetooth.device.action.BATTERY_LEVEL_CHANGED")
        }
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(receiver, filter)
        }
        handler.postDelayed(periodicScan, 3000)
        // v2.1.8: prewarm popup assets while idle
        handler.post { Popup.prewarm(this) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    // v2.0.21: landscape hides the island capsule; Popup also
    // watches via application ComponentCallbacks, this is the
    // service-side belt-and-braces path.
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        try { Popup.onOrientationChanged(this, newConfig) }
        catch (t: Throwable) { /* never crash the service */ }
    }

    override fun onDestroy() {
        serviceRunning = false
        connectedDeviceName = null
        connectedAddress = null
        connectedBattery = -1
        handler.removeCallbacks(periodicScan)
        stopScan()
        try { unregisterReceiver(receiver) } catch (t: Throwable) {}
        closeGatt()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startForegroundWithNotification() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "FitPop", NotificationManager.IMPORTANCE_LOW)
                .apply { description = "监听耳机连接并弹窗" }
        )
        serviceRunning = true
        val notification: Notification = buildNotification(this)
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } else {
            startForeground(1, notification)
        }
    }

    private fun deviceFrom(intent: Intent): BluetoothDevice? =
        if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
        }

    private fun isAudioDevice(device: BluetoothDevice): Boolean {
        return try {
            val cls = device.bluetoothClass ?: return true
            if (cls.majorDeviceClass == BluetoothClass.Device.Major.AUDIO_VIDEO) true
            else when (cls.deviceClass) {
                BluetoothClass.Device.AUDIO_VIDEO_HEADPHONES,
                BluetoothClass.Device.AUDIO_VIDEO_WEARABLE_HEADSET,
                BluetoothClass.Device.AUDIO_VIDEO_HANDSFREE,
                BluetoothClass.Device.AUDIO_VIDEO_HIFI_AUDIO -> true
                else -> cls.majorDeviceClass == BluetoothClass.Device.Major.UNCATEGORIZED
            }
        } catch (t: Throwable) {
            true
        }
    }

    private fun debounced(key: String): Boolean {
        val now = System.currentTimeMillis()
        val last = recent[key] ?: 0L
        if (now - last < 10_000) return true
        recent[key] = now
        return false
    }

    private fun onConnected(device: BluetoothDevice) {
        val address = try { device.address } catch (t: Throwable) { null }
        if (debounced(address ?: device.toString())) return
        val rawName = deviceName(this, device)
        // Resolve before updating last-device so a legacy global
        // nickname never leaks onto a newly connected brand (v2.0).
        val name = Prefs.resolveName(this, rawName, address)
        val profile = Universal.profileOf(this, device)
        val battery = reflectionBattery(device)
        val freshAirPods = lastAirPods?.takeIf {
            System.currentTimeMillis() - lastAirPodsSeenAt < 30_000
        }
        val looksLikeAirPods = rawName.contains("AirPods", true) ||
            rawName.contains("Beats", true) || rawName.contains("Powerbeats", true)
        if (address != null) {
            tracked[address] = name
            lowBattNotified.remove(address)
        }
        connectedDeviceName = name
        connectedAddress = address
        connectedBattery = if (battery in 0..100) battery else -1
        // v2.1.8 latency: popup FIRST. History JSON, profile/prefs
        // writes, notification refresh, BLE scan and GATT battery
        // all run after the card is on screen — none of them may
        // sit between the connect broadcast and the popup.
        Popup.show(
            this, name, battery, address,
            airPods = if (looksLikeAirPods) freshAirPods else null,
            profile = profile
        )
        handler.post {
            try {
                Universal.saveProfile(this, profile)
                Prefs.setLastDevice(this, address, rawName)
                History.add(this, true, name, battery)
                refreshNotification(this)
                if (battery in 0..100) {
                    updateNotification(name, battery)
                    checkLowBattery(address, name, battery)
                }
                startScanBurst(20_000)
                if (battery !in 0..100 && freshAirPods == null)
                    readGattBattery(device)
            } catch (t: Throwable) { /* bookkeeping best-effort */ }
        }
    }

    private fun onDisconnected(device: BluetoothDevice) {
        val address = try { device.address } catch (t: Throwable) { null } ?: return
        val name = tracked.remove(address) ?: return // only devices we tracked
        if (connectedAddress == address || connectedDeviceName == name) {
            connectedDeviceName = null
            connectedAddress = null
            connectedBattery = -1
            refreshNotification(this)
        }
        lowBattNotified.remove(address)
        recent.remove(address)
        History.add(this, false, name, -1)
        Popup.showDisconnected(this, name)
    }

    /** Central battery update: popup, notification, low-battery reminder. */
    private fun onBattery(address: String?, name: String?, level: Int) {
        if (level !in 0..100) return
        Popup.updateBattery(address, level)
        if (name != null) {
            updateNotification(name, level)
            checkLowBattery(address, name, level)
        }
    }

    private fun checkLowBattery(address: String?, name: String, level: Int) {
        val th = Prefs.lowBattThreshold(this)
        if (th <= 0 || level > th) return
        val key = address ?: name
        if (!lowBattNotified.add(key)) return // once per connection
        try {
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(
                NotificationChannel("low_battery", "低电量提醒",
                    NotificationManager.IMPORTANCE_DEFAULT)
                    .apply { description = "耳机电量过低时提醒" }
            )
            val open = PendingIntent.getActivity(
                this, 0, Intent(this, MainActivity::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val n = Notification.Builder(this, "low_battery")
                .setContentTitle("$name 电量低")
                .setContentText("当前电量 $level%，记得充电")
                .setSmallIcon(R.drawable.ic_stat_earbuds)
                .setContentIntent(open)
                .setAutoCancel(true)
                .build()
            nm.notify(2, n)
        } catch (t: Throwable) { /* reminder is best-effort */ }
    }

    /** BLE Battery Service (0x180F / 0x2A19) fallback, short timeout. */
    private fun readGattBattery(device: BluetoothDevice) {
        val gattAddress = try { device.address } catch (t: Throwable) { null }
        val gattName = Prefs.resolveName(this, deviceName(this, device), gattAddress)
        if (Build.VERSION.SDK_INT >= 31 &&
            checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
        ) return
        closeGatt()
        val address = try { device.address } catch (t: Throwable) { null }
        val callback = object : BluetoothGattCallback() {
            override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    try { g.discoverServices() } catch (t: Throwable) { closeGatt() }
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    closeGatt()
                }
            }

            override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
                try {
                    val service = g.getService(UUID.fromString("0000180f-0000-1000-8000-00805f9b34fb"))
                    val ch = service?.getCharacteristic(
                        UUID.fromString("00002a19-0000-1000-8000-00805f9b34fb"))
                    if (ch == null || !g.readCharacteristic(ch)) closeGatt()
                } catch (t: Throwable) { closeGatt() }
            }

            @Deprecated("Deprecated in Java")
            override fun onCharacteristicRead(
                g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int
            ) {
                @Suppress("DEPRECATION")
                val value = characteristic.value
                if (status == BluetoothGatt.GATT_SUCCESS && value != null && value.isNotEmpty()) {
                    onBattery(address, gattName, value[0].toInt() and 0xFF)
                }
                closeGatt()
            }

            override fun onCharacteristicRead(
                g: BluetoothGatt, characteristic: BluetoothGattCharacteristic,
                value: ByteArray, status: Int
            ) {
                if (status == BluetoothGatt.GATT_SUCCESS && value.isNotEmpty()) {
                    onBattery(address, gattName, value[0].toInt() and 0xFF)
                }
                closeGatt()
            }
        }
        try {
            gatt = if (Build.VERSION.SDK_INT >= 23) {
                device.connectGatt(this, false, callback, BluetoothDevice.TRANSPORT_LE)
            } else {
                device.connectGatt(this, false, callback)
            }
            handler.postDelayed({ closeGatt() }, 8000)
        } catch (t: Throwable) {
            closeGatt()
        }
    }

    private fun closeGatt() {
        try { gatt?.disconnect() } catch (t: Throwable) {}
        try { gatt?.close() } catch (t: Throwable) {}
        gatt = null
    }

    private fun updateNotification(name: String, battery: Int) {
        if (connectedDeviceName == name && battery in 0..100)
            connectedBattery = battery
        refreshNotification(this)
    }

    private fun hasScanPermission(): Boolean =
        if (Build.VERSION.SDK_INT >= 31) {
            checkSelfPermission(android.Manifest.permission.BLUETOOTH_SCAN) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED
        }

    private fun hasBondedAirPods(): Boolean {
        if (Build.VERSION.SDK_INT >= 31 &&
            checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT) !=
            PackageManager.PERMISSION_GRANTED
        ) return false
        return try {
            val adapter = getSystemService(BluetoothManager::class.java)?.adapter
            adapter?.bondedDevices?.any {
                val n = deviceName(this, it)
                n.contains("AirPods", true) || n.contains("Beats", true) ||
                    n.contains("Powerbeats", true)
            } ?: false
        } catch (t: Throwable) {
            false
        }
    }

    /** Low-power BLE scan burst for Apple manufacturer data. */
    private fun startScanBurst(durationMs: Long) {
        if (scanning || !hasScanPermission()) return
        try {
            val adapter = getSystemService(BluetoothManager::class.java)?.adapter ?: return
            if (!adapter.isEnabled) return
            scanner = adapter.bluetoothLeScanner ?: return
            val filter = ScanFilter.Builder()
                .setManufacturerData(0x004C, ByteArray(0))
                .build()
            val settings = ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_POWER)
                .setReportDelay(0)
                .build()
            scanner?.startScan(listOf(filter), settings, scanCallback)
            scanning = true
            handler.postDelayed({ stopScan() }, durationMs)
        } catch (t: Throwable) {
            scanning = false
        }
    }

    private fun stopScan() {
        if (!scanning) return
        scanning = false
        try { scanner?.stopScan(scanCallback) } catch (t: Throwable) {}
    }

    companion object {
        private const val CHANNEL = "earbud_popup"

        // Currently connected device (foreground notification text).
        @Volatile var connectedDeviceName: String? = null
        @Volatile var connectedAddress: String? = null
        @Volatile var connectedBattery: Int = -1
        @Volatile var serviceRunning: Boolean = false

        /** Foreground notification: connected device + battery. */
        fun buildNotification(context: Context): Notification {
            val open = PendingIntent.getActivity(
                context, 0, Intent(context, MainActivity::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val name = connectedDeviceName
            val text = when {
                name != null && connectedBattery in 0..100 ->
                    "$name · 电量 $connectedBattery%"
                name != null -> name
                else -> "耳机连接时会自动弹窗"
            }
            return Notification.Builder(context, CHANNEL)
                .setContentTitle("FitPop 运行中")
                .setContentText(text)
                .setSmallIcon(R.drawable.ic_stat_earbuds)
                .setContentIntent(open)
                .setOngoing(true)
                .build()
        }

        fun refreshNotification(context: Context) {
            if (!serviceRunning) return
            try {
                context.getSystemService(NotificationManager::class.java)
                    .notify(1, buildNotification(context))
            } catch (t: Throwable) { /* best-effort */ }
        }

        fun start(context: Context) {
            val intent = Intent(context, PopupService::class.java)
            try {
                if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent)
                else context.startService(intent)
            } catch (t: Throwable) { /* background restrictions; UI toggle can retry */ }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, PopupService::class.java))
        }

        fun deviceName(context: Context, device: BluetoothDevice): String {
            if (Build.VERSION.SDK_INT >= 31 &&
                context.checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT) !=
                PackageManager.PERMISSION_GRANTED
            ) return "蓝牙耳机"
            return try {
                device.name?.takeIf { it.isNotBlank() } ?: "蓝牙耳机"
            } catch (t: Throwable) {
                "蓝牙耳机"
            }
        }

        /** Hidden BluetoothDevice.getBatteryLevel(), -1 when unknown. */
        fun reflectionBattery(device: BluetoothDevice): Int {
            return try {
                val m = device.javaClass.getMethod("getBatteryLevel")
                (m.invoke(device) as? Int) ?: -1
            } catch (t: Throwable) {
                -1
            }
        }
    }
}

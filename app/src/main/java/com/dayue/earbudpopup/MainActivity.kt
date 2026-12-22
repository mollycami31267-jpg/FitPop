package com.dayue.earbudpopup

import android.Manifest
import android.app.Activity
import android.app.ActivityManager
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.Gravity
import android.view.KeyEvent
import android.graphics.drawable.AnimatedImageDrawable
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.GridLayout
import android.widget.ImageView
import java.io.File
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {
    private lateinit var statusText: TextView
    private lateinit var permText: TextView
    private lateinit var devicesText: TextView
    private lateinit var enableSwitch: Switch
    private lateinit var bgPreview: ImageView
    private lateinit var bgStatus: TextView
    private lateinit var bgGrid: GridLayout
    private lateinit var historyText: TextView
    private lateinit var historyStats: TextView
    private var previewName: TextView? = null
    private var customNameHint: TextView? = null
    private var customNameInput: EditText? = null
    private var npStatus: TextView? = null
    private var npMini: LinearLayout? = null
    private var npArt: ImageView? = null
    private var npTitle: TextView? = null
    private var npArtist: TextView? = null
    private var npProgress: ProgressLineView? = null
    private var npPlayIcon: MediaIconView? = null
    private var npWatcher: NowPlaying.Watcher? = null
    private var npPlaying = false
    private var currentDeviceText: TextView? = null
    private val npHandler = Handler(Looper.getMainLooper())
    private val npTicker = object : Runnable {
        override fun run() {
            npWatcher?.refresh()
            npHandler.postDelayed(this, 1000)
        }
    }
    private var lastBgKey: String? = null
    private var hideRecentsHint: TextView? = null
    private var userLeftHint = false
    private var bgGeneration = 0
    private var previewAnimated: AnimatedImageDrawable? = null
    private val chipUpdaters = mutableListOf<() -> Unit>()
    private val switchUpdaters = mutableListOf<() -> Unit>()

    /**
     * v2.0.5: apply the "hide from recents" setting to this app's
     * task. Dynamic via AppTask (not manifest excludeFromRecents)
     * so the switch can restore visibility. Only affects the
     * recents list — launcher icon, popup overlay, foreground
     * service and Bluetooth listening are untouched.
     */
    private fun applyExcludeFromRecents() {
        try {
            val am = getSystemService(ACTIVITY_SERVICE) as ActivityManager
            val hide = Prefs.hideFromRecents(this)
            am.appTasks.forEach { it.setExcludeFromRecents(hide) }
        } catch (t: Throwable) { /* some OEM ROMs may reject; keep app usable */ }
        updateHideRecentsHint()
    }

    private fun updateHideRecentsHint() {
        val hint = hideRecentsHint ?: return
        hint.text = if (Prefs.hideFromRecents(this))
            "当前：隐藏已开启。离开主界面后会自动移除任务卡片，可从桌面图标打开。弹窗和后台监听不受影响。"
        else
            "当前：隐藏未开启。开启后将退出主界面，之后不会出现在最近任务列表，可从桌面图标打开。弹窗和后台监听不受影响。"
    }

    /**
     * v2.0.6: setExcludeFromRecents alone does not refresh the
     * recents list on Honor/Huawei MagicOS for an existing task
     * (verified on device: card stayed). So when hiding is on and
     * the user leaves (Home / recents gesture), finish and remove
     * the task outright. PopupService is an independent foreground
     * service, so popup overlay and Bluetooth listening keep
     * running. Reopening from the launcher icon recreates the
     * activity; leaving again removes it again.
     */
    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        userLeftHint = true
    }

    override fun onStop() {
        super.onStop()
        if (userLeftHint && !isChangingConfigurations && !isFinishing &&
            Prefs.hideFromRecents(this)) {
            finishAndRemoveTask()
        }
        userLeftHint = false
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        applyExcludeFromRecents()
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()
        val glass = Prefs.liquidGlass(this)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            if (!glass) setBackgroundColor(Palette.BG)
        }

        // Header
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(24), dp(if (glass) 44 else 36), dp(24), dp(if (glass) 10 else 22))
            if (!glass) background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(Color.parseColor("#1E0F4D"), Palette.VIOLET_DEEP,
                    Color.parseColor("#9D7BFF"))
            )
        }
        val headerIcon = ImageView(this).apply {
            setImageResource(R.drawable.ic_launcher_art)
            scaleType = ImageView.ScaleType.CENTER_CROP
            clipToOutline = true
            outlineProvider = object : android.view.ViewOutlineProvider() {
                override fun getOutline(v: android.view.View, o: android.graphics.Outline) {
                    o.setRoundRect(0, 0, v.width, v.height, dp(28).toFloat())
                }
            }
            elevation = dp(10).toFloat()
            contentDescription = "FitPop"
        }
        header.addView(headerIcon, LinearLayout.LayoutParams(dp(104), dp(104)).apply {
            bottomMargin = dp(14)
        })
        header.addView(TextView(this).apply {
            text = "FitPop"
            textSize = 32f
            setTextColor(if (glass) Palette.INK2 else Color.WHITE)
            typeface = if (glass) Typeface.create("sans-serif-medium", Typeface.NORMAL)
                else Typeface.DEFAULT_BOLD
            if (glass) letterSpacing = 0.01f
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(4))
        })
        header.addView(TextView(this).apply {
            text = "通用耳机助手 · 全品牌耳机弹窗"
            textSize = 14f
            letterSpacing = 0.04f
            setTextColor(if (glass) Palette.SECONDARY else Color.parseColor("#E6E1FF"))
            if (!glass) setShadowLayer(dp(2).toFloat(), 0f, dp(1).toFloat(),
                Color.argb(120, 20, 10, 60))
            gravity = Gravity.CENTER
        })
        root.addView(header)

        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(16), dp(18), dp(28))
        }

        fun card(): LinearLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(18), dp(20), dp(18))
            background = if (glass) Glass.drawable(this@MainActivity, 24, GlassVariant.LIGHT)
            else GradientDrawable().apply {
                setColor(Color.WHITE)
                cornerRadius = dp(24).toFloat()
                setStroke(dp(1), Color.parseColor("#E7E1F7"))
            }
            elevation = dp(if (glass) 2 else 2).toFloat()
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(if (glass) 12 else 14) }
        }
        fun title(t: String) = TextView(this).apply {
            text = t
            textSize = 16f
            letterSpacing = 0.01f
            compoundDrawablePadding = dp(8)
            setCompoundDrawablesWithIntrinsicBounds(
                GradientDrawable().apply {
                    cornerRadius = dp(2).toFloat()
                    setColors(intArrayOf(Palette.VIOLET_DEEP, Palette.PINK))
                    orientation = GradientDrawable.Orientation.TOP_BOTTOM
                    setSize(dp(4), dp(16))
                }, null, null, null)
            setTextColor(if (glass) Palette.INK2 else Palette.INK)
            typeface = if (glass) Typeface.create("sans-serif-medium", Typeface.NORMAL)
                else Typeface.DEFAULT_BOLD
            setPadding(0, 0, 0, dp(8))
        }
        fun bodyText(t: String) = TextView(this).apply {
            text = t
            textSize = 14f
            setTextColor(if (glass) Palette.SECONDARY else Palette.MUTED)
            setLineSpacing(0f, 1.32f)
        }
        fun primaryButton(t: String, onClick: () -> Unit) = Button(this).apply {
            text = t
            textSize = 15f
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
            isAllCaps = false
            background = if (glass) Glass.drawable(this@MainActivity, 14,
                GlassVariant.TINTED, Palette.ACCENT)
            else GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(Palette.VIOLET_DEEP, Palette.VIOLET, Palette.PINK)
            ).apply { cornerRadius = dp(16).toFloat() }
            elevation = dp(4).toFloat()
            Glass.pressMorph(this)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(50)
            ).apply { topMargin = dp(10) }
            setOnClickListener { onClick() }
        }
        fun ghostButton(t: String, onClick: () -> Unit) = Button(this).apply {
            text = t
            textSize = 14f
            setTextColor(if (glass) Palette.ACCENT else Palette.VIOLET)
            isAllCaps = false
            background = if (glass) Glass.drawable(this@MainActivity, 12, GlassVariant.LIGHT)
            else GradientDrawable().apply {
                setColor(Color.parseColor("#F1EDFF"))
                cornerRadius = dp(16).toFloat()
                setStroke(dp(1), Color.parseColor("#DDD2FF"))
            }
            Glass.pressMorph(this)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(46)
            ).apply { topMargin = dp(8) }
            setOnClickListener { onClick() }
        }

        // chip selector row: options = label to value; get/set via prefs
        fun <T> chipRow(
            label: String, options: List<Pair<String, T>>,
            get: () -> T, set: (T) -> Unit
        ): LinearLayout {
            val wrap = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, dp(6), 0, dp(2))
            }
            wrap.addView(bodyText(label))
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, dp(6), 0, 0)
            }
            val chips = mutableListOf<Pair<T, TextView>>()
            // v2.0.4: sliding selection pill behind the chips — the
            // highlight glides to the tapped chip instead of the
            // background teleporting between them.
            val indicator = android.view.View(this).apply {
                background = if (glass) Glass.drawable(this@MainActivity, 18,
                    GlassVariant.TINTED, Palette.ACCENT)
                else GradientDrawable().apply {
                    cornerRadius = dp(18).toFloat()
                    setColor(Palette.VIOLET)
                }
            }
            val rowWrap = FrameLayout(this)
            var indicatorPlaced = false
            fun moveIndicator(chip: TextView, animate: Boolean) {
                chip.post {
                    val targetX = chip.left.toFloat()
                    val targetW = chip.width
                    if (targetW <= 0) return@post
                    val lp = indicator.layoutParams as? FrameLayout.LayoutParams
                        ?: FrameLayout.LayoutParams(targetW, chip.height)
                    if (!animate || !indicatorPlaced) {
                        lp.width = targetW; lp.height = chip.height
                        indicator.layoutParams = lp
                        indicator.translationX = targetX
                        indicatorPlaced = true
                    } else {
                        val fromX = indicator.translationX
                        val fromW = lp.width
                        android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
                            duration = 340
                            interpolator = Motion.popSoft
                            addUpdateListener {
                                val t = it.animatedValue as Float
                                indicator.translationX = fromX + (targetX - fromX) * t
                                lp.width = (fromW + (targetW - fromW) * t).toInt()
                                lp.height = chip.height
                                indicator.layoutParams = lp
                            }
                            start()
                        }
                    }
                }
            }
            fun restyle(animate: Boolean = false) {
                val cur = get()
                for ((v, chip) in chips) {
                    val sel = v == cur
                    chip.setTextColor(if (sel) Color.WHITE
                        else if (glass) Palette.INK2 else Palette.VIOLET)
                    chip.background = if (glass) {
                        if (sel) null
                        else Glass.drawable(this@MainActivity, 18, GlassVariant.LIGHT)
                    } else if (sel) null else GradientDrawable().apply {
                        cornerRadius = dp(18).toFloat()
                        setColor(Color.parseColor("#F1EDFF"))
                        setStroke(dp(1), Color.parseColor("#DDD2FF"))
                    }
                    if (sel) moveIndicator(chip, animate)
                }
            }
            for ((text, value) in options) {
                val chip = TextView(this).apply {
                    this.text = text
                    textSize = 13f
                    gravity = Gravity.CENTER
                    setPadding(dp(12), dp(7), dp(12), dp(7))
                    isClickable = true
                    if (glass) Glass.pressMorph(this)
                    setOnClickListener { set(value); restyle(animate = true) }
                }
                chips.add(value to chip)
                row.addView(chip, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(8) })
            }
            chipUpdaters.add { restyle() }
            rowWrap.addView(indicator, FrameLayout.LayoutParams(0, 0))
            rowWrap.addView(row, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT))
            restyle()
            wrap.addView(android.widget.HorizontalScrollView(this).apply {
                isHorizontalScrollBarEnabled = false
                addView(rowWrap)
            })
            return wrap
        }
        fun switchRow(label: String, get: () -> Boolean, set: (Boolean) -> Unit): LinearLayout {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(6), 0, dp(2))
            }
            row.addView(bodyText(label), LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            val sw = Switch(this).apply {
                isChecked = get()
                tintGlassSwitch(this)
                setOnCheckedChangeListener { v, checked ->
                    set(checked)
                    // v2.0.4: elastic pop on toggle
                    // v2.0.7: + spring settle and a label nudge
                    v.animate().cancel()
                    v.scaleX = 0.82f; v.scaleY = 0.82f
                    v.animate().scaleX(1f).scaleY(1f).setDuration(460)
                        .setInterpolator(Motion.spring).start()
                    val label = row.getChildAt(0)
                    label.animate().cancel()
                    label.translationX = if (checked) dp(5).toFloat() else -dp(3).toFloat()
                    label.animate().translationX(0f).setDuration(440)
                        .setInterpolator(Motion.springSoft).start()
                }
            }
            switchUpdaters.add { if (sw.isChecked != get()) sw.isChecked = get() }
            row.addView(sw)
            return row
        }

        // Enable card
        val enableCard = card()
        val switchRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        switchRow.addView(TextView(this).apply {
            text = "连接时弹窗"
            textSize = 17f
            setTextColor(if (glass) Palette.INK2 else Palette.INK)
            typeface = Typeface.DEFAULT_BOLD
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        enableSwitch = Switch(this).apply {
            isChecked = Prefs.enabled(this@MainActivity)
            tintGlassSwitch(this)
            setOnCheckedChangeListener { v, checked ->
                v.animate().cancel()
                v.scaleX = 0.82f; v.scaleY = 0.82f
                v.animate().scaleX(1f).scaleY(1f).setDuration(380)
                    .setInterpolator(Motion.pop).start()
                Prefs.setEnabled(this@MainActivity, checked)
                if (checked) {
                    PopupService.start(this@MainActivity)
                    toast("已开启，连接耳机试试")
                } else {
                    PopupService.stop(this@MainActivity)
                    toast("已关闭")
                }
                refresh()
            }
        }
        switchRow.addView(enableSwitch)
        enableCard.addView(switchRow)
        statusText = bodyText("")
        enableCard.addView(statusText)
        enableCard.addView(primaryButton("测试弹窗") {
            if (Popup.canShow(this)) {
                val raw = Prefs.lastDeviceRawName(this) ?: "蓝牙耳机（示例）"
                Popup.show(this, Prefs.resolveName(this, raw,
                    Prefs.lastDeviceAddress(this)), 86, "test", test = true,
                    profile = Universal.lastProfile(this))
            } else {
                toast("先授予悬浮窗权限")
                requestOverlay()
            }
        })
        body.addView(enableCard)

        // Current device card (v2.0 universal): brand/type/capabilities
        val currentCard = card()
        currentCard.addView(title("当前设备"))
        currentDeviceText = bodyText("")
        currentCard.addView(currentDeviceText)
        body.addView(currentCard)

        // Supported brands / honest tiers (v2.0)
        val supportCard = card()
        supportCard.addView(title("支持的品牌与耳机类型"))
        supportCard.addView(bodyText(
            "真无线入耳、头戴式、贴耳式、颈挂式、有线耳机都能弹窗。\n\n" +
            Universal.SUPPORT_TIERS_TEXT))
        body.addView(supportCard)

        // Now playing card (v1.4)
        val npCard = card()
        npCard.addView(title("正在播放"))
        npCard.addView(bodyText(
            "耳机连接弹窗里显示当前歌曲的封面、歌名、歌手和播放进度，" +
            "切歌不用解锁看手机。读取歌曲信息需要「通知使用权」权限：" +
            "本 App 只用它读取正在播放的歌曲，不看通知内容，不上传任何数据。"))
        npStatus = bodyText("")
        npCard.addView(npStatus)
        npCard.addView(switchRow("在弹窗显示正在播放",
            { Prefs.nowPlaying(this) }) { v ->
            Prefs.setNowPlaying(this, v)
            toast(if (v) "已开启，点测试弹窗看看" else "已关闭")
            refreshNowPlaying()
        })
        npCard.addView(ghostButton("打开「通知使用权」设置") {
            try {
                startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                toast("在列表里找到「FitPop」并允许")
            } catch (t: Throwable) {
                toast("打不开系统设置，请到 设置 → 通知使用权 里手动开启")
            }
        })
        // mini player (visible when something is playing)
        val mini = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(10), dp(8), dp(10))
            background = if (glass) Glass.drawable(this@MainActivity, 16, GlassVariant.LIGHT)
            else GradientDrawable().apply {
                setColor(Color.parseColor("#F2F0FA"))
                cornerRadius = dp(16).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(10) }
            visibility = android.view.View.GONE
        }
        val artWrap = FrameLayout(this).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(Palette.INDIGO, Palette.VIOLET)
            ).apply { cornerRadius = dp(10).toFloat() }
            clipToOutline = true
            outlineProvider = object : android.view.ViewOutlineProvider() {
                override fun getOutline(v: android.view.View, o: android.graphics.Outline) {
                    o.setRoundRect(0, 0, v.width, v.height, dp(10).toFloat())
                }
            }
        }
        artWrap.addView(TextView(this).apply {
            text = "♪"; textSize = 20f; setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
        }, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT))
        npArt = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
        }
        artWrap.addView(npArt, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT))
        mini.addView(artWrap, LinearLayout.LayoutParams(dp(48), dp(48)))
        val npTexts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
        }
        npTitle = TextView(this).apply {
            textSize = 15f
            setTextColor(if (glass) Palette.INK2 else Palette.INK)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        npArtist = TextView(this).apply {
            textSize = 12f
            setTextColor(if (glass) Palette.SECONDARY else Palette.MUTED)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        npProgress = ProgressLineView(this).apply {
            trackColor = Color.argb(40, 120, 120, 128)
            fillColor = Palette.ACCENT
        }
        npTexts.addView(npTitle)
        npTexts.addView(npArtist)
        npTexts.addView(npProgress, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(3)).apply { topMargin = dp(6) })
        mini.addView(npTexts, LinearLayout.LayoutParams(0,
            LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = dp(12) })
        fun npBtn(kind: Int, onClick: () -> Unit): FrameLayout {
            val icon = MediaIconView(this, kind,
                if (glass) Palette.INK2 else Palette.INK)
            if (kind == 1) npPlayIcon = icon
            return FrameLayout(this).apply {
                isClickable = true
                if (glass) Glass.pressMorph(this)
                addView(icon, FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER))
                layoutParams = LinearLayout.LayoutParams(dp(40), dp(44))
                setOnClickListener { onClick() }
            }
        }
        mini.addView(npBtn(0) {
            npTransport({ it.skipToPrevious() }, KeyEvent.KEYCODE_MEDIA_PREVIOUS)
        })
        mini.addView(npBtn(1) {
            npTransport({ tc -> if (npPlaying) tc.pause() else tc.play() },
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
        })
        mini.addView(npBtn(3) {
            npTransport({ it.skipToNext() }, KeyEvent.KEYCODE_MEDIA_NEXT)
        })
        npMini = mini
        npCard.addView(mini)
        body.addView(npCard)

        // Permissions card
        val permCard = card()
        permCard.addView(title("权限与后台"))
        permText = bodyText("")
        permCard.addView(permText)
        permCard.addView(ghostButton("授予悬浮窗权限") { requestOverlay() })
        permCard.addView(ghostButton("授予蓝牙 / 通知权限") { requestRuntimePermissions() })
        permCard.addView(ghostButton("忽略电池优化（防后台被杀）") { requestBatteryExemption() })
        permCard.addView(bodyText(
            "\n华为手机还建议：设置 → 应用 → FitPop → 电池，允许「自启动」和「后台活动」；" +
            "并在最近任务里把本 App 锁定。这样息屏或清后台后也能弹窗。"
        ))
        body.addView(permCard)

        // Custom background card
        val bgCard = card()
        bgCard.addView(title("弹窗背景"))
        bgStatus = bodyText("")
        bgCard.addView(bgStatus)
        bgPreview = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(Palette.INDIGO, Palette.VIOLET)
            ).apply { cornerRadius = dp(18).toFloat() }
            clipToOutline = true
            outlineProvider = object : android.view.ViewOutlineProvider() {
                override fun getOutline(v: android.view.View, outline: android.graphics.Outline) {
                    outline.setRoundRect(0, 0, v.width, v.height, dp(18).toFloat())
                }
            }
        }
        // preview frame: approx aspect of the compact popup card
        // (height now measured from content, ~0.72 x width with music row),
        // with a glass popup mock overlaid so the preview matches reality
        val previewWrap = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                ((resources.displayMetrics.widthPixels - dp(64)) * 0.72f).toInt()
            ).apply { topMargin = dp(10) }
            clipToOutline = true
            outlineProvider = object : android.view.ViewOutlineProvider() {
                override fun getOutline(v: android.view.View, o: android.graphics.Outline) {
                    o.setRoundRect(0, 0, v.width, v.height, dp(18).toFloat())
                }
            }
            elevation = dp(if (glass) 6 else 0).toFloat()
        }
        previewWrap.addView(bgPreview, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT))
        if (glass) {
            // mock mirrors the v1.3.2 popup: plain name on top, ONE
            // clear-glass bar at the bottom, small Welcome pill
            val mock = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = android.view.Gravity.CENTER_HORIZONTAL
                setPadding(dp(14), dp(12), dp(14), dp(10))
            }
            previewName = TextView(this).apply {
                text = Prefs.resolveName(this@MainActivity,
                    Prefs.lastDeviceRawName(this@MainActivity) ?: "蓝牙耳机",
                    Prefs.lastDeviceAddress(this@MainActivity))
                textSize = 17f
                setTextColor(Color.WHITE)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                gravity = android.view.Gravity.CENTER
                setShadowLayer(dp(5).toFloat(), 0f, dp(1).toFloat(), Color.argb(105, 0, 0, 0))
            }
            mock.addView(previewName, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT))
            mock.addView(TextView(this).apply {
                text = "● 已连接"
                textSize = 11f
                setTextColor(Color.argb(238, 255, 255, 255))
                gravity = android.view.Gravity.CENTER
                setShadowLayer(dp(5).toFloat(), 0f, dp(1).toFloat(), Color.argb(105, 0, 0, 0))
            }, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(3) })
            val mockSpacer = FrameLayout(this)
            if (Prefs.showIllustration(this)) {
                mockSpacer.addView(DeviceIllustrationView(this,
                    Universal.lastProfile(this)?.type ?: DeviceType.OVER_EAR),
                    FrameLayout.LayoutParams(
                    dp(64), dp(64), android.view.Gravity.CENTER))
            }
            mock.addView(mockSpacer, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
            val bar = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = android.view.Gravity.CENTER_HORIZONTAL
                setPadding(dp(14), dp(8), dp(14), dp(8))
                background = Glass.drawable(this@MainActivity, 28)
            }
            bar.addView(TextView(this).apply {
                text = "86%"
                textSize = 15f
                setTextColor(Color.WHITE)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                gravity = android.view.Gravity.CENTER
                setShadowLayer(dp(5).toFloat(), 0f, dp(1).toFloat(), Color.argb(105, 0, 0, 0))
            })
            bar.addView(android.view.View(this).apply {
                setBackgroundColor(Color.argb(36, 255, 255, 255))
            }, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 1
            ).apply { topMargin = dp(10); bottomMargin = dp(6) })
            val ctrl = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER
            }
            for (kind in listOf(0, 2, 3)) {
                val icon = MediaIconView(this, kind)
                ctrl.addView(icon, LinearLayout.LayoutParams(dp(24), dp(24)).apply {
                    leftMargin = dp(20); rightMargin = dp(20)
                })
            }
            bar.addView(ctrl, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT))
            mock.addView(bar, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT))
            mock.addView(TextView(this).apply {
                text = Prefs.welcomeText(this@MainActivity)
                textSize = 13f
                setTextColor(Color.WHITE)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                gravity = android.view.Gravity.CENTER
                setPadding(dp(26), dp(8), dp(26), dp(8))
                minimumWidth = dp(130)
                background = Glass.drawable(this@MainActivity, 20)
                setShadowLayer(dp(5).toFloat(), 0f, dp(1).toFloat(), Color.argb(105, 0, 0, 0))
            }, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) })
            previewWrap.addView(mock, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT))
            previewWrap.addView(GlassRimView(this, 18), FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT))
        }
        bgCard.addView(previewWrap)
        bgCard.addView(bodyText("背景会按弹窗尺寸裁剪填充（弹窗不会随图片变形）。v1.7.1 弹窗更紧凑了，高度按内容自动适配，旧的方形 GIF 上下会被裁掉一点，预览即实际裁剪效果。背景库最多存 6 张，点选使用，长按删除。"))
        bgGrid = GridLayout(this).apply {
            columnCount = 3
            setPadding(0, dp(10), 0, 0)
        }
        bgCard.addView(bgGrid)
        bgCard.addView(switchRow("每次随机背景", { Prefs.bgRandom(this) }) { v ->
            Prefs.setBgRandom(this, v)
            refreshBgPreview()
        })
        bgCard.addView(primaryButton("添加 GIF / 图片到背景库") { pickBackground() })
        bgCard.addView(ghostButton("恢复默认背景（主题渐变）") {
            Prefs.setBgPath(this, null)
            Prefs.setBgPathFor(this, Prefs.lastDeviceAddress(this), null)
            Prefs.setBgRandom(this, false)
            refreshBgPreview()
            toast("已恢复默认背景")
        })
        bgCard.addView(ghostButton("将当前背景绑定到最近设备") {
            val addr = Prefs.lastDeviceAddress(this)
            val path = Prefs.bgPath(this)
            if (addr == null) toast("先连接一次耳机")
            else if (path == null) toast("先选一张自定义背景")
            else {
                Prefs.setBgPathFor(this, addr, path)
                toast("已绑定：这台耳机弹窗时用这张背景")
            }
        })
        body.addView(bgCard)

        // Personalization card
        val customCard = card()
        customCard.addView(title("个性化"))
        customCard.addView(switchRow("液态玻璃（Liquid Glass）",
            { Prefs.liquidGlass(this) }) { v ->
            Prefs.setLiquidGlass(this, v)
            toast(if (v) "液态玻璃已开启" else "已切回普通样式")
            recreate()
        })
        customCard.addView(bodyText("底部按钮文字"))
        val welcomeInput = EditText(this).apply {
            setText(Prefs.welcomeText(this@MainActivity))
            textSize = 15f
            setTextColor(Palette.INK)
            hint = "Welcome"
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = if (glass) Glass.drawable(this@MainActivity, 14, GlassVariant.LIGHT)
            else GradientDrawable().apply {
                setColor(Color.parseColor("#F7F5FD"))
                cornerRadius = dp(14).toFloat()
                setStroke(dp(1), Color.parseColor("#E3DBF8"))
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) }
        }
        customCard.addView(welcomeInput)
        customCard.addView(ghostButton("保存按钮文字") {
            Prefs.setWelcomeText(this, welcomeInput.text.toString())
            welcomeInput.setText(Prefs.welcomeText(this))
            toast("已保存，点测试弹窗看看")
        })
        customCard.addView(bodyText("自定义设备名（弹窗、断开提示、通知里显示的名字）"))
        customNameHint = bodyText("")
        customCard.addView(customNameHint)
        customNameInput = EditText(this).apply {
            setText(Prefs.customNameFor(this@MainActivity,
                Prefs.lastDeviceAddress(this@MainActivity))
                ?: Prefs.customNameGlobal(this@MainActivity) ?: "")
            textSize = 15f
            setTextColor(Palette.INK)
            hint = "例如：我的耳机"
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = if (glass) Glass.drawable(this@MainActivity, 14, GlassVariant.LIGHT)
            else GradientDrawable().apply {
                setColor(Color.parseColor("#F7F5FD"))
                cornerRadius = dp(14).toFloat()
                setStroke(dp(1), Color.parseColor("#E3DBF8"))
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) }
        }
        customCard.addView(customNameInput)
        customCard.addView(ghostButton("保存设备名") {
            val v = customNameInput?.text?.toString().orEmpty()
            Prefs.setCustomName(this, Prefs.lastDeviceAddress(this), v)
            toast(if (v.isBlank()) "已恢复默认设备名" else "已保存，点测试弹窗看看")
            refreshCustomNameUi()
        })
        customCard.addView(ghostButton("恢复默认设备名") {
            Prefs.clearCustomName(this, Prefs.lastDeviceAddress(this))
            customNameInput?.setText("")
            toast("已恢复默认设备名")
            refreshCustomNameUi()
        })
        customCard.addView(chipRow("自动消失时间",
            listOf("3 秒" to 3, "5 秒" to 5, "8 秒" to 8, "不消失" to 0),
            { Prefs.dismissSec(this) }) { Prefs.setDismissSec(this, it) })
        customCard.addView(chipRow("弹窗大小",
            listOf("小" to 0.85f, "中" to 1.0f, "大" to 1.1f),
            { Prefs.sizeScale(this) }) { Prefs.setSizeScale(this, it) })
        customCard.addView(chipRow("默认背景主题（无自定义背景时）",
            Themes.all.mapIndexed { i, t -> t.name to i },
            { Prefs.theme(this) }) {
            Prefs.setTheme(this, it); refreshBgPreview()
        })
        customCard.addView(switchRow("显示耳机插画",
            { Prefs.showIllustration(this) }) { Prefs.setShowIllustration(this, it) })
        customCard.addView(switchRow("弹窗时震动",
            { Prefs.vibrate(this) }) { Prefs.setVibrate(this, it) })
        customCard.addView(switchRow("断开连接时小卡片提示",
            { Prefs.disconnectFeedback(this) }) { Prefs.setDisconnectFeedback(this, it) })
        customCard.addView(switchRow("在最近任务中隐藏",
            { Prefs.hideFromRecents(this) }) { v ->
            Prefs.setHideFromRecents(this, v)
            applyExcludeFromRecents()
            if (v) {
                toast("已开启隐藏，正在退出主界面，之后最近任务里就没有 FitPop 了")
                // Existing task card won't refresh on some ROMs;
                // remove the task now so it disappears immediately.
                Handler(Looper.getMainLooper()).postDelayed({
                    if (Prefs.hideFromRecents(this) && !isFinishing) finishAndRemoveTask()
                }, 800)
            } else {
                toast("已恢复，最近任务里会显示 FitPop")
            }
        })
        hideRecentsHint = bodyText("")
        customCard.addView(hideRecentsHint)
        updateHideRecentsHint()
        customCard.addView(chipRow("低电量提醒（低于此电量通知）",
            listOf("关" to 0, "10%" to 10, "20%" to 20, "30%" to 30),
            { Prefs.lowBattThreshold(this) }) { Prefs.setLowBattThreshold(this, it) })
        body.addView(customCard)

        // History card
        val histCard = card()
        histCard.addView(title("连接历史"))
        historyStats = bodyText("")
        histCard.addView(historyStats)
        historyText = bodyText("")
        histCard.addView(historyText)
        histCard.addView(ghostButton("清空历史") {
            History.clear(this)
            refreshHistory()
            toast("历史已清空")
        })
        body.addView(histCard)

        // Devices card
        val devCard = card()
        devCard.addView(title("已配对设备"))
        devicesText = bodyText("正在读取已配对设备…")
        devCard.addView(devicesText)
        body.addView(devCard)

        body.addView(TextView(this).apply {
            text = "FitPop · 版本 2.0.8 · 通用耳机助手"
            textSize = 12f
            letterSpacing = 0.03f
            setTextColor(if (glass) Palette.SECONDARY else Palette.MUTED)
            gravity = Gravity.CENTER
            setPadding(0, dp(10), 0, dp(6))
        })

        val scroller = ScrollView(this).apply { addView(body) }
        // v2.0.4: header parallax — icon/title drift slower than the
        // cards and fade as you scroll into the settings
        scroller.setOnScrollChangeListener { _, _, scrollY, _, _ ->
            val f = (scrollY / dp(220).toFloat()).coerceIn(0f, 1f)
            header.translationY = scrollY * 0.35f
            header.alpha = 1f - 0.55f * f
            val hs = 1f - 0.12f * f
            headerIcon.scaleX = hs; headerIcon.scaleY = hs
        }
        root.addView(scroller)
        if (glass) {
            val frame = FrameLayout(this)
            frame.addView(CalmBackdropView(this), FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT))
            frame.addView(root, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT))
            setContentView(frame)
        } else {
            setContentView(root)
        }

        // v2.0.4: choreographed page entrance — icon pops in with
        // an elastic settle and keeps breathing, header text rises,
        // then every card staggers up in sequence
        Motion.popIn(headerIcon, delayMs = 60, fromScale = 0.55f,
            durationMs = 620)
        Motion.floatLoop(headerIcon, ampPx = dp(4).toFloat(),
            periodMs = 2800, startDelayMs = 760)
        for (i in 1 until header.childCount) {
            Motion.riseIn(header.getChildAt(i), delayMs = 160L + i * 90L,
                risePx = dp(18).toFloat(), durationMs = 560)
        }
        for (i in 0 until body.childCount) {
            Motion.riseIn(body.getChildAt(i),
                delayMs = 220L + i * 85L,
                risePx = dp(38).toFloat(), durationMs = 600)
        }

        if (Prefs.enabled(this)) PopupService.start(this)
        requestRuntimePermissions()
    }

    private fun tintGlassSwitch(sw: Switch) {
        val states = arrayOf(
            intArrayOf(android.R.attr.state_checked),
            intArrayOf(-android.R.attr.state_checked))
        sw.thumbTintList = android.content.res.ColorStateList(states,
            intArrayOf(Color.WHITE, Color.WHITE))
        sw.trackTintList = android.content.res.ColorStateList(states,
            intArrayOf(Palette.GREEN, Color.argb(80, 120, 120, 128)))
    }

    override fun onResume() {
        super.onResume()
        applyExcludeFromRecents()
        previewAnimated?.start()
        refresh()
        refreshCurrentDeviceUi()
        if (npWatcher == null) {
            npWatcher = NowPlaying.Watcher(this) { _, info -> updateNpMini(info) }
                .also { it.start() }
        }
        npHandler.removeCallbacks(npTicker)
        npHandler.postDelayed(npTicker, 1000)
    }

    override fun onPause() {
        super.onPause()
        previewAnimated?.stop()
        npHandler.removeCallbacks(npTicker)
        npWatcher?.stop()
        npWatcher = null
    }

    private fun npTransport(
        action: (android.media.session.MediaController.TransportControls) -> Unit,
        fallbackKey: Int
    ) {
        val c = npWatcher?.controller
            ?: if (NowPlaying.hasPermission(this)) NowPlaying.activeController(this) else null
        if (c != null) {
            try { action(c.transportControls); return }
            catch (t: Throwable) { /* fall through */ }
        }
        try {
            val audio = getSystemService(AUDIO_SERVICE) as? AudioManager
            audio?.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, fallbackKey))
            audio?.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, fallbackKey))
        } catch (t: Throwable) { /* ignore */ }
    }

    private fun refreshCurrentDeviceUi() {
        val profile = Universal.lastProfile(this)
        currentDeviceText?.text = if (profile == null)
            "还没有连接记录。连接任意蓝牙/有线耳机后，这里会显示品牌和类型。"
        else {
            val addr = Prefs.lastDeviceAddress(this)
            val name = Prefs.resolveName(this, profile.rawName, addr)
            "$name\n${profile.summary}"
        }
    }

    private fun refreshNowPlaying() {
        val perm = NowPlaying.hasPermission(this)
        val on = Prefs.nowPlaying(this)
        npStatus?.text = when {
            !on -> "当前已关闭，弹窗不会显示歌曲。"
            perm -> "✓ 已授权通知使用权。播放音乐后点「测试弹窗」就能看到歌名和封面。"
            else -> "✗ 还未授权通知使用权，弹窗暂时显示不了歌曲。点下方按钮去开启。"
        }
        val info = if (perm) NowPlaying.info(NowPlaying.activeController(this)) else null
        updateNpMini(info)
    }

    private fun updateNpMini(info: NowPlaying.Info?) {
        npPlaying = info?.playing == true
        val mini = npMini ?: return
        if (info == null) {
            mini.visibility = android.view.View.GONE
            return
        }
        if (mini.visibility != android.view.View.VISIBLE) {
            mini.visibility = android.view.View.VISIBLE
            // v2.0.4: mini player rises in instead of popping
            val d = resources.displayMetrics.density
            Motion.riseIn(mini, delayMs = 0, risePx = 18f * d, durationMs = 480)
        }
        // v2.0.3: per-second tick only touches changed views
        if (npArt?.tag !== info.art) {
            val hadArt = npArt?.tag != null
            npArt?.tag = info.art
            npArt?.setImageBitmap(info.art)
            if (hadArt) {
                // v2.0.4: cover crossfade+scale on track change
                npArt?.animate()?.cancel()
                npArt?.alpha = 0.15f
                npArt?.scaleX = 0.9f; npArt?.scaleY = 0.9f
                npArt?.animate()?.alpha(1f)?.scaleX(1f)?.scaleY(1f)
                    ?.setDuration(420)?.setInterpolator(Motion.popSoft)?.start()
            }
        }
        if (npTitle?.text?.toString() != info.title) {
            val hadTitle = !npTitle?.text.isNullOrEmpty()
            npTitle?.text = info.title
            if (hadTitle) {
                val d = resources.displayMetrics.density
                npTitle?.animate()?.cancel()
                npTitle?.alpha = 0f
                npTitle?.translationX = 20f * d
                npTitle?.animate()?.alpha(1f)?.translationX(0f)
                    ?.setDuration(420)?.setInterpolator(Motion.easeOut)?.start()
            }
        }
        val artistLine = info.artist.ifBlank { "未知歌手" } +
            if (info.durationMs > 0)
                " · ${NowPlaying.fmtTime(info.positionMs)} / ${NowPlaying.fmtTime(info.durationMs)}"
            else ""
        if (npArtist?.text?.toString() != artistLine) npArtist?.text = artistLine
        npProgress?.animateTo(
            if (info.durationMs > 0 && info.positionMs >= 0)
                info.positionMs.toFloat() / info.durationMs else 0f,
            info.playing)
        npPlayIcon?.setKindAnimated(if (info.playing) 2 else 1)
    }

    private fun refresh() {
        val overlay = Popup.canShow(this)
        val bt = hasBluetoothPermission()
        val scan = hasScanPermission()
        val notif = Build.VERSION.SDK_INT < 33 ||
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        val battery = isIgnoringBatteryOptimizations()
        fun mark(ok: Boolean) = if (ok) "✓" else "✗"
        permText.text =
            "${mark(overlay)} 悬浮窗（弹窗必需）\n" +
            "${mark(bt)} 蓝牙连接（读取耳机名称/电量）\n" +
            "${mark(scan)} 蓝牙扫描（可选，AirPods 左右耳/盒电量）\n" +
            "${mark(notif)} 通知（前台服务提示）\n" +
            "${mark(battery)} 忽略电池优化"
        statusText.text = when {
            !Prefs.enabled(this) -> "当前已关闭，不会弹窗。"
            !overlay -> "已开启，但还缺悬浮窗权限，弹窗出不来。"
            else -> "运行中，连接蓝牙或有线耳机时会自动弹窗。"
        }
        loadDevices()
        refreshNowPlaying()
        refreshBgPreview()
        refreshHistory()
        refreshCustomNameUi()
        refreshCurrentDeviceUi()
        chipUpdaters.forEach { it() }
        switchUpdaters.forEach { it() }
    }

    private fun refreshCustomNameUi() {
        val raw = Prefs.lastDeviceRawName(this)
        val addr = Prefs.lastDeviceAddress(this)
        val real = raw?.let { Prefs.prettify(it) } ?: "蓝牙耳机"
        val custom = Prefs.customNameFor(this, addr) ?: Prefs.customNameGlobal(this)
        customNameHint?.text = if (custom != null)
            "当前显示名：「$custom」（设备原名：$real）"
        else "当前使用设备原名：$real。留空保存 = 恢复默认。"
        previewName?.text = Prefs.resolveName(this, raw ?: "蓝牙耳机", addr)
    }

    private fun refreshHistory() {
        val today = History.todayConnectCount(this)
        val last = History.lastConnectTime(this)
        historyStats.text = "今日连接 $today 次" +
            (if (last != null) " · 上次连接 ${History.formatTime(last)}" else "")
        val entries = History.recent(this, 10)
        historyText.text = if (entries.isEmpty()) {
            "还没有连接记录，连接一次耳机后这里会显示。"
        } else entries.joinToString("\n") { e ->
            val batt = if (e.connected && e.battery in 0..100) " · ${e.battery}%" else ""
            "${if (e.connected) "●" else "○"} ${History.formatTime(e.time)} " +
                "${e.name} ${if (e.connected) "已连接" else "已断开"}$batt"
        }
    }

    private fun refreshBgPreview() {
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()
        val lib = Prefs.bgLibrary(this)
        val selected = Prefs.bgPath(this)
        // v2.0.3: refresh() runs on every onResume; if nothing about
        // the background changed, skip the whole preview rebuild
        // (it used to re-decode the preview GIF + every thumbnail
        // synchronously on the main thread each time).
        val key = buildString {
            append(selected).append('|').append(Prefs.bgRandom(this@MainActivity))
            append('|').append(Prefs.theme(this@MainActivity))
            for (f in lib) append('|').append(f.absolutePath)
                .append(':').append(f.lastModified()).append(':').append(f.length())
        }
        if (key == lastBgKey) return
        lastBgKey = key
        val gen = ++bgGeneration

        val previewW = resources.displayMetrics.widthPixels - dp(64)
        val previewH = (previewW * 0.72f).toInt()
        val file = BgLoader.pickFile(this)
        if (file != null) {
            bgStatus.text = if (Prefs.bgRandom(this))
                "随机模式：每次弹窗从背景库里随机选一张（预览为其中一张）。"
            else "当前使用自定义背景，弹窗和测试弹窗都会显示它。"
            // decode at preview size (was full 1080x1134) off-thread
            BgLoader.loadAsync(this, file, previewW, previewH) { drawable ->
                if (gen != bgGeneration) return@loadAsync
                if (drawable != null) {
                    previewAnimated?.stop()
                    val hadImage = bgPreview.drawable != null
                    bgPreview.setImageDrawable(drawable)
                    previewAnimated = drawable as? AnimatedImageDrawable
                    previewAnimated?.start()
                    if (hadImage) {
                        // v2.0.4: preview crossfades with a gentle zoom
                        bgPreview.animate().cancel()
                        bgPreview.alpha = 0.25f
                        bgPreview.scaleX = 1.05f; bgPreview.scaleY = 1.05f
                        bgPreview.animate().alpha(1f).scaleX(1f).scaleY(1f)
                            .setDuration(460).setInterpolator(Motion.easeOut).start()
                    }
                }
            }
        } else {
            previewAnimated?.stop()
            previewAnimated = null
            bgPreview.setImageDrawable(null)
            bgPreview.background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR, Themes.colors(Prefs.theme(this))
            ).apply { cornerRadius = dp(18).toFloat() }
            bgStatus.text = "当前是默认主题渐变背景。可以添加 GIF 动图或图片做弹窗背景。"
        }
        // library grid (thumbnails decode async into placeholders)
        bgGrid.removeAllViews()
        val cellW = (resources.displayMetrics.widthPixels - dp(72)) / 3
        for (file in lib) {
            val cell = FrameLayout(this).apply {
                layoutParams = GridLayout.LayoutParams().apply {
                    width = cellW; height = (cellW * 0.72f).toInt()
                    setMargins(dp(3), dp(3), dp(3), dp(3))
                }
                clipToOutline = true
                outlineProvider = object : android.view.ViewOutlineProvider() {
                    override fun getOutline(v: android.view.View, o: android.graphics.Outline) {
                        o.setRoundRect(0, 0, v.width, v.height, dp(14).toFloat())
                    }
                }
                isClickable = true
                isLongClickable = true
                setOnClickListener {
                    Prefs.setBgPath(this@MainActivity, file.absolutePath)
                    Prefs.setBgRandom(this@MainActivity, false)
                    refreshBgPreview()
                    switchUpdaters.forEach { it() }
                    toast("已选用这张背景")
                }
                setOnLongClickListener {
                    val wasSelected = Prefs.bgPath(this@MainActivity) == file.absolutePath
                    try { file.delete() } catch (t: Throwable) {}
                    if (wasSelected) Prefs.setBgPath(this@MainActivity, null)
                    refreshBgPreview()
                    toast("已删除这张背景")
                    true
                }
            }
            val thumb = ImageView(this).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                alpha = 0f
            }
            cell.addView(thumb, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
            BgLoader.loadAsync(this, file, cellW, (cellW * 0.72f).toInt()) { d ->
                if (gen == bgGeneration && d != null) {
                    thumb.setImageDrawable(d)
                    thumb.animate().alpha(1f).setDuration(180)
                        .setInterpolator(Motion.easeOut).start()
                }
            }
            if (file.absolutePath == selected && !Prefs.bgRandom(this)) {
                // v2.0.4: selected cell pops in with an accent ring
                val ring = android.view.View(this).apply {
                    background = GradientDrawable().apply {
                        cornerRadius = dp(14).toFloat()
                        setColor(Color.TRANSPARENT)
                        setStroke(dp(3), Palette.ACCENT)
                    }
                }
                cell.addView(ring, FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT))
                cell.scaleX = 0.92f; cell.scaleY = 0.92f
                cell.animate().scaleX(1.02f).scaleY(1.02f)
                    .setDuration(420).setInterpolator(Motion.pop).start()
                val badge = TextView(this).apply {
                    text = "使用中"
                    textSize = 11f
                    setTextColor(Color.WHITE)
                    typeface = Typeface.DEFAULT_BOLD
                    setPadding(dp(8), dp(3), dp(8), dp(3))
                    background = if (Prefs.liquidGlass(this@MainActivity))
                        Glass.drawable(this@MainActivity, 10, GlassVariant.TINTED, Palette.ACCENT)
                    else GradientDrawable().apply {
                        setColor(Palette.VIOLET)
                        cornerRadius = dp(10).toFloat()
                    }
                }
                cell.addView(badge, FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    android.view.Gravity.BOTTOM or android.view.Gravity.CENTER_HORIZONTAL
                ).apply { bottomMargin = dp(6) })
                Motion.popIn(badge, delayMs = 120, fromScale = 0.4f,
                    durationMs = 420)
            }
            bgGrid.addView(cell)
        }
        if (lib.isEmpty()) {
            bgGrid.addView(TextView(this).apply {
                text = "背景库是空的，点下面按钮添加。"
                textSize = 13f
                setTextColor(Palette.MUTED)
            })
        }
    }

    private fun pickBackground() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "image/*"
            putExtra(Intent.EXTRA_MIME_TYPES, arrayOf(
                "image/gif", "image/jpeg", "image/png", "image/webp"))
        }
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(intent, 42)
        } catch (t: Throwable) {
            toast("打不开文件选择器")
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != 42 || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        try {
            val mime = contentResolver.getType(uri) ?: "image/gif"
            val ext = when {
                mime.contains("gif") -> "gif"
                mime.contains("png") -> "png"
                mime.contains("webp") -> "webp"
                else -> "jpg"
            }
            if (Prefs.bgLibrary(this).size >= 6) {
                toast("背景库最多 6 张，长按删除一张再添加")
                return
            }
            val dest = File(Prefs.bgLibDir(this),
                "bg_${System.currentTimeMillis()}.$ext")
            contentResolver.openInputStream(uri)?.use { input ->
                dest.outputStream().use { input.copyTo(it) }
            } ?: throw IllegalStateException("无法读取文件")
            if (dest.length() > 30L * 1024 * 1024) {
                dest.delete()
                toast("文件太大了，换一张 30MB 以内的")
                return
            }
            if (BgLoader.loadFile(this, dest) == null) {
                dest.delete()
                toast("这张图读不了，换一张试试")
            } else {
                Prefs.setBgPath(this, dest.absolutePath)
                Prefs.setBgRandom(this, false)
                toast("已加入背景库并选用，点测试弹窗看看")
            }
        } catch (t: Throwable) {
            toast("设置背景失败：${t.message}")
        }
        refreshBgPreview()
    }

    private fun hasScanPermission(): Boolean =
        if (Build.VERSION.SDK_INT >= 31) {
            checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED
        } else {
            checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        }

    private fun hasBluetoothPermission(): Boolean =
        Build.VERSION.SDK_INT < 31 ||
            checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    private fun isIgnoringBatteryOptimizations(): Boolean {
        val pm = getSystemService(PowerManager::class.java)
        return pm.isIgnoringBatteryOptimizations(packageName)
    }

    private fun loadDevices() {
        if (!hasBluetoothPermission()) {
            devicesText.text = "授予蓝牙权限后显示已配对设备。"
            return
        }
        val adapter: BluetoothAdapter? =
            getSystemService(BluetoothManager::class.java)?.adapter
        if (adapter == null) {
            devicesText.text = "这台设备没有蓝牙。"
            return
        }
        if (!adapter.isEnabled) {
            devicesText.text = "蓝牙未开启。"
            return
        }
        val bonded = try { adapter.bondedDevices ?: emptySet() } catch (t: Throwable) { emptySet() }
        if (bonded.isEmpty()) {
            devicesText.text = "还没有已配对的蓝牙设备，先在系统设置里配对耳机。"
            return
        }
        val names = bonded.map {
            val prof = Universal.profileOf(this, it)
            val shown = Prefs.resolveName(this, prof.rawName,
                try { it.address } catch (t: Throwable) { null })
            "$shown（${prof.brand.label} · ${prof.type.label}）"
        }
        devicesText.text = names.joinToString("\n") { "🎧 $it" }.replace("🎧", "•")
        // Mark currently connected A2DP device if available.
        try {
            adapter.getProfileProxy(this, object : BluetoothProfile.ServiceListener {
                override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                    val connected: List<BluetoothDevice> = try {
                        @Suppress("UNCHECKED_CAST")
                        (proxy as BluetoothA2dp).connectedDevices ?: emptyList()
                    } catch (t: Throwable) { emptyList() }
                    if (connected.isNotEmpty()) {
                        val cNames = connected.map {
                            val prof = Universal.profileOf(this@MainActivity, it)
                            val shown = Prefs.resolveName(this@MainActivity, prof.rawName,
                                try { it.address } catch (t: Throwable) { null })
                            "$shown（${prof.brand.label} · ${prof.type.label}）"
                        }
                        runOnUiThread {
                            devicesText.text = names.joinToString("\n") { n ->
                                if (n in cNames) "● $n（已连接）" else "• $n"
                            }
                        }
                    }
                    adapter.closeProfileProxy(profile, proxy)
                }
                override fun onServiceDisconnected(profile: Int) {}
            }, BluetoothProfile.A2DP)
        } catch (t: Throwable) { /* list without connected mark is fine */ }
    }

    private fun requestOverlay() {
        if (Popup.canShow(this)) { toast("悬浮窗权限已授予"); return }
        try {
            startActivity(
                Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
            )
        } catch (t: Throwable) {
            toast("请在系统设置里手动允许悬浮窗")
        }
    }

    private fun requestRuntimePermissions() {
        val wanted = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= 31 &&
            checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
        ) wanted.add(Manifest.permission.BLUETOOTH_CONNECT)
        if (Build.VERSION.SDK_INT >= 31 &&
            checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) != PackageManager.PERMISSION_GRANTED
        ) wanted.add(Manifest.permission.BLUETOOTH_SCAN)
        if (Build.VERSION.SDK_INT < 31 &&
            checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED
        ) wanted.add(Manifest.permission.ACCESS_FINE_LOCATION)
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) wanted.add(Manifest.permission.POST_NOTIFICATIONS)
        if (wanted.isNotEmpty()) requestPermissions(wanted.toTypedArray(), 1)
    }

    private fun requestBatteryExemption() {
        if (isIgnoringBatteryOptimizations()) { toast("已忽略电池优化"); return }
        try {
            startActivity(
                Intent(
                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:$packageName")
                )
            )
        } catch (t: Throwable) {
            toast("请在系统设置 → 电池里手动设置")
        }
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
}

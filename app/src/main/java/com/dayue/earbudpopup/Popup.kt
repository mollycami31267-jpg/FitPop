package com.dayue.earbudpopup

import android.animation.ValueAnimator
import android.content.BroadcastReceiver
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
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import java.io.File
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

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

    fun canShow(context: Context): Boolean = Settings.canDrawOverlays(context)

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

    fun show(context: Context, deviceName: String, battery: Int, address: String? = null, airPods: AirPodsData? = null, test: Boolean = false, profile: DeviceProfile? = null) {
        if (!canShow(context)) return
        handler.post {
            dismissNow(context)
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
                illustrationView = DeviceIllustrationView(ctx, prof.type)
                headerRow.addView(illustrationView,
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
                    // v2.0.4: counts up from 0 during the entrance
                    text = if (battery in 0..100) "0%" else batteryText(battery)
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
                        o.setRoundRect(0, 0, v.width, v.height, dp(10).toFloat())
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
                // v2.0.4: track change = cover crossfade+scale,
                // title slides in from the right
                val songKey = info.title + "|" + info.artist
                val songChanged = lastSongKey != null && lastSongKey != songKey
                lastSongKey = songKey
                // v2.0.3: this runs every second; only touch views
                // whose content actually changed (setImageBitmap /
                // setText force redraw + layout work each tick).
                if (info.art !== lastArt) {
                    lastArt = info.art
                    if (songChanged) {
                        npArt.animate().cancel()
                        npArt.alpha = 0.15f
                        npArt.scaleX = 0.9f; npArt.scaleY = 0.9f
                        npArt.setImageBitmap(info.art)
                        npArt.animate().alpha(1f).scaleX(1f).scaleY(1f)
                            .setDuration(420).setInterpolator(Motion.popSoft).start()
                    } else npArt.setImageBitmap(info.art)
                }
                if (npTitle.text?.toString() != info.title) {
                    npTitle.text = info.title
                    if (songChanged) {
                        npTitle.animate().cancel()
                        npTitle.alpha = 0f
                        npTitle.translationX = dp(22).toFloat()
                        npTitle.animate().alpha(1f).translationX(0f)
                            .setDuration(420).setInterpolator(Motion.easeOut).start()
                        npArtist.animate().cancel()
                        npArtist.alpha = 0f
                        npArtist.translationX = dp(14).toFloat()
                        npArtist.animate().alpha(1f).translationX(0f)
                            .setStartDelay(60).setDuration(420)
                            .setInterpolator(Motion.easeOut).start()
                    }
                }
                val artist = info.artist.ifBlank { "未知歌手" }
                if (npArtist.text?.toString() != artist) npArtist.text = artist
                npProgress.animateTo(
                    if (info.durationMs > 0 && info.positionMs >= 0)
                        info.positionMs.toFloat() / info.durationMs else 0f,
                    info.playing)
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
                    ).apply { cornerRadius = dp(10).toFloat() }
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
                        if (nowMs - lastWaveAt > 160) {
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
                        ValueAnimator.ofFloat(thumb.scale, 1.45f).apply {
                            duration = 180; interpolator = Motion.popSoft
                            addUpdateListener { thumb.scale = it.animatedValue as Float }
                            start()
                        }
                    }
                    volPct.animate().cancel()
                    volPct.scaleX = 1f; volPct.scaleY = 1f
                    volPct.animate().scaleX(1.3f).scaleY(1.3f)
                        .setDuration(200).setInterpolator(Motion.pop).start()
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
                    volPct.animate().scaleX(1f).scaleY(1f)
                        .setDuration(280).setInterpolator(Motion.pop).start()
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
            val maxCardH = ctx.resources.displayMetrics.heightPixels - dp(40)
            cardH = min(content.measuredHeight, maxCardH)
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
            val root = FrameLayout(ctx).apply {
                elevation = dp(12).toFloat()
                background = GradientDrawable(
                    GradientDrawable.Orientation.TL_BR,
                    Themes.colors(Prefs.theme(ctx))
                ).apply { cornerRadius = dp(28).toFloat() }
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
            pill.setOnClickListener { animateOut(ctx, root) }

            // Glass: small transparent margin so the drop shadow shows
            // around the card. NO blur-behind: v1.3 blurred the whole
            // screen behind the window, which looked broken.
            val margin = if (glass) dp(12) else 0
            val windowRoot: View = if (glass) {
                FrameLayout(ctx).apply {
                    addView(root, FrameLayout.LayoutParams(cardW, cardH,
                        Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
                        bottomMargin = dp(6)
                    })
                }
            } else root
            val params = WindowManager.LayoutParams(
                cardW + margin * 2,
                cardH + margin + if (glass) dp(6) else 0,
                if (Build.VERSION.SDK_INT >= 26)
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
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
            var downTime = 0L
            var startTransY = 0f
            var lastMoveY = 0f
            var lastMoveTime = 0L
            var velocityY = 0f
            root.setOnTouchListener { v, e ->
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        v.animate().cancel()
                        downY = e.rawY; downTime = e.eventTime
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
                        v.alpha = (1f - (v.translationY / (dp(220).toFloat()))
                            .coerceIn(0f, 0.55f))
                        // v2.0.4: parallax tilt/shrink while dragging
                        val dragF = (v.translationY / dp(220).toFloat())
                            .coerceIn(0f, 1f)
                        v.pivotY = v.height.toFloat()
                        v.rotation = -2.2f * dragF
                        val sc = 1f - 0.035f * dragF
                        v.scaleX = sc; v.scaleY = sc
                        // v2.0.7: inner parallax — background lags
                        // behind, control panel leads slightly, so
                        // the card feels layered in the hand
                        if (bgDrawable == null ||
                            bgDrawable is AnimatedImageDrawable)
                            bgView?.translationY = -v.translationY * 0.22f
                        barPanel.translationY = v.translationY * 0.10f
                        pillWrap.translationY = v.translationY * 0.16f
                        true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        val dy = e.rawY - downY
                        when {
                            dy > dp(56) || (dy > dp(18) && velocityY > 900f) ->
                                animateOut(ctx, v, velocityY)
                            abs(dy) < dp(12) && e.eventTime - downTime < 350 ->
                                animateOut(ctx, v)
                            else -> {
                                // v2.0.7: spring snap-back, layers
                                // settle back in sequence
                                v.animate().translationY(0f).alpha(1f)
                                    .scaleX(1f).scaleY(1f).rotation(0f)
                                    .setDuration(520)
                                    .setInterpolator(Motion.spring).start()
                                if (bgDrawable == null ||
                                    bgDrawable is AnimatedImageDrawable)
                                    bgView?.animate()?.translationY(0f)
                                        ?.setDuration(520)
                                        ?.setInterpolator(Motion.spring)?.start()
                                barPanel.animate().translationY(0f)
                                    .setDuration(460)
                                    .setInterpolator(Motion.springSoft).start()
                                pillWrap.animate().translationY(0f)
                                    .setDuration(500)
                                    .setInterpolator(Motion.springSoft).start()
                            }
                        }
                        true
                    }
                    else -> false
                }
            }

            // v2.0.4 entrance choreography (Dayue: "多加点动画"):
            // card rises on the iOS ease-out curve over ~600ms while
            // the layers inside stagger in — illustration pops with
            // a small elastic settle then floats, name/status rise,
            // battery sweeps/counts up, control bar rises, Welcome
            // pill lands last and gets a shimmer sweep; a glow pulse
            // rings the card edge. Initial transforms are set BEFORE
            // addView so there is no settled-card flash (v2.0.3).
            root.alpha = 0f
            root.translationY = dp(130).toFloat()
            root.pivotX = cardW / 2f
            root.pivotY = cardH.toFloat()
            root.scaleX = 0.94f
            root.scaleY = 0.94f
            try {
                wm.addView(windowRoot, params)
            } catch (t: Throwable) {
                return@post
            }
            view = windowRoot
            showing = true
            exitSink = false
            animatedBg?.start()
            // v2.0.7: spring landing — card rises, overshoots a
            // touch, settles; alpha fades on its own quicker curve
            // so the overshoot never washes the card out.
            root.animate()
                .translationY(0f).scaleX(1f).scaleY(1f)
                .setDuration(720)
                .setInterpolator(Motion.spring)
                .start()
            // (separate animator: View.animate() is one shared
            // animator per view, a second call would retime the spring)
            ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 340
                interpolator = Motion.easeOut
                addUpdateListener { root.alpha = it.animatedValue as Float }
                start()
            }
            glow.pulse(delayMs = 160, durationMs = 1000)
            sparkles.burst(dp(52).toFloat(), dp(44).toFloat(), delayMs = 330)
            // v2.0.7: background settles from a slight zoom, then
            // breathes gently (GIFs too — scale only, decode untouched)
            bgView?.let { bv ->
                if (bgDrawable != null) {
                    bv.scaleX = 1.13f; bv.scaleY = 1.13f
                    bv.animate().scaleX(1.02f).scaleY(1.02f)
                        .setDuration(950)
                        .setInterpolator(Motion.easeOut)
                        .withEndAction {
                            if (view === windowRoot) {
                                if (bgDrawable is AnimatedImageDrawable)
                                    Motion.breatheLoop(bv, 1.02f, 1.045f,
                                        periodMs = 6400)
                                else Motion.kenBurns(bv)
                            }
                        }.start()
                }
            }
            // layer stagger
            illustrationView?.let { iv ->
                Motion.popIn(iv, delayMs = 70, fromScale = 0.45f, durationMs = 560)
                // breathing float once it has landed
                Motion.floatLoop(iv, ampPx = dp(3).toFloat(),
                    periodMs = 2400, startDelayMs = 700)
                // v2.0.7: scale breathing composes with the float
                Motion.breatheLoop(iv, 1f, 1.045f,
                    periodMs = 3000, startDelayMs = 760)
            }
            Motion.riseIn(topCol, delayMs = 130, risePx = dp(16).toFloat())
            statusDot?.let {
                Motion.pulseLoop(it, minAlpha = 0.45f, maxScale = 1.45f,
                    periodMs = 1000, startDelayMs = 650)
            }
            if (airPods == null) {
                Motion.riseIn(batteryBlock, delayMs = 200,
                    risePx = dp(12).toFloat())
            }
            Motion.riseIn(barPanel, delayMs = 260, risePx = dp(20).toFloat(),
                durationMs = 560)
            // v2.0.7: album cover breathes slowly while popup is up
            npArtWrapRef?.let {
                Motion.breatheLoop(it, 1f, 1.035f,
                    periodMs = 3400, startDelayMs = 900)
            }
            Motion.riseIn(pillWrap, delayMs = 350, risePx = dp(14).toFloat())
            welcomeReveal(pill, delayMs = 430)
            pillShimmer.sweep(delayMs = 980, durationMs = 800, repeats = 2)
            // battery sweep + count-up
            shownBattery = if (battery in 0..100) 0f else -1f
            if (airPods != null) {
                val levels = listOf(airPods.left, airPods.right, airPods.case)
                airRings?.forEachIndexed { i, r ->
                    r.animateLevel(0f, levels[i],
                        delayMs = 300L + i * 110L, durationMs = 800)
                }
                if (isLow(ctx, listOf(airPods.left, airPods.right)
                        .filter { it in 0..100 }.minOrNull() ?: 100)) {
                    Motion.pulseLoop(batteryBlock, minAlpha = 0.55f,
                        periodMs = 900, startDelayMs = 1100)
                }
            } else if (battery in 0..100) {
                batteryIcon?.animateLevel(0f, battery,
                    delayMs = 240, durationMs = 780)
                batteryCountAnim?.cancel()
                batteryCountAnim = ValueAnimator.ofFloat(0f, battery.toFloat()).apply {
                    duration = 780
                    startDelay = 240
                    interpolator = Motion.easeOut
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
                                lab.scaleX = 1.18f; lab.scaleY = 1.18f
                                lab.animate().scaleX(1f).scaleY(1f)
                                    .setDuration(320)
                                    .setInterpolator(Motion.pop).start()
                            }
                        }
                    })
                    start()
                }
                if (isLow(ctx, battery)) {
                    Motion.pulseLoop(batteryBlock, minAlpha = 0.5f,
                        periodMs = 850, startDelayMs = 1100)
                }
            }
            // (background settle + breathe/Ken Burns starts above)
            ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 520
                startDelay = 200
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
                        bv.scaleX = 1.10f; bv.scaleY = 1.10f
                        bv.animate().alpha(1f).scaleX(1.02f).scaleY(1.02f)
                            .setDuration(850)
                            .setInterpolator(Motion.easeOut)
                            .withEndAction {
                                if (view === windowRoot) {
                                    if (d is AnimatedImageDrawable)
                                        Motion.breatheLoop(bv, 1.02f, 1.045f,
                                            periodMs = 6400)
                                    else Motion.kenBurns(bv)
                                }
                            }.start()
                        scrim?.animate()?.alpha(1f)?.setDuration(200)
                            ?.setInterpolator(Motion.easeOut)?.start()
                    }
                }
            }

            // live now-playing updates while the popup is visible
            if (npRowView != null && npPerm) {
                val watcher = NowPlaying.Watcher(ctx) { controller, info ->
                    npController = controller
                    if (info != null) {
                        updateNp(info)
                        playIcon.setKindAnimated(if (info.playing) 2 else 1)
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
        }
    }

    /** Update battery on the currently shown popup (e.g. GATT read finished). */
    fun updateBattery(address: String?, battery: Int) {
        if (battery !in 0..100) return
        if (address != null && currentAddress != null && address != currentAddress) return
        handler.post {
            ring?.level = battery
            // v2.0.4: late battery reads sweep/count to the new
            // value instead of snapping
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
                if (levels[i] in 0..100 && r.level != levels[i])
                    r.animateLevel(r.displayLevel.coerceAtLeast(0f), levels[i],
                        durationMs = 600)
            }
            airLabels?.forEachIndexed { i, lab ->
                lab.text = names[i] + if (chargings[i]) " ⚡" else ""
            }
            batteryLabel?.text = airPodsText(data)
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
            .scaleX(if (exitSink) 0.94f else 0.97f)
            .scaleY(if (exitSink) 0.94f else 0.97f)
            .rotation(if (exitSink) -1.6f else v.rotation - 0.7f)
            .setDuration(
                if (exitSink) 320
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
        if (!canShow(context) || !Prefs.disconnectFeedback(context)) return
        handler.post {
            dismissNow(context)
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
            root.translationY = dp(64).toFloat()
            root.scaleX = 0.97f
            root.scaleY = 0.97f
            try { wm.addView(root, params) } catch (t: Throwable) { return@post }
            view = root
            showing = true
            currentAddress = null
            exitSink = true
            // v2.0.7: soft-spring settle + text layers stagger in
            root.animate().translationY(0f).scaleX(1f).scaleY(1f)
                .setDuration(560)
                .setInterpolator(Motion.springSoft).start()
            ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 300
                interpolator = Motion.easeOut
                addUpdateListener { root.alpha = it.animatedValue as Float }
                start()
            }
            Motion.popIn(discX, delayMs = 140, fromScale = 0.3f, durationMs = 460)
            for (i in 0 until col.childCount) {
                Motion.riseIn(col.getChildAt(i), delayMs = 120L + i * 90L,
                    risePx = dp(10).toFloat(), durationMs = 460)
            }
            discIcon.animate().translationY(dp(5).toFloat()).alpha(0.5f)
                .setStartDelay(420).setDuration(700)
                .setInterpolator(Motion.easeOut).start()
            dismissRunnable?.let { handler.removeCallbacks(it) }
            dismissRunnable = Runnable { view?.let { animateOut(ctx, it) } }
            handler.postDelayed(dismissRunnable!!, 2500)
        }
    }

    private fun remove(context: Context, v: View) {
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
            val wm = context.applicationContext
                .getSystemService(Context.WINDOW_SERVICE) as WindowManager
            wm.removeView(v)
        } catch (t: Throwable) { /* already removed */ }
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

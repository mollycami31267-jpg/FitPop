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
import android.view.animation.OvershootInterpolator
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
                statusRow.addView(View(ctx).apply {
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(Palette.GREEN)
                    }
                }, LinearLayout.LayoutParams(dp(7), dp(7)))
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
                headerRow.addView(DeviceIllustrationView(ctx, prof.type),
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
                    val r = BatteryRingView(ctx).apply { this.level = level }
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
                    lowThreshold = Prefs.lowBattThreshold(ctx)
                }
                battRow.addView(batteryIcon, LinearLayout.LayoutParams(
                    dp(if (glass) 30 else 34), dp(if (glass) 15 else 17)))
                batteryLabel = shadowText(TextView(ctx).apply {
                    text = batteryText(battery)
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
            val npTime = shadowText(TextView(ctx).apply {
                textSize = 10f
                setTextColor(Color.argb(190, 255, 255, 255))
            })
            fun updateNp(info: NowPlaying.Info?) {
                if (info == null) return // keep last song frozen; no placeholder row
                npInfo = info
                npPlaying = info.playing
                npArt.setImageBitmap(info.art)
                if (npTitle.text?.toString() != info.title) npTitle.text = info.title
                npArtist.text = info.artist.ifBlank { "未知歌手" }
                npProgress.fraction = if (info.durationMs > 0 && info.positionMs >= 0)
                    info.positionMs.toFloat() / info.durationMs else 0f
                npTime.text = if (info.durationMs > 0)
                    "${NowPlaying.fmtTime(info.positionMs)} / ${NowPlaying.fmtTime(info.durationMs)}"
                else ""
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
            fun ctrlButton(kind: Int, big: Boolean, onClick: () -> Unit): FrameLayout {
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
                    addView(MediaIconView(ctx, kind),
                        FrameLayout.LayoutParams(dp(iconDp), dp(iconDp), Gravity.CENTER))
                    layoutParams = LinearLayout.LayoutParams(size, size).apply {
                        leftMargin = dp(10)
                        rightMargin = dp(10)
                    }
                    setOnClickListener { onClick() }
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
                val playSize = dp(40)
                layoutParams = LinearLayout.LayoutParams(playSize, playSize).apply {
                    leftMargin = dp(10)
                    rightMargin = dp(10)
                }
                setOnClickListener {
                    transport({ tc -> if (npPlaying) tc.pause() else tc.play() },
                        KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
                    handler.postDelayed({
                        playIcon.kind =
                            if (npPlaying || audio?.isMusicActive == true) 2 else 1
                        playIcon.invalidate()
                    }, 350)
                }
            }
            ctrlRow.addView(ctrlButton(0, false) {
                transport({ it.skipToPrevious() }, KeyEvent.KEYCODE_MEDIA_PREVIOUS)
            })
            ctrlRow.addView(playBtn)
            ctrlRow.addView(ctrlButton(3, false) {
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
            val volPct = shadowText(TextView(ctx).apply {
                textSize = 11f
                gravity = Gravity.END
                setTextColor(Color.argb(215, 255, 255, 255))
            })
            fun streamMax(): Int = try {
                audio?.getStreamMaxVolume(AudioManager.STREAM_MUSIC) ?: 15
            } catch (t: Throwable) { 15 }
            fun streamCur(): Int = try {
                audio?.getStreamVolume(AudioManager.STREAM_MUSIC) ?: 0
            } catch (t: Throwable) { 0 }
            var volTracking = false
            val seek = SeekBar(ctx).apply {
                minimumHeight = dp(24); setPadding(dp(6), 0, dp(6), 0)
                max = streamMax()
                progress = streamCur()
            }
            fun syncVolume() {
                val max = streamMax()
                val cur = streamCur().coerceIn(0, max)
                if (seek.max != max) seek.max = max
                if (!volTracking && seek.progress != cur) seek.progress = cur
                volPct.text = if (max > 0) "${cur * 100 / max}%" else ""
            }
            seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, v: Int, fromUser: Boolean) {
                    if (fromUser) {
                        try {
                            audio?.setStreamVolume(AudioManager.STREAM_MUSIC,
                                v.coerceIn(0, streamMax()), 0)
                        } catch (t: Throwable) { /* ignore */ }
                        val max = streamMax()
                        volPct.text = if (max > 0) "${v * 100 / max}%" else ""
                        scheduleDismiss(ctx)
                    }
                }
                override fun onStartTrackingTouch(sb: SeekBar?) { volTracking = true }
                override fun onStopTrackingTouch(sb: SeekBar?) {
                    volTracking = false
                    syncVolume() // settle on the system's real index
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
            content.addView(
                if (glass) glassPanel(24, bar, 10, 10)
                else bar.apply {
                    setPadding(dp(10), dp(10), dp(10), dp(10))
                    background = GradientDrawable().apply {
                        cornerRadius = dp(20).toFloat()
                        setColor(Color.argb(64, 255, 255, 255))
                        setStroke(dp(1), Color.argb(70, 255, 255, 255))
                    }
                },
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
            content.addView(pill, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, dp(30)).apply {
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
            val bgDrawable = BgLoader.load(ctx, cardW, cardH, deviceAddress)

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
            if (bgDrawable != null) {
                // background = exactly card size, center-crop fill, no letterbox
                val bgView = ImageView(ctx).apply {
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    setImageDrawable(bgDrawable)
                }
                root.addView(bgView, FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT))
                // light scrim: darker at top/bottom edges only, art stays visible
                val scrim = View(ctx).apply {
                    background = GradientDrawable(
                        GradientDrawable.Orientation.TOP_BOTTOM,
                        intArrayOf(
                            Color.argb(if (glass) 52 else 90, 0, 0, 0),
                            Color.argb(0, 0, 0, 0),
                            Color.argb(0, 0, 0, 0),
                            Color.argb(if (glass) 66 else 110, 0, 0, 0)
                        )
                    )
                }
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

            // tap to dismiss, swipe down to dismiss
            var downY = 0f
            var downTime = 0L
            root.setOnTouchListener { v, e ->
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> { downY = e.rawY; downTime = e.eventTime; true }
                    MotionEvent.ACTION_MOVE -> {
                        val dy = e.rawY - downY
                        if (dy > 0) v.translationY = dy
                        true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        val dy = e.rawY - downY
                        when {
                            dy > dp(60) -> animateOut(ctx, v)
                            abs(dy) < dp(12) && e.eventTime - downTime < 350 -> animateOut(ctx, v)
                            else -> v.animate().translationY(0f).setDuration(180).start()
                        }
                        true
                    }
                    else -> false
                }
            }

            try {
                wm.addView(windowRoot, params)
            } catch (t: Throwable) {
                return@post
            }
            view = windowRoot
            showing = true
            animatedBg?.start()

            // entrance: springy morph (scale + rise + fade) in glass mode
            root.alpha = 0f
            root.translationY = dp(160).toFloat()
            if (glass) {
                root.pivotX = cardW / 2f
                root.pivotY = cardH.toFloat()
                root.scaleX = 0.94f
                root.scaleY = 0.94f
            }
            root.animate()
                .alpha(1f).translationY(0f).scaleX(1f).scaleY(1f)
                .setDuration(500)
                .setInterpolator(OvershootInterpolator(if (glass) 1.15f else 1.1f))
                .start()
            ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 650
                startDelay = 150
                addUpdateListener { check?.progress = it.animatedValue as Float }
                start()
            }

            // live now-playing updates while the popup is visible
            if (npRowView != null && npPerm) {
                val watcher = NowPlaying.Watcher(ctx) { controller, info ->
                    npController = controller
                    if (info != null) {
                        updateNp(info)
                        playIcon.kind = if (info.playing) 2 else 1
                        playIcon.invalidate()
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
            batteryIcon?.level = battery
            batteryLabel?.text = batteryText(battery)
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
            airRings?.forEachIndexed { i, r -> if (levels[i] in 0..100) r.level = levels[i] }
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

    private fun animateOut(context: Context, v: View) {
        dismissRunnable?.let { handler.removeCallbacks(it) }
        val windowView = view ?: v
        v.animate().alpha(0f).translationY(v.height.toFloat() * 0.6f)
            .scaleX(0.96f).scaleY(0.96f)
            .setDuration(260)
            .withEndAction { remove(context, windowView) }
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
            root.addView(TextView(ctx).apply {
                text = "✕"; textSize = 18f; setTextColor(Color.parseColor("#FF8A8A"))
                typeface = Typeface.DEFAULT_BOLD
            })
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
            try { wm.addView(root, params) } catch (t: Throwable) { return@post }
            view = root
            showing = true
            currentAddress = null
            root.alpha = 0f
            root.translationY = dp(80).toFloat()
            if (glass) { root.scaleX = 0.96f; root.scaleY = 0.96f }
            root.animate().alpha(1f).translationY(0f).scaleX(1f).scaleY(1f)
                .setDuration(380)
                .setInterpolator(OvershootInterpolator(if (glass) 1.15f else 1.0f)).start()
            dismissRunnable?.let { handler.removeCallbacks(it) }
            dismissRunnable = Runnable { view?.let { animateOut(ctx, it) } }
            handler.postDelayed(dismissRunnable!!, 2500)
        }
    }

    private fun remove(context: Context, v: View) {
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
        return try {
            if (Build.VERSION.SDK_INT >= 28) {
                val source = ImageDecoder.createSource(file)
                ImageDecoder.decodeDrawable(source) { decoder, info, _ ->
                    val iw = info.size.width.coerceAtLeast(1)
                    val ih = info.size.height.coerceAtLeast(1)
                    // scale so decoded image covers the card on both axes;
                    // cap at 2x card size to bound memory for huge GIFs
                    var scale = max(targetW.toFloat() / iw, targetH.toFloat() / ih)
                    val maxDim = max(targetW, targetH) * 2f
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
    }
}

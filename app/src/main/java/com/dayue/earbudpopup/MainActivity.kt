package com.dayue.earbudpopup

import androidx.activity.compose.setContent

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
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast

// v2.0.32 AGSL liquid-glass lens refraction for the nav capsule.
// Input "content" is the blurred backdrop snapshot behind the
// capsule. The capsule edge bends the backdrop along the SDF
// normal (bevel refraction), the selected pill acts as a convex
// lens (magnification toward its centre + stronger edge bend),
// RGB channels sample at slightly different offsets for chromatic
// dispersion, and a rim specular + travelling sheen finish it.
private const val AGSL_LIQUID = """
uniform shader content;
uniform float2 uSize;
uniform float4 uPill;
uniform float uRadius;
uniform float uPillRadius;
uniform float uFlow;
uniform float uBoost;
uniform float uDensity;

float sdRoundBox(float2 p, float2 b, float r) {
    float2 q = abs(p) - b + r;
    return length(max(q, float2(0.0))) +
        min(max(q.x, q.y), 0.0) - r;
}
float capsuleSdf(float2 p) {
    return sdRoundBox(p - uSize * 0.5, uSize * 0.5, uRadius);
}
float pillSdf(float2 p) {
    float2 c = uPill.xy + uPill.zw * 0.5;
    return sdRoundBox(p - c, uPill.zw * 0.5, uPillRadius);
}
float2 capsuleNormal(float2 p) {
    float e = 1.5;
    float dx = capsuleSdf(p + float2(e, 0.0)) -
        capsuleSdf(p - float2(e, 0.0));
    float dy = capsuleSdf(p + float2(0.0, e)) -
        capsuleSdf(p - float2(0.0, e));
    float2 g = float2(dx, dy);
    float l = length(g);
    return l > 0.001 ? g / l : float2(0.0, -1.0);
}
float2 pillNormal(float2 p) {
    float e = 1.5;
    float dx = pillSdf(p + float2(e, 0.0)) -
        pillSdf(p - float2(e, 0.0));
    float dy = pillSdf(p + float2(0.0, e)) -
        pillSdf(p - float2(0.0, e));
    float2 g = float2(dx, dy);
    float l = length(g);
    return l > 0.001 ? g / l : float2(0.0, -1.0);
}

half4 main(float2 p) {
    float den = max(uDensity, 0.5);
    float dC = capsuleSdf(p);
    float dP = pillSdf(p);
    float2 nC = capsuleNormal(p);
    float2 nP = pillNormal(p);
    float2 light = normalize(float2(-0.45, -1.0));

    // capsule bevel refraction: strongest at the rim, flat centre
    float bevelC = 36.0 * den;
    float tC = smoothstep(bevelC, 0.0, -dC);
    float2 offset = nC * (tC * tC) * 32.0 * den;

    // pill convex lens: magnify toward centre + edge bend,
    // boost while sliding/dragging makes it feel liquid
    float2 pillC = uPill.xy + uPill.zw * 0.5;
    float insideP = smoothstep(2.0 * den, -6.0 * den, dP);
    float bevelP = 20.0 * den;
    float tP = smoothstep(bevelP, 0.0, -dP) * insideP;
    float lensK = 0.48 + uBoost * 0.22;
    offset += (pillC - p) * lensK * insideP;
    offset += nP * (tP * tP) * (24.0 + uBoost * 20.0) * den;

    // chromatic dispersion: RGB split along the offset
    float ca = 0.34 + uBoost * 0.26;
    half4 col;
    col.r = content.eval(p + offset * (1.0 + ca)).r;
    col.g = content.eval(p + offset).g;
    col.b = content.eval(p + offset * (1.0 - ca)).b;
    col.a = content.eval(p + offset).a;

    // saturation lift so refracted colour stays vivid
    float lum = dot(col.rgb, half3(0.299, 0.587, 0.114));
    col.rgb = mix(half3(lum), col.rgb, 1.25);

    // milky glass wash + blue pill tint
    col.rgb = mix(col.rgb, half3(1.0), 0.10);
    col.rgb = mix(col.rgb, half3(0.30, 0.56, 0.95),
        insideP * 0.05);

    // rim specular on capsule and pill, lit from top-left
    float rimC = smoothstep(3.5 * den, 0.0, abs(dC + 1.5 * den));
    float specC = rimC * (0.35 + 0.65 *
        max(dot(nC, light), 0.0));
    float rimP = smoothstep(3.0 * den, 0.0, abs(dP + 1.2 * den));
    float specP = rimP * (0.30 + 0.70 *
        max(dot(nP, light), 0.0)) * (0.8 + uBoost * 0.7);
    col.rgb += half3(specC * 0.55 + specP * 0.65);

    // travelling diagonal sheen
    float bandPos = (p.x + p.y * 0.6) / max(uSize.x, 1.0);
    float band = smoothstep(0.16, 0.0,
        abs(bandPos - uFlow * 1.6 + 0.3));
    col.rgb += half3(band * 0.10);

    return col;
}
"""

// v2.0.33: sharp convex-lens layer for the selected pill.
// Dayue on v2.0.32: "根本不是凸透镜" — rightly: the pill was
// refracting a 30dp-blurred backdrop strip with nothing detailed
// under it (labels/icons draw ABOVE the refraction layer), so
// magnification had nothing to magnify. This layer sits ABOVE
// the nav labels and samples a SHARP (unblurred, full-res)
// snapshot of backdrop strip + nav labels/icons, magnifying
// only inside the pill SDF and staying transparent outside it,
// so the icon/label under the pill visibly bulges like a real
// convex lens while it slides. Android 13+; any failure hides
// the layer and the v2.0.32 blurred refraction remains.
private const val AGSL_LENS = """
uniform shader content;
uniform float2 uSize;
uniform float4 uPill;
uniform float uPillRadius;
uniform float uBoost;
uniform float uDensity;
uniform float uFlow;

float sdRoundBox(float2 p, float2 b, float r) {
    float2 q = abs(p) - b + r;
    return length(max(q, float2(0.0))) +
        min(max(q.x, q.y), 0.0) - r;
}
float pillSdf(float2 p) {
    float2 c = uPill.xy + uPill.zw * 0.5;
    return sdRoundBox(p - c, uPill.zw * 0.5, uPillRadius);
}
float2 pillNormal(float2 p) {
    float e = 1.5;
    float dx = pillSdf(p + float2(e, 0.0)) -
        pillSdf(p - float2(e, 0.0));
    float dy = pillSdf(p + float2(0.0, e)) -
        pillSdf(p - float2(0.0, e));
    float2 g = float2(dx, dy);
    float l = length(g);
    return l > 0.001 ? g / l : float2(0.0, -1.0);
}

half4 main(float2 p) {
    float den = max(uDensity, 0.5);
    float dP = pillSdf(p);
    float inside = smoothstep(1.5 * den, -1.5 * den, dP);
    if (inside <= 0.001) return half4(0.0);
    float2 nP = pillNormal(p);
    float2 pillC = uPill.xy + uPill.zw * 0.5;
    // convex lens: sample pulled toward centre => image
    // magnified ~1/(1-k); k=0.40 is ~1.67x, boost while
    // sliding/dragging pushes it further, plus a radial
    // bulge term so magnification grows toward the rim
    // (spherical-lens feel, not flat zoom).
    float2 rel = pillC - p;
    float rNorm = clamp(length(rel) /
        max(uPill.z * 0.5, 1.0), 0.0, 1.0);
    float lensK = 0.58 + uBoost * 0.24 +
        rNorm * rNorm * 0.20;
    float2 offset = rel * lensK * inside;
    // strong edge bend in the bevel band
    float bevelP = 22.0 * den;
    float tP = smoothstep(bevelP, 0.0, -dP) * inside;
    offset += nP * (tP * tP) * (26.0 + uBoost * 22.0) * den;
    // chromatic dispersion along the offset
    float ca = 0.42 + uBoost * 0.30;
    half4 col;
    col.r = content.eval(p + offset * (1.0 + ca)).r;
    col.g = content.eval(p + offset).g;
    col.b = content.eval(p + offset * (1.0 - ca)).b;
    col.a = 1.0;
    float lum = dot(col.rgb, half3(0.299, 0.587, 0.114));
    col.rgb = mix(half3(lum), col.rgb, 1.18);
    // faint blue glass tint, mostly clear so the magnified
    // icon/label reads through the lens
    col.rgb = mix(col.rgb, half3(0.35, 0.60, 0.98), 0.07);
    col.rgb = mix(col.rgb, half3(1.0), 0.05);
    // rim specular + travelling sheen
    float2 light = normalize(float2(-0.45, -1.0));
    float rimP = smoothstep(3.2 * den, 0.0,
        abs(dP + 1.4 * den));
    float specP = rimP * (0.35 + 0.65 *
        max(dot(nP, light), 0.0)) * (0.9 + uBoost * 0.8);
    float bandPos = (p.x + p.y * 0.6) / max(uSize.x, 1.0);
    float band = smoothstep(0.14, 0.0,
        abs(bandPos - uFlow * 1.6 + 0.3));
    col.rgb += half3(specP * 0.75 + band * 0.12 * inside);
    col.a = inside * 0.97;
    return col;
}
"""

class MainActivity : androidx.activity.ComponentActivity() {
    // v2.1.0: Compose liquid-glass shell tab bridge. selectTab
    // writes here; the Compose bottom tabs observe and animate
    // the liquid pill. Initialised lazily so a Compose failure
    // can never block the View UI fallback.
    val liquidTabState: androidx.compose.runtime.MutableIntState by lazy {
        androidx.compose.runtime.mutableIntStateOf(0)
    }
    @Volatile var liquidShellActive = false
    private lateinit var statusText: TextView
    private lateinit var permText: TextView
    private lateinit var devicesText: TextView
    private lateinit var enableSwitch: LiquidToggleHostView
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
    // v2.0.26: horizontal page swipe -> switch tab (set in onCreate)
    private var tabSwipeHandler: ((Int) -> Unit)? = null
    private var tabIndexProvider: (() -> Int)? = null
    private var swipeDownX = 0f
    private var swipeDownY = 0f
    private var swipeOnSlider = false

    override fun dispatchTouchEvent(ev: android.view.MotionEvent): Boolean {
        try {
            when (ev.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    swipeDownX = ev.x; swipeDownY = ev.y
                    swipeOnSlider = hitSeekBar(window.decorView, ev.x, ev.y)
                }
                android.view.MotionEvent.ACTION_UP -> {
                    val dx = ev.x - swipeDownX
                    val dy = ev.y - swipeDownY
                    val need = 72f * resources.displayMetrics.density
                    // only in upper content area, not on nav capsule
                    val inContent = swipeDownY <
                        window.decorView.height - 130f *
                        resources.displayMetrics.density
                    if (!swipeOnSlider && inContent &&
                        kotlin.math.abs(dx) > need &&
                        kotlin.math.abs(dx) > kotlin.math.abs(dy) * 1.8f) {
                        val cur = tabIndexProvider?.invoke() ?: 0
                        val next = if (dx < 0) cur + 1 else cur - 1
                        if (next in 0..3) tabSwipeHandler?.invoke(next)
                    }
                }
            }
        } catch (t: Throwable) { /* swipe is best-effort */ }
        return super.dispatchTouchEvent(ev)
    }

    private fun hitSeekBar(v: android.view.View, x: Float, y: Float): Boolean {
        if (v.visibility != android.view.View.VISIBLE) return false
        val loc = IntArray(2); v.getLocationOnScreen(loc)
        // ev coords are window coords; decor is at screen origin-ish
        val inside = x >= loc[0] && x <= loc[0] + v.width &&
            y >= loc[1] && y <= loc[1] + v.height
        if (!inside) return false
        // sliders and switches own horizontal drags; a page
        // swipe must never start on them (v2.0.28)
        if (v is SeekBar || v is LiquidToggleHostView) return true
        if (v is android.view.ViewGroup) {
            for (i in 0 until v.childCount)
                if (hitSeekBar(v.getChildAt(i), x, y)) return true
        }
        return false
    }
    private var hideRecentsHint: TextView? = null
    private var userLeftHint = false
    private var bgGeneration = 0
    private var previewAnimated: AnimatedImageDrawable? = null
    private val chipUpdaters = mutableListOf<() -> Unit>()
    private val switchUpdaters = mutableListOf<() -> Unit>()
    private val islandPosUpdaters = mutableListOf<() -> Unit>()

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
        // v2.0.11: learn the punch-hole position from our own
        // window insets so the island capsule can align to it
        if (Build.VERSION.SDK_INT >= 28) {
            try {
                window.attributes = window.attributes.apply {
                    layoutInDisplayCutoutMode =
                        android.view.WindowManager.LayoutParams
                            .LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
            } catch (t: Throwable) { /* best effort */ }
        }
        window.decorView.setOnApplyWindowInsetsListener { v, insets ->
            IslandAnchor.record(this, insets)
            v.onApplyWindowInsets(insets)
        }
        window.decorView.post {
            IslandAnchor.record(this, window.decorView.rootWindowInsets)
        }
        applyExcludeFromRecents()
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()
        val glass = Prefs.liquidGlass(this)

        // v2.0.21: dark dashboard redesign — deep background,
        // rounded section cards, bottom floating capsule nav
        // with four tabs. Every pre-existing setting/entry is
        // migrated into a section, none dropped.
        val dashBg = Color.parseColor("#EEF1F8")
        val dashInk = Color.parseColor("#141824")
        val dashMuted = Color.parseColor("#6B7280")
        try {
            window.statusBarColor = dashBg
            window.navigationBarColor = dashBg
            window.decorView.systemUiVisibility =
                android.view.View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or
                android.view.View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
        } catch (t: Throwable) {}
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        // Header: compact dashboard row (icon + name + version)
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20), dp(40), dp(20), dp(12))
        }
        val headerIcon = ImageView(this).apply {
            setImageResource(R.drawable.ic_launcher_art)
            scaleType = ImageView.ScaleType.CENTER_CROP
            clipToOutline = true
            outlineProvider = object : android.view.ViewOutlineProvider() {
                override fun getOutline(v: android.view.View, o: android.graphics.Outline) {
                    o.setRoundRect(0, 0, v.width, v.height, dp(16).toFloat())
                }
            }
            elevation = dp(8).toFloat()
            contentDescription = "FitPop"
        }
        header.addView(headerIcon, LinearLayout.LayoutParams(dp(52), dp(52)).apply {
            rightMargin = dp(14)
        })
        val headerTexts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        headerTexts.addView(TextView(this).apply {
            text = "FitPop"
            textSize = 26f
            setTextColor(dashInk)
            typeface = Typeface.DEFAULT_BOLD
            letterSpacing = 0.01f
        })
        headerTexts.addView(TextView(this).apply {
            text = "通用耳机助手 · 全品牌耳机弹窗"
            textSize = 13f
            letterSpacing = 0.03f
            setTextColor(dashMuted)
        })
        header.addView(headerTexts, LinearLayout.LayoutParams(
            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        // Real versionName from the package (was hardcoded
        // v2.1.9 long after the app moved on).
        val appVersionName = try {
            packageManager.getPackageInfo(packageName, 0).versionName
        } catch (t: Throwable) { null } ?: "2.3.0"
        header.addView(TextView(this).apply {
            text = "v$appVersionName"
            textSize = 12f
            setTextColor(Color.parseColor("#2E5BFF"))
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(6), dp(12), dp(6))
            background = Glass.drawable(this@MainActivity, 14,
                GlassVariant.LIGHT, fillAlphaScale = 0.62f,
                liquid = 3.65f)
        })
        root.addView(header)

        fun pageBody() = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(8), dp(18), dp(118))
        }
        val dashBody = pageBody()      // 仪表盘
        val popupBody = pageBody()     // 弹窗
        val islandBody = pageBody()    // 灵动岛
        val settingsBody = pageBody()  // 设置
        val pageBodies = listOf(dashBody, popupBody, islandBody,
            settingsBody)

        // v2.0.24: static liquid glass (Dayue: "我就要液态玻璃").
        // No RenderEffect sampler (v2.0.22/23 launch crash);
        // glass = translucent gradient fill + specular band +
        // chromatic refraction rim + inner glow over a static
        // colourful glow backdrop that shows through the cards.
        fun card(): LinearLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(18), dp(20), dp(18))
            // v2.0.31: fill 1.08 -> 0.60 so the shared blurred
            // saturated backdrop (below) genuinely shows through
            // the card; liquid rim/bevel strengthened.
            background = Glass.drawable(this@MainActivity, 28,
                GlassVariant.LIGHT, fillAlphaScale = 0.50f,
                liquid = 3.65f)
            elevation = dp(5).toFloat()
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(14) }
        }
        fun title(t: String) = TextView(this).apply {
            text = t
            textSize = 16f
            letterSpacing = 0.01f
            compoundDrawablePadding = dp(8)
            setCompoundDrawablesWithIntrinsicBounds(
                GradientDrawable().apply {
                    cornerRadius = dp(2).toFloat()
                    setColors(intArrayOf(Color.parseColor("#2E7CF6"), Color.parseColor("#8FBCF7")))
                    orientation = GradientDrawable.Orientation.TOP_BOTTOM
                    setSize(dp(4), dp(16))
                }, null, null, null)
            setTextColor(dashInk)
            typeface = Typeface.DEFAULT_BOLD
            includeFontPadding = true
            setPadding(0, dp(4), 0, dp(8))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT)
        }
        fun sectionHead(t: String, sub: String) = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(4), dp(6), dp(4), dp(14))
            addView(TextView(this@MainActivity).apply {
                text = t; textSize = 22f
                setTextColor(dashInk)
                typeface = Typeface.DEFAULT_BOLD
            })
            addView(TextView(this@MainActivity).apply {
                text = sub; textSize = 13f
                setTextColor(dashMuted)
                setPadding(0, dp(3), 0, 0)
            })
        }
        dashBody.addView(sectionHead("仪表盘", "连接状态、当前设备与正在播放"))
        popupBody.addView(sectionHead("弹窗", "底部弹窗外观、背景与个性化"))
        islandBody.addView(sectionHead("灵动岛", "顶部胶囊开关、位置与高图层"))
        settingsBody.addView(sectionHead("设置", "权限、后台、历史与关于"))
        fun bodyText(t: String) = TextView(this).apply {
            text = t
            textSize = 14f
            setTextColor(dashMuted)
            setLineSpacing(0f, 1.32f)
            includeFontPadding = true
            // Explicit measured height: rows must never overlap
            // the next row, even at large font scales.
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT)
        }
        fun primaryButton(t: String, onClick: () -> Unit) = Button(this).apply {
            text = t
            textSize = 15f
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
            isAllCaps = false
            background = Glass.drawable(this@MainActivity, 16,
                GlassVariant.TINTED, Color.parseColor("#2E7CF6"),
                liquid = 3.45f)
            elevation = dp(4).toFloat()
            Glass.pressMorph(this)
            minHeight = dp(50)
            setPadding(dp(16), dp(10), dp(16), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
            setOnClickListener { onClick() }
        }
        fun ghostButton(t: String, onClick: () -> Unit) = Button(this).apply {
            text = t
            textSize = 14f
            setTextColor(Color.parseColor("#4057D6"))
            isAllCaps = false
            background = Glass.drawable(this@MainActivity, 16,
                GlassVariant.LIGHT, fillAlphaScale = 0.55f,
                liquid = 3.45f)
            Glass.pressMorph(this)
            minHeight = dp(46)
            setPadding(dp(16), dp(10), dp(16), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
            setOnClickListener { onClick() }
        }

        // Permission buttons reflect live state: when already
        // granted they read "已开启 ✓", are disabled, and never
        // jump to settings or toast "go turn it on" (that toast
        // misled Dayue while the permission was already on).
        // State re-checks on every refresh()/onResume.
        fun permButton(offLabel: String, onLabel: String,
                       isOn: () -> Boolean,
                       openSettings: () -> Unit): Button {
            lateinit var btn: Button
            fun sync() {
                val on = isOn()
                btn.text = if (on) onLabel else offLabel
                btn.isEnabled = !on
                btn.alpha = if (on) 0.65f else 1f
            }
            btn = ghostButton(offLabel) {
                if (isOn()) {
                    toast(onLabel)
                    sync()
                } else {
                    openSettings()
                }
            }
            islandPosUpdaters.add { sync() }
            sync()
            return btn
        }
        fun openNotifListenerSettings() {
            try {
                startActivity(Intent(
                    Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                toast("找到 FitPop 并开启通知使用权")
            } catch (t: Throwable) {
                toast("打不开系统设置，请到 设置 → 通知使用权 里手动开启")
            }
        }
        fun openA11ySettings() {
            try {
                startActivity(Intent(
                    Settings.ACTION_ACCESSIBILITY_SETTINGS))
                toast("找到「FitPop · 灵动岛高图层」并开启")
            } catch (t: Throwable) {
                toast("打不开无障碍设置，请到系统设置里手动找")
            }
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
                background = Glass.drawable(this@MainActivity, 18,
                    GlassVariant.TINTED, Color.parseColor("#2E7CF6"))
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
                        else Color.parseColor("#6B7280"))
                    chip.background = if (sel) null
                    else Glass.drawable(this@MainActivity, 18,
                        GlassVariant.LIGHT, fillAlphaScale = 0.52f,
                        liquid = 3.40f)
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
                    Glass.pressMorph(this)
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
            val sw = LiquidToggleHostView(this).apply {
                setCheckedSilent(get())
                onCheckedChange = { checked ->
                    set(checked)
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
            setTextColor(dashInk)
            typeface = Typeface.DEFAULT_BOLD
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        enableSwitch = LiquidToggleHostView(this).apply {
            setCheckedSilent(Prefs.enabled(this@MainActivity))
            onCheckedChange = { checked ->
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
        dashBody.addView(enableCard)

        // Current device card (v2.0 universal): brand/type/capabilities
        val currentCard = card()
        currentCard.addView(title("当前设备"))
        currentDeviceText = bodyText("")
        currentCard.addView(currentDeviceText)
        dashBody.addView(currentCard)

        // Supported brands / honest tiers (v2.0)
        val supportCard = card()
        supportCard.addView(title("支持的品牌与耳机类型"))
        supportCard.addView(bodyText(
            "真无线入耳、头戴式、贴耳式、颈挂式、有线耳机都能弹窗。\n\n" +
            Universal.SUPPORT_TIERS_TEXT))
        settingsBody.addView(supportCard)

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
        npCard.addView(permButton(
            "打开「通知使用权」设置", "通知使用权已开启 ✓",
            { NowPlaying.hasPermission(this) }) {
            openNotifListenerSettings()
        })
        // mini player (visible when something is playing)
        val mini = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(10), dp(8), dp(10))
            background = GradientDrawable().apply {
                setColor(Color.argb(130, 255, 255, 255))
                cornerRadius = dp(16).toFloat()
                setStroke(dp(1), Color.argb(90, 140, 160, 200))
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
            setTextColor(dashInk)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        npArtist = TextView(this).apply {
            textSize = 12f
            setTextColor(dashMuted)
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
                dashInk)
            if (kind == 1) npPlayIcon = icon
            return FrameLayout(this).apply {
                isClickable = true
                Glass.pressMorph(this)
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
        dashBody.addView(npCard)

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
        settingsBody.addView(permCard)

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
        popupBody.addView(bgCard)

        // v2.0.21 sections: island card / popup personalization
        // card / settings extras card (was one 个性化 card)
        val customCard = card()
        customCard.addView(title("灵动岛"))
        customCard.addView(switchRow("灵动岛（顶部胶囊，与底部弹窗并存）",
            { Prefs.dynamicIsland(this) }) { v ->
            Prefs.setDynamicIsland(this, v)
            toast(if (v) "灵动岛已开启，点测试弹窗看看" else "已关闭，只剩底部弹窗")
        })
        // v2.0.11: island position — auto-aligns to the punch-hole
        // camera by default; sliders/drag fine-tune from there
        customCard.addView(bodyText(
            "底部弹窗照常从底部出现，灵动岛胶囊在顶部常驻显示电量，播放时变宽显示歌名；点胶囊可收起/唤出底部弹窗，上滑胶囊关闭。灵动岛位置：默认自动对齐屏幕挖孔摄像头；对不准时拖滑杆微调（顶部会实时预览胶囊），或点拖拽定位把胶囊拖到挖孔上松手保存。"))
        val islandXLabel = bodyText("")
        val islandYLabel = bodyText("")
        fun islandPosText() {
            val x = Prefs.islandOffsetX(this)
            val y = Prefs.islandOffsetY(this)
            islandXLabel.text = "水平偏移：$x dp" +
                if (x == 0) "（挖孔正中）" else ""
            islandYLabel.text = "垂直偏移：$y dp" +
                if (y == 0) "（与挖孔同高）" else ""
        }
        fun islandSlider(min: Int, max: Int, get: () -> Int,
                         set: (Int) -> Unit): SeekBar {
            val bar = SeekBar(this).apply {
                this.max = max - min
                progress = get() - min
                setPadding(dp(6), dp(4), dp(6), dp(4))
                Glass.styleSeekBar(this@MainActivity, this)
                setOnSeekBarChangeListener(
                    object : SeekBar.OnSeekBarChangeListener {
                        override fun onProgressChanged(
                            sb: SeekBar?, progress: Int, fromUser: Boolean) {
                            if (!fromUser) return
                            set(progress + min)
                            islandPosText()
                            Popup.previewIslandPosition(
                                this@MainActivity, draggable = false)
                        }
                        override fun onStartTrackingTouch(sb: SeekBar?) {}
                        override fun onStopTrackingTouch(sb: SeekBar?) {}
                    })
            }
            islandPosUpdaters.add {
                val v = get() - min
                if (bar.progress != v) bar.progress = v
                islandPosText()
            }
            return bar
        }
        islandPosText()
        customCard.addView(islandXLabel)
        customCard.addView(islandSlider(-120, 120,
            { Prefs.islandOffsetX(this) }) { v ->
            Prefs.setIslandOffset(this, v, Prefs.islandOffsetY(this))
        })
        customCard.addView(islandYLabel)
        customCard.addView(islandSlider(-20, 160,
            { Prefs.islandOffsetY(this) }) { v ->
            Prefs.setIslandOffset(this, Prefs.islandOffsetX(this), v)
        })
        customCard.addView(ghostButton("拖拽定位（把胶囊拖到挖孔上）") {
            if (!Popup.canShow(this) &&
                !IslandAccessibilityService.isActive())
                toast("先授予悬浮窗权限或开启灵动岛高图层，才能拖拽定位")
            else Popup.previewIslandPosition(this, draggable = true)
        })
        customCard.addView(ghostButton("对齐挖孔（重置位置）") {
            Prefs.setIslandOffset(this, 0, 0)
            islandPosUpdaters.forEach { it() }
            Popup.previewIslandPosition(this, draggable = false)
            toast("已重置，灵动岛自动对齐挖孔")
        })
        // v2.0.12: optional accessibility high layer. Normal
        // overlays sit below the status bar, so status-bar icons
        // cover the capsule at the punch hole; the accessibility
        // overlay layer draws above them. Scope stated plainly.
        customCard.addView(bodyText(
            "状态栏高图层（可选）：普通悬浮窗的图层在状态栏之下，胶囊对齐挖孔时会被状态栏图标压住。开启 FitPop 无障碍服务后，胶囊会盖在状态栏上层。服务只用来画灵动岛，不读取屏幕内容、不代替点击、不收集数据（FitPop 没有联网权限）。不开启也能用灵动岛，只是胶囊会被状态栏图标压住。"))
        val islandA11yStatus = bodyText("")
        fun islandA11yText() {
            islandA11yStatus.text =
                if (IslandAccessibilityService
                        .isEnabledInSettings(this))
                    "当前：高图层已开启，胶囊盖在状态栏图标上层。"
                else
                    "当前：高图层未开启，胶囊可能被状态栏图标压住。"
        }
        islandA11yText()
        islandPosUpdaters.add { islandA11yText() }
        customCard.addView(islandA11yStatus)
        // v2.0.13: surface the last island failure (if any) so a
        // screenshot is enough to diagnose instead of a crash
        val islandErr = bodyText("")
        fun islandErrText() {
            val e = Prefs.lastIslandError(this)
            islandErr.text = if (e.isNullOrBlank()) ""
                else "上次灵动岛异常（已自动恢复，不影响使用）：$e"
        }
        islandErrText()
        islandPosUpdaters.add { islandErrText() }
        customCard.addView(islandErr)
        customCard.addView(permButton(
            "打开无障碍设置（开启灵动岛高图层）",
            "无障碍高图层已开启 ✓",
            { IslandAccessibilityService.isEnabledInSettings(this) }) {
            openA11ySettings()
        })
        // v2.2.0: animation preset + quick alerts
        customCard.addView(chipRow("动画预设",
            listOf("柔和" to 0, "利落" to 1, "弹跳" to 2),
            { Prefs.animPreset(this) }) {
            Prefs.setAnimPreset(this, it)
            toast("动画预设已切换，点测试弹窗看看")
        })
        customCard.addView(switchRow("短提示胶囊（低电/充满）",
            { Prefs.quickAlerts(this) }) {
            Prefs.setQuickAlerts(this, it)
        })
        islandBody.addView(customCard)
        // v2.3.0 实况 live activities — its own card so the
        // long description, status rows, buttons and switches
        // each measure their own height and never overlap.
        val liveCard = card()
        liveCard.addView(title("实况与高图层"))
        liveCard.addView(bodyText(
            "实况活动：下载/安装/上传等进行中通知的进度、计时/录音/导航的持续时间、充电电量，会以灵动岛胶囊实时显示。只显示应用名/标题/进度，不显示通知正文。实况需要「通知使用权」（读取进行中通知的进度）；胶囊盖过状态栏需要上面的无障碍高图层。无障碍服务只画胶囊，不读屏、不代点、不收集数据，FitPop 没有联网权限。"))
        val liveStatus = bodyText("")
        fun liveStatusText() {
            val notif = NowPlaying.hasPermission(this)
            val a11y = IslandAccessibilityService.isEnabledInSettings(this)
            liveStatus.text = "通知使用权：" + (if (notif) "已开启 ✓" else "未开启 ✗") +
                "\n无障碍高图层：" + (if (a11y) "已开启 ✓" else "未开启 ✗")
        }
        liveStatusText()
        islandPosUpdaters.add { liveStatusText() }
        liveCard.addView(liveStatus)
        liveCard.addView(permButton(
            "打开「通知使用权」设置（实况需要）", "通知使用权已开启 ✓",
            { NowPlaying.hasPermission(this) }) {
            openNotifListenerSettings()
        })
        liveCard.addView(permButton(
            "打开无障碍设置（高图层）", "无障碍高图层已开启 ✓",
            { IslandAccessibilityService.isEnabledInSettings(this) }) {
            openA11ySettings()
        })
        liveCard.addView(switchRow("实况活动（进度/计时胶囊）",
            { Prefs.liveActivity(this) }) {
            Prefs.setLiveActivity(this, it)
            LiveActivity.onSettingsChanged(this)
            toast(if (it) "实况已开启" else "实况已关闭")
        })
        liveCard.addView(switchRow("充电实况（插电显示电量）",
            { Prefs.chargingLive(this) }) {
            Prefs.setChargingLive(this, it)
            LiveActivity.onSettingsChanged(this)
        })
        islandBody.addView(liveCard)
        val popupSetCard = card()
        popupSetCard.addView(title("个性化"))
        popupSetCard.addView(switchRow("液态玻璃（Liquid Glass）",
            { Prefs.liquidGlass(this) }) { v ->
            Prefs.setLiquidGlass(this, v)
            toast(if (v) "液态玻璃已开启" else "已切回普通样式")
            recreate()
        })
        popupSetCard.addView(switchRow("自适应玻璃质量（掉帧自动降玻璃分辨率）",
            { Prefs.adaptiveGlass(this) }) { v ->
            Prefs.setAdaptiveGlass(this, v)
            toast(if (v) "自适应玻璃已开启" else "玻璃始终全质量")
            recreate()
        })
        popupSetCard.addView(bodyText("底部按钮文字"))
        val welcomeInput = EditText(this).apply {
            setText(Prefs.welcomeText(this@MainActivity))
            textSize = 15f
            setTextColor(dashInk)
            setHintTextColor(Color.parseColor("#9AA3B2"))
            hint = "Welcome"
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = Glass.drawable(this@MainActivity, 14,
                GlassVariant.LIGHT, fillAlphaScale = 0.62f,
                liquid = 3.35f)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) }
        }
        popupSetCard.addView(welcomeInput)
        popupSetCard.addView(ghostButton("保存按钮文字") {
            Prefs.setWelcomeText(this, welcomeInput.text.toString())
            welcomeInput.setText(Prefs.welcomeText(this))
            toast("已保存，点测试弹窗看看")
        })
        popupSetCard.addView(bodyText("自定义设备名（弹窗、断开提示、通知里显示的名字）"))
        customNameHint = bodyText("")
        popupSetCard.addView(customNameHint)
        customNameInput = EditText(this).apply {
            setText(Prefs.customNameFor(this@MainActivity,
                Prefs.lastDeviceAddress(this@MainActivity))
                ?: Prefs.customNameGlobal(this@MainActivity) ?: "")
            textSize = 15f
            setTextColor(dashInk)
            setHintTextColor(Color.parseColor("#9AA3B2"))
            hint = "例如：我的耳机"
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = Glass.drawable(this@MainActivity, 14,
                GlassVariant.LIGHT, fillAlphaScale = 0.62f,
                liquid = 3.35f)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) }
        }
        popupSetCard.addView(customNameInput)
        popupSetCard.addView(ghostButton("保存设备名") {
            val v = customNameInput?.text?.toString().orEmpty()
            Prefs.setCustomName(this, Prefs.lastDeviceAddress(this), v)
            toast(if (v.isBlank()) "已恢复默认设备名" else "已保存，点测试弹窗看看")
            refreshCustomNameUi()
        })
        popupSetCard.addView(ghostButton("恢复默认设备名") {
            Prefs.clearCustomName(this, Prefs.lastDeviceAddress(this))
            customNameInput?.setText("")
            toast("已恢复默认设备名")
            refreshCustomNameUi()
        })
        popupSetCard.addView(chipRow("自动消失时间",
            listOf("3 秒" to 3, "5 秒" to 5, "8 秒" to 8, "不消失" to 0),
            { Prefs.dismissSec(this) }) { Prefs.setDismissSec(this, it) })
        popupSetCard.addView(chipRow("弹窗大小",
            listOf("小" to 0.85f, "中" to 1.0f, "大" to 1.1f),
            { Prefs.sizeScale(this) }) { Prefs.setSizeScale(this, it) })
        popupSetCard.addView(chipRow("默认背景主题（无自定义背景时）",
            Themes.all.mapIndexed { i, t -> t.name to i },
            { Prefs.theme(this) }) {
            Prefs.setTheme(this, it); refreshBgPreview()
        })
        popupSetCard.addView(switchRow("显示耳机插画",
            { Prefs.showIllustration(this) }) { Prefs.setShowIllustration(this, it) })
        popupSetCard.addView(switchRow("弹窗时震动",
            { Prefs.vibrate(this) }) { Prefs.setVibrate(this, it) })
        popupSetCard.addView(switchRow("断开连接时小卡片提示",
            { Prefs.disconnectFeedback(this) }) { Prefs.setDisconnectFeedback(this, it) })
        popupBody.addView(popupSetCard)
        val settingsCard = card()
        settingsCard.addView(title("应用设置"))
        settingsCard.addView(switchRow("在最近任务中隐藏",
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
        settingsCard.addView(hideRecentsHint)
        updateHideRecentsHint()
        settingsCard.addView(chipRow("低电量提醒（低于此电量通知）",
            listOf("关" to 0, "10%" to 10, "20%" to 20, "30%" to 30),
            { Prefs.lowBattThreshold(this) }) { Prefs.setLowBattThreshold(this, it) })
        settingsBody.addView(settingsCard)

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
        settingsBody.addView(histCard)

        // Devices card
        val devCard = card()
        devCard.addView(title("已配对设备"))
        devicesText = bodyText("正在读取已配对设备…")
        devCard.addView(devicesText)
        settingsBody.addView(devCard)

        val aboutCard = card()
        aboutCard.addView(title("关于"))
        aboutCard.addView(bodyText(
            "FitPop · 版本 $appVersionName · 通用耳机助手\n" +
            "全品牌、全类型耳机连接弹窗 + 灵动岛。无联网权限，" +
            "不收集、不上传任何数据。"))
        // v2.0.34: liquid-glass diagnostics — Dayue's recording
        // showed no lens magnification at all on MagicOS, so
        // the AGSL layer may be silently falling back. This
        // row reports each layer's real state for a screenshot.
        val glassStatusText = bodyText(
            "液态玻璃状态：检测中…\n" +
            "Android API " + android.os.Build.VERSION.SDK_INT +
            " · 放大兜底：已开启（选中标签 1.42×）")
        aboutCard.addView(glassStatusText)
        settingsBody.addView(aboutCard)

        // v2.0.21: four section pages + bottom floating glass
        // capsule nav (仪表盘 / 弹窗 / 灵动岛 / 设置)
        val pageScrollers = pageBodies.map { b ->
            ScrollView(this).apply {
                isVerticalScrollBarEnabled = false
                addView(b)
                visibility = android.view.View.GONE
            }
        }
        val contentFrame = FrameLayout(this)
        pageScrollers.forEach { contentFrame.addView(it,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT)) }
        root.addView(contentFrame, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))

        val navTabs = listOf(
            "⌂" to "仪表盘", "▤" to "弹窗",
            "◎" to "灵动岛", "⚙" to "设置")
        val navIndicator = android.view.View(this).apply {
            // selected pill: tinted glass, specular highlight
            // travels with it as it slides between tabs
            background = Glass.drawable(this@MainActivity, 26,
                GlassVariant.TINTED, Color.parseColor("#4A90F2"),
                fillAlphaScale = 0.16f, liquid = 3.55f)
            elevation = dp(4).toFloat()
        }
        val navRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6), dp(10), dp(6), dp(10))
        }
        val navItems = mutableListOf<LinearLayout>()
        var currentTab = 0
        var pillAnimator: android.animation.ValueAnimator? = null
        // v2.0.32: assigned by the AGSL refraction engine below;
        // syncs pill geometry/flow/boost into shader uniforms.
        var navShaderSync: () -> Unit = {}
        // v2.0.34: shader-independent convex-lens guarantee.
        // Dayue's v2.0.33 recording showed NO magnification —
        // the AGSL lens layer is silently dead on his MagicOS.
        // So the selected tab's icon+label now really scale to
        // 1.42x with a spring (bulging past the pill like a
        // magnified image), neighbours swell continuously as
        // the pill centre approaches during slide/drag. This
        // works on every ROM; the shader, when alive, adds
        // refraction on top.
        fun styleNavFor(selIndex: Int) {
            navItems.forEachIndexed { i, item ->
                val sel = i == selIndex
                (item.getChildAt(0) as TextView).setTextColor(
                    if (sel) Color.parseColor("#1668DC") else dashMuted)
                (item.getChildAt(1) as TextView).setTextColor(
                    if (sel) Color.parseColor("#1668DC") else dashMuted)
                val target = if (sel) 1.42f else 1f
                item.animate().scaleX(target).scaleY(target)
                    .setDuration(380)
                    .setInterpolator(Motion.springSoft).start()
            }
        }
        fun applyLensScales(pillCenterX: Float) {
            // continuous magnification by distance to pill
            // centre: 1.42x under the pill, fading to 1.0x one
            // segment away — the lens sweep is visible even
            // with no shader at all.
            try {
                navItems.forEach { item ->
                    if (item.width <= 0) return@forEach
                    val c = item.left + item.width / 2f
                    val d = kotlin.math.abs(pillCenterX - c) /
                        item.width.toFloat()
                    val k = (1f - d).coerceIn(0f, 1f)
                    val sc = 1f + 0.42f * k * k * (3f - 2f * k)
                    item.animate().cancel()
                    item.scaleX = sc; item.scaleY = sc
                }
            } catch (t: Throwable) { /* decorative */ }
        }
        fun styleNav() = styleNavFor(currentTab)
        fun pillTargetX(index: Int): Float {
            val item = navItems.getOrNull(index) ?: return 0f
            return item.left.toFloat() - dp(6)
        }
        fun layoutPill() {
            val item = navItems.getOrNull(currentTab) ?: return
            if (item.width <= 0) return
            val lp = navIndicator.layoutParams
                as FrameLayout.LayoutParams
            lp.width = item.width
            lp.height = item.height
            lp.leftMargin = dp(6)
            lp.topMargin = dp(10)
            navIndicator.layoutParams = lp
        }
        // v2.0.26: spring slide with liquid stretch — pill elongates
        // toward travel direction and squashes vertically mid-flight,
        // specular flow + boost ride along, then settles exactly.
        fun animatePillTo(index: Int, animate: Boolean) {
            layoutPill()
            val targetX = pillTargetX(index)
            pillAnimator?.cancel()
            if (!animate) {
                navIndicator.translationX = targetX
                navIndicator.scaleX = 1f; navIndicator.scaleY = 1f
                return
            }
            val fromX = navIndicator.translationX
            val dist = kotlin.math.abs(targetX - fromX)
            val itemW = navItems.getOrNull(index)?.width?.toFloat()
                ?.coerceAtLeast(1f) ?: 1f
            val stretch = (dist / itemW * 0.30f).coerceIn(0.10f, 0.55f)
            val gd = navIndicator.background as? GlassDrawable
            pillAnimator = android.animation.ValueAnimator
                .ofFloat(0f, 1f).apply {
                duration = 600
                interpolator = Motion.springBouncy
                addUpdateListener {
                    val f = it.animatedFraction
                    navIndicator.translationX =
                        fromX + (targetX - fromX) * f
                    val wave = kotlin.math.sin(
                        (f.coerceIn(0f, 1f) * Math.PI).toFloat())
                    navIndicator.scaleX = 1f + stretch * wave
                    navIndicator.scaleY = 1f - stretch * 0.45f * wave
                    gd?.boost = wave * 1.0f
                    applyLensScales(dp(6) +
                        navIndicator.translationX +
                        navIndicator.width / 2f)
                    navShaderSync()
                }
                addListener(object :
                    android.animation.AnimatorListenerAdapter() {
                    override fun onAnimationEnd(
                        a: android.animation.Animator) {
                        navIndicator.translationX = targetX
                        navIndicator.scaleX = 1f
                        navIndicator.scaleY = 1f
                        gd?.boost = 0f
                        styleNavFor(index)
                        navShaderSync()
                    }
                    override fun onAnimationCancel(
                        a: android.animation.Animator) {
                        navIndicator.scaleX = 1f
                        navIndicator.scaleY = 1f
                        gd?.boost = 0f
                    }
                })
                start()
            }
        }
        fun moveNavIndicator(animate: Boolean) =
            animatePillTo(currentTab, animate)
        var tabGen = 0
        // v2.0.30: assigned after the backdrop exists; refreshes
        // the single nav backdrop-blur layer (see below).
        var navBlurRefresh: () -> Unit = {}
        fun resetPage(i: Int) {
            val sc = pageScrollers[i]
            sc.animate().cancel()
            sc.alpha = 1f; sc.translationX = 0f; sc.translationY = 0f
            sc.scaleX = 1f; sc.scaleY = 1f
            val b = pageBodies[i]
            for (c in 0 until b.childCount) {
                val child = b.getChildAt(c)
                child.animate().cancel()
                child.alpha = 1f; child.translationX = 0f
                child.translationY = 0f
                child.scaleX = 1f; child.scaleY = 1f
            }
        }
        // v2.0.27 bug fix (Dayue recording): page switch used to
        // fade the whole scroller in from alpha 0 while every card
        // also staggered in from alpha 0 with delays, and child
        // animators of hidden pages were never cancelled — rapid
        // switching left pages translucent, blank, or showing the
        // previous page's title over the new page's cards.
        // Now: cancel+reset every page, only the target is
        // VISIBLE at full alpha, slide-only entrance, generation
        // token so stale end-actions cannot resurrect a page.
        fun selectTab(index: Int, animate: Boolean = true) {
            if (index == currentTab &&
                pageScrollers[index].visibility ==
                    android.view.View.VISIBLE) {
                resetPage(index)
                animatePillTo(index, animate)
                styleNav()
                return
            }
            tabGen++
            val gen = tabGen
            val dir = if (index > currentTab) 1 else -1
            pageScrollers.forEachIndexed { i, sc ->
                resetPage(i)
                if (i == index) {
                    sc.visibility = android.view.View.VISIBLE
                    if (animate) {
                        sc.translationX = dir * dp(40).toFloat()
                        sc.animate().translationX(0f)
                            .setDuration(380)
                            .setInterpolator(Motion.springSoft)
                            .withEndAction {
                                if (gen == tabGen) {
                                    sc.translationX = 0f
                                    sc.alpha = 1f
                                }
                            }.start()
                    }
                } else {
                    sc.visibility = android.view.View.GONE
                }
            }
            currentTab = index
            try { liquidTabState.intValue = index } catch (t: Throwable) {}
            styleNav()
            moveNavIndicator(animate)
            navBlurRefresh()
        }
        tabSwipeHandler = { selectTab(it) }
        tabIndexProvider = { currentTab }
        navTabs.forEachIndexed { i, (icon, label) ->
            val item = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding(0, dp(6), 0, dp(5))
                // v2.0.28: items never consume touches; the
                // capsule itself handles tap + pill drag
                isClickable = false
                addView(TextView(this@MainActivity).apply {
                    text = icon; textSize = 18f
                    gravity = Gravity.CENTER
                })
                addView(TextView(this@MainActivity).apply {
                    text = label; textSize = 10.5f
                    gravity = Gravity.CENTER
                    typeface = Typeface.DEFAULT_BOLD
                })
            }
            navItems.add(item)
            navRow.addView(item, LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        }
        // v2.0.28 bug fix (Dayue recording: nav capsule sat at
        // the TOP over the header and every button was dead):
        // the v2.0.26 transparent drag layer was a plain View
        // with MATCH_PARENT height inside a WRAP_CONTENT
        // FrameLayout — a plain View measures to the full
        // AT_MOST size, so navWrap stretched over the whole
        // screen, navRow pinned to the top, and the drag layer
        // intercepted every touch on the page. Fix: no drag
        // layer at all. The capsule's height comes only from
        // navRow, it sits at Gravity.BOTTOM, and tap/drag is
        // handled by navWrap's own touch listener, which only
        // ever receives touches inside the capsule bounds.
        var navDownX = 0f
        var navLastX = 0f
        var navDragging = false
        // v2.0.21 bottom floating capsule nav: translucent
        // glass fill + edge highlight, floating over content.
        // v2.0.26: more transparent fill so glows refract through,
        // slow specular flow gliding across capsule + pill.
        // v2.0.30 FlClash-inspired liquid glass: FlClash (GPL-3.0,
        // Flutter/Impeller) does not crash because the engine owns
        // ONE backdrop copy shared by the floating glass layer —
        // blur + saturation boost + tint, glass only on floating
        // chrome, never per-card sampling. Idea borrowed, no code
        // copied (GPL). Native equivalent: exactly ONE backdrop
        // layer, inside the nav capsule only, fed by a downscaled
        // snapshot of the strip behind the capsule and blurred
        // with RenderEffect (API 31+). It is created lazily after
        // the first frame, every step is try/catch, and any
        // failure hides it and restores the v2.0.29 static glass.
        // Cards stay static — that is the FlClash lesson: few
        // layers, floating chrome only. (v2.0.22 crashed with a
        // sampler on every card at launch.)
        val navBlur = android.widget.ImageView(this).apply {
            scaleType = android.widget.ImageView.ScaleType.FIT_XY
            isClickable = false
            isFocusable = false
            visibility = android.view.View.GONE
        }
        // v2.0.33: sharp lens layer above the labels (see
        // AGSL_LENS). Exact-size, never clickable, hidden
        // until the engine below feeds it; below API 33 or
        // on any failure it simply never appears.
        val navLens = android.widget.ImageView(this).apply {
            scaleType = android.widget.ImageView.ScaleType.FIT_XY
            isClickable = false
            isFocusable = false
            visibility = android.view.View.GONE
        }
        val navWrap = FrameLayout(this).apply {
            background = Glass.drawable(this@MainActivity, 32,
                GlassVariant.LIGHT,
                fillAlphaScale =
                    if (android.os.Build.VERSION.SDK_INT >= 31)
                        0.20f else 0.85f,
                liquid = 3.65f)
            elevation = dp(14).toFloat()
            clipToOutline = true
            outlineProvider =
                object : android.view.ViewOutlineProvider() {
                    override fun getOutline(
                        v: android.view.View,
                        outline: android.graphics.Outline) {
                        val r = dp(32).toFloat()
                        outline.setRoundRect(0, 0, v.width, v.height, r)
                    }
                }
            // exact-size blur layer, sized from navWrap layout
            // below — never MATCH_PARENT in a WRAP_CONTENT parent
            // (the v2.0.26 full-screen interception bug).
            addView(navBlur, FrameLayout.LayoutParams(0, 0))
            addView(navIndicator, FrameLayout.LayoutParams(0, 0))
            addView(navRow, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT))
            addView(navLens, FrameLayout.LayoutParams(0, 0))
            // tap = select segment; drag = pill follows finger
            // with liquid stretch, nearest label lights up live,
            // release springs into place (v2.0.26 behaviour,
            // now scoped to the capsule itself)
            setOnTouchListener { v, e ->
                try {
                    val segW = v.width / 4f
                    when (e.actionMasked) {
                        android.view.MotionEvent.ACTION_DOWN -> {
                            navDownX = e.x; navLastX = e.x
                            navDragging = false
                            pillAnimator?.cancel()
                            layoutPill()
                            navIndicator.animate()
                                .scaleX(1.09f).scaleY(1.09f)
                                .setDuration(140).start()
                            (navIndicator.background as? GlassDrawable)
                                ?.boost = 0.55f
                        }
                        android.view.MotionEvent.ACTION_MOVE -> {
                            if (!navDragging &&
                                kotlin.math.abs(e.x - navDownX) >
                                    dp(6).toFloat()) navDragging = true
                            if (navDragging) {
                                val minX = pillTargetX(0)
                                val maxX = pillTargetX(3)
                                val want = e.x - dp(6) -
                                    navIndicator.width / 2f
                                navIndicator.translationX =
                                    want.coerceIn(minX, maxX)
                                val vel = (e.x - navLastX)
                                val st = (kotlin.math.abs(vel) /
                                    dp(60).toFloat() * 0.34f)
                                    .coerceIn(0f, 0.48f)
                                navIndicator.scaleX = 1.09f + st
                                navIndicator.scaleY =
                                    1.09f - st * 0.42f
                                val center = navIndicator.translationX +
                                    dp(6) + navIndicator.width / 2f
                                val nearest = (center / segW).toInt()
                                    .coerceIn(0, 3)
                                navItems.forEachIndexed { i, item ->
                                    val col = if (i == nearest)
                                        Color.parseColor("#1668DC")
                                    else dashMuted
                                    (item.getChildAt(0) as TextView)
                                        .setTextColor(col)
                                    (item.getChildAt(1) as TextView)
                                        .setTextColor(col)
                                }
                                applyLensScales(center)
                            }
                            navLastX = e.x
                        }
                        android.view.MotionEvent.ACTION_UP,
                        android.view.MotionEvent.ACTION_CANCEL -> {
                            val idx = if (navDragging) {
                                val center = navIndicator.translationX +
                                    dp(6) + navIndicator.width / 2f
                                (center / segW).toInt().coerceIn(0, 3)
                            } else {
                                (e.x / segW).toInt().coerceIn(0, 3)
                            }
                            navDragging = false
                            selectTab(idx)
                        }
                    }
                    navShaderSync()
                } catch (t: Throwable) { /* nav stays usable */ }
                true
            }
        }
        // slow light flow across nav glass (static material,
        // animated highlight only — no sampling, no crash path)
        try {
            val flowAnim = android.animation.ValueAnimator
                .ofFloat(0f, 1f).apply {
                duration = 5200
                repeatCount =
                    android.animation.ValueAnimator.INFINITE
                interpolator =
                    android.view.animation.LinearInterpolator()
                addUpdateListener {
                    val f = it.animatedValue as Float
                    (navWrap.background as? GlassDrawable)?.flow = f
                    (navIndicator.background as? GlassDrawable)
                        ?.flow = (f + 0.35f) % 1f
                    navShaderSync()
                }
                start()
            }
            Motion.registerLoop(navWrap, flowAnim)
        } catch (t: Throwable) { /* flow is decorative */ }
        // backdrop: deep gradient + static soft colour glows
        // showing through the translucent glass cards (v2.0.21)
        val backdrop = FrameLayout(this)
        val dashBgView = DashBackdropView(this)
        backdrop.addView(dashBgView, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT))
        // v2.0.31: ONE shared blurred backdrop for the cards —
        // a downscaled snapshot of the glow scene, blurred +
        // saturation-boosted, sitting between the glow layer
        // and the page content. Cards (fill now 0.60) refract
        // this saturated colour field instead of flat white.
        // Total RenderEffect layers: this + nav capsule = 2.
        // Lazy, exact MATCH_PARENT inside a MATCH_PARENT parent
        // (not the v2.0.26 WRAP_CONTENT trap), never clickable,
        // any failure hides it and the vivid static glows +
        // translucent cards still read as glass.
        val sharedBlur = android.widget.ImageView(this).apply {
            scaleType = android.widget.ImageView.ScaleType.FIT_XY
            isClickable = false
            isFocusable = false
            alpha = 0.88f
            visibility = android.view.View.GONE
        }
        backdrop.addView(sharedBlur, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT))
        backdrop.addView(root, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT))
        backdrop.addView(navWrap, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
            leftMargin = dp(18); rightMargin = dp(18)
            bottomMargin = dp(16)
        })
        // v2.1.0: true liquid glass shell (Compose + Kyant0
        // Backdrop). The View pages (root) are hosted inside
        // the backdrop layer; the bottom tabs are Compose
        // glass refracting page + labels. Any setup failure
        // falls back to the v2.0.34 View UI (backdrop+navWrap).
        var shellOk = false
        try {
            backdrop.removeView(root)
            setContent {
                FitPopLiquidShell(
                    content = root,
                    tabs = navTabs,
                    selected = liquidTabState,
                    onSelect = { selectTab(it) }
                )
            }
            shellOk = true
            liquidShellActive = true
        } catch (t: Throwable) {
            shellOk = false
        }
        if (!shellOk) {
            try { (root.parent as? android.view.ViewGroup)
                ?.removeView(root) } catch (t: Throwable) {}
            backdrop.addView(root, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT))
            setContentView(backdrop)
        }
        selectTab(0, animate = false)
        navWrap.post { moveNavIndicator(false) }
        if (liquidShellActive) {
            try {
                glassStatusText.text =
                    "液态玻璃状态\n" +
                    "引擎：Kyant0 Backdrop 2.0.2（Compose 真折射）\n" +
                    "底栏：vibrancy + blur + lens 色散，药丸折射标签层\n" +
                    "开关：Kyant0 LiquidToggle 官方组件（按压膨胀透镜折射轨道）\n" +
                    "Android API " + android.os.Build.VERSION.SDK_INT
            } catch (t: Throwable) {}
        }

        // v2.0.30: single nav backdrop-blur engine (FlClash
        // lesson above). Lazy: first frame is pure static glass;
        // the blur layer only appears ~700ms in, and any failure
        // permanently disables it for this session.
        if (!liquidShellActive &&
            android.os.Build.VERSION.SDK_INT >= 31) {
            var blurDead = false
            var blurBusy = false
            var lastCapture = 0L
            var pendingRefresh = false
            var blurBitmap: android.graphics.Bitmap? = null
            var effectSet = false
            // v2.0.32: AGSL lens refraction (Android 13+). The
            // nav backdrop snapshot is blurred first, then a
            // RuntimeShader bends it: capsule-edge normal
            // refraction, pill lens magnification, RGB chromatic
            // dispersion, rim specular. Any failure (compile,
            // uniform, OEM quirk) drops back to the v2.0.31
            // blur-only chain; below API 33 blur-only as before.
            var agslShader: android.graphics.RuntimeShader? = null
            var lensShader: android.graphics.RuntimeShader? = null
            var lensDead =
                android.os.Build.VERSION.SDK_INT < 33
            var lensBitmap: android.graphics.Bitmap? = null
            var lensEffectSet = false
            var agslDead =
                android.os.Build.VERSION.SDK_INT < 33
            var agslFlow = 0f
            var blurState = "启动中"
            var agslState = if (agslDead)
                "不可用（API<33）" else "启动中"
            var lensState = if (lensDead)
                "不可用（API<33）" else "启动中"
            fun updateGlassStatus() {
                try {
                    glassStatusText.text =
                        "液态玻璃状态\n" +
                        "导航模糊：" + blurState + "\n" +
                        "折射 shader：" + agslState + "\n" +
                        "凸透镜层：" + lensState + "\n" +
                        "放大兜底：已开启（选中标签 1.42×）\n" +
                        "Android API " +
                        android.os.Build.VERSION.SDK_INT
                } catch (t: Throwable) { /* diagnostic only */ }
            }
            fun syncShader() {
                if (agslDead && lensDead) return
                try {
                    val sh = agslShader
                    if (sh == null && lensShader == null) return
                    if (navWrap.width <= 0 || navWrap.height <= 0)
                        return
                    val pw = navIndicator.width *
                        navIndicator.scaleX
                    val ph = navIndicator.height *
                        navIndicator.scaleY
                    val px = dp(6) + navIndicator.translationX -
                        (pw - navIndicator.width) / 2f
                    val py = dp(10) -
                        (ph - navIndicator.height) / 2f
                    agslFlow = (navWrap.background as?
                        GlassDrawable)?.flow ?: agslFlow
                    val boost = (navIndicator.background as?
                        GlassDrawable)?.boost ?: 0f
                    if (!agslDead) sh?.let {
                        it.setFloatUniform("uSize",
                            navWrap.width.toFloat(),
                            navWrap.height.toFloat())
                        it.setFloatUniform("uPill", px, py, pw, ph)
                        it.setFloatUniform("uRadius",
                            dp(32).toFloat())
                        it.setFloatUniform("uPillRadius",
                            dp(26).toFloat() * navIndicator.scaleY)
                        it.setFloatUniform("uFlow", agslFlow)
                        it.setFloatUniform("uBoost", boost)
                        it.setFloatUniform("uDensity",
                            resources.displayMetrics.density)
                        navBlur.invalidate()
                    }
                    if (!lensDead) lensShader?.let {
                        it.setFloatUniform("uSize",
                            navWrap.width.toFloat(),
                            navWrap.height.toFloat())
                        it.setFloatUniform("uPill", px, py, pw, ph)
                        it.setFloatUniform("uPillRadius",
                            dp(26).toFloat() * navIndicator.scaleY)
                        it.setFloatUniform("uBoost", boost)
                        it.setFloatUniform("uDensity",
                            resources.displayMetrics.density)
                        it.setFloatUniform("uFlow", agslFlow)
                        navLens.invalidate()
                    }
                } catch (t: Throwable) {
                    agslDead = true
                    lensDead = true
                    agslState = "已回退（" +
                        t.javaClass.simpleName + "）"
                    lensState = "已回退（uniform 同步失败）"
                    updateGlassStatus()
                    try {
                        navLens.visibility =
                            android.view.View.GONE
                    } catch (t2: Throwable) { /* hidden */ }
                }
            }
            navShaderSync = { syncShader() }
            fun killBlur(reason: String = "未知") {
                blurDead = true
                blurState = "已回退静态（" + reason + "）"
                if (!agslDead) agslState = "随模糊层停用"
                if (!lensDead) lensState = "随模糊层停用"
                updateGlassStatus()
                try {
                    navBlur.visibility = android.view.View.GONE
                    navBlur.setImageBitmap(null)
                    navLens.visibility = android.view.View.GONE
                    navLens.setImageBitmap(null)
                    navWrap.background = Glass.drawable(
                        this@MainActivity, 32, GlassVariant.LIGHT,
                        fillAlphaScale = 0.85f, liquid = 3.65f)
                } catch (t: Throwable) { /* static already */ }
            }
            fun captureNavBackdrop() {
                if (blurDead || blurBusy) return
                val now = android.os.SystemClock.uptimeMillis()
                if (now - lastCapture < 40L) {
                    if (!pendingRefresh) {
                        pendingRefresh = true
                        navWrap.postDelayed({
                            pendingRefresh = false
                            captureNavBackdrop()
                        }, 48L)
                    }
                    return
                }
                if (navWrap.width <= 0 || navWrap.height <= 0) return
                blurBusy = true
                try {
                    lastCapture = now
                    val navLoc = IntArray(2)
                    val bgLoc = IntArray(2)
                    navWrap.getLocationInWindow(navLoc)
                    backdrop.getLocationInWindow(bgLoc)
                    val left = navLoc[0] - bgLoc[0]
                    val top = navLoc[1] - bgLoc[1]
                    val down = 4
                    val bw = (navWrap.width / down).coerceAtLeast(1)
                    val bh = (navWrap.height / down).coerceAtLeast(1)
                    val bmp = android.graphics.Bitmap.createBitmap(
                        bw, bh, android.graphics.Bitmap.Config.ARGB_8888)
                    val canvas = android.graphics.Canvas(bmp)
                    canvas.scale(1f / down, 1f / down)
                    canvas.translate(-left.toFloat(), -top.toFloat())
                    canvas.clipRect(left, top,
                        left + navWrap.width, top + navWrap.height)
                    // backdrop scene only: glow background + page
                    // content. navWrap itself is never drawn, so
                    // no recursion and no pill in the sample.
                    dashBgView.draw(canvas)
                    root.draw(canvas)
                    val lp = navBlur.layoutParams
                        as FrameLayout.LayoutParams
                    if (lp.width != navWrap.width ||
                        lp.height != navWrap.height) {
                        lp.width = navWrap.width
                        lp.height = navWrap.height
                        navBlur.layoutParams = lp
                    }
                    if (!effectSet) {
                        effectSet = true
                        val blurFx = android.graphics.RenderEffect
                            .createBlurEffect(
                                dp(16).toFloat(), dp(16).toFloat(),
                                android.graphics.Shader.TileMode.MIRROR)
                        val sat = android.graphics.ColorMatrix()
                        sat.setSaturation(1.9f)
                        val satFx = android.graphics.RenderEffect
                            .createColorFilterEffect(
                                android.graphics.ColorMatrixColorFilter(sat))
                        val blurChain = android.graphics
                            .RenderEffect
                            .createChainEffect(satFx, blurFx)
                        var chained = false
                        if (!agslDead) {
                            try {
                                val sh = android.graphics
                                    .RuntimeShader(AGSL_LIQUID)
                                val fx = android.graphics
                                    .RenderEffect
                                    .createRuntimeShaderEffect(
                                        sh, "content")
                                navBlur.setRenderEffect(
                                    android.graphics.RenderEffect
                                        .createChainEffect(
                                            fx, blurChain))
                                agslShader = sh
                                chained = true
                                agslState = "生效中"
                                syncShader()
                            } catch (t: Throwable) {
                                agslDead = true
                                agslShader = null
                                agslState = "已回退（" +
                                    t.javaClass.simpleName + ": " +
                                    (t.message ?: "").take(60) + "）"
                            }
                        }
                        if (!chained)
                            navBlur.setRenderEffect(blurChain)
                    }
                    val old = blurBitmap
                    blurBitmap = bmp
                    navBlur.setImageBitmap(bmp)
                    navBlur.visibility = android.view.View.VISIBLE
                    blurState = "生效中"
                    updateGlassStatus()
                    if (old != null && old !== bmp && !old.isRecycled)
                        old.recycle()
                    // v2.0.33: sharp lens snapshot — backdrop
                    // strip + nav labels/icons at full res, no
                    // blur, so the pill lens has real detail
                    // (icon/label/scrolled text) to magnify.
                    // Independent failure: hides only the lens.
                    if (!lensDead) try {
                        val lbmp = android.graphics.Bitmap
                            .createBitmap(navWrap.width,
                                navWrap.height,
                                android.graphics.Bitmap.Config
                                    .ARGB_8888)
                        val lc = android.graphics.Canvas(lbmp)
                        lc.translate(-left.toFloat(),
                            -top.toFloat())
                        lc.clipRect(left, top,
                            left + navWrap.width,
                            top + navWrap.height)
                        dashBgView.draw(lc)
                        root.draw(lc)
                        lc.translate(left.toFloat(),
                            top.toFloat())
                        navRow.draw(lc)
                        if (!lensEffectSet) {
                            lensEffectSet = true
                            val lsh = android.graphics
                                .RuntimeShader(AGSL_LENS)
                            navLens.setRenderEffect(
                                android.graphics.RenderEffect
                                    .createRuntimeShaderEffect(
                                        lsh, "content"))
                            lensShader = lsh
                        }
                        val llp = navLens.layoutParams
                            as FrameLayout.LayoutParams
                        if (llp.width != navWrap.width ||
                            llp.height != navWrap.height) {
                            llp.width = navWrap.width
                            llp.height = navWrap.height
                            navLens.layoutParams = llp
                        }
                        val lold = lensBitmap
                        lensBitmap = lbmp
                        navLens.setImageBitmap(lbmp)
                        navLens.visibility =
                            android.view.View.VISIBLE
                        lensState = "生效中"
                        updateGlassStatus()
                        if (lold != null && lold !== lbmp &&
                            !lold.isRecycled) lold.recycle()
                        syncShader()
                    } catch (t: Throwable) {
                        lensDead = true
                        lensState = "已回退（" +
                            t.javaClass.simpleName + ": " +
                            (t.message ?: "").take(60) + "）"
                        updateGlassStatus()
                        try {
                            navLens.visibility =
                                android.view.View.GONE
                            navLens.setImageBitmap(null)
                        } catch (t2: Throwable) { /* hidden */ }
                    }
                } catch (t: Throwable) {
                    killBlur(t.javaClass.simpleName + ": " +
                        (t.message ?: "").take(60))
                } finally {
                    blurBusy = false
                }
            }
            navBlurRefresh = { captureNavBackdrop() }
            pageScrollers.forEach { sc ->
                sc.setOnScrollChangeListener { _, _, _, _, _ ->
                    captureNavBackdrop()
                }
            }
            navWrap.addOnLayoutChangeListener {
                    _, l, t, r, b, ol, ot, orr, ob ->
                if (r - l != orr - ol || b - t != ob - ot)
                    captureNavBackdrop()
            }
            // lazy start: launch never depends on the blur layer
            navWrap.postDelayed({ captureNavBackdrop() }, 700L)

            // v2.0.31: shared card backdrop engine (see sharedBlur
            // above). Independent dead-flag: if this layer fails,
            // the nav blur keeps working and vice versa.
            var sharedDead = false
            var sharedBitmap: android.graphics.Bitmap? = null
            var sharedEffectSet = false
            fun captureSharedBackdrop() {
                if (sharedDead) return
                if (!backdrop.isAttachedToWindow) return
                try {
                    if (backdrop.width <= 0 || backdrop.height <= 0)
                        return
                    val down = 6
                    val bw = (backdrop.width / down).coerceAtLeast(1)
                    val bh = (backdrop.height / down).coerceAtLeast(1)
                    val bmp = android.graphics.Bitmap.createBitmap(
                        bw, bh, android.graphics.Bitmap.Config.ARGB_8888)
                    val canvas = android.graphics.Canvas(bmp)
                    canvas.scale(1f / down, 1f / down)
                    // glow scene only — never page content, so no
                    // recursion and no text ghosting under cards
                    dashBgView.draw(canvas)
                    if (!sharedEffectSet) {
                        sharedEffectSet = true
                        val blurFx = android.graphics.RenderEffect
                            .createBlurEffect(
                                dp(26).toFloat(), dp(26).toFloat(),
                                android.graphics.Shader.TileMode.MIRROR)
                        val sat = android.graphics.ColorMatrix()
                        sat.setSaturation(2.0f)
                        val satFx = android.graphics.RenderEffect
                            .createColorFilterEffect(
                                android.graphics.ColorMatrixColorFilter(sat))
                        sharedBlur.setRenderEffect(
                            android.graphics.RenderEffect
                                .createChainEffect(satFx, blurFx))
                    }
                    val old = sharedBitmap
                    sharedBitmap = bmp
                    sharedBlur.setImageBitmap(bmp)
                    sharedBlur.visibility = android.view.View.VISIBLE
                    if (old != null && old !== bmp && !old.isRecycled)
                        old.recycle()
                } catch (t: Throwable) {
                    sharedDead = true
                    try {
                        sharedBlur.visibility =
                            android.view.View.GONE
                        sharedBlur.setImageBitmap(null)
                    } catch (t2: Throwable) { /* static glows */ }
                }
            }
            // refresh slowly so the drifting glows stay in sync
            // (capture is a 1/6-scale draw of one view — cheap)
            fun sharedTick() {
                if (sharedDead) return
                captureSharedBackdrop()
                if (!sharedDead && backdrop.isAttachedToWindow)
                    backdrop.postDelayed({ sharedTick() }, 4500L)
            }
            backdrop.postDelayed({ sharedTick() }, 760L)
        }

        // v2.0.31: slow glow drift — colour behind the glass
        // slowly orbits (28s period), specular flow already
        // glides over nav/pill. Decorative only, try/catch.
        try {
            val driftAnim = android.animation.ValueAnimator
                .ofFloat(0f, (Math.PI * 2).toFloat()).apply {
                duration = 28000
                repeatCount =
                    android.animation.ValueAnimator.INFINITE
                interpolator =
                    android.view.animation.LinearInterpolator()
                addUpdateListener {
                    dashBgView.phase = it.animatedValue as Float
                    dashBgView.invalidate()
                }
                start()
            }
            Motion.registerLoop(dashBgView, driftAnim)
        } catch (t: Throwable) { /* drift is decorative */ }

        // entrance: icon pops in and breathes, header rises,
        // dashboard cards stagger up
        Motion.popIn(headerIcon, delayMs = 60, fromScale = 0.45f,
            durationMs = 700, fromRotation = -14f)
        Motion.floatLoop(headerIcon, ampPx = dp(4).toFloat(),
            periodMs = 2600, startDelayMs = 820)
        Motion.breatheLoop(headerIcon, 1f, 1.05f,
            periodMs = 3000, startDelayMs = 880)
        for (i in 1 until header.childCount) {
            Motion.riseIn(header.getChildAt(i),
                delayMs = 160L + i * 90L,
                risePx = dp(18).toFloat(), durationMs = 580,
                slidePx = -dp(14).toFloat())
        }
        for (i in 0 until dashBody.childCount) {
            Motion.riseIn(dashBody.getChildAt(i),
                delayMs = 240L + i * 90L,
                risePx = dp(42).toFloat(), durationMs = 640)
        }
        Motion.riseIn(navWrap, delayMs = 420,
            risePx = dp(30).toFloat(), durationMs = 620)

        if (Prefs.enabled(this)) PopupService.start(this)
        requestRuntimePermissions()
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
        islandPosUpdaters.forEach { it() }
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

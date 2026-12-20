package com.dayue.earbudpopup

import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothDevice
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build

/**
 * Universal layer: brand + form-factor detection for ALL headphones.
 * The core (popup / battery / now playing / GIF background / custom
 * name) works the same for every brand; no brand-private commands
 * are ever sent.
 */

enum class Brand(val label: String) {
    EDIFIER("漫步者"), APPLE("Apple"), SONY("索尼"), BOSE("Bose"),
    SAMSUNG("三星"), HUAWEI("华为"), HONOR("荣耀"), XIAOMI("小米"),
    REDMI("红米"), OPPO("OPPO"), ONEPLUS("一加"), VIVO("vivo"),
    IQOO("iQOO"), NOTHING("Nothing"), SOUNDCORE("声阔 Soundcore"),
    JBL("JBL"), SENNHEISER("森海塞尔"), JABRA("捷波朗"),
    SKULLCANDY("Skullcandy"), QCY("QCY"), ONEMORE("万魔 1MORE"),
    FIIL("FIIL"), TANGMAI("唐麦"), BASEUS("倍思"), GOOGLE("Google"),
    MARSHALL("Marshall"), AUDIO_TECHNICA("铁三角"),
    BEYERDYNAMIC("拜雅"), AKG("AKG"), PHILIPS("飞利浦"),
    PANASONIC("松下"), LG("LG"), REALME("真我 realme"),
    MEIZU("魅族"), LENOVO("联想"), UGREEN("绿联"), GENERIC("通用")
}

enum class DeviceType(val label: String) {
    TWS("真无线入耳"), OVER_EAR("头戴式"), ON_EAR("贴耳式"),
    NECKBAND("颈挂式"), WIRED("有线耳机"), SPEAKER("音箱"),
    UNKNOWN("耳机")
}

/** What FitPop can actually do with this specific device. */
data class DeviceProfile(
    val rawName: String,
    val displayName: String,
    val address: String?,
    val brand: Brand,
    val type: DeviceType,
    /** L/R/case split battery available (AirPods/Beats advertisements). */
    val splitBattery: Boolean,
    /** Human-readable support tier for UI/README. */
    val tierLabel: String
) {
    val summary: String
        get() = "${brand.label} · ${type.label} · $tierLabel"
}

object Universal {
    private const val PREFS = "earbud_popup"

    // Known private-service UUIDs that identify a brand even when the
    // user renamed the device. Lowercase, no braces.
    private val UUID_BRANDS = mapOf(
        "edf00000-edfe-dfed-fedf-edfedfedfedf" to Brand.EDIFIER,
        // Sony MDR control services v1/v2 (Gadgetbridge Sony protocol)
        "96cc203e-5068-46ad-b32d-e316f5e069ba" to Brand.SONY,
        "956c7b26-d49a-4ba8-b03f-b17d393cb6e2" to Brand.SONY,
        // Samsung Galaxy Buds "SppNew" service (Buds2 and later)
        "2e73a4ad-332d-41fc-90e2-16bef06523f2" to Brand.SAMSUNG,
        // Apple AACP SDP record (AirPods Pro/Max)
        "74ec2172-0bad-4d01-8f77-997b2be0722a" to Brand.APPLE
    )

    private data class BrandRule(val brand: Brand, val tokens: List<String>)

    // Order matters: specific product lines before generic brand words.
    private val RULES = listOf(
        BrandRule(Brand.APPLE, listOf("airpods", "beats", "powerbeats")),
        BrandRule(Brand.SAMSUNG, listOf("galaxy buds", "samsung")),
        BrandRule(Brand.HUAWEI, listOf("freebuds", "freelace", "huawei", "华为")),
        BrandRule(Brand.HONOR, listOf("honor", "荣耀")),
        BrandRule(Brand.EDIFIER, listOf("edifier", "漫步者", "fit900", "w820", "w830", "w860", "lollipods", "neobuds")),
        BrandRule(Brand.SONY, listOf("wh-1000", "wf-1000", "linkbuds", "sony", "索尼")),
        BrandRule(Brand.BOSE, listOf("bose", "quietcomfort", "qc45", "qc ultra", "qc earbuds", "nc700", "nc 700")),
        BrandRule(Brand.REDMI, listOf("redmi", "红米")),
        BrandRule(Brand.XIAOMI, listOf("xiaomi", "小米", "mi buds", "buds 4", "buds 5")),
        BrandRule(Brand.ONEPLUS, listOf("oneplus", "一加")),
        BrandRule(Brand.OPPO, listOf("oppo", "enco")),
        BrandRule(Brand.IQOO, listOf("iqoo")),
        BrandRule(Brand.VIVO, listOf("vivo")),
        BrandRule(Brand.NOTHING, listOf("nothing", "cmf buds", "ear (", "ear 1", "ear 2", "ear (a")),
        BrandRule(Brand.SOUNDCORE, listOf("soundcore", "声阔", "anker", "liberty", "space q", "life q")),
        BrandRule(Brand.JBL, listOf("jbl", "tune", "live pro", "tour pro")),
        BrandRule(Brand.SENNHEISER, listOf("sennheiser", "森海", "momentum", "accentum")),
        BrandRule(Brand.JABRA, listOf("jabra", "捷波朗", "elite")),
        BrandRule(Brand.SKULLCANDY, listOf("skullcandy", "crusher", "rail")),
        BrandRule(Brand.QCY, listOf("qcy")),
        BrandRule(Brand.ONEMORE, listOf("1more", "万魔")),
        BrandRule(Brand.FIIL, listOf("fiil")),
        BrandRule(Brand.TANGMAI, listOf("tangmai", "唐麦")),
        BrandRule(Brand.BASEUS, listOf("baseus", "倍思")),
        BrandRule(Brand.GOOGLE, listOf("pixel buds", "google")),
        BrandRule(Brand.MARSHALL, listOf("marshall", "major", "minor", "motif")),
        BrandRule(Brand.AUDIO_TECHNICA, listOf("audio-technica", "铁三角", "ath-")),
        BrandRule(Brand.BEYERDYNAMIC, listOf("beyerdynamic", "拜雅", "amiron", "lagoon")),
        BrandRule(Brand.AKG, listOf("akg")),
        BrandRule(Brand.PHILIPS, listOf("philips", "飞利浦", "fidelio")),
        BrandRule(Brand.PANASONIC, listOf("panasonic", "松下", "technics")),
        BrandRule(Brand.LG, listOf("lg tone", "tone free")),
        BrandRule(Brand.REALME, listOf("realme", "真我")),
        BrandRule(Brand.MEIZU, listOf("meizu", "魅族", "lifeme")),
        BrandRule(Brand.LENOVO, listOf("lenovo", "联想", "thinkplus")),
        BrandRule(Brand.UGREEN, listOf("ugreen", "绿联", "hitune"))
    )

    fun detectBrand(raw: String, uuids: Collection<String> = emptyList()): Brand {
        val lower = raw.lowercase()
        for (rule in RULES) {
            if (rule.tokens.any { lower.contains(it) }) return rule.brand
        }
        for (u in uuids) {
            val b = UUID_BRANDS[u.lowercase().trim('{', '}')]
            if (b != null && b != Brand.GENERIC) return b
        }
        return Brand.GENERIC
    }

    fun detectType(raw: String, brand: Brand, btClass: Int? = null,
                   wired: Boolean = false): DeviceType {
        if (wired) return DeviceType.WIRED
        val n = raw.lowercase()
        fun has(vararg tokens: String) = tokens.any { n.contains(it) }
        when {
            has("speaker", "音箱", "soundlink", "flip", "charge", "boombox",
                "homepod", "echo", "小爱音箱", "天猫精灵") -> return DeviceType.SPEAKER
            has("freelace", "neckband", "颈挂", "flex", "tone", "挂脖") ->
                return DeviceType.NECKBAND
            has("qc earbuds", "quietcomfort earbuds") -> return DeviceType.TWS
            has("airpods max", "wh-", "qc35", "qc45", "qc ultra", "quietcomfort",
                "quietcomfort ultra head", "fit900", "w820", "w830", "w860",
                "space q", "life q", "momentum 4", "accentum", "major",
                "crusher", "studio pro", "studio3", "solo pro", "ult wear",
                "头戴") -> return DeviceType.OVER_EAR
            has("solo", "on-ear", "贴耳", "wh-ch") ->
                return DeviceType.ON_EAR
            has("buds", "airpods", "freebuds", "enco", "earbuds", "tws",
                "入耳", "wf-", "linkbuds", "powerbeats", "beats fit",
                "beats studio buds", "liberty", "neobuds", "lollipods",
                "elite", "pixel buds", "galaxy buds", "nothing ear",
                "cmf", "hitune", "minor", "motif", "rail", "tour",
                "live pro", "tone free") -> return DeviceType.TWS
        }
        return when (btClass) {
            BluetoothClass.Device.AUDIO_VIDEO_LOUDSPEAKER,
            BluetoothClass.Device.AUDIO_VIDEO_PORTABLE_AUDIO -> DeviceType.SPEAKER
            BluetoothClass.Device.AUDIO_VIDEO_HEADPHONES -> DeviceType.OVER_EAR
            BluetoothClass.Device.AUDIO_VIDEO_WEARABLE_HEADSET,
            BluetoothClass.Device.AUDIO_VIDEO_HANDSFREE -> DeviceType.TWS
            else -> if (brand == Brand.GENERIC) DeviceType.UNKNOWN else DeviceType.TWS
        }
    }

    fun tierLabel(splitBattery: Boolean): String =
        if (splitBattery) "弹窗+左右耳/盒电量" else "弹窗+电量"

    /** Beautified display name: brand + model, user prefixes stripped. */
    fun prettify(raw: String, brand: Brand): String {
        val name = raw.trim()
        if (name.isBlank()) return "蓝牙耳机"
        if (name.contains("Fit900NB", true)) return "漫步者 Fit900NB"
        // Cut everything before the brand/product token ("DaYue-EDIFIER-X" -> "EDIFIER-X")
        val lower = name.lowercase()
        var cut = name
        for (rule in RULES) {
            if (rule.brand != brand) continue
            var best = -1
            for (t in rule.tokens) {
                val i = lower.indexOf(t)
                if (i >= 0 && (best < 0 || i < best)) best = i
            }
            if (best > 0) cut = name.substring(best)
            break
        }
        cut = cut.trim(' ', '-', '_', '·')
        // Brand word -> friendly label, keep the model part as-is.
        val replacements = listOf(
            Regex("(?i)^EDIFIER[\\s\\-_]*") to "漫步者 ",
            Regex("(?i)^HUAWEI[\\s\\-_]*") to "华为 ",
            Regex("(?i)^HONOR[\\s\\-_]*") to "荣耀 ",
            Regex("(?i)^XIAOMI[\\s\\-_]*") to "小米 ",
            Regex("(?i)^REDMI[\\s\\-_]*") to "红米 ",
            Regex("(?i)^BASEUS[\\s\\-_]*") to "倍思 ",
            Regex("(?i)^1MORE[\\s\\-_]*") to "万魔 ",
            Regex("(?i)^SOUNDCORE[\\s\\-_]*") to "声阔 ",
            Regex("(?i)^SAMSUNG[\\s\\-_]*") to "三星 ",
            Regex("(?i)^SONY[\\s\\-_]*") to "索尼 "
        )
        for ((re, rep) in replacements) {
            if (re.containsMatchIn(cut)) { cut = cut.replace(re, rep).trim(); break }
        }
        return cut.ifBlank { name }
    }

    fun profile(rawName: String, address: String? = null,
                btClass: Int? = null, uuids: Collection<String> = emptyList(),
                wired: Boolean = false): DeviceProfile {
        val brand = if (wired) Brand.GENERIC else detectBrand(rawName, uuids)
        val type = detectType(rawName, brand, btClass, wired)
        val split = brand == Brand.APPLE && type == DeviceType.TWS
        return DeviceProfile(
            rawName = rawName,
            displayName = if (wired) rawName else prettify(rawName, brand),
            address = address,
            brand = brand,
            type = type,
            splitBattery = split,
            tierLabel = tierLabel(split)
        )
    }

    /** Profile from a bonded/connected BluetoothDevice (best-effort fields). */
    fun profileOf(context: Context, device: BluetoothDevice): DeviceProfile {
        val raw = PopupService.deviceName(context, device)
        val address = try { device.address } catch (t: Throwable) { null }
        val btClass = try { device.bluetoothClass?.deviceClass } catch (t: Throwable) { null }
        val uuids = if (Build.VERSION.SDK_INT < 31 ||
            context.checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT) ==
            PackageManager.PERMISSION_GRANTED) {
            try { device.uuids?.map { it.uuid.toString() } ?: emptyList() }
            catch (t: Throwable) { emptyList() }
        } else emptyList()
        return profile(raw, address, btClass, uuids)
    }

    // ---- per-device profile persistence ----
    private fun sp(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun saveProfile(context: Context, p: DeviceProfile) {
        val e = sp(context).edit()
        val encoded = listOf(p.brand.name, p.type.name, p.rawName)
            .joinToString("|") { it.replace("|", "/") }
        p.address?.takeIf { it.contains(':') || it == "airpods" || it == "wired" }
            ?.let { e.putString("profile_$it", encoded) }
        e.putString("profile_last", encoded)
        e.apply()
    }

    fun loadProfile(context: Context, address: String?): DeviceProfile? {
        val encoded = (address?.let { sp(context).getString("profile_$it", null) })
            ?: sp(context).getString("profile_last", null) ?: return null
        val parts = encoded.split("|", limit = 3)
        if (parts.size < 3) return null
        val raw = parts[2]
        // Recompute capabilities from brand+raw so app updates can widen support.
        val p = profile(raw, address,
            wired = parts[1] == DeviceType.WIRED.name)
        return p
    }

    fun lastProfile(context: Context): DeviceProfile? =
        loadProfile(context, Prefs.lastDeviceAddress(context))
            ?: Prefs.lastDeviceRawName(context)?.let {
                profile(it, Prefs.lastDeviceAddress(context))
            }

    /** Support-tier copy for the main UI / CoolAPK listing. */
    val SUPPORT_TIERS_TEXT = """
        所有品牌统一支持（弹窗 + 电量 + 正在播放 + GIF 背景）：
        漫步者、AirPods、索尼、Bose、三星、华为/荣耀 FreeBuds、小米/红米 Buds、OPPO Enco、一加、vivo/iQOO、Nothing、声阔 Soundcore、JBL、森海塞尔、捷波朗、QCY、万魔、FIIL、唐麦、倍思、Pixel Buds、Marshall、铁三角等所有蓝牙/有线耳机

        说明：电量能否显示取决于耳机是否上报（系统接口 / BLE 电池服务 / AirPods 广播解析），拿不到就显示「电量未知」。AirPods 可显示左右耳/充电盒电量。
    """.trimIndent()
}

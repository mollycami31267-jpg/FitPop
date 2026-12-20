package com.dayue.earbudpopup

/**
 * AirPods / Beats battery from Apple Continuity BLE advertisements.
 *
 * Manufacturer data (company id 0x004C stripped by Android), proximity
 * pairing message: [0]=0x07 type, [1]=0x19 length, [2]=0x01 prefix,
 * [3..4]=model id, [5]=status, [6]=pod batteries (low nibble = primary
 * pod, high nibble = secondary), [7]=charging flags (high nibble:
 * bit4 primary, bit5 secondary, bit6 case) + case battery (low nibble),
 * [8]=lid state. Battery nibbles: 0-9 -> x10%, 0xA -> 100%, 0xF -> unknown.
 * Status bit5 tells whether the primary pod is the left one.
 * Original implementation from the documented byte layout.
 */
data class AirPodsData(
    val modelName: String,
    val left: Int,
    val right: Int,
    val case: Int,
    val leftCharging: Boolean,
    val rightCharging: Boolean,
    val caseCharging: Boolean,
    val lidOpen: Boolean
)

object AirPodsParser {
    fun parse(data: ByteArray?): AirPodsData? {
        if (data == null) return null
        // Scan the Continuity TLV chain for the proximity pairing message.
        var i = 0
        while (i + 1 < data.size) {
            val type = data[i].toInt() and 0xFF
            val len = data[i + 1].toInt() and 0xFF
            if (type == 0x07 && len >= 9 && i + 2 + len <= data.size) {
                return parseMessage(data, i)
            }
            if (len == 0) break
            i += 2 + len
        }
        return null
    }

    private fun nibbleBattery(n: Int): Int = when {
        n in 0..9 -> n * 10
        n == 0xA -> 100
        else -> -1 // 0xF unknown sentinel, 0xB-0xE out of range
    }

    private fun parseMessage(d: ByteArray, off: Int): AirPodsData? {
        fun b(idx: Int) = d[off + idx].toInt() and 0xFF
        if (b(2) != 0x01) return null
        val model = (b(3) shl 8) or b(4)
        val status = b(5)
        val primaryLeft = status and 0x20 != 0
        val pods = b(6)
        val primaryBattery = nibbleBattery(pods and 0x0F)
        val secondaryBattery = nibbleBattery((pods shr 4) and 0x0F)
        val flagsAndCase = b(7)
        val caseBattery = nibbleBattery(flagsAndCase and 0x0F)
        val charging = (flagsAndCase shr 4) and 0x0F
        val primaryCharging = charging and 0x1 != 0
        val secondaryCharging = charging and 0x2 != 0
        val caseCharging = charging and 0x4 != 0
        val lid = b(8)
        return AirPodsData(
            modelName = modelName(model),
            left = if (primaryLeft) primaryBattery else secondaryBattery,
            right = if (primaryLeft) secondaryBattery else primaryBattery,
            case = caseBattery,
            leftCharging = if (primaryLeft) primaryCharging else secondaryCharging,
            rightCharging = if (primaryLeft) secondaryCharging else primaryCharging,
            caseCharging = caseCharging,
            lidOpen = lid in 0x30..0x37
        )
    }

    private fun modelName(model: Int): String = when (model) {
        0x0220 -> "AirPods"
        0x0E20 -> "AirPods Pro"
        0x1420 -> "AirPods Pro 2"
        0x1320 -> "AirPods 3"
        0x1920, 0x1B20 -> "AirPods 4"
        0x0A20 -> "AirPods Max"
        0x0C20 -> "Beats Solo Pro"
        0x1120 -> "Beats Studio Buds"
        0x0520 -> "Powerbeats Pro"
        else -> "AirPods"
    }
}

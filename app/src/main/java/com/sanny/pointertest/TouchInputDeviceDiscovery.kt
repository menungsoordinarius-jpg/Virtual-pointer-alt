package com.sanny.pointertest

import androidx.annotation.Keep
import java.io.File

@Keep
data class TouchInputDeviceInfo(
    val path: String,
    val name: String,
    val absMinX: Int,
    val absMaxX: Int,
    val absMinY: Int,
    val absMaxY: Int,
    val isMultiTouchTypeB: Boolean,
    val isDirect: Boolean,
    val summary: String
)

/**
 * Penemuan perangkat touchscreen di /dev/input/event* melalui output `getevent -p`
 * beserta pengecekan tambahan di /sys/class/input.
 */
@Keep
object TouchInputDeviceDiscovery {

    private val DEVICE_HEADER_REGEX = Regex("""^\s*add device \d+:\s*(/dev/input/event\d+)\s*$""")
    private val NAME_REGEX = Regex("""^\s*name:\s*"(.*)"\s*$""")
    private val AXIS_REGEX = Regex(
        """(?:^|\s)(0035|0036|0039|002f|0000|0001|ABS_MT_POSITION_X|ABS_MT_POSITION_Y|ABS_MT_TRACKING_ID|ABS_MT_SLOT|ABS_X|ABS_Y)\s*:\s*value\s+-?\d+,\s*min\s+(-?\d+),\s*max\s+(-?\d+)"""
    )

    private data class CandidateBuilder(
        val path: String,
        var name: String = "",
        var hasMtX: Boolean = false,
        var mtMinX: Int = 0,
        var mtMaxX: Int = 0,
        var hasMtY: Boolean = false,
        var mtMinY: Int = 0,
        var mtMaxY: Int = 0,
        var hasTrackingId: Boolean = false,
        var hasSlot: Boolean = false,
        var hasAbsX: Boolean = false,
        var absMinX: Int = 0,
        var absMaxX: Int = 0,
        var hasAbsY: Boolean = false,
        var absMinY: Int = 0,
        var absMaxY: Int = 0,
        var hasBtnTouch: Boolean = false,
        var hasDirectProp: Boolean = false
    ) {
        fun build(): TouchInputDeviceInfo? {
            val lowerName = name.lowercase()
            if (name == "PointerTest Controller Mouse" || name == "PointerTest Controller Keyboard") {
                return null
            }

            val sysDirect = readSysInputPropDirect(path)
            val direct = hasDirectProp || sysDirect

            val validMt = hasMtX && hasMtY && mtMaxX > mtMinX && mtMaxY > mtMinY
            val validSingle = hasAbsX && hasAbsY && absMaxX > absMinX && absMaxY > absMinY
            if (!validMt && !validSingle) {
                return null
            }
            if (!validMt && !direct) {
                // Hindari touchpad/joystick yang hanya punya ABS_X/ABS_Y tanpa INPUT_PROP_DIRECT
                return null
            }
            if ((lowerName.contains("mouse") || lowerName.contains("keyboard")) && !direct && !validMt) {
                return null
            }

            val minX = if (validMt) mtMinX else absMinX
            val maxX = if (validMt) mtMaxX else absMaxX
            val minY = if (validMt) mtMinY else absMinY
            val maxY = if (validMt) mtMaxY else absMaxY
            val typeB = validMt && (hasTrackingId || hasSlot)
            val summary =
                "$path name=\"$name\" X=[$minX..$maxX] Y=[$minY..$maxY] mtB=$typeB direct=$direct btnTouch=$hasBtnTouch"

            return TouchInputDeviceInfo(
                path = path,
                name = name,
                absMinX = minX,
                absMaxX = maxX,
                absMinY = minY,
                absMaxY = maxY,
                isMultiTouchTypeB = typeB,
                isDirect = direct,
                summary = summary
            )
        }

        fun score(info: TouchInputDeviceInfo): Int {
            var s = 0
            if (info.isDirect) s += 100
            if (info.isMultiTouchTypeB) s += 50
            if (hasMtX && hasMtY) s += 30
            if (hasBtnTouch) s += 15
            val lower = info.name.lowercase()
            if (lower.contains("touch") || lower.contains("ts") || lower.contains("sec_touchscreen")) s += 10
            if (lower.contains("stylus") || lower.contains("pen")) s -= 40
            if (lower.contains("mouse") || lower.contains("touchpad")) s -= 80
            return s
        }
    }

    fun parseGeteventOutput(output: String): Pair<TouchInputDeviceInfo?, String> {
        if (output.isBlank()) {
            return Pair(null, "Output getevent -p kosong")
        }

        val builders = ArrayList<CandidateBuilder>()
        var current: CandidateBuilder? = null
        var section = ""

        for (rawLine in output.lineSequence()) {
            val headerMatch = DEVICE_HEADER_REGEX.matchEntire(rawLine)
            if (headerMatch != null) {
                current = CandidateBuilder(path = headerMatch.groupValues[1])
                builders.add(current)
                section = ""
                continue
            }
            val c = current ?: continue

            val nameMatch = NAME_REGEX.matchEntire(rawLine)
            if (nameMatch != null) {
                c.name = nameMatch.groupValues[1]
                continue
            }

            val trimmed = rawLine.trim()
            when {
                trimmed.startsWith("ABS") -> section = "ABS"
                trimmed.startsWith("KEY") -> section = "KEY"
                trimmed.startsWith("REL") -> section = "REL"
                trimmed.startsWith("SYN") -> section = "SYN"
                trimmed.startsWith("SW") -> section = "SW"
                trimmed.startsWith("MSC") -> section = "MSC"
                trimmed.startsWith("LED") -> section = "LED"
                trimmed.startsWith("input props:") -> {
                    section = "PROPS"
                    if (trimmed.contains("INPUT_PROP_DIRECT")) {
                        c.hasDirectProp = true
                    }
                    continue
                }
                trimmed.startsWith("events:") -> {
                    section = ""
                    continue
                }
            }

            if (section == "PROPS" && trimmed.contains("INPUT_PROP_DIRECT")) {
                c.hasDirectProp = true
                continue
            }

            if (section == "KEY") {
                if (trimmed.contains("014a") || trimmed.contains("BTN_TOUCH")) {
                    c.hasBtnTouch = true
                }
                continue
            }

            if (section == "ABS") {
                val normalized = trimmed.replace(Regex("""^ABS\s*\([^)]*\):\s*"""), "")
                val axisMatch = AXIS_REGEX.find(normalized) ?: continue
                val code = axisMatch.groupValues[1]
                val minVal = axisMatch.groupValues[2].toIntOrNull() ?: continue
                val maxVal = axisMatch.groupValues[3].toIntOrNull() ?: continue
                when (code) {
                    "0035", "ABS_MT_POSITION_X" -> {
                        c.hasMtX = true
                        c.mtMinX = minVal
                        c.mtMaxX = maxVal
                    }
                    "0036", "ABS_MT_POSITION_Y" -> {
                        c.hasMtY = true
                        c.mtMinY = minVal
                        c.mtMaxY = maxVal
                    }
                    "0039", "ABS_MT_TRACKING_ID" -> {
                        c.hasTrackingId = true
                    }
                    "002f", "ABS_MT_SLOT" -> {
                        c.hasSlot = true
                    }
                    "0000", "ABS_X" -> {
                        c.hasAbsX = true
                        c.absMinX = minVal
                        c.absMaxX = maxVal
                    }
                    "0001", "ABS_Y" -> {
                        c.hasAbsY = true
                        c.absMinY = minVal
                        c.absMaxY = maxVal
                    }
                }
            }
        }

        val scored = ArrayList<Pair<Int, TouchInputDeviceInfo>>()
        for (b in builders) {
            val info = b.build() ?: continue
            scored.add(Pair(b.score(info), info))
        }

        if (scored.isEmpty()) {
            return Pair(
                null,
                "Tidak ada perangkat touchscreen cocok di getevent -p (terbaca ${builders.size} device)"
            )
        }

        scored.sortByDescending { it.first }
        val chosen = scored.first().second
        val diag = "Ditemukan ${scored.size} kandidat (terpilih: ${chosen.summary})"
        return Pair(chosen, diag)
    }

    private fun readSysInputPropDirect(eventPath: String): Boolean {
        return try {
            val node = eventPath.substringAfterLast('/')
            if (!node.startsWith("event")) return false
            val propFile = File("/sys/class/input/$node/device/properties")
            if (!propFile.canRead()) return false
            val raw = propFile.readText().trim()
            if (raw.isEmpty()) return false
            val lastWord = raw.split(Regex("""\s+""")).lastOrNull() ?: return false
            val mask = lastWord.toLongOrNull(16) ?: return false
            // INPUT_PROP_DIRECT = bit 1 (0x02)
            (mask and 0x02L) != 0L
        } catch (_: Throwable) {
            false
        }
    }
}

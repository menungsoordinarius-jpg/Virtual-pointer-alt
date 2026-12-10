package com.sanny.pointertest

import android.view.KeyEvent
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

enum class ControllerActionType {
    KEYBOARD,
    MOUSE_LEFT,
    MOUSE_RIGHT;

    companion object {
        fun fromName(raw: String?): ControllerActionType {
            return entries.firstOrNull { it.name == raw } ?: KEYBOARD
        }
    }
}

data class ControllerKeyDef(
    val label: String,
    val androidKeyCode: Int,
    val hidUsageId: Int,
    val hidModifierBit: Int = 0
)

data class ControllerButtonConfig(
    val id: String = UUID.randomUUID().toString(),
    val label: String,
    val xRatio: Float,
    val yRatio: Float,
    val sizeDp: Int = DEFAULT_SIZE_DP,
    val alphaPercent: Int = DEFAULT_ALPHA_PERCENT,
    val actionType: ControllerActionType = ControllerActionType.KEYBOARD,
    val keyCode: Int = KeyEvent.KEYCODE_SPACE,
    val useCtrl: Boolean = false,
    val useShift: Boolean = false,
    val useAlt: Boolean = false
) {
    companion object {
        const val MIN_SIZE_DP = 40
        const val MAX_SIZE_DP = 120
        const val DEFAULT_SIZE_DP = 64

        const val MIN_ALPHA_PERCENT = 15
        const val MAX_ALPHA_PERCENT = 100
        const val DEFAULT_ALPHA_PERCENT = 75
    }

    fun toJson(): JSONObject {
        return JSONObject().apply {
            put("id", id)
            put("label", label)
            put("xRatio", xRatio.toDouble())
            put("yRatio", yRatio.toDouble())
            put("sizeDp", sizeDp)
            put("alphaPercent", alphaPercent)
            put("actionType", actionType.name)
            put("keyCode", keyCode)
            put("useCtrl", useCtrl)
            put("useShift", useShift)
            put("useAlt", useAlt)
        }
    }
}

object ControllerKeyCatalog {
    const val HID_MOD_LEFT_CTRL = 0x01
    const val HID_MOD_LEFT_SHIFT = 0x02
    const val HID_MOD_LEFT_ALT = 0x04

    val allKeys: List<ControllerKeyDef> = buildList {
        add(ControllerKeyDef("Tanpa tombol utama (Modifier saja)", 0, 0, 0))

        // Tombol khusus
        add(ControllerKeyDef("Space", KeyEvent.KEYCODE_SPACE, 0x2C))
        add(ControllerKeyDef("Shift", KeyEvent.KEYCODE_SHIFT_LEFT, 0, HID_MOD_LEFT_SHIFT))
        add(ControllerKeyDef("Ctrl", KeyEvent.KEYCODE_CTRL_LEFT, 0, HID_MOD_LEFT_CTRL))
        add(ControllerKeyDef("Alt", KeyEvent.KEYCODE_ALT_LEFT, 0, HID_MOD_LEFT_ALT))
        add(ControllerKeyDef("Esc", KeyEvent.KEYCODE_ESCAPE, 0x29))
        add(ControllerKeyDef("Tab", KeyEvent.KEYCODE_TAB, 0x2B))
        add(ControllerKeyDef("Enter", KeyEvent.KEYCODE_ENTER, 0x28))
        add(ControllerKeyDef("Backspace", KeyEvent.KEYCODE_DEL, 0x2A))

        // Huruf A - Z
        for (i in 0 until 26) {
            val ch = ('A' + i).toString()
            add(ControllerKeyDef(ch, KeyEvent.KEYCODE_A + i, 0x04 + i))
        }

        // Angka 1 - 9, 0
        for (i in 1..9) {
            add(ControllerKeyDef(i.toString(), KeyEvent.KEYCODE_0 + i, 0x1E + (i - 1)))
        }
        add(ControllerKeyDef("0", KeyEvent.KEYCODE_0, 0x27))

        // Tombol fungsi F1 - F12
        for (i in 1..12) {
            add(ControllerKeyDef("F$i", KeyEvent.KEYCODE_F1 + (i - 1), 0x3A + (i - 1)))
        }
    }

    private val keyByCode: Map<Int, ControllerKeyDef> = allKeys.associateBy { it.androidKeyCode }

    fun findByKeyCode(keyCode: Int): ControllerKeyDef? = keyByCode[keyCode]

    fun indexOfKeyCode(keyCode: Int): Int {
        val idx = allKeys.indexOfFirst { it.androidKeyCode == keyCode }
        return if (idx >= 0) idx else 0
    }

    fun buildDefaultLabel(
        actionType: ControllerActionType,
        keyCode: Int,
        useCtrl: Boolean,
        useShift: Boolean,
        useAlt: Boolean
    ): String {
        return when (actionType) {
            ControllerActionType.MOUSE_LEFT -> "LMB"
            ControllerActionType.MOUSE_RIGHT -> "RMB"
            ControllerActionType.KEYBOARD -> {
                val parts = mutableListOf<String>()
                if (useCtrl && keyCode != KeyEvent.KEYCODE_CTRL_LEFT) parts.add("Ctrl")
                if (useShift && keyCode != KeyEvent.KEYCODE_SHIFT_LEFT) parts.add("Shift")
                if (useAlt && keyCode != KeyEvent.KEYCODE_ALT_LEFT) parts.add("Alt")
                if (keyCode != 0) {
                    val keyLabel = findByKeyCode(keyCode)?.label ?: KeyEvent.keyCodeToString(keyCode)
                    parts.add(if (keyLabel == "Space") "SPACE" else keyLabel)
                }
                if (parts.isEmpty()) "KEY" else parts.joinToString("+")
            }
        }
    }

    fun encodeListToJson(buttons: List<ControllerButtonConfig>): String {
        val arr = JSONArray()
        for (btn in buttons) {
            arr.put(btn.toJson())
        }
        return arr.toString()
    }

    fun decodeListFromJson(rawJson: String): List<ControllerButtonConfig> {
        val arr = JSONArray(rawJson)
        val result = ArrayList<ControllerButtonConfig>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val id = obj.optString("id").ifBlank { UUID.randomUUID().toString() }
            val actionType = ControllerActionType.fromName(obj.optString("actionType"))
            val keyCode = obj.optInt("keyCode", KeyEvent.KEYCODE_SPACE)
            val useCtrl = obj.optBoolean("useCtrl", false)
            val useShift = obj.optBoolean("useShift", false)
            val useAlt = obj.optBoolean("useAlt", false)
            val label = obj.optString("label").ifBlank {
                buildDefaultLabel(actionType, keyCode, useCtrl, useShift, useAlt)
            }
            val xRatio = obj.optDouble("xRatio", 0.5).toFloat().coerceIn(0f, 1f)
            val yRatio = obj.optDouble("yRatio", 0.5).toFloat().coerceIn(0f, 1f)
            val sizeDp = obj.optInt("sizeDp", ControllerButtonConfig.DEFAULT_SIZE_DP)
                .coerceIn(ControllerButtonConfig.MIN_SIZE_DP, ControllerButtonConfig.MAX_SIZE_DP)
            val alphaPercent = obj.optInt("alphaPercent", ControllerButtonConfig.DEFAULT_ALPHA_PERCENT)
                .coerceIn(ControllerButtonConfig.MIN_ALPHA_PERCENT, ControllerButtonConfig.MAX_ALPHA_PERCENT)

            result.add(
                ControllerButtonConfig(
                    id = id,
                    label = label,
                    xRatio = xRatio,
                    yRatio = yRatio,
                    sizeDp = sizeDp,
                    alphaPercent = alphaPercent,
                    actionType = actionType,
                    keyCode = keyCode,
                    useCtrl = useCtrl,
                    useShift = useShift,
                    useAlt = useAlt
                )
            )
        }
        return result
    }
}

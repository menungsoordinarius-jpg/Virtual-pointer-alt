package com.sanny.pointertest

import android.content.Context
import android.graphics.Rect
import android.view.KeyEvent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.roundToInt

object ControllerStateController {
    private val _isControllerOn = MutableStateFlow(false)
    val isControllerOn: StateFlow<Boolean> = _isControllerOn.asStateFlow()

    private val _isEditMode = MutableStateFlow(false)
    val isEditMode: StateFlow<Boolean> = _isEditMode.asStateFlow()

    private val _isUhidMouseActive = MutableStateFlow(false)
    val isUhidMouseActive: StateFlow<Boolean> = _isUhidMouseActive.asStateFlow()

    private val _isRawTouchMouseActive = MutableStateFlow(false)
    val isRawTouchMouseActive: StateFlow<Boolean> = _isRawTouchMouseActive.asStateFlow()

    private val _controllerButtonRects = MutableStateFlow<List<Rect>>(emptyList())
    val controllerButtonRects: StateFlow<List<Rect>> = _controllerButtonRects.asStateFlow()

    private val _inputModeLabel = MutableStateFlow("Mati")
    val inputModeLabel: StateFlow<String> = _inputModeLabel.asStateFlow()

    fun setControllerOn(on: Boolean) {
        _isControllerOn.value = on
        if (!on) {
            _isUhidMouseActive.value = false
            _isRawTouchMouseActive.value = false
            _controllerButtonRects.value = emptyList()
            if (!_isEditMode.value) {
                _inputModeLabel.value = "Mati"
            }
        }
    }

    fun setEditMode(editing: Boolean) {
        _isEditMode.value = editing
        if (editing) {
            _isUhidMouseActive.value = false
            _isRawTouchMouseActive.value = false
        } else if (!_isControllerOn.value) {
            _inputModeLabel.value = "Mati"
        }
    }

    fun setUhidMouseActive(active: Boolean) {
        _isUhidMouseActive.value = active
        if (!active) {
            _isRawTouchMouseActive.value = false
        }
    }

    fun setRawTouchMouseActive(active: Boolean) {
        _isRawTouchMouseActive.value = active
    }

    fun setControllerButtonRects(rects: List<Rect>) {
        _controllerButtonRects.value = rects.map { Rect(it) }
    }

    fun setInputModeLabel(label: String) {
        _inputModeLabel.value = label
    }
}

object ControllerConfigStore {
    private const val PREFS_NAME = "controller_layout_prefs"
    private const val KEY_LAYOUT_JSON = "buttons_layout_json"
    private const val KEY_CAMERA_SENSITIVITY = "camera_sensitivity"

    const val MIN_CAMERA_SENSITIVITY = 0.2f
    const val MAX_CAMERA_SENSITIVITY = 3.0f
    const val DEFAULT_CAMERA_SENSITIVITY = 1.0f

    private val _buttons = MutableStateFlow<List<ControllerButtonConfig>>(emptyList())
    val buttons: StateFlow<List<ControllerButtonConfig>> = _buttons.asStateFlow()

    private val _cameraSensitivity = MutableStateFlow(DEFAULT_CAMERA_SENSITIVITY)
    val cameraSensitivity: StateFlow<Float> = _cameraSensitivity.asStateFlow()

    @Volatile
    private var isInitialized = false

    @Synchronized
    fun ensureLoaded(context: Context): List<ControllerButtonConfig> {
        if (isInitialized) return _buttons.value
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val loaded = if (prefs.contains(KEY_LAYOUT_JSON)) {
            val raw = prefs.getString(KEY_LAYOUT_JSON, "[]") ?: "[]"
            try {
                ControllerKeyCatalog.decodeListFromJson(raw)
            } catch (t: Throwable) {
                Logger.log("Controller", "Gagal membaca tata letak tombol: ${t.message}")
                defaultStarterButtons()
            }
        } else {
            defaultStarterButtons().also { defaults ->
                saveInternal(context, defaults)
            }
        }
        val storedSensitivity = prefs.getFloat(KEY_CAMERA_SENSITIVITY, DEFAULT_CAMERA_SENSITIVITY)
        _cameraSensitivity.value = normalizeSensitivity(storedSensitivity)
        _buttons.value = loaded
        isInitialized = true
        return loaded
    }

    fun setCameraSensitivity(context: Context, sensitivity: Float) {
        val normalized = normalizeSensitivity(sensitivity)
        _cameraSensitivity.value = normalized
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putFloat(KEY_CAMERA_SENSITIVITY, normalized).apply()
    }

    private fun normalizeSensitivity(value: Float): Float {
        if (!value.isFinite()) return DEFAULT_CAMERA_SENSITIVITY
        val stepped = (value * 10f).roundToInt() / 10f
        return stepped.coerceIn(MIN_CAMERA_SENSITIVITY, MAX_CAMERA_SENSITIVITY)
    }

    @Synchronized
    fun addButton(context: Context, config: ControllerButtonConfig) {
        val current = ensureLoaded(context).toMutableList()
        current.add(config)
        commit(context, current)
    }

    @Synchronized
    fun updateButton(context: Context, config: ControllerButtonConfig) {
        val current = ensureLoaded(context).toMutableList()
        val idx = current.indexOfFirst { it.id == config.id }
        if (idx >= 0) {
            current[idx] = config
        } else {
            current.add(config)
        }
        commit(context, current)
    }

    @Synchronized
    fun removeButton(context: Context, buttonId: String) {
        val current = ensureLoaded(context).filterNot { it.id == buttonId }
        commit(context, current)
    }

    @Synchronized
    fun moveButton(context: Context, buttonId: String, xRatio: Float, yRatio: Float) {
        val current = ensureLoaded(context).toMutableList()
        val idx = current.indexOfFirst { it.id == buttonId }
        if (idx >= 0) {
            current[idx] = current[idx].copy(
                xRatio = xRatio.coerceIn(0f, 1f),
                yRatio = yRatio.coerceIn(0f, 1f)
            )
            commit(context, current)
        }
    }

    private fun commit(context: Context, updated: List<ControllerButtonConfig>) {
        _buttons.value = updated
        saveInternal(context, updated)
    }

    private fun saveInternal(context: Context, list: List<ControllerButtonConfig>) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putString(KEY_LAYOUT_JSON, ControllerKeyCatalog.encodeListToJson(list)).apply()
    }

    private fun defaultStarterButtons(): List<ControllerButtonConfig> {
        return listOf(
            ControllerButtonConfig(
                id = "default_space",
                label = "SPACE",
                xRatio = 0.88f,
                yRatio = 0.72f,
                sizeDp = 72,
                alphaPercent = 75,
                actionType = ControllerActionType.KEYBOARD,
                keyCode = KeyEvent.KEYCODE_SPACE
            ),
            ControllerButtonConfig(
                id = "default_shift",
                label = "Shift",
                xRatio = 0.12f,
                yRatio = 0.75f,
                sizeDp = 64,
                alphaPercent = 75,
                actionType = ControllerActionType.KEYBOARD,
                keyCode = KeyEvent.KEYCODE_SHIFT_LEFT
            ),
            ControllerButtonConfig(
                id = "default_e",
                label = "E",
                xRatio = 0.88f,
                yRatio = 0.45f,
                sizeDp = 60,
                alphaPercent = 75,
                actionType = ControllerActionType.KEYBOARD,
                keyCode = KeyEvent.KEYCODE_E
            ),
            ControllerButtonConfig(
                id = "default_esc",
                label = "Esc",
                xRatio = 0.08f,
                yRatio = 0.14f,
                sizeDp = 56,
                alphaPercent = 75,
                actionType = ControllerActionType.KEYBOARD,
                keyCode = KeyEvent.KEYCODE_ESCAPE
            )
        )
    }
}

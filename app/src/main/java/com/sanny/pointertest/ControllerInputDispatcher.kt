package com.sanny.pointertest

import android.content.Context
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Mengelola status input tombol overlay Controller (keyboard UHID / injectInputEvent)
 * serta meneruskan perintah mouse virtual ke UhidSessionManager.
 */
class ControllerInputDispatcher(private val appContext: Context) {

    private val ioDispatcher = UhidSessionManager.ioDispatcher
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val stateLock = Any()

    // Status tombol yang sedang ditekan berdasarkan button.id
    private val pressedKeyboardButtons = LinkedHashMap<String, ControllerButtonConfig>()
    private val pressedMouseButtons = LinkedHashMap<String, Int>()
    private val heldFallbackKeyDownTimes = LinkedHashMap<Int, Long>()

    @Volatile
    private var isControllerActive = false

    private var fallbackScreenWidth = 1080
    private var fallbackScreenHeight = 2400
    private var displayRotation = Surface.ROTATION_0

    init {
        UhidSessionManager.init(appContext)
        UhidSessionManager.onKeyboardReadyChanged = { ready, _ ->
            if (ready && isControllerActive) {
                scope.launch(ioDispatcher) {
                    syncPressedKeyboardStateLocked()
                }
            }
        }
    }

    fun updateScreenSize(width: Int, height: Int) {
        fallbackScreenWidth = width.coerceAtLeast(1)
        fallbackScreenHeight = height.coerceAtLeast(1)
        UhidSessionManager.updateDisplayGeometry(fallbackScreenWidth, fallbackScreenHeight, displayRotation)
    }

    fun updateDisplayGeometry(width: Int, height: Int, rotation: Int) {
        fallbackScreenWidth = width.coerceAtLeast(1)
        fallbackScreenHeight = height.coerceAtLeast(1)
        displayRotation = rotation
        UhidSessionManager.updateDisplayGeometry(fallbackScreenWidth, fallbackScreenHeight, displayRotation)
    }

    fun activateController() {
        ControllerConfigStore.ensureLoaded(appContext)
        ClickModeSettings.read(appContext)
        synchronized(stateLock) {
            if (isControllerActive) return
            isControllerActive = true
        }
        UhidSessionManager.setControllerRequested(true)
    }

    fun deactivateController() {
        synchronized(stateLock) {
            isControllerActive = false
        }
        releaseAllPressed()
        UhidSessionManager.setControllerRequested(false)
    }

    fun destroy() {
        deactivateController()
        UhidSessionManager.onKeyboardReadyChanged = null
        scope.cancel()
    }

    fun onButtonPressed(button: ControllerButtonConfig) {
        when (button.actionType) {
            ControllerActionType.MOUSE_LEFT -> {
                var shouldPressDown = false
                synchronized(stateLock) {
                    if (!isControllerActive) return
                    val alreadyHeld = pressedMouseButtons.values.contains(MotionEvent.BUTTON_PRIMARY)
                    pressedMouseButtons[button.id] = MotionEvent.BUTTON_PRIMARY
                    shouldPressDown = !alreadyHeld
                }
                if (shouldPressDown) {
                    dispatchMouseButtonDown(MotionEvent.BUTTON_PRIMARY)
                }
            }

            ControllerActionType.MOUSE_RIGHT -> {
                var shouldPressDown = false
                synchronized(stateLock) {
                    if (!isControllerActive) return
                    val alreadyHeld = pressedMouseButtons.values.contains(MotionEvent.BUTTON_SECONDARY)
                    pressedMouseButtons[button.id] = MotionEvent.BUTTON_SECONDARY
                    shouldPressDown = !alreadyHeld
                }
                if (shouldPressDown) {
                    dispatchMouseButtonDown(MotionEvent.BUTTON_SECONDARY)
                }
            }

            ControllerActionType.KEYBOARD -> {
                synchronized(stateLock) {
                    if (!isControllerActive) return
                    pressedKeyboardButtons[button.id] = button
                }
                scope.launch(ioDispatcher) {
                    syncPressedKeyboardStateLocked()
                }
            }
        }
    }

    fun onButtonReleased(buttonId: String) {
        var releaseMouseButton: Int? = null
        var hadKeyboard = false

        synchronized(stateLock) {
            val removedMouse = pressedMouseButtons.remove(buttonId)
            if (removedMouse != null && !pressedMouseButtons.values.contains(removedMouse)) {
                releaseMouseButton = removedMouse
            }
            if (pressedKeyboardButtons.remove(buttonId) != null) {
                hadKeyboard = true
            }
        }

        releaseMouseButton?.let { btn ->
            dispatchMouseButtonUp(btn)
        }
        if (hadKeyboard) {
            scope.launch(ioDispatcher) {
                syncPressedKeyboardStateLocked()
            }
        }
    }

    fun sendRelativeMouseMove(dx: Float, dy: Float) {
        UhidSessionManager.sendRelativeMouseMove(dx, dy)
    }

    fun setTouchMouseButton(button: Int, down: Boolean) {
        UhidSessionManager.setTouchMouseButton(button, down)
    }

    suspend fun sendTouchMouseButtonBlocking(button: Int, down: Boolean): Boolean {
        return UhidSessionManager.sendTouchMouseButtonBlocking(button, down)
    }

    fun sendMouseWheel(vScroll: Float) {
        UhidSessionManager.sendMouseWheel(vScroll)
    }

    fun releaseAllPressed() {
        val mouseButtonsToRelease: List<Int>
        synchronized(stateLock) {
            mouseButtonsToRelease = pressedMouseButtons.values.distinct()
            pressedMouseButtons.clear()
            pressedKeyboardButtons.clear()
        }

        for (btn in mouseButtonsToRelease) {
            dispatchMouseButtonUp(btn)
        }

        scope.launch(ioDispatcher) {
            releaseAllKeyboardInputsOnIo()
        }
    }

    private fun releaseAllKeyboardInputsOnIo() {
        val service = UhidSessionManager.currentServiceOrNull()
        if (UhidSessionManager.isKeyboardUhidActive() && service != null) {
            try {
                service.sendKeyReport(0, ByteArray(0))
            } catch (_: Throwable) {}
        }

        val keysToRelease: List<Int>
        synchronized(stateLock) {
            keysToRelease = heldFallbackKeyDownTimes.keys.toList()
        }
        if (keysToRelease.isNotEmpty()) {
            val nonModifiers = keysToRelease.filter { !isModifierKeyCode(it) }
            val modifiers = keysToRelease.filter { isModifierKeyCode(it) }
            for (k in nonModifiers + modifiers) {
                injectKeyAction(k, KeyEvent.ACTION_UP)
            }
            synchronized(stateLock) {
                heldFallbackKeyDownTimes.clear()
            }
        }
    }

    private fun syncPressedKeyboardStateLocked() {
        val snapshot: List<ControllerButtonConfig>
        synchronized(stateLock) {
            snapshot = pressedKeyboardButtons.values.toList()
        }

        var hidModifierMask = 0
        val hidUsages = LinkedHashSet<Byte>(6)
        val desiredModifiers = LinkedHashSet<Int>(3)
        val desiredNonModifiers = LinkedHashSet<Int>(6)

        for (btn in snapshot) {
            if (btn.useCtrl) {
                hidModifierMask = hidModifierMask or ControllerKeyCatalog.HID_MOD_LEFT_CTRL
                desiredModifiers.add(KeyEvent.KEYCODE_CTRL_LEFT)
            }
            if (btn.useShift) {
                hidModifierMask = hidModifierMask or ControllerKeyCatalog.HID_MOD_LEFT_SHIFT
                desiredModifiers.add(KeyEvent.KEYCODE_SHIFT_LEFT)
            }
            if (btn.useAlt) {
                hidModifierMask = hidModifierMask or ControllerKeyCatalog.HID_MOD_LEFT_ALT
                desiredModifiers.add(KeyEvent.KEYCODE_ALT_LEFT)
            }

            if (btn.keyCode != 0) {
                val def = ControllerKeyCatalog.findByKeyCode(btn.keyCode)
                if (def != null) {
                    if (def.hidModifierBit != 0) {
                        hidModifierMask = hidModifierMask or def.hidModifierBit
                        desiredModifiers.add(btn.keyCode)
                    } else if (def.hidUsageId != 0 && hidUsages.size < 6) {
                        hidUsages.add(def.hidUsageId.toByte())
                        desiredNonModifiers.add(btn.keyCode)
                    }
                } else {
                    desiredNonModifiers.add(btn.keyCode)
                }
            }
        }

        val service = UhidSessionManager.currentServiceOrNull()
        if (UhidSessionManager.isKeyboardUhidActive() && service != null) {
            val sent = try {
                service.sendKeyReport(hidModifierMask, hidUsages.toByteArray())
            } catch (t: Throwable) {
                Logger.log(
                    "Controller",
                    "UHID sendKeyReport gagal (${t.message}); beralih ke cadangan injectInputEvent."
                )
                false
            }
            if (sent) {
                return
            }

            val err = try {
                service.lastError
            } catch (_: Throwable) {
                ""
            }
            if (err.isNotBlank()) {
                Logger.log("Controller", "UHID error ($err); beralih ke cadangan injectInputEvent.")
            }
            UhidSessionManager.markKeyboardUhidFailed()
            if (isControllerActive) {
                ControllerStateController.setInputModeLabel("Aktif (Inject Cadangan)")
            }
        }

        val desiredAll = LinkedHashSet<Int>(desiredModifiers.size + desiredNonModifiers.size).apply {
            addAll(desiredModifiers)
            addAll(desiredNonModifiers)
        }

        val currentlyHeld: Set<Int>
        synchronized(stateLock) {
            currentlyHeld = heldFallbackKeyDownTimes.keys.toSet()
        }

        val toRelease = currentlyHeld.filter { it !in desiredAll }
        val toPress = desiredAll.filter { it !in currentlyHeld }

        val releasePrimaryFirst = toRelease.filter { !isModifierKeyCode(it) } +
            toRelease.filter { isModifierKeyCode(it) }
        for (keyCode in releasePrimaryFirst) {
            injectKeyAction(keyCode, KeyEvent.ACTION_UP)
        }

        val pressModifierFirst = toPress.filter { isModifierKeyCode(it) } +
            toPress.filter { !isModifierKeyCode(it) }
        for (keyCode in pressModifierFirst) {
            injectKeyAction(keyCode, KeyEvent.ACTION_DOWN)
        }
    }

    private fun injectKeyAction(keyCode: Int, action: Int) {
        val now = SystemClock.uptimeMillis()
        val downTime: Long
        val metaState: Int

        synchronized(stateLock) {
            if (action == KeyEvent.ACTION_DOWN) {
                downTime = now
                heldFallbackKeyDownTimes[keyCode] = downTime
            } else {
                downTime = heldFallbackKeyDownTimes.remove(keyCode) ?: now
            }
            metaState = buildMetaStateLocked()
        }

        val keyEvent = KeyEvent(
            downTime,
            now,
            action,
            keyCode,
            0,
            metaState,
            KeyCharacterMap.VIRTUAL_KEYBOARD,
            0,
            0,
            InputDevice.SOURCE_KEYBOARD
        )
        EventInjector.injectEvent(
            event = keyEvent,
            mode = EventInjector.INJECT_INPUT_EVENT_MODE_ASYNC,
            logResult = false
        )
    }

    private fun buildMetaStateLocked(): Int {
        var meta = 0
        if (heldFallbackKeyDownTimes.containsKey(KeyEvent.KEYCODE_SHIFT_LEFT)) {
            meta = meta or KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON
        }
        if (heldFallbackKeyDownTimes.containsKey(KeyEvent.KEYCODE_CTRL_LEFT)) {
            meta = meta or KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON
        }
        if (heldFallbackKeyDownTimes.containsKey(KeyEvent.KEYCODE_ALT_LEFT)) {
            meta = meta or KeyEvent.META_ALT_ON or KeyEvent.META_ALT_LEFT_ON
        }
        return meta
    }

    private fun isModifierKeyCode(keyCode: Int): Boolean {
        return keyCode == KeyEvent.KEYCODE_CTRL_LEFT ||
            keyCode == KeyEvent.KEYCODE_SHIFT_LEFT ||
            keyCode == KeyEvent.KEYCODE_ALT_LEFT
    }

    private fun dispatchMouseButtonDown(button: Int) {
        if (UhidSessionManager.isMouseActive()) {
            UhidSessionManager.setControllerMouseButton(button, true)
            return
        }
        if (PointerService.controllerMouseButtonDown(button)) {
            return
        }
        scope.launch(ioDispatcher) {
            val x = fallbackScreenWidth / 2f
            val y = fallbackScreenHeight / 2f
            val now = SystemClock.uptimeMillis()
            val evDown = EventInjector.createMouseButtonEvent(
                action = MotionEvent.ACTION_DOWN,
                x = x,
                y = y,
                buttonState = button,
                actionButton = 0,
                downTime = now,
                eventTime = now
            )
            EventInjector.injectEvent(evDown, logResult = false)
            evDown.recycle()

            val evPress = EventInjector.createMouseButtonEvent(
                action = MotionEvent.ACTION_BUTTON_PRESS,
                x = x,
                y = y,
                buttonState = button,
                actionButton = button,
                downTime = now,
                eventTime = now + 10
            )
            EventInjector.injectEvent(evPress, logResult = false)
            evPress.recycle()
        }
    }

    private fun dispatchMouseButtonUp(button: Int) {
        if (UhidSessionManager.isMouseActive()) {
            UhidSessionManager.setControllerMouseButton(button, false)
            return
        }
        if (PointerService.controllerMouseButtonUp(button)) {
            return
        }
        scope.launch(ioDispatcher) {
            val x = fallbackScreenWidth / 2f
            val y = fallbackScreenHeight / 2f
            val now = SystemClock.uptimeMillis()
            val evRelease = EventInjector.createMouseButtonEvent(
                action = MotionEvent.ACTION_BUTTON_RELEASE,
                x = x,
                y = y,
                buttonState = 0,
                actionButton = button,
                downTime = now,
                eventTime = now
            )
            EventInjector.injectEvent(evRelease, logResult = false)
            evRelease.recycle()

            val evUp = EventInjector.createMouseButtonEvent(
                action = MotionEvent.ACTION_UP,
                x = x,
                y = y,
                buttonState = 0,
                actionButton = 0,
                downTime = now,
                eventTime = now + 1
            )
            EventInjector.injectEvent(evUp, logResult = false)
            evUp.recycle()
        }
    }
}

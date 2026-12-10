package com.sanny.pointertest

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Intent
import android.graphics.Rect
import android.os.Build
import android.util.DisplayMetrics
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * AccessibilityService untuk mendeteksi batas jendela keyboard IME (TYPE_INPUT_METHOD)
 * dan menyuntikkan gestur melalui dispatchGesture bila diperlukan.
 */
class KeyboardAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: KeyboardAccessibilityService? = null
            private set

        private val _isConnected = MutableStateFlow(false)
        val isConnected: StateFlow<Boolean> = _isConnected.asStateFlow()
    }

    private val tempRect = Rect()

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        _isConnected.value = true
        try {
            val info = serviceInfo ?: AccessibilityServiceInfo()
            info.eventTypes = AccessibilityEvent.TYPE_WINDOWS_CHANGED or
                    AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
            info.feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC
            info.flags = info.flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
            info.notificationTimeout = 100
            serviceInfo = info

            KeyboardDetector.setConnected(true)
            BackendSelector.evaluate()
            checkKeyboardWindows()
        } catch (t: Throwable) {
            Logger.log("KeyboardDetector", "Gagal inisialisasi onServiceConnected: ${t.message}")
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOWS_CHANGED,
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                checkKeyboardWindows()
            }
        }
    }

    override fun onInterrupt() {
        Logger.log("KeyboardDetector", "AccessibilityService onInterrupt dipanggil")
    }

    override fun onUnbind(intent: Intent?): Boolean {
        _isConnected.value = false
        instance = null
        KeyboardDetector.setConnected(false)
        KeyboardDetector.updateKeyboardHeight(0)
        BackendSelector.evaluate()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        super.onDestroy()
        _isConnected.value = false
        instance = null
        KeyboardDetector.setConnected(false)
        KeyboardDetector.updateKeyboardHeight(0)
        BackendSelector.evaluate()
    }

    private fun getRealScreenDimensions(): Pair<Int, Int> {
        return try {
            val wm = getSystemService(WindowManager::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val bounds = wm.maximumWindowMetrics.bounds
                bounds.width() to bounds.height()
            } else {
                val metrics = DisplayMetrics()
                @Suppress("DEPRECATION")
                wm.defaultDisplay.getRealMetrics(metrics)
                metrics.widthPixels to metrics.heightPixels
            }
        } catch (_: Throwable) {
            val dm = resources.displayMetrics
            dm.widthPixels to dm.heightPixels
        }
    }

    private fun checkKeyboardWindows() {
        try {
            val windowList = windows
            var detectedImeHeight = 0
            var imeVisible = false
            var imeFocused = false
            val imeBounds = Rect()
            if (windowList != null) {
                for (window in windowList) {
                    if (window.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD) {
                        window.getBoundsInScreen(tempRect)
                        val height = tempRect.height()
                        if (height > 0) {
                            detectedImeHeight = height
                        }
                        imeVisible = height > 0 && tempRect.width() > 0
                        imeFocused = window.isFocused
                        imeBounds.set(tempRect)
                    }
                }
            }
            val (screenW, screenH) = getRealScreenDimensions()
            KeyboardDetector.updateKeyboardState(
                heightPx = detectedImeHeight,
                visible = imeVisible,
                bounds = imeBounds,
                screenWidth = screenW,
                screenHeight = screenH,
                isFocused = imeFocused
            )
        } catch (t: Throwable) {
            Logger.log("KeyboardDetector", "Error memeriksa jendela IME: ${t.message}")
        }
    }
}

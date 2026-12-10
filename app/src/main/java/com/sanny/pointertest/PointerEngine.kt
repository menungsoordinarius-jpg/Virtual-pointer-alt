package com.sanny.pointertest

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Logika penanganan koordinat pointer, pergerakan relatif, akselerasi,
 * pembatasan layar, gestur mode biasa (Tap, HOLD, Tahan lalu Geser),
 * serta gestur mode mouse (Hover, Klik Kiri/Kanan, Drag Kiri/Kanan, Scroll 2 Jari).
 */
class PointerEngine {

    var pointerX: Float = 0f
        private set
    var pointerY: Float = 0f
        private set

    var screenWidth: Int = 1080
        private set
    var screenHeight: Int = 2400
        private set

    var isHolding: Boolean = false
        private set

    var mode: PointerMode = PointerMode.NORMAL
        private set

    var isHardwareMouseActive: Boolean = false
        private set

    val isGestureActive: Boolean
        get() = isFingerDown || isHolding || isTwoFingerPending || isTwoFingerDragging || isTwoFingerScrolling

    // Callbacks umum & mode NORMAL (tidak diubah)
    var onPositionChanged: ((Float, Float) -> Unit)? = null
    var onTapTriggered: ((Float, Float) -> Unit)? = null
    var onHoldStarted: ((Float, Float) -> Unit)? = null
    var onHoldMoved: ((Float, Float) -> Unit)? = null
    var onHoldEnded: ((x: Float, y: Float, totalDx: Float, totalDy: Float, isCancel: Boolean) -> Unit)? = null

    // Callbacks mode MOUSE
    var onMouseHoverMoved: ((x: Float, y: Float, reason: String) -> Unit)? = null
    var onMouseRealtimeHoverTick: ((x: Float, y: Float) -> Unit)? = null
    var onMouseRealtimeHoverEnd: ((x: Float, y: Float) -> Unit)? = null
    var onMouseGestureEndedForSummary: ((isCancel: Boolean) -> Unit)? = null
    var onRealtimeHoverHandlerDelay: ((delayMs: Long) -> Unit)? = null
    var onMouseLeftClick: ((Float, Float) -> Unit)? = null
    var onMouseRightClick: ((Float, Float) -> Unit)? = null
    var onMouseDragStarted: ((x: Float, y: Float, button: Int) -> Unit)? = null
    var onMouseDragMoved: ((x: Float, y: Float, button: Int) -> Unit)? = null
    var onMouseDragEnded: ((x: Float, y: Float, totalDx: Float, totalDy: Float, button: Int, isCancel: Boolean) -> Unit)? = null
    var onMouseScroll: ((x: Float, y: Float, vScroll: Float) -> Unit)? = null
    var onMouseRelativeMoved: ((dx: Float, dy: Float) -> Unit)? = null
    var onMouseNotTouchableRequired: ((reason: String) -> Unit)? = null
    var onTouchGestureFinished: (() -> Unit)? = null

    private val mainHandler: Handler? = try {
        Looper.getMainLooper()?.let { Handler(it) }
    } catch (_: Throwable) {
        null
    }

    // Tracking sentuhan untuk pergerakan relatif & akselerasi
    private var prevTouchX: Float = 0f
    private var prevTouchY: Float = 0f
    private var prevTouchTime: Long = 0L

    // Tracking gestur Tap dan HOLD
    private var isFingerDown: Boolean = false
    private var downTouchX: Float = 0f
    private var downTouchY: Float = 0f
    private var downTouchTime: Long = 0L
    private var totalMovementDuringTouch: Float = 0f

    // Posisi pointer saat HOLD/Drag dimulai untuk menghitung total gerak (dx, dy)
    private var holdStartPointerX: Float = 0f
    private var holdStartPointerY: Float = 0f

    // State khusus mode MOUSE
    private var activeFingerPointerId: Int = MotionEvent.INVALID_POINTER_ID
    private var isSecondTap: Boolean = false
    private var hasCrossedSlopInMouseTouch: Boolean = false
    private var activeMouseButton: Int = 0
    private var pendingSingleTapRunnable: Runnable? = null

    // State opsi Hover real-time mode MOUSE
    private var hoverRealtimeForGesture: Boolean = false
    private var realtimeHoverFlagSet: Boolean = false
    private var realtimeHoverLoopRunning: Boolean = false
    private var lastRealtimeHoverSentX: Float = Float.NaN
    private var lastRealtimeHoverSentY: Float = Float.NaN
    private var realtimeHoverStartScheduledAtMs: Long = 0L
    private var realtimeHoverTickScheduledAtMs: Long = 0L

    // State opsi mode klik (SEIMBANG / CEPAT) dan dua jari mode MOUSE
    private var clickModeForGesture: ClickMode = ClickMode.SEIMBANG
    private var isTwoFingerPending: Boolean = false
    private var isTwoFingerDragging: Boolean = false
    private var twoFingerOneLifted: Boolean = false
    private var twoFingerEligibleForTap: Boolean = false
    private var finger1DownX: Float = 0f
    private var finger1DownY: Float = 0f
    private var finger1DownTime: Long = 0L
    private var finger1MaxDisp: Float = 0f
    private var finger2DownX: Float = 0f
    private var finger2DownY: Float = 0f
    private var finger2DownTime: Long = 0L
    private var finger2MaxDisp: Float = 0f
    private var twoFingerHoldRef1X: Float = 0f
    private var twoFingerHoldRef1Y: Float = 0f
    private var lastPendingMidX: Float = 0f
    private var lastPendingMidY: Float = 0f
    private var lastPendingAvgY: Float = 0f
    private var lastPendingTime: Long = 0L
    private var prevTwoFingerMidX: Float = 0f
    private var prevTwoFingerMidY: Float = 0f
    private var prevTwoFingerTime: Long = 0L

    // State scroll 2 jari mode MOUSE
    private var isTwoFingerScrolling: Boolean = false
    private var ignoreUntilAllUp: Boolean = false
    private var scrollPointerId1: Int = MotionEvent.INVALID_POINTER_ID
    private var scrollPointerId2: Int = MotionEvent.INVALID_POINTER_ID
    private var prevScrollAvgY: Float = 0f
    private var prevScrollTime: Long = 0L

    private val twoFingerHoldRunnable = Runnable {
        if (mode == PointerMode.MOUSE &&
            isTwoFingerPending &&
            !twoFingerOneLifted &&
            !isHolding &&
            !isTwoFingerDragging &&
            !isTwoFingerScrolling &&
            !ignoreUntilAllUp
        ) {
            isTwoFingerPending = false
            twoFingerEligibleForTap = false
            isTwoFingerDragging = true
            isHolding = true
            activeMouseButton = MotionEvent.BUTTON_SECONDARY
            holdStartPointerX = pointerX
            holdStartPointerY = pointerY
            prevTwoFingerMidX = lastPendingMidX
            prevTwoFingerMidY = lastPendingMidY
            prevTwoFingerTime = lastPendingTime
            Logger.log("Klik", "drag kanan dua jari mulai")
            if (!isHardwareMouseActive) {
                onMouseNotTouchableRequired?.invoke("HOLD")
            }
            onMouseDragStarted?.invoke(pointerX, pointerY, MotionEvent.BUTTON_SECONDARY)
        }
    }

    private val hoverIdleRunnable = Runnable {
        if (mode == PointerMode.MOUSE &&
            isFingerDown &&
            !isHolding &&
            !isTwoFingerPending &&
            !isTwoFingerDragging &&
            !isTwoFingerScrolling &&
            !ignoreUntilAllUp &&
            hasCrossedSlopInMouseTouch
        ) {
            onMouseHoverMoved?.invoke(pointerX, pointerY, "jariBerhenti")
        }
    }

    private val realtimeHoverTickRunnable: Runnable = object : Runnable {
        override fun run() {
            val scheduledAt = realtimeHoverTickScheduledAtMs
            realtimeHoverTickScheduledAtMs = 0L
            if (scheduledAt > 0L) {
                onRealtimeHoverHandlerDelay?.invoke((SystemClock.uptimeMillis() - scheduledAt).coerceAtLeast(0L))
            }
            if (mode != PointerMode.MOUSE ||
                !hoverRealtimeForGesture ||
                !realtimeHoverFlagSet ||
                !realtimeHoverLoopRunning ||
                !isFingerDown ||
                isHolding ||
                isTwoFingerScrolling ||
                ignoreUntilAllUp
            ) {
                realtimeHoverLoopRunning = false
                return
            }
            if (pointerX != lastRealtimeHoverSentX || pointerY != lastRealtimeHoverSentY) {
                lastRealtimeHoverSentX = pointerX
                lastRealtimeHoverSentY = pointerY
                onMouseRealtimeHoverTick?.invoke(pointerX, pointerY)
            }
            realtimeHoverTickScheduledAtMs = SystemClock.uptimeMillis() + PointerConfig.hoverIntervalMs
            mainHandler?.postDelayed(this, PointerConfig.hoverIntervalMs)
        }
    }

    private val realtimeHoverStartRunnable = Runnable {
        val scheduledAt = realtimeHoverStartScheduledAtMs
        realtimeHoverStartScheduledAtMs = 0L
        if (scheduledAt > 0L) {
            onRealtimeHoverHandlerDelay?.invoke((SystemClock.uptimeMillis() - scheduledAt).coerceAtLeast(0L))
        }
        if (mode == PointerMode.MOUSE &&
            hoverRealtimeForGesture &&
            realtimeHoverFlagSet &&
            isFingerDown &&
            !isHolding &&
            !isTwoFingerScrolling &&
            !ignoreUntilAllUp
        ) {
            realtimeHoverLoopRunning = true
            if (pointerX != lastRealtimeHoverSentX || pointerY != lastRealtimeHoverSentY) {
                lastRealtimeHoverSentX = pointerX
                lastRealtimeHoverSentY = pointerY
                onMouseRealtimeHoverTick?.invoke(pointerX, pointerY)
            }
            realtimeHoverTickScheduledAtMs = SystemClock.uptimeMillis() + PointerConfig.hoverIntervalMs
            mainHandler?.postDelayed(realtimeHoverTickRunnable, PointerConfig.hoverIntervalMs)
        }
    }

    private val holdRunnable = Runnable {
        if (mode == PointerMode.MOUSE) {
            if (isFingerDown && !isHolding && !isTwoFingerPending && !isTwoFingerDragging && !isTwoFingerScrolling) {
                cancelPendingHoverIdle()
                stopRealtimeHoverLoop()
                realtimeHoverFlagSet = false
                hasCrossedSlopInMouseTouch = false
                isHolding = true
                val btn = if (isSecondTap) MotionEvent.BUTTON_SECONDARY else MotionEvent.BUTTON_PRIMARY
                activeMouseButton = btn
                isSecondTap = false
                holdStartPointerX = pointerX
                holdStartPointerY = pointerY
                if (!isHardwareMouseActive) {
                    onMouseNotTouchableRequired?.invoke("HOLD")
                }
                onMouseDragStarted?.invoke(pointerX, pointerY, btn)
            }
        } else {
            if (isFingerDown && !isHolding) {
                isHolding = true
                holdStartPointerX = pointerX
                holdStartPointerY = pointerY
                onHoldStarted?.invoke(pointerX, pointerY)
            }
        }
    }

    fun initializePosition(width: Int, height: Int) {
        screenWidth = width.coerceAtLeast(1)
        screenHeight = height.coerceAtLeast(1)
        pointerX = screenWidth / 2f
        pointerY = screenHeight / 2f
        onPositionChanged?.invoke(pointerX, pointerY)
    }

    fun onScreenSizeChanged(width: Int, height: Int) {
        screenWidth = width.coerceAtLeast(1)
        screenHeight = height.coerceAtLeast(1)
        pointerX = pointerX.coerceIn(0f, (screenWidth - 1).toFloat())
        pointerY = pointerY.coerceIn(0f, (screenHeight - 1).toFloat())
        onPositionChanged?.invoke(pointerX, pointerY)
    }

    fun setMode(newMode: PointerMode) {
        if (mode == newMode) return
        forceReleaseActiveGesture(isCancel = true)
        mode = newMode
    }

    fun setHardwareMouseActive(active: Boolean) {
        isHardwareMouseActive = active
    }

    fun setHoverRealtimeForGesture(enabled: Boolean) {
        hoverRealtimeForGesture = enabled
    }

    fun setClickModeForGesture(clickMode: ClickMode) {
        clickModeForGesture = clickMode
    }

    fun willDeferFlagRestoreOnUp(): Boolean {
        if (isHardwareMouseActive) return false
        return mode == PointerMode.MOUSE &&
            hoverRealtimeForGesture &&
            realtimeHoverFlagSet &&
            !isHolding &&
            !isTwoFingerPending &&
            !isTwoFingerDragging &&
            !isTwoFingerScrolling &&
            !ignoreUntilAllUp &&
            isFingerDown
    }

    fun forceReleaseActiveGesture(isCancel: Boolean = true) {
        cancelPendingHold()
        cancelPendingTwoFingerHold()
        cancelPendingSingleTap()
        cancelPendingHoverIdle()
        stopRealtimeHoverLoop()

        val wasHolding = isHolding
        val wasTwoFingerDragging = isTwoFingerDragging
        val prevMode = mode
        val prevButton = activeMouseButton

        resetTouchState()

        if (wasHolding) {
            val totalDx = pointerX - holdStartPointerX
            val totalDy = pointerY - holdStartPointerY
            if (prevMode == PointerMode.MOUSE && prevButton != 0) {
                if (wasTwoFingerDragging) {
                    Logger.log("Klik", "drag kanan dua jari selesai")
                }
                onMouseDragEnded?.invoke(pointerX, pointerY, totalDx, totalDy, prevButton, isCancel)
            } else if (prevMode == PointerMode.NORMAL) {
                onHoldEnded?.invoke(pointerX, pointerY, totalDx, totalDy, isCancel)
            }
        }
    }

    fun cancelAll() {
        cancelPendingHold()
        cancelPendingTwoFingerHold()
        cancelPendingSingleTap()
        cancelPendingHoverIdle()
        stopRealtimeHoverLoop()
        resetTouchState()
    }

    private fun resetTouchState() {
        isFingerDown = false
        isHolding = false
        isSecondTap = false
        hasCrossedSlopInMouseTouch = false
        realtimeHoverFlagSet = false
        realtimeHoverLoopRunning = false
        lastRealtimeHoverSentX = Float.NaN
        lastRealtimeHoverSentY = Float.NaN
        activeMouseButton = 0
        isTwoFingerPending = false
        isTwoFingerDragging = false
        twoFingerOneLifted = false
        twoFingerEligibleForTap = false
        finger1MaxDisp = 0f
        finger2MaxDisp = 0f
        isTwoFingerScrolling = false
        ignoreUntilAllUp = false
        activeFingerPointerId = MotionEvent.INVALID_POINTER_ID
        scrollPointerId1 = MotionEvent.INVALID_POINTER_ID
        scrollPointerId2 = MotionEvent.INVALID_POINTER_ID
        totalMovementDuringTouch = 0f
    }

    private fun cancelPendingHold() {
        mainHandler?.removeCallbacks(holdRunnable)
    }

    private fun cancelPendingTwoFingerHold() {
        mainHandler?.removeCallbacks(twoFingerHoldRunnable)
    }

    private fun cancelPendingSingleTap() {
        pendingSingleTapRunnable?.let { runnable ->
            mainHandler?.removeCallbacks(runnable)
        }
        pendingSingleTapRunnable = null
    }

    private fun cancelPendingHoverIdle() {
        mainHandler?.removeCallbacks(hoverIdleRunnable)
    }

    private fun stopRealtimeHoverLoop() {
        realtimeHoverLoopRunning = false
        realtimeHoverStartScheduledAtMs = 0L
        realtimeHoverTickScheduledAtMs = 0L
        mainHandler?.removeCallbacks(realtimeHoverStartRunnable)
        mainHandler?.removeCallbacks(realtimeHoverTickRunnable)
    }

    private fun scheduleHoverIdle() {
        val handler = mainHandler ?: return
        handler.removeCallbacks(hoverIdleRunnable)
        handler.postDelayed(hoverIdleRunnable, PointerConfig.hoverIdleMs)
    }

    /**
     * Memproses MotionEvent dari zona sentuh layar sesuai mode aktif.
     * Mengembalikan true untuk menangkap seluruh sentuhan.
     */
    fun onTouchEvent(event: MotionEvent): Boolean {
        return if (mode == PointerMode.MOUSE) {
            onTouchEventMouse(event)
        } else {
            onTouchEventNormal(event)
        }
    }

    private fun onTouchEventNormal(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                cancelPendingHold()
                isFingerDown = true
                isHolding = false

                prevTouchX = event.rawX
                prevTouchY = event.rawY
                prevTouchTime = event.eventTime

                downTouchX = event.rawX
                downTouchY = event.rawY
                downTouchTime = event.eventTime
                totalMovementDuringTouch = 0f

                mainHandler?.postDelayed(holdRunnable, PointerConfig.holdThresholdMs)
            }

            MotionEvent.ACTION_MOVE -> {
                val curX = event.rawX
                val curY = event.rawY
                val curTime = event.eventTime

                val dx = curX - prevTouchX
                val dy = curY - prevTouchY
                val dt = (curTime - prevTouchTime).coerceAtLeast(1L)

                val distance = hypot(dx.toDouble(), dy.toDouble()).toFloat()
                totalMovementDuringTouch += distance

                val netDistance = hypot(
                    (curX - downTouchX).toDouble(),
                    (curY - downTouchY).toDouble()
                ).toFloat()

                // Jika jari bergerak melebihi batas slop sebelum 300 ms, batalkan pemicu HOLD
                if (!isHolding &&
                    (netDistance >= PointerConfig.tapSlopPx || totalMovementDuringTouch >= PointerConfig.tapSlopPx)
                ) {
                    cancelPendingHold()
                }

                // Hitung kecepatan jari (px/ms)
                val speedPxPerMs = distance / dt.toFloat()

                // Hitung faktor pengali akselerasi berdasarkan objek Config
                val gain = PointerConfig.calculateGain(speedPxPerMs)

                val oldX = pointerX
                val oldY = pointerY

                // Pergerakan RELATIF dengan akselerasi, dibatasi di dalam batas layar
                pointerX = (pointerX + dx * gain).coerceIn(0f, (screenWidth - 1).toFloat())
                pointerY = (pointerY + dy * gain).coerceIn(0f, (screenHeight - 1).toFloat())

                prevTouchX = curX
                prevTouchY = curY
                prevTouchTime = curTime

                if (pointerX != oldX || pointerY != oldY) {
                    onPositionChanged?.invoke(pointerX, pointerY)
                    if (isHolding) {
                        onHoldMoved?.invoke(pointerX, pointerY)
                    }
                }
            }

            MotionEvent.ACTION_UP -> {
                cancelPendingHold()
                val wasFingerDown = isFingerDown
                isFingerDown = false

                if (isHolding) {
                    isHolding = false
                    val totalDx = pointerX - holdStartPointerX
                    val totalDy = pointerY - holdStartPointerY
                    onHoldEnded?.invoke(pointerX, pointerY, totalDx, totalDy, false)
                } else if (wasFingerDown) {
                    val curTime = event.eventTime
                    val duration = curTime - downTouchTime
                    val netDistance = hypot(
                        (event.rawX - downTouchX).toDouble(),
                        (event.rawY - downTouchY).toDouble()
                    ).toFloat()

                    // Gestur Tap: sentuhan singkat (< 200 ms, gerak < 10 px)
                    if (duration < PointerConfig.tapMaxDurationMs &&
                        netDistance < PointerConfig.tapSlopPx &&
                        totalMovementDuringTouch < PointerConfig.tapSlopPx
                    ) {
                        onTapTriggered?.invoke(pointerX, pointerY)
                    }
                }
            }

            MotionEvent.ACTION_CANCEL -> {
                cancelPendingHold()
                isFingerDown = false

                if (isHolding) {
                    isHolding = false
                    val totalDx = pointerX - holdStartPointerX
                    val totalDy = pointerY - holdStartPointerY
                    onHoldEnded?.invoke(pointerX, pointerY, totalDx, totalDy, true)
                } else {
                    totalMovementDuringTouch = 0f
                }
            }
        }
        return true
    }

    private fun dispatchTwoFingerScrollMove(avgY: Float, curTime: Long) {
        val dy = avgY - prevScrollAvgY
        val dt = (curTime - prevScrollTime).coerceAtLeast(1L)

        prevScrollAvgY = avgY
        prevScrollTime = curTime

        if (abs(dy) > 0.01f) {
            val speedPxPerMs = abs(dy) / dt.toFloat()
            val gain = PointerConfig.calculateScrollGain(speedPxPerMs)
            val rawVScroll = (dy * gain) / PointerConfig.scrollPxPerNotch
            val vScroll = if (PointerConfig.naturalScroll) rawVScroll else -rawVScroll
            onMouseScroll?.invoke(pointerX, pointerY, vScroll)
        }
    }

    private fun onTouchEventMouse(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                cancelPendingHold()
                cancelPendingTwoFingerHold()
                cancelPendingHoverIdle()
                stopRealtimeHoverLoop()
                val hasPendingTap =
                    (clickModeForGesture == ClickMode.SEIMBANG) && (pendingSingleTapRunnable != null)
                cancelPendingSingleTap()

                isSecondTap = hasPendingTap
                hasCrossedSlopInMouseTouch = false
                realtimeHoverFlagSet = false
                lastRealtimeHoverSentX = Float.NaN
                lastRealtimeHoverSentY = Float.NaN
                isFingerDown = true
                isHolding = false
                activeMouseButton = 0
                isTwoFingerPending = false
                isTwoFingerDragging = false
                twoFingerOneLifted = false
                twoFingerEligibleForTap = false
                isTwoFingerScrolling = false
                ignoreUntilAllUp = false
                activeFingerPointerId = event.getPointerId(0)
                scrollPointerId1 = MotionEvent.INVALID_POINTER_ID
                scrollPointerId2 = MotionEvent.INVALID_POINTER_ID

                val x0 = event.getX(0)
                val y0 = event.getY(0)

                prevTouchX = x0
                prevTouchY = y0
                prevTouchTime = event.eventTime

                downTouchX = x0
                downTouchY = y0
                downTouchTime = event.eventTime
                totalMovementDuringTouch = 0f

                finger1DownX = x0
                finger1DownY = y0
                finger1DownTime = event.eventTime
                finger1MaxDisp = 0f
                finger2MaxDisp = 0f

                mainHandler?.postDelayed(holdRunnable, PointerConfig.holdThresholdMs)
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                // Saat dua jari menyentuh, batalkan ketukan/hover yang menunggu
                cancelPendingSingleTap()
                cancelPendingHoverIdle()
                stopRealtimeHoverLoop()

                if (!isHolding &&
                    !isTwoFingerPending &&
                    !isTwoFingerDragging &&
                    !isTwoFingerScrolling &&
                    !ignoreUntilAllUp &&
                    isFingerDown &&
                    event.pointerCount >= 2
                ) {
                    cancelPendingHold()
                    hasCrossedSlopInMouseTouch = false
                    realtimeHoverFlagSet = false
                    lastRealtimeHoverSentX = Float.NaN
                    lastRealtimeHoverSentY = Float.NaN
                    isFingerDown = false
                    isSecondTap = false
                    ignoreUntilAllUp = false

                    val idx1 = event.findPointerIndex(activeFingerPointerId).let { if (it >= 0) it else 0 }
                    val idx2 = event.actionIndex

                    scrollPointerId1 = event.getPointerId(idx1)
                    scrollPointerId2 = event.getPointerId(idx2)

                    val x1 = event.getX(idx1)
                    val y1 = event.getY(idx1)
                    val x2 = event.getX(idx2)
                    val y2 = event.getY(idx2)

                    val disp1 = hypot((x1 - finger1DownX).toDouble(), (y1 - finger1DownY).toDouble()).toFloat()
                    if (disp1 > finger1MaxDisp) {
                        finger1MaxDisp = disp1
                    }

                    finger2DownX = x2
                    finger2DownY = y2
                    finger2DownTime = event.eventTime
                    finger2MaxDisp = 0f

                    twoFingerHoldRef1X = x1
                    twoFingerHoldRef1Y = y1

                    val touchGapMs = (finger2DownTime - finger1DownTime).coerceAtLeast(0L)
                    twoFingerEligibleForTap =
                        (touchGapMs <= PointerConfig.twoFingerTapWindowMs) &&
                            (finger1MaxDisp < PointerConfig.twoFingerSlopPx)

                    isTwoFingerPending = true
                    twoFingerOneLifted = false
                    lastPendingMidX = (x1 + x2) / 2f
                    lastPendingMidY = (y1 + y2) / 2f
                    lastPendingAvgY = lastPendingMidY
                    lastPendingTime = event.eventTime

                    mainHandler?.postDelayed(twoFingerHoldRunnable, PointerConfig.twoFingerHoldMs)
                }
            }

            MotionEvent.ACTION_MOVE -> {
                if (isTwoFingerPending) {
                    if (!twoFingerOneLifted) {
                        val idx1 = event.findPointerIndex(scrollPointerId1)
                        val idx2 = event.findPointerIndex(scrollPointerId2)
                        if (idx1 >= 0 && idx2 >= 0) {
                            val x1 = event.getX(idx1)
                            val y1 = event.getY(idx1)
                            val x2 = event.getX(idx2)
                            val y2 = event.getY(idx2)

                            val tapDisp1 = hypot((x1 - finger1DownX).toDouble(), (y1 - finger1DownY).toDouble()).toFloat()
                            if (tapDisp1 > finger1MaxDisp) finger1MaxDisp = tapDisp1
                            val tapDisp2 = hypot((x2 - finger2DownX).toDouble(), (y2 - finger2DownY).toDouble()).toFloat()
                            if (tapDisp2 > finger2MaxDisp) finger2MaxDisp = tapDisp2

                            val holdDisp1 = hypot((x1 - twoFingerHoldRef1X).toDouble(), (y1 - twoFingerHoldRef1Y).toDouble()).toFloat()
                            val holdDisp2 = hypot((x2 - finger2DownX).toDouble(), (y2 - finger2DownY).toDouble()).toFloat()

                            if (holdDisp1 >= PointerConfig.twoFingerSlopPx ||
                                holdDisp2 >= PointerConfig.twoFingerSlopPx
                            ) {
                                cancelPendingTwoFingerHold()
                                isTwoFingerPending = false
                                twoFingerEligibleForTap = false
                                isTwoFingerScrolling = true
                                prevScrollAvgY = lastPendingAvgY
                                prevScrollTime = lastPendingTime
                                dispatchTwoFingerScrollMove((y1 + y2) / 2f, event.eventTime)
                            } else {
                                lastPendingMidX = (x1 + x2) / 2f
                                lastPendingMidY = (y1 + y2) / 2f
                                lastPendingAvgY = lastPendingMidY
                                lastPendingTime = event.eventTime
                            }
                        }
                    } else {
                        val idx1 = event.findPointerIndex(scrollPointerId1)
                        if (idx1 >= 0) {
                            val d = hypot((event.getX(idx1) - finger1DownX).toDouble(), (event.getY(idx1) - finger1DownY).toDouble()).toFloat()
                            if (d > finger1MaxDisp) finger1MaxDisp = d
                            if (finger1MaxDisp >= PointerConfig.twoFingerSlopPx) {
                                twoFingerEligibleForTap = false
                            }
                        }
                        val idx2 = event.findPointerIndex(scrollPointerId2)
                        if (idx2 >= 0) {
                            val d = hypot((event.getX(idx2) - finger2DownX).toDouble(), (event.getY(idx2) - finger2DownY).toDouble()).toFloat()
                            if (d > finger2MaxDisp) finger2MaxDisp = d
                            if (finger2MaxDisp >= PointerConfig.twoFingerSlopPx) {
                                twoFingerEligibleForTap = false
                            }
                        }
                    }
                } else if (isTwoFingerDragging) {
                    val idx1 = if (scrollPointerId1 != MotionEvent.INVALID_POINTER_ID) {
                        event.findPointerIndex(scrollPointerId1)
                    } else {
                        -1
                    }
                    val idx2 = if (scrollPointerId2 != MotionEvent.INVALID_POINTER_ID) {
                        event.findPointerIndex(scrollPointerId2)
                    } else {
                        -1
                    }

                    val midX: Float
                    val midY: Float
                    if (idx1 >= 0 && idx2 >= 0) {
                        midX = (event.getX(idx1) + event.getX(idx2)) / 2f
                        midY = (event.getY(idx1) + event.getY(idx2)) / 2f
                    } else if (idx1 >= 0) {
                        midX = event.getX(idx1)
                        midY = event.getY(idx1)
                    } else if (idx2 >= 0) {
                        midX = event.getX(idx2)
                        midY = event.getY(idx2)
                    } else {
                        return true
                    }

                    val curTime = event.eventTime
                    val dx = midX - prevTwoFingerMidX
                    val dy = midY - prevTwoFingerMidY
                    val dt = (curTime - prevTwoFingerTime).coerceAtLeast(1L)

                    val distance = hypot(dx.toDouble(), dy.toDouble()).toFloat()
                    val speedPxPerMs = distance / dt.toFloat()
                    val gain = PointerConfig.calculateGain(speedPxPerMs)

                    if (dx != 0f || dy != 0f) {
                        onMouseRelativeMoved?.invoke(dx * gain, dy * gain)
                    }

                    val oldX = pointerX
                    val oldY = pointerY

                    pointerX = (pointerX + dx * gain).coerceIn(0f, (screenWidth - 1).toFloat())
                    pointerY = (pointerY + dy * gain).coerceIn(0f, (screenHeight - 1).toFloat())

                    prevTwoFingerMidX = midX
                    prevTwoFingerMidY = midY
                    prevTwoFingerTime = curTime

                    if (pointerX != oldX || pointerY != oldY) {
                        onPositionChanged?.invoke(pointerX, pointerY)
                        if (activeMouseButton != 0) {
                            onMouseDragMoved?.invoke(pointerX, pointerY, activeMouseButton)
                        }
                    }
                } else if (isTwoFingerScrolling) {
                    val idx1 = event.findPointerIndex(scrollPointerId1)
                    val idx2 = event.findPointerIndex(scrollPointerId2)
                    if (idx1 >= 0 && idx2 >= 0) {
                        val avgY = (event.getY(idx1) + event.getY(idx2)) / 2f
                        dispatchTwoFingerScrollMove(avgY, event.eventTime)
                    }
                } else if (!ignoreUntilAllUp) {
                    val idx = event.findPointerIndex(activeFingerPointerId)
                    if (idx < 0) return true

                    val curX = event.getX(idx)
                    val curY = event.getY(idx)
                    val curTime = event.eventTime

                    val dx = curX - prevTouchX
                    val dy = curY - prevTouchY
                    val dt = (curTime - prevTouchTime).coerceAtLeast(1L)

                    val distance = hypot(dx.toDouble(), dy.toDouble()).toFloat()
                    totalMovementDuringTouch += distance

                    val netDistance = hypot(
                        (curX - downTouchX).toDouble(),
                        (curY - downTouchY).toDouble()
                    ).toFloat()
                    if (netDistance > finger1MaxDisp) {
                        finger1MaxDisp = netDistance
                    }

                    if (!isHolding &&
                        (netDistance >= PointerConfig.tapSlopPx || totalMovementDuringTouch >= PointerConfig.tapSlopPx)
                    ) {
                        cancelPendingHold()
                        isSecondTap = false
                        hasCrossedSlopInMouseTouch = true
                        if (!isHardwareMouseActive && hoverRealtimeForGesture && !realtimeHoverFlagSet) {
                            realtimeHoverFlagSet = true
                            onMouseNotTouchableRequired?.invoke("hoverRealtime")
                            mainHandler?.removeCallbacks(realtimeHoverStartRunnable)
                            realtimeHoverStartScheduledAtMs =
                                SystemClock.uptimeMillis() + PointerConfig.hoverAfterFlagDelayMs
                            mainHandler?.postDelayed(
                                realtimeHoverStartRunnable,
                                PointerConfig.hoverAfterFlagDelayMs
                            )
                        }
                    }

                    val speedPxPerMs = distance / dt.toFloat()
                    val gain = PointerConfig.calculateGain(speedPxPerMs)

                    if (dx != 0f || dy != 0f) {
                        onMouseRelativeMoved?.invoke(dx * gain, dy * gain)
                    }

                    val oldX = pointerX
                    val oldY = pointerY

                    pointerX = (pointerX + dx * gain).coerceIn(0f, (screenWidth - 1).toFloat())
                    pointerY = (pointerY + dy * gain).coerceIn(0f, (screenHeight - 1).toFloat())

                    prevTouchX = curX
                    prevTouchY = curY
                    prevTouchTime = curTime

                    if (pointerX != oldX || pointerY != oldY) {
                        onPositionChanged?.invoke(pointerX, pointerY)
                        if (isHolding && activeMouseButton != 0) {
                            onMouseDragMoved?.invoke(pointerX, pointerY, activeMouseButton)
                        }
                    }

                    if (!hoverRealtimeForGesture) {
                        if (!isHolding && !isTwoFingerScrolling && hasCrossedSlopInMouseTouch) {
                            scheduleHoverIdle()
                        } else {
                            cancelPendingHoverIdle()
                        }
                    }
                }
            }

            MotionEvent.ACTION_POINTER_UP -> {
                val liftedIdx = event.actionIndex
                val liftedId = event.getPointerId(liftedIdx)
                if (isTwoFingerPending) {
                    if (liftedId == scrollPointerId1 || liftedId == scrollPointerId2) {
                        cancelPendingTwoFingerHold()
                        val lx = event.getX(liftedIdx)
                        val ly = event.getY(liftedIdx)
                        if (liftedId == scrollPointerId1) {
                            val d = hypot((lx - finger1DownX).toDouble(), (ly - finger1DownY).toDouble()).toFloat()
                            if (d > finger1MaxDisp) finger1MaxDisp = d
                            scrollPointerId1 = MotionEvent.INVALID_POINTER_ID
                        } else {
                            val d = hypot((lx - finger2DownX).toDouble(), (ly - finger2DownY).toDouble()).toFloat()
                            if (d > finger2MaxDisp) finger2MaxDisp = d
                            scrollPointerId2 = MotionEvent.INVALID_POINTER_ID
                        }
                        twoFingerOneLifted = true
                        if ((event.eventTime - finger1DownTime) > PointerConfig.twoFingerTapMaxMs) {
                            twoFingerEligibleForTap = false
                        }
                    }
                } else if (isTwoFingerDragging) {
                    // Drag kanan dua jari selesai hanya saat semua jari terangkat
                    if (liftedId == scrollPointerId1) {
                        scrollPointerId1 = MotionEvent.INVALID_POINTER_ID
                        val idx2 = if (scrollPointerId2 != MotionEvent.INVALID_POINTER_ID) {
                            event.findPointerIndex(scrollPointerId2)
                        } else {
                            -1
                        }
                        if (idx2 >= 0) {
                            prevTwoFingerMidX = event.getX(idx2)
                            prevTwoFingerMidY = event.getY(idx2)
                            prevTwoFingerTime = event.eventTime
                        }
                    } else if (liftedId == scrollPointerId2) {
                        scrollPointerId2 = MotionEvent.INVALID_POINTER_ID
                        val idx1 = if (scrollPointerId1 != MotionEvent.INVALID_POINTER_ID) {
                            event.findPointerIndex(scrollPointerId1)
                        } else {
                            -1
                        }
                        if (idx1 >= 0) {
                            prevTwoFingerMidX = event.getX(idx1)
                            prevTwoFingerMidY = event.getY(idx1)
                            prevTwoFingerTime = event.eventTime
                        }
                    }
                } else if (isTwoFingerScrolling) {
                    if (liftedId == scrollPointerId1 || liftedId == scrollPointerId2) {
                        isTwoFingerScrolling = false
                        ignoreUntilAllUp = true
                        scrollPointerId1 = MotionEvent.INVALID_POINTER_ID
                        scrollPointerId2 = MotionEvent.INVALID_POINTER_ID
                    }
                } else if (isHolding && liftedId == activeFingerPointerId) {
                    isHolding = false
                    isFingerDown = false
                    ignoreUntilAllUp = true
                    val btn = activeMouseButton
                    activeMouseButton = 0
                    activeFingerPointerId = MotionEvent.INVALID_POINTER_ID
                    val totalDx = pointerX - holdStartPointerX
                    val totalDy = pointerY - holdStartPointerY
                    if (btn != 0) {
                        onMouseDragEnded?.invoke(pointerX, pointerY, totalDx, totalDy, btn, false)
                    }
                }
            }

            MotionEvent.ACTION_UP -> {
                cancelPendingHold()
                cancelPendingTwoFingerHold()
                cancelPendingHoverIdle()
                stopRealtimeHoverLoop()
                val crossedSlop = hasCrossedSlopInMouseTouch
                val wasRealtimeFlagSet = realtimeHoverFlagSet
                hasCrossedSlopInMouseTouch = false
                realtimeHoverFlagSet = false
                lastRealtimeHoverSentX = Float.NaN
                lastRealtimeHoverSentY = Float.NaN

                if (isTwoFingerPending) {
                    val upIdx = event.actionIndex
                    val upId = event.getPointerId(upIdx)
                    val ux = event.getX(upIdx)
                    val uy = event.getY(upIdx)
                    if (upId == scrollPointerId1) {
                        val d = hypot((ux - finger1DownX).toDouble(), (uy - finger1DownY).toDouble()).toFloat()
                        if (d > finger1MaxDisp) finger1MaxDisp = d
                    } else if (upId == scrollPointerId2) {
                        val d = hypot((ux - finger2DownX).toDouble(), (uy - finger2DownY).toDouble()).toFloat()
                        if (d > finger2MaxDisp) finger2MaxDisp = d
                    }

                    val touchGapMs = (finger2DownTime - finger1DownTime).coerceAtLeast(0L)
                    val totalDurationMs = (event.eventTime - finger1DownTime).coerceAtLeast(0L)
                    val shouldRightClick = twoFingerEligibleForTap &&
                        touchGapMs <= PointerConfig.twoFingerTapWindowMs &&
                        totalDurationMs <= PointerConfig.twoFingerTapMaxMs &&
                        finger1MaxDisp < PointerConfig.twoFingerSlopPx &&
                        finger2MaxDisp < PointerConfig.twoFingerSlopPx

                    resetTouchState()

                    if (shouldRightClick) {
                        Logger.log(
                            "Klik",
                            "kanan dua jari | selangSentuh=${touchGapMs}ms | durasi=${totalDurationMs}ms"
                        )
                        onMouseRightClick?.invoke(pointerX, pointerY)
                    }
                    onMouseGestureEndedForSummary?.invoke(false)
                    onTouchGestureFinished?.invoke()
                    return true
                }

                if (isTwoFingerDragging) {
                    val btn = activeMouseButton
                    val totalDx = pointerX - holdStartPointerX
                    val totalDy = pointerY - holdStartPointerY
                    resetTouchState()
                    Logger.log("Klik", "drag kanan dua jari selesai")
                    if (btn != 0) {
                        onMouseDragEnded?.invoke(pointerX, pointerY, totalDx, totalDy, btn, false)
                    }
                    onMouseGestureEndedForSummary?.invoke(false)
                    onTouchGestureFinished?.invoke()
                    return true
                }

                if (isTwoFingerScrolling || ignoreUntilAllUp) {
                    isTwoFingerScrolling = false
                    ignoreUntilAllUp = false
                    isFingerDown = false
                    isSecondTap = false
                    activeFingerPointerId = MotionEvent.INVALID_POINTER_ID
                    scrollPointerId1 = MotionEvent.INVALID_POINTER_ID
                    scrollPointerId2 = MotionEvent.INVALID_POINTER_ID
                    onMouseGestureEndedForSummary?.invoke(false)
                    onTouchGestureFinished?.invoke()
                    return true
                }

                val wasFingerDown = isFingerDown
                val wasSecondTap = isSecondTap
                isFingerDown = false
                isSecondTap = false
                activeFingerPointerId = MotionEvent.INVALID_POINTER_ID

                if (isHolding) {
                    isHolding = false
                    val btn = activeMouseButton
                    activeMouseButton = 0
                    val totalDx = pointerX - holdStartPointerX
                    val totalDy = pointerY - holdStartPointerY
                    if (btn != 0) {
                        onMouseDragEnded?.invoke(pointerX, pointerY, totalDx, totalDy, btn, false)
                    }
                } else if (wasFingerDown) {
                    val idx = event.actionIndex
                    val upX = event.getX(idx)
                    val upY = event.getY(idx)
                    val duration = event.eventTime - downTouchTime
                    val netDistance = hypot(
                        (upX - downTouchX).toDouble(),
                        (upY - downTouchY).toDouble()
                    ).toFloat()

                    if (clickModeForGesture == ClickMode.SEIMBANG &&
                        wasSecondTap &&
                        duration < PointerConfig.holdThresholdMs &&
                        netDistance < PointerConfig.tapSlopPx &&
                        totalMovementDuringTouch < PointerConfig.tapSlopPx
                    ) {
                        onMouseRightClick?.invoke(pointerX, pointerY)
                    } else if ((clickModeForGesture == ClickMode.CEPAT || !wasSecondTap) &&
                        duration < PointerConfig.tapMaxDurationMs &&
                        netDistance < PointerConfig.tapSlopPx &&
                        totalMovementDuringTouch < PointerConfig.tapSlopPx
                    ) {
                        val tapX = pointerX
                        val tapY = pointerY
                        val upUptimeMs = SystemClock.uptimeMillis()
                        if (clickModeForGesture == ClickMode.CEPAT) {
                            val jedaMs = (SystemClock.uptimeMillis() - upUptimeMs).coerceAtLeast(0L)
                            Logger.log(
                                "Klik",
                                "kiri | mode=${ClickMode.CEPAT.name} | jedaSejakUP=${jedaMs}ms"
                            )
                            onMouseLeftClick?.invoke(tapX, tapY)
                        } else {
                            val runnable = Runnable {
                                pendingSingleTapRunnable = null
                                if (mode == PointerMode.MOUSE &&
                                    !isFingerDown &&
                                    !isHolding &&
                                    !isTwoFingerPending &&
                                    !isTwoFingerDragging &&
                                    !isTwoFingerScrolling
                                ) {
                                    val jedaMs = (SystemClock.uptimeMillis() - upUptimeMs).coerceAtLeast(0L)
                                    Logger.log(
                                        "Klik",
                                        "kiri | mode=${ClickMode.SEIMBANG.name} | jedaSejakUP=${jedaMs}ms"
                                    )
                                    onMouseLeftClick?.invoke(tapX, tapY)
                                }
                            }
                            pendingSingleTapRunnable = runnable
                            if (mainHandler != null) {
                                mainHandler.postDelayed(runnable, PointerConfig.doubleTapWindowMs)
                            } else {
                                runnable.run()
                            }
                        }
                    } else if (hoverRealtimeForGesture && wasRealtimeFlagSet) {
                        onMouseRealtimeHoverEnd?.invoke(pointerX, pointerY)
                    } else if (crossedSlop) {
                        onMouseHoverMoved?.invoke(pointerX, pointerY, "jariDiangkat")
                    }
                }
                onMouseGestureEndedForSummary?.invoke(false)
                onTouchGestureFinished?.invoke()
            }

            MotionEvent.ACTION_CANCEL -> {
                cancelPendingHold()
                cancelPendingTwoFingerHold()
                cancelPendingSingleTap()
                cancelPendingHoverIdle()
                stopRealtimeHoverLoop()
                val wasHolding = isHolding
                val wasTwoFingerDragging = isTwoFingerDragging
                val btn = activeMouseButton
                resetTouchState()

                if (wasHolding && btn != 0) {
                    val totalDx = pointerX - holdStartPointerX
                    val totalDy = pointerY - holdStartPointerY
                    if (wasTwoFingerDragging) {
                        Logger.log("Klik", "drag kanan dua jari selesai")
                    }
                    onMouseDragEnded?.invoke(pointerX, pointerY, totalDx, totalDy, btn, true)
                }
                onMouseGestureEndedForSummary?.invoke(true)
                onTouchGestureFinished?.invoke()
            }
        }
        return true
    }
}

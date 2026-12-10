package com.sanny.pointertest

import android.graphics.Rect
import android.os.SystemClock
import android.view.MotionEvent
import android.view.Surface
import androidx.annotation.Keep
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * Pemroses stream Linux `struct input_event` (/dev/input/event*) untuk mouse UHID:
 * - Mendekode protokol multi-touch Type B (dan fallback single-touch)
 * - Memetakan koordinat panel mentah ke layar sesuai rotasi (portrait/landscape)
 * - Mengabaikan jari yang mulai di tombol controller atau area keyboard
 * - Menghitung delta gerakan relatif (tidak terpengaruh ACTION_CANCEL TouchZone)
 * - Menghitung gestur klik kiri/kanan, drag kiri/kanan, dan scroll 2 jari dari data yang sama
 */
@Keep
class RawTouchGestureProcessor(
    private val deviceInfo: TouchInputDeviceInfo,
    private val is64Bit: Boolean,
    private val onRelativeMove: (dx: Int, dy: Int) -> Unit,
    private val onMouseDragStart: (button: Int) -> Unit,
    private val onMouseDragEnd: (button: Int, totalDx: Float, totalDy: Float, isCancel: Boolean) -> Unit,
    private val onMouseClick: (button: Int) -> Unit,
    private val onMouseWheel: (vScroll: Float) -> Unit
) {

    companion object {
        private const val MAX_SLOTS = 16

        private const val EV_SYN = 0x00
        private const val SYN_REPORT = 0x00
        private const val SYN_DROPPED = 0x03

        private const val EV_KEY = 0x01
        private const val BTN_TOUCH = 0x14A

        private const val EV_ABS = 0x03
        private const val ABS_X = 0x00
        private const val ABS_Y = 0x01
        private const val ABS_MT_SLOT = 0x2F
        private const val ABS_MT_POSITION_X = 0x35
        private const val ABS_MT_POSITION_Y = 0x36
        private const val ABS_MT_TRACKING_ID = 0x39
    }

    private enum class SlotRole {
        NONE,
        IGNORED,
        TRACKED
    }

    private class SlotState {
        var trackingId: Int = -1
        var pendingTrackingId: Int = -1
        var hasNewTrackingIdInPacket: Boolean = false
        var rawX: Int = 0
        var rawY: Int = 0
        var hasX: Boolean = false
        var hasY: Boolean = false
        var dirty: Boolean = false
        var role: SlotRole = SlotRole.NONE
        var screenX: Float = 0f
        var screenY: Float = 0f
    }

    private sealed class PendingAction {
        data class RelativeMove(val dx: Int, val dy: Int) : PendingAction()
        data class DragStart(val button: Int) : PendingAction()
        data class DragEnd(
            val button: Int,
            val totalDx: Float,
            val totalDy: Float,
            val isCancel: Boolean
        ) : PendingAction()
        data class Click(val button: Int) : PendingAction()
        data class Wheel(val vScroll: Float) : PendingAction()
    }

    private val lock = Any()
    private val eventSize = if (is64Bit) 24 else 16
    private val carryBuffer = ByteArray(eventSize)
    private var carryLen = 0

    private val slots = Array(MAX_SLOTS) { SlotState() }
    private var currentSlot = 0
    private var pendingBtnTouch = -1

    private val scheduler = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "RawTouchTimer").apply { isDaemon = true }
    }

    @Volatile
    private var isShutdown = false

    // Konfigurasi layar & opsi
    private var screenWidth = 1080
    private var screenHeight = 2400
    private var rotation = Surface.ROTATION_0
    private var sensitivity = 1.0f
    private var clickMode = ClickMode.SEIMBANG
    private var routingActive = false
    private var excludedRects: List<Rect> = emptyList()

    // State gestur dari slot TRACKED
    private var primarySlot = -1
    private var secondSlot = -1
    private var isFingerDown = false
    private var isHolding = false
    private var isSecondTap = false
    private var activeMouseButton = 0
    private var clickModeForGesture = ClickMode.SEIMBANG

    private var prevTouchX = 0f
    private var prevTouchY = 0f
    private var prevTouchTime = 0L
    private var downTouchX = 0f
    private var downTouchY = 0f
    private var downTouchTime = 0L
    private var totalMovementDuringTouch = 0f
    private var totalDragDx = 0f
    private var totalDragDy = 0f

    private var isTwoFingerPending = false
    private var isTwoFingerDragging = false
    private var twoFingerOneLifted = false
    private var twoFingerEligibleForTap = false
    private var isTwoFingerScrolling = false
    private var ignoreUntilAllUp = false

    private var finger1DownX = 0f
    private var finger1DownY = 0f
    private var finger1DownTime = 0L
    private var finger1MaxDisp = 0f
    private var finger2DownX = 0f
    private var finger2DownY = 0f
    private var finger2DownTime = 0L
    private var finger2MaxDisp = 0f
    private var twoFingerHoldRef1X = 0f
    private var twoFingerHoldRef1Y = 0f
    private var lastPendingMidX = 0f
    private var lastPendingMidY = 0f
    private var lastPendingAvgY = 0f
    private var lastPendingTime = 0L
    private var prevTwoFingerMidX = 0f
    private var prevTwoFingerMidY = 0f
    private var prevTwoFingerTime = 0L
    private var prevScrollAvgY = 0f
    private var prevScrollTime = 0L

    private var remainderX = 0f
    private var remainderY = 0f

    private var holdFuture: ScheduledFuture<*>? = null
    private var twoFingerHoldFuture: ScheduledFuture<*>? = null
    private var singleTapFuture: ScheduledFuture<*>? = null

    @Volatile
    var totalPackets: Long = 0L
        private set

    @Volatile
    var totalMoveDispatched: Long = 0L
        private set

    fun updateConfig(
        screenWidth: Int,
        screenHeight: Int,
        rotation: Int,
        sensitivity: Float,
        clickMode: ClickMode,
        routingActive: Boolean,
        excludedRects: List<Rect>
    ) {
        val actions = ArrayList<PendingAction>()
        synchronized(lock) {
            this.screenWidth = screenWidth.coerceAtLeast(1)
            this.screenHeight = screenHeight.coerceAtLeast(1)
            this.rotation = rotation
            this.sensitivity = if (sensitivity.isFinite()) sensitivity.coerceIn(0.1f, 5.0f) else 1.0f
            this.clickMode = clickMode
            this.excludedRects = excludedRects.map { Rect(it) }
            val wasActive = this.routingActive
            this.routingActive = routingActive
            if (wasActive && !routingActive) {
                cancelAllLocked(actions, isCancel = true)
            }
        }
        dispatchActions(actions)
    }

    fun reset() {
        val actions = ArrayList<PendingAction>()
        synchronized(lock) {
            carryLen = 0
            currentSlot = 0
            pendingBtnTouch = -1
            for (s in slots) {
                s.trackingId = -1
                s.pendingTrackingId = -1
                s.hasNewTrackingIdInPacket = false
                s.dirty = false
                s.role = SlotRole.NONE
            }
            cancelAllLocked(actions, isCancel = true)
        }
        dispatchActions(actions)
    }

    fun shutdown() {
        isShutdown = true
        reset()
        scheduler.shutdownNow()
    }

    fun feedBytes(bytes: ByteArray, length: Int) {
        if (length <= 0 || isShutdown) return
        val actions = ArrayList<PendingAction>()
        var offset = 0

        synchronized(lock) {
            if (carryLen > 0) {
                val needed = eventSize - carryLen
                val toCopy = needed.coerceAtMost(length)
                System.arraycopy(bytes, 0, carryBuffer, carryLen, toCopy)
                carryLen += toCopy
                offset += toCopy
                if (carryLen == eventSize) {
                    processSingleInputEventLocked(carryBuffer, 0, actions)
                    carryLen = 0
                }
            }

            while (offset + eventSize <= length) {
                processSingleInputEventLocked(bytes, offset, actions)
                offset += eventSize
            }

            if (offset < length) {
                val rem = length - offset
                System.arraycopy(bytes, offset, carryBuffer, 0, rem)
                carryLen = rem
            }
        }

        dispatchActions(actions)
    }

    private fun processSingleInputEventLocked(
        buf: ByteArray,
        off: Int,
        actions: MutableList<PendingAction>
    ) {
        val tvSec: Long
        val tvUsec: Long
        val type: Int
        val code: Int
        val value: Int

        if (is64Bit) {
            tvSec = readLongLE(buf, off)
            tvUsec = readLongLE(buf, off + 8)
            type = readUShortLE(buf, off + 16)
            code = readUShortLE(buf, off + 18)
            value = readIntLE(buf, off + 20)
        } else {
            tvSec = readIntLE(buf, off).toLong() and 0xFFFFFFFFL
            tvUsec = readIntLE(buf, off + 4).toLong() and 0xFFFFFFFFL
            type = readUShortLE(buf, off + 8)
            code = readUShortLE(buf, off + 10)
            value = readIntLE(buf, off + 12)
        }

        when (type) {
            EV_ABS -> {
                if (deviceInfo.isMultiTouchTypeB) {
                    when (code) {
                        ABS_MT_SLOT -> {
                            currentSlot = value.coerceIn(0, MAX_SLOTS - 1)
                        }
                        ABS_MT_TRACKING_ID -> {
                            val s = slots[currentSlot]
                            s.pendingTrackingId = value
                            s.hasNewTrackingIdInPacket = true
                            s.dirty = true
                        }
                        ABS_MT_POSITION_X -> {
                            val s = slots[currentSlot]
                            s.rawX = value
                            s.hasX = true
                            s.dirty = true
                        }
                        ABS_MT_POSITION_Y -> {
                            val s = slots[currentSlot]
                            s.rawY = value
                            s.hasY = true
                            s.dirty = true
                        }
                    }
                } else {
                    val s = slots[0]
                    when (code) {
                        ABS_X -> {
                            s.rawX = value
                            s.hasX = true
                            s.dirty = true
                        }
                        ABS_Y -> {
                            s.rawY = value
                            s.hasY = true
                            s.dirty = true
                        }
                    }
                }
            }

            EV_KEY -> {
                if (code == BTN_TOUCH) {
                    pendingBtnTouch = value
                    if (!deviceInfo.isMultiTouchTypeB) {
                        val s = slots[0]
                        s.pendingTrackingId = if (value != 0) 1 else -1
                        s.hasNewTrackingIdInPacket = true
                        s.dirty = true
                    }
                }
            }

            EV_SYN -> {
                if (code == SYN_DROPPED) {
                    for (s in slots) {
                        s.trackingId = -1
                        s.pendingTrackingId = -1
                        s.hasNewTrackingIdInPacket = false
                        s.dirty = false
                        s.role = SlotRole.NONE
                    }
                    pendingBtnTouch = -1
                    cancelAllLocked(actions, isCancel = true)
                    return
                }
                if (code == SYN_REPORT) {
                    totalPackets++
                    val eventTimeMs = if (tvSec > 0L || tvUsec > 0L) {
                        tvSec * 1000L + (tvUsec / 1000L)
                    } else {
                        SystemClock.uptimeMillis()
                    }
                    processSynReportLocked(eventTimeMs, actions)
                }
            }
        }
    }

    private fun processSynReportLocked(
        eventTimeMs: Long,
        actions: MutableList<PendingAction>
    ) {
        if (pendingBtnTouch == 0) {
            for (s in slots) {
                if (s.trackingId >= 0 && !s.hasNewTrackingIdInPacket) {
                    s.pendingTrackingId = -1
                    s.dirty = true
                }
            }
        }
        pendingBtnTouch = -1

        val upSlots = ArrayList<Int>(4)
        val downSlots = ArrayList<Int>(4)
        var anyTrackedMoved = false

        for (i in 0 until MAX_SLOTS) {
            val s = slots[i]
            val prevId = s.trackingId
            val nextId = s.pendingTrackingId
            val wasDirty = s.dirty
            s.dirty = false
            s.hasNewTrackingIdInPacket = false

            if (prevId >= 0 && nextId >= 0 && prevId != nextId) {
                // ID berganti langsung tanpa -1: anggap lepas lalu tekan baru
                if (s.role == SlotRole.TRACKED) {
                    upSlots.add(i)
                }
                s.trackingId = -1
                s.role = SlotRole.NONE
                if (s.hasX && s.hasY) {
                    s.screenX = rawToScreenX(s.rawX, s.rawY)
                    s.screenY = rawToScreenY(s.rawX, s.rawY)
                }
                s.trackingId = nextId
                downSlots.add(i)
            } else if (prevId >= 0 && nextId == -1) {
                if (s.hasX && s.hasY) {
                    s.screenX = rawToScreenX(s.rawX, s.rawY)
                    s.screenY = rawToScreenY(s.rawX, s.rawY)
                }
                if (s.role == SlotRole.TRACKED) {
                    upSlots.add(i)
                }
                s.trackingId = -1
                s.role = SlotRole.NONE
            } else if (prevId == -1 && nextId >= 0) {
                if (s.hasX && s.hasY) {
                    s.screenX = rawToScreenX(s.rawX, s.rawY)
                    s.screenY = rawToScreenY(s.rawX, s.rawY)
                }
                s.trackingId = nextId
                downSlots.add(i)
            } else if (prevId >= 0 && nextId >= 0 && wasDirty) {
                if (s.hasX && s.hasY) {
                    val nx = rawToScreenX(s.rawX, s.rawY)
                    val ny = rawToScreenY(s.rawX, s.rawY)
                    if (nx != s.screenX || ny != s.screenY) {
                        s.screenX = nx
                        s.screenY = ny
                        if (s.role == SlotRole.TRACKED) {
                            anyTrackedMoved = true
                        }
                    }
                }
            }
        }

        for (slotIdx in upSlots) {
            handleTrackedSlotUpLocked(slotIdx, eventTimeMs, actions)
        }

        if (anyTrackedMoved) {
            handleTrackedMoveLocked(eventTimeMs, actions)
        }

        for (slotIdx in downSlots) {
            val s = slots[slotIdx]
            if (!routingActive || !s.hasX || !s.hasY || isPointExcludedLocked(s.screenX, s.screenY)) {
                s.role = SlotRole.IGNORED
            } else {
                s.role = SlotRole.TRACKED
                handleTrackedSlotDownLocked(slotIdx, s.screenX, s.screenY, eventTimeMs)
            }
        }
    }

    private fun countActiveTrackedSlotsLocked(excludingSlot: Int = -1): Int {
        var count = 0
        for (i in 0 until MAX_SLOTS) {
            if (i != excludingSlot && slots[i].trackingId >= 0 && slots[i].role == SlotRole.TRACKED) {
                count++
            }
        }
        return count
    }

    private fun handleTrackedSlotDownLocked(
        slotIdx: Int,
        x: Float,
        y: Float,
        eventTimeMs: Long
    ) {
        val activeBefore = countActiveTrackedSlotsLocked(excludingSlot = slotIdx)
        if (activeBefore == 0) {
            // ACTION_DOWN (jari pertama yang dilacak)
            cancelHoldTimerLocked()
            cancelTwoFingerHoldTimerLocked()
            val hasPendingTap = (clickMode == ClickMode.SEIMBANG) && (singleTapFuture != null)
            cancelSingleTapTimerLocked()

            clickModeForGesture = clickMode
            isSecondTap = hasPendingTap
            isFingerDown = true
            isHolding = false
            activeMouseButton = 0
            isTwoFingerPending = false
            isTwoFingerDragging = false
            twoFingerOneLifted = false
            twoFingerEligibleForTap = false
            isTwoFingerScrolling = false
            ignoreUntilAllUp = false

            primarySlot = slotIdx
            secondSlot = -1

            prevTouchX = x
            prevTouchY = y
            prevTouchTime = eventTimeMs
            downTouchX = x
            downTouchY = y
            downTouchTime = eventTimeMs
            totalMovementDuringTouch = 0f
            totalDragDx = 0f
            totalDragDy = 0f

            finger1DownX = x
            finger1DownY = y
            finger1DownTime = eventTimeMs
            finger1MaxDisp = 0f
            finger2MaxDisp = 0f

            scheduleHoldTimerLocked()
        } else if (!isHolding &&
            !isTwoFingerPending &&
            !isTwoFingerDragging &&
            !isTwoFingerScrolling &&
            !ignoreUntilAllUp &&
            isFingerDown &&
            primarySlot >= 0 &&
            secondSlot < 0
        ) {
            // ACTION_POINTER_DOWN (jari kedua yang dilacak)
            cancelSingleTapTimerLocked()
            cancelHoldTimerLocked()
            isFingerDown = false
            isSecondTap = false

            val s1 = slots[primarySlot]
            val x1 = s1.screenX
            val y1 = s1.screenY
            val disp1 = hypot((x1 - finger1DownX).toDouble(), (y1 - finger1DownY).toDouble()).toFloat()
            if (disp1 > finger1MaxDisp) {
                finger1MaxDisp = disp1
            }

            secondSlot = slotIdx
            finger2DownX = x
            finger2DownY = y
            finger2DownTime = eventTimeMs
            finger2MaxDisp = 0f

            twoFingerHoldRef1X = x1
            twoFingerHoldRef1Y = y1

            val touchGapMs = (finger2DownTime - finger1DownTime).coerceAtLeast(0L)
            twoFingerEligibleForTap =
                (touchGapMs <= PointerConfig.twoFingerTapWindowMs) &&
                    (finger1MaxDisp < PointerConfig.twoFingerSlopPx)

            isTwoFingerPending = true
            twoFingerOneLifted = false
            lastPendingMidX = (x1 + x) / 2f
            lastPendingMidY = (y1 + y) / 2f
            lastPendingAvgY = lastPendingMidY
            lastPendingTime = eventTimeMs

            scheduleTwoFingerHoldTimerLocked()
        }
    }

    private fun handleTrackedMoveLocked(
        eventTimeMs: Long,
        actions: MutableList<PendingAction>
    ) {
        if (!routingActive) return

        if (isTwoFingerPending) {
            if (!twoFingerOneLifted && primarySlot >= 0 && secondSlot >= 0) {
                val s1 = slots[primarySlot]
                val s2 = slots[secondSlot]
                if (s1.trackingId >= 0 && s2.trackingId >= 0) {
                    val x1 = s1.screenX
                    val y1 = s1.screenY
                    val x2 = s2.screenX
                    val y2 = s2.screenY

                    val tapDisp1 = hypot((x1 - finger1DownX).toDouble(), (y1 - finger1DownY).toDouble()).toFloat()
                    if (tapDisp1 > finger1MaxDisp) finger1MaxDisp = tapDisp1
                    val tapDisp2 = hypot((x2 - finger2DownX).toDouble(), (y2 - finger2DownY).toDouble()).toFloat()
                    if (tapDisp2 > finger2MaxDisp) finger2MaxDisp = tapDisp2

                    val holdDisp1 = hypot((x1 - twoFingerHoldRef1X).toDouble(), (y1 - twoFingerHoldRef1Y).toDouble()).toFloat()
                    val holdDisp2 = hypot((x2 - finger2DownX).toDouble(), (y2 - finger2DownY).toDouble()).toFloat()

                    if (holdDisp1 >= PointerConfig.twoFingerSlopPx ||
                        holdDisp2 >= PointerConfig.twoFingerSlopPx
                    ) {
                        cancelTwoFingerHoldTimerLocked()
                        isTwoFingerPending = false
                        twoFingerEligibleForTap = false
                        isTwoFingerScrolling = true
                        prevScrollAvgY = lastPendingAvgY
                        prevScrollTime = lastPendingTime
                        emitTwoFingerScrollLocked((y1 + y2) / 2f, eventTimeMs, actions)
                    } else {
                        lastPendingMidX = (x1 + x2) / 2f
                        lastPendingMidY = (y1 + y2) / 2f
                        lastPendingAvgY = lastPendingMidY
                        lastPendingTime = eventTimeMs
                    }
                }
            } else {
                if (primarySlot >= 0 && slots[primarySlot].trackingId >= 0) {
                    val s1 = slots[primarySlot]
                    val d = hypot((s1.screenX - finger1DownX).toDouble(), (s1.screenY - finger1DownY).toDouble()).toFloat()
                    if (d > finger1MaxDisp) finger1MaxDisp = d
                    if (finger1MaxDisp >= PointerConfig.twoFingerSlopPx) {
                        twoFingerEligibleForTap = false
                    }
                }
                if (secondSlot >= 0 && slots[secondSlot].trackingId >= 0) {
                    val s2 = slots[secondSlot]
                    val d = hypot((s2.screenX - finger2DownX).toDouble(), (s2.screenY - finger2DownY).toDouble()).toFloat()
                    if (d > finger2MaxDisp) finger2MaxDisp = d
                    if (finger2MaxDisp >= PointerConfig.twoFingerSlopPx) {
                        twoFingerEligibleForTap = false
                    }
                }
            }
        } else if (isTwoFingerDragging) {
            val s1 = if (primarySlot >= 0 && slots[primarySlot].trackingId >= 0) slots[primarySlot] else null
            val s2 = if (secondSlot >= 0 && slots[secondSlot].trackingId >= 0) slots[secondSlot] else null
            val midX: Float
            val midY: Float
            when {
                s1 != null && s2 != null -> {
                    midX = (s1.screenX + s2.screenX) / 2f
                    midY = (s1.screenY + s2.screenY) / 2f
                }
                s1 != null -> {
                    midX = s1.screenX
                    midY = s1.screenY
                }
                s2 != null -> {
                    midX = s2.screenX
                    midY = s2.screenY
                }
                else -> return
            }

            val dx = midX - prevTwoFingerMidX
            val dy = midY - prevTwoFingerMidY
            val dt = (eventTimeMs - prevTwoFingerTime).coerceAtLeast(1L)

            prevTwoFingerMidX = midX
            prevTwoFingerMidY = midY
            prevTwoFingerTime = eventTimeMs

            emitRelativeMoveLocked(dx, dy, dt, actions)
        } else if (isTwoFingerScrolling) {
            if (primarySlot >= 0 && secondSlot >= 0) {
                val s1 = slots[primarySlot]
                val s2 = slots[secondSlot]
                if (s1.trackingId >= 0 && s2.trackingId >= 0) {
                    emitTwoFingerScrollLocked((s1.screenY + s2.screenY) / 2f, eventTimeMs, actions)
                }
            }
        } else if (!ignoreUntilAllUp && primarySlot >= 0) {
            val s = slots[primarySlot]
            if (s.trackingId < 0) return

            val curX = s.screenX
            val curY = s.screenY
            val dx = curX - prevTouchX
            val dy = curY - prevTouchY
            val dt = (eventTimeMs - prevTouchTime).coerceAtLeast(1L)

            val distance = hypot(dx.toDouble(), dy.toDouble()).toFloat()
            totalMovementDuringTouch += distance

            val netDistance = hypot((curX - downTouchX).toDouble(), (curY - downTouchY).toDouble()).toFloat()
            if (netDistance > finger1MaxDisp) {
                finger1MaxDisp = netDistance
            }

            if (!isHolding &&
                (netDistance >= PointerConfig.tapSlopPx || totalMovementDuringTouch >= PointerConfig.tapSlopPx)
            ) {
                cancelHoldTimerLocked()
                isSecondTap = false
            }

            prevTouchX = curX
            prevTouchY = curY
            prevTouchTime = eventTimeMs

            emitRelativeMoveLocked(dx, dy, dt, actions)
        }
    }

    private fun handleTrackedSlotUpLocked(
        slotIdx: Int,
        eventTimeMs: Long,
        actions: MutableList<PendingAction>
    ) {
        val remainingTracked = countActiveTrackedSlotsLocked(excludingSlot = slotIdx)
        val s = slots[slotIdx]
        val ux = s.screenX
        val uy = s.screenY

        if (remainingTracked > 0) {
            // ACTION_POINTER_UP (masih ada jari lain yang dilacak)
            if (isTwoFingerPending) {
                if (slotIdx == primarySlot || slotIdx == secondSlot) {
                    cancelTwoFingerHoldTimerLocked()
                    if (slotIdx == primarySlot) {
                        val d = hypot((ux - finger1DownX).toDouble(), (uy - finger1DownY).toDouble()).toFloat()
                        if (d > finger1MaxDisp) finger1MaxDisp = d
                        primarySlot = -1
                    } else {
                        val d = hypot((ux - finger2DownX).toDouble(), (uy - finger2DownY).toDouble()).toFloat()
                        if (d > finger2MaxDisp) finger2MaxDisp = d
                        secondSlot = -1
                    }
                    twoFingerOneLifted = true
                    if ((eventTimeMs - finger1DownTime) > PointerConfig.twoFingerTapMaxMs) {
                        twoFingerEligibleForTap = false
                    }
                }
            } else if (isTwoFingerDragging) {
                if (slotIdx == primarySlot) {
                    primarySlot = -1
                    if (secondSlot >= 0 && slots[secondSlot].trackingId >= 0) {
                        prevTwoFingerMidX = slots[secondSlot].screenX
                        prevTwoFingerMidY = slots[secondSlot].screenY
                        prevTwoFingerTime = eventTimeMs
                    }
                } else if (slotIdx == secondSlot) {
                    secondSlot = -1
                    if (primarySlot >= 0 && slots[primarySlot].trackingId >= 0) {
                        prevTwoFingerMidX = slots[primarySlot].screenX
                        prevTwoFingerMidY = slots[primarySlot].screenY
                        prevTwoFingerTime = eventTimeMs
                    }
                }
            } else if (isTwoFingerScrolling) {
                if (slotIdx == primarySlot || slotIdx == secondSlot) {
                    isTwoFingerScrolling = false
                    ignoreUntilAllUp = true
                    primarySlot = -1
                    secondSlot = -1
                }
            } else if (isHolding && slotIdx == primarySlot) {
                isHolding = false
                isFingerDown = false
                ignoreUntilAllUp = true
                val btn = activeMouseButton
                activeMouseButton = 0
                primarySlot = -1
                if (btn != 0) {
                    actions.add(PendingAction.DragEnd(btn, totalDragDx, totalDragDy, isCancel = false))
                }
            } else if (slotIdx == primarySlot) {
                primarySlot = -1
                ignoreUntilAllUp = true
            }
            return
        }

        // ACTION_UP (jari terakhir yang dilacak terangkat)
        cancelHoldTimerLocked()
        cancelTwoFingerHoldTimerLocked()

        if (isTwoFingerPending) {
            if (slotIdx == primarySlot) {
                val d = hypot((ux - finger1DownX).toDouble(), (uy - finger1DownY).toDouble()).toFloat()
                if (d > finger1MaxDisp) finger1MaxDisp = d
            } else if (slotIdx == secondSlot) {
                val d = hypot((ux - finger2DownX).toDouble(), (uy - finger2DownY).toDouble()).toFloat()
                if (d > finger2MaxDisp) finger2MaxDisp = d
            }

            val touchGapMs = (finger2DownTime - finger1DownTime).coerceAtLeast(0L)
            val totalDurationMs = (eventTimeMs - finger1DownTime).coerceAtLeast(0L)
            val shouldRightClick = twoFingerEligibleForTap &&
                touchGapMs <= PointerConfig.twoFingerTapWindowMs &&
                totalDurationMs <= PointerConfig.twoFingerTapMaxMs &&
                finger1MaxDisp < PointerConfig.twoFingerSlopPx &&
                finger2MaxDisp < PointerConfig.twoFingerSlopPx

            resetGestureStateLocked()
            if (shouldRightClick && routingActive) {
                actions.add(PendingAction.Click(MotionEvent.BUTTON_SECONDARY))
            }
            return
        }

        if (isTwoFingerDragging) {
            val btn = activeMouseButton
            val dx = totalDragDx
            val dy = totalDragDy
            resetGestureStateLocked()
            if (btn != 0) {
                actions.add(PendingAction.DragEnd(btn, dx, dy, isCancel = false))
            }
            return
        }

        if (isTwoFingerScrolling || ignoreUntilAllUp) {
            resetGestureStateLocked()
            return
        }

        val wasFingerDown = isFingerDown
        val wasSecondTap = isSecondTap
        val wasHolding = isHolding
        val btn = activeMouseButton
        val gestureClickMode = clickModeForGesture
        val duration = (eventTimeMs - downTouchTime).coerceAtLeast(0L)
        val netDistance = hypot((ux - downTouchX).toDouble(), (uy - downTouchY).toDouble()).toFloat()
        val totalDist = totalMovementDuringTouch
        val dragDx = totalDragDx
        val dragDy = totalDragDy

        resetGestureStateLocked()

        if (wasHolding && btn != 0) {
            actions.add(PendingAction.DragEnd(btn, dragDx, dragDy, isCancel = false))
        } else if (wasFingerDown && routingActive) {
            if (gestureClickMode == ClickMode.SEIMBANG &&
                wasSecondTap &&
                duration < PointerConfig.holdThresholdMs &&
                netDistance < PointerConfig.tapSlopPx &&
                totalDist < PointerConfig.tapSlopPx
            ) {
                actions.add(PendingAction.Click(MotionEvent.BUTTON_SECONDARY))
            } else if ((gestureClickMode == ClickMode.CEPAT || !wasSecondTap) &&
                duration < PointerConfig.tapMaxDurationMs &&
                netDistance < PointerConfig.tapSlopPx &&
                totalDist < PointerConfig.tapSlopPx
            ) {
                if (gestureClickMode == ClickMode.CEPAT) {
                    actions.add(PendingAction.Click(MotionEvent.BUTTON_PRIMARY))
                } else {
                    scheduleSingleTapTimerLocked()
                }
            }
        }
    }

    private fun emitRelativeMoveLocked(
        dx: Float,
        dy: Float,
        dt: Long,
        actions: MutableList<PendingAction>
    ) {
        if (dx == 0f && dy == 0f) return
        val distance = hypot(dx.toDouble(), dy.toDouble()).toFloat()
        val speedPxPerMs = distance / dt.toFloat()
        val gain = PointerConfig.calculateGain(speedPxPerMs)
        val totalX = remainderX + dx * gain * sensitivity
        val totalY = remainderY + dy * gain * sensitivity
        val stepX = totalX.roundToInt()
        val stepY = totalY.roundToInt()
        remainderX = totalX - stepX
        remainderY = totalY - stepY

        if (stepX != 0 || stepY != 0) {
            totalDragDx += stepX
            totalDragDy += stepY
            totalMoveDispatched++
            actions.add(PendingAction.RelativeMove(stepX, stepY))
        }
    }

    private fun emitTwoFingerScrollLocked(
        avgY: Float,
        eventTimeMs: Long,
        actions: MutableList<PendingAction>
    ) {
        val dy = avgY - prevScrollAvgY
        val dt = (eventTimeMs - prevScrollTime).coerceAtLeast(1L)
        prevScrollAvgY = avgY
        prevScrollTime = eventTimeMs

        if (abs(dy) > 0.01f) {
            val speedPxPerMs = abs(dy) / dt.toFloat()
            val gain = PointerConfig.calculateScrollGain(speedPxPerMs)
            val rawVScroll = (dy * gain) / PointerConfig.scrollPxPerNotch
            val vScroll = if (PointerConfig.naturalScroll) rawVScroll else -rawVScroll
            actions.add(PendingAction.Wheel(vScroll))
        }
    }

    private fun scheduleHoldTimerLocked() {
        if (isShutdown) return
        holdFuture = scheduler.schedule({
            val actions = ArrayList<PendingAction>(1)
            synchronized(lock) {
                holdFuture = null
                if (routingActive &&
                    isFingerDown &&
                    !isHolding &&
                    !isTwoFingerPending &&
                    !isTwoFingerDragging &&
                    !isTwoFingerScrolling &&
                    !ignoreUntilAllUp
                ) {
                    isHolding = true
                    val btn = if (isSecondTap) MotionEvent.BUTTON_SECONDARY else MotionEvent.BUTTON_PRIMARY
                    activeMouseButton = btn
                    isSecondTap = false
                    totalDragDx = 0f
                    totalDragDy = 0f
                    actions.add(PendingAction.DragStart(btn))
                }
            }
            dispatchActions(actions)
        }, PointerConfig.holdThresholdMs, TimeUnit.MILLISECONDS)
    }

    private fun scheduleTwoFingerHoldTimerLocked() {
        if (isShutdown) return
        twoFingerHoldFuture = scheduler.schedule({
            val actions = ArrayList<PendingAction>(1)
            synchronized(lock) {
                twoFingerHoldFuture = null
                if (routingActive &&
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
                    prevTwoFingerMidX = lastPendingMidX
                    prevTwoFingerMidY = lastPendingMidY
                    prevTwoFingerTime = lastPendingTime
                    totalDragDx = 0f
                    totalDragDy = 0f
                    actions.add(PendingAction.DragStart(MotionEvent.BUTTON_SECONDARY))
                }
            }
            dispatchActions(actions)
        }, PointerConfig.twoFingerHoldMs, TimeUnit.MILLISECONDS)
    }

    private fun scheduleSingleTapTimerLocked() {
        if (isShutdown) return
        singleTapFuture = scheduler.schedule({
            var shouldClick = false
            synchronized(lock) {
                singleTapFuture = null
                if (routingActive &&
                    !isFingerDown &&
                    !isHolding &&
                    !isTwoFingerPending &&
                    !isTwoFingerDragging &&
                    !isTwoFingerScrolling
                ) {
                    shouldClick = true
                }
            }
            if (shouldClick) {
                onMouseClick(MotionEvent.BUTTON_PRIMARY)
            }
        }, PointerConfig.doubleTapWindowMs, TimeUnit.MILLISECONDS)
    }

    private fun cancelHoldTimerLocked() {
        holdFuture?.cancel(false)
        holdFuture = null
    }

    private fun cancelTwoFingerHoldTimerLocked() {
        twoFingerHoldFuture?.cancel(false)
        twoFingerHoldFuture = null
    }

    private fun cancelSingleTapTimerLocked() {
        singleTapFuture?.cancel(false)
        singleTapFuture = null
    }

    private fun cancelAllLocked(actions: MutableList<PendingAction>, isCancel: Boolean) {
        cancelHoldTimerLocked()
        cancelTwoFingerHoldTimerLocked()
        cancelSingleTapTimerLocked()

        val wasHolding = isHolding
        val btn = activeMouseButton
        val dragDx = totalDragDx
        val dragDy = totalDragDy
        resetGestureStateLocked()
        remainderX = 0f
        remainderY = 0f

        if (wasHolding && btn != 0) {
            actions.add(PendingAction.DragEnd(btn, dragDx, dragDy, isCancel))
        }
    }

    private fun resetGestureStateLocked() {
        primarySlot = -1
        secondSlot = -1
        isFingerDown = false
        isHolding = false
        isSecondTap = false
        activeMouseButton = 0
        isTwoFingerPending = false
        isTwoFingerDragging = false
        twoFingerOneLifted = false
        twoFingerEligibleForTap = false
        isTwoFingerScrolling = false
        ignoreUntilAllUp = false
        totalMovementDuringTouch = 0f
        totalDragDx = 0f
        totalDragDy = 0f
    }

    private fun isPointExcludedLocked(x: Float, y: Float): Boolean {
        if (excludedRects.isEmpty()) return false
        val ix = x.toInt()
        val iy = y.toInt()
        for (rect in excludedRects) {
            if (rect.contains(ix, iy)) {
                return true
            }
        }
        return false
    }

    private fun rawToScreenX(rawX: Int, rawY: Int): Float {
        val spanX = (deviceInfo.absMaxX - deviceInfo.absMinX).coerceAtLeast(1).toFloat()
        val spanY = (deviceInfo.absMaxY - deviceInfo.absMinY).coerceAtLeast(1).toFloat()
        val nx = ((rawX - deviceInfo.absMinX) / spanX).coerceIn(0f, 1f)
        val ny = ((rawY - deviceInfo.absMinY) / spanY).coerceIn(0f, 1f)
        return when (rotation) {
            Surface.ROTATION_90 -> ny * screenWidth.toFloat()
            Surface.ROTATION_180 -> (1f - nx) * screenWidth.toFloat()
            Surface.ROTATION_270 -> (1f - ny) * screenWidth.toFloat()
            else -> nx * screenWidth.toFloat()
        }
    }

    private fun rawToScreenY(rawX: Int, rawY: Int): Float {
        val spanX = (deviceInfo.absMaxX - deviceInfo.absMinX).coerceAtLeast(1).toFloat()
        val spanY = (deviceInfo.absMaxY - deviceInfo.absMinY).coerceAtLeast(1).toFloat()
        val nx = ((rawX - deviceInfo.absMinX) / spanX).coerceIn(0f, 1f)
        val ny = ((rawY - deviceInfo.absMinY) / spanY).coerceIn(0f, 1f)
        return when (rotation) {
            Surface.ROTATION_90 -> (1f - nx) * screenHeight.toFloat()
            Surface.ROTATION_180 -> (1f - ny) * screenHeight.toFloat()
            Surface.ROTATION_270 -> nx * screenHeight.toFloat()
            else -> ny * screenHeight.toFloat()
        }
    }

    private fun dispatchActions(actions: List<PendingAction>) {
        if (actions.isEmpty()) return
        for (action in actions) {
            when (action) {
                is PendingAction.RelativeMove -> onRelativeMove(action.dx, action.dy)
                is PendingAction.DragStart -> onMouseDragStart(action.button)
                is PendingAction.DragEnd -> onMouseDragEnd(action.button, action.totalDx, action.totalDy, action.isCancel)
                is PendingAction.Click -> onMouseClick(action.button)
                is PendingAction.Wheel -> onMouseWheel(action.vScroll)
            }
        }
    }

    private fun readUShortLE(b: ByteArray, o: Int): Int {
        return (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8)
    }

    private fun readIntLE(b: ByteArray, o: Int): Int {
        return (b[o].toInt() and 0xFF) or
            ((b[o + 1].toInt() and 0xFF) shl 8) or
            ((b[o + 2].toInt() and 0xFF) shl 16) or
            ((b[o + 3].toInt() and 0xFF) shl 24)
    }

    private fun readLongLE(b: ByteArray, o: Int): Long {
        var res = 0L
        for (i in 0 until 8) {
            res = res or ((b[o + i].toLong() and 0xFFL) shl (8 * i))
        }
        return res
    }
}

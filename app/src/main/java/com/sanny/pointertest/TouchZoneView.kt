package com.sanny.pointertest

import android.content.Context
import android.graphics.Color
import android.graphics.Rect
import android.graphics.Region
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewTreeObserver
import org.lsposed.hiddenapibypass.HiddenApiBypass
import java.lang.reflect.Field
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.Locale

/**
 * View transparan untuk zona sentuh overlay.
 * Menangkap seluruh sentuhan dan meneruskannya ke PointerEngine.
 * Menggunakan ViewTreeObserver.OnComputeInternalInsetsListener (mode lubang)
 * agar suntikan di posisi pointer menembus zona tanpa menonaktifkan touchable seluruh zona.
 */
class TouchZoneView(
    context: Context,
    private val engine: PointerEngine
) : View(context) {

    companion object {
        private const val TOUCHABLE_INSETS_REGION = 3
        private const val HOLE_HALF_SIZE_PX = 4
        private const val LAYOUT_THROTTLE_MS = 16L
        private const val MOUSE_LEAK_LOG_THROTTLE_MS = 2000L
    }

    var isHoleModeActive: Boolean = false
        private set

    @Volatile
    var lastHoleUpdatedTimeMs: Long = 0L
        private set

    var onMouseTouchRestoreRequest: (() -> Unit)? = null
    var isZoneNotTouchableProvider: (() -> Boolean)? = null
    var zoneLayoutFlagsProvider: (() -> Int)? = null
    var onTouchDownTimestamp: ((Long) -> Unit)? = null
    var onTouchUpTimestamp: ((Long) -> Unit)? = null
    var onTouchWillEndOrCancel: (() -> Unit)? = null
    var onTouchEndedOrCanceled: (() -> Unit)? = null
    var onNormalGesturePerfEnd: (() -> Unit)? = null
    var cancelDiagnosticsProvider: ((Long) -> String)? = null
    var cancelHoverRealtimeDiagProvider: ((Long) -> String?)? = null
    var isExternalRawTouchActiveProvider: (() -> Boolean)? = null

    private var pointerHoleSuppressed: Boolean = false
    private var holePointerX: Float = engine.pointerX
    private var holePointerY: Float = engine.pointerY

    private val mainHandler = Handler(Looper.getMainLooper())
    private var lastHoleUpdateTimeMs: Long = 0L
    private var pendingTrailingUpdate: Boolean = false
    private var holeUpdateCount: Int = 0
    private var lastMouseLeakLogTimeMs: Long = 0L

    private var gestureDownTimeMs: Long = 0L
    private var gestureEventCount: Int = 0
    private var gestureMoveCount: Int = 0
    private var isTrackingGesture: Boolean = false
    private var downZoneLayoutFlags: Int = 0

    // Pengukuran performa per geseran
    private var updateLayoutCallCount: Int = 0
    private var updateLayoutTotalNs: Long = 0L
    private var updateLayoutMaxNs: Long = 0L
    private var updateLayoutAvgMs: Double = 0.0
    private var updateLayoutMaxMs: Double = 0.0
    private var updateLayoutOver8MsCount: Int = 0

    private var prevMoveReceivedTimeMs: Long = 0L
    private var moveIntervalCount: Int = 0
    private var moveIntervalTotalMs: Long = 0L
    private var moveIntervalMaxMs: Long = 0L

    private var moveHistoricalTotal: Long = 0L
    private var moveHistoricalMax: Int = 0

    private val holeRect = Rect()
    private val keyboardHoleRect = Rect()
    private val pendingKeyboardHoleRect = Rect()
    private val clampedKeyboardHoleRect = Rect()
    private val screenLocationTemp = IntArray(2)

    private var lastKeyboardHoleUpdateTimeMs: Long = 0L
    private var pendingKeyboardHoleTrailingUpdate: Boolean = false

    private var computeInsetsProxy: Any? = null
    private var removeListenerMethod: Method? = null
    private var setTouchableInsetsMethod: Method? = null
    private var touchableRegionField: Field? = null

    private val trailingLayoutRunnable = Runnable {
        performHoleLayoutRequest(callerName = "trailingLayoutRunnable")
    }

    private val trailingKeyboardHoleRunnable = Runnable {
        applyKeyboardHoleLayoutRequest(SystemClock.uptimeMillis())
    }

    init {
        setBackgroundColor(Color.TRANSPARENT)
        isClickable = true
        isFocusable = false
    }

    fun setupHoleMode(): Boolean {
        if (isHoleModeActive) return true

        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                HiddenApiBypass.addHiddenApiExemptions("Landroid/view/ViewTreeObserver")
            }

            val listenerInterface =
                Class.forName("android.view.ViewTreeObserver\$OnComputeInternalInsetsListener")
            val insetsClass =
                Class.forName("android.view.ViewTreeObserver\$InternalInsetsInfo")

            val setInsetsMethod =
                insetsClass.getMethod("setTouchableInsets", Int::class.javaPrimitiveType)
            val regionField = insetsClass.getField("touchableRegion")
            val addMethod = ViewTreeObserver::class.java.getMethod(
                "addOnComputeInternalInsetsListener",
                listenerInterface
            )
            val removeMethod = try {
                ViewTreeObserver::class.java.getMethod(
                    "removeOnComputeInternalInsetsListener",
                    listenerInterface
                )
            } catch (_: Throwable) {
                null
            }

            setInsetsMethod.isAccessible = true
            regionField.isAccessible = true
            addMethod.isAccessible = true
            removeMethod?.isAccessible = true

            setTouchableInsetsMethod = setInsetsMethod
            touchableRegionField = regionField
            removeListenerMethod = removeMethod

            val proxy = Proxy.newProxyInstance(
                listenerInterface.classLoader,
                arrayOf(listenerInterface)
            ) { proxyObj, method, args ->
                when (method.name) {
                    "onComputeInternalInsets" -> {
                        val insets = args?.firstOrNull()
                        if (insets != null) {
                            computeHoleInsets(insets)
                        }
                        null
                    }
                    "equals" -> proxyObj === args?.firstOrNull()
                    "hashCode" -> System.identityHashCode(proxyObj)
                    "toString" -> "TouchZoneHoleListener@${Integer.toHexString(System.identityHashCode(proxyObj))}"
                    else -> null
                }
            }

            addMethod.invoke(viewTreeObserver, proxy)
            computeInsetsProxy = proxy
            isHoleModeActive = true
            holeUpdateCount = 0

            Logger.log("TouchZone", "Mode lubang AKTIF")
            val layoutStartNs = System.nanoTime()
            requestLayout()
            recordUpdateViewLayoutDuration(System.nanoTime() - layoutStartNs)
            true
        } catch (t: Throwable) {
            val actual = (t as? InvocationTargetException)?.targetException ?: t
            isHoleModeActive = false
            computeInsetsProxy = null
            Logger.log(
                "TouchZone",
                "Mode lubang GAGAL: ${actual.javaClass.simpleName} - ${actual.message}"
            )
            false
        }
    }

    private fun isHoleInsideZone(x: Float, y: Float, zoneWidth: Int, zoneHeight: Int): Boolean {
        if (zoneWidth <= 0 || zoneHeight <= 0) return false
        val cx = x.toInt()
        val cy = y.toInt()
        return (cx + HOLE_HALF_SIZE_PX) > 0 &&
            (cx - HOLE_HALF_SIZE_PX) < zoneWidth &&
            (cy + HOLE_HALF_SIZE_PX) > 0 &&
            (cy - HOLE_HALF_SIZE_PX) < zoneHeight
    }

    fun setPointerHoleSuppressed(suppressed: Boolean) {
        if (pointerHoleSuppressed == suppressed) return
        pointerHoleSuppressed = suppressed
        if (suppressed) {
            holeRect.setEmpty()
            mainHandler.removeCallbacks(trailingLayoutRunnable)
            pendingTrailingUpdate = false
        }
        if (isHoleModeActive) {
            val layoutStartNs = System.nanoTime()
            requestLayout()
            recordUpdateViewLayoutDuration(System.nanoTime() - layoutStartNs)
        }
    }

    fun updatePointerHole(x: Float, y: Float) {
        holePointerX = x
        holePointerY = y
        if (!isHoleModeActive || pointerHoleSuppressed) return

        val zoneWidth = width
        val zoneHeight = height
        if (zoneWidth > 0 && zoneHeight > 0 &&
            !isHoleInsideZone(x, y, zoneWidth, zoneHeight) &&
            holeRect.isEmpty
        ) {
            mainHandler.removeCallbacks(trailingLayoutRunnable)
            pendingTrailingUpdate = false
            return
        }

        val now = SystemClock.uptimeMillis()
        val elapsed = now - lastHoleUpdateTimeMs
        if (elapsed >= LAYOUT_THROTTLE_MS) {
            mainHandler.removeCallbacks(trailingLayoutRunnable)
            pendingTrailingUpdate = false
            performHoleLayoutRequest(now, "updatePointerHole")
        } else if (!pendingTrailingUpdate) {
            pendingTrailingUpdate = true
            mainHandler.postDelayed(trailingLayoutRunnable, LAYOUT_THROTTLE_MS - elapsed)
        }
    }

    fun flushPendingHoleUpdate() {
        if (isHoleModeActive && pendingTrailingUpdate) {
            mainHandler.removeCallbacks(trailingLayoutRunnable)
            performHoleLayoutRequest(callerName = "flushPendingHoleUpdate")
        }
    }

    fun updateKeyboardHole(newBounds: Rect?) {
        val target = if (newBounds != null && !newBounds.isEmpty) Rect(newBounds) else Rect()
        if (target == pendingKeyboardHoleRect && target == keyboardHoleRect && !pendingKeyboardHoleTrailingUpdate) {
            return
        }
        pendingKeyboardHoleRect.set(target)
        if (!isHoleModeActive) {
            keyboardHoleRect.set(target)
            return
        }

        val now = SystemClock.uptimeMillis()
        val elapsed = now - lastKeyboardHoleUpdateTimeMs
        if (lastKeyboardHoleUpdateTimeMs == 0L || elapsed >= PointerConfig.keyboardHoleMinUpdateMs) {
            mainHandler.removeCallbacks(trailingKeyboardHoleRunnable)
            pendingKeyboardHoleTrailingUpdate = false
            applyKeyboardHoleLayoutRequest(now)
        } else if (!pendingKeyboardHoleTrailingUpdate) {
            pendingKeyboardHoleTrailingUpdate = true
            mainHandler.postDelayed(
                trailingKeyboardHoleRunnable,
                PointerConfig.keyboardHoleMinUpdateMs - elapsed
            )
        }
    }

    private fun applyKeyboardHoleLayoutRequest(now: Long = SystemClock.uptimeMillis()) {
        pendingKeyboardHoleTrailingUpdate = false
        lastKeyboardHoleUpdateTimeMs = now
        keyboardHoleRect.set(pendingKeyboardHoleRect)
        if (!isHoleModeActive) return
        val layoutStartNs = System.nanoTime()
        requestLayout()
        recordUpdateViewLayoutDuration(System.nanoTime() - layoutStartNs)
    }

    fun recordUpdateViewLayoutDuration(durationNs: Long) {
        val safeNs = durationNs.coerceAtLeast(0L)
        updateLayoutCallCount++
        updateLayoutTotalNs += safeNs
        if (safeNs > updateLayoutMaxNs) {
            updateLayoutMaxNs = safeNs
        }
        if (safeNs > 8_000_000L) {
            updateLayoutOver8MsCount++
        }
        updateLayoutAvgMs = (updateLayoutTotalNs.toDouble() / 1_000_000.0) / updateLayoutCallCount
        updateLayoutMaxMs = updateLayoutMaxNs.toDouble() / 1_000_000.0
    }

    private fun resetPerfMetrics() {
        updateLayoutCallCount = 0
        updateLayoutTotalNs = 0L
        updateLayoutMaxNs = 0L
        updateLayoutAvgMs = 0.0
        updateLayoutMaxMs = 0.0
        updateLayoutOver8MsCount = 0

        prevMoveReceivedTimeMs = 0L
        moveIntervalCount = 0
        moveIntervalTotalMs = 0L
        moveIntervalMaxMs = 0L

        moveHistoricalTotal = 0L
        moveHistoricalMax = 0
    }

    private fun performHoleLayoutRequest(
        now: Long = SystemClock.uptimeMillis(),
        @Suppress("UNUSED_PARAMETER") callerName: String = "performHoleLayoutRequest"
    ) {
        lastHoleUpdateTimeMs = now
        lastHoleUpdatedTimeMs = now
        pendingTrailingUpdate = false
        if (!isHoleModeActive) return
        val layoutStartNs = System.nanoTime()
        requestLayout()
        recordUpdateViewLayoutDuration(System.nanoTime() - layoutStartNs)
    }

    private fun computeHoleInsets(insets: Any) {
        try {
            val zoneWidth = width
            val zoneHeight = height
            if (zoneWidth <= 0 || zoneHeight <= 0) {
                return
            }

            val region = touchableRegionField?.get(insets) as? Region ?: return
            region.set(0, 0, zoneWidth, zoneHeight)

            if (pointerHoleSuppressed) {
                holeRect.setEmpty()
            } else {
                val cx = holePointerX.toInt()
                val cy = holePointerY.toInt()
                val left = cx - HOLE_HALF_SIZE_PX
                val top = cy - HOLE_HALF_SIZE_PX
                val right = cx + HOLE_HALF_SIZE_PX
                val bottom = cy + HOLE_HALF_SIZE_PX

                if (right > 0 && left < zoneWidth && bottom > 0 && top < zoneHeight) {
                    // Kotak 8x8 px berpusat di (pointerX, pointerY), dibatasi di dalam jendela zona
                    holeRect.set(
                        left.coerceIn(0, zoneWidth),
                        top.coerceIn(0, zoneHeight),
                        right.coerceIn(0, zoneWidth),
                        bottom.coerceIn(0, zoneHeight)
                    )
                    if (!holeRect.isEmpty) {
                        region.op(holeRect, Region.Op.DIFFERENCE)
                    }
                } else {
                    holeRect.setEmpty()
                }
            }

            if (!keyboardHoleRect.isEmpty) {
                val kbLeft = keyboardHoleRect.left.coerceIn(0, zoneWidth)
                val kbTop = keyboardHoleRect.top.coerceIn(0, zoneHeight)
                val kbRight = keyboardHoleRect.right.coerceIn(0, zoneWidth)
                val kbBottom = keyboardHoleRect.bottom.coerceIn(0, zoneHeight)
                if (kbRight > kbLeft && kbBottom > kbTop) {
                    clampedKeyboardHoleRect.set(kbLeft, kbTop, kbRight, kbBottom)
                    region.op(clampedKeyboardHoleRect, Region.Op.DIFFERENCE)
                }
            }

            setTouchableInsetsMethod?.invoke(insets, TOUCHABLE_INSETS_REGION)
            lastHoleUpdatedTimeMs = SystemClock.uptimeMillis()

            holeUpdateCount++
        } catch (t: Throwable) {
            val actual = (t as? InvocationTargetException)?.targetException ?: t
            Logger.log(
                "TouchZone",
                "Mode lubang GAGAL: ${actual.javaClass.simpleName} - ${actual.message}"
            )
            isHoleModeActive = false
            unregisterHoleListener()
        }
    }

    private fun unregisterHoleListener() {
        val proxy = computeInsetsProxy ?: return
        computeInsetsProxy = null
        try {
            val vto = viewTreeObserver
            if (vto != null && vto.isAlive) {
                removeListenerMethod?.invoke(vto, proxy)
            }
        } catch (_: Throwable) {}
    }

    private fun toolTypeToString(toolType: Int): String = when (toolType) {
        MotionEvent.TOOL_TYPE_FINGER -> "FINGER"
        MotionEvent.TOOL_TYPE_MOUSE -> "MOUSE"
        MotionEvent.TOOL_TYPE_STYLUS -> "STYLUS"
        MotionEvent.TOOL_TYPE_ERASER -> "ERASER"
        MotionEvent.TOOL_TYPE_UNKNOWN -> "UNKNOWN"
        else -> "TYPE_$toolType"
    }

    private fun sourceToString(source: Int): String {
        val label = when {
            (source and InputDevice.SOURCE_TOUCHSCREEN) == InputDevice.SOURCE_TOUCHSCREEN -> "TOUCHSCREEN"
            (source and InputDevice.SOURCE_MOUSE) == InputDevice.SOURCE_MOUSE -> "MOUSE"
            else -> "OTHER"
        }
        return "$label(0x${Integer.toHexString(source)})"
    }

    private fun isMouseEvent(event: MotionEvent): Boolean {
        if (event.isFromSource(InputDevice.SOURCE_MOUSE)) return true
        for (i in 0 until event.pointerCount) {
            if (event.getToolType(i) == MotionEvent.TOOL_TYPE_MOUSE) return true
        }
        return false
    }

    private fun checkMouseLeak(event: MotionEvent) {
        if (isMouseEvent(event)) {
            val now = SystemClock.uptimeMillis()
            if (now - lastMouseLeakLogTimeMs >= MOUSE_LEAK_LOG_THROTTLE_MS) {
                lastMouseLeakLogTimeMs = now
                Logger.log(
                    "TouchZone",
                    "Zona menerima event mouse (bocor) [${MotionEvent.actionToString(event.actionMasked)}, " +
                        "pos=(${event.x.toInt()},${event.y.toInt()})]"
                )
            }
        }
    }

    override fun onDetachedFromWindow() {
        mainHandler.removeCallbacks(trailingLayoutRunnable)
        pendingTrailingUpdate = false
        mainHandler.removeCallbacks(trailingKeyboardHoleRunnable)
        pendingKeyboardHoleTrailingUpdate = false
        onMouseTouchRestoreRequest?.invoke()
        isTrackingGesture = false
        gestureEventCount = 0
        gestureMoveCount = 0
        resetPerfMetrics()
        unregisterHoleListener()
        super.onDetachedFromWindow()
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (isMouseEvent(event)) {
            checkMouseLeak(event)
            return false
        }
        return super.dispatchTouchEvent(event)
    }

    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        if (isMouseEvent(event)) {
            checkMouseLeak(event)
            return false
        }
        return super.onGenericMotionEvent(event)
    }

    override fun onHoverEvent(event: MotionEvent): Boolean {
        if (isMouseEvent(event)) {
            checkMouseLeak(event)
            return false
        }
        return super.onHoverEvent(event)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (isMouseEvent(event)) {
            checkMouseLeak(event)
            return false
        }
        val actionMasked = event.actionMasked
        if (isExternalRawTouchActiveProvider?.invoke() == true) {
            if (actionMasked == MotionEvent.ACTION_DOWN) {
                Logger.log(
                    "Mouse",
                    "Jalur geseran jari: DEV_INPUT_UHID_MOUSE (controllerOn=${ControllerStateController.isControllerOn.value}, " +
                        "uhidMouse=${ControllerStateController.isUhidMouseActive.value}, mode=${PointerModeController.mode.value})"
                )
            }
            return false
        }
        if (actionMasked == MotionEvent.ACTION_CANCEL) {
            val nowUptime = SystemClock.uptimeMillis()
            val elapsedFromDownMs = if (isTrackingGesture) {
                (event.eventTime - gestureDownTimeMs).coerceAtLeast(0L)
            } else {
                0L
            }
            val notTouchableActive = isZoneNotTouchableProvider?.invoke() ?: false
            Logger.log(
                "TouchZone",
                "CANCEL setelah $elapsedFromDownMs ms dari DOWN " +
                    "(flag NOT_TOUCHABLE aktif: ${if (notTouchableActive) "ya" else "tidak"}) " +
                    "[mode=${engine.mode.name}, isHolding=${engine.isHolding}]"
            )
            val currentFlags = zoneLayoutFlagsProvider?.invoke() ?: 0
            val cancelIdx = event.actionIndex
            val cancelToolType = toolTypeToString(event.getToolType(cancelIdx))
            val cancelSource = sourceToString(event.source)
            val fingerX = event.getX(cancelIdx).toInt()
            val fingerY = event.getY(cancelIdx).toInt()
            val activeHoleRect = if (!holeRect.isEmpty) {
                holeRect
            } else {
                val cx = holePointerX.toInt()
                val cy = holePointerY.toInt()
                Rect(
                    cx - HOLE_HALF_SIZE_PX,
                    cy - HOLE_HALF_SIZE_PX,
                    cx + HOLE_HALF_SIZE_PX,
                    cy + HOLE_HALF_SIZE_PX
                )
            }
            val holePositionLabel = if (activeHoleRect.contains(fingerX, fingerY)) "di dalam" else "di luar"
            val sinceHoleMs = if (lastHoleUpdatedTimeMs > 0L) {
                "${(nowUptime - lastHoleUpdatedTimeMs).coerceAtLeast(0L)} ms"
            } else {
                "belum"
            }
            val serviceDiag = cancelDiagnosticsProvider?.invoke(nowUptime) ?: "diag=tidak_tersedia"
            Logger.log(
                "TouchZone",
                "CANCEL detail: flagsNow=0x${Integer.toHexString(currentFlags)} flagsDown=0x${Integer.toHexString(downZoneLayoutFlags)} | " +
                    "tool=$cancelToolType src=$cancelSource | " +
                    "jari=($fingerX,$fingerY) $holePositionLabel lubang=[${activeHoleRect.left},${activeHoleRect.top}-${activeHoleRect.right},${activeHoleRect.bottom}] | " +
                    "sejakLubang=$sinceHoleMs | $serviceDiag"
            )
            cancelHoverRealtimeDiagProvider?.invoke(nowUptime)?.let { hoverRtDiag ->
                Logger.log("TouchZone", hoverRtDiag)
            }
        }

        var completedTrackedGesture = false
        var deferRestoreOnUp = false
        return try {
            when (actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    val downDelayMs = SystemClock.uptimeMillis() - event.eventTime
                    Logger.log("TouchZone", "Keterlambatan DOWN: $downDelayMs ms")
                    gestureDownTimeMs = event.eventTime
                    downZoneLayoutFlags = zoneLayoutFlagsProvider?.invoke() ?: 0
                    onTouchDownTimestamp?.invoke(event.eventTime)
                    resetPerfMetrics()
                    gestureEventCount = 1
                    gestureMoveCount = 0
                    isTrackingGesture = true
                    Logger.log(
                        "TouchZone",
                        "Event #0 (DOWN): action=${MotionEvent.actionToString(actionMasked)} " +
                            "tool=${toolTypeToString(event.getToolType(0))} src=${sourceToString(event.source)} " +
                            "x=${event.getX(0).toInt()} y=${event.getY(0).toInt()} +0ms"
                    )
                    getLocationOnScreen(screenLocationTemp)
                    val zoneLeft = screenLocationTemp[0]
                    val zoneTop = screenLocationTemp[1]
                    val zoneRight = zoneLeft + width
                    val zoneBottom = zoneTop + height
                    val fingerScreenX = event.rawX.toInt()
                    val fingerScreenY = event.rawY.toInt()
                    val kbSnapshot = KeyboardDetector.getSnapshot()
                    val hasKbBounds = kbSnapshot.visible && !kbSnapshot.bounds.isEmpty
                    val kbBoundsStr = if (hasKbBounds) {
                        "${kbSnapshot.bounds.left},${kbSnapshot.bounds.top},${kbSnapshot.bounds.right},${kbSnapshot.bounds.bottom}"
                    } else {
                        "tidak ada"
                    }
                    val insideKeyboard = hasKbBounds && kbSnapshot.bounds.contains(fingerScreenX, fingerScreenY)
                    val sinceKbUpdateStr = if (kbSnapshot.updatedAtUptimeMs > 0L) {
                        "${(SystemClock.uptimeMillis() - kbSnapshot.updatedAtUptimeMs).coerceAtLeast(0L)} ms"
                    } else {
                        "belum"
                    }
                    Logger.log(
                        "TouchZone",
                        "DOWN | jari=($fingerScreenX,$fingerScreenY) | " +
                            "zona=$zoneLeft,$zoneTop,$zoneRight,$zoneBottom | " +
                            "batasKeyboardTerakhir=$kbBoundsStr | " +
                            "didalamKeyboard=${if (insideKeyboard) "ya" else "tidak"} | " +
                            "sejakUpdateKeyboardTerakhir=$sinceKbUpdateStr"
                    )
                    if (insideKeyboard) {
                        Logger.log(
                            "TouchZone",
                            "PERINGATAN: sentuhan masuk zona padahal ada di dalam batas keyboard"
                        )
                    }
                }
                MotionEvent.ACTION_MOVE -> {
                    if (isTrackingGesture) {
                        gestureEventCount++
                        gestureMoveCount++
                        val receivedNowMs = SystemClock.uptimeMillis()
                        if (prevMoveReceivedTimeMs > 0L) {
                            val intervalMs = (receivedNowMs - prevMoveReceivedTimeMs).coerceAtLeast(0L)
                            moveIntervalCount++
                            moveIntervalTotalMs += intervalMs
                            if (intervalMs > moveIntervalMaxMs) {
                                moveIntervalMaxMs = intervalMs
                            }
                        }
                        prevMoveReceivedTimeMs = receivedNowMs

                        val histCount = event.historySize
                        moveHistoricalTotal += histCount
                        if (histCount > moveHistoricalMax) {
                            moveHistoricalMax = histCount
                        }
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (actionMasked == MotionEvent.ACTION_UP) {
                        onTouchUpTimestamp?.invoke(SystemClock.uptimeMillis())
                    }
                    if (isTrackingGesture) {
                        gestureEventCount++
                        completedTrackedGesture = true
                    }
                    flushPendingHoleUpdate()
                    deferRestoreOnUp = (actionMasked == MotionEvent.ACTION_UP) && engine.willDeferFlagRestoreOnUp()
                    if (!deferRestoreOnUp) {
                        onMouseTouchRestoreRequest?.invoke()
                    }
                    onTouchWillEndOrCancel?.invoke()
                }
                else -> {
                    if (isTrackingGesture) {
                        gestureEventCount++
                    }
                }
            }
            try {
                engine.onTouchEvent(event)
            } catch (t: Throwable) {
                deferRestoreOnUp = false
                throw t
            }
        } finally {
            if (actionMasked == MotionEvent.ACTION_UP || actionMasked == MotionEvent.ACTION_CANCEL) {
                if (actionMasked == MotionEvent.ACTION_CANCEL || !deferRestoreOnUp) {
                    onMouseTouchRestoreRequest?.invoke()
                }
                if (completedTrackedGesture) {
                    val durationMs = (event.eventTime - gestureDownTimeMs).coerceAtLeast(0L)
                    val endActionLabel = if (actionMasked == MotionEvent.ACTION_CANCEL) "CANCEL" else "UP"
                    val avgUpdateMs = if (updateLayoutCallCount > 0) updateLayoutAvgMs else 0.0
                    val maxUpdateMs = if (updateLayoutCallCount > 0) updateLayoutMaxMs else 0.0
                    val avgMoveGapMs = if (moveIntervalCount > 0) {
                        moveIntervalTotalMs.toDouble() / moveIntervalCount
                    } else {
                        0.0
                    }
                    val avgHist = if (gestureMoveCount > 0) {
                        moveHistoricalTotal.toDouble() / gestureMoveCount
                    } else {
                        0.0
                    }
                    Logger.log(
                        "TouchZone",
                        String.format(
                            Locale.US,
                            "Ringkasan %s: durasi=%dms | event=%d (move=%d) | updateViewLayout=%dx " +
                                "(avg=%.2fms, maks=%.2fms, >8ms=%d) | jarakMove avg=%.2fms maks=%dms | " +
                                "historical avg=%.2f maks=%d",
                            endActionLabel,
                            durationMs,
                            gestureEventCount,
                            gestureMoveCount,
                            updateLayoutCallCount,
                            avgUpdateMs,
                            maxUpdateMs,
                            updateLayoutOver8MsCount,
                            avgMoveGapMs,
                            moveIntervalMaxMs,
                            avgHist,
                            moveHistoricalMax
                        )
                    )
                    isTrackingGesture = false
                    gestureEventCount = 0
                    gestureMoveCount = 0
                }
                if (engine.mode == PointerMode.NORMAL) {
                    onNormalGesturePerfEnd?.invoke()
                }
                onTouchEndedOrCanceled?.invoke()
            }
        }
    }
}

package com.sanny.pointertest

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Rect
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.Surface
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import rikka.shizuku.Shizuku
import java.util.concurrent.Executors
import kotlin.math.roundToInt

/**
 * Pengelola terpadu sesi UHID (/dev/uhid) & cadangan HID Shell (/system/bin/hid)
 * yang dipakai bersama oleh PointerService (Mode Mouse) dan ControllerInputDispatcher.
 *
 * Menjamin:
 * 1. Mode Mouse selalu memprioritaskan mouse virtual sistem (pointer & relative mouse bawaan Android)
 *    meskipun overlay Controller sedang OFF.
 * 2. Akumulasi sub-pixel dx/dy (Float) tidak pernah hilang/terpotong sebelum dikirim sebagai byte -127..127.
 * 3. Pengiriman delta gerak memakai satu Runnable pre-alokasi pada thread khusus tanpa Thread.sleep.
 */
object UhidSessionManager {

    private const val BIND_TIMEOUT_MS = 10_000L
    private const val USER_SERVICE_SUFFIX = "controller_uhid"

    private val inputExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "UhidInputThread").apply {
            priority = Thread.MAX_PRIORITY
            isDaemon = true
        }
    }
    val ioDispatcher = inputExecutor.asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val stateLock = Any()

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var pointerMouseRequested = false

    @Volatile
    private var controllerRequested = false

    @Volatile
    private var isPointerServiceRunning = false

    @Volatile
    private var useUhidKeyboard = false

    @Volatile
    private var useUhidMouse = false

    @Volatile
    private var useHidShellMouse = false

    @Volatile
    private var uhidService: IControllerUhidService? = null

    @Volatile
    private var mouseMoveLogCount = 0

    @Volatile
    private var observerStarted = false

    private val _mouseRouteLabel = MutableStateFlow("Nonaktif")
    val mouseRouteLabel: StateFlow<String> = _mouseRouteLabel.asStateFlow()

    // State tombol & pergerakan relatif (sub-pixel Float)
    private var controllerMouseButtonsMask = 0
    private var touchZoneMouseButtonsMask = 0
    private var pendingMoveDx = 0f
    private var pendingMoveDy = 0f
    private var moveFlushScheduled = false
    private var remainderX = 0f
    private var remainderY = 0f
    private var remainderWheel = 0f

    private var pendingRawShellDx = 0
    private var pendingRawShellDy = 0
    private var rawShellFlushScheduled = false

    private val hidShellFallback = HidShellMouseFallback()
    private var rawTouchShellReader: RawTouchShellReader? = null

    private var userServiceArgs: Shizuku.UserServiceArgs? = null
    private var serviceConnection: ServiceConnection? = null
    private var bindDeferred: CompletableDeferred<IControllerUhidService?>? = null
    private var ensureJobScheduled = false

    private var screenWidth = 1080
    private var screenHeight = 2400
    private var displayRotation = Surface.ROTATION_0

    // Callbacks opsional untuk sinkronisasi state keyboard di ControllerInputDispatcher
    @Volatile
    var onKeyboardReadyChanged: ((Boolean, IControllerUhidService?) -> Unit)? = null

    @Volatile
    var onSessionStateUpdated: (() -> Unit)? = null

    private val flushMoveRunnable = Runnable {
        flushRelativeMouseMoveOnIo()
    }

    private val flushRawShellMoveRunnable = Runnable {
        flushRawShellMouseMoveOnIo()
    }

    private val rawTouchCallback = object : IRawTouchCallback.Stub() {
        override fun onMouseClick(button: Int) {
            dispatchRawTouchClick(button)
        }

        override fun onMouseDragLog(button: Int, started: Boolean, totalDx: Float, totalDy: Float) {
            val btnLabel = if (button == MotionEvent.BUTTON_SECONDARY) "kanan" else "kiri"
            if (started) {
                Logger.log("Mouse", "UHID Mouse (/dev/input): drag $btnLabel mulai")
            } else {
                Logger.log(
                    "Mouse",
                    "UHID Mouse (/dev/input): drag $btnLabel selesai (${totalDx.toInt()},${totalDy.toInt()})"
                )
            }
        }

        override fun onMouseWheel(vScroll: Float) {
            sendMouseWheel(vScroll)
        }

        override fun onRawTouchStopped(reason: String?) {
            ControllerStateController.setRawTouchMouseActive(false)
            Logger.log(
                "Controller",
                "Pembaca /dev/input di UserService berhenti (${reason ?: "unknown"}); kembali memakai jalur sentuhan TouchZone."
            )
        }
    }

    fun init(context: Context) {
        if (appContext == null) {
            appContext = context.applicationContext
        }
        if (!observerStarted) {
            observerStarted = true
            startRawTouchConfigObserver()
        }
    }

    fun isMouseActive(): Boolean = useUhidMouse

    fun isKeyboardUhidActive(): Boolean = useUhidKeyboard

    fun isHidShellActive(): Boolean = useHidShellMouse

    fun currentServiceOrNull(): IControllerUhidService? = uhidService

    fun markKeyboardUhidFailed() {
        useUhidKeyboard = false
    }

    fun updateDisplayGeometry(width: Int, height: Int, rotation: Int) {
        screenWidth = width.coerceAtLeast(1)
        screenHeight = height.coerceAtLeast(1)
        displayRotation = rotation
        pushRawTouchConfigAsync()
    }

    fun setPointerServiceRunning(running: Boolean) {
        isPointerServiceRunning = running
        if (!running) {
            setPointerMouseRequested(false)
        } else {
            pushRawTouchConfigAsync()
        }
    }

    fun setPointerMouseRequested(requested: Boolean) {
        val changed: Boolean
        synchronized(stateLock) {
            changed = pointerMouseRequested != requested
            pointerMouseRequested = requested
            if (!requested) {
                touchZoneMouseButtonsMask = 0
                if (!controllerRequested) {
                    resetMouseMotionStateLocked()
                }
            }
        }
        if (!requested) {
            // Lepaskan tombol sentuh jika mouse masih aktif untuk controller
            if (controllerRequested && useUhidMouse) {
                val mask = synchronized(stateLock) { controllerMouseButtonsMask }
                inputExecutor.execute {
                    sendMouseReportOnIo(mask, 0, 0, 0)
                }
            }
        }
        if (changed) {
            scheduleEnsureSessionState()
        }
    }

    fun setControllerRequested(requested: Boolean) {
        val changed: Boolean
        synchronized(stateLock) {
            changed = controllerRequested != requested
            controllerRequested = requested
            if (!requested) {
                controllerMouseButtonsMask = 0
                useUhidKeyboard = false
                if (!pointerMouseRequested) {
                    resetMouseMotionStateLocked()
                }
            }
        }
        if (!requested && pointerMouseRequested && useUhidMouse) {
            val mask = synchronized(stateLock) { touchZoneMouseButtonsMask }
            val svc = uhidService
            inputExecutor.execute {
                if (svc != null && !useHidShellMouse) {
                    try {
                        svc.setControllerMouseButtonsMask(0)
                    } catch (_: Throwable) {}
                }
                sendMouseReportOnIo(mask, 0, 0, 0)
            }
        }
        if (changed) {
            scheduleEnsureSessionState()
        } else if (requested) {
            scheduleEnsureSessionState()
        }
    }

    fun ensureStartedIfRequested() {
        val needAny = synchronized(stateLock) { pointerMouseRequested || controllerRequested }
        if (needAny) {
            scheduleEnsureSessionState()
        }
    }

    fun handleShizukuDead() {
        synchronized(stateLock) {
            useUhidKeyboard = false
            useUhidMouse = false
            useHidShellMouse = false
            resetMouseMotionStateLocked()
        }
        uhidService = null
        ControllerStateController.setUhidMouseActive(false)
        ControllerStateController.setRawTouchMouseActive(false)
        _mouseRouteLabel.value = "Nonaktif (Shizuku mati)"
        onKeyboardReadyChanged?.invoke(false, null)
        onSessionStateUpdated?.invoke()
    }

    private fun scheduleEnsureSessionState() {
        synchronized(stateLock) {
            if (ensureJobScheduled) return
            ensureJobScheduled = true
        }
        scope.launch(ioDispatcher) {
            while (true) {
                val wantMouse: Boolean
                val wantCtrl: Boolean
                synchronized(stateLock) {
                    wantMouse = pointerMouseRequested || controllerRequested
                    wantCtrl = controllerRequested
                    ensureJobScheduled = false
                }
                reconcileSessionOnIo(wantMouse = wantMouse, wantController = wantCtrl)
                synchronized(stateLock) {
                    val curWantMouse = pointerMouseRequested || controllerRequested
                    val curWantCtrl = controllerRequested
                    if (curWantMouse == wantMouse && curWantCtrl == wantCtrl && !ensureJobScheduled) {
                        return@launch
                    }
                    ensureJobScheduled = false
                }
            }
        }
    }

    private suspend fun reconcileSessionOnIo(wantMouse: Boolean, wantController: Boolean) {
        if (!wantMouse && !wantController) {
            unbindAllInternalOnIo()
            ControllerStateController.setUhidMouseActive(false)
            ControllerStateController.setRawTouchMouseActive(false)
            _mouseRouteLabel.value = "Nonaktif"
            onKeyboardReadyChanged?.invoke(false, null)
            onSessionStateUpdated?.invoke()
            return
        }

        if (!PointerModeController.isShizukuReady()) {
            synchronized(stateLock) {
                useUhidKeyboard = false
                useUhidMouse = false
                useHidShellMouse = false
                resetMouseMotionStateLocked()
            }
            ControllerStateController.setUhidMouseActive(false)
            ControllerStateController.setRawTouchMouseActive(false)
            _mouseRouteLabel.value = "Cadangan (Shizuku belum siap)"
            if (wantController) {
                ControllerStateController.setInputModeLabel("Aktif (Inject Cadangan)")
            }
            onKeyboardReadyChanged?.invoke(false, null)
            onSessionStateUpdated?.invoke()
            return
        }

        // Jika mouse & (bila perlu) keyboard sudah aktif pada jalur terbaik, cukup sinkronkan status
        val currentService = uhidService
        val serviceAlive = currentService != null && try {
            currentService.asBinder().isBinderAlive && currentService.asBinder().pingBinder()
        } catch (_: Throwable) {
            false
        }

        if (!wantController && useUhidKeyboard) {
            try {
                currentService?.closeKeyboard()
            } catch (_: Throwable) {}
            useUhidKeyboard = false
            onKeyboardReadyChanged?.invoke(false, currentService)
        }

        val alreadyHasMouse = useUhidMouse && (
            (useHidShellMouse && hidShellFallback.isAlive()) ||
                (!useHidShellMouse && serviceAlive)
            )
        val alreadyHasKeyboard = !wantController || (useUhidKeyboard && serviceAlive)

        if (alreadyHasMouse && alreadyHasKeyboard) {
            if (wantMouse) {
                ensureRawTouchIfRoutingActiveOnIo(if (!useHidShellMouse) currentService else null)
            } else {
                stopRawTouchIfUnusedOnIo()
            }
            pushRawTouchConfigOnIo()
            updateStatusLabelsLocked(wantController)
            return
        }

        if (wantController && !useUhidKeyboard) {
            ControllerStateController.setInputModeLabel("Menyiapkan UHID...")
        }

        val bound = if (serviceAlive) {
            currentService
        } else {
            bindUhidServiceWithTimeout()
        }

        // Cek ulang apakah permintaan dibatalkan saat menunggu bind
        val stillWantMouse = pointerMouseRequested || controllerRequested
        val stillWantController = controllerRequested
        if (!stillWantMouse && !stillWantController) {
            unbindAllInternalOnIo()
            return
        }

        if (bound == null) {
            useUhidKeyboard = false
            onKeyboardReadyChanged?.invoke(false, null)
            if (stillWantMouse) {
                val hidOk = if (useHidShellMouse && hidShellFallback.isAlive()) {
                    true
                } else {
                    hidShellFallback.start(ControllerUhidUserService.MOUSE_REPORT_DESCRIPTOR)
                }
                synchronized(stateLock) {
                    useHidShellMouse = hidOk
                    useUhidMouse = hidOk
                    if (!hidOk) resetMouseMotionStateLocked()
                }
                ControllerStateController.setUhidMouseActive(hidOk)
                if (hidOk) {
                    ensureRawTouchIfRoutingActiveOnIo(null)
                    Logger.log(
                        "Mouse",
                        "Mouse virtual bawaan Android aktif via /system/bin/hid (kamera relatif siap)."
                    )
                    scope.launch(ioDispatcher) {
                        delay(250L)
                        if (useUhidMouse) {
                            logInputDevicesDiagnostics(null)
                        }
                    }
                } else {
                    Logger.log(
                        "Mouse",
                        "UserService timeout & /system/bin/hid gagal; memakai cadangan injectInputEvent."
                    )
                }
            }
            updateStatusLabelsLocked(stillWantController)
            onSessionStateUpdated?.invoke()
            return
        }

        // Bound ke UserService berhasil
        var kbdOpened = useUhidKeyboard && serviceAlive
        if (stillWantController && !kbdOpened) {
            kbdOpened = try {
                bound.openKeyboard()
            } catch (t: Throwable) {
                Logger.log(
                    "Controller",
                    "openKeyboard gagal (${t.javaClass.simpleName}: ${t.message}); keyboard memakai cadangan."
                )
                false
            }
        }
        val kbdErr = if (stillWantController && !kbdOpened) {
            readLastErrorSafe(bound, "openKeyboard mengembalikan false")
        } else {
            ""
        }

        var mouseOpened = useUhidMouse && !useHidShellMouse && serviceAlive
        var mouseErr = ""
        if (stillWantMouse && !mouseOpened) {
            mouseOpened = try {
                bound.openMouse()
            } catch (t: Throwable) {
                Logger.log(
                    "Controller",
                    "openMouse gagal (${t.javaClass.simpleName}: ${t.message})."
                )
                false
            }
            if (!mouseOpened) {
                mouseErr = readLastErrorSafe(bound, "openMouse mengembalikan false")
            }
            val mouseDiag = try {
                bound.mouseDebugInfo
            } catch (t: Throwable) {
                "getMouseDebugInfo error: ${t.javaClass.simpleName}: ${t.message}"
            }
            Logger.log(
                "Controller",
                "UHID /dev/uhid -> keyboard=$kbdOpened (err=${kbdErr.ifBlank { "none" }}) | " +
                    "mouse=$mouseOpened (err=${mouseErr.ifBlank { "none" }}) | $mouseDiag"
            )
        }

        var hidStarted = useHidShellMouse && hidShellFallback.isAlive()
        if (stillWantMouse && !mouseOpened && !hidStarted) {
            hidStarted = hidShellFallback.start(ControllerUhidUserService.MOUSE_REPORT_DESCRIPTOR)
        }

        if (!pointerMouseRequested && !controllerRequested) {
            unbindAllInternalOnIo()
            return
        }

        synchronized(stateLock) {
            useUhidKeyboard = stillWantController && kbdOpened
            useHidShellMouse = stillWantMouse && !mouseOpened && hidStarted
            useUhidMouse = stillWantMouse && (mouseOpened || useHidShellMouse)
            if (useUhidMouse && !useHidShellMouse) {
                hidShellFallback.stop()
            }
            if (!useUhidMouse) {
                resetMouseMotionStateLocked()
            }
        }

        ControllerStateController.setUhidMouseActive(useUhidMouse)
        onKeyboardReadyChanged?.invoke(useUhidKeyboard, if (useUhidKeyboard) bound else null)

        if (useUhidMouse) {
            if (!useHidShellMouse) {
                ensureRawTouchIfRoutingActiveOnIo(bound)
                Logger.log(
                    "Mouse",
                    "Mouse virtual UHID (/dev/uhid) aktif -> memakai pointer bawaan Android (kamera relatif siap)."
                )
            } else {
                if (!useUhidKeyboard) {
                    unbindUhidServiceOnlyPreserveHidShell()
                }
                ensureRawTouchIfRoutingActiveOnIo(null)
                Logger.log(
                    "Mouse",
                    "Mouse virtual HID Shell (/system/bin/hid) aktif -> memakai pointer bawaan Android (kamera relatif siap)."
                )
            }
            val diagSvc = if (useUhidKeyboard || (useUhidMouse && !useHidShellMouse)) bound else null
            scope.launch(ioDispatcher) {
                delay(250L)
                if (useUhidMouse || useUhidKeyboard) {
                    logInputDevicesDiagnostics(diagSvc)
                }
            }
        } else if (!useUhidKeyboard) {
            unbindUhidServiceOnlyPreserveHidShell()
        }

        updateStatusLabelsLocked(stillWantController)
        onSessionStateUpdated?.invoke()
    }

    private fun updateStatusLabelsLocked(wantController: Boolean) {
        val routeLabel = when {
            useUhidMouse && !useHidShellMouse -> "UHID (/dev/uhid)"
            useUhidMouse && useHidShellMouse -> "HID Shell (/system/bin/hid)"
            else -> "Inject Cadangan"
        }
        _mouseRouteLabel.value = routeLabel

        if (wantController) {
            val ctrlLabel = when {
                useUhidKeyboard && useHidShellMouse -> "Aktif (UHID + HID Shell)"
                useUhidKeyboard && useUhidMouse -> "Aktif (UHID + Mouse)"
                useUhidKeyboard -> "Aktif (UHID)"
                useHidShellMouse -> "Aktif (Mouse HID Shell)"
                useUhidMouse -> "Aktif (Mouse UHID)"
                else -> "Aktif (Inject Cadangan)"
            }
            ControllerStateController.setInputModeLabel(ctrlLabel)
        }
    }

    fun sendRelativeMouseMove(dx: Float, dy: Float) {
        val sens = ControllerConfigStore.cameraSensitivity.value
        val scaledDx = dx * sens
        val scaledDy = dy * sens
        if (scaledDx == 0f && scaledDy == 0f) return

        val shouldSchedule: Boolean
        synchronized(stateLock) {
            if (!useUhidMouse) return
            pendingMoveDx += scaledDx
            pendingMoveDy += scaledDy
            shouldSchedule = !moveFlushScheduled
            if (shouldSchedule) {
                moveFlushScheduled = true
            }
        }
        if (shouldSchedule) {
            inputExecutor.execute(flushMoveRunnable)
        }
    }

    private fun flushRelativeMouseMoveOnIo() {
        val stepX: Int
        val stepY: Int
        val buttonsMask: Int
        synchronized(stateLock) {
            moveFlushScheduled = false
            if (!useUhidMouse) {
                pendingMoveDx = 0f
                pendingMoveDy = 0f
                return
            }
            val totalX = pendingMoveDx + remainderX
            val totalY = pendingMoveDy + remainderY
            pendingMoveDx = 0f
            pendingMoveDy = 0f
            stepX = totalX.roundToInt()
            stepY = totalY.roundToInt()
            remainderX = totalX - stepX
            remainderY = totalY - stepY
            buttonsMask = controllerMouseButtonsMask or touchZoneMouseButtonsMask
        }
        if (stepX != 0 || stepY != 0) {
            sendMouseReportOnIo(buttonsMask, stepX, stepY, 0)
        }
    }

    fun setControllerMouseButton(button: Int, down: Boolean) {
        val bit = buttonToHidMask(button)
        if (bit == 0) return
        val ctrlMask: Int
        val combinedMask: Int
        synchronized(stateLock) {
            if (!useUhidMouse) return
            controllerMouseButtonsMask = if (down) {
                controllerMouseButtonsMask or bit
            } else {
                controllerMouseButtonsMask and bit.inv()
            }
            ctrlMask = controllerMouseButtonsMask
            combinedMask = controllerMouseButtonsMask or touchZoneMouseButtonsMask
        }
        inputExecutor.execute {
            if (!useHidShellMouse) {
                try {
                    uhidService?.setControllerMouseButtonsMask(ctrlMask)
                } catch (_: Throwable) {}
            }
            sendMouseReportOnIo(combinedMask, 0, 0, 0)
        }
    }

    fun setTouchMouseButton(button: Int, down: Boolean) {
        val bit = buttonToHidMask(button)
        if (bit == 0) return
        val combinedMask: Int
        synchronized(stateLock) {
            if (!useUhidMouse) return
            touchZoneMouseButtonsMask = if (down) {
                touchZoneMouseButtonsMask or bit
            } else {
                touchZoneMouseButtonsMask and bit.inv()
            }
            combinedMask = controllerMouseButtonsMask or touchZoneMouseButtonsMask
        }
        inputExecutor.execute {
            sendMouseReportOnIo(combinedMask, 0, 0, 0)
        }
    }

    suspend fun sendTouchMouseButtonBlocking(button: Int, down: Boolean): Boolean {
        val bit = buttonToHidMask(button)
        if (bit == 0) return false
        val combinedMask: Int
        synchronized(stateLock) {
            if (!down) {
                touchZoneMouseButtonsMask = touchZoneMouseButtonsMask and bit.inv()
            } else if (!useUhidMouse) {
                return false
            } else {
                touchZoneMouseButtonsMask = touchZoneMouseButtonsMask or bit
            }
            if (!useUhidMouse) return false
            combinedMask = controllerMouseButtonsMask or touchZoneMouseButtonsMask
        }
        return withContext(ioDispatcher) {
            sendMouseReportOnIo(combinedMask, 0, 0, 0)
        }
    }

    fun sendMouseWheel(vScroll: Float) {
        if (vScroll == 0f) return
        val stepWheel: Int
        val combinedMask: Int
        synchronized(stateLock) {
            if (!useUhidMouse) return
            val totalWheel = remainderWheel + vScroll
            stepWheel = totalWheel.roundToInt()
            remainderWheel = totalWheel - stepWheel
            combinedMask = controllerMouseButtonsMask or touchZoneMouseButtonsMask
        }
        if (stepWheel != 0) {
            inputExecutor.execute {
                sendMouseReportOnIo(combinedMask, 0, 0, stepWheel)
            }
        }
    }

    fun releaseAllMouseButtons() {
        val shouldSendZero: Boolean
        synchronized(stateLock) {
            val hadButtons = (controllerMouseButtonsMask != 0) || (touchZoneMouseButtonsMask != 0)
            controllerMouseButtonsMask = 0
            touchZoneMouseButtonsMask = 0
            pendingMoveDx = 0f
            pendingMoveDy = 0f
            pendingRawShellDx = 0
            pendingRawShellDy = 0
            shouldSendZero = useUhidMouse && hadButtons
        }
        if (shouldSendZero) {
            inputExecutor.execute {
                sendMouseReportOnIo(0, 0, 0, 0)
            }
        }
    }

    fun sendMouseReportOnIo(buttonsMask: Int, dx: Int, dy: Int, wheel: Int): Boolean {
        if (!useUhidMouse) return false

        if (useHidShellMouse) {
            val sentShell = hidShellFallback.sendReport(buttonsMask, dx, dy, wheel)
            if (sentShell) {
                if ((dx != 0 || dy != 0) && mouseMoveLogCount < 3) {
                    mouseMoveLogCount++
                    Logger.log(
                        "Controller",
                        "Mouse HID Shell delta terkirim #$mouseMoveLogCount: mask=$buttonsMask dx=$dx dy=$dy wheel=$wheel"
                    )
                }
                return true
            }
            if (!hidShellFallback.isAlive()) {
                synchronized(stateLock) {
                    useHidShellMouse = false
                    useUhidMouse = false
                    resetMouseMotionStateLocked()
                }
                ControllerStateController.setUhidMouseActive(false)
                _mouseRouteLabel.value = "Inject Cadangan (HID Shell berhenti)"
                if (controllerRequested) {
                    updateStatusLabelsLocked(true)
                }
                onSessionStateUpdated?.invoke()
            }
            return false
        }

        val service = uhidService ?: return false
        val sent = try {
            service.sendMouseReport(buttonsMask, dx, dy, wheel)
        } catch (t: Throwable) {
            Logger.log(
                "Controller",
                "Mouse UHID sendMouseReport gagal (${t.message}); mengevaluasi cadangan."
            )
            false
        }

        if (sent) {
            if ((dx != 0 || dy != 0) && mouseMoveLogCount < 3) {
                mouseMoveLogCount++
                Logger.log(
                    "Controller",
                    "Mouse UHID delta terkirim #$mouseMoveLogCount: mask=$buttonsMask dx=$dx dy=$dy wheel=$wheel"
                )
            }
            return true
        }

        val err = readLastErrorSafe(service, "")
        // Jangan matikan UHID bila hanya EAGAIN sementara; matikan hanya jika binder/fd mati
        if (err.contains("EAGAIN") || err.contains("errno=11")) {
            return false
        }

        if (err.isNotBlank()) {
            Logger.log("Controller", "Mouse UHID error ($err); mencoba cadangan /system/bin/hid.")
        }
        val hidStarted = hidShellFallback.start(ControllerUhidUserService.MOUSE_REPORT_DESCRIPTOR)
        synchronized(stateLock) {
            if (hidStarted) {
                useHidShellMouse = true
                useUhidMouse = true
            } else {
                useUhidMouse = false
                resetMouseMotionStateLocked()
            }
        }
        ControllerStateController.setUhidMouseActive(hidStarted)
        updateStatusLabelsLocked(controllerRequested)
        onSessionStateUpdated?.invoke()
        return hidStarted && hidShellFallback.sendReport(buttonsMask, dx, dy, wheel)
    }

    private fun resetMouseMotionStateLocked() {
        controllerMouseButtonsMask = 0
        touchZoneMouseButtonsMask = 0
        pendingMoveDx = 0f
        pendingMoveDy = 0f
        moveFlushScheduled = false
        pendingRawShellDx = 0
        pendingRawShellDy = 0
        rawShellFlushScheduled = false
        remainderX = 0f
        remainderY = 0f
        remainderWheel = 0f
    }

    private fun buttonToHidMask(button: Int): Int {
        return when (button) {
            MotionEvent.BUTTON_PRIMARY -> 0x01
            MotionEvent.BUTTON_SECONDARY -> 0x02
            MotionEvent.BUTTON_TERTIARY -> 0x04
            else -> 0
        }
    }

    private fun readLastErrorSafe(service: IControllerUhidService, fallback: String): String {
        val err = try {
            service.lastError
        } catch (_: Throwable) {
            ""
        }
        return err.ifBlank { fallback }
    }

    private suspend fun bindUhidServiceWithTimeout(): IControllerUhidService? {
        uhidService?.let { existing ->
            val alive = try {
                existing.asBinder().isBinderAlive && existing.asBinder().pingBinder()
            } catch (_: Throwable) {
                false
            }
            if (alive) {
                return existing
            }
            uhidService = null
        }

        val staleArgs = userServiceArgs
        val staleConn = serviceConnection
        userServiceArgs = null
        serviceConnection = null
        bindDeferred = null
        if (staleArgs != null && staleConn != null) {
            try {
                Shizuku.unbindUserService(staleArgs, staleConn, false)
            } catch (_: Throwable) {}
        }

        val deferred = CompletableDeferred<IControllerUhidService?>()
        bindDeferred = deferred

        val serviceVersion = BuildConfig.VERSION_CODE * 100 + 6
        val component = ComponentName(
            BuildConfig.APPLICATION_ID,
            ControllerUhidUserService::class.java.name
        )
        val args = Shizuku.UserServiceArgs(component)
            .daemon(false)
            .processNameSuffix(USER_SERVICE_SUFFIX)
            .debuggable(BuildConfig.DEBUG)
            .version(serviceVersion)

        val bindStartMs = SystemClock.uptimeMillis()
        lateinit var connRef: ServiceConnection
        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                val elapsedMs = (SystemClock.uptimeMillis() - bindStartMs).coerceAtLeast(0L)
                val stub = if (service != null) IControllerUhidService.Stub.asInterface(service) else null
                Logger.log(
                    "Controller",
                    "UserService onServiceConnected (${elapsedMs}ms) | stubNonNull=${stub != null}"
                )
                if ((!pointerMouseRequested && !controllerRequested) ||
                    deferred.isCancelled ||
                    (deferred.isCompleted && serviceConnection !== this)
                ) {
                    try {
                        Shizuku.unbindUserService(args, this, false)
                    } catch (_: Throwable) {}
                    return
                }
                uhidService = stub
                if (!deferred.isCompleted) {
                    deferred.complete(stub)
                }
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                Logger.log("Controller", "UserService onServiceDisconnected")
                uhidService = null
                if (!deferred.isCompleted) {
                    deferred.complete(null)
                }
                val hadAnyUhid = useUhidKeyboard || (useUhidMouse && !useHidShellMouse)
                synchronized(stateLock) {
                    useUhidKeyboard = false
                    if (!useHidShellMouse) {
                        useUhidMouse = false
                        resetMouseMotionStateLocked()
                    }
                }
                if (!useHidShellMouse) {
                    ControllerStateController.setUhidMouseActive(false)
                    ControllerStateController.setRawTouchMouseActive(false)
                }
                onKeyboardReadyChanged?.invoke(false, null)
                if (hadAnyUhid && (pointerMouseRequested || controllerRequested)) {
                    Logger.log("Controller", "Koneksi UHID UserService terputus; memulihkan jalur cadangan.")
                    scheduleEnsureSessionState()
                }
            }

            override fun onBindingDied(name: ComponentName?) {
                uhidService = null
                if (!deferred.isCompleted) {
                    deferred.complete(null)
                }
            }

            override fun onNullBinding(name: ComponentName?) {
                uhidService = null
                if (!deferred.isCompleted) {
                    deferred.complete(null)
                }
            }
        }
        connRef = conn
        userServiceArgs = args
        serviceConnection = conn

        try {
            Shizuku.bindUserService(args, conn)
        } catch (t: Throwable) {
            Logger.log("Controller", "Shizuku.bindUserService gagal: ${t.message}")
            userServiceArgs = null
            serviceConnection = null
            bindDeferred = null
            if (!deferred.isCompleted) deferred.complete(null)
            return null
        }

        val bound = withTimeoutOrNull(BIND_TIMEOUT_MS) {
            deferred.await()
        }
        if (bound == null) {
            if (serviceConnection === connRef) {
                userServiceArgs = null
                serviceConnection = null
                bindDeferred = null
            }
            try {
                Shizuku.unbindUserService(args, connRef, false)
            } catch (_: Throwable) {}
        }
        return bound
    }

    private fun unbindUhidServiceOnlyPreserveHidShell() {
        val service = uhidService
        uhidService = null
        if (service != null) {
            try { service.stopRawTouchMouse() } catch (_: Throwable) {}
            try { service.closeKeyboard() } catch (_: Throwable) {}
            try { service.closeMouse() } catch (_: Throwable) {}
        }
        val args = userServiceArgs
        val conn = serviceConnection
        userServiceArgs = null
        serviceConnection = null
        bindDeferred = null
        if (args != null && conn != null) {
            try {
                Shizuku.unbindUserService(args, conn, true)
            } catch (_: Throwable) {}
        }
    }

    private fun unbindAllInternalOnIo() {
        stopRawTouchShellReaderOnIo()
        hidShellFallback.stop()
        val service = uhidService
        uhidService = null
        synchronized(stateLock) {
            useUhidKeyboard = false
            useUhidMouse = false
            useHidShellMouse = false
            resetMouseMotionStateLocked()
        }
        ControllerStateController.setUhidMouseActive(false)
        ControllerStateController.setRawTouchMouseActive(false)
        if (service != null) {
            try { service.stopRawTouchMouse() } catch (_: Throwable) {}
            try { service.closeKeyboard() } catch (_: Throwable) {}
            try { service.closeMouse() } catch (_: Throwable) {}
        }
        val args = userServiceArgs
        val conn = serviceConnection
        userServiceArgs = null
        serviceConnection = null
        bindDeferred = null
        if (args != null && conn != null) {
            try {
                Shizuku.unbindUserService(args, conn, true)
            } catch (_: Throwable) {}
        }
    }

    private fun stopRawTouchIfUnusedOnIo() {
        val keepRawTouch = useUhidMouse &&
            isPointerServiceRunning &&
            PointerModeController.mode.value == PointerMode.MOUSE &&
            !ControllerStateController.isEditMode.value
        if (keepRawTouch) return
        stopRawTouchShellReaderOnIo()
        try {
            uhidService?.stopRawTouchMouse()
        } catch (_: Throwable) {}
        ControllerStateController.setRawTouchMouseActive(false)
    }

    private fun ensureRawTouchIfRoutingActiveOnIo(service: IControllerUhidService?) {
        val routingActive = useUhidMouse &&
            isPointerServiceRunning &&
            PointerModeController.mode.value == PointerMode.MOUSE &&
            !ControllerStateController.isEditMode.value
        if (!routingActive) {
            stopRawTouchIfUnusedOnIo()
            return
        }
        if (ControllerStateController.isRawTouchMouseActive.value) {
            pushRawTouchConfigOnIo()
            return
        }
        if (service != null && !useHidShellMouse) {
            startRawTouchForUserServiceOnIo(service)
        } else if (useHidShellMouse) {
            startRawTouchForHidShellOnIo()
        }
    }

    private fun startRawTouchConfigObserver() {
        scope.launch(ioDispatcher) {
            var lastEditMode = ControllerStateController.isEditMode.value
            merge(
                KeyboardDetector.keyboardState,
                ControllerStateController.controllerButtonRects,
                ControllerStateController.isUhidMouseActive,
                ControllerStateController.isEditMode,
                PointerServiceController.isServiceRunning,
                PointerModeController.mode,
                ControllerConfigStore.cameraSensitivity,
                ClickModeSettings.clickMode
            ).collect {
                pushRawTouchConfigOnIo()
                val curEditMode = ControllerStateController.isEditMode.value
                if (curEditMode != lastEditMode) {
                    lastEditMode = curEditMode
                    if (curEditMode) {
                        stopRawTouchIfUnusedOnIo()
                    } else {
                        ensureStartedIfRequested()
                    }
                }
            }
        }
    }

    private fun pushRawTouchConfigAsync() {
        inputExecutor.execute {
            pushRawTouchConfigOnIo()
        }
    }

    private data class RawTouchSnapshotConfig(
        val width: Int,
        val height: Int,
        val rotation: Int,
        val sensitivity: Float,
        val clickMode: ClickMode,
        val routingActive: Boolean,
        val excludedRects: List<Rect>,
        val excludedFlat: IntArray
    )

    private fun buildRawTouchSnapshotConfig(): RawTouchSnapshotConfig {
        val w = screenWidth.coerceAtLeast(1)
        val h = screenHeight.coerceAtLeast(1)
        val rot = displayRotation
        val sens = ControllerConfigStore.cameraSensitivity.value
        val clickMode = ClickModeSettings.clickMode.value
        val routingActive = useUhidMouse &&
            PointerServiceController.isServiceRunning.value &&
            PointerModeController.mode.value == PointerMode.MOUSE &&
            !ControllerStateController.isEditMode.value

        val rects = ArrayList<Rect>()
        rects.addAll(ControllerStateController.controllerButtonRects.value)

        val kb = KeyboardDetector.getSnapshot()
        if (kb.visible && !kb.bounds.isEmpty && kb.bounds.height() >= PointerConfig.keyboardMinHeightPx) {
            val isDocked = kb.bounds.bottom >= (h - PointerConfig.keyboardDockedBottomTolerancePx) &&
                kb.bounds.width() >= (w * 0.9f)
            if (isDocked) {
                rects.add(Rect(0, kb.bounds.top.coerceIn(0, h), w, h))
            } else {
                val pad = PointerConfig.keyboardHolePaddingPx
                rects.add(
                    Rect(
                        (kb.bounds.left - pad).coerceIn(0, w),
                        (kb.bounds.top - pad).coerceIn(0, h),
                        (kb.bounds.right + pad).coerceIn(0, w),
                        (kb.bounds.bottom + pad).coerceIn(0, h)
                    )
                )
            }
        }

        val flat = IntArray(rects.size * 4)
        var idx = 0
        for (r in rects) {
            flat[idx++] = r.left
            flat[idx++] = r.top
            flat[idx++] = r.right
            flat[idx++] = r.bottom
        }

        return RawTouchSnapshotConfig(
            width = w,
            height = h,
            rotation = rot,
            sensitivity = sens,
            clickMode = clickMode,
            routingActive = routingActive,
            excludedRects = rects,
            excludedFlat = flat
        )
    }

    private fun pushRawTouchConfigOnIo() {
        val cfg = buildRawTouchSnapshotConfig()
        rawTouchShellReader?.updateConfig(
            screenWidth = cfg.width,
            screenHeight = cfg.height,
            rotation = cfg.rotation,
            sensitivity = cfg.sensitivity,
            clickMode = cfg.clickMode,
            routingActive = cfg.routingActive,
            excludedRects = cfg.excludedRects
        )
        val service = uhidService
        if (service != null && !useHidShellMouse) {
            try {
                service.updateTouchConfig(
                    cfg.width,
                    cfg.height,
                    cfg.rotation,
                    cfg.sensitivity,
                    cfg.clickMode.ordinal,
                    cfg.routingActive,
                    cfg.excludedFlat
                )
            } catch (_: Throwable) {}
        }
    }

    private fun startRawTouchForUserServiceOnIo(service: IControllerUhidService) {
        stopRawTouchShellReaderOnIo()
        val cfg = buildRawTouchSnapshotConfig()
        try {
            service.setControllerMouseButtonsMask(controllerMouseButtonsMask)
            service.updateTouchConfig(
                cfg.width,
                cfg.height,
                cfg.rotation,
                cfg.sensitivity,
                cfg.clickMode.ordinal,
                cfg.routingActive,
                cfg.excludedFlat
            )
            val started = service.startRawTouchMouse(rawTouchCallback)
            val debugInfo = try {
                service.rawTouchDebugInfo
            } catch (t: Throwable) {
                "err:${t.message}"
            }
            if (started) {
                ControllerStateController.setRawTouchMouseActive(true)
                Logger.log(
                    "Controller",
                    "Jalur geseran /dev/input aktif di ControllerUhidUserService | $debugInfo"
                )
            } else {
                ControllerStateController.setRawTouchMouseActive(false)
                Logger.log(
                    "Controller",
                    "Jalur /dev/input tidak tersedia ($debugInfo); memakai TouchZone -> UHID Mouse."
                )
            }
        } catch (t: Throwable) {
            ControllerStateController.setRawTouchMouseActive(false)
            Logger.log(
                "Controller",
                "Error memulai pembaca /dev/input (${t.message}); memakai TouchZone -> UHID Mouse."
            )
        }
    }

    private fun startRawTouchForHidShellOnIo() {
        stopRawTouchShellReaderOnIo()
        val cfg = buildRawTouchSnapshotConfig()
        val reader = RawTouchShellReader(
            onRelativeMove = { dx, dy ->
                enqueueRawShellMouseMove(dx, dy)
            },
            onMouseDragStart = { button ->
                val bit = buttonToHidMask(button)
                if (bit != 0) {
                    val combinedMask: Int
                    synchronized(stateLock) {
                        if (!useUhidMouse) return@RawTouchShellReader
                        touchZoneMouseButtonsMask = touchZoneMouseButtonsMask or bit
                        combinedMask = controllerMouseButtonsMask or touchZoneMouseButtonsMask
                    }
                    inputExecutor.execute {
                        sendMouseReportOnIo(combinedMask, 0, 0, 0)
                    }
                    val btnLabel = if (button == MotionEvent.BUTTON_SECONDARY) "kanan" else "kiri"
                    Logger.log("Mouse", "UHID Mouse (/dev/input): drag $btnLabel mulai")
                }
            },
            onMouseDragEnd = { button, totalDx, totalDy, isCancel ->
                val bit = buttonToHidMask(button)
                if (bit != 0) {
                    val combinedMask: Int
                    synchronized(stateLock) {
                        touchZoneMouseButtonsMask = touchZoneMouseButtonsMask and bit.inv()
                        combinedMask = controllerMouseButtonsMask or touchZoneMouseButtonsMask
                    }
                    inputExecutor.execute {
                        sendMouseReportOnIo(combinedMask, 0, 0, 0)
                    }
                    val btnLabel = if (button == MotionEvent.BUTTON_SECONDARY) "kanan" else "kiri"
                    Logger.log(
                        "Mouse",
                        "UHID Mouse (/dev/input): drag $btnLabel selesai (${totalDx.toInt()},${totalDy.toInt()})" +
                            if (isCancel) " [CANCEL]" else ""
                    )
                }
            },
            onMouseClick = { button ->
                dispatchRawTouchClick(button)
            },
            onMouseWheel = { vScroll ->
                sendMouseWheel(vScroll)
            },
            onUnexpectedStop = { reason ->
                ControllerStateController.setRawTouchMouseActive(false)
                Logger.log(
                    "Controller",
                    "Pembaca /dev/input berhenti ($reason); memakai TouchZone -> UHID Mouse."
                )
            }
        )
        rawTouchShellReader = reader
        val started = reader.start(
            screenWidth = cfg.width,
            screenHeight = cfg.height,
            rotation = cfg.rotation,
            sensitivity = cfg.sensitivity,
            clickMode = cfg.clickMode,
            routingActive = cfg.routingActive,
            excludedRects = cfg.excludedRects
        )
        if (started) {
            ControllerStateController.setRawTouchMouseActive(true)
            Logger.log(
                "Controller",
                "Jalur geseran /dev/input aktif via Shizuku shell | ${reader.getStatusSummary()}"
            )
        } else {
            rawTouchShellReader = null
            ControllerStateController.setRawTouchMouseActive(false)
            Logger.log(
                "Controller",
                "Jalur /dev/input shell tidak tersedia (${reader.getLastError()}); memakai TouchZone -> UHID Mouse."
            )
        }
    }

    private fun stopRawTouchShellReaderOnIo() {
        val reader = rawTouchShellReader ?: return
        rawTouchShellReader = null
        reader.stop()
    }

    private fun enqueueRawShellMouseMove(dx: Int, dy: Int) {
        if (dx == 0 && dy == 0) return
        val shouldSchedule: Boolean
        synchronized(stateLock) {
            if (!useUhidMouse) return
            pendingRawShellDx += dx
            pendingRawShellDy += dy
            shouldSchedule = !rawShellFlushScheduled
            if (shouldSchedule) {
                rawShellFlushScheduled = true
            }
        }
        if (shouldSchedule) {
            inputExecutor.execute(flushRawShellMoveRunnable)
        }
    }

    private fun flushRawShellMouseMoveOnIo() {
        val stepX: Int
        val stepY: Int
        val buttonsMask: Int
        synchronized(stateLock) {
            rawShellFlushScheduled = false
            if (!useUhidMouse) {
                pendingRawShellDx = 0
                pendingRawShellDy = 0
                return
            }
            stepX = pendingRawShellDx
            stepY = pendingRawShellDy
            pendingRawShellDx = 0
            pendingRawShellDy = 0
            buttonsMask = controllerMouseButtonsMask or touchZoneMouseButtonsMask
        }
        if (stepX != 0 || stepY != 0) {
            sendMouseReportOnIo(buttonsMask, stepX, stepY, 0)
        }
    }

    private fun dispatchRawTouchClick(button: Int) {
        if (!useUhidMouse) return
        if (PointerService.triggerUhidMouseClickFromRawTouch(button)) {
            return
        }
        scope.launch(ioDispatcher) {
            if (sendTouchMouseButtonBlocking(button, true)) {
                delay(32L)
                sendTouchMouseButtonBlocking(button, false)
            }
        }
    }

    private fun logInputDevicesDiagnostics(bound: IControllerUhidService?) {
        val updatedDiag = if (bound != null) {
            try {
                bound.mouseDebugInfo
            } catch (t: Throwable) {
                "err:${t.message}"
            }
        } else {
            hidShellFallback.getStatusSummary()
        }
        val ids = try {
            InputDevice.getDeviceIds()
        } catch (t: Throwable) {
            Logger.log("Controller", "Gagal membaca InputDevice.getDeviceIds(): ${t.message}")
            return
        }

        var foundUhidMouse = false
        for (id in ids) {
            val dev = InputDevice.getDevice(id) ?: continue
            val isMouseSource = (dev.sources and InputDevice.SOURCE_MOUSE) == InputDevice.SOURCE_MOUSE
            val isMouseDev = (dev.name == "PointerTest Controller Mouse") ||
                (dev.vendorId == 0x1234 && dev.productId == 0x5679)
            if (isMouseDev && isMouseSource) {
                foundUhidMouse = true
                break
            }
        }

        Logger.log(
            "Controller",
            "InputDevice check (total=${ids.size}): mouseUhidTerdaftar=${if (foundUhidMouse) "ya" else "TIDAK"} | $updatedDiag"
        )
    }
}

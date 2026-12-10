package com.sanny.pointertest

import android.graphics.Rect
import android.system.Os
import android.view.Surface
import rikka.shizuku.Shizuku
import java.io.BufferedReader
import java.io.InputStreamReader
import java.lang.reflect.InvocationTargetException
import java.nio.charset.StandardCharsets
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Pembaca /dev/input/event* melalui proses shell Shizuku (/system/bin/cat) sebagai cadangan
 * saat ControllerUhidUserService gagal/timeout dan mouse berjalan via /system/bin/hid.
 */
class RawTouchShellReader(
    private val onRelativeMove: (dx: Int, dy: Int) -> Unit,
    private val onMouseDragStart: (button: Int) -> Unit,
    private val onMouseDragEnd: (button: Int, totalDx: Float, totalDy: Float, isCancel: Boolean) -> Unit,
    private val onMouseClick: (button: Int) -> Unit,
    private val onMouseWheel: (vScroll: Float) -> Unit,
    private val onUnexpectedStop: (reason: String) -> Unit
) {

    private val lock = Any()
    private var process: Process? = null
    private var stdoutThread: Thread? = null
    private var stderrThread: Thread? = null
    private var waiterThread: Thread? = null
    private var processor: RawTouchGestureProcessor? = null
    private var activeDeviceInfo: TouchInputDeviceInfo? = null

    private val hasExited = AtomicBoolean(false)
    private val exitLogged = AtomicBoolean(false)
    private val stoppingIntentionally = AtomicBoolean(false)
    private val exitCodeHolder = AtomicInteger(Int.MIN_VALUE)
    private val stderrLines = Collections.synchronizedList(mutableListOf<String>())

    @Volatile
    private var lastErrorMessage: String = ""

    @Volatile
    private var lastStderrLine: String = ""

    fun start(
        screenWidth: Int,
        screenHeight: Int,
        rotation: Int,
        sensitivity: Float,
        clickMode: ClickMode,
        routingActive: Boolean,
        excludedRects: List<Rect>
    ): Boolean {
        stop()
        hasExited.set(false)
        exitLogged.set(false)
        stoppingIntentionally.set(false)
        exitCodeHolder.set(Int.MIN_VALUE)
        stderrLines.clear()
        lastErrorMessage = ""
        lastStderrLine = ""

        val (geteventExit, geteventOut) = EventInjector.executeShellCommand("/system/bin/getevent -p")
        if (geteventOut.startsWith("Exception:")) {
            lastErrorMessage = "getevent -p gagal: $geteventOut"
            Logger.log("RawTouch", lastErrorMessage)
            return false
        }

        val (deviceInfo, diag) = TouchInputDeviceDiscovery.parseGeteventOutput(geteventOut)
        if (deviceInfo == null) {
            lastErrorMessage = "Gagal menemukan touchscreen (getevent exit=$geteventExit): $diag"
            Logger.log("RawTouch", lastErrorMessage)
            return false
        }

        Logger.log("RawTouch", "Touchscreen ditemukan: $diag")

        val is64Bit = try {
            Os.uname().machine.contains("64")
        } catch (_: Throwable) {
            android.os.Process.is64Bit()
        }

        val procInstance = RawTouchGestureProcessor(
            deviceInfo = deviceInfo,
            is64Bit = is64Bit,
            onRelativeMove = onRelativeMove,
            onMouseDragStart = onMouseDragStart,
            onMouseDragEnd = onMouseDragEnd,
            onMouseClick = onMouseClick,
            onMouseWheel = onMouseWheel
        ).apply {
            updateConfig(
                screenWidth = screenWidth,
                screenHeight = screenHeight,
                rotation = rotation,
                sensitivity = sensitivity,
                clickMode = clickMode,
                routingActive = routingActive,
                excludedRects = excludedRects
            )
        }

        val cmd = arrayOf("/system/bin/cat", deviceInfo.path)
        Logger.log("RawTouch", "Membuka /dev/input via Shizuku: ${cmd.joinToString(" ")} (is64Bit=$is64Bit)")

        val proc: Process = try {
            val newProcessMethod = Shizuku::class.java.getDeclaredMethod(
                "newProcess",
                Array<String>::class.java,
                Array<String>::class.java,
                String::class.java
            ).apply {
                isAccessible = true
            }
            newProcessMethod.invoke(null, cmd, null, null) as Process
        } catch (t: Throwable) {
            val actual = (t as? InvocationTargetException)?.targetException ?: t
            lastErrorMessage = "Gagal memulai proses baca ${deviceInfo.path}: ${actual.javaClass.simpleName} - ${actual.message}"
            Logger.log("RawTouch", lastErrorMessage)
            procInstance.shutdown()
            return false
        }

        val errThread = startStderrReader(proc)
        val outThread = startStdoutReader(proc, procInstance)
        val waitThread = startExitWaiter(proc, outThread, errThread)

        synchronized(lock) {
            process = proc
            processor = procInstance
            activeDeviceInfo = deviceInfo
            stdoutThread = outThread
            stderrThread = errThread
            waiterThread = waitThread
        }

        try {
            Thread.sleep(150L)
        } catch (_: InterruptedException) {}

        val alive = !hasExited.get() && isProcessAliveSafe(proc)
        if (!alive) {
            try {
                waitThread.join(600L)
            } catch (_: InterruptedException) {}
            val code = if (exitCodeHolder.get() != Int.MIN_VALUE) {
                exitCodeHolder.get()
            } else {
                try {
                    proc.waitFor()
                } catch (_: Throwable) {
                    -1
                }
            }
            try {
                errThread.join(200L)
            } catch (_: InterruptedException) {}

            val errMsg = formatStderr()
            lastErrorMessage = "Gagal buka ${deviceInfo.path} | exitCode=$code | stderr=$errMsg"
            exitLogged.set(true)
            Logger.log("RawTouch", lastErrorMessage)
            stop()
            return false
        }

        Logger.log("RawTouch", "Pembaca /dev/input aktif: ${deviceInfo.summary}")
        return true
    }

    fun updateConfig(
        screenWidth: Int,
        screenHeight: Int,
        rotation: Int,
        sensitivity: Float,
        clickMode: ClickMode,
        routingActive: Boolean,
        excludedRects: List<Rect>
    ) {
        val procObj = synchronized(lock) { processor } ?: return
        procObj.updateConfig(
            screenWidth = screenWidth,
            screenHeight = screenHeight,
            rotation = rotation,
            sensitivity = sensitivity,
            clickMode = clickMode,
            routingActive = routingActive,
            excludedRects = excludedRects
        )
    }

    fun getLastError(): String = lastErrorMessage

    fun getStatusSummary(): String {
        val proc = synchronized(lock) { process }
        val procObj = synchronized(lock) { processor }
        val dev = synchronized(lock) { activeDeviceInfo }
        val alive = proc != null && !hasExited.get() && isProcessAliveSafe(proc)
        return "rawShellAlive=$alive | dev=${dev?.path ?: "none"} | packets=${procObj?.totalPackets ?: 0L} | " +
            "moves=${procObj?.totalMoveDispatched ?: 0L} | lastErr=${lastErrorMessage.ifBlank { "none" }}"
    }

    fun stop() {
        stoppingIntentionally.set(true)
        val proc: Process?
        val procObj: RawTouchGestureProcessor?
        val outThread: Thread?
        val errThread: Thread?
        val waitThread: Thread?
        synchronized(lock) {
            proc = process
            procObj = processor
            outThread = stdoutThread
            errThread = stderrThread
            waitThread = waiterThread
            process = null
            processor = null
            activeDeviceInfo = null
            stdoutThread = null
            stderrThread = null
            waiterThread = null
        }

        procObj?.shutdown()

        if (proc != null) {
            if (!hasExited.get() && isProcessAliveSafe(proc)) {
                try {
                    proc.destroy()
                } catch (_: Throwable) {}
                try {
                    waitThread?.join(350L)
                } catch (_: InterruptedException) {}
            }
            val code = if (exitCodeHolder.get() != Int.MIN_VALUE) {
                exitCodeHolder.get()
            } else {
                try {
                    proc.waitFor()
                } catch (_: Throwable) {
                    -1
                }
            }
            try {
                outThread?.join(150L)
                errThread?.join(150L)
            } catch (_: InterruptedException) {}

            if (exitLogged.compareAndSet(false, true)) {
                Logger.log("RawTouch", "Pembaca /dev/input ditutup | exitCode=$code | stderr=${formatStderr()}")
            }
        }
    }

    private fun startStdoutReader(proc: Process, procObj: RawTouchGestureProcessor): Thread {
        return Thread({
            val buf = ByteArray(4096)
            try {
                val stream = proc.inputStream
                while (true) {
                    val n = stream.read(buf)
                    if (n <= 0) break
                    procObj.feedBytes(buf, n)
                }
            } catch (_: Throwable) {}
        }, "RawTouchShellStdout").apply {
            isDaemon = true
            start()
        }
    }

    private fun startStderrReader(proc: Process): Thread {
        return Thread({
            try {
                BufferedReader(InputStreamReader(proc.errorStream, StandardCharsets.UTF_8)).use { reader ->
                    while (true) {
                        val line = reader.readLine() ?: break
                        val trimmed = line.trim()
                        if (trimmed.isNotEmpty()) {
                            stderrLines.add(trimmed)
                            lastStderrLine = trimmed
                            Logger.log("RawTouch", "STDERR: $trimmed")
                        }
                    }
                }
            } catch (_: Throwable) {}
        }, "RawTouchShellStderr").apply {
            isDaemon = true
            start()
        }
    }

    private fun startExitWaiter(
        proc: Process,
        outThread: Thread,
        errThread: Thread
    ): Thread {
        return Thread({
            val code = try {
                proc.waitFor()
            } catch (_: Throwable) {
                -1
            }
            exitCodeHolder.set(code)
            hasExited.set(true)
            try {
                outThread.join(200L)
                errThread.join(200L)
            } catch (_: InterruptedException) {}

            if (!stoppingIntentionally.get() && exitLogged.compareAndSet(false, true)) {
                val reason = "Pembaca /dev/input berhenti mendadak | exitCode=$code | stderr=${formatStderr()}"
                lastErrorMessage = reason
                Logger.log("RawTouch", reason)
                onUnexpectedStop(reason)
            }
        }, "RawTouchShellWaiter").apply {
            isDaemon = true
            start()
        }
    }

    private fun isProcessAliveSafe(proc: Process): Boolean {
        return try {
            proc.isAlive
        } catch (_: Throwable) {
            false
        }
    }

    private fun formatStderr(): String {
        val snap = synchronized(stderrLines) { stderrLines.toList() }
        return if (snap.isNotEmpty()) snap.joinToString(" | ") else lastStderrLine.ifBlank { "none" }
    }
}

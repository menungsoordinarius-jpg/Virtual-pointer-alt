package com.sanny.pointertest

import android.os.SystemClock
import android.view.InputDevice
import rikka.shizuku.Shizuku
import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.InputStreamReader
import java.lang.reflect.InvocationTargetException
import java.nio.charset.StandardCharsets
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.roundToInt

/**
 * Cadangan mouse virtual UHID tanpa UserService menggunakan /system/bin/hid melalui proses shell Shizuku.
 */
class HidShellMouseFallback {

    companion object {
        private const val DEVICE_ID = 1
        private const val VENDOR_ID = 0x1234
        private const val PRODUCT_ID = 0x5679
        private const val DEVICE_NAME = "PointerTest Controller Mouse"
        private const val REGISTER_WAIT_MS = 400L
        private const val REGISTER_POLL_STEP_MS = 25L
    }

    private val lock = Any()
    private var process: Process? = null
    private var outputStream: BufferedOutputStream? = null
    private var stdoutThread: Thread? = null
    private var stderrThread: Thread? = null
    private var waiterThread: Thread? = null

    private val hasExited = AtomicBoolean(false)
    private val exitLogged = AtomicBoolean(false)
    private val exitCodeHolder = AtomicInteger(Int.MIN_VALUE)
    private val stdoutLines = Collections.synchronizedList(mutableListOf<String>())
    private val stderrLines = Collections.synchronizedList(mutableListOf<String>())

    @Volatile
    private var readyForReportsAtMs: Long = 0L

    @Volatile
    private var lastStdoutLine: String = ""

    @Volatile
    private var lastStderrLine: String = ""

    @Volatile
    private var reportOkCount: Long = 0L

    @Volatile
    private var reportFailCount: Long = 0L

    private var remainderX: Float = 0f
    private var remainderY: Float = 0f
    private var remainderWheel: Float = 0f
    private var lastSentButtonsMask: Int = 0

    fun isAlive(): Boolean {
        val proc = synchronized(lock) { process } ?: return false
        return !hasExited.get() && isProcessAliveSafe(proc)
    }

    fun start(descriptor: ByteArray): Boolean {
        stop()
        hasExited.set(false)
        exitLogged.set(false)
        exitCodeHolder.set(Int.MIN_VALUE)
        stdoutLines.clear()
        stderrLines.clear()
        lastStdoutLine = ""
        lastStderrLine = ""
        reportOkCount = 0L
        reportFailCount = 0L
        synchronized(lock) {
            remainderX = 0f
            remainderY = 0f
            remainderWheel = 0f
            lastSentButtonsMask = 0
        }

        val command = arrayListOf("/system/bin/hid", "-")
        Logger.log("HidShell", "Perintah dijalankan: ${command.joinToString(" ")}")

        val proc: Process = try {
            val newProcessMethod = Shizuku::class.java.getDeclaredMethod(
                "newProcess",
                Array<String>::class.java,
                Array<String>::class.java,
                String::class.java
            ).apply {
                isAccessible = true
            }
            newProcessMethod.invoke(
                null,
                command.toTypedArray(),
                null,
                null
            ) as Process
        } catch (t: Throwable) {
            val actual = (t as? InvocationTargetException)?.targetException ?: t
            Logger.log(
                "HidShell",
                "Gagal memulai proses /system/bin/hid: ${actual.javaClass.simpleName} - ${actual.message}"
            )
            return false
        }

        val out = BufferedOutputStream(proc.outputStream)
        val outThread = startStreamReaderThread(proc, isError = false)
        val errThread = startStreamReaderThread(proc, isError = true)
        val waitThread = startExitWaiterThread(proc, outThread, errThread)

        synchronized(lock) {
            process = proc
            outputStream = out
            stdoutThread = outThread
            stderrThread = errThread
            waiterThread = waitThread
        }

        val descriptorCsv = descriptor.joinToString(",") { (it.toInt() and 0xFF).toString() }
        val registerJson =
            "{\"id\":$DEVICE_ID,\"command\":\"register\",\"name\":\"$DEVICE_NAME\"," +
                "\"vid\":$VENDOR_ID,\"pid\":$PRODUCT_ID,\"bus\":\"usb\",\"descriptor\":[$descriptorCsv]}\n"

        try {
            out.write(registerJson.toByteArray(StandardCharsets.UTF_8))
            out.flush()
            Logger.log(
                "HidShell",
                "JSON register dikirim (id=$DEVICE_ID, name=$DEVICE_NAME, vid=0x${VENDOR_ID.toString(16)}, pid=0x${PRODUCT_ID.toString(16)}, bus=usb, descriptor=${descriptor.size} byte)."
            )
        } catch (t: Throwable) {
            Logger.log(
                "HidShell",
                "Gagal menulis JSON register ke /system/bin/hid: ${t.javaClass.simpleName} - ${t.message}"
            )
            stop()
            return false
        }

        val deadlineMs = SystemClock.uptimeMillis() + REGISTER_WAIT_MS
        while (SystemClock.uptimeMillis() < deadlineMs) {
            if (hasExited.get() || !isProcessAliveSafe(proc)) break
            try {
                Thread.sleep(REGISTER_POLL_STEP_MS)
            } catch (_: InterruptedException) {
                break
            }
            if (isVirtualMouseInputDevicePresent()) {
                break
            }
        }

        val alive = !hasExited.get() && isProcessAliveSafe(proc)
        if (!alive) {
            try {
                waitThread.join(1000L)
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
                outThread.join(250L)
                errThread.join(250L)
            } catch (_: InterruptedException) {}

            val outMsg = formatLines(stdoutLines, lastStdoutLine)
            val errMsg = formatLines(stderrLines, lastStderrLine)
            exitLogged.set(true)
            Logger.log(
                "HidShell",
                "Cadangan /system/bin/hid berhenti dini | exitCode=$code | stdout=$outMsg | stderr=$errMsg"
            )
            stop()
            return false
        }

        val outMsg = formatLines(stdoutLines, lastStdoutLine)
        val errMsg = formatLines(stderrLines, lastStderrLine)
        Logger.log(
            "HidShell",
            "Cadangan /system/bin/hid aktif (stdin terbuka | stdout=$outMsg | stderr=$errMsg)."
        )
        logVirtualMouseInputDeviceCheck()
        return true
    }

    fun sendRelativeReport(buttonsMask: Int, dx: Float, dy: Float, wheel: Float = 0f): Boolean {
        val stepX: Int
        val stepY: Int
        val stepWheel: Int
        val mask = buttonsMask and 0x07
        val shouldSkip: Boolean
        synchronized(lock) {
            remainderX += dx
            remainderY += dy
            remainderWheel += wheel
            stepX = remainderX.roundToInt()
            stepY = remainderY.roundToInt()
            stepWheel = remainderWheel.roundToInt()
            remainderX -= stepX
            remainderY -= stepY
            remainderWheel -= stepWheel
            shouldSkip = (stepX == 0 && stepY == 0 && stepWheel == 0 && mask == lastSentButtonsMask)
        }
        if (shouldSkip) return true
        return sendReport(mask, stepX, stepY, stepWheel)
    }

    fun sendReport(
        buttonsMask: Int,
        dx: Int,
        dy: Int,
        wheel: Int,
        force: Boolean = false
    ): Boolean {
        val out = synchronized(lock) { outputStream }
        val proc = synchronized(lock) { process }
        if (out == null || proc == null || hasExited.get() || !isProcessAliveSafe(proc)) {
            reportFailCount++
            Logger.log(
                "HidShell",
                "Gagal kirim report ke /system/bin/hid: proses tidak aktif (lastErr=${lastStderrLine.ifBlank { "none" }})"
            )
            return false
        }

        val mask = buttonsMask and 0x07
        if (!force && dx == 0 && dy == 0 && wheel == 0 && mask == lastSentButtonsMask) {
            return true
        }

        return try {
            val batch = StringBuilder(96)
            var remX = dx
            var remY = dy
            var remWheel = wheel
            var first = true

            while (first || remX != 0 || remY != 0 || remWheel != 0) {
                first = false
                val stepX = remX.coerceIn(-127, 127)
                val stepY = remY.coerceIn(-127, 127)
                val stepWheel = remWheel.coerceIn(-127, 127)
                remX -= stepX
                remY -= stepY
                remWheel -= stepWheel

                val b1 = stepX.toByte().toInt() and 0xFF
                val b2 = stepY.toByte().toInt() and 0xFF
                val b3 = stepWheel.toByte().toInt() and 0xFF

                batch.append("{\"id\":").append(DEVICE_ID)
                    .append(",\"command\":\"report\",\"report\":[")
                    .append(mask).append(',').append(b1).append(',').append(b2).append(',').append(b3)
                    .append("]}\n")
            }

            val payload = batch.toString().toByteArray(StandardCharsets.UTF_8)
            synchronized(lock) {
                val activeOut = outputStream ?: throw IllegalStateException("OutputStream ditutup")
                activeOut.write(payload)
                activeOut.flush()
                lastSentButtonsMask = mask
            }
            reportOkCount++
            true
        } catch (t: Throwable) {
            reportFailCount++
            Logger.log(
                "HidShell",
                "Gagal menulis report mouse ke /system/bin/hid: ${t.javaClass.simpleName} - ${t.message} | stderr=${lastStderrLine.ifBlank { "none" }}"
            )
            false
        }
    }

    fun getStatusSummary(): String {
        val proc = synchronized(lock) { process }
        val alive = proc != null && !hasExited.get() && isProcessAliveSafe(proc)
        return "hidShellAlive=$alive | sentOk=$reportOkCount | sentFail=$reportFailCount | lastErr=${lastStderrLine.ifBlank { "none" }}"
    }

    fun stop() {
        val proc: Process?
        val out: BufferedOutputStream?
        val outThread: Thread?
        val errThread: Thread?
        val waitThread: Thread?
        synchronized(lock) {
            proc = process
            out = outputStream
            outThread = stdoutThread
            errThread = stderrThread
            waitThread = waiterThread
            process = null
            outputStream = null
            stdoutThread = null
            stderrThread = null
            waiterThread = null
            remainderX = 0f
            remainderY = 0f
            remainderWheel = 0f
            lastSentButtonsMask = 0
        }

        if (out != null) {
            try {
                if (proc != null && !hasExited.get() && isProcessAliveSafe(proc)) {
                    val zeroJson = "{\"id\":$DEVICE_ID,\"command\":\"report\",\"report\":[0,0,0,0]}\n"
                    out.write(zeroJson.toByteArray(StandardCharsets.UTF_8))
                    out.flush()
                }
            } catch (_: Throwable) {}
            try {
                out.close()
            } catch (_: Throwable) {}
        }

        if (proc != null) {
            try {
                waitThread?.join(250L)
            } catch (_: InterruptedException) {}

            if (!hasExited.get() && isProcessAliveSafe(proc)) {
                try {
                    proc.destroy()
                } catch (_: Throwable) {}
                try {
                    waitThread?.join(400L)
                } catch (_: InterruptedException) {}
            }

            val exitCode = if (exitCodeHolder.get() != Int.MIN_VALUE) {
                exitCodeHolder.get()
            } else {
                try {
                    proc.waitFor()
                } catch (_: Throwable) {
                    -1
                }
            }

            try {
                outThread?.join(200L)
                errThread?.join(200L)
            } catch (_: InterruptedException) {}

            if (exitLogged.compareAndSet(false, true)) {
                Logger.log(
                    "HidShell",
                    "Proses /system/bin/hid ditutup | exitCode=$exitCode | stdout=${formatLines(stdoutLines, lastStdoutLine)} | stderr=${formatLines(stderrLines, lastStderrLine)}"
                )
            }
        }
    }

    private fun startStreamReaderThread(proc: Process, isError: Boolean): Thread {
        val stream = if (isError) proc.errorStream else proc.inputStream
        val threadName = if (isError) "HidShellStderr" else "HidShellStdout"
        val label = if (isError) "STDERR" else "STDOUT"
        return Thread({
            try {
                BufferedReader(InputStreamReader(stream, StandardCharsets.UTF_8)).use { reader ->
                    while (true) {
                        val line = reader.readLine() ?: break
                        val trimmed = line.trim()
                        if (trimmed.isNotEmpty()) {
                            if (isError) {
                                stderrLines.add(trimmed)
                                lastStderrLine = trimmed
                            } else {
                                stdoutLines.add(trimmed)
                                lastStdoutLine = trimmed
                            }
                            Logger.log("HidShell", "$label: $trimmed")
                        }
                    }
                }
            } catch (_: Throwable) {}
        }, threadName).apply {
            isDaemon = true
            start()
        }
    }

    private fun startExitWaiterThread(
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
                outThread.join(250L)
                errThread.join(250L)
            } catch (_: InterruptedException) {}
            if (exitLogged.compareAndSet(false, true)) {
                Logger.log(
                    "HidShell",
                    "Proses /system/bin/hid selesai | exitCode=$code | stdout=${formatLines(stdoutLines, lastStdoutLine)} | stderr=${formatLines(stderrLines, lastStderrLine)}"
                )
            }
        }, "HidShellWaiter").apply {
            isDaemon = true
            start()
        }
    }

    private fun isVirtualMouseInputDevicePresent(): Boolean {
        return try {
            val ids = InputDevice.getDeviceIds()
            for (id in ids) {
                val dev = InputDevice.getDevice(id) ?: continue
                val isTarget = dev.name == DEVICE_NAME ||
                    (dev.vendorId == VENDOR_ID && dev.productId == PRODUCT_ID)
                val isMouse = (dev.sources and InputDevice.SOURCE_MOUSE) == InputDevice.SOURCE_MOUSE
                if (isTarget && isMouse) return true
            }
            false
        } catch (_: Throwable) {
            false
        }
    }

    private fun logVirtualMouseInputDeviceCheck() {
        try {
            val ids = InputDevice.getDeviceIds()
            var foundVirtual = false
            val matches = mutableListOf<String>()
            val allMouseDevices = mutableListOf<String>()
            for (id in ids) {
                val dev = InputDevice.getDevice(id) ?: continue
                val name = dev.name ?: ""
                val isTarget = name == DEVICE_NAME ||
                    (dev.vendorId == VENDOR_ID && dev.productId == PRODUCT_ID)
                val isMouse = (dev.sources and InputDevice.SOURCE_MOUSE) == InputDevice.SOURCE_MOUSE
                if (isTarget) {
                    foundVirtual = true
                    matches.add(
                        "id=$id name=\"$name\" vid=0x${dev.vendorId.toString(16)} pid=0x${dev.productId.toString(16)} sources=0x${dev.sources.toString(16)}"
                    )
                } else if (isMouse) {
                    allMouseDevices.add("id=$id name=\"$name\" vid=0x${dev.vendorId.toString(16)} pid=0x${dev.productId.toString(16)}")
                }
            }
            Logger.log(
                "HidShell",
                "Cek InputDevice (/system/bin/hid): total=${ids.size} | mouseVirtualMuncul=$foundVirtual" +
                    (if (matches.isNotEmpty()) " | cocok=[${matches.joinToString("; ")}]" else "") +
                    (if (allMouseDevices.isNotEmpty()) " | mouseLain=[${allMouseDevices.joinToString("; ")}]" else "")
            )
        } catch (t: Throwable) {
            Logger.log("HidShell", "Gagal cek InputDevice: ${t.javaClass.simpleName} - ${t.message}")
        }
    }

    private fun isProcessAliveSafe(proc: Process): Boolean {
        return try {
            proc.isAlive
        } catch (_: Throwable) {
            false
        }
    }

    private fun formatLines(lines: List<String>, fallback: String): String {
        val snapshot = synchronized(lines) { lines.toList() }
        return if (snapshot.isNotEmpty()) {
            snapshot.joinToString(" | ")
        } else {
            fallback.ifBlank { "none" }
        }
    }
}

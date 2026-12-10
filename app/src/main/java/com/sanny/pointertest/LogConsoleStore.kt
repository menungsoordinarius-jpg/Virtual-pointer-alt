package com.sanny.pointertest

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger

/**
 * Penyimpanan buffer log terpusat agar log terus tertampung meskipun halaman Alat pengembang
 * sedang tidak tampil, dengan mekanisme batch & batas baris yang sama persis.
 */
object LogConsoleStore {
    const val LOG_MAX_LINES: Int = 20_000
    const val LOG_VISIBLE_LINES: Int = 200
    const val LOG_FLUSH_INTERVAL_MS: Long = 500L
    const val LOG_STATS_INTERVAL_MS: Long = 10_000L

    private val logBuffer = ArrayDeque<String>()
    private val pendingLogQueue = ConcurrentLinkedQueue<String>()
    private val pendingLogQueueCount = AtomicInteger(0)
    private val consoleMaxQueueSeen = AtomicInteger(0)

    @Volatile
    var isConsoleVisible: Boolean = false

    @Volatile
    var onClearedUiCallback: (() -> Unit)? = null

    @Volatile
    private var isInitialized: Boolean = false

    @Synchronized
    fun init() {
        if (isInitialized) return
        isInitialized = true
        val initialSnapshot = Logger.setEntryListener(
            onLine = { line ->
                enqueueLogLine(line)
            },
            onCleared = {
                pendingLogQueue.clear()
                pendingLogQueueCount.set(0)
                synchronized(this) {
                    logBuffer.clear()
                }
                onClearedUiCallback?.invoke()
            }
        )
        logBuffer.clear()
        for (line in initialSnapshot) {
            logBuffer.addLast(line)
            while (logBuffer.size > LOG_MAX_LINES) {
                logBuffer.removeFirst()
            }
        }
    }

    private fun enqueueLogLine(line: String) {
        pendingLogQueue.add(line)
        val qSize = pendingLogQueueCount.incrementAndGet()
        while (true) {
            val prev = consoleMaxQueueSeen.get()
            if (qSize <= prev || consoleMaxQueueSeen.compareAndSet(prev, qSize)) break
        }
        if (!isConsoleVisible && qSize > LOG_MAX_LINES) {
            if (pendingLogQueue.poll() != null) {
                pendingLogQueueCount.decrementAndGet()
            }
        }
    }

    @Synchronized
    fun drainPendingLogsToBuffer(): Int {
        val snapshotSize = pendingLogQueueCount.get()
        if (snapshotSize > 0) {
            while (true) {
                val prev = consoleMaxQueueSeen.get()
                if (snapshotSize <= prev || consoleMaxQueueSeen.compareAndSet(prev, snapshotSize)) break
            }
        }
        var drained = 0
        while (true) {
            val line = pendingLogQueue.poll() ?: break
            pendingLogQueueCount.decrementAndGet()
            drained++
            logBuffer.addLast(line)
            while (logBuffer.size > LOG_MAX_LINES) {
                logBuffer.removeFirst()
            }
        }
        return drained
    }

    @Synchronized
    fun buildVisibleLogText(): String {
        val size = logBuffer.size
        if (size == 0) return ""
        val startIdx = (size - LOG_VISIBLE_LINES).coerceAtLeast(0)
        val sb = StringBuilder()
        for (i in startIdx until size) {
            if (i > startIdx) sb.append('\n')
            sb.append(logBuffer[i])
        }
        return sb.toString()
    }

    @Synchronized
    fun buildFullLogText(): String {
        if (logBuffer.isEmpty()) return ""
        val sb = StringBuilder()
        for (i in 0 until logBuffer.size) {
            if (i > 0) sb.append('\n')
            sb.append(logBuffer[i])
        }
        return sb.toString()
    }

    @Synchronized
    fun bufferSize(): Int = logBuffer.size

    fun consumeMaxQueueSeen(): Int {
        return maxOf(consoleMaxQueueSeen.getAndSet(0), pendingLogQueueCount.get())
    }

    @Synchronized
    fun clearAll() {
        pendingLogQueue.clear()
        pendingLogQueueCount.set(0)
        logBuffer.clear()
        Logger.clear()
    }
}

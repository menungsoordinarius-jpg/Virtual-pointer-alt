package com.sanny.pointertest

import android.os.Handler
import android.os.Looper
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object Logger {
    private val mainHandler: Handler? by lazy {
        try {
            val looper = Looper.getMainLooper()
            if (looper != null) Handler(looper) else null
        } catch (_: Throwable) {
            null
        }
    }

    private val timeFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.getDefault())
    private val logEntries = ArrayDeque<String>()
    private var listener: ((List<String>) -> Unit)? = null
    private var entryListener: ((String) -> Unit)? = null
    private var clearedListener: (() -> Unit)? = null

    @Synchronized
    fun log(tag: String, message: String) {
        val timestamp = timeFormat.format(Date())
        val sourceFile = resolveCallerFileName()
        val entry = "[$timestamp] [$sourceFile] [$tag] $message"
        logEntries.addLast(entry)
        while (logEntries.size > MainActivity.logMaxLines) {
            logEntries.removeFirst()
        }
        entryListener?.invoke(entry)
        val activeListListener = listener
        if (activeListListener != null) {
            val copy = logEntries.toList()
            val handler = mainHandler
            if (handler != null) {
                handler.post {
                    activeListListener.invoke(copy)
                }
            } else {
                activeListListener.invoke(copy)
            }
        }
    }

    private fun resolveCallerFileName(): String {
        val loggerClassName = Logger::class.java.name
        val stack = Throwable().stackTrace
        for (element in stack) {
            val className = element.className
            if (className == loggerClassName || className.startsWith("$loggerClassName$")) {
                continue
            }
            val fileName = element.fileName
            if (!fileName.isNullOrBlank() && fileName != "Logger.kt") {
                return fileName.substringAfterLast('/').substringAfterLast('\\')
            }
            val simpleClass = className.substringAfterLast('.').substringBefore('$')
            if (simpleClass.isNotBlank() && simpleClass != "Logger") {
                return "$simpleClass.kt"
            }
        }
        return "Unknown.kt"
    }

    @Synchronized
    fun getLogs(): String {
        return logEntries.joinToString("\n")
    }

    @Synchronized
    fun clear() {
        logEntries.clear()
        clearedListener?.invoke()
        val activeListListener = listener
        if (activeListListener != null) {
            val handler = mainHandler
            if (handler != null) {
                handler.post {
                    activeListListener.invoke(emptyList())
                }
            } else {
                activeListListener.invoke(emptyList())
            }
        }
    }

    @Synchronized
    fun setEntryListener(onLine: ((String) -> Unit)?, onCleared: (() -> Unit)?): List<String> {
        entryListener = onLine
        clearedListener = onCleared
        return logEntries.toList()
    }

    @Synchronized
    fun setListener(callback: ((List<String>) -> Unit)?) {
        listener = callback
        if (callback == null) return
        val copy = logEntries.toList()
        val handler = mainHandler
        if (handler != null) {
            handler.post {
                listener?.invoke(copy)
            }
        } else {
            listener?.invoke(copy)
        }
    }
}

package com.sanny.pointertest

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.MotionEvent
import android.view.Surface
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.AppCompatTextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import com.sanny.pointertest.databinding.ActivityDeveloperToolsBinding
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

class DeveloperToolsActivity : AppCompatActivity() {

    private lateinit var binding: ActivityDeveloperToolsBinding
    private var countdownJob: Job? = null

    private val logConsoleHandler = Handler(Looper.getMainLooper())
    private var isLogFlushScheduled = false
    private var isLogStatsScheduled = false
    private var consoleFlushCount = 0
    private var consoleFlushTotalNs = 0L
    private var consoleFlushMaxNs = 0L

    private val overlayPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        if (OverlayManager.canDrawOverlays(this)) {
            Logger.log("Overlay", "Izin overlay berhasil diberikan.")
            Toast.makeText(this, "Izin overlay aktif", Toast.LENGTH_SHORT).show()
        } else {
            Logger.log("Overlay", "Izin overlay ditolak oleh pengguna.")
            Toast.makeText(this, "Izin overlay belum aktif", Toast.LENGTH_SHORT).show()
        }
    }

    private val logFlushRunnable = object : Runnable {
        override fun run() {
            isLogFlushScheduled = false
            if (!LogConsoleStore.isConsoleVisible || isDestroyed || isFinishing) return
            flushLogQueueToConsole(forceRefresh = false)
            if (LogConsoleStore.isConsoleVisible) {
                scheduleNextLogFlush()
            }
        }
    }

    private val logStatsRunnable = object : Runnable {
        override fun run() {
            isLogStatsScheduled = false
            if (!LogConsoleStore.isConsoleVisible || isDestroyed || isFinishing) return
            val flushes = consoleFlushCount
            val avgMs = if (flushes > 0) (consoleFlushTotalNs / 1_000_000.0) / flushes else 0.0
            val maxMs = if (flushes > 0) consoleFlushMaxNs / 1_000_000.0 else 0.0
            val bufferLines = LogConsoleStore.bufferSize()
            val maxQueue = LogConsoleStore.consumeMaxQueueSeen()

            consoleFlushCount = 0
            consoleFlushTotalNs = 0L
            consoleFlushMaxNs = 0L

            Logger.log(
                "LogConsole",
                String.format(
                    Locale.US,
                    "flush=%d | %.2f/%.2f ms | barisBuffer=%d | antreanMaks=%d",
                    flushes,
                    avgMs,
                    maxMs,
                    bufferLines,
                    maxQueue
                )
            )
            if (LogConsoleStore.isConsoleVisible) {
                scheduleNextLogStats()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        LogConsoleStore.init()
        WindowCompat.setDecorFitsSystemWindows(window, false)
        binding = ActivityDeveloperToolsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        applySystemBarsAppearanceAndInsets()
        setupToolbar()
        applyLogConsoleHeight()
        setupDeviceInfo()
        setupCoordinateInputs()
        setupLogConsole()
        setupTestButtons()
        setupOverlayCallback()
    }

    override fun onStart() {
        super.onStart()
        LogConsoleStore.isConsoleVisible = true
        flushLogQueueToConsole(forceRefresh = true)
        scheduleNextLogFlush()
        scheduleNextLogStats()
    }

    override fun onResume() {
        super.onResume()
        updateOverlayButtonText()
    }

    override fun onStop() {
        LogConsoleStore.isConsoleVisible = false
        cancelLogConsoleCallbacks()
        LogConsoleStore.drainPendingLogsToBuffer()
        super.onStop()
    }

    override fun onDestroy() {
        super.onDestroy()
        LogConsoleStore.isConsoleVisible = false
        LogConsoleStore.onClearedUiCallback = null
        cancelLogConsoleCallbacks()
        countdownJob?.cancel()
        OverlayManager.onOverlayStateChanged = null
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyLogConsoleHeight()
    }

    private fun applySystemBarsAppearanceAndInsets() {
        val isNight = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = !isNight
            isAppearanceLightNavigationBars = !isNight
        }

        val appBarBaseTop = binding.devAppBarLayout.paddingTop
        val scrollBaseLeft = binding.devScrollView.paddingLeft
        val scrollBaseRight = binding.devScrollView.paddingRight
        val scrollBaseBottom = binding.devScrollView.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(binding.devRootCoordinator) { _, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            binding.devAppBarLayout.setPadding(bars.left, appBarBaseTop + bars.top, bars.right, 0)
            binding.devScrollView.setPadding(
                scrollBaseLeft + bars.left,
                binding.devScrollView.paddingTop,
                scrollBaseRight + bars.right,
                scrollBaseBottom + bars.bottom
            )
            insets
        }
    }

    private fun setupToolbar() {
        binding.devToolbar.setNavigationOnClickListener {
            finish()
        }
    }

    private fun applyLogConsoleHeight() {
        val dm = resources.displayMetrics
        val minPx = (300 * dm.density).toInt()
        val maxPx = (dm.heightPixels * 0.6f).toInt()
        val desiredPx = (dm.heightPixels * 0.45f).toInt()
        val finalHeightPx = if (maxPx >= minPx) {
            desiredPx.coerceIn(minPx, maxPx)
        } else {
            minPx
        }
        val lp = binding.scrollLog.layoutParams
        if (lp != null && lp.height != finalHeightPx) {
            lp.height = finalHeightPx
            binding.scrollLog.layoutParams = lp
        }
    }

    // ==========================================
    // Device Info & Coordinate Setup
    // ==========================================

    private fun setupDeviceInfo() {
        val dm = resources.displayMetrics
        val widthPx = dm.widthPixels
        val heightPx = dm.heightPixels
        val density = dm.density
        val densityDpi = dm.densityDpi
        val widthDp = (widthPx / density).toInt()
        val heightDp = (heightPx / density).toInt()

        val rotation = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            display?.rotation ?: Surface.ROTATION_0
        } else {
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.rotation
        }
        val rotationStr = when (rotation) {
            Surface.ROTATION_0 -> "0° (Tegak)"
            Surface.ROTATION_90 -> "90° (Lanskap)"
            Surface.ROTATION_180 -> "180°"
            Surface.ROTATION_270 -> "270° (Lanskap Terbalik)"
            else -> "$rotation"
        }

        val androidVersion = "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})"
        val deviceModel = "${Build.MANUFACTURER} ${Build.MODEL}"

        val infoText = "Layar: ${widthPx}x${heightPx} px (${widthDp}x${heightDp} dp)\n" +
            "Density: ${densityDpi} dpi (x$density) | Rotasi: $rotationStr\n" +
            "Perangkat: $deviceModel | $androidVersion"

        binding.tvDeviceInfo.text = infoText
        Logger.log("DeviceInfo", "Ukuran Layar: ${widthPx}x${heightPx} px | Density: ${densityDpi} dpi | Rotasi: $rotationStr")
        Logger.log("DeviceInfo", "Sistem: $androidVersion | Perangkat: $deviceModel")
    }

    private fun setupCoordinateInputs() {
        val dm = resources.displayMetrics
        val centerX = dm.widthPixels / 2
        val centerY = dm.heightPixels / 2

        binding.etCoordX.setText(centerX.toString())
        binding.etCoordY.setText(centerY.toString())

        binding.btnResetCenter.setOnClickListener {
            val metrics = resources.displayMetrics
            binding.etCoordX.setText((metrics.widthPixels / 2).toString())
            binding.etCoordY.setText((metrics.heightPixels / 2).toString())
            Toast.makeText(
                this,
                "Koordinat direset ke tengah (${metrics.widthPixels / 2}, ${metrics.heightPixels / 2})",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private fun getTargetCoordinates(): Pair<Float, Float>? {
        val xStr = binding.etCoordX.text.toString().trim()
        val yStr = binding.etCoordY.text.toString().trim()
        val x = xStr.toFloatOrNull()
        val y = yStr.toFloatOrNull()
        if (x == null || y == null) {
            Toast.makeText(this, "Koordinat X atau Y tidak valid!", Toast.LENGTH_SHORT).show()
            return null
        }
        return Pair(x, y)
    }

    // ==========================================
    // Countdown & Test Buttons
    // ==========================================

    private fun setupTestButtons() {
        binding.btnCancelCountdown.setOnClickListener {
            cancelCountdown("Dibatalkan pengguna")
        }

        binding.btnTestHover.setOnClickListener {
            val coords = getTargetCoordinates() ?: return@setOnClickListener
            startCountdown("Hover Mouse (400px)") {
                executeMouseHover(coords.first, coords.second)
            }
        }

        binding.btnTestLeftClick.setOnClickListener {
            val coords = getTargetCoordinates() ?: return@setOnClickListener
            startCountdown("Klik Kiri Mouse") {
                executeMouseLeftClick(coords.first, coords.second)
            }
        }

        binding.btnTestRightClick.setOnClickListener {
            val coords = getTargetCoordinates() ?: return@setOnClickListener
            startCountdown("Klik Kanan Mouse") {
                executeMouseRightClick(coords.first, coords.second)
            }
        }

        binding.btnTestScrollUp.setOnClickListener {
            val coords = getTargetCoordinates() ?: return@setOnClickListener
            startCountdown("Scroll Mouse Ke Atas (+)") {
                executeMouseScroll(coords.first, coords.second, 1.0f)
            }
        }

        binding.btnTestScrollDown.setOnClickListener {
            val coords = getTargetCoordinates() ?: return@setOnClickListener
            startCountdown("Scroll Mouse Ke Bawah (-)") {
                executeMouseScroll(coords.first, coords.second, -1.0f)
            }
        }

        binding.btnTestTouchTap.setOnClickListener {
            val coords = getTargetCoordinates() ?: return@setOnClickListener
            startCountdown("Tap Jari Touchscreen") {
                executeTouchTap(coords.first, coords.second)
            }
        }

        binding.btnTestTouchLongPress.setOnClickListener {
            val coords = getTargetCoordinates() ?: return@setOnClickListener
            startCountdown("Long Press Jari (600ms)") {
                executeTouchLongPress(coords.first, coords.second)
            }
        }

        binding.btnTestOverlay.setOnClickListener {
            toggleOverlay()
        }

        binding.btnVariantA.setOnClickListener {
            val coords = getTargetCoordinates() ?: return@setOnClickListener
            startCountdown("Klik kiri varian A") {
                executeVariantA(coords.first, coords.second)
            }
        }

        binding.btnVariantB.setOnClickListener {
            val coords = getTargetCoordinates() ?: return@setOnClickListener
            startCountdown("Klik kiri varian B") {
                executeVariantB(coords.first, coords.second)
            }
        }

        binding.btnVariantC.setOnClickListener {
            val coords = getTargetCoordinates() ?: return@setOnClickListener
            startCountdown("Klik kiri varian C") {
                executeVariantC(coords.first, coords.second)
            }
        }

        binding.btnVariantD.setOnClickListener {
            val coords = getTargetCoordinates() ?: return@setOnClickListener
            startCountdown("Klik kiri varian D") {
                executeVariantD(coords.first, coords.second)
            }
        }

        binding.btnVariantE.setOnClickListener {
            val coords = getTargetCoordinates() ?: return@setOnClickListener
            startCountdown("Klik kiri varian E") {
                executeVariantE(coords.first, coords.second)
            }
        }
    }

    private fun startCountdown(testName: String, action: suspend () -> Unit) {
        countdownJob?.cancel()

        binding.cardCountdown.visibility = View.VISIBLE
        Logger.log("Countdown", "Memulai hitung mundur 5 detik untuk: $testName")

        countdownJob = lifecycleScope.launch {
            try {
                for (sec in 5 downTo 1) {
                    binding.tvCountdown.text = "Menyuntik [$testName] dalam $sec detik... Beralih ke aplikasi target!"
                    Toast.makeText(
                        applicationContext,
                        "PointerTest: [$testName] dalam $sec detik...",
                        Toast.LENGTH_SHORT
                    ).show()
                    delay(1000L)
                }

                binding.tvCountdown.text = "Menyuntikkan [$testName] sekarang!"
                Toast.makeText(applicationContext, "PointerTest: Menyuntikkan [$testName] sekarang!", Toast.LENGTH_SHORT).show()
                delay(200L)

                binding.cardCountdown.visibility = View.GONE
                Logger.log("TestExec", "Mengeksekusi suntikan: $testName")

                withContext(Dispatchers.IO) {
                    action()
                }

                Toast.makeText(applicationContext, "PointerTest: Selesai [$testName]", Toast.LENGTH_SHORT).show()
            } catch (e: CancellationException) {
                Logger.log("Countdown", "Hitung mundur [$testName] dibatalkan.")
            } catch (t: Throwable) {
                Logger.log("TestExec", "Error eksekusi [$testName]: ${t.message}")
            } finally {
                binding.cardCountdown.visibility = View.GONE
            }
        }
    }

    private fun cancelCountdown(reason: String) {
        countdownJob?.cancel()
        binding.cardCountdown.visibility = View.GONE
        Logger.log("Countdown", "Hitung mundur dihentikan: $reason")
        Toast.makeText(this, "Hitung mundur dibatalkan", Toast.LENGTH_SHORT).show()
    }

    // ==========================================
    // Test Implementations
    // ==========================================

    private suspend fun executeMouseHover(startX: Float, startY: Float) {
        val totalDistance = 400f
        val durationMs = 2000L
        val steps = 80
        val stepInterval = durationMs / steps
        val stepDx = totalDistance / steps

        Logger.log("Hover", "Mulai hover mouse dari ($startX, $startY) sejauh +400px selama 2 detik")

        val enterEvent = EventInjector.createMouseHoverEvent(MotionEvent.ACTION_HOVER_ENTER, startX, startY)
        EventInjector.injectEvent(enterEvent)
        enterEvent.recycle()

        for (i in 0..steps) {
            val curX = startX + (i * stepDx)
            val moveEvent = EventInjector.createMouseHoverEvent(MotionEvent.ACTION_HOVER_MOVE, curX, startY)
            val result = EventInjector.injectEvent(moveEvent)
            moveEvent.recycle()
            if (!result.success && i == 0) {
                Logger.log("Hover", "Gagal pada suntikan pertama hover: ${result.details}")
            }
            delay(stepInterval)
        }

        val exitEvent = EventInjector.createMouseHoverEvent(MotionEvent.ACTION_HOVER_EXIT, startX + totalDistance, startY)
        EventInjector.injectEvent(exitEvent)
        exitEvent.recycle()

        Logger.log("Hover", "Selesai hover mouse sejauh 400px (${steps} frame)")
    }

    private suspend fun executeMouseLeftClick(x: Float, y: Float) {
        Logger.log("LeftClick", "Menyuntik klik kiri mouse di ($x, $y)")

        val downTime = android.os.SystemClock.uptimeMillis()
        val downEvent = EventInjector.createMouseButtonEvent(
            action = MotionEvent.ACTION_DOWN,
            x = x,
            y = y,
            buttonState = MotionEvent.BUTTON_PRIMARY,
            actionButton = MotionEvent.BUTTON_PRIMARY,
            downTime = downTime,
            eventTime = downTime
        )
        val resDown = EventInjector.injectEvent(downEvent)
        downEvent.recycle()

        delay(60L)

        val upTime = android.os.SystemClock.uptimeMillis()
        val upEvent = EventInjector.createMouseButtonEvent(
            action = MotionEvent.ACTION_UP,
            x = x,
            y = y,
            buttonState = 0,
            actionButton = 0,
            downTime = downTime,
            eventTime = upTime
        )
        val resUp = EventInjector.injectEvent(upEvent)
        upEvent.recycle()

        Logger.log("LeftClick", "Hasil Klik Kiri: Down=${resDown.success}, Up=${resUp.success}")
    }

    private suspend fun executeVariantA(x: Float, y: Float) {
        Logger.log("VarianA", "=== Tes Klik Kiri Varian A (Tanpa setActionButton) ===")
        val downTime = android.os.SystemClock.uptimeMillis()

        val downEvent = EventInjector.createMouseVariantA(
            action = MotionEvent.ACTION_DOWN,
            x = x,
            y = y,
            buttonState = MotionEvent.BUTTON_PRIMARY,
            downTime = downTime,
            eventTime = downTime
        )
        val resDown = EventInjector.injectEvent(downEvent)
        downEvent.recycle()
        Logger.log(
            "VarianA",
            "ACTION_DOWN: ${if (resDown.success) "DITERIMA (true)" else "DITOLAK (false)"} | ${resDown.details}"
        )

        delay(60L)

        val upTime = android.os.SystemClock.uptimeMillis()
        val upEvent = EventInjector.createMouseVariantA(
            action = MotionEvent.ACTION_UP,
            x = x,
            y = y,
            buttonState = 0,
            downTime = downTime,
            eventTime = upTime
        )
        val resUp = EventInjector.injectEvent(upEvent)
        upEvent.recycle()
        Logger.log(
            "VarianA",
            "ACTION_UP: ${if (resUp.success) "DITERIMA (true)" else "DITOLAK (false)"} | ${resUp.details}"
        )
    }

    private suspend fun executeVariantB(x: Float, y: Float) {
        Logger.log("VarianB", "=== Tes Klik Kiri Varian B (HOVER_MOVE -> HOVER_EXIT -> Jeda 50ms -> DOWN/UP) ===")

        val hoverMoveEvent = EventInjector.createMouseHoverEvent(MotionEvent.ACTION_HOVER_MOVE, x, y)
        val resHoverMove = EventInjector.injectEvent(hoverMoveEvent)
        hoverMoveEvent.recycle()
        Logger.log(
            "VarianB",
            "ACTION_HOVER_MOVE: ${if (resHoverMove.success) "DITERIMA (true)" else "DITOLAK (false)"} | ${resHoverMove.details}"
        )

        val hoverExitEvent = EventInjector.createMouseHoverEvent(MotionEvent.ACTION_HOVER_EXIT, x, y)
        val resHoverExit = EventInjector.injectEvent(hoverExitEvent)
        hoverExitEvent.recycle()
        Logger.log(
            "VarianB",
            "ACTION_HOVER_EXIT: ${if (resHoverExit.success) "DITERIMA (true)" else "DITOLAK (false)"} | ${resHoverExit.details}"
        )

        delay(50L)

        val downTime = android.os.SystemClock.uptimeMillis()
        val downEvent = EventInjector.createMouseVariantA(
            action = MotionEvent.ACTION_DOWN,
            x = x,
            y = y,
            buttonState = MotionEvent.BUTTON_PRIMARY,
            downTime = downTime,
            eventTime = downTime
        )
        val resDown = EventInjector.injectEvent(downEvent)
        downEvent.recycle()
        Logger.log(
            "VarianB",
            "ACTION_DOWN: ${if (resDown.success) "DITERIMA (true)" else "DITOLAK (false)"} | ${resDown.details}"
        )

        delay(60L)

        val upTime = android.os.SystemClock.uptimeMillis()
        val upEvent = EventInjector.createMouseVariantA(
            action = MotionEvent.ACTION_UP,
            x = x,
            y = y,
            buttonState = 0,
            downTime = downTime,
            eventTime = upTime
        )
        val resUp = EventInjector.injectEvent(upEvent)
        upEvent.recycle()
        Logger.log(
            "VarianB",
            "ACTION_UP: ${if (resUp.success) "DITERIMA (true)" else "DITOLAK (false)"} | ${resUp.details}"
        )
    }

    private suspend fun executeVariantC(x: Float, y: Float) {
        Logger.log("VarianC", "=== Tes Klik Kiri Varian C (deviceId = -1 Virtual) ===")
        val downTime = android.os.SystemClock.uptimeMillis()

        val downEvent = EventInjector.createMouseButtonEvent(
            action = MotionEvent.ACTION_DOWN,
            x = x,
            y = y,
            buttonState = MotionEvent.BUTTON_PRIMARY,
            actionButton = MotionEvent.BUTTON_PRIMARY,
            deviceId = -1,
            downTime = downTime,
            eventTime = downTime
        )
        val resDown = EventInjector.injectEvent(downEvent)
        downEvent.recycle()
        Logger.log(
            "VarianC",
            "ACTION_DOWN (deviceId=-1): ${if (resDown.success) "DITERIMA (true)" else "DITOLAK (false)"} | ${resDown.details}"
        )

        delay(60L)

        val upTime = android.os.SystemClock.uptimeMillis()
        val upEvent = EventInjector.createMouseButtonEvent(
            action = MotionEvent.ACTION_UP,
            x = x,
            y = y,
            buttonState = 0,
            actionButton = 0,
            deviceId = -1,
            downTime = downTime,
            eventTime = upTime
        )
        val resUp = EventInjector.injectEvent(upEvent)
        upEvent.recycle()
        Logger.log(
            "VarianC",
            "ACTION_UP (deviceId=-1): ${if (resUp.success) "DITERIMA (true)" else "DITOLAK (false)"} | ${resUp.details}"
        )
    }

    private suspend fun executeVariantD(x: Float, y: Float) {
        Logger.log("VarianD", "=== Tes Klik Kiri Varian D (setDisplayId(0) via Reflection) ===")
        val downTime = android.os.SystemClock.uptimeMillis()

        val downEvent = EventInjector.createMouseButtonEvent(
            action = MotionEvent.ACTION_DOWN,
            x = x,
            y = y,
            buttonState = MotionEvent.BUTTON_PRIMARY,
            actionButton = MotionEvent.BUTTON_PRIMARY,
            downTime = downTime,
            eventTime = downTime
        )
        val downSetDisplay = EventInjector.setDisplayId(downEvent, 0)
        Logger.log("VarianD", "Refleksi setDisplayId(0) pada DOWN: berhasil=$downSetDisplay")

        val resDown = EventInjector.injectEvent(downEvent)
        downEvent.recycle()
        Logger.log(
            "VarianD",
            "ACTION_DOWN (displayId=0): ${if (resDown.success) "DITERIMA (true)" else "DITOLAK (false)"} | ${resDown.details}"
        )

        delay(60L)

        val upTime = android.os.SystemClock.uptimeMillis()
        val upEvent = EventInjector.createMouseButtonEvent(
            action = MotionEvent.ACTION_UP,
            x = x,
            y = y,
            buttonState = 0,
            actionButton = 0,
            downTime = downTime,
            eventTime = upTime
        )
        val upSetDisplay = EventInjector.setDisplayId(upEvent, 0)
        Logger.log("VarianD", "Refleksi setDisplayId(0) pada UP: berhasil=$upSetDisplay")

        val resUp = EventInjector.injectEvent(upEvent)
        upEvent.recycle()
        Logger.log(
            "VarianD",
            "ACTION_UP (displayId=0): ${if (resUp.success) "DITERIMA (true)" else "DITOLAK (false)"} | ${resUp.details}"
        )
    }

    private fun executeVariantE(x: Float, y: Float) {
        Logger.log("VarianE", "=== Tes Klik Kiri Varian E (Perintah Shell via Shizuku) ===")
        val cmd = "input mouse tap ${x.toInt()} ${y.toInt()}"
        Logger.log("VarianE", "Menjalankan perintah: '$cmd'")

        val (exitCode, output) = EventInjector.executeShellCommand(cmd)
        Logger.log("VarianE", "Hasil Eksekusi: Exit Code = $exitCode")
        Logger.log("VarianE", "Output:\n$output")
    }

    private suspend fun executeMouseRightClick(x: Float, y: Float) {
        Logger.log("RightClick", "Menyuntik klik kanan mouse di ($x, $y)")

        val downTime = android.os.SystemClock.uptimeMillis()

        val downEvent = EventInjector.createMouseButtonEvent(
            action = MotionEvent.ACTION_DOWN,
            x = x,
            y = y,
            buttonState = MotionEvent.BUTTON_SECONDARY,
            actionButton = MotionEvent.BUTTON_SECONDARY,
            downTime = downTime,
            eventTime = downTime
        )
        EventInjector.injectEvent(downEvent)
        downEvent.recycle()

        val pressEvent = EventInjector.createMouseButtonEvent(
            action = MotionEvent.ACTION_BUTTON_PRESS,
            x = x,
            y = y,
            buttonState = MotionEvent.BUTTON_SECONDARY,
            actionButton = MotionEvent.BUTTON_SECONDARY,
            downTime = downTime,
            eventTime = downTime + 10
        )
        EventInjector.injectEvent(pressEvent)
        pressEvent.recycle()

        delay(60L)

        val upTime = android.os.SystemClock.uptimeMillis()

        val releaseEvent = EventInjector.createMouseButtonEvent(
            action = MotionEvent.ACTION_BUTTON_RELEASE,
            x = x,
            y = y,
            buttonState = 0,
            actionButton = MotionEvent.BUTTON_SECONDARY,
            downTime = downTime,
            eventTime = upTime - 5
        )
        EventInjector.injectEvent(releaseEvent)
        releaseEvent.recycle()

        val upEvent = EventInjector.createMouseButtonEvent(
            action = MotionEvent.ACTION_UP,
            x = x,
            y = y,
            buttonState = 0,
            actionButton = 0,
            downTime = downTime,
            eventTime = upTime
        )
        val resUp = EventInjector.injectEvent(upEvent)
        upEvent.recycle()

        Logger.log("RightClick", "Hasil Klik Kanan lengkap selesai: Up=${resUp.success}")
    }

    private fun executeMouseScroll(x: Float, y: Float, scrollValue: Float) {
        Logger.log("Scroll", "Menyuntik scroll mouse di ($x, $y) dengan nilai AXIS_VSCROLL = $scrollValue")
        val scrollEvent = EventInjector.createMouseScrollEvent(x, y, scrollValue)
        val res = EventInjector.injectEvent(scrollEvent)
        scrollEvent.recycle()
        Logger.log("Scroll", "Hasil Scroll (VScroll=$scrollValue): ${res.details}")
    }

    private suspend fun executeTouchTap(x: Float, y: Float) {
        Logger.log("TouchTap", "Menyuntik tap jari di ($x, $y)")

        val downTime = android.os.SystemClock.uptimeMillis()
        val downEvent = EventInjector.createTouchEvent(MotionEvent.ACTION_DOWN, x, y, downTime, downTime)
        val resDown = EventInjector.injectEvent(downEvent)
        downEvent.recycle()

        delay(60L)

        val upTime = android.os.SystemClock.uptimeMillis()
        val upEvent = EventInjector.createTouchEvent(MotionEvent.ACTION_UP, x, y, downTime, upTime)
        val resUp = EventInjector.injectEvent(upEvent)
        upEvent.recycle()

        Logger.log("TouchTap", "Hasil Tap Jari: Down=${resDown.success}, Up=${resUp.success}")
    }

    private suspend fun executeTouchLongPress(x: Float, y: Float) {
        Logger.log("LongPress", "Menyuntik long press jari di ($x, $y) selama 600ms")

        val downTime = android.os.SystemClock.uptimeMillis()
        val downEvent = EventInjector.createTouchEvent(MotionEvent.ACTION_DOWN, x, y, downTime, downTime)
        val resDown = EventInjector.injectEvent(downEvent)
        downEvent.recycle()

        delay(600L)

        val upTime = android.os.SystemClock.uptimeMillis()
        val upEvent = EventInjector.createTouchEvent(MotionEvent.ACTION_UP, x, y, downTime, upTime)
        val resUp = EventInjector.injectEvent(upEvent)
        upEvent.recycle()

        Logger.log("LongPress", "Hasil Long Press Jari: Down=${resDown.success}, Up=${resUp.success}")
    }

    private fun toggleOverlay() {
        if (OverlayManager.isOverlayShowing) {
            OverlayManager.hideOverlay()
            updateOverlayButtonText()
            Toast.makeText(this, "Overlay ditutup", Toast.LENGTH_SHORT).show()
        } else {
            if (!OverlayManager.canDrawOverlays(this)) {
                Logger.log("Overlay", "Membuka halaman pengaturan izin tampil di atas aplikasi lain...")
                Toast.makeText(this, "Mohon berikan izin 'Tampil di atas aplikasi lain'", Toast.LENGTH_LONG).show()
                val intent = Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
                overlayPermissionLauncher.launch(intent)
            } else {
                OverlayManager.showOverlay(this)
                updateOverlayButtonText()
                Toast.makeText(this, "Overlay aktif! Sentuhan & IME akan dicatat.", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun setupOverlayCallback() {
        OverlayManager.onOverlayStateChanged = {
            runOnUiThread {
                updateOverlayButtonText()
            }
        }
    }

    private fun updateOverlayButtonText() {
        binding.btnTestOverlay.setText(
            if (OverlayManager.isOverlayShowing) {
                R.string.test_btn_overlay_hide
            } else {
                R.string.test_btn_overlay_show
            }
        )
    }

    // ==========================================
    // Log Console Setup
    // ==========================================

    private fun scheduleNextLogFlush() {
        if (!LogConsoleStore.isConsoleVisible || isLogFlushScheduled) return
        isLogFlushScheduled = true
        logConsoleHandler.postDelayed(logFlushRunnable, LogConsoleStore.LOG_FLUSH_INTERVAL_MS)
    }

    private fun scheduleNextLogStats() {
        if (!LogConsoleStore.isConsoleVisible || isLogStatsScheduled) return
        isLogStatsScheduled = true
        logConsoleHandler.postDelayed(logStatsRunnable, LogConsoleStore.LOG_STATS_INTERVAL_MS)
    }

    private fun cancelLogConsoleCallbacks() {
        isLogFlushScheduled = false
        isLogStatsScheduled = false
        logConsoleHandler.removeCallbacks(logFlushRunnable)
        logConsoleHandler.removeCallbacks(logStatsRunnable)
    }

    private fun isScrollViewAtBottom(): Boolean {
        val scrollView = binding.scrollLog
        if (scrollView.childCount == 0) return true
        val child = scrollView.getChildAt(0)
        val diff = child.bottom - (scrollView.height + scrollView.scrollY)
        return diff <= 24
    }

    private fun scrollConsoleToBottomOnly() {
        val scrollView = binding.scrollLog
        if (scrollView.childCount == 0) return
        val child = scrollView.getChildAt(0)
        val maxScrollY = (child.height - scrollView.height + scrollView.paddingBottom).coerceAtLeast(0)
        scrollView.scrollTo(0, maxScrollY)
    }

    private fun flushLogQueueToConsole(forceRefresh: Boolean) {
        val drained = LogConsoleStore.drainPendingLogsToBuffer()
        if (!LogConsoleStore.isConsoleVisible) return
        if (drained == 0 && !forceRefresh) return

        val wasAtBottom = isScrollViewAtBottom()
        val startNs = System.nanoTime()
        binding.tvLogContent.text = LogConsoleStore.buildVisibleLogText()
        if (wasAtBottom) {
            binding.scrollLog.post {
                if (LogConsoleStore.isConsoleVisible && !isDestroyed && !isFinishing) {
                    scrollConsoleToBottomOnly()
                }
            }
        }
        val elapsedNs = (System.nanoTime() - startNs).coerceAtLeast(0L)
        consoleFlushCount++
        consoleFlushTotalNs += elapsedNs
        if (elapsedNs > consoleFlushMaxNs) {
            consoleFlushMaxNs = elapsedNs
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupLogConsole() {
        (binding.tvLogContent as? AppCompatTextView)?.isEmojiCompatEnabled = false

        // Pisahkan scroll konsol dari scroll halaman agar tidak saling menarik atau melompat
        binding.scrollLog.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                    view.parent?.requestDisallowInterceptTouchEvent(true)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    view.parent?.requestDisallowInterceptTouchEvent(false)
                }
            }
            false
        }

        LogConsoleStore.onClearedUiCallback = {
            logConsoleHandler.post {
                if (LogConsoleStore.isConsoleVisible && !isDestroyed && !isFinishing) {
                    binding.tvLogContent.text = ""
                }
            }
        }

        binding.btnCopyLog.setOnClickListener {
            LogConsoleStore.drainPendingLogsToBuffer()
            val logs = LogConsoleStore.buildFullLogText()
            if (logs.isBlank()) {
                Toast.makeText(this, "Log masih kosong", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clip = ClipData.newPlainText("PointerTest_Logs", logs)
            clipboard.setPrimaryClip(clip)
            Toast.makeText(this, "Log berhasil disalin ke papan klip!", Toast.LENGTH_SHORT).show()
            Logger.log("Console", "Semua baris log berhasil disalin ke clipboard.")
        }

        binding.btnClearLog.setOnClickListener {
            LogConsoleStore.clearAll()
            binding.tvLogContent.text = ""
            Toast.makeText(this, "Log dibersihkan", Toast.LENGTH_SHORT).show()
        }
    }
}

package com.sanny.pointertest

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.TextUtils
import android.widget.SeekBar
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import com.sanny.pointertest.databinding.ActivityMainBinding
import kotlinx.coroutines.launch
import rikka.shizuku.Shizuku
import java.util.Locale
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_START_POINTER_FROM_TILE = "com.sanny.pointertest.EXTRA_START_POINTER_FROM_TILE"
        const val logMaxLines: Int = LogConsoleStore.LOG_MAX_LINES
        const val logVisibleLines: Int = LogConsoleStore.LOG_VISIBLE_LINES
        const val logFlushIntervalMs: Long = LogConsoleStore.LOG_FLUSH_INTERVAL_MS
        const val logStatsIntervalMs: Long = LogConsoleStore.LOG_STATS_INTERVAL_MS
    }

    private lateinit var binding: ActivityMainBinding
    private val SHIZUKU_REQ_CODE = 1001
    private var isUpdatingHoverRealtimeSwitch = false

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

    private enum class PendingStartTarget {
        NONE,
        POINTER,
        CONTROLLER_ON,
        CONTROLLER_EDIT
    }

    private var pendingStartTarget: PendingStartTarget = PendingStartTarget.NONE

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { isGranted ->
        val target = pendingStartTarget
        pendingStartTarget = PendingStartTarget.NONE
        Logger.log("Notification", "Izin POST_NOTIFICATIONS: ${if (isGranted) "Diberikan" else "Ditolak"}")
        if (isGranted) {
            when (target) {
                PendingStartTarget.CONTROLLER_ON -> ControllerService.turnControllerOn(this)
                PendingStartTarget.CONTROLLER_EDIT -> ControllerService.enterEditMode(this)
                else -> startPointerServiceInternal()
            }
        } else {
            Toast.makeText(this, "Izin notifikasi diperlukan untuk menjalankan foreground service", Toast.LENGTH_LONG).show()
        }
    }

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        Logger.log("Shizuku", "OnBinderReceivedListener terpanggil")
        updateShizukuStatus()
        UhidSessionManager.ensureStartedIfRequested()
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        Logger.log("Shizuku", "OnBinderDeadListener: Shizuku service mati")
        EventInjector.reset()
        UhidSessionManager.handleShizukuDead()
        updateShizukuStatus()
    }

    private val permissionResultListener =
        Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
            if (requestCode == SHIZUKU_REQ_CODE) {
                val granted = grantResult == PackageManager.PERMISSION_GRANTED
                Logger.log("Shizuku", "Hasil izin Shizuku: ${if (granted) "DIBERIKAN" else "DITOLAK"}")
                updateShizukuStatus()
                if (granted) {
                    UhidSessionManager.ensureStartedIfRequested()
                }
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        LogConsoleStore.init()
        WindowCompat.setDecorFitsSystemWindows(window, false)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        applySystemBarsAppearanceAndInsets()
        binding.tvAppVersion.text = "v${BuildConfig.VERSION_NAME}"
        BackendSelector.init(this)
        UhidSessionManager.init(applicationContext)
        ControllerConfigStore.ensureLoaded(this)

        setupShizukuListeners()
        setupPointerServiceControls()

        observePointerAndAccessibilityState()
        updateShizukuStatus()
        handleTileStartIntentIfNeeded(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleTileStartIntentIfNeeded(intent)
    }

    private fun handleTileStartIntentIfNeeded(launchIntent: Intent?) {
        if (launchIntent == null) return
        val fromHistory = (launchIntent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0
        if (!fromHistory && launchIntent.getBooleanExtra(EXTRA_START_POINTER_FROM_TILE, false)) {
            launchIntent.removeExtra(EXTRA_START_POINTER_FROM_TILE)
            if (!PointerServiceController.isServiceRunning.value) {
                startPointer()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        updateShizukuStatus()
        updateAccessibilityStatus()
        updateHoverRealtimeSwitch(HoverRealtimeSettings.read(this))
        updateClickModeSelection(ClickModeSettings.read(this))
        updateCameraSensitivityUi(ControllerConfigStore.cameraSensitivity.value)
    }

    override fun onDestroy() {
        super.onDestroy()
        removeShizukuListeners()
    }

    private fun applySystemBarsAppearanceAndInsets() {
        val isNight = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = !isNight
            isAppearanceLightNavigationBars = !isNight
        }

        val appBarBaseTop = binding.appBarLayout.paddingTop
        val scrollBaseLeft = binding.mainScrollView.paddingLeft
        val scrollBaseRight = binding.mainScrollView.paddingRight
        val scrollBaseBottom = binding.mainScrollView.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(binding.rootCoordinator) { _, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            binding.appBarLayout.setPadding(bars.left, appBarBaseTop + bars.top, bars.right, 0)
            binding.mainScrollView.setPadding(
                scrollBaseLeft + bars.left,
                binding.mainScrollView.paddingTop,
                scrollBaseRight + bars.right,
                scrollBaseBottom + bars.bottom
            )
            insets
        }
    }

    // ==========================================
    // BAGIAN 1: Shizuku Listeners & Status
    // ==========================================

    private fun setupShizukuListeners() {
        try {
            Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
            Shizuku.addBinderDeadListener(binderDeadListener)
            Shizuku.addRequestPermissionResultListener(permissionResultListener)
        } catch (t: Throwable) {
            Logger.log("Shizuku", "Gagal mendaftarkan listener Shizuku: ${t.message}")
        }

        binding.btnRequestPermission.setOnClickListener {
            requestShizukuPermission()
        }

        binding.btnRefreshStatus.setOnClickListener {
            updateShizukuStatus()
            updateAccessibilityStatus()
            Toast.makeText(this, "Status diperbarui", Toast.LENGTH_SHORT).show()
        }
    }

    private fun removeShizukuListeners() {
        try {
            Shizuku.removeBinderReceivedListener(binderReceivedListener)
            Shizuku.removeBinderDeadListener(binderDeadListener)
            Shizuku.removeRequestPermissionResultListener(permissionResultListener)
        } catch (_: Throwable) {}
    }

    private fun updateShizukuStatus() {
        val isPingSuccess = try {
            Shizuku.pingBinder()
        } catch (_: Throwable) {
            false
        }

        if (isPingSuccess) {
            binding.tvShizukuRunning.text = "Berjalan (v${Shizuku.getVersion()})"
            binding.tvShizukuRunning.setBackgroundResource(R.drawable.bg_status_badge_green)
            binding.tvShizukuRunning.setTextColor(ContextCompat.getColor(this, R.color.oneui_chip_green_text))
        } else {
            binding.tvShizukuRunning.text = getString(R.string.status_not_running)
            binding.tvShizukuRunning.setBackgroundResource(R.drawable.bg_status_badge_red)
            binding.tvShizukuRunning.setTextColor(ContextCompat.getColor(this, R.color.oneui_chip_red_text))
        }

        val hasPermission = try {
            if (isPingSuccess) {
                Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
            } else {
                false
            }
        } catch (_: Throwable) {
            false
        }

        if (hasPermission) {
            binding.tvShizukuPermission.text = getString(R.string.status_permission_granted)
            binding.tvShizukuPermission.setBackgroundResource(R.drawable.bg_status_badge_green)
            binding.tvShizukuPermission.setTextColor(ContextCompat.getColor(this, R.color.oneui_chip_green_text))
            binding.btnRequestPermission.isEnabled = false
            binding.btnRequestPermission.text = getString(R.string.action_shizuku_permission_granted)
        } else {
            binding.tvShizukuPermission.text = getString(R.string.status_permission_denied)
            binding.tvShizukuPermission.setBackgroundResource(R.drawable.bg_status_badge_red)
            binding.tvShizukuPermission.setTextColor(ContextCompat.getColor(this, R.color.oneui_chip_red_text))
            binding.btnRequestPermission.isEnabled = isPingSuccess
            binding.btnRequestPermission.text = getString(R.string.action_request_shizuku_permission)
        }

        Logger.log(
            "Status",
            "Shizuku: ${if (isPingSuccess) "Berjalan" else "Mati"} | Izin: ${if (hasPermission) "Diberikan" else "Belum"}"
        )
        BackendSelector.evaluate()
        if (!PointerServiceController.isServiceRunning.value &&
            PointerModeController.mode.value == PointerMode.MOUSE &&
            !(isPingSuccess && hasPermission)
        ) {
            PointerModeController.forceReturnToNormalFromShizukuLoss()
        }
    }

    private fun requestShizukuPermission() {
        try {
            if (!Shizuku.pingBinder()) {
                Toast.makeText(this, "Layanan Shizuku tidak terdeteksi berjalan!", Toast.LENGTH_LONG).show()
                Logger.log("Shizuku", "Permintaan izin dibatalkan: Shizuku tidak berjalan.")
                return
            }

            Shizuku.requestPermission(SHIZUKU_REQ_CODE)
            Logger.log("Shizuku", "Meminta izin Shizuku (requestCode=$SHIZUKU_REQ_CODE)...")
        } catch (t: Throwable) {
            Logger.log("Shizuku", "Gagal meminta izin: ${t.message}")
            Toast.makeText(this, "Gagal meminta izin: ${t.message}", Toast.LENGTH_SHORT).show()
        }
    }

    // ==========================================
    // TAHAP 2: PointerService & Accessibility Setup
    // ==========================================

    private fun setupPointerServiceControls() {
        binding.btnTogglePointer.setOnClickListener {
            if (PointerServiceController.isServiceRunning.value) {
                stopPointer()
            } else {
                startPointer()
            }
        }

        binding.rowOpenAccessibility.setOnClickListener {
            try {
                val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                startActivity(intent)
                Logger.log("Main", "Membuka Pengaturan Aksesibilitas sistem.")
            } catch (e: Exception) {
                Toast.makeText(this, "Gagal membuka pengaturan aksesibilitas: ${e.message}", Toast.LENGTH_SHORT).show()
            }
        }

        binding.rowDeveloperTools.setOnClickListener {
            Logger.log("UI", "Alat pengembang dibuka")
            startActivity(Intent(this, DeveloperToolsActivity::class.java))
        }

        binding.btnCopyLogMain.setOnClickListener {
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
            Logger.log("Console", "Semua baris log berhasil disalin dari layar utama.")
        }

        binding.switchForceAccessibility.isChecked = BackendSelector.forceAccessibility.value
        binding.switchForceAccessibility.setOnCheckedChangeListener { _, isChecked ->
            BackendSelector.setForceAccessibility(this, isChecked)
        }

        updateModeSelection(PointerModeController.mode.value)
        binding.cardModeMouse.setOnClickListener {
            val accepted = PointerModeController.setMode(this, PointerMode.MOUSE)
            if (!accepted) {
                updateModeSelection(PointerModeController.mode.value)
            }
        }
        binding.cardModeNormal.setOnClickListener {
            PointerModeController.setMode(this, PointerMode.NORMAL)
        }

        updateHoverRealtimeSwitch(HoverRealtimeSettings.read(this))
        binding.switchHoverRealtime.setOnCheckedChangeListener { _, isChecked ->
            if (isUpdatingHoverRealtimeSwitch) return@setOnCheckedChangeListener
            HoverRealtimeSettings.set(this, isChecked)
        }

        updateClickModeSelection(ClickModeSettings.read(this))
        binding.cardClickModeBalanced.setOnClickListener {
            ClickModeSettings.set(this, ClickMode.SEIMBANG)
        }
        binding.cardClickModeFast.setOnClickListener {
            ClickModeSettings.set(this, ClickMode.CEPAT)
        }

        binding.btnToggleController.setOnClickListener {
            if (ControllerStateController.isControllerOn.value) {
                ControllerService.turnControllerOff(this)
            } else {
                startControllerAction(PendingStartTarget.CONTROLLER_ON)
            }
        }

        binding.btnEditController.setOnClickListener {
            if (ControllerStateController.isEditMode.value) {
                ControllerService.exitEditMode(this)
            } else {
                startControllerAction(PendingStartTarget.CONTROLLER_EDIT)
            }
        }

        updateCameraSensitivityUi(ControllerConfigStore.cameraSensitivity.value)
        binding.seekCameraSensitivity.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val sens = ControllerConfigStore.MIN_CAMERA_SENSITIVITY + progress * 0.1f
                binding.tvCameraSensitivityValue.text = String.format(
                    Locale.US,
                    getString(R.string.controller_camera_sensitivity_value),
                    sens
                )
                if (fromUser) {
                    ControllerConfigStore.setCameraSensitivity(this@MainActivity, sens)
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}

            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })
    }

    private fun startControllerAction(target: PendingStartTarget) {
        val isAccessibilityReady =
            KeyboardAccessibilityService.isConnected.value && KeyboardAccessibilityService.instance != null

        if (!isAccessibilityReady && !OverlayManager.canDrawOverlays(this)) {
            Toast.makeText(
                this,
                "Mohon berikan izin 'Tampil di atas aplikasi lain' terlebih dahulu",
                Toast.LENGTH_LONG
            ).show()
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            overlayPermissionLauncher.launch(intent)
            return
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                pendingStartTarget = target
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                return
            }
        }

        when (target) {
            PendingStartTarget.CONTROLLER_ON -> ControllerService.turnControllerOn(this)
            PendingStartTarget.CONTROLLER_EDIT -> ControllerService.enterEditMode(this)
            else -> Unit
        }
    }

    private fun startPointer() {
        val isAccessibilityReady =
            KeyboardAccessibilityService.isConnected.value && KeyboardAccessibilityService.instance != null

        // 1. Cek izin overlay (tidak dibutuhkan jika service aksesibilitas tersambung)
        if (!isAccessibilityReady && !OverlayManager.canDrawOverlays(this)) {
            Toast.makeText(
                this,
                "Mohon berikan izin 'Tampil di atas aplikasi lain' terlebih dahulu",
                Toast.LENGTH_LONG
            ).show()
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            overlayPermissionLauncher.launch(intent)
            return
        }

        // 2. Cek izin POST_NOTIFICATIONS untuk Android 13+
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                pendingStartTarget = PendingStartTarget.POINTER
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                return
            }
        }

        startPointerServiceInternal()
    }

    private fun startPointerServiceInternal() {
        try {
            val intent = Intent(this, PointerService::class.java)
            ContextCompat.startForegroundService(this, intent)
            Logger.log("Main", "Memulai PointerService...")
            Toast.makeText(this, "Pointer Service dimulai", Toast.LENGTH_SHORT).show()
        } catch (t: Throwable) {
            Logger.log("Main", "Gagal memulai PointerService: ${t.message}")
            Toast.makeText(this, "Gagal memulai pointer: ${t.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun stopPointer() {
        try {
            val intent = Intent(this, PointerService::class.java)
            stopService(intent)
            Logger.log("Main", "Menghentikan PointerService...")
            Toast.makeText(this, "Pointer Service dihentikan", Toast.LENGTH_SHORT).show()
        } catch (t: Throwable) {
            Logger.log("Main", "Gagal menghentikan PointerService: ${t.message}")
        }
    }

    private fun observePointerAndAccessibilityState() {
        lifecycleScope.launch {
            PointerServiceController.isServiceRunning.collect { isRunning ->
                if (isRunning) {
                    binding.tvPointerServiceStatus.text = getString(R.string.status_active_running)
                    binding.tvPointerServiceStatus.setBackgroundResource(R.drawable.bg_status_badge_green)
                    binding.tvPointerServiceStatus.setTextColor(
                        ContextCompat.getColor(this@MainActivity, R.color.oneui_chip_green_text)
                    )
                    binding.btnTogglePointer.text = getString(R.string.action_stop_pointer)
                } else {
                    binding.tvPointerServiceStatus.text = getString(R.string.status_not_active)
                    binding.tvPointerServiceStatus.setBackgroundResource(R.drawable.bg_status_badge_red)
                    binding.tvPointerServiceStatus.setTextColor(
                        ContextCompat.getColor(this@MainActivity, R.color.oneui_chip_red_text)
                    )
                    binding.btnTogglePointer.text = getString(R.string.action_start_pointer)
                }
            }
        }

        lifecycleScope.launch {
            KeyboardDetector.isServiceConnected.collect {
                updateAccessibilityStatus()
            }
        }

        lifecycleScope.launch {
            BackendSelector.activeBackend.collect { backend ->
                updateBackendStatusDisplay(backend)
            }
        }

        lifecycleScope.launch {
            ControllerStateController.isUhidMouseActive.collect {
                updateBackendStatusDisplay(BackendSelector.activeBackend.value)
            }
        }

        lifecycleScope.launch {
            UhidSessionManager.mouseRouteLabel.collect {
                updateBackendStatusDisplay(BackendSelector.activeBackend.value)
            }
        }

        lifecycleScope.launch {
            PointerService.windowTypeStatus.collect { statusText ->
                updateWindowTypeDisplay(statusText)
            }
        }

        lifecycleScope.launch {
            PointerModeController.mode.collect { mode ->
                updateModeSelection(mode)
                updateBackendStatusDisplay(BackendSelector.activeBackend.value)
            }
        }

        lifecycleScope.launch {
            HoverRealtimeSettings.hoverRealtime.collect { enabled ->
                updateHoverRealtimeSwitch(enabled)
            }
        }

        lifecycleScope.launch {
            ClickModeSettings.clickMode.collect { clickMode ->
                updateClickModeSelection(clickMode)
            }
        }

        lifecycleScope.launch {
            ControllerStateController.isControllerOn.collect {
                updateControllerUi()
            }
        }

        lifecycleScope.launch {
            ControllerStateController.isEditMode.collect {
                updateControllerUi()
            }
        }

        lifecycleScope.launch {
            ControllerStateController.inputModeLabel.collect {
                updateControllerUi()
            }
        }

        lifecycleScope.launch {
            ControllerConfigStore.cameraSensitivity.collect { sens ->
                updateCameraSensitivityUi(sens)
            }
        }
    }

    private fun updateCameraSensitivityUi(sensitivity: Float) {
        val progress = ((sensitivity - ControllerConfigStore.MIN_CAMERA_SENSITIVITY) / 0.1f)
            .roundToInt()
            .coerceIn(0, 28)
        if (binding.seekCameraSensitivity.progress != progress) {
            binding.seekCameraSensitivity.progress = progress
        }
        binding.tvCameraSensitivityValue.text = String.format(
            Locale.US,
            getString(R.string.controller_camera_sensitivity_value),
            sensitivity
        )
    }

    private fun updateControllerUi() {
        val isOn = ControllerStateController.isControllerOn.value
        val isEdit = ControllerStateController.isEditMode.value
        val statusLabel = ControllerStateController.inputModeLabel.value

        binding.btnToggleController.text = getString(
            if (isOn) R.string.action_controller_off else R.string.action_controller_on
        )
        binding.btnEditController.text = getString(
            if (isEdit) R.string.action_controller_edit_done else R.string.action_controller_edit
        )

        binding.tvControllerStatus.text = statusLabel
        when {
            isEdit -> {
                binding.tvControllerStatus.setBackgroundResource(R.drawable.bg_status_badge_warn)
                binding.tvControllerStatus.setTextColor(
                    ContextCompat.getColor(this, R.color.oneui_chip_warn_text)
                )
            }
            isOn -> {
                binding.tvControllerStatus.setBackgroundResource(R.drawable.bg_status_badge_green)
                binding.tvControllerStatus.setTextColor(
                    ContextCompat.getColor(this, R.color.oneui_chip_green_text)
                )
            }
            else -> {
                binding.tvControllerStatus.setBackgroundResource(R.drawable.bg_status_badge_red)
                binding.tvControllerStatus.setTextColor(
                    ContextCompat.getColor(this, R.color.oneui_chip_red_text)
                )
            }
        }
    }

    private fun updateModeSelection(mode: PointerMode) {
        val selectedBg = ContextCompat.getColor(this, R.color.oneui_primary)
        val unselectedBg = ContextCompat.getColor(this, R.color.oneui_mode_unselected_bg)
        val selectedText = ContextCompat.getColor(this, R.color.oneui_on_primary)
        val unselectedText = ContextCompat.getColor(this, R.color.oneui_text_primary)

        val isMouse = (mode == PointerMode.MOUSE)
        binding.cardModeMouse.setCardBackgroundColor(if (isMouse) selectedBg else unselectedBg)
        binding.tvModeMouse.setTextColor(if (isMouse) selectedText else unselectedText)
        binding.cardModeMouse.isSelected = isMouse

        binding.cardModeNormal.setCardBackgroundColor(if (!isMouse) selectedBg else unselectedBg)
        binding.tvModeNormal.setTextColor(if (!isMouse) selectedText else unselectedText)
        binding.cardModeNormal.isSelected = !isMouse
    }

    private fun updateClickModeSelection(clickMode: ClickMode) {
        val selectedBg = ContextCompat.getColor(this, R.color.oneui_primary)
        val unselectedBg = ContextCompat.getColor(this, R.color.oneui_mode_unselected_bg)
        val selectedText = ContextCompat.getColor(this, R.color.oneui_on_primary)
        val unselectedText = ContextCompat.getColor(this, R.color.oneui_text_primary)

        val isFast = (clickMode == ClickMode.CEPAT)
        binding.cardClickModeBalanced.setCardBackgroundColor(if (!isFast) selectedBg else unselectedBg)
        binding.tvClickModeBalanced.setTextColor(if (!isFast) selectedText else unselectedText)
        binding.cardClickModeBalanced.isSelected = !isFast

        binding.cardClickModeFast.setCardBackgroundColor(if (isFast) selectedBg else unselectedBg)
        binding.tvClickModeFast.setTextColor(if (isFast) selectedText else unselectedText)
        binding.cardClickModeFast.isSelected = isFast
    }

    private fun updateHoverRealtimeSwitch(enabled: Boolean) {
        isUpdatingHoverRealtimeSwitch = true
        binding.switchHoverRealtime.isChecked = enabled
        isUpdatingHoverRealtimeSwitch = false
    }

    private fun updateBackendStatusDisplay(backend: InputBackend?) {
        val isNativeSystemMouseActive =
            PointerModeController.mode.value == PointerMode.MOUSE &&
                ControllerStateController.isUhidMouseActive.value
        val label = if (isNativeSystemMouseActive) {
            "Mouse Sistem (${UhidSessionManager.mouseRouteLabel.value})"
        } else {
            backend?.name ?: getString(R.string.status_none)
        }
        binding.tvActiveBackend.text = label
        if (isNativeSystemMouseActive || backend != null) {
            binding.tvActiveBackend.setBackgroundResource(R.drawable.bg_status_badge_green)
            binding.tvActiveBackend.setTextColor(ContextCompat.getColor(this, R.color.oneui_chip_green_text))
        } else {
            binding.tvActiveBackend.setBackgroundResource(R.drawable.bg_status_badge_red)
            binding.tvActiveBackend.setTextColor(ContextCompat.getColor(this, R.color.oneui_chip_red_text))
        }
    }

    private fun updateWindowTypeDisplay(statusText: String) {
        binding.tvWindowType.text = statusText
        when {
            statusText.startsWith("ACCESSIBILITY_OVERLAY") -> {
                binding.tvWindowType.setBackgroundResource(R.drawable.bg_status_badge_green)
                binding.tvWindowType.setTextColor(ContextCompat.getColor(this, R.color.oneui_chip_green_text))
            }
            statusText.startsWith("APPLICATION_OVERLAY") -> {
                binding.tvWindowType.setBackgroundResource(R.drawable.bg_status_badge_warn)
                binding.tvWindowType.setTextColor(ContextCompat.getColor(this, R.color.oneui_chip_warn_text))
            }
            else -> {
                binding.tvWindowType.setBackgroundResource(R.drawable.bg_status_badge_red)
                binding.tvWindowType.setTextColor(ContextCompat.getColor(this, R.color.oneui_chip_red_text))
            }
        }
    }

    private fun updateAccessibilityStatus() {
        val isEnabled = isAccessibilityServiceEnabled()
        if (isEnabled) {
            binding.tvAccessibilityStatus.text = getString(R.string.status_accessibility_active)
            binding.tvAccessibilityStatus.setBackgroundResource(R.drawable.bg_status_badge_green)
            binding.tvAccessibilityStatus.setTextColor(ContextCompat.getColor(this, R.color.oneui_chip_green_text))
        } else {
            binding.tvAccessibilityStatus.text = getString(R.string.status_accessibility_inactive)
            binding.tvAccessibilityStatus.setBackgroundResource(R.drawable.bg_status_badge_red)
            binding.tvAccessibilityStatus.setTextColor(ContextCompat.getColor(this, R.color.oneui_chip_red_text))
        }
        BackendSelector.evaluate()
    }

    private fun isAccessibilityServiceEnabled(): Boolean {
        if (KeyboardDetector.isServiceConnected.value) return true
        val expectedComponentName = ComponentName(this, KeyboardAccessibilityService::class.java)
        val enabledServices = Settings.Secure.getString(
            contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        val colonSplitter = TextUtils.SimpleStringSplitter(':')
        colonSplitter.setString(enabledServices)
        while (colonSplitter.hasNext()) {
            val componentNameString = colonSplitter.next()
            val enabledComponent = ComponentName.unflattenFromString(componentNameString)
            if (enabledComponent != null && enabledComponent == expectedComponentName) {
                return true
            }
        }
        return false
    }
}

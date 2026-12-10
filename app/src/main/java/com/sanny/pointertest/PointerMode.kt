package com.sanny.pointertest

import android.content.Context
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import rikka.shizuku.Shizuku

enum class PointerMode {
    NORMAL,
    MOUSE
}

/**
 * Singleton pengelola status mode pointer (NORMAL atau MOUSE) dengan StateFlow.
 * Mode MOUSE hanya diizinkan jika Shizuku berjalan dan izin telah diberikan.
 */
object PointerModeController {

    private val _mode = MutableStateFlow(PointerMode.NORMAL)
    val mode: StateFlow<PointerMode> = _mode.asStateFlow()

    private val mainHandler = Handler(Looper.getMainLooper())

    fun isShizukuReady(): Boolean {
        return try {
            Shizuku.pingBinder() &&
                Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        } catch (_: Throwable) {
            false
        }
    }

    fun setMode(context: Context?, targetMode: PointerMode): Boolean {
        if (targetMode == PointerMode.MOUSE && !isShizukuReady()) {
            Logger.log(
                "Mode",
                "Pindah ke Mode Mouse ditolak: Shizuku tidak berjalan atau izin belum diberikan."
            )
            _mode.value = PointerMode.NORMAL
            context?.applicationContext?.let { appCtx ->
                mainHandler.post {
                    Toast.makeText(appCtx, "Mode mouse butuh Shizuku", Toast.LENGTH_SHORT).show()
                }
            }
            return false
        }

        if (_mode.value != targetMode) {
            _mode.value = targetMode
            Logger.log("Mode", "Mode pointer aktif: ${targetMode.name}")
            context?.let { BasePointerTileService.requestBothTilesUpdate(it) }
        }
        return true
    }

    fun forceReturnToNormalFromShizukuLoss() {
        if (_mode.value != PointerMode.NORMAL) {
            _mode.value = PointerMode.NORMAL
            Logger.log("Mode", "Shizuku mati saat mode MOUSE: otomatis kembali ke NORMAL.")
        }
    }
}

/**
 * Pengelola opsi "Hover real-time" untuk mode MOUSE.
 * Disimpan di SharedPreferences dengan kunci "hoverRealtime" (boolean, default false)
 * dan disinkronkan antara layar utama dan panel notifikasi melalui StateFlow.
 */
object HoverRealtimeSettings {
    private const val PREFS_NAME = "pointer_backend_prefs"
    const val KEY_HOVER_REALTIME = "hoverRealtime"

    private val _hoverRealtime = MutableStateFlow(false)
    val hoverRealtime: StateFlow<Boolean> = _hoverRealtime.asStateFlow()

    fun read(context: Context): Boolean {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val value = prefs.getBoolean(KEY_HOVER_REALTIME, false)
        if (_hoverRealtime.value != value) {
            _hoverRealtime.value = value
        }
        return value
    }

    fun set(context: Context, enabled: Boolean): Boolean {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putBoolean(KEY_HOVER_REALTIME, enabled).apply()
        if (_hoverRealtime.value != enabled) {
            _hoverRealtime.value = enabled
            Logger.log(
                "Mouse",
                "Opsi hover real-time: ${if (enabled) "NYALA" else "MATI"}"
            )
        }
        return enabled
    }

    fun toggle(context: Context): Boolean {
        val current = read(context)
        return set(context, !current)
    }
}

enum class ClickMode {
    SEIMBANG,
    CEPAT
}

/**
 * Pengelola opsi eksperimental "Gestur klik" untuk mode MOUSE.
 * Disimpan di SharedPreferences dengan kunci "clickMode" (SEIMBANG default atau CEPAT).
 */
object ClickModeSettings {
    private const val PREFS_NAME = "pointer_backend_prefs"
    const val KEY_CLICK_MODE = "clickMode"

    private val _clickMode = MutableStateFlow(ClickMode.SEIMBANG)
    val clickMode: StateFlow<ClickMode> = _clickMode.asStateFlow()

    fun read(context: Context): ClickMode {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_CLICK_MODE, ClickMode.SEIMBANG.name)
        val value = if (raw == ClickMode.CEPAT.name) ClickMode.CEPAT else ClickMode.SEIMBANG
        if (_clickMode.value != value) {
            _clickMode.value = value
        }
        return value
    }

    fun set(context: Context, mode: ClickMode): ClickMode {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putString(KEY_CLICK_MODE, mode.name).apply()
        if (_clickMode.value != mode) {
            _clickMode.value = mode
            Logger.log("Klik", "mode klik=${mode.name}")
        }
        return mode
    }
}

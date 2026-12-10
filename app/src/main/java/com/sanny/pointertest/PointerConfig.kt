package com.sanny.pointertest

/**
 * Objek Config terpusat untuk parameter pergerakan, akselerasi, dan gestur pointer.
 * Sesuai instruksi:
 * - Sensitivitas dasar: 1.0
 * - v0: ambang batas kecepatan jari (px per ms)
 * - k: koefisien kenaikan linear akselerasi
 * - gainMax: gain maksimum (3.5)
 * - tapMaxDurationMs: 280 ms
 * - tapSlopPx: 10 px
 * - holdThresholdMs: 300 ms
 */
object PointerConfig {
    /** Sensitivitas dasar (skala pengali pergerakan saat di bawah ambang kecepatan) */
    var baseSensitivity: Float = 1.0f

    /** Ambang kecepatan jari (px per ms). Di bawah v0, gain = 1.0 (baseSensitivity) */
    var v0: Float = 0.25f

    /** Kemiringan akselerasi: gain = baseSensitivity + k * (speed - v0) */
    var k: Float = 1.5f

    /** Gain maksimum akselerasi */
    var gainMax: Float = 3.5f

    /** Durasi maksimum sentuhan agar dianggap Tap (ms) */
    const val tapMaxDurationMs: Long = 280L

    /** Jarak gerak maksimum (px) untuk Tap maupun syarat diam sebelum HOLD */
    const val tapSlopPx: Float = 10f

    /** Durasi jari diam (ms) untuk masuk status HOLD */
    const val holdThresholdMs: Long = 300L

    /** Jendela waktu ketukan kedua untuk double tap / klik kanan (ms) */
    const val doubleTapWindowMs: Long = 250L

    /** Jendela waktu maksimal antara sentuhan jari ke-1 dan ke-2 untuk tap dua jari (ms) */
    const val twoFingerTapWindowMs: Long = 120L

    /** Durasi maksimal dari sentuhan pertama sampai kedua jari terangkat untuk tap dua jari (ms) */
    const val twoFingerTapMaxMs: Long = 250L

    /** Batas gerak tiap jari (px) untuk tap dua jari dan syarat diam sebelum drag kanan dua jari */
    const val twoFingerSlopPx: Float = 24f

    /** Durasi diam dua jari (ms) sebelum masuk drag kanan dua jari */
    const val twoFingerHoldMs: Long = 300L

    /** Jeda jari diam sebelum menyuntikkan ACTION_HOVER_MOVE di mode mouse (ms) */
    const val hoverIdleMs: Long = 80L

    /** Jeda minimum setelah pembaruan lubang terakhir sebelum menyuntikkan ACTION_HOVER_MOVE (ms) */
    const val holeSettleMs: Long = 60L

    /** Jeda setelah flag NOT_TOUCHABLE dipasang sebelum suntikan hover real-time pertama (ms) */
    const val hoverAfterFlagDelayMs: Long = 100L

    /** Interval penyuntikan ACTION_HOVER_MOVE saat opsi hover real-time menyala (ms) */
    const val hoverIntervalMs: Long = 20L

    /** Jeda setelah hover terakhir pada ACTION_UP sebelum melepas flag NOT_TOUCHABLE (ms) */
    const val flagReleaseDelayMs: Long = 50L

    /** Jarak geser vertikal (px) per 1 notch scroll */
    const val scrollPxPerNotch: Float = 40f

    /** Arah scroll natural (true: jari naik = konten naik) */
    var naturalScroll: Boolean = true

    /** Gain maksimum akselerasi scroll dua jari */
    var scrollGainMax: Float = 3.0f

    /** Ambang percepatan linear (tanpa gravitasi) untuk satu goyangan (m/s²) */
    const val shakeThreshold: Float = 12f

    /** Jeda minimal antar goyangan agar satu hentakan tidak terhitung ganda (ms) */
    const val shakeMinGapMs: Long = 150L

    /** Jumlah goyangan dalam jendela waktu untuk memicu berhenti */
    const val shakeCount: Int = 3

    /** Jendela waktu untuk menghitung jumlah goyangan (ms) */
    const val shakeWindowMs: Long = 1200L

    /** Tinggi minimum jendela IME agar keyboard dianggap tampil (px) */
    const val keyboardMinHeightPx: Int = 100

    /** Toleransi jarak bawah keyboard ke bawah layar agar dianggap menempel (px) */
    const val keyboardDockedBottomTolerancePx: Int = 40

    /** Padding tambahan di keempat sisi lubang keyboard melayang (px) */
    const val keyboardHolePaddingPx: Int = 8

    /** Jeda minimal antar pembaruan lubang keyboard saat bergerak/berubah ukuran (ms) */
    const val keyboardHoleMinUpdateMs: Long = 50L

    /**
     * Menghitung faktor pengali pergerakan (gain) berdasarkan kecepatan sentuhan jari (px/ms).
     * Jika speed <= v0, gain = baseSensitivity (1.0).
     * Jika speed > v0, gain = baseSensitivity + k * (speed - v0), dibatasi maksimal gainMax (3.5).
     */
    fun calculateGain(speedPxPerMs: Float): Float {
        return if (speedPxPerMs <= v0) {
            baseSensitivity
        } else {
            val accelerated = baseSensitivity + k * (speedPxPerMs - v0)
            accelerated.coerceAtMost(gainMax)
        }
    }

    /**
     * Menghitung faktor pengali scroll dua jari (gain 1.0 sampai scrollGainMax 3.0).
     */
    fun calculateScrollGain(speedPxPerMs: Float): Float {
        return if (speedPxPerMs <= v0) {
            baseSensitivity
        } else {
            val accelerated = baseSensitivity + k * (speedPxPerMs - v0)
            accelerated.coerceAtMost(scrollGainMax)
        }
    }
}

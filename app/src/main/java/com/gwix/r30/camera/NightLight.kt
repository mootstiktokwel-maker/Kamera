package com.gwix.r30.camera

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureResult
import android.media.Image
import kotlin.math.ceil
import kotlin.math.log2
import kotlin.math.pow
import kotlin.math.sqrt

/** Tingkat kegelapan hasil deteksi. */
enum class DarknessLevel { NORMAL, LOW, DARK, VERY_DARK }

/**
 * @param sceneEv         perkiraan EV100 adegan (makin kecil makin gelap)
 * @param exposureProduct detik x ISO yang dibutuhkan agar luma rata-rata mencapai target
 */
data class LightReading(val level: DarknessLevel, val sceneEv: Float, val exposureProduct: Double)

private const val GAMMA = 2.2

/**
 * 1) DETEKSI KEGELAPAN
 * Dipanggil tiap frame preview. EV dihitung dari metadata AE (eksposur, ISO, aperture),
 * lalu dikoreksi dengan luma rata-rata preview: kalau AE sudah mentok (eksposur maksimum)
 * tapi gambar masih gelap, luma yang rendah menurunkan EV sehingga adegan terdeteksi lebih gelap.
 * Ada smoothing (EMA) + hysteresis supaya level tidak berkedip.
 */
class DarknessEstimator(
    private val targetLuma: Float = 118f,
    private val hysteresisEv: Double = 0.7,
) {
    private var emaEv: Double? = null
    private var level = DarknessLevel.NORMAL

    fun update(result: CaptureResult, meanLuma: Float): LightReading? {
        val tNs = result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: return null
        val iso = result.get(CaptureResult.SENSOR_SENSITIVITY) ?: return null
        val aperture = (result.get(CaptureResult.LENS_APERTURE) ?: 1.8f).toDouble()
        val t = tNs / 1e9

        // Luma preview ter-gamma; ubah ke rasio linear.
        val ratio = (meanLuma.coerceAtLeast(1f) / targetLuma).toDouble()
        val linear = ratio.pow(GAMMA).coerceIn(0.02, 8.0)

        val ev = log2(aperture * aperture / t) - log2(iso / 100.0) + log2(linear)
        val smooth = emaEv?.let { it * 0.85 + ev * 0.15 } ?: ev
        emaEv = smooth

        val raw = levelFor(smooth, 0.0)
        val strict = levelFor(smooth, hysteresisEv)
        level = when {
            raw.ordinal > level.ordinal -> raw            // makin gelap: langsung
            strict.ordinal < level.ordinal -> strict      // makin terang: harus lewat margin
            else -> level
        }
        return LightReading(level, smooth.toFloat(), t * iso / linear)
    }

    // Ambang bisa kamu tuning per perangkat.
    private fun levelFor(ev: Double, margin: Double) = when {
        ev > 3.0 + margin -> DarknessLevel.NORMAL
        ev > 1.0 + margin -> DarknessLevel.LOW
        ev > -1.0 + margin -> DarknessLevel.DARK
        else -> DarknessLevel.VERY_DARK
    }
}

/** Luma rata-rata dari plane Y (sampling jarang, murah). Panggil dari ImageReader/ImageAnalysis preview. */
fun meanLuma(image: Image, step: Int = 8): Float {
    val p = image.planes[0]
    val buf = p.buffer
    val rs = p.rowStride
    var sum = 0L
    var n = 0
    var y = 0
    while (y < image.height) {
        var x = 0
        while (x < image.width) {
            sum += buf.get(y * rs + x).toInt() and 0xFF
            n++
            x += step
        }
        y += step
    }
    return if (n == 0) 0f else sum.toFloat() / n
}

/** Ukur guncangan lewat gyroscope (rad/s, sudah di-smooth). Dipakai untuk memilih eksposur per frame. */
class ShakeMonitor(context: Context) : SensorEventListener {
    private val sm = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    @Volatile var radPerSec = 0.05f   // default: anggap handheld kalau tidak ada gyro
        private set

    fun start() {
        sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE)?.let {
            sm.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME)
        }
    }

    fun stop() = sm.unregisterListener(this)

    override fun onSensorChanged(e: SensorEvent) {
        val m = sqrt(e.values[0] * e.values[0] + e.values[1] * e.values[1] + e.values[2] * e.values[2])
        radPerSec = radPerSec * 0.9f + m * 0.1f
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
}

data class NightPlan(
    val level: DarknessLevel,
    val frames: Int,
    val exposureNs: Long,
    val iso: Int,
    val residualGain: Float,   // gain digital yang masih kurang (ISO mentok) -> dikompensasi di post
    val tripod: Boolean,
) {
    /** Perkiraan sigma noise (skala 8-bit) untuk threshold merge. */
    val expectedNoise: Float get() = (2f + iso / 450f).coerceIn(2.5f, 14f)
}

/**
 * 2) PENGATURAN ISO / EKSPOSUR
 * Prinsip: total cahaya (detik x ISO) dijaga sama dengan yang dibutuhkan adegan, tapi
 * lebih baik pakai eksposur per frame yang panjang (noise rendah) selama masih aman
 * dari goyangan, baru sisanya ditutup dengan ISO. Total cahaya diperbanyak lewat jumlah frame.
 */
class NightPlanner(chars: CameraCharacteristics) {
    private val expRange = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)!!
    private val isoRange = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)!!
    private val isoCeiling: Int = run {
        val analog = chars.get(CameraCharacteristics.SENSOR_MAX_ANALOG_SENSITIVITY) ?: isoRange.upper
        minOf(isoRange.upper, analog * 2)
    }

    fun plan(r: LightReading, shakeRadPerSec: Float): NightPlan {
        val tripod = shakeRadPerSec < 0.012f
        var maxT = when {
            tripod -> if (r.level == DarknessLevel.VERY_DARK) 1.0 else 0.5
            shakeRadPerSec < 0.04f -> 1.0 / 3
            shakeRadPerSec < 0.10f -> 1.0 / 8
            else -> 1.0 / 15
        }
        if (r.level == DarknessLevel.LOW) maxT = minOf(maxT, 1.0 / 8)

        val minRangeT = expRange.lower / 1e9
        val maxRangeT = expRange.upper / 1e9
        val t = minOf(maxT, r.exposureProduct / isoRange.lower, maxRangeT).coerceAtLeast(minRangeT)

        val isoNeeded = r.exposureProduct / t
        val iso = isoNeeded.coerceIn(isoRange.lower.toDouble(), isoCeiling.toDouble())
        val residual = (isoNeeded / iso).coerceAtLeast(1.0).toFloat()

        val budgetS = when (r.level) {
            DarknessLevel.NORMAL -> 1.0
            DarknessLevel.LOW -> 1.5
            DarknessLevel.DARK -> 3.0
            DarknessLevel.VERY_DARK -> 5.0
        } * (if (tripod) 1.6 else 1.0)
        val frames = ceil(budgetS / t).toInt().coerceIn(6, 15)

        return NightPlan(r.level, frames, (t * 1e9).toLong(), iso.toInt(), residual, tripod)
    }
}
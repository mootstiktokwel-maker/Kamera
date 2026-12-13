package com.gwix.r30.camera

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.params.ColorSpaceTransform
import android.hardware.camera2.params.RggbChannelVector
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.Executors

/** Salin Image YUV_420_888 ke array planar (menangani rowStride & pixelStride). */
fun Image.toYuvFrame(): YuvFrame {
    val w = width
    val h = height
    return YuvFrame(w, h, readPlane(planes[0], w, h), readPlane(planes[1], w / 2, h / 2), readPlane(planes[2], w / 2, h / 2))
}

private fun readPlane(p: Image.Plane, w: Int, h: Int): ByteArray {
    val out = ByteArray(w * h)
    val buf = p.buffer
    val rs = p.rowStride
    val ps = p.pixelStride
    if (ps == 1) {
        for (r in 0 until h) { buf.position(r * rs); buf.get(out, r * w, w) }
    } else {
        val row = ByteArray(rs)
        for (r in 0 until h) {
            buf.position(r * rs)
            buf.get(row, 0, minOf(rs, buf.remaining()))
            for (c in 0 until w) out[r * w + c] = row[c * ps]
        }
    }
    return out
}

/**
 * Orkestrator. Alur:
 *  preview -> onPreviewFrame() -> DarknessEstimator -> state (UI bisa menampilkan saran/otomatis masuk mode malam)
 *  tombol shutter (mode malam) -> takeNightPhoto(): plan -> burst manual -> merge streaming -> post -> JPEG
 *
 * Syarat sesi Camera2:
 *  - `reader` = ImageReader(YUV_420_888, ukuran <= ~8MP, maxImages = 3) yang sudah jadi output CameraCaptureSession.
 *  - Panggil onPreviewFrame() dari CaptureCallback.onCaptureCompleted preview + luma dari preview reader.
 */
class NightModeController(
    context: Context,
    private val characteristics: CameraCharacteristics,
    private val cameraHandler: Handler,
) {
    private val estimator = DarknessEstimator()
    private val planner = NightPlanner(characteristics)
    private val shake = ShakeMonitor(context)

    private val _state = MutableStateFlow(LightReading(DarknessLevel.NORMAL, 10f, 0.0))
    val state: StateFlow<LightReading> = _state

    // Nilai 3A terakhir dari preview, dikunci saat burst supaya semua frame konsisten.
    @Volatile private var focusDistance: Float? = null
    @Volatile private var wbGains: RggbChannelVector? = null
    @Volatile private var wbTransform: ColorSpaceTransform? = null

    fun start() = shake.start()
    fun stop() = shake.stop()

    fun onPreviewFrame(result: CaptureResult, meanLuma: Float) {
        result.get(CaptureResult.LENS_FOCUS_DISTANCE)?.let { focusDistance = it }
        result.get(CaptureResult.COLOR_CORRECTION_GAINS)?.let { wbGains = it }
        result.get(CaptureResult.COLOR_CORRECTION_TRANSFORM)?.let { wbTransform = it }
        estimator.update(result, meanLuma)?.let { _state.value = it }
    }

    /** True kalau sebaiknya menawarkan / mengaktifkan mode malam. */
    val nightRecommended get() = _state.value.level != DarknessLevel.NORMAL

    /** Mengembalikan JPEG (belum ada EXIF orientasi, lihat catatan). Null kalau tidak ada frame. */
    suspend fun takeNightPhoto(
        device: CameraDevice,
        session: CameraCaptureSession,
        reader: ImageReader,
        readerHandler: Handler,
        resumePreview: () -> Unit,
    ): ByteArray? {
        val plan = planner.plan(_state.value, shake.radPerSec)
        val merger = NightMerger(plan.expectedNoise)

        try {
            captureBurst(plan, device, session, reader, readerHandler) { merger.addFrame(it) }
        } finally {
            resumePreview()
        }
        if (merger.frameCount == 0) return null

        return withContext(Dispatchers.Default) {
            NightPostProcessor.toJpeg(merger.result(), plan)
        }
    }

    private suspend fun captureBurst(
        plan: NightPlan,
        device: CameraDevice,
        session: CameraCaptureSession,
        reader: ImageReader,
        readerHandler: Handler,
        onFrame: suspend (YuvFrame) -> Unit,
    ) {
        val queue = Channel<YuvFrame>(2)
        reader.setOnImageAvailableListener({ r ->
            val img = r.acquireNextImage() ?: return@setOnImageAvailableListener
            try {
                val frame = img.toYuvFrame()
                runBlocking { queue.send(frame) }   // jalan di thread reader terpisah, boleh blocking
            } finally {
                img.close()
            }
        }, readerHandler)

        val request = buildRequest(plan, device, reader)
        session.stopRepeating()
        session.captureBurst(List(plan.frames) { request }, object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureFailed(s: CameraCaptureSession, r: CaptureRequest, f: CaptureFailure) {
                // Frame gagal = tidak ada gambar masuk; loop di bawah berhenti lewat timeout.
            }
        }, cameraHandler)

        val perFrameTimeoutMs = plan.exposureNs / 1_000_000 + 4_000
        var got = 0
        while (got < plan.frames) {
            val f = withTimeoutOrNull(perFrameTimeoutMs) { queue.receive() } ?: break
            onFrame(f)
            got++
        }
        reader.setOnImageAvailableListener(null, null)
    }

    private fun buildRequest(plan: NightPlan, device: CameraDevice, reader: ImageReader): CaptureRequest {
        val c = characteristics
        val b = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
        b.addTarget(reader.surface)

        // Eksposur manual: semua frame identik -> mudah di-merge.
        b.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
        b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
        b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, plan.exposureNs)
        b.set(CaptureRequest.SENSOR_SENSITIVITY, plan.iso)
        b.set(CaptureRequest.SENSOR_FRAME_DURATION, plan.exposureNs)
        b.set(CaptureRequest.FLASH_MODE, CameraMetadata.FLASH_MODE_OFF)

        // Kunci fokus & white balance dari preview.
        focusDistance?.let {
            b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
            b.set(CaptureRequest.LENS_FOCUS_DISTANCE, it)
        }
        val g = wbGains
        val t = wbTransform
        if (g != null && t != null) {
            b.set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_OFF)
            b.set(CaptureRequest.COLOR_CORRECTION_MODE, CameraMetadata.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX)
            b.set(CaptureRequest.COLOR_CORRECTION_GAINS, g)
            b.set(CaptureRequest.COLOR_CORRECTION_TRANSFORM, t)
        } else {
            b.set(CaptureRequest.CONTROL_AWB_LOCK, true)
        }

        // Pipeline ISP: noise reduction minimal & edge off -> detail tidak "dihaluskan" sebelum merge.
        val nr = c.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES)
        when {
            nr?.contains(CameraMetadata.NOISE_REDUCTION_MODE_MINIMAL) == true ->
                b.set(CaptureRequest.NOISE_REDUCTION_MODE, CameraMetadata.NOISE_REDUCTION_MODE_MINIMAL)
            nr?.contains(CameraMetadata.NOISE_REDUCTION_MODE_FAST) == true ->
                b.set(CaptureRequest.NOISE_REDUCTION_MODE, CameraMetadata.NOISE_REDUCTION_MODE_FAST)
        }
        if (c.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES)?.contains(CameraMetadata.EDGE_MODE_OFF) == true)
            b.set(CaptureRequest.EDGE_MODE, CameraMetadata.EDGE_MODE_OFF)
        if (c.get(CameraCharacteristics.HOT_PIXEL_AVAILABLE_HOT_PIXEL_MODES)?.contains(CameraMetadata.HOT_PIXEL_MODE_HIGH_QUALITY) == true)
            b.set(CaptureRequest.HOT_PIXEL_MODE, CameraMetadata.HOT_PIXEL_MODE_HIGH_QUALITY)

        // OIS membantu eksposur panjang handheld (jangan nyalakan EIS bersamaan).
        if (c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
                ?.contains(CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON) == true)
            b.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON)

        return b.build()
    }
}

/**
 * Adapter untuk kamera aplikasi yang memakai CameraX.
 * LifecycleCameraController mengelola sesi Camera2 sendiri, jadi jalur ini menerima
 * JPEG hasil ImageCapture CameraX dan menjalankan merger YUV tanpa membuka sesi kamera kedua.
 */
object CameraXNightPipeline {
    private const val MAX_PIXELS = 8_000_000L
    private val worker = Executors.newSingleThreadExecutor()

    fun processJpegs(
        jpegs: List<ByteArray>,
        plan: NightPlan,
        onDone: (ByteArray?, String?) -> Unit,
    ) {
        worker.execute {
            try {
                require(jpegs.isNotEmpty()) { "Tidak ada frame malam" }
                val merger = NightMerger(plan.expectedNoise)
                var targetWidth = -1
                var targetHeight = -1

                for (jpeg in jpegs) {
                    val decoded = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)
                        ?: continue
                    var bitmap: Bitmap = decoded
                    try {
                        val scale = minOf(1.0, kotlin.math.sqrt(MAX_PIXELS.toDouble() /
                            (decoded.width.toDouble() * decoded.height.toDouble())))
                        val scaledWidth = (decoded.width * scale).toInt().coerceAtLeast(2) and -2
                        val scaledHeight = (decoded.height * scale).toInt().coerceAtLeast(2) and -2
                        if (scaledWidth != decoded.width || scaledHeight != decoded.height) {
                            bitmap = Bitmap.createScaledBitmap(decoded, scaledWidth, scaledHeight, true)
                            decoded.recycle()
                        }
                        val w = bitmap.width - (bitmap.width and 1)
                        val h = bitmap.height - (bitmap.height and 1)
                        if (w < 2 || h < 2) continue
                        if (targetWidth < 0) {
                            targetWidth = w
                            targetHeight = h
                        }
                        if (w != targetWidth || h != targetHeight) continue

                        val pixels = IntArray(w * h)
                        bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
                        val yPlane = ByteArray(w * h)
                        val uPlane = ByteArray(w / 2 * (h / 2))
                        val vPlane = ByteArray(w / 2 * (h / 2))

                        for (yy in 0 until h) {
                            val row = yy * w
                            for (xx in 0 until w) {
                                val p = pixels[row + xx]
                                val rr = (p shr 16) and 0xFF
                                val gg = (p shr 8) and 0xFF
                                val bb = p and 0xFF
                                yPlane[row + xx] = (((66 * rr + 129 * gg + 25 * bb + 128) shr 8) + 16)
                                    .coerceIn(0, 255).toByte()
                            }
                        }
                        for (yy in 0 until h step 2) {
                            for (xx in 0 until w step 2) {
                                var us = 0
                                var vs = 0
                                for (dy in 0..1) for (dx in 0..1) {
                                    val p = pixels[(yy + dy) * w + xx + dx]
                                    val rr = (p shr 16) and 0xFF
                                    val gg = (p shr 8) and 0xFF
                                    val bb = p and 0xFF
                                    us += (((-38 * rr - 74 * gg + 112 * bb + 128) shr 8) + 128)
                                    vs += (((112 * rr - 94 * gg - 18 * bb + 128) shr 8) + 128)
                                }
                                val ci = (yy / 2) * (w / 2) + (xx / 2)
                                uPlane[ci] = (us / 4).coerceIn(0, 255).toByte()
                                vPlane[ci] = (vs / 4).coerceIn(0, 255).toByte()
                            }
                        }
                        runBlocking { merger.addFrame(YuvFrame(w, h, yPlane, uPlane, vPlane)) }
                    } finally {
                        if (!bitmap.isRecycled) bitmap.recycle()
                    }
                }

                require(merger.frameCount > 0) { "Tidak ada frame JPEG yang dapat diproses" }
                onDone(NightPostProcessor.toJpeg(merger.result(), plan), null)
            } catch (error: Throwable) {
                onDone(null, error.javaClass.simpleName + ": " + (error.message ?: "unknown"))
            }
        }
    }
}

package com.gwix.r30.camera

import android.content.ContentValues
import android.content.Context
import android.provider.MediaStore
import android.util.Log
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureRequest
import android.util.Range
import androidx.camera.camera2.interop.Camera2CameraControl
import androidx.camera.camera2.interop.CaptureRequestOptions
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.AspectRatio
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageProxy
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.extensions.ExtensionMode
import androidx.camera.extensions.ExtensionsManager
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.MediaStoreOutputOptions
import androidx.camera.video.Recording
import androidx.camera.video.VideoRecordEvent
import androidx.camera.view.LifecycleCameraController
import androidx.camera.view.video.AudioConfig
import androidx.core.content.ContextCompat
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.util.Consumer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.max

enum class NightSightResult {
    OEM_EXTENSION,
    EXPOSURE_FALLBACK,
    UNAVAILABLE
}

class CameraController(context: Context) {
    val controller = LifecycleCameraController(context).apply {
        setEnabledUseCases(LifecycleCameraController.IMAGE_CAPTURE or LifecycleCameraController.VIDEO_CAPTURE)
        imageCaptureMode = ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY
        imageCaptureFlashMode = ImageCapture.FLASH_MODE_OFF
    }

    /** Foto terakhir yang diambil di sesi ini; photoVersion naik tiap ada foto baru/berubah. */
    var lastPhoto by mutableStateOf<android.net.Uri?>(null)
        private set
    var photoVersion by mutableIntStateOf(0)
        private set

    private fun photoChanged(uri: android.net.Uri?) {
        if (uri != null) lastPhoto = uri
        photoVersion++
    }

    private var front = false
    private val appContext = context.applicationContext
    private var recording: Recording? = null
    private var extensionsManager: ExtensionsManager? = null
    private var extensionsLoading = false
    private var portraitExtensionActive = false
    private var nightOemActive = false
    private var nightBusy = false

    /** True saat burst Night Sight / HDR+ sedang berjalan. */
    val isBusy: Boolean get() = nightBusy
    private val extensionInitCallbacks = mutableListOf<(Boolean) -> Unit>()

    fun initializeExtensions(onReady: (Boolean) -> Unit) {
        if (extensionsManager != null) {
            onReady(true)
            return
        }
        extensionInitCallbacks.add(onReady)
        if (extensionsLoading) return
        extensionsLoading = true
        val executor = ContextCompat.getMainExecutor(appContext)
        val providerFuture = ProcessCameraProvider.getInstance(appContext)
        providerFuture.addListener({
            try {
                val provider = providerFuture.get()
                val managerFuture = ExtensionsManager.getInstanceAsync(appContext, provider)
                managerFuture.addListener({
                    val ready = try {
                        extensionsManager = managerFuture.get()
                        true
                    } catch (error: Exception) {
                        Log.e("GwixCamera", "ExtensionsManager initialization failed", error)
                        false
                    }
                    extensionsLoading = false
                    val callbacks = extensionInitCallbacks.toList()
                    extensionInitCallbacks.clear()
                    callbacks.forEach { it(ready) }
                }, executor)
            } catch (error: Exception) {
                Log.e("GwixCamera", "Camera provider initialization failed", error)
                extensionsLoading = false
                val callbacks = extensionInitCallbacks.toList()
                extensionInitCallbacks.clear()
                callbacks.forEach { it(false) }
            }
        }, executor)
    }

    private fun baseSelector(): CameraSelector =
        if (front) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA

    fun enableExtension(mode: Int): Boolean {
        val manager = extensionsManager ?: return false
        return try {
            val selector = baseSelector()
            if (!manager.isExtensionAvailable(selector, mode)) {
                disableExtensions()
                false
            } else {
                val extensionSelector = manager.getExtensionEnabledCameraSelector(selector, mode)
                controller.cameraSelector = extensionSelector
                controller.imageCaptureFlashMode = ImageCapture.FLASH_MODE_OFF
                runCatching { controller.enableTorch(false) }
                true
            }
        } catch (error: Exception) {
            Log.e("GwixCamera", "Unable to enable camera extension mode " + mode, error)
            disableExtensions()
            false
        }
    }

    private fun isExtensionAvailableSafely(mode: Int): Boolean {
        val manager = extensionsManager ?: return false
        return try {
            manager.isExtensionAvailable(baseSelector(), mode)
        } catch (error: Throwable) {
            Log.w("GwixCamera", "Extension availability check failed for mode=$mode; using software fallback", error)
            false
        }
    }

    fun extensionDiagnostics(): String {
        val night = isExtensionAvailableSafely(ExtensionMode.NIGHT)
        val hdr = isExtensionAvailableSafely(ExtensionMode.HDR)

        var exposureRange = "tidak diketahui"
        var isoRange = "tidak diketahui"
        var raw = false
        var cameraId = "tidak ditemukan"
        try {
            val cameraManager = appContext.getSystemService(Context.CAMERA_SERVICE) as android.hardware.camera2.CameraManager
            cameraId = cameraManager.cameraIdList.firstOrNull { id ->
                cameraManager.getCameraCharacteristics(id).get(
                    android.hardware.camera2.CameraCharacteristics.LENS_FACING
                ) == android.hardware.camera2.CameraCharacteristics.LENS_FACING_BACK
            } ?: cameraManager.cameraIdList.firstOrNull().orEmpty()
            if (cameraId.isNotBlank()) {
                val chars = cameraManager.getCameraCharacteristics(cameraId)
                exposureRange = chars.get(
                    android.hardware.camera2.CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE
                )?.let { "${it.lower}..${it.upper} ns" } ?: "tidak tersedia"
                isoRange = chars.get(
                    android.hardware.camera2.CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE
                )?.let { "${it.lower}..${it.upper}" } ?: "tidak tersedia"
                raw = chars.get(
                    android.hardware.camera2.CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES
                )?.contains(
                    android.hardware.camera2.CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW
                ) == true
            }
        } catch (error: Exception) {
            Log.e("GwixCamera", "Camera2 capability diagnosis failed", error)
        }

        val summary = "Night Extension: ${if (night) "tersedia" else "tidak tersedia"} | " +
            "HDR Extension: ${if (hdr) "tersedia" else "tidak tersedia"} | " +
            "Camera2 RAW: ${if (raw) "tersedia" else "tidak tersedia"}"
        Log.i(
            "GwixCamera",
            "$summary; cameraId=$cameraId; exposureTimeRange=$exposureRange; sensitivityRange=$isoRange"
        )
        return summary
    }

    fun enableNightSight(exposureIndex: Int): NightSightResult {
        portraitExtensionActive = false
        if (isExtensionAvailableSafely(ExtensionMode.NIGHT) && enableExtension(ExtensionMode.NIGHT)) {
            nightOemActive = true
            resetExposureCompensation()
            return NightSightResult.OEM_EXTENSION
        }

        nightOemActive = false
        disableExtensions()
        if (controller.cameraInfo == null || controller.cameraControl == null) return NightSightResult.UNAVAILABLE

        // Preview tetap normal seperti kamera biasa; pencerahan terjadi saat jepret (lihat captureNight).
        return NightSightResult.EXPOSURE_FALLBACK
    }

    fun disableNightSight() {
        nightOemActive = false
        setLongExposure(false)
        disableExtensions()
        resetExposureCompensation()
    }

    @androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
    @kotlin.OptIn(ExperimentalCamera2Interop::class)
    private fun setLongExposure(enable: Boolean) {
        try {
            val control = controller.cameraControl ?: return
            val camera2 = Camera2CameraControl.from(control)
            if (!enable) {
                camera2.clearCaptureRequestOptions()
                return
            }
            val range = lowFpsRange() ?: return
            camera2.setCaptureRequestOptions(
                CaptureRequestOptions.Builder()
                    .setCaptureRequestOption(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, range)
                    .build()
            )
        } catch (error: Throwable) {
            Log.w("GwixCamera", "Long exposure option not applied", error)
        }
    }

    private fun lowFpsRange(): Range<Int>? {
        return try {
            val manager = appContext.getSystemService(Context.CAMERA_SERVICE) as android.hardware.camera2.CameraManager
            val facing = if (front) CameraCharacteristics.LENS_FACING_FRONT else CameraCharacteristics.LENS_FACING_BACK
            val id = manager.cameraIdList.firstOrNull {
                manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == facing
            } ?: return null
            val ranges = manager.getCameraCharacteristics(id)
                .get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES) ?: return null
            val usable = ranges.filter { it.lower >= 5 && it.upper >= 10 }
            // Utamakan batas bawah >= 8 fps (rana maks sekitar 1/8 dtk) agar frame tidak buram oleh goyangan tangan.
            // Frame lebih pendek dikompensasi jumlah frame yang lebih banyak saat merge.
            val sharper = usable.filter { it.lower >= 8 }
            val picked = (if (sharper.isNotEmpty()) sharper else usable)
                .minWithOrNull(compareBy<Range<Int>>({ it.lower }, { -it.upper }))
            Log.i("GwixCamera", "night fps range: " + picked + " dari " + ranges.joinToString())
            picked
        } catch (error: Throwable) {
            Log.w("GwixCamera", "Could not read FPS ranges", error)
            null
        }
    }

    /**
     * Night Sight multi-frame ala LMC: preview normal, saat shutter ditekan kamera "menunggu".
     * 1) Frame uji mengukur gelapnya scene.
     * 2) Scene terang: pakai 3 frame biasa. Scene gelap: eksposur dinaikkan sesuai gelapnya,
     *    lalu 4-8 frame diambil (makin gelap makin banyak dan makin lama).
     * 3) Frame digabung dan dicerahkan di NightProcessor.
     * Jika kamera punya Night Extension bawaan, itu yang dipakai.
     */
    fun captureNight(onProgress: (String) -> Unit, done: (Boolean, String?, android.net.Uri?) -> Unit) {
        if (nightOemActive) {
            capture(done)
            return
        }
        if (nightBusy) return
        nightBusy = true
        onProgress("Night Sight — tahan HP tetap diam")
        grabFrame { probe, error ->
            if (probe == null) {
                finishNight(done, false, error ?: "Frame tidak terbaca", null)
                return@grabFrame
            }
            val stats = NightProcessor.sceneStats(probe.jpeg)
            val luma = stats.mean
            // EV capture: negatif jika ada sumber cahaya yang hampir clip (lampu), supaya tidak meledak di frame mentah.
            val evTarget = nightEvFor(stats)
            // EV negatif = frame lebih gelap dan lebih noisy, jadi tambah jumlah frame untuk menebus.
            val extraFrames = if (evTarget <= -1f) 2 else 0
            val total = minOf(12, NightProcessor.framesFor(luma) + extraFrames)
            Log.i(
                "GwixCamera",
                "night probe: mean=" + Math.round(luma) + " clip%=" + Math.round(stats.clipFrac * 10000f) / 100f +
                    " p99=" + stats.p99 + " evTarget=" + evTarget + " frames=" + total
            )
            if (luma >= 110f && evTarget >= 0f) {
                // Scene sudah terang: frame uji ikut dipakai, tidak ada penambahan eksposur.
                collectNightFrames(mutableListOf(probe), total, onProgress, done, null)
            } else {
                val darkness = (1f - luma / 120f).coerceIn(0f, 1f)
                applyNightBoost(darkness, evTarget)
                onProgress("Night Sight — menyesuaikan eksposur…")
                android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                    collectNightFrames(mutableListOf(), total, onProgress, done, null)
                }, 700)
            }
        }
    }

    /**
     * HDR+ software (exposure bracketing + fusion): frame normal sebagai acuan, frame gelap untuk
     * menyelamatkan langit/lampu, dan (Enhanced) frame terang untuk bayangan. Semua dijajarkan lalu
     * digabung per piksel di NightProcessor, sehingga warna dan kecerahan tetap natural.
     */
    fun captureHdr(enhanced: Boolean, onProgress: (String) -> Unit, done: (Boolean, String?, android.net.Uri?) -> Unit) {
        if (nightBusy) return
        nightBusy = true
        // Pasangan (EV, jumlah frame). Frame pertama harus EV 0 karena menjadi acuan.
        val plan = if (enhanced) listOf(0f to 2, -1.5f to 2, 1f to 2, 2f to 1) else listOf(0f to 2, -1.5f to 1, 1f to 2)
        onProgress("HDR+ — tahan HP tetap diam")
        collectHdrFrames(plan, 0, mutableListOf(), NightProcessor.HdrSettings(enhanced), onProgress, done)
    }

    private fun collectHdrFrames(
        plan: List<Pair<Float, Int>>,
        step: Int,
        frames: MutableList<NightProcessor.Frame>,
        settings: NightProcessor.HdrSettings,
        onProgress: (String) -> Unit,
        done: (Boolean, String?, android.net.Uri?) -> Unit
    ) {
        val total = plan.sumOf { it.second }
        if (step >= plan.size) {
            clearNightBoost()
            onProgress("Memproses HDR+…")
            NightProcessor.process(appContext, frames, settings) { uri, error ->
                if (uri != null) finishNight(done, true, null, uri)
                else finishNight(done, false, error ?: "unknown", null)
            }
            return
        }
        setExposureEv(plan[step].first)
        // Beri waktu AE menyesuaikan eksposur baru (tidak perlu untuk EV 0 di awal).
        val wait = if (step == 0) 0L else 450L
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            grabHdrGroup(plan[step].second, plan[step].first, frames, total, onProgress) { ok, error ->
                if (!ok && frames.isEmpty()) finishNight(done, false, error ?: "Frame tidak terbaca", null)
                else collectHdrFrames(plan, step + 1, frames, settings, onProgress, done)
            }
        }, wait)
    }

    private fun grabHdrGroup(
        count: Int,
        ev: Float,
        frames: MutableList<NightProcessor.Frame>,
        total: Int,
        onProgress: (String) -> Unit,
        next: (Boolean, String?) -> Unit
    ) {
        if (count <= 0) {
            next(true, null)
            return
        }
        grabFrame { frame, error ->
            if (frame == null) {
                next(false, error)
                return@grabFrame
            }
            frames.add(NightProcessor.Frame(frame.jpeg, frame.rotation, frame.crop, ev))
            onProgress("HDR+ " + frames.size + "/" + total + " — tahan HP tetap diam")
            grabHdrGroup(count - 1, ev, frames, total, onProgress, next)
        }
    }

    /** Pasang kompensasi eksposur (EV) sedekat mungkin dengan target. */
    private fun setExposureEv(targetEv: Float) {
        try {
            val info = controller.cameraInfo
            val control = controller.cameraControl
            if (info == null || control == null) return
            val exposure = info.exposureState
            val step = exposure.exposureCompensationStep.toFloat()
            if (!exposure.isExposureCompensationSupported || step <= 0f) return
            val range = exposure.exposureCompensationRange
            control.setExposureCompensationIndex(Math.round(targetEv / step).coerceIn(range.lower, range.upper))
        } catch (error: Throwable) {
            Log.w("GwixCamera", "Exposure bracket failed", error)
        }
    }

    /**
     * EV capture malam dari statistik frame uji. Ada lampu hampir clip -> EV negatif (-0,5..-2) agar lampu tidak
     * meledak sebelum merge (frame yang sudah clip tidak bisa dipulihkan); selebihnya EV positif kecil sesuai gelapnya scene.
     * Bayangan diangkat belakangan di NightProcessor, bukan dengan eksposur berlebih.
     */
    private fun nightEvFor(stats: NightProcessor.NightStats): Float {
        val clip = stats.clipFrac
        val highlightEv = when {
            clip > 0.020f -> -2.0f
            clip > 0.005f -> -1.5f
            clip > 0.001f -> -1.0f
            clip > 0.0002f -> -0.5f
            else -> 0f
        }
        if (highlightEv < 0f) return highlightEv
        val darkness = (1f - stats.mean / 120f).coerceIn(0f, 1f)
        return 0.8f * darkness
    }

    private fun applyNightBoost(darkness: Float, targetEv: Float) {
        try {
            val info = controller.cameraInfo
            val control = controller.cameraControl
            if (info != null && control != null) {
                val exposure = info.exposureState
                if (exposure.isExposureCompensationSupported) {
                    val step = exposure.exposureCompensationStep.toFloat()
                    if (step > 0f) {
                        val range = exposure.exposureCompensationRange
                        val index = Math.round(targetEv / step).coerceIn(range.lower, range.upper)
                        control.setExposureCompensationIndex(index)
                        Log.i("GwixCamera", "night EV: target=" + targetEv + " step=" + step + " index=" + index + " range=" + range)
                    }
                }
            }
        } catch (error: Throwable) {
            Log.w("GwixCamera", "Night exposure boost failed", error)
        }
        // Hanya saat benar-benar gelap, izinkan waktu rana lebih panjang.
        if (darkness > 0.20f) setLongExposure(true)
    }

    private fun clearNightBoost() {
        setLongExposure(false)
        resetExposureCompensation()
    }

    private fun finishNight(done: (Boolean, String?, android.net.Uri?) -> Unit, ok: Boolean, error: String?, uri: android.net.Uri?) {
        nightBusy = false
        clearNightBoost()
        if (ok) photoChanged(uri)
        done(ok, error, uri)
    }

    private fun collectNightFrames(
        frames: MutableList<NightProcessor.Frame>,
        total: Int,
        onProgress: (String) -> Unit,
        done: (Boolean, String?, android.net.Uri?) -> Unit,
        hdr: NightProcessor.HdrSettings?
    ) {
        val label = if (hdr != null) "HDR+" else "Night Sight"
        if (frames.size >= total) {
            clearNightBoost()
            onProgress("Memproses " + label + "…")
            NightProcessor.process(appContext, frames, hdr) { uri, error ->
                if (uri != null) finishNight(done, true, null, uri)
                else finishNight(done, false, error ?: "unknown", null)
            }
            return
        }
        grabFrame { frame, error ->
            if (frame == null) {
                if (frames.isEmpty()) finishNight(done, false, error ?: "Frame tidak terbaca", null)
                else collectNightFrames(frames, frames.size, onProgress, done, hdr) // pakai yang sudah ada
                return@grabFrame
            }
            frames.add(frame)
            onProgress(label + " " + frames.size + "/" + total + " — tahan HP tetap diam")
            collectNightFrames(frames, total, onProgress, done, hdr)
        }
    }

    /** Ambil satu frame JPEG ke memori. */
    private fun grabFrame(callback: (NightProcessor.Frame?, String?) -> Unit) {
        try {
            controller.takePicture(
                ContextCompat.getMainExecutor(appContext),
                object : ImageCapture.OnImageCapturedCallback() {
                    override fun onCaptureSuccess(image: ImageProxy) {
                        val frame = try {
                            val buffer = image.planes[0].buffer
                            val bytes = ByteArray(buffer.remaining())
                            buffer.get(bytes)
                            NightProcessor.Frame(bytes, image.imageInfo.rotationDegrees, android.graphics.Rect(image.cropRect))
                        } catch (error: Throwable) {
                            Log.e("GwixCamera", "Night frame read failed", error)
                            null
                        } finally {
                            image.close()
                        }
                        callback(frame, if (frame == null) "Frame tidak terbaca" else null)
                    }

                    override fun onError(error: ImageCaptureException) {
                        Log.e("GwixCamera", "Night frame capture failed: " + error.javaClass.simpleName, error)
                        callback(null, error.javaClass.simpleName + ": " + (error.message ?: "unknown"))
                    }
                }
            )
        } catch (error: Exception) {
            Log.e("GwixCamera", "Night capture exception", error)
            callback(null, error.javaClass.simpleName + ": " + (error.message ?: "unknown"))
        }
    }

    private fun resetExposureCompensation() {
        runCatching {
            controller.cameraControl?.setExposureCompensationIndex(0)
        }.onFailure { Log.w("GwixCamera", "Could not reset exposure compensation", it) }
    }

    fun enablePortraitMode(): Boolean {
        val active = extensionsManager != null && enableExtension(ExtensionMode.BOKEH)
        portraitExtensionActive = active
        if (!active) disableExtensions()
        return active
    }

    fun disableExtensions() {
        portraitExtensionActive = false
        runCatching { controller.cameraSelector = baseSelector() }
            .onFailure { Log.e("GwixCamera", "Unable to disable camera extension", it) }
    }

    fun switchCamera() {
        if (recording != null) {
            recording?.stop()
            recording = null
        }
        disableNightSight()
        front = !front
        controller.cameraSelector = baseSelector()
        controller.imageCaptureFlashMode = ImageCapture.FLASH_MODE_OFF
        runCatching { controller.enableTorch(false) }
    }

    fun hasFlash(): Boolean = runCatching { controller.cameraInfo?.hasFlashUnit() == true }.getOrDefault(false)

    fun setLightMode(mode: String) {
        val flashOn = mode.trim().equals("flash", ignoreCase = true) && hasFlash()
        controller.imageCaptureFlashMode =
            if (flashOn) ImageCapture.FLASH_MODE_ON else ImageCapture.FLASH_MODE_OFF
        if (!flashOn) {
            runCatching { controller.enableTorch(false) }
                .onFailure { Log.w("GwixCamera", "Could not switch torch off", it) }
        }
    }

    /** Rasio foto dan preview: "4:3" atau "16:9" (nilai lama "full" diperlakukan sebagai 16:9). */
    fun setRatio(ratio: String) {
        val aspect = if (ratio == "4:3") AspectRatio.RATIO_4_3 else AspectRatio.RATIO_16_9
        runCatching {
            val size = androidx.camera.view.CameraController.OutputSize(aspect)
            controller.previewTargetSize = size
            controller.imageCaptureTargetSize = size
        }.onFailure { Log.e("GwixCamera", "Unable to set ratio " + ratio, it) }
    }

    fun setZoom(value: Float) {
        val state = controller.zoomState.value ?: return
        val safe = value.coerceIn(state.minZoomRatio, state.maxZoomRatio)
        runCatching { controller.setZoomRatio(safe) }
            .onFailure { Log.e("GwixCamera", "setZoomRatio failed: " + it.javaClass.simpleName, it) }
    }

    fun toggleVideo(message: (String) -> Unit): Boolean {
        if (recording != null) {
            recording?.stop()
            recording = null
            message("Menghentikan rekaman…")
            return false
        }
        return try {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME,
                    "GWIX_VIDEO_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".mp4")
                put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/GwixR30")
            }
            val output = MediaStoreOutputOptions.Builder(
                appContext.contentResolver, MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            ).setContentValues(values).build()
            val audioGranted = ContextCompat.checkSelfPermission(
                appContext, android.Manifest.permission.RECORD_AUDIO
            ) == android.content.pm.PackageManager.PERMISSION_GRANTED
            recording = controller.startRecording(
                output,
                if (audioGranted) AudioConfig.create(true) else AudioConfig.AUDIO_DISABLED,
                ContextCompat.getMainExecutor(appContext),
                Consumer { event ->
                    if (event is VideoRecordEvent.Finalize) {
                        recording = null
                        if (event.hasError()) {
                            Log.e("GwixCamera", "Video finalize error: " + event.error, event.cause)
                            message("Video gagal: " + event.error)
                        } else {
                            message("Video tersimpan di Movies/GwixR30")
                        }
                    }
                }
            )
            message(if (audioGranted) "Merekam video dengan audio" else "Izin mikrofon belum diberikan, video tanpa audio")
            true
        } catch (error: Exception) {
            recording = null
            Log.e("GwixCamera", "Video start failed: " + error.javaClass.simpleName, error)
            message("Video gagal: " + error.javaClass.simpleName)
            false
        }
    }

    fun capture(done: (Boolean, String?, android.net.Uri?) -> Unit) {
        try {
            controller.takePicture(
                MediaStoreSaver.outputOptions(appContext),
                ContextCompat.getMainExecutor(appContext),
                object : ImageCapture.OnImageSavedCallback {
                    override fun onImageSaved(result: ImageCapture.OutputFileResults) {
                        MediaStoreSaver.publish(appContext, result.savedUri)
                        photoChanged(result.savedUri)
                        done(true, null, result.savedUri)
                    }
                    override fun onError(error: ImageCaptureException) {
                        Log.e("GwixCamera", "Photo capture failed: " + error.javaClass.simpleName, error)
                        done(false, error.javaClass.simpleName + ": " + (error.message ?: "unknown"), null)
                    }
                }
            )
        } catch (error: Exception) {
            Log.e("GwixCamera", "Photo capture exception: " + error.javaClass.simpleName, error)
            done(false, error.javaClass.simpleName + ": " + (error.message ?: "unknown"), null)
        }
    }

    fun capturePortrait(done: (Boolean, String?, android.net.Uri?) -> Unit) {
        if (portraitExtensionActive) {
            capture(done)
            return
        }
        capture { success, error, uri ->
            if (!success || uri == null) {
                done(success, error, uri)
                return@capture
            }
            PortraitProcessor.process(appContext, uri) { processed ->
                photoChanged(uri)
                if (processed) {
                    done(true, null, uri)
                } else {
                    done(true, "Efek Portrait gagal diterapkan. Foto asli tetap disimpan.", uri)
                }
            }
        }
    }
}

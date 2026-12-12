package com.gwix.r30.camera

import android.content.ContentValues
import android.content.Context
import android.provider.MediaStore
import android.util.Log
import androidx.camera.core.CameraSelector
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
import androidx.core.util.Consumer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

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

    private var front = false
    private val appContext = context.applicationContext
    private var recording: Recording? = null
    private var extensionsManager: ExtensionsManager? = null
    private var extensionsLoading = false
    private var portraitExtensionActive = false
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

    fun extensionDiagnostics(): String {
        val manager = extensionsManager
        val selector = baseSelector()
        val night = runCatching {
            manager?.isExtensionAvailable(selector, ExtensionMode.NIGHT) == true
        }.getOrDefault(false)
        val hdr = runCatching {
            manager?.isExtensionAvailable(selector, ExtensionMode.HDR) == true
        }.getOrDefault(false)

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
        if (extensionsManager != null && enableExtension(ExtensionMode.NIGHT)) {
            resetExposureCompensation()
            return NightSightResult.OEM_EXTENSION
        }

        disableExtensions()
        val info = controller.cameraInfo ?: return NightSightResult.UNAVAILABLE
        val exposure = info.exposureState
        val range = exposure.exposureCompensationRange
        if (!exposure.isExposureCompensationSupported || range.upper <= 0) {
            return NightSightResult.UNAVAILABLE
        }
        val control = controller.cameraControl ?: return NightSightResult.UNAVAILABLE
        val target = exposureIndex.coerceIn(1, range.upper)
        return try {
            control.setExposureCompensationIndex(target)
            NightSightResult.EXPOSURE_FALLBACK
        } catch (error: Exception) {
            Log.e("GwixCamera", "Night exposure fallback failed", error)
            NightSightResult.UNAVAILABLE
        }
    }

    fun disableNightSight() {
        disableExtensions()
        resetExposureCompensation()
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
                if (processed) {
                    done(true, null, uri)
                } else {
                    done(true, "Efek Portrait gagal diterapkan. Foto asli tetap disimpan.", uri)
                }
            }
        }
    }
}

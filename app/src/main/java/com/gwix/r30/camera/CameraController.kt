package com.gwix.r30.camera

import android.content.ContentValues
import android.content.Context
import android.provider.MediaStore
import android.util.Log
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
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

    fun enableExtension(mode: Int): Boolean {
        val manager = extensionsManager ?: return false
        val baseSelector = if (front) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
        return try {
            if (!manager.isExtensionAvailable(baseSelector, mode)) {
                disableExtensions()
                false
            } else {
                val selector = manager.getExtensionEnabledCameraSelector(baseSelector, mode)
                controller.cameraSelector = selector
                controller.imageCaptureFlashMode = ImageCapture.FLASH_MODE_OFF
                true
            }
        } catch (error: Exception) {
            Log.e("GwixCamera", "Unable to enable camera extension mode $mode", error)
            disableExtensions()
            false
        }
    }

    fun disableExtensions() {
        val selector = if (front) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
        runCatching { controller.cameraSelector = selector }
            .onFailure { Log.e("GwixCamera", "Unable to disable camera extension", it) }
    }

    fun switchCamera() {
        if (recording != null) {
            recording?.stop()
            recording = null
        }
        disableExtensions()
        front = !front
        controller.cameraSelector = if (front) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
    }

    fun hasFlash(): Boolean = runCatching { controller.cameraInfo?.hasFlashUnit() == true }.getOrDefault(false)

    fun setLightMode(mode: String) {
        // Night Sight is an image-processing mode, not the camera flash.
        controller.imageCaptureFlashMode = when (mode.trim().lowercase()) {
            "flash" -> if (hasFlash()) ImageCapture.FLASH_MODE_ON else ImageCapture.FLASH_MODE_OFF
            else -> ImageCapture.FLASH_MODE_OFF
        }
    }

    fun setZoom(value: Float) {
        val state = controller.zoomState.value ?: return
        val safe = value.coerceIn(state.minZoomRatio, state.maxZoomRatio)
        runCatching { controller.setZoomRatio(safe) }
            .onFailure { Log.e("GwixCamera", "setZoomRatio failed: ${it.javaClass.simpleName}", it) }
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
                if (audioGranted) AudioConfig.AUDIO_ENABLED else AudioConfig.AUDIO_DISABLED,
                ContextCompat.getMainExecutor(appContext),
                Consumer { event ->
                    if (event is VideoRecordEvent.Finalize) {
                        recording = null
                        if (event.hasError()) {
                            Log.e("GwixCamera", "Video finalize error: ${event.error}", event.cause)
                            message("Video gagal: ${event.error}")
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
            Log.e("GwixCamera", "Video start failed: ${error.javaClass.simpleName}", error)
            message("Video gagal: ${error.javaClass.simpleName}")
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
                        Log.e("GwixCamera", "Photo capture failed: ${error.javaClass.simpleName}", error)
                        done(false, error.javaClass.simpleName + ": " + (error.message ?: "unknown"), null)
                    }
                }
            )
        } catch (error: Exception) {
            Log.e("GwixCamera", "Photo capture exception: ${error.javaClass.simpleName}", error)
            done(false, error.javaClass.simpleName + ": " + (error.message ?: "unknown"), null)
        }
    }
}
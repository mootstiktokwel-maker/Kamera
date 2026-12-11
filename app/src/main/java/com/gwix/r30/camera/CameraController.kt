package com.gwix.r30.camera

import android.content.Context
import android.util.Log
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.view.LifecycleCameraController
import androidx.core.content.ContextCompat

class CameraController(context: Context) {
    val controller = LifecycleCameraController(context).apply {
        setEnabledUseCases(LifecycleCameraController.IMAGE_CAPTURE)
        imageCaptureMode = ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY
        imageCaptureFlashMode = ImageCapture.FLASH_MODE_OFF
    }
    private var front = false
    private val appContext = context.applicationContext

    fun switchCamera() {
        front = !front
        controller.cameraSelector = if (front) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
    }

    fun hasFlash(): Boolean = runCatching { controller.cameraInfo?.hasFlashUnit() == true }.getOrDefault(false)

    fun setLightMode(mode: String) {
        controller.imageCaptureFlashMode = when (mode) {
            "Flash" -> if (hasFlash()) ImageCapture.FLASH_MODE_ON else ImageCapture.FLASH_MODE_OFF
            "Night" -> ImageCapture.FLASH_MODE_AUTO
            else -> ImageCapture.FLASH_MODE_OFF
        }
    }

    fun setZoom(value: Float) {
        val state = controller.zoomState.value ?: return
        val safe = value.coerceIn(state.minZoomRatio, state.maxZoomRatio)
        runCatching { controller.setZoomRatio(safe) }
            .onFailure { Log.e("GwixCamera", "setZoomRatio failed: ${it.javaClass.simpleName}", it) }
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

package com.gwix.r30.camera
import android.content.Context
import androidx.camera.view.LifecycleCameraController
import androidx.camera.core.*
import androidx.core.content.ContextCompat
class CameraController(context:Context) {
 val controller=LifecycleCameraController(context).apply{setEnabledUseCases(LifecycleCameraController.IMAGE_CAPTURE);imageCaptureMode=ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY}
 private var front=false
 fun switchCamera(){front=!front;controller.cameraSelector=if(front)CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA}
 fun setZoom(v:Float){runCatching{controller.setZoomRatio(v)}}
 fun capture(c:Context,done:(Boolean,String?)->Unit){runCatching{controller.takePicture(MediaStoreSaver.outputOptions(c),ContextCompat.getMainExecutor(c),object:ImageCapture.OnImageSavedCallback{override fun onImageSaved(r:ImageCapture.OutputFileResults)=done(true,null);override fun onError(e:ImageCaptureException)=done(false,e.message)})}.onFailure{done(false,it.message)}}
}
package com.gwix.r30.camera
import android.content.Context
import androidx.camera.core.CameraSelector
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.extensions.ExtensionsManager
import androidx.camera.extensions.ExtensionMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
data class CameraCapabilities(val flash:Boolean,val front:Boolean,val nightExtension:Boolean,val minZoom:Float,val maxZoom:Float)
object CameraCapabilitiesReader {
 suspend fun read(c:Context)=withContext(Dispatchers.Main) {
  val p=ProcessCameraProvider.getInstance(c).get()
  val back=p.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA); val front=p.hasCamera(CameraSelector.DEFAULT_FRONT_CAMERA)
  val info=if(back)p.availableCameraInfos.firstOrNull() else null; val z=info?.zoomState?.value
  val m=runCatching{ExtensionsManager.getInstanceAsync(c,p).get()}.getOrNull()
  val night=runCatching{m?.isExtensionAvailable(CameraSelector.DEFAULT_BACK_CAMERA,ExtensionMode.NIGHT)==true}.getOrDefault(false)
  CameraCapabilities(info?.hasFlashUnit()==true,front,night,z?.minZoomRatio?:1f,z?.maxZoomRatio?:1f)
 }
}
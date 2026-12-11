package com.gwix.r30.camera
import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.provider.MediaStore
import androidx.camera.core.ImageCapture
import java.text.SimpleDateFormat
import java.util.*
object MediaStoreSaver {
 fun outputOptions(c:Context):ImageCapture.OutputFileOptions {
  val v=ContentValues().apply{put(MediaStore.MediaColumns.DISPLAY_NAME,"GWIX_"+SimpleDateFormat("yyyyMMdd_HHmmss",Locale.US).format(Date())+".jpg");put(MediaStore.MediaColumns.MIME_TYPE,"image/jpeg");if(Build.VERSION.SDK_INT>=29)put(MediaStore.Images.Media.RELATIVE_PATH,"Pictures/Gwix R30")}
  val uri=c.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI,v)?:error("Tidak bisa membuat foto")
  return ImageCapture.OutputFileOptions.Builder(c.contentResolver,uri,v).build()
 }
}
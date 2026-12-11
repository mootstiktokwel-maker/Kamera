package com.gwix.r30
import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.core.content.ContextCompat
import com.gwix.r30.camera.CameraController
import com.gwix.r30.config.ConfigManager
import com.gwix.r30.ui.CameraScreen
import com.gwix.r30.ui.theme.GwixTheme
class MainActivity:ComponentActivity(){
 private lateinit var configs:ConfigManager;private lateinit var camera:CameraController
 private val picker=registerForActivityResult(ActivityResultContracts.OpenDocument()){uri->if(uri!=null)runCatching{contentResolver.openInputStream(uri)?.use{it.readBytes()}?:error("File tidak terbaca")}.onSuccess{bytes->configs.importJson(bytes).onSuccess{toast("Config diimpor")}.onFailure{toast(it.message?:"Config rusak")}}.onFailure{toast(it.message?:"Gagal membaca file")}}
 private val audioPermission=registerForActivityResult(ActivityResultContracts.RequestPermission()){if(ContextCompat.checkSelfPermission(this,Manifest.permission.CAMERA)==PackageManager.PERMISSION_GRANTED)recreate()}
 private val permissions=registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()){if(it[Manifest.permission.CAMERA]==true){if(ContextCompat.checkSelfPermission(this,Manifest.permission.RECORD_AUDIO)!=PackageManager.PERMISSION_GRANTED)audioPermission.launch(Manifest.permission.RECORD_AUDIO) else recreate()}}
 private fun toast(s:String){Toast.makeText(this,s,Toast.LENGTH_SHORT).show()}
 override fun onCreate(savedInstanceState:Bundle?){super.onCreate(savedInstanceState);configs=ConfigManager(this);camera=CameraController(this)
 if(ContextCompat.checkSelfPermission(this,Manifest.permission.CAMERA)!=PackageManager.PERMISSION_GRANTED)permissions.launch(arrayOf(Manifest.permission.CAMERA))
 if(ContextCompat.checkSelfPermission(this,Manifest.permission.RECORD_AUDIO)!=PackageManager.PERMISSION_GRANTED)audioPermission.launch(Manifest.permission.RECORD_AUDIO)
 setContent{val active by configs.active.collectAsState();val list by configs.configs.collectAsState();GwixTheme{CameraScreen(active,list,camera,camera.controller.cameraInfo?.hasFlashUnit()==true,configs::select,{picker.launch(arrayOf("application/json","text/json"))},{configs.delete(it)},{camera.capture{ok,e,uri->toast(if(ok)"Foto disimpan" else "Gagal: $e")}},{toast(it)})}}
 }
}
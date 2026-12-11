package com.gwix.r30.config
import android.content.Context
import com.google.gson.Gson
import com.gwix.r30.model.CameraConfig
import kotlinx.coroutines.flow.*
import java.io.File
class ConfigManager(private val c:Context) {
 private val gson=Gson()
 private val _configs=MutableStateFlow<List<CameraConfig>>(emptyList())
 val configs:StateFlow<List<CameraConfig>> = _configs.asStateFlow()
 private val _active=MutableStateFlow(CameraConfig())
 val active:StateFlow<CameraConfig> = _active.asStateFlow()
 init { load() }
 private fun load() {
  val built=listOf("default.json","ultrawide.json").mapNotNull { n -> runCatching { c.assets.open("configs/$n").bufferedReader().use{gson.fromJson(it,CameraConfig::class.java)} }.getOrNull()?.takeIf{it.isValid()} }
  val imported=File(c.filesDir,"configs").listFiles()?.filter{it.extension=="json"}?.mapNotNull{f->runCatching{gson.fromJson(f.readText(),CameraConfig::class.java).copy(imported=true)}.getOrNull()?.takeIf{it.isValid()}}?:emptyList()
  _configs.value=built+imported
  val name=c.getSharedPreferences("gwix",0).getString("active","Default")
  _active.value=_configs.value.firstOrNull{it.name==name}?:_configs.value.first()
 }
 fun select(v:CameraConfig){if(v.isValid()){_active.value=v;c.getSharedPreferences("gwix",0).edit().putString("active",v.name).apply()}}
 fun importJson(bytes:ByteArray):Result<CameraConfig> = runCatching {
  val v=gson.fromJson(bytes.toString(Charsets.UTF_8),CameraConfig::class.java)?:error("Config kosong/rusak")
  require(v.isValid()){"Format config tidak valid"}
  val d=File(c.filesDir,"configs").apply{mkdirs()}; val n=v.name.replace(Regex("[^A-Za-z0-9_-]"),"_").take(40)
  File(d,"$n.json").writeBytes(bytes); load(); v.copy(imported=true)
 }
 fun delete(v:CameraConfig):Boolean { if(!v.imported)return false
  val n=v.name.replace(Regex("[^A-Za-z0-9_-]"),"_").take(40); val ok=File(File(c.filesDir,"configs"),"$n.json").delete(); if(ok)load(); return ok
 }
}
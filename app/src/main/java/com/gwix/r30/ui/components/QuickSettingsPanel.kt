package com.gwix.r30.ui.components
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.gwix.r30.model.CameraConfig
@Composable fun QuickSettingsPanel(c:CameraConfig,flash:Boolean,onChange:(CameraConfig)->Unit,onMore:()->Unit,onConfig:()->Unit){
 Surface(color=MaterialTheme.colorScheme.surface,shape=RoundedCornerShape(28.dp),modifier=Modifier.fillMaxWidth().padding(8.dp)){Column(Modifier.padding(16.dp),verticalArrangement=Arrangement.spacedBy(8.dp)){
 RowSetting("More light",if(c.flash)"Flash" else "Night Sight",listOf("Off","Night","Flash")){onChange(c.copy(flash=it=="Flash"))}
 RowSetting("HDR+",c.hdr,listOf("off","on","enhanced")){onChange(c.copy(hdr=it))}
 RowSetting("Timer",c.timer,listOf("off","3","10")){onChange(c.copy(timer=it))}
 RowSetting("Ratio",c.ratio,listOf("4:3","16:9","full")){onChange(c.copy(ratio=it))}
 RowSetting("Config",c.name,listOf("Pilih")){onConfig()}
 Button(onClick=onMore,modifier=Modifier.align(androidx.compose.ui.Alignment.End)){Text("More settings")}
 }}
}
@Composable private fun RowSetting(label:String,value:String,opts:List<String>,pick:(String)->Unit){Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween,verticalAlignment=androidx.compose.ui.Alignment.CenterVertically){Column(Modifier.weight(1f)){Text(label);Text(value,color=MaterialTheme.colorScheme.primary)};Row{opts.forEach{FilledTonalButton(onClick={pick(it)},contentPadding=PaddingValues(6.dp)){Text(it.take(3).uppercase())}}}}}
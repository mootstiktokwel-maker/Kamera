package com.gwix.r30.ui.components
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.gwix.r30.model.CameraConfig
@OptIn(ExperimentalMaterial3Api::class)
@Composable fun ConfigBottomSheet(items:List<CameraConfig>,active:CameraConfig,select:(CameraConfig)->Unit,import:()->Unit,delete:(CameraConfig)->Unit,dismiss:()->Unit){ModalBottomSheet(onDismissRequest=dismiss){Column(Modifier.fillMaxWidth().padding(20.dp)){Text("Config kamera",style=MaterialTheme.typography.titleLarge);items.forEach{v->Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween){TextButton(onClick={select(v);dismiss()}){Column{Text((if(v==active)"✓ " else "")+v.name);Text(v.description,style=MaterialTheme.typography.bodySmall)}};if(v.imported)TextButton(onClick={delete(v)}){Text("Hapus")}}};Button(onClick=import,modifier=Modifier.fillMaxWidth()){Text("Import config")};Spacer(Modifier.height(16.dp))}}}
package com.gwix.r30.ui.components
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cached
import androidx.compose.material.icons.filled.Nightlight
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
@Composable fun ShutterControls(night:Boolean,capture:()->Unit,switch:()->Unit,gallery:()->Unit,thumbnail:androidx.compose.ui.graphics.ImageBitmap?=null){Row(Modifier.fillMaxWidth().padding(24.dp),horizontalArrangement=Arrangement.SpaceBetween,verticalAlignment=Alignment.CenterVertically){IconButton(onClick=switch,modifier=Modifier.size(70.dp)){Icon(Icons.Default.Cached,"Ganti kamera",modifier=Modifier.size(40.dp))};Surface(onClick=capture,shape=CircleShape,color=MaterialTheme.colorScheme.onBackground,modifier=Modifier.size(104.dp)){Box(contentAlignment=Alignment.Center){Surface(shape=CircleShape,color=MaterialTheme.colorScheme.background,modifier=Modifier.size(82.dp)){Box(contentAlignment=Alignment.Center){if(night)Icon(Icons.Default.Nightlight,null,tint=MaterialTheme.colorScheme.primary)}}}};Surface(onClick=gallery,shape=CircleShape,color=MaterialTheme.colorScheme.surfaceVariant,modifier=Modifier.size(70.dp)){if(thumbnail!=null)androidx.compose.foundation.Image(bitmap=thumbnail,contentDescription="Foto terakhir",contentScale=androidx.compose.ui.layout.ContentScale.Crop,modifier=Modifier.fillMaxSize())}}}
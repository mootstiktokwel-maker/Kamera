package com.gwix.r30.ui.components
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
@Composable fun ModeSelector(selected:String,pick:(String)->Unit){Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(12.dp),horizontalArrangement=Arrangement.spacedBy(10.dp)){listOf("Night","Portrait","Camera","Video","Modes").forEach{label->val key=if(label=="Night")"night" else label.lowercase();if(selected==key)Button(onClick={pick(key)}){Text(label)}else TextButton(onClick={pick(key)}){Text(label,color=MaterialTheme.colorScheme.onBackground)}}}}
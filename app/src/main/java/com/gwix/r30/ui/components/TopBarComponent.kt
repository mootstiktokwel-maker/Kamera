package com.gwix.r30.ui.components
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MoreHoriz
import androidx.compose.material.icons.filled.Nightlight
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
@Composable fun TopBarComponent(onSettings:()->Unit){Row(Modifier.fillMaxWidth().padding(20.dp),horizontalArrangement=Arrangement.SpaceBetween,verticalAlignment=Alignment.CenterVertically){Surface(shape=CircleShape,color=MaterialTheme.colorScheme.primary){Icon(Icons.Default.Nightlight,null,tint=MaterialTheme.colorScheme.onPrimary,modifier=Modifier.padding(9.dp).size(22.dp))};Text("⌄",style=MaterialTheme.typography.headlineMedium);IconButton(onClick=onSettings){Icon(Icons.Default.MoreHoriz,"Menu")}}}
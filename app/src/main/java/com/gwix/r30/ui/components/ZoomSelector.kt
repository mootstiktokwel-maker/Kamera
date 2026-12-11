package com.gwix.r30.ui.components
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
@Composable fun ZoomSelector(options:List<Float>,selected:Float,onSelect:(Float)->Unit){Surface(color=MaterialTheme.colorScheme.surface,shape=RoundedCornerShape(40.dp)){Row(Modifier.padding(4.dp)){options.distinct().sorted().forEach{v->TextButton(onClick={onSelect(v)},colors=ButtonDefaults.textButtonColors(containerColor=if(v==selected)MaterialTheme.colorScheme.onBackground else MaterialTheme.colorScheme.surface)){Text(v.toString()+"x")}}}}}
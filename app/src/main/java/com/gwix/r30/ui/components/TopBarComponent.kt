package com.gwix.r30.ui.components

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MoreHoriz
import androidx.compose.material.icons.filled.Nightlight
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

private val GwixBlue = Color(0xFF64D8FF)

@Composable
fun TopBarComponent(
    night: Boolean,
    onNightToggle: () -> Unit,
    onSettings: () -> Unit,
    onQuickSettings: () -> Unit
) {
    var settingsExpanded by remember { mutableStateOf(false) }
    Row(
        Modifier.fillMaxWidth().padding(20.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        IconButton(onClick = onNightToggle) {
            Surface(shape = CircleShape, color = if (night) GwixBlue.copy(alpha = 0.22f) else Color(0xFF20242A)) {
                Icon(
                    Icons.Default.Nightlight,
                    contentDescription = if (night) "Nonaktifkan Night Sight" else "Aktifkan Night Sight",
                    tint = GwixBlue,
                    modifier = Modifier.padding(9.dp).size(22.dp)
                )
            }
        }
        Box {
            TextButton(onClick = { settingsExpanded = true }) {
                Text("⌄", style = MaterialTheme.typography.headlineMedium, color = Color.White)
            }
            DropdownMenu(
                expanded = settingsExpanded,
                onDismissRequest = { settingsExpanded = false }
            ) {
                DropdownMenuItem(
                    text = { Text("Settings") },
                    onClick = {
                        settingsExpanded = false
                        onSettings()
                    }
                )
            }
        }
        IconButton(onClick = onQuickSettings) {
            Icon(Icons.Default.MoreHoriz, contentDescription = "Pengaturan cepat", tint = GwixBlue)
        }
    }
}

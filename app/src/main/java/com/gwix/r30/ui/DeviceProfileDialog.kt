package com.gwix.r30.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.gwix.r30.camera.DeviceCameraProfileReader
import com.gwix.r30.camera.CapabilityStatus
import com.gwix.r30.camera.DeviceCameraProfile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
fun DeviceProfileDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    var profile by remember { mutableStateOf<DeviceCameraProfile?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(true) }

    LaunchedEffect(Unit) {
        val result = withContext(Dispatchers.IO) {
            runCatching {
                DeviceCameraProfileReader.read(context)
            }
        }
        result.onSuccess { profile = it }.onFailure {
            error = it.message ?: "Tidak dapat membaca kemampuan kamera."
        }
        loading = false
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Camera compatibility") },
        text = {
            Column(
                Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                if (loading) {
                    CircularProgressIndicator()
                    Text("Membaca metadata Camera2…")
                } else if (error != null) {
                    Text(error ?: "Unknown error", color = MaterialTheme.colorScheme.error)
                } else {
                    val p = profile
                    if (p != null) {
                        Text(p.deviceName, style = MaterialTheme.typography.titleMedium)
                        Text("Hardware level: ${p.hardwareLevel}")
                        Text("Camera IDs: ${p.availableCameraIds}")
                        Text("Rear camera used for profile: ${p.cameraId}")
                        Text("Exposure: ${p.exposureRange}")
                        Text("ISO: ${p.isoRange}")
                        Text("RAW output sizes: ${p.rawOutputSizes}")
                        Text(
                            "Status menunjukkan dukungan yang diumumkan Camera2. Fitur belum tentu aktif di pipeline foto GWIX.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        p.capabilities.forEach { item ->
                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    val (symbol, tint) = when (item.status) {
                                        CapabilityStatus.SUPPORTED -> "✓" to MaterialTheme.colorScheme.primary
                                        CapabilityStatus.PARTIAL -> "◐" to MaterialTheme.colorScheme.tertiary
                                        CapabilityStatus.UNSUPPORTED -> "✕" to MaterialTheme.colorScheme.error
                                    }
                                    Text(symbol, color = tint)
                                    Text(item.title, style = MaterialTheme.typography.titleSmall)
                                }
                                Text(
                                    item.detail,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(start = 22.dp)
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Tutup") }
        }
    )
}

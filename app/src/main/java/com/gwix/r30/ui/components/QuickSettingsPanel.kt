package com.gwix.r30.ui.components

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.gwix.r30.model.CameraConfig

@Composable
fun QuickSettingsPanel(
    c: CameraConfig,
    flash: Boolean,
    onChange: (CameraConfig) -> Unit,
    onMore: () -> Unit,
    onConfig: () -> Unit,
    onHdrPlusInfo: () -> Unit
) {
    Surface(
        color = MaterialTheme.colorScheme.surface,
        shape = RoundedCornerShape(28.dp),
        modifier = Modifier.fillMaxWidth().padding(8.dp)
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            val lightOptions = if (flash) listOf("off", "flash") else listOf("off")
            RowSetting(
                "More light",
                if (c.lightMode.equals("flash", true)) "Flash" else "Off",
                lightOptions
            ) { onChange(c.copy(lightMode = it.lowercase(), flash = it.equals("flash", true))) }

            RowSetting("HDR", c.hdr, listOf("off", "on", "enhanced")) {
                onChange(c.copy(hdr = it))
            }
            Text(
                "HDR memakai pemrosesan OEM jika kamera mendukung. Ini berbeda dari HDR+ Google.",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            RowSetting("HDR+", "Tidak tersedia", listOf("info")) {
                onHdrPlusInfo()
            }
            RowSetting("Timer", c.timer, listOf("off", "3", "10")) { onChange(c.copy(timer = it)) }
            RowSetting("Ratio", c.ratio, listOf("4:3", "16:9", "full")) { onChange(c.copy(ratio = it)) }
            Text(
                "Pilihan rasio saat ini mengatur bidang preview. Rasio file foto belum dipotong mengikuti pilihan.",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            RowSetting("Config", c.name, listOf("Pilih")) { onConfig() }
            Button(onClick = onMore, enabled = false, modifier = Modifier.align(androidx.compose.ui.Alignment.End)) {
                Text("More settings · belum tersedia")
            }
        }
    }
}

@Composable
private fun RowSetting(
    label: String,
    value: String,
    opts: List<String>,
    enabled: Boolean = true,
    pick: (String) -> Unit
) {
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = androidx.compose.ui.Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(label)
            Text(value, color = MaterialTheme.colorScheme.primary)
        }
        Row {
            opts.forEach { option ->
                FilledTonalButton(
                    onClick = { pick(option) },
                    enabled = enabled,
                    contentPadding = PaddingValues(6.dp)
                ) {
                    Text(option.take(3).uppercase())
                }
            }
        }
    }
}

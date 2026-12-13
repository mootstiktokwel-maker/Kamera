package com.gwix.r30.ui

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.graphics.ImageFormat
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.gwix.r30.camera.CameraController
import kotlin.math.roundToInt

private enum class SettingsPage(val title: String) {
    HOME("Settings"),
    CAMERA("Camera Settings"),
    PROCESSING("Processing & Tuning"),
    GENERAL("General Settings"),
    ABOUT("About GWIX R30")
}

private data class CameraChoice(
    val id: String,
    val facing: String,
    val label: String,
    val details: String,
    val rawDetails: String,
    val hardware: String
)

private data class ModeChoice(val value: Int, val label: String)

@Composable
fun SettingsScreen(
    hdrMode: String,
    camera: CameraController,
    onHdrModeChange: (String) -> Unit,
    onCompatibility: () -> Unit,
    onOpenConfigs: () -> Unit,
    shutterSoundEnabled: Boolean,
    onShutterSoundChange: (Boolean) -> Unit,
    isRecording: Boolean,
    onClose: () -> Unit,
    toast: (String) -> Unit
) {
    var page by remember { mutableStateOf(SettingsPage.HOME) }
    var cameraRefresh by remember { mutableIntStateOf(0) }
    BackHandler(enabled = true) {
        if (page == SettingsPage.HOME) onClose() else page = SettingsPage.HOME
    }

    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            TextButton(onClick = {
                if (page == SettingsPage.HOME) onClose() else page = SettingsPage.HOME
            }) { Text(if (page == SettingsPage.HOME) "Tutup" else "‹ Kembali") }
            Spacer(Modifier.width(8.dp))
            Text(page.title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        when (page) {
            SettingsPage.HOME -> SettingsHome(
                openCamera = { page = SettingsPage.CAMERA },
                openProcessing = { page = SettingsPage.PROCESSING },
                openCompatibility = onCompatibility,
                openConfigs = onOpenConfigs,
                openGeneral = { page = SettingsPage.GENERAL },
                openAbout = { page = SettingsPage.ABOUT }
            )
            SettingsPage.CAMERA -> CameraSettingsContent(
                camera = camera,
                isRecording = isRecording,
                onChanged = { cameraRefresh++ },
                toast = toast
            )
            SettingsPage.PROCESSING -> ProcessingSettingsContent(
                camera = camera,
                hdrMode = hdrMode,
                onHdrModeChange = onHdrModeChange,
                refreshKey = cameraRefresh,
                isRecording = isRecording,
                toast = toast
            )
            SettingsPage.GENERAL -> GeneralSettingsContent(
                shutterSoundEnabled = shutterSoundEnabled,
                onShutterSoundChange = onShutterSoundChange
            )
            SettingsPage.ABOUT -> AboutContent()
        }
    }
}

@Composable
private fun SettingsHome(
    openCamera: () -> Unit,
    openProcessing: () -> Unit,
    openCompatibility: () -> Unit,
    openConfigs: () -> Unit,
    openGeneral: () -> Unit,
    openAbout: () -> Unit
) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text("CAMERA", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
        SettingsTile("Camera Settings", "Camera ID, pilihan kamera, sensor, dan RAW", "📷", openCamera)
        SettingsTile("Camera Compatibility", "Periksa fitur yang diumumkan Camera2 perangkat", "✓", openCompatibility)
        Spacer(Modifier.height(4.dp))
        Text("PHOTO PROCESSING", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
        SettingsTile("Processing & Tuning", "HDR, exposure, noise reduction, detail, dan AWB", "⚙", openProcessing)
        SettingsTile("Config Settings", "Pilih, impor, dan kelola profil konfigurasi", "▤", openConfigs)
        Spacer(Modifier.height(4.dp))
        Text("APP", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
        SettingsTile("General Settings", "Preferensi suara shutter dan perilaku aplikasi", "⚙", openGeneral)
        SettingsTile("About GWIX R30", "Versi aplikasi dan informasi pengembang", "ⓘ", openAbout)
    }
}

@Composable
private fun SettingsTile(title: String, description: String, symbol: String, onClick: () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
    ) {
        Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(symbol, color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.headlineSmall)
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Text(description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Text("›", style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.primary)
        }
    }
}

private fun readCameraChoices(context: Context): List<CameraChoice> {
    val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    return manager.cameraIdList.mapNotNull { id ->
        runCatching {
            val chars = manager.getCameraCharacteristics(id)
            val facing = when (chars.get(CameraCharacteristics.LENS_FACING)) {
                CameraCharacteristics.LENS_FACING_BACK -> "BACK"
                CameraCharacteristics.LENS_FACING_FRONT -> "FRONT"
                else -> "OTHER"
            }
            val focalLabel = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
                ?.firstOrNull()?.let { "%.2f mm".format(it) } ?: "Tidak dilaporkan"
            val aperture = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)
                ?.firstOrNull()?.let { "f/%.1f".format(it) } ?: "Tidak dilaporkan"
            val sensor = chars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
                ?.let { "%.2f × %.2f mm".format(it.width, it.height) } ?: "Tidak dilaporkan"
            val rawSizes = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                ?.getOutputSizes(ImageFormat.RAW_SENSOR)
            val rawText = rawSizes?.joinToString { "${it.width}×${it.height}" } ?: "Tidak tersedia"
            val hardware = when (chars.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)) {
                CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY -> "LEGACY"
                CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> "LIMITED"
                CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> "FULL"
                CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> "LEVEL 3"
                CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_EXTERNAL -> "EXTERNAL"
                else -> "Unknown"
            }
            CameraChoice(
                id = id,
                facing = facing,
                label = if (facing == "BACK") "Rear / back" else if (facing == "FRONT") "Front / selfie" else "Other camera",
                details = "Focal length: $focalLabel  •  Aperture: $aperture  •  Sensor: $sensor",
                rawDetails = rawText,
                hardware = hardware
            )
        }.getOrNull()
    }
}

@Composable
private fun CameraSettingsContent(
    camera: CameraController,
    isRecording: Boolean,
    onChanged: () -> Unit,
    toast: (String) -> Unit
) {
    val context = LocalContext.current
    val choices = remember { readCameraChoices(context).filter { it.facing == "BACK" || it.facing == "FRONT" } }
    val activeId = camera.activeCameraId()
    var manualCameraId by remember { mutableStateOf(activeId.orEmpty()) }
    LaunchedEffect(activeId) { manualCameraId = activeId.orEmpty() }
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text("Pilih Camera ID dari daftar atau masukkan ID sistem secara manual.", color = MaterialTheme.colorScheme.onSurfaceVariant)
        OutlinedTextField(
            value = manualCameraId,
            onValueChange = { manualCameraId = it },
            modifier = Modifier.fillMaxWidth(),
            label = { Text("Custom Camera ID") },
            placeholder = { Text("Contoh: 0 atau 1") },
            singleLine = true,
            enabled = !isRecording
        )
        OutlinedButton(
            onClick = {
                val id = manualCameraId.trim()
                if (id.isEmpty()) {
                    toast("Masukkan Camera ID terlebih dahulu.")
                } else {
                    camera.selectCameraId(id)
                        .onSuccess {
                            manualCameraId = id
                            onChanged()
                            toast("Custom Camera ID $id berhasil diterapkan.")
                        }
                        .onFailure { toast(it.message ?: "Camera ID tidak bisa digunakan.") }
                }
            },
            modifier = Modifier.fillMaxWidth(),
            enabled = !isRecording && manualCameraId.isNotBlank()
        ) { Text("Terapkan Camera ID") }
        if (isRecording) {
            Text("Hentikan rekaman sebelum mengganti Camera ID agar sesi video tidak terputus.", color = MaterialTheme.colorScheme.tertiary)
        }
        OutlinedButton(
            onClick = {
                camera.resetCameraSelection()
                onChanged()
                toast("Pilihan kamera dikembalikan ke otomatis.")
            },
            modifier = Modifier.fillMaxWidth(),
            enabled = !isRecording
        ) { Text("Gunakan kamera otomatis (belakang)") }
        choices.forEach { choice ->
            val selected = choice.id == activeId
            Card(
                modifier = Modifier.fillMaxWidth().clickable(enabled = !isRecording) {
                    camera.selectCameraId(choice.id)
                        .onSuccess {
                            onChanged()
                            toast("Camera ID ${choice.id} dipilih.")
                        }
                        .onFailure { toast(it.message ?: "Kamera tidak bisa dipilih.") }
                },
                colors = CardDefaults.cardColors(
                    containerColor = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface
                )
            ) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("Camera ID ${choice.id} · ${choice.facing}", fontWeight = FontWeight.SemiBold)
                            Text(choice.label, style = MaterialTheme.typography.bodySmall)
                        }
                        Text(if (selected) "✓ AKTIF" else "PILIH", color = MaterialTheme.colorScheme.primary)
                    }
                    Text(choice.details, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text("Hardware: ${choice.hardware}  •  RAW: ${choice.rawDetails}", style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        Text(
            "Daftar berisi Camera ID yang diekspos Android. Beberapa lensa fisik dapat dikelompokkan di bawah satu ID oleh HAL perangkat. Informasi RAW di sini menunjukkan dukungan dan ukuran yang dilaporkan; pengambilan DNG belum diaktifkan melalui halaman ini.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        if (choices.isEmpty()) Text("Tidak ada Camera ID yang dapat dibaca.", color = MaterialTheme.colorScheme.error)
    }
}

private fun readModes(context: Context, cameraId: String?): Triple<List<ModeChoice>, List<ModeChoice>, List<ModeChoice>> {
    if (cameraId == null) return Triple(emptyList(), emptyList(), emptyList())
    return runCatching {
        val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val chars = manager.getCameraCharacteristics(cameraId)
        val noise = chars.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES)
            ?.map { value -> ModeChoice(value, when (value) {
                CameraMetadata.NOISE_REDUCTION_MODE_OFF -> "Off"
                CameraMetadata.NOISE_REDUCTION_MODE_FAST -> "Fast"
                CameraMetadata.NOISE_REDUCTION_MODE_HIGH_QUALITY -> "High quality"
                CameraMetadata.NOISE_REDUCTION_MODE_MINIMAL -> "Minimal"
                CameraMetadata.NOISE_REDUCTION_MODE_ZERO_SHUTTER_LAG -> "Zero shutter lag"
                else -> "Mode $value"
            }) } ?: emptyList()
        val edge = chars.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES)
            ?.map { value -> ModeChoice(value, when (value) {
                CameraMetadata.EDGE_MODE_OFF -> "Off"
                CameraMetadata.EDGE_MODE_FAST -> "Fast"
                CameraMetadata.EDGE_MODE_HIGH_QUALITY -> "High quality"
                CameraMetadata.EDGE_MODE_ZERO_SHUTTER_LAG -> "Zero shutter lag"
                else -> "Mode $value"
            }) } ?: emptyList()
        val awb = chars.get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES)
            ?.map { value -> ModeChoice(value, when (value) {
                CameraMetadata.CONTROL_AWB_MODE_OFF -> "Off"
                CameraMetadata.CONTROL_AWB_MODE_AUTO -> "Auto"
                CameraMetadata.CONTROL_AWB_MODE_INCANDESCENT -> "Incandescent"
                CameraMetadata.CONTROL_AWB_MODE_FLUORESCENT -> "Fluorescent"
                CameraMetadata.CONTROL_AWB_MODE_WARM_FLUORESCENT -> "Warm fluorescent"
                CameraMetadata.CONTROL_AWB_MODE_DAYLIGHT -> "Daylight"
                CameraMetadata.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT -> "Cloudy"
                CameraMetadata.CONTROL_AWB_MODE_TWILIGHT -> "Twilight"
                CameraMetadata.CONTROL_AWB_MODE_SHADE -> "Shade"
                else -> "Mode $value"
            }) } ?: emptyList()
        Triple(noise, edge, awb)
    }.getOrDefault(Triple(emptyList(), emptyList(), emptyList()))
}

@Composable
private fun ProcessingSettingsContent(
    camera: CameraController,
    hdrMode: String,
    onHdrModeChange: (String) -> Unit,
    refreshKey: Int,
    isRecording: Boolean,
    toast: (String) -> Unit
) {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences("gwix_camera_settings", Context.MODE_PRIVATE) }
    val cameraId = camera.activeCameraId()
    val modes = remember(cameraId, refreshKey) { readModes(context, cameraId) }
    val exposureState = camera.controller.cameraInfo?.exposureState
    val exposureRange = exposureState?.exposureCompensationRange
    val initialExposure = prefs.getInt("exposure_index", exposureState?.exposureCompensationIndex ?: 0)
    var exposureIndex by remember(cameraId, exposureRange?.lower, exposureRange?.upper) {
        mutableFloatStateOf(initialExposure.toFloat().coerceIn(
            (exposureRange?.lower ?: 0).toFloat(),
            (exposureRange?.upper ?: 0).toFloat()
        ))
    }
    val defaultNoise = modes.first.firstOrNull { it.value == CameraMetadata.NOISE_REDUCTION_MODE_HIGH_QUALITY }?.value
        ?: modes.first.firstOrNull { it.value == CameraMetadata.NOISE_REDUCTION_MODE_FAST }?.value
        ?: modes.first.firstOrNull()?.value ?: CameraMetadata.NOISE_REDUCTION_MODE_FAST
    val defaultEdge = modes.second.firstOrNull { it.value == CameraMetadata.EDGE_MODE_HIGH_QUALITY }?.value
        ?: modes.second.firstOrNull { it.value == CameraMetadata.EDGE_MODE_FAST }?.value
        ?: modes.second.firstOrNull()?.value ?: CameraMetadata.EDGE_MODE_FAST
    val defaultAwb = modes.third.firstOrNull { it.value == CameraMetadata.CONTROL_AWB_MODE_AUTO }?.value
        ?: modes.third.firstOrNull()?.value ?: CameraMetadata.CONTROL_AWB_MODE_AUTO
    var noiseMode by remember(cameraId, refreshKey) {
        mutableIntStateOf(prefs.getInt("noise_mode", defaultNoise).let { saved ->
            if (modes.first.any { it.value == saved }) saved else defaultNoise
        })
    }
    var edgeMode by remember(cameraId, refreshKey) {
        mutableIntStateOf(prefs.getInt("edge_mode", defaultEdge).let { saved ->
            if (modes.second.any { it.value == saved }) saved else defaultEdge
        })
    }
    var awbMode by remember(cameraId, refreshKey) {
        mutableIntStateOf(prefs.getInt("awb_mode", defaultAwb).let { saved ->
            if (modes.third.any { it.value == saved }) saved else defaultAwb
        })
    }

    LaunchedEffect(cameraId, noiseMode, edgeMode, awbMode, isRecording) {
        if (!camera.isFrontCamera && !isRecording) {
            camera.applyProcessingTuning(noiseMode, edgeMode, awbMode)
        }
    }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Text("Pengaturan mengikuti kemampuan Camera2 pada kamera aktif.", color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (isRecording) {
            Text("Hentikan rekaman sebelum mengubah kontrol pemrosesan foto.", color = MaterialTheme.colorScheme.tertiary)
        }
        if (camera.isFrontCamera) {
            Text(
                "Processing & Tuning foto belakang tidak diterapkan ke kamera depan. Pilih kamera belakang untuk mengubah kontrol ini.",
                color = MaterialTheme.colorScheme.tertiary
            )
        }
        SettingsGroupTitle("HDR MULTI-FRAME")
        Text("Menggunakan jalur HDR software GWIX yang sudah tersedia pada mode foto belakang.")
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("off" to "Off", "on" to "HDR+", "enhanced" to "Enhanced").forEach { (value, label) ->
                FilterChip(
                    selected = hdrMode == value,
                    onClick = {
                        onHdrModeChange(value)
                        toast("HDR: $label")
                    },
                    enabled = !camera.isFrontCamera && !isRecording,
                    label = { Text(label) }
                )
            }
        }

        SettingsGroupTitle("EXPOSURE COMPENSATION")
        if (exposureRange != null && exposureRange.lower < exposureRange.upper && !camera.isFrontCamera && !isRecording) {
            Text("Index: ${exposureIndex.roundToInt()}  •  Rentang perangkat: ${exposureRange.lower} sampai ${exposureRange.upper}")
            Slider(
                value = exposureIndex,
                onValueChange = { value ->
                    exposureIndex = value
                    camera.setExposureCompensationIndex(value.roundToInt())
                },
                valueRange = exposureRange.lower.toFloat()..exposureRange.upper.toFloat(),
                steps = (exposureRange.upper - exposureRange.lower - 1).coerceAtLeast(0)
            )
            Text("Perubahan diterapkan ke kontrol eksposur kamera aktif.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        } else {
            Text("Exposure compensation tidak tersedia pada kamera aktif.")
        }

        SettingsGroupTitle("NOISE REDUCTION")
        if (modes.first.isNotEmpty() && !camera.isFrontCamera) {
            ModePicker("Noise reduction", noiseMode, modes.first, enabled = !isRecording) {
                noiseMode = it
                toast(
                    if (camera.applyProcessingTuning(noiseMode, edgeMode, awbMode)) "Noise reduction diterapkan."
                    else "Kamera tidak menerima pengaturan noise reduction ini."
                )
            }
        } else Text("Mode noise reduction tidak dilaporkan oleh kamera aktif.")

        SettingsGroupTitle("EDGE ENHANCEMENT / DETAIL")
        if (modes.second.isNotEmpty() && !camera.isFrontCamera) {
            ModePicker("Detail enhancement", edgeMode, modes.second, enabled = !isRecording) {
                edgeMode = it
                toast(
                    if (camera.applyProcessingTuning(noiseMode, edgeMode, awbMode)) "Edge enhancement diterapkan."
                    else "Kamera tidak menerima pengaturan detail ini."
                )
            }
        } else Text("Mode edge enhancement tidak dilaporkan oleh kamera aktif.")

        SettingsGroupTitle("AUTO WHITE BALANCE")
        if (modes.third.isNotEmpty() && !camera.isFrontCamera) {
            ModePicker("White balance", awbMode, modes.third, enabled = !isRecording) {
                awbMode = it
                toast(
                    if (camera.applyProcessingTuning(noiseMode, edgeMode, awbMode)) "White balance diterapkan."
                    else "Kamera tidak menerima mode white balance ini."
                )
            }
        } else Text("Mode white balance tidak dilaporkan oleh kamera aktif.")

        Text(
            "Noise Reduction, Edge Enhancement, dan AWB dikirim sebagai opsi Camera2. Hasil akhirnya tetap dapat dipengaruhi HAL dan ISP perangkat.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun SettingsGroupTitle(title: String) {
    Text(title, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.SemiBold)
}

@Composable
private fun ModePicker(
    title: String,
    selected: Int,
    options: List<ModeChoice>,
    enabled: Boolean = true,
    onSelect: (Int) -> Unit
) {
    var expanded by remember { mutableStateOf(false) }
    val current = options.firstOrNull { it.value == selected }?.label ?: "Pilih mode"
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(title, fontWeight = FontWeight.Medium)
        Box {
            OutlinedButton(onClick = { expanded = true }, enabled = enabled) { Text(current) }
            DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                options.forEach { option ->
                    DropdownMenuItem(
                        text = {
                            Text(
                                option.label,
                                color = if (option.value == selected) MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.onSurface
                            )
                        },
                        trailingIcon = {
                            if (option.value == selected) {
                                Text("✓", color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)
                            }
                        },
                        onClick = {
                            expanded = false
                            onSelect(option.value)
                        }
                    )
                }
            }
        }
    }
}

@Composable
private fun GeneralSettingsContent(
    shutterSoundEnabled: Boolean,
    onShutterSoundChange: (Boolean) -> Unit
) {
    Column(
        Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
            Row(
                Modifier.fillMaxWidth().padding(16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text("Shutter sound", fontWeight = FontWeight.SemiBold)
                    Text("Putar suara saat mengambil foto.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Switch(checked = shutterSoundEnabled, onCheckedChange = onShutterSoundChange)
            }
        }
        Text(
            "Preferensi ini hanya mengatur suara shutter aplikasi. Suara sistem atau kebijakan perangkat dapat tetap berlaku.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun AboutContent() {
    val context = LocalContext.current
    val version = remember {
        runCatching {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "Unknown"
        }.getOrDefault("Unknown")
    }
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Spacer(Modifier.height(18.dp))
        Surface(color = MaterialTheme.colorScheme.primaryContainer, shape = MaterialTheme.shapes.extraLarge) {
            Box(Modifier.size(84.dp), contentAlignment = Alignment.Center) {
                Text("G", style = MaterialTheme.typography.displayMedium, color = MaterialTheme.colorScheme.onPrimaryContainer, fontWeight = FontWeight.Bold)
            }
        }
        Text("GWIX R30", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
        Text("Photography Beyond Limits", color = MaterialTheme.colorScheme.onSurfaceVariant)
        HorizontalDivider()
        AboutRow("Application", "GWIX R30")
        AboutRow("Developer", "GhanMx")
        AboutRow("Version", version)
        AboutRow("Platform", "Android")
        HorizontalDivider()
        Text("About Developer", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        Text(
            "GWIX R30 is an independent camera application project focused on mobile photography, image processing, and camera technology.",
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text("Built with AndroidX CameraX and Camera2 APIs.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(12.dp))
        Text("© 2026 GhanMx", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun AboutRow(label: String, value: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, fontWeight = FontWeight.Medium)
    }
}

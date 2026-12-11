package com.gwix.r30.ui

import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.gwix.r30.camera.CameraController
import com.gwix.r30.model.CameraConfig
import com.gwix.r30.ui.components.*
import kotlinx.coroutines.delay

@Composable
fun CameraScreen(config: CameraConfig, configs: List<CameraConfig>, camera: CameraController, flash: Boolean,
    onConfig: (CameraConfig) -> Unit, onImport: () -> Unit, onDelete: (CameraConfig) -> Unit,
    capture: () -> Unit, toast: (String) -> Unit) {
    var mode by remember { mutableStateOf("camera") }
    var zoom by remember { mutableFloatStateOf(1f) }
    var panel by remember { mutableStateOf(false) }
    var sheet by remember { mutableStateOf(false) }
    var countdown by remember { mutableIntStateOf(0) }
    var recording by remember { mutableStateOf(false) }
    val owner = LocalLifecycleOwner.current
    LaunchedEffect(camera, owner) { camera.controller.bindToLifecycle(owner) }
    LaunchedEffect(config.lightMode, mode, config.exposureCompensation, config.nightExposure) {
        camera.setLightMode(if (mode == "night") "off" else config.lightMode)
        camera.setExposureCompensation(if (mode == "night") config.nightExposure else config.exposureCompensation)
    }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        AndroidView(factory = { ctx ->
            PreviewView(ctx).apply {
                implementationMode = PreviewView.ImplementationMode.COMPATIBLE
                controller = camera.controller
                scaleType = when (config.ratio) {
                    "16:9", "full" -> PreviewView.ScaleType.FILL_CENTER
                    else -> PreviewView.ScaleType.FIT_CENTER
                }
            }
        }, update = { view ->
            view.scaleType = when (config.ratio) {
                "16:9", "full" -> PreviewView.ScaleType.FILL_CENTER
                else -> PreviewView.ScaleType.FIT_CENTER
            }
        }, modifier = Modifier.fillMaxSize())

        Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.SpaceBetween) {
            Column {
                TopBarComponent(
                    night = mode == "night",
                    onNightToggle = {
                        mode = if (mode == "night") "camera" else "night"
                        toast(if (mode == "night") "Night Sight dipilih; capture saat ini masih memakai exposure standar." else "Night Sight nonaktif")
                    },
                    onSettings = { panel = !panel }
                )
                if (panel) QuickSettingsPanel(config, flash, onConfig,
                    { toast("Pengaturan lanjutan belum tersedia.") },
                    { sheet = true })
            }
            Column(horizontalAlignment = androidx.compose.ui.Alignment.CenterHorizontally) {
                ZoomSelector(config.zoomOptions, zoom) { requested ->
                    val state = camera.controller.zoomState.value
                    val actual = if (state == null) requested.coerceAtLeast(1f) else requested.coerceIn(state.minZoomRatio, state.maxZoomRatio)
                    zoom = actual
                    camera.setZoom(actual)
                    if (actual != requested) toast("Zoom dibatasi kemampuan kamera: ${actual}x")
                }
                if (countdown > 0) {
                    Text("$countdown", color = Color.White, style = MaterialTheme.typography.displayLarge)
                }
                ShutterControls(mode == "night", {
                    if (mode == "video") {
                        recording = camera.toggleVideo(toast)
                    } else {
                        if (countdown > 0) return@ShutterControls
                        val seconds = config.timer.toIntOrNull() ?: 0
                        if (seconds == 0) capture() else countdown = seconds
                    }
                }, {
                    if (recording) {
                        recording = camera.toggleVideo(toast)
                    }
                    camera.switchCamera()
                    zoom = 1f
                    toast("Kamera diganti")
                }, {
                    toast("Thumbnail belum tersedia. Foto tersimpan di Galeri > Pictures/GwixR30.")
                })
                ModeSelector(mode) {
                    when (it) {
                        "camera", "night" -> {
                            mode = it
                            if (it == "night") toast("Night Sight dipilih; pemrosesan malam lanjutan belum tersedia.")
                        }
                        "portrait" -> {
                            mode = "portrait"
                            toast("Portrait blur belum didukung oleh jalur kamera aktif.")
                        }
                        "video" -> {
                            mode = "video"
                            toast("Mode video siap. Tekan shutter untuk mulai/berhenti merekam tanpa audio.")
                        }
                        else -> toast("Mode tambahan belum tersedia.")
                    }
                }
                if (recording) Text("● MEREKAM", color = Color.Red)
            }
        }
        if (countdown > 0) {
            LaunchedEffect(countdown) {
                delay(1000)
                if (countdown == 1) { countdown = 0; capture() } else countdown--
            }
        }
    }
    if (sheet) ConfigBottomSheet(configs, config, onConfig, onImport, onDelete) { sheet = false }
}
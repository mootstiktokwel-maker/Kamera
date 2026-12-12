package com.gwix.r30.ui

import androidx.camera.extensions.ExtensionMode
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
import com.gwix.r30.camera.NightSightResult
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
    var extensionsReady by remember { mutableStateOf<Boolean?>(null) }
    var flashAvailable by remember { mutableStateOf(flash) }
    var nightStatus by remember { mutableStateOf<String?>(null) }
    val owner = LocalLifecycleOwner.current

    LaunchedEffect(camera, owner) {
        camera.controller.bindToLifecycle(owner)
        camera.initializeExtensions { extensionsReady = it }
        repeat(12) {
            if (camera.hasFlash()) {
                flashAvailable = true
                return@LaunchedEffect
            }
            delay(250)
        }
    }

    LaunchedEffect(extensionsReady) {
        when (extensionsReady) {
            true -> toast(camera.extensionDiagnostics())
            false -> toast("Diagnosa Extensions gagal. Cek Logcat dengan tag GwixCamera.")
            null -> Unit
        }
    }

    LaunchedEffect(config.lightMode, mode) {
        camera.setLightMode(if (mode == "night" || mode == "portrait") "off" else config.lightMode)
    }

    LaunchedEffect(extensionsReady, config.hdr, mode) {
        if (extensionsReady == false && config.hdr != "off") {
            onConfig(config.copy(hdr = "off"))
            toast("HDR tidak tersedia pada kamera ini. Mode standar tetap aktif.")
        } else if (extensionsReady == true && config.hdr != "off" && mode == "camera") {
            if (!camera.enableExtension(ExtensionMode.HDR)) {
                onConfig(config.copy(hdr = "off"))
                toast("HDR tidak didukung oleh kamera belakang perangkat ini.")
            }
        }
    }

    fun activateNightSight() {
        if (mode == "night") {
            camera.disableNightSight()
            mode = "camera"
            toast("Night Sight nonaktif")
            return
        }
        when (camera.enableNightSight(config.nightExposure.coerceAtLeast(2))) {
            NightSightResult.OEM_EXTENSION -> {
                mode = "night"
                toast("Night Sight aktif. Tahan HP tetap stabil saat memotret.")
            }
            NightSightResult.EXPOSURE_FALLBACK -> {
                mode = "night"
                toast("Night Sight multi-frame aktif. Makin gelap, makin lama. Tahan HP tetap stabil.")
            }
            NightSightResult.UNAVAILABLE -> {
                mode = "camera"
                toast("Kontrol eksposur malam tidak tersedia pada kamera ini.")
            }
        }
    }

    fun activatePortrait() {
        val nativeBokeh = camera.enablePortraitMode()
        mode = "portrait"
        toast(if (nativeBokeh) {
            "Portrait blur bawaan kamera aktif."
        } else {
            "Portrait aktif dengan pemisahan subjek. Arahkan kamera ke satu orang."
        })
    }

    fun updateConfig(updated: CameraConfig) {
        if (updated.hdr == config.hdr) {
            onConfig(updated)
        } else if (updated.hdr == "off") {
            if (mode == "camera") camera.disableExtensions()
            onConfig(updated)
        } else {
            when (extensionsReady) {
                null -> onConfig(updated)
                false -> {
                    onConfig(updated.copy(hdr = "off"))
                    toast("HDR tidak tersedia pada kamera ini.")
                }
                true -> {
                    if (camera.enableExtension(ExtensionMode.HDR)) {
                        mode = "camera"
                        onConfig(updated)
                        toast(if (updated.hdr == "enhanced") "HDR kamera aktif (mode OEM)." else "HDR kamera aktif.")
                    } else {
                        onConfig(updated.copy(hdr = "off"))
                        toast("HDR tidak didukung oleh kamera belakang perangkat ini.")
                    }
                }
            }
        }
    }

    fun takePhoto() {
        if (mode == "night") {
            camera.captureNight({ nightStatus = it }) { ok, error, _ ->
                nightStatus = null
                toast(if (ok) "Foto Night Sight disimpan" else "Gagal: " + (error ?: "unknown"))
            }
        } else if (mode == "portrait") {
            camera.capturePortrait { ok, error, _ ->
                toast(when {
                    !ok -> "Gagal mengambil foto: " + (error ?: "unknown")
                    error != null -> error
                    else -> "Foto Portrait tersimpan."
                })
            }
        } else {
            capture()
        }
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
                    onNightToggle = ::activateNightSight,
                    onSettings = { panel = !panel }
                )
                if (panel) QuickSettingsPanel(
                    config,
                    flashAvailable,
                    ::updateConfig,
                    { toast("Pengaturan lanjutan belum tersedia.") },
                    { sheet = true },
                    { toast("HDR+ multi-frame belum tersedia pada perangkat ini. Mode HDR biasa tetap dapat digunakan jika didukung.") }
                )
            }
            Column(horizontalAlignment = androidx.compose.ui.Alignment.CenterHorizontally) {
                ZoomSelector(config.zoomOptions, zoom) { requested ->
                    val state = camera.controller.zoomState.value
                    val actual = if (state == null) requested.coerceAtLeast(1f) else requested.coerceIn(state.minZoomRatio, state.maxZoomRatio)
                    zoom = actual
                    camera.setZoom(actual)
                    if (actual != requested) toast("Zoom dibatasi kemampuan kamera: " + actual + "x")
                }
                if (countdown > 0) {
                    Text(countdown.toString(), color = Color.White, style = MaterialTheme.typography.displayLarge)
                }
                nightStatus?.let { Text(it, color = Color.White) }
                ShutterControls(mode == "night", {
                    if (mode == "video") {
                        recording = camera.toggleVideo(toast)
                    } else {
                        if (countdown > 0) return@ShutterControls
                        val seconds = config.timer.toIntOrNull() ?: 0
                        if (seconds == 0) takePhoto() else countdown = seconds
                    }
                }, {
                    if (recording) {
                        recording = camera.toggleVideo(toast)
                    }
                    camera.switchCamera()
                    zoom = 1f
                    if (mode == "night" || mode == "portrait") mode = "camera"
                    if (config.hdr != "off" && extensionsReady == true) {
                        if (!camera.enableExtension(ExtensionMode.HDR)) onConfig(config.copy(hdr = "off"))
                    }
                    toast("Kamera diganti")
                }, {
                    toast("Thumbnail belum tersedia. Foto tersimpan di Galeri > Pictures/GwixR30.")
                })
                ModeSelector(mode) {
                    when (it) {
                        "camera" -> {
                            if (mode == "night") camera.disableNightSight() else camera.disableExtensions()
                            mode = "camera"
                        }
                        "night" -> activateNightSight()
                        "portrait" -> activatePortrait()
                        "video" -> {
                            if (mode == "night") camera.disableNightSight() else camera.disableExtensions()
                            mode = "video"
                            toast("Mode video siap. Tekan shutter untuk mulai/berhenti merekam.")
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
                if (countdown == 1) {
                    countdown = 0
                    takePhoto()
                } else countdown--
            }
        }
    }
    if (sheet) ConfigBottomSheet(configs, config, ::updateConfig, onImport, onDelete) { sheet = false }
}

package com.gwix.r30.ui

import androidx.camera.extensions.ExtensionMode
import androidx.camera.view.PreviewView
import android.content.Intent
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.TextButton
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.gwix.r30.camera.CameraController
import com.gwix.r30.camera.NightSightResult
import com.gwix.r30.camera.PhotoThumbs
import com.gwix.r30.camera.ShutterSound
import com.gwix.r30.model.CameraConfig
import com.gwix.r30.ui.components.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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
    val context = LocalContext.current
    val shutterSound = remember { ShutterSound(context) }
    DisposableEffect(shutterSound) { onDispose { shutterSound.release() } }
    val uiScope = rememberCoroutineScope()
    var videoStarting by remember { mutableStateOf(false) }
    var thumb by remember { mutableStateOf<ImageBitmap?>(null) }
    var viewerUri by remember { mutableStateOf<android.net.Uri?>(null) }
    var showViewer by remember { mutableStateOf(false) }
    var viewerImage by remember { mutableStateOf<ImageBitmap?>(null) }

    // Thumbnail foto terakhir (juga dimuat saat app dibuka dari foto sebelumnya).
    LaunchedEffect(camera.photoVersion) {
        val loaded = withContext(Dispatchers.IO) {
            val uri = camera.lastPhoto ?: PhotoThumbs.latestUri(context)
            if (uri == null) null else PhotoThumbs.load(context, uri, 256)?.let { uri to it }
        }
        if (loaded != null) {
            viewerUri = loaded.first
            thumb = loaded.second.asImageBitmap()
        }
    }

    LaunchedEffect(showViewer, viewerUri) {
        viewerImage = null
        val uri = viewerUri
        if (showViewer && uri != null) {
            viewerImage = withContext(Dispatchers.IO) { PhotoThumbs.load(context, uri, 2048) }?.asImageBitmap()
        }
    }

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
        if (extensionsReady == true) camera.extensionDiagnostics() // hanya ke Logcat
    }

    LaunchedEffect(config.ratio) {
        camera.setRatio(config.ratio)
    }

    LaunchedEffect(config.lightMode, mode) {
        camera.setLightMode(if (mode == "night" || mode == "portrait") "off" else config.lightMode)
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
                toast("Night Sight aktif")
            }
            NightSightResult.EXPOSURE_FALLBACK -> {
                mode = "night"
                toast("Night Sight aktif")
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
        onConfig(updated)
    }

    // Video: klik terdengar dulu, rekaman mulai setelahnya agar suara tidak ikut terekam. Saat berhenti, klik dimainkan setelah rekaman ditutup.
    fun toggleVideoWithSound() {
        if (recording) {
            recording = camera.toggleVideo(toast)
            shutterSound.play()
        } else if (!videoStarting) {
            videoStarting = true
            shutterSound.play()
            uiScope.launch {
                delay(ShutterSound.DURATION_MS)
                recording = camera.toggleVideo(toast)
                videoStarting = false
            }
        }
    }

    fun takePhoto() {
        // Suara jepretan di semua mode foto (Camera/HDR+, Portrait, Night); tidak diulang saat burst masih berjalan.
        if (!camera.isBusy) shutterSound.play()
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
        } else if (mode == "camera" && config.hdr != "off" && !config.lightMode.equals("flash", true)) {
            camera.captureHdr(config.hdr == "enhanced", { nightStatus = it }) { ok, error, _ ->
                nightStatus = null
                toast(if (ok) "Foto HDR+ disimpan" else "Gagal: " + (error ?: "unknown"))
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
                scaleType = PreviewView.ScaleType.FILL_CENTER
            }
        }, update = { view ->
            view.scaleType = PreviewView.ScaleType.FILL_CENTER
        }, modifier = Modifier
            .fillMaxWidth()
            .aspectRatio(if (config.ratio == "4:3") 3f / 4f else 9f / 16f)
            .align(androidx.compose.ui.Alignment.Center))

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
                    { sheet = true }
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
                        toggleVideoWithSound()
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
                    toast("Kamera diganti")
                }, {
                    if (viewerUri == null) toast("Belum ada foto. Ambil foto dulu.") else showViewer = true
                }, thumbnail = thumb)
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
    if (showViewer) {
        Dialog(
            onDismissRequest = { showViewer = false },
            properties = DialogProperties(usePlatformDefaultWidth = false)
        ) {
            Box(Modifier.fillMaxSize().background(Color.Black)) {
                viewerImage?.let {
                    Image(
                        bitmap = it,
                        contentDescription = "Foto terakhir",
                        contentScale = ContentScale.Fit,
                        modifier = Modifier.fillMaxSize()
                    )
                }
                Row(
                    Modifier.fillMaxWidth().align(androidx.compose.ui.Alignment.TopCenter).padding(16.dp),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    TextButton(onClick = { showViewer = false }) { Text("Tutup") }
                    Button(onClick = {
                        val uri = viewerUri
                        if (uri != null) {
                            runCatching {
                                context.startActivity(
                                    Intent(Intent.ACTION_VIEW)
                                        .setDataAndType(uri, "image/*")
                                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                                )
                            }.onFailure { toast("Tidak ada aplikasi Galeri untuk membuka foto.") }
                        }
                    }) { Text("Buka di Galeri") }
                }
            }
        }
    }
    if (sheet) ConfigBottomSheet(configs, config, ::updateConfig, onImport, onDelete) { sheet = false }
}

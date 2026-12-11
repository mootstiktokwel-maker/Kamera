package com.gwix.r30.ui
import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.gwix.r30.camera.CameraController
import com.gwix.r30.model.CameraConfig
import com.gwix.r30.ui.components.*

@Composable
fun CameraScreen(config: CameraConfig, configs: List<CameraConfig>, camera: CameraController, flash: Boolean,
    onConfig: (CameraConfig) -> Unit, onImport: () -> Unit, onDelete: (CameraConfig) -> Unit,
    capture: () -> Unit, toast: (String) -> Unit) {
    var mode by remember { mutableStateOf("camera") }
    var zoom by remember { mutableFloatStateOf(1f) }
    var panel by remember { mutableStateOf(false) }
    var sheet by remember { mutableStateOf(false) }
    val owner = LocalLifecycleOwner.current
    LaunchedEffect(camera, owner) { camera.controller.bindToLifecycle(owner) }
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        AndroidView(factory = { ctx ->
            PreviewView(ctx).apply {
                implementationMode = PreviewView.ImplementationMode.COMPATIBLE
                controller = camera.controller
            }
        }, modifier = Modifier.fillMaxSize())
        Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.SpaceBetween) {
            Column {
                TopBarComponent { panel = !panel }
                if (panel) QuickSettingsPanel(config, flash, onConfig,
                    { toast("Night Sight: exposure standar, bergantung kemampuan perangkat.") },
                    { sheet = true })
            }
            Column(horizontalAlignment = androidx.compose.ui.Alignment.CenterHorizontally) {
                ZoomSelector(config.zoomOptions, zoom) { requested ->
                    val actual = if (requested < 1f) 1f else requested
                    zoom = actual
                    camera.setZoom(actual)
                    if (actual != requested) toast("Ultrawide tidak tersedia, memakai 1x.")
                }
                ShutterControls(mode == "night", capture, { camera.switchCamera() },
                    { toast("Galeri tersimpan di Pictures/Gwix R30") })
                ModeSelector(mode) { mode = it }
            }
        }
    }
    if (sheet) ConfigBottomSheet(configs, config, onConfig, onImport, onDelete) { sheet = false }
}

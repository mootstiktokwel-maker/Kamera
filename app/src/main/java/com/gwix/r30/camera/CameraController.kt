package com.gwix.r30.camera

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.os.Build
import android.provider.MediaStore
import android.util.Log
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.util.Range
import androidx.camera.camera2.interop.Camera2CameraControl
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.CaptureRequestOptions
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.AspectRatio
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageProxy
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.extensions.ExtensionMode
import androidx.camera.extensions.ExtensionsManager
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.MediaStoreOutputOptions
import androidx.camera.video.Recording
import androidx.camera.video.VideoRecordEvent
import androidx.camera.view.LifecycleCameraController
import androidx.camera.view.video.AudioConfig
import androidx.core.content.ContextCompat
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.util.Consumer
import androidx.lifecycle.LifecycleOwner
import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.max

enum class NightSightResult {
    OEM_EXTENSION,
    EXPOSURE_FALLBACK,
    UNAVAILABLE
}

class CameraController(context: Context) {
    val controller = LifecycleCameraController(context).apply {
        setEnabledUseCases(LifecycleCameraController.IMAGE_CAPTURE or LifecycleCameraController.VIDEO_CAPTURE)
        imageCaptureMode = ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY
        imageCaptureFlashMode = ImageCapture.FLASH_MODE_OFF
    }

    /** Foto terakhir yang diambil di sesi ini; photoVersion naik tiap ada foto baru/berubah. */
    var lastPhoto by mutableStateOf<android.net.Uri?>(null)
        private set
    var photoVersion by mutableIntStateOf(0)
        private set

    private fun photoChanged(uri: android.net.Uri?) {
        if (uri != null) lastPhoto = uri
        photoVersion++
    }

    private var front = false
    private var boundLifecycleOwner: LifecycleOwner? = null
    val isFrontCamera: Boolean get() = front

    /** Bind ulang controller agar perubahan CameraSelector benar-benar diterapkan ke preview dan capture. */
    fun bindToLifecycle(owner: LifecycleOwner) {
        if (boundLifecycleOwner != null) {
            runCatching { controller.unbind() }
                .onFailure { Log.w("GwixCamera", "Unable to unbind previous camera", it) }
        }
        boundLifecycleOwner = owner
        controller.bindToLifecycle(owner)
    }
    private val appContext = context.applicationContext
    private val cameraPrefs = appContext.getSharedPreferences("gwix_camera_settings", Context.MODE_PRIVATE)
    var cameraSelectionVersion by mutableIntStateOf(0)
        private set
    private var selectedCameraId: String? = cameraPrefs.getString("camera_id", null)?.takeIf { saved ->
        runCatching {
            val manager = appContext.getSystemService(Context.CAMERA_SERVICE) as android.hardware.camera2.CameraManager
            manager.cameraIdList.contains(saved)
        }.getOrDefault(false)
    }

    init {
        selectedCameraId?.let { id ->
            runCatching {
                val manager = appContext.getSystemService(Context.CAMERA_SERVICE) as android.hardware.camera2.CameraManager
                front = manager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) ==
                    CameraCharacteristics.LENS_FACING_FRONT
                controller.cameraSelector = selectorForCameraId(id)
            }.onFailure {
                Log.w("GwixCamera", "Saved Camera ID unavailable; using default rear camera", it)
                selectedCameraId = null
                front = false
                cameraPrefs.edit().remove("camera_id").remove("camera_id_list").apply()
            }
        }
    }
    private var recording: Recording? = null
    private var extensionsManager: ExtensionsManager? = null
    private var extensionsLoading = false
    private var portraitExtensionActive = false
    private var nightOemActive = false
    private var nightBusy = false

    /** True saat burst Night Sight / HDR+ sedang berjalan. */
    val isBusy: Boolean get() = nightBusy
    private val extensionInitCallbacks = mutableListOf<(Boolean) -> Unit>()

    fun initializeExtensions(onReady: (Boolean) -> Unit) {
        if (extensionsManager != null) {
            onReady(true)
            return
        }
        extensionInitCallbacks.add(onReady)
        if (extensionsLoading) return
        extensionsLoading = true
        val executor = ContextCompat.getMainExecutor(appContext)
        val providerFuture = ProcessCameraProvider.getInstance(appContext)
        providerFuture.addListener({
            try {
                val provider = providerFuture.get()
                val managerFuture = ExtensionsManager.getInstanceAsync(appContext, provider)
                managerFuture.addListener({
                    val ready = try {
                        extensionsManager = managerFuture.get()
                        true
                    } catch (error: Exception) {
                        Log.e("GwixCamera", "ExtensionsManager initialization failed", error)
                        false
                    }
                    extensionsLoading = false
                    val callbacks = extensionInitCallbacks.toList()
                    extensionInitCallbacks.clear()
                    callbacks.forEach { it(ready) }
                }, executor)
            } catch (error: Exception) {
                Log.e("GwixCamera", "Camera provider initialization failed", error)
                extensionsLoading = false
                val callbacks = extensionInitCallbacks.toList()
                extensionInitCallbacks.clear()
                callbacks.forEach { it(false) }
            }
        }, executor)
    }

    @androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
    @kotlin.OptIn(ExperimentalCamera2Interop::class)
    private fun selectorForCameraId(id: String): CameraSelector =
        CameraSelector.Builder().addCameraFilter { cameraInfos ->
            cameraInfos.filter { info -> Camera2CameraInfo.from(info).cameraId == id }
        }.build()

    private fun baseSelector(): CameraSelector =
        selectedCameraId?.let { selectorForCameraId(it) }
            ?: if (front) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA

    fun availableCameraIds(): List<String> = runCatching {
        val manager = appContext.getSystemService(Context.CAMERA_SERVICE) as android.hardware.camera2.CameraManager
        manager.cameraIdList.toList()
    }.getOrDefault(emptyList())

    fun activeCameraId(): String? = selectedCameraId ?: runCatching {
        val manager = appContext.getSystemService(Context.CAMERA_SERVICE) as android.hardware.camera2.CameraManager
        val facing = if (front) CameraCharacteristics.LENS_FACING_FRONT else CameraCharacteristics.LENS_FACING_BACK
        manager.cameraIdList.firstOrNull { id ->
            manager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) == facing
        }
    }.getOrNull()

    /** Manual Camera ID list in LMC-style comma-separated format. */
    fun customCameraIds(): List<String> = cameraPrefs.getString("camera_id_list", null)
        ?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() }?.distinct().orEmpty()

    /** Validate every ID, persist the list, and activate the first ID. */
    fun setCustomCameraIdList(rawIds: String): Result<List<String>> = runCatching {
        val ids = rawIds.split(",").map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        require(ids.isNotEmpty()) { "Masukkan minimal satu Camera ID." }
        val manager = appContext.getSystemService(Context.CAMERA_SERVICE) as android.hardware.camera2.CameraManager
        val available = manager.cameraIdList.toSet()
        val invalidIds = ids.filterNot { available.contains(it) }
        require(invalidIds.isEmpty()) {
            "Camera ID ${invalidIds.joinToString(", ")} tidak tersedia. ID perangkat: ${manager.cameraIdList.joinToString(", ")}"
        }
        selectCameraId(ids.first()).getOrThrow()
        cameraPrefs.edit().putString("camera_id_list", ids.joinToString(",")).apply()
        ids
    }

    fun selectCameraId(id: String): Result<Unit> = runCatching {
        val manager = appContext.getSystemService(Context.CAMERA_SERVICE) as android.hardware.camera2.CameraManager
        require(manager.cameraIdList.contains(id)) { "Camera ID $id tidak tersedia." }
        val characteristics = manager.getCameraCharacteristics(id)
        val facing = characteristics.get(CameraCharacteristics.LENS_FACING)
        // Camera ID manual boleh memakai ID sistem apa pun yang tersedia.
        // ID yang bukan front diperlakukan sebagai kamera non-selfie untuk UI/tuning.
        val nextFront = facing == CameraCharacteristics.LENS_FACING_FRONT
        val nextSelector = selectorForCameraId(id)
        controller.cameraSelector = nextSelector
        // CameraSelector pada LifecycleCameraController perlu di-bind ulang agar ID baru
        // dipakai oleh preview, ImageCapture, dan VideoCapture, bukan hanya status UI.
        boundLifecycleOwner?.let { owner ->
            controller.unbind()
            controller.bindToLifecycle(owner)
        }
        selectedCameraId = id
        front = nextFront
        cameraSelectionVersion++
        nightOemActive = false
        portraitExtensionActive = false
        controller.imageCaptureFlashMode = ImageCapture.FLASH_MODE_OFF
        runCatching { controller.enableTorch(false) }
        cameraPrefs.edit().putString("camera_id", id).apply()
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            applySavedCameraTuning()
        }, 700)
    }

    fun resetCameraSelection() {
        controller.cameraSelector = CameraSelector.DEFAULT_BACK_CAMERA
        boundLifecycleOwner?.let { owner ->
            controller.unbind()
            controller.bindToLifecycle(owner)
        }
        selectedCameraId = null
        front = false
        cameraSelectionVersion++
        nightOemActive = false
        portraitExtensionActive = false
        cameraPrefs.edit().remove("camera_id").remove("camera_id_list").apply()
        controller.imageCaptureFlashMode = ImageCapture.FLASH_MODE_OFF
        runCatching { controller.enableTorch(false) }
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            applySavedCameraTuning()
        }, 700)
    }

    fun setExposureCompensationIndex(index: Int): Boolean {
        if (front) return false
        return try {
            val control = controller.cameraControl ?: return false
            val state = controller.cameraInfo?.exposureState ?: return false
            val safe = index.coerceIn(state.exposureCompensationRange.lower, state.exposureCompensationRange.upper)
            cameraPrefs.edit().putInt("exposure_index", safe).apply()
            control.setExposureCompensationIndex(safe)
            true
        } catch (error: Throwable) {
            Log.w("GwixCamera", "Exposure compensation could not be applied", error)
            false
        }
    }

    @androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
    @kotlin.OptIn(ExperimentalCamera2Interop::class)
    fun applyProcessingTuning(noiseMode: Int, edgeMode: Int, awbMode: Int): Boolean {
        if (front) return false
        return try {
            val id = activeCameraId() ?: return false
            val manager = appContext.getSystemService(Context.CAMERA_SERVICE) as android.hardware.camera2.CameraManager
            val chars = manager.getCameraCharacteristics(id)
            val nr = chars.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES) ?: intArrayOf()
            val edge = chars.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES) ?: intArrayOf()
            val awb = chars.get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES) ?: intArrayOf()
            val builder = CaptureRequestOptions.Builder()
            var applied = false
            if (nr.contains(noiseMode)) {
                builder.setCaptureRequestOption(CaptureRequest.NOISE_REDUCTION_MODE, noiseMode)
                applied = true
            }
            if (edge.contains(edgeMode)) {
                builder.setCaptureRequestOption(CaptureRequest.EDGE_MODE, edgeMode)
                applied = true
            }
            if (awb.contains(awbMode)) {
                builder.setCaptureRequestOption(CaptureRequest.CONTROL_AWB_MODE, awbMode)
                applied = true
            }
            if (applied) {
                val control = controller.cameraControl ?: return false
                Camera2CameraControl.from(control).setCaptureRequestOptions(builder.build())
                cameraPrefs.edit()
                    .putInt("noise_mode", noiseMode)
                    .putInt("edge_mode", edgeMode)
                    .putInt("awb_mode", awbMode)
                    .apply()
            }
            applied
        } catch (error: Throwable) {
            Log.w("GwixCamera", "Processing tuning could not be applied", error)
            false
        }
    }

    fun applySavedCameraTuning() {
        val state = controller.cameraInfo?.exposureState
        val savedExposure = cameraPrefs.getInt("exposure_index", 0)
        if (!front && state != null && controller.cameraControl != null) {
            val safe = savedExposure.coerceIn(state.exposureCompensationRange.lower, state.exposureCompensationRange.upper)
            runCatching { controller.cameraControl?.setExposureCompensationIndex(safe) }
                .onFailure { Log.w("GwixCamera", "Saved exposure setting could not be restored", it) }
        }
        if (!front) {
            val id = activeCameraId() ?: return
            val manager = appContext.getSystemService(Context.CAMERA_SERVICE) as android.hardware.camera2.CameraManager
            val chars = runCatching { manager.getCameraCharacteristics(id) }.getOrNull() ?: return
            val nrModes = chars.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES) ?: intArrayOf()
            val edgeModes = chars.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES) ?: intArrayOf()
            val awbModes = chars.get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES) ?: intArrayOf()
            val nr = cameraPrefs.getInt("noise_mode", CameraMetadata.NOISE_REDUCTION_MODE_HIGH_QUALITY)
            val edge = cameraPrefs.getInt("edge_mode", CameraMetadata.EDGE_MODE_HIGH_QUALITY)
            val awb = cameraPrefs.getInt("awb_mode", CameraMetadata.CONTROL_AWB_MODE_AUTO)
            val builder = CaptureRequestOptions.Builder()
            var applied = false
            if (nrModes.contains(nr)) { builder.setCaptureRequestOption(CaptureRequest.NOISE_REDUCTION_MODE, nr); applied = true }
            if (edgeModes.contains(edge)) { builder.setCaptureRequestOption(CaptureRequest.EDGE_MODE, edge); applied = true }
            if (awbModes.contains(awb)) { builder.setCaptureRequestOption(CaptureRequest.CONTROL_AWB_MODE, awb); applied = true }
            if (applied) runCatching {
                controller.cameraControl?.let { Camera2CameraControl.from(it).setCaptureRequestOptions(builder.build()) }
            }.onFailure { Log.w("GwixCamera", "Saved processing tuning could not be restored", it) }
        }
    }

    fun enableExtension(mode: Int): Boolean {
        val manager = extensionsManager ?: return false
        return try {
            val selector = baseSelector()
            if (!manager.isExtensionAvailable(selector, mode)) {
                disableExtensions()
                false
            } else {
                val extensionSelector = manager.getExtensionEnabledCameraSelector(selector, mode)
                controller.cameraSelector = extensionSelector
                controller.imageCaptureFlashMode = ImageCapture.FLASH_MODE_OFF
                runCatching { controller.enableTorch(false) }
                true
            }
        } catch (error: Exception) {
            Log.e("GwixCamera", "Unable to enable camera extension mode " + mode, error)
            disableExtensions()
            false
        }
    }

    private fun isExtensionAvailableSafely(mode: Int): Boolean {
        val manager = extensionsManager ?: return false
        return try {
            manager.isExtensionAvailable(baseSelector(), mode)
        } catch (error: Throwable) {
            Log.w("GwixCamera", "Extension availability check failed for mode=$mode; using software fallback", error)
            false
        }
    }

    fun extensionDiagnostics(): String {
        val night = isExtensionAvailableSafely(ExtensionMode.NIGHT)
        val hdr = isExtensionAvailableSafely(ExtensionMode.HDR)

        var exposureRange = "tidak diketahui"
        var isoRange = "tidak diketahui"
        var raw = false
        var cameraId = "tidak ditemukan"
        try {
            val cameraManager = appContext.getSystemService(Context.CAMERA_SERVICE) as android.hardware.camera2.CameraManager
            cameraId = cameraManager.cameraIdList.firstOrNull { id ->
                cameraManager.getCameraCharacteristics(id).get(
                    android.hardware.camera2.CameraCharacteristics.LENS_FACING
                ) == android.hardware.camera2.CameraCharacteristics.LENS_FACING_BACK
            } ?: cameraManager.cameraIdList.firstOrNull().orEmpty()
            if (cameraId.isNotBlank()) {
                val chars = cameraManager.getCameraCharacteristics(cameraId)
                exposureRange = chars.get(
                    android.hardware.camera2.CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE
                )?.let { "${it.lower}..${it.upper} ns" } ?: "tidak tersedia"
                isoRange = chars.get(
                    android.hardware.camera2.CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE
                )?.let { "${it.lower}..${it.upper}" } ?: "tidak tersedia"
                raw = chars.get(
                    android.hardware.camera2.CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES
                )?.contains(
                    android.hardware.camera2.CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW
                ) == true
            }
        } catch (error: Exception) {
            Log.e("GwixCamera", "Camera2 capability diagnosis failed", error)
        }

        val summary = "Night Extension: ${if (night) "tersedia" else "tidak tersedia"} | " +
            "HDR Extension: ${if (hdr) "tersedia" else "tidak tersedia"} | " +
            "Camera2 RAW: ${if (raw) "tersedia" else "tidak tersedia"}"
        Log.i(
            "GwixCamera",
            "$summary; cameraId=$cameraId; exposureTimeRange=$exposureRange; sensitivityRange=$isoRange"
        )
        return summary
    }

    fun enableNightSight(exposureIndex: Int): NightSightResult {
        portraitExtensionActive = false
        if (isExtensionAvailableSafely(ExtensionMode.NIGHT) && enableExtension(ExtensionMode.NIGHT)) {
            nightOemActive = true
            resetExposureCompensation()
            return NightSightResult.OEM_EXTENSION
        }

        nightOemActive = false
        disableExtensions()
        if (controller.cameraInfo == null || controller.cameraControl == null) return NightSightResult.UNAVAILABLE

        // Preview tetap normal seperti kamera biasa; pencerahan terjadi saat jepret (lihat captureNight).
        return NightSightResult.EXPOSURE_FALLBACK
    }

    fun disableNightSight() {
        nightOemActive = false
        setLongExposure(false)
        disableExtensions()
        resetExposureCompensation()
    }

    @androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
    @kotlin.OptIn(ExperimentalCamera2Interop::class)
    private fun setLongExposure(enable: Boolean) {
        try {
            val control = controller.cameraControl ?: return
            val camera2 = Camera2CameraControl.from(control)
            if (!enable) {
                camera2.clearCaptureRequestOptions()
                return
            }
            val range = lowFpsRange() ?: return
            camera2.setCaptureRequestOptions(
                CaptureRequestOptions.Builder()
                    .setCaptureRequestOption(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, range)
                    .build()
            )
        } catch (error: Throwable) {
            Log.w("GwixCamera", "Long exposure option not applied", error)
        }
    }

    private fun lowFpsRange(): Range<Int>? {
        return try {
            val manager = appContext.getSystemService(Context.CAMERA_SERVICE) as android.hardware.camera2.CameraManager
            val facing = if (front) CameraCharacteristics.LENS_FACING_FRONT else CameraCharacteristics.LENS_FACING_BACK
            val id = manager.cameraIdList.firstOrNull {
                manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == facing
            } ?: return null
            val ranges = manager.getCameraCharacteristics(id)
                .get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES) ?: return null
            val usable = ranges.filter { it.lower >= 5 && it.upper >= 10 }
            // Utamakan batas bawah >= 8 fps (rana maks sekitar 1/8 dtk) agar frame tidak buram oleh goyangan tangan.
            // Frame lebih pendek dikompensasi jumlah frame yang lebih banyak saat merge.
            val sharper = usable.filter { it.lower >= 8 }
            val picked = (if (sharper.isNotEmpty()) sharper else usable)
                .minWithOrNull(compareBy<Range<Int>>({ it.lower }, { -it.upper }))
            Log.i("GwixCamera", "night fps range: " + picked + " dari " + ranges.joinToString())
            picked
        } catch (error: Throwable) {
            Log.w("GwixCamera", "Could not read FPS ranges", error)
            null
        }
    }

    /**
     * Night Sight multi-frame ala LMC: preview normal, saat shutter ditekan kamera "menunggu".
     * 1) Frame uji mengukur gelapnya scene.
     * 2) Scene terang: pakai 3 frame biasa. Scene gelap: eksposur dinaikkan sesuai gelapnya,
     *    lalu 4-8 frame diambil (makin gelap makin banyak dan makin lama).
     * 3) Frame digabung dan dicerahkan di NightProcessor.
     * Jika kamera punya Night Extension bawaan, itu yang dipakai.
     */
    fun captureNight(onProgress: (String) -> Unit, done: (Boolean, String?, android.net.Uri?) -> Unit) {
        if (nightOemActive) {
            capture(done)
            return
        }
        if (nightBusy) return
        nightBusy = true
        onProgress("Night Sight — tahan HP tetap diam")
        grabFrame { probe, error ->
            if (probe == null) {
                finishNight(done, false, error ?: "Frame tidak terbaca", null)
                return@grabFrame
            }
            val stats = NightProcessor.sceneStats(probe.jpeg)
            val luma = stats.mean
            // EV capture: negatif jika ada sumber cahaya yang hampir clip (lampu), supaya tidak meledak di frame mentah.
            val evTarget = nightEvFor(stats)
            val plan = createNightPlan(stats)
            // Scene normal cukup tiga sampel; scene gelap mengikuti rencana eksposur dan dibatasi agar tidak terlalu lama.
            val total = when (plan.level) {
                DarknessLevel.NORMAL -> 3
                DarknessLevel.LOW -> plan.frames.coerceIn(6, 8)
                DarknessLevel.DARK, DarknessLevel.VERY_DARK -> plan.frames.coerceIn(8, 10)
            }
            Log.i(
                "GwixCamera",
                "night probe: mean=" + Math.round(luma) + " clip%=" + Math.round(stats.clipFrac * 10000f) / 100f +
                    " p99=" + stats.p99 + " evTarget=" + evTarget + " level=" + plan.level +
                    " exposureNs=" + plan.exposureNs + " iso=" + plan.iso + " frames=" + total
            )
            if (luma >= 110f && evTarget >= 0f) {
                // Scene sudah terang: frame uji ikut dipakai, tidak ada penambahan eksposur.
                collectNightFrames(mutableListOf(probe), total, onProgress, done, null, plan)
            } else {
                val darkness = (1f - luma / 120f).coerceIn(0f, 1f)
                applyNightBoost(darkness, evTarget)
                onProgress("Night Sight — menyesuaikan eksposur…")
                android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                    collectNightFrames(mutableListOf(), total, onProgress, done, null, plan)
                }, 700)
            }
        }
    }

    /**
     * HDR+ software (exposure bracketing + fusion): frame normal sebagai acuan, frame gelap untuk
     * menyelamatkan langit/lampu, dan (Enhanced) frame terang untuk bayangan. Semua dijajarkan lalu
     * digabung per piksel di NightProcessor, sehingga warna dan kecerahan tetap natural.
     */
    fun captureHdr(enhanced: Boolean, onProgress: (String) -> Unit, done: (Boolean, String?, android.net.Uri?) -> Unit) {
        if (nightBusy) return
        nightBusy = true
        // Pasangan (EV, jumlah frame). Frame pertama harus EV 0 karena menjadi acuan.
        val plan = if (enhanced) listOf(0f to 2, -1.5f to 2, 1f to 2, 2f to 1) else listOf(0f to 2, -1.5f to 1, 1f to 2)
        onProgress("HDR+ — tahan HP tetap diam")
        collectHdrFrames(plan, 0, mutableListOf(), NightProcessor.HdrSettings(enhanced), onProgress, done)
    }

    private fun collectHdrFrames(
        plan: List<Pair<Float, Int>>,
        step: Int,
        frames: MutableList<NightProcessor.Frame>,
        settings: NightProcessor.HdrSettings,
        onProgress: (String) -> Unit,
        done: (Boolean, String?, android.net.Uri?) -> Unit
    ) {
        val total = plan.sumOf { it.second }
        if (step >= plan.size) {
            clearNightBoost()
            onProgress("Memproses HDR+…")
            NightProcessor.process(appContext, frames, settings) { uri, error ->
                if (uri != null) finishNight(done, true, null, uri)
                else finishNight(done, false, error ?: "unknown", null)
            }
            return
        }
        setExposureEv(plan[step].first)
        // Beri waktu AE menyesuaikan eksposur baru (tidak perlu untuk EV 0 di awal).
        val wait = if (step == 0) 0L else 450L
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            grabHdrGroup(plan[step].second, plan[step].first, frames, total, onProgress) { ok, error ->
                if (!ok && frames.isEmpty()) finishNight(done, false, error ?: "Frame tidak terbaca", null)
                else collectHdrFrames(plan, step + 1, frames, settings, onProgress, done)
            }
        }, wait)
    }

    private fun grabHdrGroup(
        count: Int,
        ev: Float,
        frames: MutableList<NightProcessor.Frame>,
        total: Int,
        onProgress: (String) -> Unit,
        next: (Boolean, String?) -> Unit
    ) {
        if (count <= 0) {
            next(true, null)
            return
        }
        grabFrame { frame, error ->
            if (frame == null) {
                next(false, error)
                return@grabFrame
            }
            frames.add(NightProcessor.Frame(frame.jpeg, frame.rotation, frame.crop, ev))
            onProgress("HDR+ " + frames.size + "/" + total + " — tahan HP tetap diam")
            grabHdrGroup(count - 1, ev, frames, total, onProgress, next)
        }
    }

    /** Pasang kompensasi eksposur (EV) sedekat mungkin dengan target. */
    private fun setExposureEv(targetEv: Float) {
        try {
            val info = controller.cameraInfo
            val control = controller.cameraControl
            if (info == null || control == null) return
            val exposure = info.exposureState
            val step = exposure.exposureCompensationStep.toFloat()
            if (!exposure.isExposureCompensationSupported || step <= 0f) return
            val range = exposure.exposureCompensationRange
            control.setExposureCompensationIndex(Math.round(targetEv / step).coerceIn(range.lower, range.upper))
        } catch (error: Throwable) {
            Log.w("GwixCamera", "Exposure bracket failed", error)
        }
    }

    /**
     * EV capture malam dari statistik frame uji. Ada lampu hampir clip -> EV negatif (-0,5..-2) agar lampu tidak
     * meledak sebelum merge (frame yang sudah clip tidak bisa dipulihkan); selebihnya EV positif kecil sesuai gelapnya scene.
     * Bayangan diangkat belakangan di NightProcessor, bukan dengan eksposur berlebih.
     */
    private fun nightEvFor(stats: NightProcessor.NightStats): Float {
        val clip = stats.clipFrac
        val highlightEv = when {
            clip > 0.020f -> -2.0f
            clip > 0.005f -> -1.5f
            clip > 0.001f -> -1.0f
            clip > 0.0002f -> -0.5f
            else -> 0f
        }
        if (highlightEv < 0f) return highlightEv
        val darkness = (1f - stats.mean / 120f).coerceIn(0f, 1f)
        return 0.8f * darkness
    }

    /**
     * Gunakan statistik JPEG probe untuk mengklasifikasikan gelapnya scene, lalu ambil batas
     * exposure/ISO perangkat untuk menyusun rencana burst. CameraX tetap mengatur sesi capture;
     * rencana ini menentukan jumlah frame dan bobot noise untuk merger software.
     */
    private fun createNightPlan(stats: NightProcessor.NightStats): NightPlan {
        val mean = stats.mean.coerceAtLeast(1f)
        val level = when {
            mean < 24f -> DarknessLevel.VERY_DARK
            mean < 50f -> DarknessLevel.DARK
            mean < 90f -> DarknessLevel.LOW
            else -> DarknessLevel.NORMAL
        }
        val reading = LightReading(level, 0f, (118.0 / mean).coerceIn(0.5, 30.0))
        return try {
            val manager = appContext.getSystemService(Context.CAMERA_SERVICE) as android.hardware.camera2.CameraManager
            val facing = if (front) CameraCharacteristics.LENS_FACING_FRONT else CameraCharacteristics.LENS_FACING_BACK
            val id = manager.cameraIdList.firstOrNull {
                manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == facing
            } ?: error("Kamera tidak ditemukan")
            val chars = manager.getCameraCharacteristics(id)
            if (chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE) == null ||
                chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE) == null) {
                error("Rentang exposure/ISO tidak tersedia")
            }
            NightPlanner(chars).plan(reading, 0.05f)
        } catch (error: Throwable) {
            Log.w("GwixCamera", "Night planner memakai parameter aman cadangan", error)
            NightPlan(level, NightProcessor.framesFor(mean).coerceIn(6, 10), 33_333_333L, 400, 1f, false)
        }
    }

    /** Simpan JPEG hasil YUV merger dan pertahankan orientasi yang dilaporkan CameraX. */
    private fun saveNightJpeg(
        jpeg: ByteArray,
        rotation: Int,
        done: (Boolean, String?, android.net.Uri?) -> Unit
    ) {
        try {
            val finalBytes = if (rotation % 360 != 0) {
                val source = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)
                    ?: error("JPEG hasil Night Sight tidak bisa dibaca")
                val matrix = Matrix().apply { postRotate(rotation.toFloat()) }
                val rotated = Bitmap.createBitmap(source, 0, 0, source.width, source.height, matrix, true)
                if (rotated !== source) source.recycle()
                val out = ByteArrayOutputStream()
                try {
                    if (!rotated.compress(Bitmap.CompressFormat.JPEG, 95, out)) {
                        error("Gagal mengodekan orientasi foto malam")
                    }
                    out.toByteArray()
                } finally {
                    rotated.recycle()
                }
            } else jpeg

            val values = ContentValues().apply {
                put(
                    MediaStore.MediaColumns.DISPLAY_NAME,
                    "GWIX_NIGHT_" + SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date()) + ".jpg"
                )
                put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
                if (Build.VERSION.SDK_INT >= 29) {
                    put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/GwixR30")
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                }
            }
            val resolver = appContext.contentResolver
            val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                ?: error("Tidak bisa membuat file foto malam")
            try {
                val stream = resolver.openOutputStream(uri) ?: error("Tidak bisa menulis foto malam")
                stream.use { it.write(finalBytes) }
            } catch (error: Throwable) {
                runCatching { resolver.delete(uri, null, null) }
                throw error
            }
            MediaStoreSaver.publish(appContext, uri)
            ContextCompat.getMainExecutor(appContext).execute {
                finishNight(done, true, null, uri)
            }
        } catch (error: Throwable) {
            Log.e("GwixCamera", "Night JPEG save failed", error)
            ContextCompat.getMainExecutor(appContext).execute {
                finishNight(done, false, error.javaClass.simpleName + ": " + (error.message ?: "unknown"), null)
            }
        }
    }

    private fun applyNightBoost(darkness: Float, targetEv: Float) {
        try {
            val info = controller.cameraInfo
            val control = controller.cameraControl
            if (info != null && control != null) {
                val exposure = info.exposureState
                if (exposure.isExposureCompensationSupported) {
                    val step = exposure.exposureCompensationStep.toFloat()
                    if (step > 0f) {
                        val range = exposure.exposureCompensationRange
                        val index = Math.round(targetEv / step).coerceIn(range.lower, range.upper)
                        control.setExposureCompensationIndex(index)
                        Log.i("GwixCamera", "night EV: target=" + targetEv + " step=" + step + " index=" + index + " range=" + range)
                    }
                }
            }
        } catch (error: Throwable) {
            Log.w("GwixCamera", "Night exposure boost failed", error)
        }
        // Hanya saat benar-benar gelap, izinkan waktu rana lebih panjang.
        if (darkness > 0.20f) setLongExposure(true)
    }

    private fun clearNightBoost() {
        setLongExposure(false)
        resetExposureCompensation()
        // Camera2CameraControl.clearCaptureRequestOptions() also clears image-tuning overrides.
        // Restore the user's saved rear-camera settings after the Night Sight burst has ended.
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            applySavedCameraTuning()
        }, 180)
    }

    private fun finishNight(done: (Boolean, String?, android.net.Uri?) -> Unit, ok: Boolean, error: String?, uri: android.net.Uri?) {
        nightBusy = false
        clearNightBoost()
        if (ok) photoChanged(uri)
        done(ok, error, uri)
    }

    private fun collectNightFrames(
        frames: MutableList<NightProcessor.Frame>,
        total: Int,
        onProgress: (String) -> Unit,
        done: (Boolean, String?, android.net.Uri?) -> Unit,
        hdr: NightProcessor.HdrSettings?,
        nightPlan: NightPlan? = null
    ) {
        val label = if (hdr != null) "HDR+" else "Night Sight"
        if (frames.size >= total) {
            clearNightBoost()
            onProgress("Memproses " + label + "…")
            if (hdr == null && nightPlan != null) {
                CameraXNightPipeline.processJpegs(frames.map { it.jpeg }, nightPlan) { jpeg, error ->
                    if (jpeg == null) {
                        ContextCompat.getMainExecutor(appContext).execute {
                            finishNight(done, false, error ?: "Pemrosesan Night Sight gagal", null)
                        }
                    } else {
                        saveNightJpeg(jpeg, frames.first().rotation, done)
                    }
                }
            } else {
                NightProcessor.process(appContext, frames, hdr) { uri, error ->
                    if (uri != null) finishNight(done, true, null, uri)
                    else finishNight(done, false, error ?: "unknown", null)
                }
            }
            return
        }
        grabFrame { frame, error ->
            if (frame == null) {
                if (frames.isEmpty()) finishNight(done, false, error ?: "Frame tidak terbaca", null)
                else collectNightFrames(frames, frames.size, onProgress, done, hdr, nightPlan) // pakai yang sudah ada
                return@grabFrame
            }
            frames.add(frame)
            onProgress(label + " " + frames.size + "/" + total + " — tahan HP tetap diam")
            collectNightFrames(frames, total, onProgress, done, hdr, nightPlan)
        }
    }

    /** Ambil satu frame JPEG ke memori. */
    private fun grabFrame(callback: (NightProcessor.Frame?, String?) -> Unit) {
        try {
            controller.takePicture(
                ContextCompat.getMainExecutor(appContext),
                object : ImageCapture.OnImageCapturedCallback() {
                    override fun onCaptureSuccess(image: ImageProxy) {
                        val frame = try {
                            val buffer = image.planes[0].buffer
                            val bytes = ByteArray(buffer.remaining())
                            buffer.get(bytes)
                            NightProcessor.Frame(bytes, image.imageInfo.rotationDegrees, android.graphics.Rect(image.cropRect))
                        } catch (error: Throwable) {
                            Log.e("GwixCamera", "Night frame read failed", error)
                            null
                        } finally {
                            image.close()
                        }
                        callback(frame, if (frame == null) "Frame tidak terbaca" else null)
                    }

                    override fun onError(error: ImageCaptureException) {
                        Log.e("GwixCamera", "Night frame capture failed: " + error.javaClass.simpleName, error)
                        callback(null, error.javaClass.simpleName + ": " + (error.message ?: "unknown"))
                    }
                }
            )
        } catch (error: Exception) {
            Log.e("GwixCamera", "Night capture exception", error)
            callback(null, error.javaClass.simpleName + ": " + (error.message ?: "unknown"))
        }
    }

    private fun resetExposureCompensation() {
        runCatching {
            val control = controller.cameraControl ?: return@runCatching
            val state = controller.cameraInfo?.exposureState
            val requested = if (front) 0 else cameraPrefs.getInt("exposure_index", 0)
            val restored = state?.let {
                requested.coerceIn(it.exposureCompensationRange.lower, it.exposureCompensationRange.upper)
            } ?: requested
            control.setExposureCompensationIndex(restored)
        }.onFailure { Log.w("GwixCamera", "Could not restore exposure compensation", it) }
    }

    fun enablePortraitMode(): Boolean {
        val active = extensionsManager != null && enableExtension(ExtensionMode.BOKEH)
        portraitExtensionActive = active
        if (!active) disableExtensions()
        return active
    }

    fun disableExtensions() {
        portraitExtensionActive = false
        runCatching { controller.cameraSelector = baseSelector() }
            .onFailure { Log.e("GwixCamera", "Unable to disable camera extension", it) }
    }

    fun switchCamera() {
        if (recording != null) {
            recording?.stop()
            recording = null
        }
        disableNightSight()
        val customIds = customCameraIds().filter { availableCameraIds().contains(it) }
        if (customIds.size > 1) {
            val currentIndex = customIds.indexOf(activeCameraId()).let { if (it < 0) 0 else it }
            selectCameraId(customIds[(currentIndex + 1) % customIds.size])
        } else {
            val targetFacing = if (front) CameraCharacteristics.LENS_FACING_BACK else CameraCharacteristics.LENS_FACING_FRONT
            val nextId = runCatching {
                val manager = appContext.getSystemService(Context.CAMERA_SERVICE) as android.hardware.camera2.CameraManager
                manager.cameraIdList.firstOrNull { id ->
                    manager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) == targetFacing
                }
            }.getOrNull()
            if (nextId != null) selectCameraId(nextId) else {
                selectedCameraId = null
                front = !front
                controller.cameraSelector = baseSelector()
            }
        }
        controller.imageCaptureFlashMode = ImageCapture.FLASH_MODE_OFF
        runCatching { controller.enableTorch(false) }
    }

    fun hasFlash(): Boolean = runCatching { controller.cameraInfo?.hasFlashUnit() == true }.getOrDefault(false)

    fun setLightMode(mode: String) {
        val flashOn = mode.trim().equals("flash", ignoreCase = true) && hasFlash()
        controller.imageCaptureFlashMode =
            if (flashOn) ImageCapture.FLASH_MODE_ON else ImageCapture.FLASH_MODE_OFF
        if (!flashOn) {
            runCatching { controller.enableTorch(false) }
                .onFailure { Log.w("GwixCamera", "Could not switch torch off", it) }
        }
    }

    /** Rasio foto dan preview: "4:3" atau "16:9" (nilai lama "full" diperlakukan sebagai 16:9). */
    fun setRatio(ratio: String) {
        val aspect = if (ratio == "4:3") AspectRatio.RATIO_4_3 else AspectRatio.RATIO_16_9
        runCatching {
            val size = androidx.camera.view.CameraController.OutputSize(aspect)
            controller.previewTargetSize = size
            controller.imageCaptureTargetSize = size
        }.onFailure { Log.e("GwixCamera", "Unable to set ratio " + ratio, it) }
    }

    fun setZoom(value: Float) {
        val state = controller.zoomState.value ?: return
        val safe = value.coerceIn(state.minZoomRatio, state.maxZoomRatio)
        runCatching { controller.setZoomRatio(safe) }
            .onFailure { Log.e("GwixCamera", "setZoomRatio failed: " + it.javaClass.simpleName, it) }
    }

    fun toggleVideo(message: (String) -> Unit): Boolean {
        if (recording != null) {
            recording?.stop()
            recording = null
            message("Menghentikan rekaman…")
            return false
        }
        return try {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME,
                    "GWIX_VIDEO_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".mp4")
                put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/GwixR30")
            }
            val output = MediaStoreOutputOptions.Builder(
                appContext.contentResolver, MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            ).setContentValues(values).build()
            val audioGranted = ContextCompat.checkSelfPermission(
                appContext, android.Manifest.permission.RECORD_AUDIO
            ) == android.content.pm.PackageManager.PERMISSION_GRANTED
            recording = controller.startRecording(
                output,
                if (audioGranted) AudioConfig.create(true) else AudioConfig.AUDIO_DISABLED,
                ContextCompat.getMainExecutor(appContext),
                Consumer { event ->
                    if (event is VideoRecordEvent.Finalize) {
                        recording = null
                        if (event.hasError()) {
                            Log.e("GwixCamera", "Video finalize error: " + event.error, event.cause)
                            message("Video gagal: " + event.error)
                        } else {
                            message("Video tersimpan di Movies/GwixR30")
                        }
                    }
                }
            )
            message(if (audioGranted) "Merekam video dengan audio" else "Izin mikrofon belum diberikan, video tanpa audio")
            true
        } catch (error: Exception) {
            recording = null
            Log.e("GwixCamera", "Video start failed: " + error.javaClass.simpleName, error)
            message("Video gagal: " + error.javaClass.simpleName)
            false
        }
    }

    fun capture(done: (Boolean, String?, android.net.Uri?) -> Unit) {
        try {
            controller.takePicture(
                MediaStoreSaver.outputOptions(appContext),
                ContextCompat.getMainExecutor(appContext),
                object : ImageCapture.OnImageSavedCallback {
                    override fun onImageSaved(result: ImageCapture.OutputFileResults) {
                        MediaStoreSaver.publish(appContext, result.savedUri)
                        photoChanged(result.savedUri)
                        done(true, null, result.savedUri)
                    }
                    override fun onError(error: ImageCaptureException) {
                        Log.e("GwixCamera", "Photo capture failed: " + error.javaClass.simpleName, error)
                        done(false, error.javaClass.simpleName + ": " + (error.message ?: "unknown"), null)
                    }
                }
            )
        } catch (error: Exception) {
            Log.e("GwixCamera", "Photo capture exception: " + error.javaClass.simpleName, error)
            done(false, error.javaClass.simpleName + ": " + (error.message ?: "unknown"), null)
        }
    }

    fun capturePortrait(done: (Boolean, String?, android.net.Uri?) -> Unit) {
        if (portraitExtensionActive) {
            capture(done)
            return
        }
        capture { success, error, uri ->
            if (!success || uri == null) {
                done(success, error, uri)
                return@capture
            }
            PortraitProcessor.process(appContext, uri) { processed ->
                photoChanged(uri)
                if (processed) {
                    done(true, null, uri)
                } else {
                    done(true, "Efek Portrait gagal diterapkan. Foto asli tetap disimpan.", uri)
                }
            }
        }
    }
}

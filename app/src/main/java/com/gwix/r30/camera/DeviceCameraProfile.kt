package com.gwix.r30.camera

import android.content.Context
import android.graphics.ImageFormat
import android.hardware.Sensor
import android.hardware.SensorManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.os.Build

enum class CapabilityStatus { SUPPORTED, PARTIAL, UNSUPPORTED }

data class CameraCapabilityItem(
    val title: String,
    val status: CapabilityStatus,
    val detail: String
)

data class DeviceCameraProfile(
    val deviceName: String,
    val cameraId: String,
    val availableCameraIds: String,
    val hardwareLevel: String,
    val exposureRange: String,
    val isoRange: String,
    val rawOutputSizes: Int,
    val capabilities: List<CameraCapabilityItem>
)

/**
 * Reads Camera2 metadata for the rear camera.
 *
 * These indicators report advertised hardware/API support. A supported item does
 * not imply that the current still-photo pipeline is already using that control.
 */
object DeviceCameraProfileReader {
    fun read(context: Context): DeviceCameraProfile {
        val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val cameraId = manager.cameraIdList.firstOrNull { id ->
            manager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) ==
                CameraCharacteristics.LENS_FACING_BACK
        } ?: error("Rear camera not found")

        val chars = manager.getCameraCharacteristics(cameraId)
        val available = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
            ?: intArrayOf()
        val exposure = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
        val sensitivity = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
        val rawSizes = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?.getOutputSizes(ImageFormat.RAW_SENSOR)?.size ?: 0

        fun hasCapability(value: Int) = available.contains(value)
        fun modes(values: IntArray?, names: Map<Int, String>): String {
            if (values == null || values.isEmpty()) return "Not reported by camera"
            return values.map { names[it] ?: "Mode $it" }.distinct().joinToString(", ")
        }

        val awbModes = chars.get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES)
        val afModes = chars.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)
        val nrModes = chars.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES)
        val edgeModes = chars.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES)
        val sceneModes = chars.get(CameraCharacteristics.CONTROL_AVAILABLE_SCENE_MODES)
        val hasGyro = (context.getSystemService(Context.SENSOR_SERVICE) as SensorManager)
            .getDefaultSensor(Sensor.TYPE_GYROSCOPE) != null

        val hardwareLevel = when (chars.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)) {
            CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY -> "LEGACY"
            CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> "LIMITED"
            CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> "FULL"
            CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> "LEVEL_3"
            CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_EXTERNAL -> "EXTERNAL"
            else -> "Unknown"
        }

        val capabilities = listOf(
            CameraCapabilityItem(
                "RAW / DNG",
                if (hasCapability(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW) && rawSizes > 0)
                    CapabilityStatus.SUPPORTED else CapabilityStatus.UNSUPPORTED,
                if (rawSizes > 0) "$rawSizes RAW output size(s) reported."
                else "RAW_SENSOR output is not exposed by this rear camera."
            ),
            CameraCapabilityItem(
                "Manual shutter and ISO",
                if (hasCapability(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR) &&
                    exposure != null && sensitivity != null) CapabilityStatus.SUPPORTED else CapabilityStatus.UNSUPPORTED,
                if (exposure != null && sensitivity != null)
                    "Exposure range: ${exposure.lower}–${exposure.upper} ns; ISO: ${sensitivity.lower}–${sensitivity.upper}."
                else "Manual sensor control or its ranges are not available."
            ),
            CameraCapabilityItem(
                "Manual color processing",
                if (hasCapability(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_POST_PROCESSING))
                    CapabilityStatus.SUPPORTED else CapabilityStatus.UNSUPPORTED,
                if (hasCapability(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_POST_PROCESSING))
                    "Camera2 advertises manual post-processing support."
                else "Manual post-processing is not advertised."
            ),
            CameraCapabilityItem(
                "Auto white balance",
                if (awbModes?.contains(CameraMetadata.CONTROL_AWB_MODE_AUTO) == true)
                    CapabilityStatus.SUPPORTED else CapabilityStatus.UNSUPPORTED,
                modes(awbModes, mapOf(
                    CameraMetadata.CONTROL_AWB_MODE_AUTO to "Auto",
                    CameraMetadata.CONTROL_AWB_MODE_INCANDESCENT to "Incandescent",
                    CameraMetadata.CONTROL_AWB_MODE_FLUORESCENT to "Fluorescent",
                    CameraMetadata.CONTROL_AWB_MODE_WARM_FLUORESCENT to "Warm fluorescent",
                    CameraMetadata.CONTROL_AWB_MODE_DAYLIGHT to "Daylight",
                    CameraMetadata.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT to "Cloudy",
                    CameraMetadata.CONTROL_AWB_MODE_TWILIGHT to "Twilight",
                    CameraMetadata.CONTROL_AWB_MODE_SHADE to "Shade"
                ))
            ),
            CameraCapabilityItem(
                "Noise reduction",
                when {
                    nrModes == null || nrModes.isEmpty() -> CapabilityStatus.UNSUPPORTED
                    nrModes.contains(CameraMetadata.NOISE_REDUCTION_MODE_HIGH_QUALITY) -> CapabilityStatus.SUPPORTED
                    else -> CapabilityStatus.PARTIAL
                },
                modes(nrModes, mapOf(
                    CameraMetadata.NOISE_REDUCTION_MODE_OFF to "Off",
                    CameraMetadata.NOISE_REDUCTION_MODE_FAST to "Fast",
                    CameraMetadata.NOISE_REDUCTION_MODE_HIGH_QUALITY to "High quality",
                    CameraMetadata.NOISE_REDUCTION_MODE_MINIMAL to "Minimal",
                    CameraMetadata.NOISE_REDUCTION_MODE_ZERO_SHUTTER_LAG to "Zero-shutter-lag"
                ))
            ),
            CameraCapabilityItem(
                "Edge enhancement / detail",
                when {
                    edgeModes == null || edgeModes.isEmpty() -> CapabilityStatus.UNSUPPORTED
                    edgeModes.contains(CameraMetadata.EDGE_MODE_HIGH_QUALITY) -> CapabilityStatus.SUPPORTED
                    else -> CapabilityStatus.PARTIAL
                },
                modes(edgeModes, mapOf(
                    CameraMetadata.EDGE_MODE_OFF to "Off",
                    CameraMetadata.EDGE_MODE_FAST to "Fast",
                    CameraMetadata.EDGE_MODE_HIGH_QUALITY to "High quality",
                    CameraMetadata.EDGE_MODE_ZERO_SHUTTER_LAG to "Zero-shutter-lag"
                ))
            ),
            CameraCapabilityItem(
                "Autofocus",
                if (afModes?.any { it != CameraMetadata.CONTROL_AF_MODE_OFF } == true)
                    CapabilityStatus.SUPPORTED else CapabilityStatus.UNSUPPORTED,
                modes(afModes, mapOf(
                    CameraMetadata.CONTROL_AF_MODE_OFF to "Off",
                    CameraMetadata.CONTROL_AF_MODE_AUTO to "Auto",
                    CameraMetadata.CONTROL_AF_MODE_MACRO to "Macro",
                    CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO to "Continuous video",
                    CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE to "Continuous photo",
                    CameraMetadata.CONTROL_AF_MODE_EDOF to "EDOF"
                ))
            ),
            CameraCapabilityItem(
                "Multi-frame burst",
                if (hasCapability(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_BURST_CAPTURE))
                    CapabilityStatus.SUPPORTED else CapabilityStatus.PARTIAL,
                if (hasCapability(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_BURST_CAPTURE))
                    "Hardware advertises burst capture; actual speed still depends on the camera HAL."
                else "Sequential CameraX captures may work, but hardware burst performance is not guaranteed."
            ),
            CameraCapabilityItem(
                "Gyroscope",
                if (hasGyro) CapabilityStatus.SUPPORTED else CapabilityStatus.UNSUPPORTED,
                if (hasGyro) "A gyroscope sensor was found."
                else "No gyroscope found; motion estimation needs a fallback."
            ),
            CameraCapabilityItem(
                "Built-in scene modes",
                if (sceneModes == null || sceneModes.isEmpty() ||
                    sceneModes.contentEquals(intArrayOf(CameraMetadata.CONTROL_SCENE_MODE_DISABLED)))
                    CapabilityStatus.UNSUPPORTED else CapabilityStatus.PARTIAL,
                if (sceneModes == null || sceneModes.isEmpty()) "Scene modes are not reported."
                else "Reported scene mode IDs: " + sceneModes.joinToString()
            )
        )

        return DeviceCameraProfile(
            deviceName = "${Build.MANUFACTURER} ${Build.MODEL}".trim(),
            cameraId = cameraId,
            availableCameraIds = manager.cameraIdList.joinToString(","),
            hardwareLevel = hardwareLevel,
            exposureRange = exposure?.let { "${it.lower}–${it.upper} ns" } ?: "Unavailable",
            isoRange = sensitivity?.let { "${it.lower}–${it.upper}" } ?: "Unavailable",
            rawOutputSizes = rawSizes,
            capabilities = capabilities
        )
    }
}

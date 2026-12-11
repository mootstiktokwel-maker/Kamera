package com.gwix.r30.model

data class CameraConfig(
    val name: String = "Default",
    val description: String = "Balanced default camera setup",
    val zoomOptions: List<Float> = listOf(1f, 2f),
    val modes: List<String> = listOf("night", "portrait", "camera", "video"),
    val flash: Boolean = true,
    val lightMode: String = "off",
    val hdr: String = "off",
    val timer: String = "off",
    val ratio: String = "4:3",
    val exposureCompensation: Int = 1,
    val nightExposure: Int = 2,
    val imported: Boolean = false
) {
    fun isValid() = name.isNotBlank() && zoomOptions.isNotEmpty() &&
        zoomOptions.all { it > 0f && it <= 20f } &&
        modes.all { it in listOf("night", "portrait", "camera", "video", "modes") } &&
        lightMode.lowercase() in listOf("off", "night", "flash") &&
        hdr in listOf("off", "on", "enhanced") &&
        timer in listOf("off", "3", "10") &&
        ratio in listOf("4:3", "16:9", "full")
}

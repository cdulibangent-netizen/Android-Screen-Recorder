package com.cdulibangent.screenrecorder

data class RecorderConfig(
    val width: Int,
    val height: Int,
    val fps: Int,
    val bitrate: Int,
    val mime: String,
    val hardwareEncoderName: String?,
    val microphoneEnabled: Boolean = false
) {
    val resolutionLabel: String get() = "${width}×${height}"
    val codecLabel: String get() = if (mime == "video/hevc") "H.265 / HEVC" else "H.264 / AVC"
}

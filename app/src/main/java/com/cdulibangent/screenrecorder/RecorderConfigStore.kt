package com.cdulibangent.screenrecorder

import android.content.Context

object RecorderConfigStore {
    private const val PREFS = "recorder_settings"
    fun save(context: Context, config: RecorderConfig) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putInt("width", config.width).putInt("height", config.height)
            .putInt("fps", config.fps).putInt("bitrate", config.bitrate)
            .putString("mime", config.mime).putString("encoder", config.hardwareEncoderName)
            .putBoolean("microphone_enabled", config.microphoneEnabled).apply()
    }
    fun read(context: Context): RecorderConfig {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return RecorderConfig(
            p.getInt("width", 720), p.getInt("height", 1280), p.getInt("fps", 30),
            p.getInt("bitrate", 5_000_000), p.getString("mime", "video/avc") ?: "video/avc",
            p.getString("encoder", null), p.getBoolean("microphone_enabled", false)
        )
    }
}

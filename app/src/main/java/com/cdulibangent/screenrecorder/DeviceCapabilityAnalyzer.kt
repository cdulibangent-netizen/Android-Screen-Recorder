package com.cdulibangent.screenrecorder

import android.app.ActivityManager
import android.content.Context
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.os.Build
import android.os.PowerManager
import android.os.StatFs
import android.view.WindowManager

class DeviceCapabilityAnalyzer(private val context: Context) {
    data class Encoder(val name: String, val mime: String, val hardware: Boolean, val maxWidth: Int, val maxHeight: Int, val maxFps: Int)
    data class Report(
        val cpuCores: Int,
        val availableRamBytes: Long,
        val storageBytes: Long,
        val thermalStatus: Int?,
        val encoders: List<Encoder>,
        val recommended: RecorderConfig,
        val notes: List<String>
    )

    fun analyze(): Report {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val mem = ActivityManager.MemoryInfo().also(am::getMemoryInfo)
        val storage = StatFs(context.filesDir.absolutePath).availableBytes
        val thermal = if (Build.VERSION.SDK_INT >= 29) {
            (context.getSystemService(Context.POWER_SERVICE) as PowerManager).currentThermalStatus
        } else null
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val bounds = if (Build.VERSION.SDK_INT >= 30) wm.currentWindowMetrics.bounds else {
            @Suppress("DEPRECATION") val display = wm.defaultDisplay
            @Suppress("DEPRECATION") android.graphics.Rect().also { r ->
                val p = android.graphics.Point()
                display.getRealSize(p); r.set(0, 0, p.x, p.y)
            }
        }
        val encoders = discoverEncoders()
        val avc = encoders.filter { it.mime == "video/avc" && it.hardware }
        val hevc = encoders.filter { it.mime == "video/hevc" && it.hardware }
        val chosen = (hevc.ifEmpty { avc }).maxByOrNull { it.maxWidth.toLong() * it.maxHeight }
        val notes = mutableListOf<String>()
        if (mem.availMem < 900_000_000L) notes += "RAM khả dụng thấp: ưu tiên cấu hình nhẹ."
        if (storage < 1_000_000_000L) notes += "Dung lượng trống thấp."
        if (thermal != null && thermal >= PowerManager.THERMAL_STATUS_SEVERE) notes += "Thiết bị đang quá nóng; nên chờ nguội."
        if (chosen == null) notes += "Không phát hiện encoder AVC/HEVC phần cứng phù hợp."
        val short = minOf(bounds.width(), bounds.height()).coerceAtLeast(480)
        val targetShort = when {
            mem.availMem < 900_000_000L || (thermal != null && thermal >= PowerManager.THERMAL_STATUS_SEVERE) -> 480
            short >= 1080 -> 1080
            short >= 720 -> 720
            else -> 480
        }.coerceAtMost(short)
        val scale = targetShort.toFloat() / short
        val width = even(bounds.width() * scale)
        val height = even(bounds.height() * scale)
        val fps = if (chosen != null && chosen.maxFps >= 60 && targetShort <= 1080 && mem.availMem > 1_500_000_000L) 60 else 30
        val bitrate = when (targetShort) { in 1080..Int.MAX_VALUE -> 8_000_000; in 720..1079 -> 5_000_000; else -> 2_500_000 }
        val config = RecorderConfig(width, height, fps, bitrate, chosen?.mime ?: "video/avc", chosen?.name)
        return Report(Runtime.getRuntime().availableProcessors(), mem.availMem, storage, thermal, encoders, config, notes)
    }

    private fun discoverEncoders(): List<Encoder> {
        val list = mutableListOf<Encoder>()
        for (info in MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos) {
            if (!info.isEncoder) continue
            for (mime in info.supportedTypes) {
                if (!mime.equals("video/avc", true) && !mime.equals("video/hevc", true)) continue
                val caps = runCatching { info.getCapabilitiesForType(mime) }.getOrNull() ?: continue
                val video = caps.videoCapabilities ?: continue
                val hardware = if (Build.VERSION.SDK_INT >= 29) info.isHardwareAccelerated else
                    !info.name.startsWith("OMX.google.", true) && !info.name.startsWith("c2.android.", true)
                val maxWidth = video.supportedWidths.upper
                val maxHeight = video.supportedHeights.upper
                val maxFps = runCatching {
                    video.getSupportedFrameRatesFor(
                        minOf(maxWidth, 1920).coerceAtLeast(2),
                        minOf(maxHeight, 1080).coerceAtLeast(2)
                    ).upper.toInt()
                }.getOrDefault(30)
                list += Encoder(info.name, mime.lowercase(), hardware, maxWidth, maxHeight, maxFps)
            }
        }
        return list.distinctBy { it.name + it.mime }
    }

    private fun even(value: Float) = value.toInt().coerceAtLeast(2) and -2
}

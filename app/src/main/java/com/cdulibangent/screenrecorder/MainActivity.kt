package com.cdulibangent.screenrecorder

import android.app.Activity
import android.os.Bundle
import android.widget.Button
import android.widget.TextView
import java.util.concurrent.Executors

class MainActivity : Activity() {
    private val worker = Executors.newSingleThreadExecutor()
    private lateinit var status: TextView
    private lateinit var result: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        status = findViewById(R.id.status)
        result = findViewById(R.id.config_result)
        findViewById<Button>(R.id.auto_optimize).setOnClickListener { optimize() }
    }

    private fun optimize() {
        status.text = "Đang phân tích phần cứng…"
        worker.execute {
            val report = runCatching { DeviceCapabilityAnalyzer(applicationContext).analyze() }
            runOnUiThread {
                report.onSuccess { r ->
                    val c = r.recommended
                    result.text = buildString {
                        append("Đề xuất: ${c.resolutionLabel} · ${c.fps} FPS\n")
                        append("${c.codecLabel} · ${c.bitrate / 1_000_000} Mbps\n")
                        append("Encoder: ${c.hardwareEncoderName ?: "Chưa có encoder phần cứng phù hợp"}\n")
                        append("CPU: ${r.cpuCores} cores · RAM trống: ${r.availableRamBytes / 1_000_000} MB\n")
                        append("Bộ nhớ trống: ${r.storageBytes / 1_000_000_000} GB")
                        r.notes.forEach { append("\n• ").append(it) }
                        append("\n\nĐây là đề xuất ban đầu, chưa phải cam kết FPS duy trì.")
                    }
                    status.text = "Phân tích hoàn tất"
                }.onFailure {
                    status.text = "Không thể phân tích thiết bị"
                    result.text = it.message ?: "Lỗi không xác định"
                }
            }
        }
    }

    override fun onDestroy() {
        worker.shutdown()
        super.onDestroy()
    }
}

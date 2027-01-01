package com.cdulibangent.screenrecorder

import android.app.Activity
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.TextView
import java.util.concurrent.Executors

class MainActivity : Activity() {
    private val worker = Executors.newSingleThreadExecutor()
    private lateinit var status: TextView
    private lateinit var result: TextView
    private lateinit var floatingButton: Button
    private val requestCaptureCode = 7301

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        status = findViewById(R.id.status)
        result = findViewById(R.id.config_result)
        floatingButton = findViewById(R.id.floating_toggle)
        findViewById<Button>(R.id.auto_optimize).setOnClickListener { optimize() }
        floatingButton.setOnClickListener { toggleFloating() }
        findViewById<Button>(R.id.start_recording).setOnClickListener { requestCapture() }
        findViewById<Button>(R.id.stop_recording).setOnClickListener {
            startService(Intent(this, RecordingService::class.java).setAction(RecordingService.ACTION_STOP))
            status.text = "Đã gửi lệnh dừng ghi hình"
        }
    }

    override fun onResume() {
        super.onResume()
        updateFloatingButton()
    }

    private fun toggleFloating() {
        if (android.os.Build.VERSION.SDK_INT >= 23 && !Settings.canDrawOverlays(this)) {
            status.text = "Hãy cấp quyền Hiển thị trên ứng dụng khác"
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            return
        }
        if (FloatingState.isRunning) {
            stopService(Intent(this, FloatingControlService::class.java))
            FloatingState.isRunning = false
            status.text = "Đã tắt nút nổi"
        } else {
            startService(Intent(this, FloatingControlService::class.java))
            FloatingState.isRunning = true
            status.text = "Nút nổi đã bật"
        }
        updateFloatingButton()
    }

    private fun updateFloatingButton() {
        if (::floatingButton.isInitialized) {
            floatingButton.text = if (FloatingState.isRunning) "TẮT NÚT NỔI" else "BẬT NÚT NỔI"
        }
    }

    private fun requestCapture() {
        val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        @Suppress("DEPRECATION")
        startActivityForResult(manager.createScreenCaptureIntent(), requestCaptureCode)
    }

    @Deprecated("Uses the platform activity result API for compatibility without extra dependencies")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != requestCaptureCode) return
        if (resultCode == RESULT_OK && data != null) {
            val serviceIntent = Intent(this, RecordingService::class.java).apply {
                putExtra(RecordingService.EXTRA_RESULT_CODE, resultCode)
                putExtra(RecordingService.EXTRA_RESULT_DATA, data)
            }
            startForegroundService(serviceIntent)
            status.text = "Đã gửi yêu cầu bắt đầu ghi hình"
        } else status.text = "Quyền chia sẻ màn hình chưa được cấp"
    }

    private fun optimize() {
        status.text = "Đang phân tích phần cứng…"
        worker.execute {
            val report = runCatching { DeviceCapabilityAnalyzer(applicationContext).analyze() }
            runOnUiThread {
                report.onSuccess { r ->
                    RecorderConfigStore.save(applicationContext, r.recommended)
                    val c = r.recommended
                    result.text = buildString {
                        append("Đề xuất đã lưu: ${c.resolutionLabel} · ${c.fps} FPS\n")
                        append("${c.codecLabel} · ${c.bitrate / 1_000_000} Mbps\n")
                        append("Encoder: ${c.hardwareEncoderName ?: "Không có encoder phần cứng phù hợp"}\n")
                        append("CPU: ${r.cpuCores} cores · RAM trống: ${r.availableRamBytes / 1_000_000} MB\n")
                        append("Bộ nhớ trống: ${r.storageBytes / 1_000_000_000} GB")
                        r.notes.forEach { append("\n• ").append(it) }
                    }
                    status.text = "AUTO OPTIMIZE hoàn tất"
                }.onFailure {
                    status.text = "Phân tích thất bại"
                    result.text = it.message ?: "Lỗi không xác định"
                }
            }
        }
    }

    override fun onDestroy() { worker.shutdown(); super.onDestroy() }
}

/** Process-local UI hint; the overlay itself is a started service. */
object FloatingState { @Volatile var isRunning: Boolean = false }

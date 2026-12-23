package com.cdulibangent.screenrecorder

import android.app.Activity
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.provider.Settings
import android.widget.Button
import android.widget.TextView
import android.app.AlertDialog
import java.util.concurrent.Executors

class MainActivity : Activity() {
    private val worker = Executors.newSingleThreadExecutor()
    private lateinit var status: TextView
    private lateinit var result: TextView
    private val requestCaptureCode = 7301
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        status = findViewById(R.id.status)
        result = findViewById(R.id.config_result)
        findViewById<Button>(R.id.auto_optimize).setOnClickListener { optimize() }
        findViewById<Button>(R.id.start_recording).setOnClickListener { requestRecordingPermission() }
        findViewById<Button>(R.id.stop_recording).setOnClickListener {
            startService(Intent(this, RecordingService::class.java).setAction(RecordingService.ACTION_STOP))
            status.text = "Đã gửi lệnh dừng ghi hình. Video nằm trong Movies/ScreenRecorder."
        }
        findViewById<Button>(R.id.floating_control).setOnClickListener { enableFloatingControl() }
        findViewById<Button>(R.id.video_library).setOnClickListener { showVideoLibrary() }
    }

    private fun requestRecordingPermission() {
        val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        @Suppress("DEPRECATION")
        startActivityForResult(manager.createScreenCaptureIntent(), requestCaptureCode)
    }

    private fun enableFloatingControl() {
        if (!Settings.canDrawOverlays(this)) {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            status.text = "Hãy cấp quyền hiển thị trên ứng dụng khác, sau đó quay lại bật điều khiển nổi."
            return
        }
        val intent = Intent(this, FloatingControllerService::class.java)
        if (android.os.Build.VERSION.SDK_INT >= 26) startForegroundService(intent) else startService(intent)
        status.text = "Điều khiển nổi đã bật. Chạm nút tím để mở bảng điều khiển."
    }

    private fun showVideoLibrary() {
        val videos = mutableListOf<Pair<String, Uri>>()
        val collection = MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        val projection = arrayOf(MediaStore.Video.Media._ID, MediaStore.Video.Media.DISPLAY_NAME,
            MediaStore.Video.Media.DURATION, MediaStore.Video.Media.SIZE)
        val selection = if (android.os.Build.VERSION.SDK_INT >= 29)
            "${MediaStore.Video.Media.RELATIVE_PATH} LIKE ?" else null
        val args = if (selection != null) arrayOf("Movies/ScreenRecorder%") else null
        contentResolver.query(collection, projection, selection, args, "${MediaStore.Video.Media.DATE_ADDED} DESC")?.use { cursor ->
            val idCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media._ID)
            val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DISPLAY_NAME)
            val durationCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DURATION)
            val sizeCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.SIZE)
            while (cursor.moveToNext()) {
                val id = cursor.getLong(idCol)
                val name = cursor.getString(nameCol) ?: "Video"
                val duration = cursor.getLong(durationCol) / 1000
                val sizeMb = cursor.getLong(sizeCol) / (1024.0 * 1024.0)
                val uri = Uri.withAppendedPath(collection, id.toString())
                videos += Pair("$name · ${duration}s · %.1f MB".format(sizeMb), uri)
            }
        }
        if (videos.isEmpty()) {
            AlertDialog.Builder(this).setTitle("Video Library")
                .setMessage("Chưa tìm thấy video trong Movies/ScreenRecorder. Hãy quay thử một video trước nhé.")
                .setPositiveButton("Đóng", null).show()
            return
        }
        AlertDialog.Builder(this).setTitle("Video Library · ${videos.size}")
            .setItems(videos.map { it.first }.toTypedArray()) { _, which ->
                startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(videos[which].second, "video/mp4")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
            }.setNegativeButton("Đóng", null).show()
    }

    @Deprecated("Platform activity result API retained for minimal dependencies")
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
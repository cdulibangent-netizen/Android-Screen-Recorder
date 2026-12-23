package com.cdulibangent.screenrecorder

import android.app.Activity
import android.Manifest
import android.content.pm.PackageManager
import android.content.Intent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.IntentFilter
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.provider.Settings
import android.widget.Button
import android.widget.TextView
import android.app.AlertDialog
import android.graphics.Point
import android.view.WindowManager
import java.util.concurrent.Executors

class MainActivity : Activity() {
    private val worker = Executors.newSingleThreadExecutor()
    private lateinit var status: TextView
    private lateinit var result: TextView
    private val requestCaptureCode = 7301
    private var waitingForOverlayPermission = false
    private val overlayPrefs by lazy { getSharedPreferences("overlay_state", MODE_PRIVATE) }
    private var overlayReceiverRegistered = false
    private val overlayStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            refreshOverlayButton()
            intent?.getStringExtra(FloatingControllerService.EXTRA_MESSAGE)
                ?.takeIf { it.isNotBlank() }?.let { status.text = it }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        status = findViewById(R.id.status)
        result = findViewById(R.id.config_result)
        findViewById<Button>(R.id.auto_optimize).setOnClickListener { optimize() }
        findViewById<Button>(R.id.recording_settings).setOnClickListener { showRecordingSettings() }
        findViewById<Button>(R.id.start_recording).setOnClickListener { requestRecordingPermission() }
        findViewById<Button>(R.id.stop_recording).setOnClickListener {
            startService(Intent(this, RecordingService::class.java).setAction(RecordingService.ACTION_STOP))
            status.text = "Đã gửi lệnh dừng ghi hình. Video nằm trong Movies/ScreenRecorder."
        }
        findViewById<Button>(R.id.floating_control).setOnClickListener { enableFloatingControl() }
        findViewById<Button>(R.id.video_library).setOnClickListener { showVideoLibrary() }
        showSavedConfig()
        refreshOverlayButton()
        handleOverlayCommand(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleOverlayCommand(intent)
    }

    private fun handleOverlayCommand(incoming: Intent?) {
        if (incoming?.action != ACTION_OVERLAY_START_RECORDING) return
        incoming.action = null
        window.decorView.post { requestRecordingPermission() }
    }

    override fun onStart() {
        super.onStart()
        if (!overlayReceiverRegistered) {
            val filter = IntentFilter(FloatingControllerService.ACTION_STATE_CHANGED)
            if (android.os.Build.VERSION.SDK_INT >= 33) {
                registerReceiver(overlayStateReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("DEPRECATION")
                registerReceiver(overlayStateReceiver, filter)
            }
            overlayReceiverRegistered = true
        }
    }

    override fun onStop() {
        if (overlayReceiverRegistered) {
            runCatching { unregisterReceiver(overlayStateReceiver) }
            overlayReceiverRegistered = false
        }
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        if (waitingForOverlayPermission) {
            waitingForOverlayPermission = false
            if (Settings.canDrawOverlays(this)) {
                startFloatingController()
                status.text = "Đã cấp quyền. Điều khiển nổi đang bật."
            } else {
                status.text = "Chưa có quyền hiển thị trên ứng dụng khác. Cậu có thể bật lại bất cứ lúc nào."
            }
        }
        refreshOverlayButton()
    }

    private fun refreshOverlayButton() {
        val enabled = overlayPrefs.getBoolean("enabled", false)
        findViewById<Button>(R.id.floating_control).text = if (enabled) "TẮT ĐIỀU KHIỂN NỔI" else "BẬT ĐIỀU KHIỂN NỔI"
    }

    private fun showSavedConfig() {
        val c = RecorderConfigStore.read(this)
        result.text = "Cấu hình hiện tại: ${c.resolutionLabel} · ${c.fps} FPS\n${c.codecLabel} · ${c.bitrate / 1_000_000.0} Mbps\nMicrophone: ${if (c.microphoneEnabled) "Bật" else "Tắt"}"
    }

    private fun showRecordingSettings() {
        val presets = arrayOf(
            "Tiết kiệm · 480p · 30 FPS",
            "Cân bằng · 720p · 30 FPS",
            "Mượt · 720p · 60 FPS",
            "Chất lượng cao · 1080p · 30 FPS",
            "Chất lượng cao + mượt · 1080p · 60 FPS"
        )
        val current = RecorderConfigStore.read(this)
        val selected = when {
            minOf(current.width, current.height) >= 1000 && current.fps >= 60 -> 4
            minOf(current.width, current.height) >= 1000 -> 3
            minOf(current.width, current.height) >= 700 && current.fps >= 60 -> 2
            minOf(current.width, current.height) >= 700 -> 1
            else -> 0
        }
        AlertDialog.Builder(this).setTitle("Recording Settings")
            .setSingleChoiceItems(presets, selected) { dialog, which ->
                val shortEdge = when (which) { 0 -> 480; 1, 2 -> 720; else -> 1080 }
                val fps = if (which == 2 || which == 4) 60 else 30
                val size = screenSize()
                val sourceShort = minOf(size.x, size.y).coerceAtLeast(480)
                val scale = minOf(1f, shortEdge.toFloat() / sourceShort)
                val width = even(size.x * scale)
                val height = even(size.y * scale)
                val bitrate = when (shortEdge) { 480 -> 2_500_000; 720 -> 5_000_000; else -> 8_000_000 }
                val updated = current.copy(width = width, height = height, fps = fps, bitrate = bitrate)
                RecorderConfigStore.save(this, updated)
                showSavedConfig()
                status.text = "Đã lưu cấu hình ghi hình. Áp dụng cho lần quay tiếp theo."
                dialog.dismiss()
            }.setNeutralButton(if (current.microphoneEnabled) "Tắt microphone" else "Bật microphone") { _, _ -> toggleMicrophone() }.setNegativeButton("Đóng", null).show()
    }


    private fun toggleMicrophone() {
        val current = RecorderConfigStore.read(this)
        if (current.microphoneEnabled) {
            RecorderConfigStore.save(this, current.copy(microphoneEnabled = false))
            status.text = "Thu âm microphone đã tắt."
            showSavedConfig()
        } else if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            RecorderConfigStore.save(this, current.copy(microphoneEnabled = true))
            status.text = "Đã bật thu âm microphone cho lần quay tiếp theo."
            showSavedConfig()
        } else {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 7302)
        }
    }

    @Deprecated("Platform permission callback")
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != 7302) return
        if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            val current = RecorderConfigStore.read(this)
            RecorderConfigStore.save(this, current.copy(microphoneEnabled = true))
            status.text = "Đã cấp quyền microphone. Cấu hình sẽ áp dụng cho lần quay tiếp theo."
        } else {
            status.text = "Chưa được cấp quyền microphone; thu âm vẫn đang tắt."
        }
        showSavedConfig()
    }

    private fun screenSize(): Point {
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        return if (android.os.Build.VERSION.SDK_INT >= 30) {
            val b = wm.currentWindowMetrics.bounds
            Point(b.width(), b.height())
        } else {
            @Suppress("DEPRECATION") val display = wm.defaultDisplay
            Point().also { @Suppress("DEPRECATION") display.getRealSize(it) }
        }
    }
    private fun even(value: Float) = value.toInt().coerceAtLeast(2) and -2

    private fun requestRecordingPermission() {
        try {
            val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            @Suppress("DEPRECATION")
            startActivityForResult(manager.createScreenCaptureIntent(), requestCaptureCode)
        } catch (error: Exception) {
            status.text = "Không thể mở xác nhận quay màn hình: ${error.localizedMessage ?: error.javaClass.simpleName}"
        }
    }

    private fun enableFloatingControl() {
        if (overlayPrefs.getBoolean("enabled", false)) {
            stopService(Intent(this, FloatingControllerService::class.java).setAction(FloatingControllerService.ACTION_STOP))
            overlayPrefs.edit().putBoolean("enabled", false).apply()
            status.text = "Đã tắt điều khiển nổi."
            refreshOverlayButton()
            return
        }
        if (!Settings.canDrawOverlays(this)) {
            waitingForOverlayPermission = true
            status.text = "Hãy bật quyền “Hiển thị trên ứng dụng khác”. Ứng dụng sẽ tự bật nút nổi khi cậu quay lại."
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            return
        }
        startFloatingController()
        status.text = "Điều khiển nổi đã bật. Chạm bong bóng để mở bảng điều khiển."
    }

    private fun startFloatingController() {
        if (!Settings.canDrawOverlays(this)) {
            status.text = "Quyền hiển thị trên ứng dụng khác chưa được bật."
            overlayPrefs.edit().putBoolean("enabled", false).apply()
            refreshOverlayButton()
            return
        }
        overlayPrefs.edit().putBoolean("enabled", false).apply()
        val intent = Intent(this, FloatingControllerService::class.java)
        try {
            if (android.os.Build.VERSION.SDK_INT >= 26) startForegroundService(intent) else startService(intent)
            status.text = "Đang khởi chạy điều khiển nổi…"
        } catch (error: Exception) {
            overlayPrefs.edit().putBoolean("enabled", false).apply()
            status.text = "Không thể khởi chạy điều khiển nổi: ${error.localizedMessage ?: error.javaClass.simpleName}"
        }
        refreshOverlayButton()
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
            try {
                startForegroundService(serviceIntent)
                status.text = "Đã gửi yêu cầu bắt đầu ghi hình"
            } catch (error: Exception) {
                status.text = "Không thể khởi chạy ghi hình: ${error.localizedMessage ?: error.javaClass.simpleName}"
            }
        } else status.text = "Quyền chia sẻ màn hình chưa được cấp"
    }

    private fun optimize() {
        status.text = "Đang phân tích phần cứng…"
        worker.execute {
            val report = runCatching { DeviceCapabilityAnalyzer(applicationContext).analyze() }
            runOnUiThread {
                report.onSuccess { r ->
                    val previous = RecorderConfigStore.read(applicationContext)
                    val optimized = r.recommended.copy(microphoneEnabled = previous.microphoneEnabled)
                    RecorderConfigStore.save(applicationContext, optimized)
                    val c = optimized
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

    companion object {
        const val ACTION_OVERLAY_START_RECORDING = "com.cdulibangent.screenrecorder.OVERLAY_START_RECORDING"
    }
}
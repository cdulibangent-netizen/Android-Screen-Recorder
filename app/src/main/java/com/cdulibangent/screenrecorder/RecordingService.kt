package com.cdulibangent.screenrecorder

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log

class RecordingService : Service() {
    private var projection: MediaProjection? = null
    private var recorder: MediaProjectionRecorder? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private var stopping = false
    private var paused = false

    override fun onCreate() {
        super.onCreate()
        if (Build.VERSION.SDK_INT >= 26) {
            val channel = NotificationChannel(CHANNEL, "Screen recording", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> { stopRecording(); return START_NOT_STICKY }
            ACTION_PAUSE -> { if (recorder != null && !paused) { paused = true; recorder?.setPaused(true); publishState() }; return START_NOT_STICKY }
            ACTION_RESUME -> { if (recorder != null && paused) { paused = false; recorder?.setPaused(false); publishState() }; return START_NOT_STICKY }
        }
        if (recorder != null) return START_NOT_STICKY
        stopping = false
        val notification = notification("Đang khởi tạo ghi màn hình")
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else startForeground(NOTIFICATION_ID, notification)

        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, 0) ?: 0
        val data = if (Build.VERSION.SDK_INT >= 33) intent?.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        else { @Suppress("DEPRECATION") intent?.getParcelableExtra(EXTRA_RESULT_DATA) }
        if (resultCode != android.app.Activity.RESULT_OK || data == null) {
            stopRecording(); return START_NOT_STICKY
        }
        try {
            val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val mediaProjection = manager.getMediaProjection(resultCode, data)
            projection = mediaProjection
            mediaProjection.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() { stopRecording() }
            }, mainHandler)
            val activeRecorder = MediaProjectionRecorder(this, mediaProjection, RecorderConfigStore.read(this))
            recorder = activeRecorder
            activeRecorder.start()
            getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification("Đang ghi màn hình"))
            publishState()
        } catch (error: Throwable) {
            Log.e("RecordingService", "Unable to start recording", error)
            stopRecording()
        }
        return START_NOT_STICKY
    }

    private fun stopRecording() {
        if (stopping) return
        stopping = true
        val active = recorder
        recorder = null
        runCatching { active?.stop() }.onFailure { Log.e("RecordingService", "Stop failed", it) }
        runCatching { projection?.stop() }
        projection = null
        paused = false
        publishState(forceIdle = true)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun publishState(forceIdle: Boolean = false) {
        isRecordingNow = !forceIdle && recorder != null
        isPausedNow = !forceIdle && paused
        sendBroadcast(Intent(ACTION_STATE_CHANGED).setPackage(packageName).apply {
            putExtra(EXTRA_RECORDING, !forceIdle && recorder != null)
            putExtra(EXTRA_PAUSED, !forceIdle && paused)
        })
    }

    private fun notification(message: String): Notification {
        val stop = Intent(this, RecordingService::class.java).setAction(ACTION_STOP)
        val pending = android.app.PendingIntent.getService(this, 1, stop,
            android.app.PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 23) android.app.PendingIntent.FLAG_IMMUTABLE else 0))
        val builder = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL)
        else @Suppress("DEPRECATION") Notification.Builder(this)
        return builder.setSmallIcon(android.R.drawable.presence_video_online)
            .setContentTitle("Android Screen Recorder").setContentText(message).setOngoing(true)
            .addAction(Notification.Action.Builder(null, "Dừng", pending).build()).build()
    }

    override fun onBind(intent: Intent?): IBinder? = null
    override fun onDestroy() { if (!stopping) stopRecording(); super.onDestroy() }

    companion object {
        @Volatile var isRecordingNow: Boolean = false
        @Volatile var isPausedNow: Boolean = false
        const val ACTION_STOP = "com.cdulibangent.screenrecorder.STOP"
        const val ACTION_PAUSE = "com.cdulibangent.screenrecorder.PAUSE"
        const val ACTION_RESUME = "com.cdulibangent.screenrecorder.RESUME"
        const val ACTION_STATE_CHANGED = "com.cdulibangent.screenrecorder.STATE_CHANGED"
        const val EXTRA_RECORDING = "is_recording"
        const val EXTRA_PAUSED = "is_paused"
        const val EXTRA_RESULT_CODE = "projection_result_code"
        const val EXTRA_RESULT_DATA = "projection_result_data"
        private const val CHANNEL = "screen_recording"
        private const val NOTIFICATION_ID = 401
    }
}
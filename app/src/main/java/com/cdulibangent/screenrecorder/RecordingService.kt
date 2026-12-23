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

    override fun onCreate() {
        super.onCreate()
        if (Build.VERSION.SDK_INT >= 26) {
            val channel = NotificationChannel(CHANNEL, "Screen recording", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopRecording()
            return START_NOT_STICKY
        }
        if (recorder != null) return START_NOT_STICKY
        val notification = notification("Đang khởi tạo ghi màn hình")
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else startForeground(NOTIFICATION_ID, notification)

        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, 0) ?: 0
        val data = if (Build.VERSION.SDK_INT >= 33) {
            intent?.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra(EXTRA_RESULT_DATA)
        }
        if (resultCode != android.app.Activity.RESULT_OK || data == null) {
            stopRecording()
            return START_NOT_STICKY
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
            getSystemService(NotificationManager::class.java)
                .notify(NOTIFICATION_ID, notification("Đang ghi màn hình"))
        } catch (error: Throwable) {
            Log.e("RecordingService", "Unable to start recording", error)
            stopRecording()
        }
        return START_NOT_STICKY
    }

    private fun stopRecording() {
        if (stopping) return
        stopping = true
        runCatching { recorder?.stop() }.onFailure { Log.e("RecordingService", "Stop failed", it) }
        recorder = null
        runCatching { projection?.stop() }
        projection = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun notification(message: String): Notification {
        val stop = Intent(this, RecordingService::class.java).setAction(ACTION_STOP)
        val pending = android.app.PendingIntent.getService(
            this, 1, stop, android.app.PendingIntent.FLAG_UPDATE_CURRENT or
                (if (Build.VERSION.SDK_INT >= 23) android.app.PendingIntent.FLAG_IMMUTABLE else 0)
        )
        val builder = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL)
        else @Suppress("DEPRECATION") Notification.Builder(this)
        return builder.setSmallIcon(android.R.drawable.presence_video_online)
            .setContentTitle("Android Screen Recorder").setContentText(message).setOngoing(true)
            .addAction(Notification.Action.Builder(null, "Dừng", pending).build()).build()
    }

    override fun onBind(intent: Intent?): IBinder? = null
    override fun onDestroy() {
        stopRecording()
        super.onDestroy()
    }

    companion object {
        const val ACTION_STOP = "com.cdulibangent.screenrecorder.STOP"
        const val EXTRA_RESULT_CODE = "projection_result_code"
        const val EXTRA_RESULT_DATA = "projection_result_data"
        private const val CHANNEL = "screen_recording"
        private const val NOTIFICATION_ID = 401
    }
}

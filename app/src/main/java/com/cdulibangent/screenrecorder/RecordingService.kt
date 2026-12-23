package com.cdulibangent.screenrecorder

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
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
        if (Build.VERSION.SDK_INT >= 26) getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(CHANNEL, "Screen recording", NotificationManager.IMPORTANCE_LOW))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopRecording()
                return START_NOT_STICKY
            }
            ACTION_PAUSE -> {
                if (recorder != null && !stopping && !paused) {
                    runCatching { recorder?.pause() }.onSuccess {
                        paused = true
                        updateNotification("Đã tạm dừng")
                        publishRecordingState(true, true, "Đã tạm dừng ghi hình.")
                    }.onFailure { Log.e(TAG, "Unable to pause recording", it) }
                }
                return START_NOT_STICKY
            }
            ACTION_RESUME -> {
                if (recorder != null && !stopping && paused) {
                    runCatching { recorder?.resume() }.onSuccess {
                        paused = false
                        updateNotification("Đang ghi màn hình")
                        publishRecordingState(true, false, "Đang ghi màn hình.")
                    }.onFailure { Log.e(TAG, "Unable to resume recording", it) }
                }
                return START_NOT_STICKY
            }
        }

        if (recorder != null) return START_NOT_STICKY
        stopping = false
        paused = false
        val config = RecorderConfigStore.read(this)
        if (config.microphoneEnabled && checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            Log.e(TAG, "Microphone is enabled but RECORD_AUDIO permission is missing")
            publishRecordingState(false, false, "Thiếu quyền microphone. Hãy cấp quyền rồi thử lại.")
            stopSelf()
            return START_NOT_STICKY
        }

        val notification = notification("Đang khởi tạo ghi màn hình")
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                var serviceTypes = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                if (config.microphoneEnabled && Build.VERSION.SDK_INT >= 30) {
                    serviceTypes = serviceTypes or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                }
                startForeground(NOTIFICATION_ID, notification, serviceTypes)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }

            val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, 0) ?: 0
            val data = if (Build.VERSION.SDK_INT >= 33) {
                intent?.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent?.getParcelableExtra(EXTRA_RESULT_DATA)
            }
            if (resultCode != android.app.Activity.RESULT_OK || data == null) {
                publishRecordingState(false, false, "Không nhận được quyền chia sẻ màn hình.")
                stopRecording()
                return START_NOT_STICKY
            }

            val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val mediaProjection = manager.getMediaProjection(resultCode, data)
            projection = mediaProjection
            mediaProjection.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    stopRecording("Quyền chia sẻ màn hình đã kết thúc.")
                }
            }, mainHandler)

            val activeRecorder = MediaProjectionRecorder(this, mediaProjection, config)
            recorder = activeRecorder
            activeRecorder.start()
            updateNotification("Đang ghi màn hình")
            publishRecordingState(true, false, "Đang ghi màn hình.")
        } catch (error: Throwable) {
            Log.e(TAG, "Unable to start recording", error)
            publishRecordingState(false, false, "Không thể bắt đầu ghi hình: ${error.localizedMessage ?: error.javaClass.simpleName}")
            stopRecording("Ghi hình đã dừng.")
        }
        return START_NOT_STICKY
    }

    private fun stopRecording(message: String = "Đã dừng ghi hình.") {
        if (stopping) return
        stopping = true
        runCatching { recorder?.stop() }.onFailure { Log.e(TAG, "Stop failed", it) }
        recorder = null
        runCatching { projection?.stop() }.onFailure { Log.w(TAG, "Projection stop failed", it) }
        projection = null
        paused = false
        publishRecordingState(false, false, message)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun publishRecordingState(active: Boolean, paused: Boolean, message: String) {
        getSharedPreferences(PREFS, MODE_PRIVATE).edit()
            .putBoolean(PREF_ACTIVE, active)
            .putBoolean(PREF_PAUSED, paused)
            .apply()
        sendBroadcast(
            Intent(ACTION_STATE_CHANGED)
                .setPackage(packageName)
                .putExtra(EXTRA_ACTIVE, active)
                .putExtra(EXTRA_PAUSED, paused)
                .putExtra(EXTRA_MESSAGE, message)
        )
    }

    private fun updateNotification(message: String) {
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification(message))
    }

    private fun notification(message: String): Notification {
        fun pending(action: String, request: Int) = android.app.PendingIntent.getService(
            this, request, Intent(this, RecordingService::class.java).setAction(action),
            android.app.PendingIntent.FLAG_UPDATE_CURRENT or
                (if (Build.VERSION.SDK_INT >= 23) android.app.PendingIntent.FLAG_IMMUTABLE else 0)
        )
        val builder = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL)
            else @Suppress("DEPRECATION") Notification.Builder(this)
        val pauseAction = if (paused) ACTION_RESUME else ACTION_PAUSE
        val pauseLabel = if (paused) "Tiếp tục" else "Tạm dừng"
        return builder.setSmallIcon(android.R.drawable.presence_video_online)
            .setContentTitle("Android Screen Recorder")
            .setContentText(message)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, pauseLabel, pending(pauseAction, 2)).build())
            .addAction(Notification.Action.Builder(null, "Dừng", pending(ACTION_STOP, 1)).build())
            .build()
    }

    override fun onBind(intent: Intent?): IBinder? = null
    override fun onDestroy() {
        stopRecording()
        super.onDestroy()
    }

    companion object {
        const val ACTION_STOP = "com.cdulibangent.screenrecorder.STOP"
        const val ACTION_PAUSE = "com.cdulibangent.screenrecorder.PAUSE"
        const val ACTION_RESUME = "com.cdulibangent.screenrecorder.RESUME"
        const val ACTION_STATE_CHANGED = "com.cdulibangent.screenrecorder.RECORDING_STATE_CHANGED"
        const val EXTRA_RESULT_CODE = "projection_result_code"
        const val EXTRA_RESULT_DATA = "projection_result_data"
        const val EXTRA_ACTIVE = "recording_active"
        const val EXTRA_PAUSED = "recording_paused"
        const val EXTRA_MESSAGE = "recording_message"
        const val PREF_ACTIVE = "active"
        const val PREF_PAUSED = "paused"
        private const val PREFS = "recording_state"
        private const val CHANNEL = "screen_recording"
        private const val NOTIFICATION_ID = 401
        private const val TAG = "RecordingService"
    }
}

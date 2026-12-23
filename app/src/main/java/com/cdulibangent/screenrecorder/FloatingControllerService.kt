package com.cdulibangent.screenrecorder

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

/** User-visible floating controls; recording and encoding remain in RecordingService. */
class FloatingControllerService : Service() {
    private var windowManager: WindowManager? = null
    private var bubble: TextView? = null
    private var panel: LinearLayout? = null
    private var bubbleParams: WindowManager.LayoutParams? = null
    private var expanded = false
    private var foregroundStarted = false

    override fun onCreate() {
        super.onCreate()
        try {
            if (!Settings.canDrawOverlays(this)) {
                throw SecurityException("Quyền hiển thị trên ứng dụng khác đã bị tắt.")
            }

            if (Build.VERSION.SDK_INT >= 26) {
                getSystemService(NotificationManager::class.java)
                    .createNotificationChannel(
                        NotificationChannel(CHANNEL, "Floating controls", NotificationManager.IMPORTANCE_LOW)
                    )
            }

            val builder = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL)
                else @Suppress("DEPRECATION") Notification.Builder(this)
            val notification = builder
                .setSmallIcon(android.R.drawable.presence_video_online)
                .setContentTitle("Screen Recorder")
                .setContentText("Điều khiển nổi đang bật")
                .setOngoing(true)
                .build()

            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            foregroundStarted = true

            windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
            showBubble()
            publishState(true, "Điều khiển nổi đã bật.")
        } catch (error: Exception) {
            Log.e(TAG, "Unable to initialize floating controller", error)
            removeOverlayViews()
            publishState(
                false,
                "Không thể bật nút nổi: ${error.localizedMessage ?: error.javaClass.simpleName}"
            )
            if (foregroundStarted) {
                stopForeground(STOP_FOREGROUND_REMOVE)
                foregroundStarted = false
            }
            stopSelf()
        }
    }

    private fun showBubble() {
        val manager = windowManager ?: error("WindowManager chưa sẵn sàng")
        val view = TextView(this).apply {
            text = "●"
            textSize = 23f
            gravity = Gravity.CENTER
            setTextColor(0xFFFFFFFF.toInt())
            setTypeface(typeface, Typeface.BOLD)
            background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.OVAL
                setColor(0xEE625BFF.toInt())
                setStroke(dp(2), 0xFFFFFFFF.toInt())
            }
            elevation = dp(8).toFloat()
        }

        val params = WindowManager.LayoutParams(
            dp(56), dp(56),
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(18)
            y = dp(180)
        }
        bubbleParams = params

        view.setOnTouchListener(object : View.OnTouchListener {
            private var downX = 0f
            private var downY = 0f
            private var startX = 0
            private var startY = 0
            private var moved = false

            override fun onTouch(v: View, event: MotionEvent): Boolean {
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        downX = event.rawX
                        downY = event.rawY
                        startX = params.x
                        startY = params.y
                        moved = false
                        return true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = (event.rawX - downX).toInt()
                        val dy = (event.rawY - downY).toInt()
                        if (kotlin.math.abs(dx) + kotlin.math.abs(dy) > dp(5)) moved = true
                        params.x = (startX + dx).coerceAtLeast(0)
                        params.y = (startY + dy).coerceAtLeast(0)
                        runCatching { manager.updateViewLayout(view, params) }
                            .onFailure { Log.w(TAG, "Unable to move floating bubble", it) }
                        return true
                    }
                    MotionEvent.ACTION_UP -> {
                        if (!moved) togglePanel()
                        return true
                    }
                    MotionEvent.ACTION_CANCEL -> return true
                }
                return true
            }
        })

        manager.addView(view, params)
        bubble = view
    }

    private fun togglePanel() {
        val manager = windowManager ?: return
        if (expanded) {
            panel?.let { runCatching { manager.removeView(it) } }
            panel = null
            expanded = false
            return
        }

        try {
            val box = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), dp(10), dp(12), dp(10))
                background = android.graphics.drawable.GradientDrawable().apply {
                    cornerRadius = dp(18).toFloat()
                    setColor(0xF01B2230.toInt())
                    setStroke(dp(1), 0xFF625BFF.toInt())
                }
            }

            fun action(label: String, callback: () -> Unit) {
                box.addView(
                    Button(this).apply {
                        text = label
                        setOnClickListener { callback() }
                    },
                    LinearLayout.LayoutParams(dp(168), dp(46))
                )
            }

            action("MỞ ỨNG DỤNG / BẮT ĐẦU") {
                startActivity(
                    Intent(this, MainActivity::class.java).addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                    )
                )
                togglePanel()
            }
            action("TẠM DỪNG") {
                startService(Intent(this, RecordingService::class.java).setAction(RecordingService.ACTION_PAUSE))
            }
            action("TIẾP TỤC") {
                startService(Intent(this, RecordingService::class.java).setAction(RecordingService.ACTION_RESUME))
            }
            action("DỪNG GHI HÌNH") {
                startService(Intent(this, RecordingService::class.java).setAction(RecordingService.ACTION_STOP))
                togglePanel()
            }
            action("THU GỌN") { togglePanel() }

            val current = bubbleParams
            val panelParams = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = current?.x ?: dp(18)
                y = (current?.y ?: dp(180)) + dp(62)
            }

            manager.addView(box, panelParams)
            panel = box
            expanded = true
        } catch (error: Exception) {
            Log.e(TAG, "Unable to display floating control panel", error)
            panel = null
            expanded = false
            if (!Settings.canDrawOverlays(this)) {
                publishState(false, "Quyền hiển thị trên ứng dụng khác đã bị tắt.")
                stopSelf()
            }
        }
    }

    private fun publishState(enabled: Boolean, message: String) {
        getSharedPreferences("overlay_state", MODE_PRIVATE)
            .edit().putBoolean("enabled", enabled).apply()
        sendBroadcast(
            Intent(ACTION_STATE_CHANGED)
                .setPackage(packageName)
                .putExtra(EXTRA_ENABLED, enabled)
                .putExtra(EXTRA_MESSAGE, message)
        )
    }

    private fun removeOverlayViews() {
        val manager = windowManager
        panel?.let { view -> if (manager != null) runCatching { manager.removeView(view) } }
        bubble?.let { view -> if (manager != null) runCatching { manager.removeView(view) } }
        panel = null
        bubble = null
        expanded = false
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            publishState(false, "Đã tắt điều khiển nổi.")
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    override fun onDestroy() {
        removeOverlayViews()
        if (foregroundStarted) stopForeground(STOP_FOREGROUND_REMOVE)
        publishState(false, "Điều khiển nổi đã tắt.")
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val CHANNEL = "floating_controls"
        const val NOTIFICATION_ID = 402
        const val ACTION_STOP = "com.cdulibangent.screenrecorder.FLOATING_STOP"
        const val ACTION_STATE_CHANGED = "com.cdulibangent.screenrecorder.FLOATING_STATE_CHANGED"
        const val EXTRA_ENABLED = "floating_enabled"
        const val EXTRA_MESSAGE = "floating_message"
        private const val TAG = "FloatingController"
    }
}

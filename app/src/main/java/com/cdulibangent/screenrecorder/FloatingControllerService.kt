package com.cdulibangent.screenrecorder

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.content.res.ColorStateList
import android.graphics.PixelFormat
import android.graphics.Point
import android.graphics.Typeface
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.util.concurrent.Executors

/** Compact, user-controlled overlay. Recording stays in RecordingService. */
class FloatingControllerService : Service() {
    private var windowManager: WindowManager? = null
    private var bubble: TextView? = null
    private var panel: LinearLayout? = null
    private var panelStatus: TextView? = null
    private var recordingActionButton: Button? = null
    private var stopActionButton: Button? = null
    private var bubbleParams: WindowManager.LayoutParams? = null
    private var expanded = false
    private var isDocked = false
    private var anchorX = 0
    private var anchorY = 0
    private var foregroundStarted = false
    private var recordingActive = false
    private var recordingPaused = false
    private var optimizing = false
    private var receiverRegistered = false

    private val mainHandler = Handler(Looper.getMainLooper())
    private val optimizer = Executors.newSingleThreadExecutor()
    private val idleCollapse = Runnable { collapseAndDock() }

    private val recordingReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            recordingActive = intent?.getBooleanExtra(RecordingService.EXTRA_ACTIVE, false) ?: false
            recordingPaused = intent?.getBooleanExtra(RecordingService.EXTRA_PAUSED, false) ?: false
            updateRecordingActions()
            intent?.getStringExtra(RecordingService.EXTRA_MESSAGE)
                ?.takeIf { it.isNotBlank() }?.let { panelStatus?.text = it }
            scheduleIdleCollapse()
        }
    }

    override fun onCreate() {
        super.onCreate()
        try {
            if (!Settings.canDrawOverlays(this)) {
                throw SecurityException("Quyền hiển thị trên ứng dụng khác đã bị tắt.")
            }

            val prefs = getSharedPreferences(RECORDING_PREFS, MODE_PRIVATE)
            recordingActive = prefs.getBoolean(RecordingService.PREF_ACTIVE, false)
            recordingPaused = prefs.getBoolean(RecordingService.PREF_PAUSED, false)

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
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            foregroundStarted = true

            windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
            registerRecordingReceiver()
            showBubble()
            publishOverlayState(true, "Điều khiển nổi đã bật.")
        } catch (error: Exception) {
            Log.e(TAG, "Unable to initialize floating controller", error)
            removeOverlayViews()
            publishOverlayState(false, "Không thể bật nút nổi: ${error.localizedMessage ?: error.javaClass.simpleName}")
            if (foregroundStarted) {
                stopForeground(STOP_FOREGROUND_REMOVE)
                foregroundStarted = false
            }
            stopSelf()
        }
    }

    private fun registerRecordingReceiver() {
        val filter = IntentFilter(RecordingService.ACTION_STATE_CHANGED)
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(recordingReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(recordingReceiver, filter)
        }
        receiverRegistered = true
    }

    private fun showBubble() {
        val manager = windowManager ?: error("WindowManager chưa sẵn sàng")
        val size = dp(BUBBLE_SIZE_DP)
        val view = TextView(this).apply {
            text = "●"
            textSize = 17f
            gravity = Gravity.CENTER
            setTextColor(0xFFFFFFFF.toInt())
            setTypeface(typeface, Typeface.BOLD)
            background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.OVAL
                setColor(0xEE625BFF.toInt())
                setStroke(dp(1), 0xCCFFFFFF.toInt())
            }
            elevation = dp(6).toFloat()
        }
        val params = WindowManager.LayoutParams(
            size, size,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(14)
            y = dp(190)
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
                        mainHandler.removeCallbacks(idleCollapse)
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
                        if (kotlin.math.abs(dx) + kotlin.math.abs(dy) > dp(5)) {
                            moved = true
                            if (isDocked) {
                                isDocked = false
                                restoreBubbleAppearance(view)
                            }
                        }
                        if (moved) {
                            val bounds = screenSize()
                            params.x = (startX + dx).coerceIn(0, (bounds.x - size).coerceAtLeast(0))
                            params.y = (startY + dy).coerceIn(dp(28), (bounds.y - size - dp(48)).coerceAtLeast(dp(28)))
                            runCatching { manager.updateViewLayout(view, params) }
                                .onFailure { Log.w(TAG, "Unable to move floating bubble", it) }
                        }
                        return true
                    }
                    MotionEvent.ACTION_UP -> {
                        if (!moved) {
                            if (isDocked) restoreBubblePosition()
                            restoreBubbleAppearance(view)
                            togglePanel()
                        } else {
                            anchorX = params.x
                            anchorY = params.y
                        }
                        scheduleIdleCollapse()
                        return true
                    }
                    MotionEvent.ACTION_CANCEL -> {
                        scheduleIdleCollapse()
                        return true
                    }
                }
                return true
            }
        })

        manager.addView(view, params)
        bubble = view
        scheduleIdleCollapse()
    }

    private fun togglePanel() {
        if (expanded) {
            closePanel()
            scheduleIdleCollapse()
            return
        }
        if (isDocked) restoreBubblePosition()
        openPanel()
        scheduleIdleCollapse()
    }

    private fun openPanel() {
        val manager = windowManager ?: return
        try {
            val box = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), dp(11), dp(12), dp(11))
                background = android.graphics.drawable.GradientDrawable().apply {
                    cornerRadius = dp(18).toFloat()
                    setColor(0xF01B2230.toInt())
                    setStroke(dp(1), 0xFF625BFF.toInt())
                }
                elevation = dp(12).toFloat()
            }

            val title = TextView(this).apply {
                text = "ĐIỀU KHIỂN NHANH"
                textSize = 11f
                letterSpacing = 0.08f
                setTextColor(0xFFA5B4FC.toInt())
                setTypeface(typeface, Typeface.BOLD)
                setPadding(dp(4), 0, dp(4), dp(7))
            }
            box.addView(title, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ))

            panelStatus = TextView(this).apply {
                textSize = 12f
                setTextColor(0xFFD5DCEC.toInt())
                setPadding(dp(4), 0, dp(4), dp(8))
                text = recordingStatusText()
            }
            box.addView(panelStatus, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ))

            val optimizeButton = createActionButton("TỐI ƯU CÀI ĐẶT") { runAutoOptimize() }
            box.addView(optimizeButton, actionLayoutParams())

            recordingActionButton = createActionButton(recordingActionLabel()) { handleRecordingAction() }
            box.addView(recordingActionButton, actionLayoutParams())

            stopActionButton = createActionButton("DỪNG QUAY", true) { stopRecording() }
            box.addView(stopActionButton, actionLayoutParams())

            val p = bubbleParams
            val size = screenSize()
            val panelWidth = dp(PANEL_WIDTH_DP)
            val bubbleX = p?.x ?: dp(14)
            val bubbleY = p?.y ?: dp(190)
            val placeLeft = bubbleX + dp(BUBBLE_SIZE_DP) + panelWidth + dp(14) > size.x
            val panelX = if (placeLeft) bubbleX - panelWidth - dp(8) else bubbleX + dp(BUBBLE_SIZE_DP) + dp(8)
            val panelY = bubbleY.coerceIn(dp(36), (size.y - dp(260)).coerceAtLeast(dp(36)))
            val panelParams = WindowManager.LayoutParams(
                panelWidth, WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = panelX.coerceIn(0, (size.x - panelWidth).coerceAtLeast(0))
                y = panelY
            }

            manager.addView(box, panelParams)
            panel = box
            expanded = true
            updateRecordingActions()
        } catch (error: Exception) {
            Log.e(TAG, "Unable to display floating control panel", error)
            closePanel()
            if (!Settings.canDrawOverlays(this)) {
                publishOverlayState(false, "Quyền hiển thị trên ứng dụng khác đã bị tắt.")
                stopSelf()
            }
        }
    }

    private fun createActionButton(label: String, destructive: Boolean = false, action: () -> Unit): Button {
        return Button(this).apply {
            text = label
            isAllCaps = false
            textSize = 12f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(0xFFFFFFFF.toInt())
            backgroundTintList = ColorStateList.valueOf(
                if (destructive) 0xFF8B3548.toInt() else 0xFF4F5EC9.toInt()
            )
            minHeight = dp(42)
            setPadding(dp(8), 0, dp(8), 0)
            setOnClickListener {
                mainHandler.removeCallbacks(idleCollapse)
                action()
                scheduleIdleCollapse()
            }
        }
    }

    private fun actionLayoutParams() = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT, dp(43)
    ).apply { bottomMargin = dp(5) }

    private fun handleRecordingAction() {
        when {
            !recordingActive -> requestRecordingStart()
            recordingPaused -> sendRecordingCommand(RecordingService.ACTION_RESUME)
            else -> sendRecordingCommand(RecordingService.ACTION_PAUSE)
        }
    }

    private fun requestRecordingStart() {
        closePanel()
        val intent = Intent(this, MainActivity::class.java).apply {
            action = MainActivity.ACTION_OVERLAY_START_RECORDING
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        try {
            startActivity(intent)
        } catch (error: Exception) {
            Log.e(TAG, "Unable to launch screen capture consent activity", error)
            Toast.makeText(this, "Không thể mở xác nhận quay màn hình.", Toast.LENGTH_LONG).show()
        }
    }

    private fun sendRecordingCommand(action: String) {
        try {
            startService(Intent(this, RecordingService::class.java).setAction(action))
        } catch (error: Exception) {
            Log.e(TAG, "Unable to send recording command", error)
            panelStatus?.text = "Không thể điều khiển phiên ghi hình."
        }
    }

    private fun stopRecording() {
        if (!recordingActive) return
        sendRecordingCommand(RecordingService.ACTION_STOP)
    }

    private fun runAutoOptimize() {
        if (optimizing) {
            panelStatus?.text = "Đang phân tích thiết bị…"
            return
        }
        optimizing = true
        panelStatus?.text = "Đang phân tích phần cứng…"
        Toast.makeText(this, "Đang tối ưu cài đặt ghi hình…", Toast.LENGTH_SHORT).show()
        optimizer.execute {
            val report = runCatching { DeviceCapabilityAnalyzer(applicationContext).analyze() }
            mainHandler.post {
                optimizing = false
                report.onSuccess { result ->
                    val previous = RecorderConfigStore.read(applicationContext)
                    val optimized = result.recommended.copy(microphoneEnabled = previous.microphoneEnabled)
                    RecorderConfigStore.save(applicationContext, optimized)
                    val message = "Đã tối ưu: ${optimized.resolutionLabel} · ${optimized.fps} FPS · ${optimized.codecLabel}"
                    panelStatus?.text = message
                    Toast.makeText(applicationContext, message, Toast.LENGTH_LONG).show()
                    Log.i(TAG, message)
                }.onFailure { error ->
                    val message = "Tối ưu thất bại: ${error.localizedMessage ?: "lỗi không xác định"}"
                    panelStatus?.text = message
                    Toast.makeText(applicationContext, message, Toast.LENGTH_LONG).show()
                    Log.e(TAG, message, error)
                }
                scheduleIdleCollapse()
            }
        }
    }

    private fun updateRecordingActions() {
        recordingActionButton?.text = recordingActionLabel()
        stopActionButton?.isEnabled = recordingActive
        stopActionButton?.alpha = if (recordingActive) 1f else 0.48f
        if (!optimizing) panelStatus?.text = recordingStatusText()
    }

    private fun recordingActionLabel(): String = when {
        !recordingActive -> "QUAY VIDEO"
        recordingPaused -> "TIẾP TỤC"
        else -> "TẠM DỪNG"
    }

    private fun recordingStatusText(): String = when {
        !recordingActive -> "Sẵn sàng ghi hình"
        recordingPaused -> "Đang tạm dừng ghi hình"
        else -> "Đang ghi màn hình"
    }

    private fun closePanel() {
        val manager = windowManager
        panel?.let { view ->
            if (manager != null) runCatching { manager.removeView(view) }
        }
        panel = null
        panelStatus = null
        recordingActionButton = null
        stopActionButton = null
        expanded = false
    }

    private fun scheduleIdleCollapse() {
        mainHandler.removeCallbacks(idleCollapse)
        mainHandler.postDelayed(idleCollapse, IDLE_TIMEOUT_MS)
    }

    private fun collapseAndDock() {
        closePanel()
        val view = bubble ?: return
        val params = bubbleParams ?: return
        val manager = windowManager ?: return
        if (!isDocked) {
            anchorX = params.x
            anchorY = params.y
        }
        val bounds = screenSize()
        val size = dp(BUBBLE_SIZE_DP)
        val margin = dp(8)
        val top = dp(34)
        val bottom = (bounds.y - size - dp(54)).coerceAtLeast(top)
        val left = margin
        val right = (bounds.x - size - margin).coerceAtLeast(left)
        val corners = listOf(
            Point(left, top), Point(right, top),
            Point(left, bottom), Point(right, bottom)
        )
        val nearest = corners.minByOrNull {
            val dx = it.x - params.x
            val dy = it.y - params.y
            dx * dx + dy * dy
        } ?: Point(left, top)

        params.x = nearest.x
        params.y = nearest.y
        runCatching { manager.updateViewLayout(view, params) }
            .onFailure { Log.w(TAG, "Unable to dock floating bubble", it) }
        isDocked = true
        view.animate().cancel()
        view.animate().alpha(DOCK_ALPHA).scaleX(DOCK_SCALE).scaleY(DOCK_SCALE)
            .setDuration(180).start()
    }

    private fun restoreBubblePosition() {
        val view = bubble ?: return
        val params = bubbleParams ?: return
        val manager = windowManager ?: return
        params.x = anchorX
        params.y = anchorY
        runCatching { manager.updateViewLayout(view, params) }
        isDocked = false
    }

    private fun restoreBubbleAppearance(view: View) {
        view.animate().cancel()
        view.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(130).start()
    }

    private fun screenSize(): Point {
        val wm = windowManager ?: (getSystemService(WINDOW_SERVICE) as WindowManager)
        return if (Build.VERSION.SDK_INT >= 30) {
            val bounds = wm.currentWindowMetrics.bounds
            Point(bounds.width(), bounds.height())
        } else {
            @Suppress("DEPRECATION")
            val display = wm.defaultDisplay
            Point().also { @Suppress("DEPRECATION") display.getRealSize(it) }
        }
    }

    private fun publishOverlayState(enabled: Boolean, message: String) {
        getSharedPreferences(OVERLAY_PREFS, MODE_PRIVATE).edit().putBoolean(PREF_ENABLED, enabled).apply()
        sendBroadcast(
            Intent(ACTION_STATE_CHANGED)
                .setPackage(packageName)
                .putExtra(EXTRA_ENABLED, enabled)
                .putExtra(EXTRA_MESSAGE, message)
        )
    }

    private fun removeOverlayViews() {
        mainHandler.removeCallbacks(idleCollapse)
        closePanel()
        val manager = windowManager
        bubble?.let { view -> if (manager != null) runCatching { manager.removeView(view) } }
        bubble = null
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            publishOverlayState(false, "Đã tắt điều khiển nổi.")
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    override fun onDestroy() {
        removeOverlayViews()
        if (receiverRegistered) {
            runCatching { unregisterReceiver(recordingReceiver) }
            receiverRegistered = false
        }
        optimizer.shutdownNow()
        if (foregroundStarted) stopForeground(STOP_FOREGROUND_REMOVE)
        publishOverlayState(false, "Điều khiển nổi đã tắt.")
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
        private const val BUBBLE_SIZE_DP = 44
        private const val PANEL_WIDTH_DP = 204
        private const val IDLE_TIMEOUT_MS = 5_000L
        private const val DOCK_ALPHA = 0.42f
        private const val DOCK_SCALE = 0.76f
        private const val OVERLAY_PREFS = "overlay_state"
        private const val PREF_ENABLED = "enabled"
        private const val RECORDING_PREFS = "recording_state"
    }
}

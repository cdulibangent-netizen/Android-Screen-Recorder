package com.cdulibangent.screenrecorder

import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import kotlin.math.abs

/**
 * Compact pill overlay. The overlay only dispatches user actions; encoding remains
 * inside RecordingService/MediaProjectionRecorder and never runs on the UI thread.
 */
class FloatingControlService : Service() {
    private lateinit var windowManager: WindowManager
    private lateinit var pill: LinearLayout
    private lateinit var recordButton: TextView
    private lateinit var utilityButton: TextView
    private lateinit var windowParams: WindowManager.LayoutParams

    private val handler = Handler(Looper.getMainLooper())
    private var recording = RecordingService.isRecordingNow
    private var paused = RecordingService.isPausedNow
    private var collapsed = false
    private var utilityPanel: LinearLayout? = null

    private var downRawX = 0f
    private var downRawY = 0f
    private var originX = 0
    private var originY = 0
    private var dragging = false

    private val collapseAfterIdle = Runnable {
        if (utilityPanel == null && !dragging) collapseToEdge()
    }

    private val stateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            recording = intent?.getBooleanExtra(RecordingService.EXTRA_RECORDING, false) ?: false
            paused = intent?.getBooleanExtra(RecordingService.EXTRA_PAUSED, false) ?: false
            renderState()
            scheduleIdleCollapse()
        }
    }

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        createPill()

        val filter = IntentFilter(RecordingService.ACTION_STATE_CHANGED)
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(stateReceiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(stateReceiver, filter)
        }
        renderState()
        scheduleIdleCollapse()
    }

    private fun createPill() {
        val height = dp(48)
        windowParams = WindowManager.LayoutParams(
            dp(194),
            height,
            overlayWindowType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (screenWidth() - dp(202)).coerceAtLeast(dp(8))
            y = (screenHeight() * 2 / 3).coerceIn(dp(12), screenHeight() - height - dp(12))
        }

        pill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(5), dp(4), dp(5), dp(4))
            background = rounded(0xF01A2233.toInt(), dp(16))
            elevation = dp(5).toFloat()
        }

        val grip = TextView(this).apply {
            text = "⠿"
            textSize = 20f
            gravity = Gravity.CENTER
            setTextColor(0xFFB9C5D8.toInt())
            contentDescription = "Kéo để di chuyển nút nổi"
        }
        pill.addView(grip, LinearLayout.LayoutParams(dp(27), dp(38)))

        recordButton = TextView(this).apply {
            textSize = 13f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setSingleLine(true)
            background = rounded(0xFFE34B55.toInt(), dp(11))
            setPadding(dp(8), 0, dp(8), 0)
            contentDescription = "Điều khiển quay màn hình"
            setOnClickListener { performRecordAction() }
        }
        pill.addView(recordButton, LinearLayout.LayoutParams(0, dp(38), 1f).apply {
            marginStart = dp(3)
            marginEnd = dp(3)
        })

        utilityButton = TextView(this).apply {
            text = "⋯"
            textSize = 23f
            gravity = Gravity.CENTER
            setTextColor(0xFFE4EAF5.toInt())
            background = rounded(0xFF303B50.toInt(), dp(10))
            contentDescription = "Mở tiện ích"
            setOnClickListener {
                if (utilityPanel == null) showUtilityPanel() else closeUtilityPanel()
                scheduleIdleCollapse()
            }
        }
        pill.addView(utilityButton, LinearLayout.LayoutParams(dp(38), dp(38)))

        grip.setOnTouchListener(::onGripTouch)
        windowManager.addView(pill, windowParams)
    }

    private fun onGripTouch(view: View, event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                handler.removeCallbacks(collapseAfterIdle)
                downRawX = event.rawX
                downRawY = event.rawY
                originX = windowParams.x
                originY = windowParams.y
                dragging = false
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = (event.rawX - downRawX).toInt()
                val dy = (event.rawY - downRawY).toInt()
                if (abs(dx) > dp(4) || abs(dy) > dp(4)) dragging = true
                if (dragging && !collapsed) {
                    windowParams.x = originX + dx
                    windowParams.y = originY + dy
                    windowManager.updateViewLayout(pill, windowParams)
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (collapsed) expandFromEdge()
                else if (dragging) dockToNearestEdge()
                scheduleIdleCollapse()
                return true
            }
        }
        return true
    }

    private fun performRecordAction() {
        handler.removeCallbacks(collapseAfterIdle)
        if (!recording) {
            startActivity(Intent(this, CapturePermissionActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } else {
            sendRecording(if (paused) RecordingService.ACTION_RESUME else RecordingService.ACTION_PAUSE)
        }
        scheduleIdleCollapse()
    }

    private fun showUtilityPanel() {
        if (utilityPanel != null) return
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(8), dp(8), dp(8))
            background = rounded(0xF21A2233.toInt(), dp(14))
            elevation = dp(6).toFloat()
        }
        addPanelAction(panel, "Tối ưu cấu hình") { runAutoOptimize() }
        addPanelAction(panel, if (paused) "Tiếp tục quay" else "Tạm dừng quay") {
            if (recording) sendRecording(if (paused) RecordingService.ACTION_RESUME else RecordingService.ACTION_PAUSE)
            else Toast.makeText(this, "Hãy bắt đầu quay trước", Toast.LENGTH_SHORT).show()
        }
        addPanelAction(panel, "Dừng quay") {
            if (recording) sendRecording(RecordingService.ACTION_STOP)
            else Toast.makeText(this, "Chưa có phiên quay", Toast.LENGTH_SHORT).show()
        }
        addPanelAction(panel, "Đóng bảng tiện ích") { closeUtilityPanel() }

        val panelWidth = dp(178)
        val panelHeight = dp(4 * 42 + 16)
        val panelParams = WindowManager.LayoutParams(
            panelWidth, panelHeight, overlayWindowType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (windowParams.x + windowParams.width - panelWidth).coerceIn(0, maxOf(0, screenWidth() - panelWidth))
            y = (windowParams.y - panelHeight - dp(8)).coerceAtLeast(dp(8))
        }
        utilityPanel = panel
        windowManager.addView(panel, panelParams)
        handler.removeCallbacks(collapseAfterIdle)
    }

    private fun addPanelAction(panel: LinearLayout, label: String, action: () -> Unit) {
        val item = TextView(this).apply {
            text = label
            textSize = 13f
            gravity = Gravity.CENTER_VERTICAL
            setTextColor(0xFFF1F5F9.toInt())
            setPadding(dp(12), 0, dp(8), 0)
            background = rounded(0xFF2B374B.toInt(), dp(9))
            setOnClickListener {
                action()
                if (label != "Đóng bảng tiện ích") closeUtilityPanel()
                renderState()
                scheduleIdleCollapse()
            }
        }
        panel.addView(item, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(38)
        ).apply { bottomMargin = dp(4) })
    }

    private fun closeUtilityPanel() {
        utilityPanel?.let { runCatching { windowManager.removeView(it) } }
        utilityPanel = null
    }

    private fun runAutoOptimize() {
        Toast.makeText(this, "Đang phân tích thiết bị…", Toast.LENGTH_SHORT).show()
        Thread({
            val result = runCatching { DeviceCapabilityAnalyzer(applicationContext).analyze() }
            result.onSuccess {
                RecorderConfigStore.save(applicationContext, it.recommended)
                handler.post {
                    Toast.makeText(this, "Đã lưu cấu hình đề xuất", Toast.LENGTH_SHORT).show()
                }
            }.onFailure {
                handler.post {
                    Toast.makeText(this, "Không thể tối ưu cấu hình", Toast.LENGTH_SHORT).show()
                }
            }
        }, "Overlay-Optimize").start()
    }

    private fun sendRecording(action: String) {
        startService(Intent(this, RecordingService::class.java).setAction(action))
    }

    private fun renderState() {
        recordButton.text = when {
            !recording -> "●  QUAY VIDEO"
            paused -> "▶  TIẾP TỤC"
            else -> "Ⅱ  TẠM DỪNG"
        }
        recordButton.background = rounded(
            when {
                !recording -> 0xFFE34B55.toInt()
                paused -> 0xFF27856A.toInt()
                else -> 0xFFB7791F.toInt()
            }, dp(11)
        )
    }

    private fun collapseToEdge() {
        if (collapsed || utilityPanel != null) return
        collapsed = true
        val width = dp(34)
        val height = dp(48)
        val leftSide = windowParams.x + windowParams.width / 2 < screenWidth() / 2
        windowParams.width = width
        windowParams.height = height
        windowParams.x = if (leftSide) -dp(5) else screenWidth() - width + dp(5)
        windowParams.y = windowParams.y.coerceIn(dp(12), screenHeight() - height - dp(12))
        pill.alpha = 0.58f
        recordButton.visibility = View.GONE
        utilityButton.visibility = View.GONE
        windowManager.updateViewLayout(pill, windowParams)
    }

    private fun expandFromEdge() {
        if (!collapsed) return
        collapsed = false
        windowParams.width = dp(194)
        windowParams.height = dp(48)
        windowParams.x = if (windowParams.x < screenWidth() / 2) dp(4)
            else screenWidth() - windowParams.width - dp(4)
        pill.alpha = 1f
        recordButton.visibility = View.VISIBLE
        utilityButton.visibility = View.VISIBLE
        windowManager.updateViewLayout(pill, windowParams)
        scheduleIdleCollapse()
    }

    private fun dockToNearestEdge() {
        val leftSide = windowParams.x + windowParams.width / 2 < screenWidth() / 2
        windowParams.x = if (leftSide) dp(6) else screenWidth() - windowParams.width - dp(6)
        windowParams.y = windowParams.y.coerceIn(dp(12), screenHeight() - windowParams.height - dp(12))
        windowManager.updateViewLayout(pill, windowParams)
    }

    private fun scheduleIdleCollapse() {
        handler.removeCallbacks(collapseAfterIdle)
        if (utilityPanel == null) handler.postDelayed(collapseAfterIdle, 5_000)
    }

    private fun rounded(color: Int, radius: Int) = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        setColor(color)
        cornerRadius = radius.toFloat()
        setStroke(dp(1), 0x26FFFFFF.toInt())
    }

    private fun overlayWindowType() =
        if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE

    private fun screenWidth() = resources.displayMetrics.widthPixels
    private fun screenHeight() = resources.displayMetrics.heightPixels
    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        closeUtilityPanel()
        runCatching { unregisterReceiver(stateReceiver) }
        runCatching { windowManager.removeView(pill) }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}

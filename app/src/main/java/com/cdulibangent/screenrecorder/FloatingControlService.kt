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
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import kotlin.math.abs

/** Small, draggable overlay bubble. It only owns a 64dp touch target. */
class FloatingControlService : Service() {
    private lateinit var wm: WindowManager
    private lateinit var bubble: FrameLayout
    private lateinit var params: WindowManager.LayoutParams
    private val handler = Handler(Looper.getMainLooper())
    private var recording = RecordingService.isRecordingNow
    private var paused = RecordingService.isPausedNow
    private var compact = false
    private var menu: FrameLayout? = null
    private var downX = 0f
    private var downY = 0f
    private var startX = 0
    private var startY = 0
    private var dragging = false
    private var downAt = 0L
    private var lastTapAt = 0L
    private val idleFade = Runnable { if (menu == null && !dragging) bubble.animate().alpha(.4f).setDuration(300).start() }
    private val stateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            recording = intent?.getBooleanExtra(RecordingService.EXTRA_RECORDING, false) ?: false
            paused = intent?.getBooleanExtra(RecordingService.EXTRA_PAUSED, false) ?: false
            render()
        }
    }

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        val size = dp(64)
        params = WindowManager.LayoutParams(
            size, size, if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP or Gravity.START; x = screenWidth() - size - dp(8); y = screenHeight() * 7 / 10 }
        bubble = FrameLayout(this).apply { contentDescription = "Nút quay màn hình"; elevation = dp(6).toFloat() }
        bubble.addView(TextView(this).apply {
            textSize = 22f; gravity = Gravity.CENTER; setTextColor(Color.WHITE); tag = "glyph"
        }, FrameLayout.LayoutParams(dp(56), dp(56), Gravity.CENTER))
        wm.addView(bubble, params)
        bubble.setOnTouchListener(::onBubbleTouch)
        val filter = IntentFilter(RecordingService.ACTION_STATE_CHANGED)
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(stateReceiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(stateReceiver, filter)
        }
        render()
        scheduleFade()
    }

    private fun onBubbleTouch(view: View, event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                handler.removeCallbacks(idleFade); bubble.animate().alpha(1f).setDuration(120).start()
                downX = event.rawX; downY = event.rawY; startX = params.x; startY = params.y
                downAt = android.os.SystemClock.elapsedRealtime(); dragging = false
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = (event.rawX - downX).toInt(); val dy = (event.rawY - downY).toInt()
                if (abs(dx) > dp(5) || abs(dy) > dp(5)) dragging = true
                if (dragging && !compact) { params.x = startX + dx; params.y = startY + dy; wm.updateViewLayout(bubble, params) }
                return true
            }
            MotionEvent.ACTION_UP -> {
                val duration = android.os.SystemClock.elapsedRealtime() - downAt
                if (dragging) snapToEdge() else if (compact) toggleCompact() else if (duration >= 500) showMenu() else if (duration >= 80) {
                    val now = android.os.SystemClock.elapsedRealtime()
                    if (now - lastTapAt < 320) toggleCompact() else performPrimaryAction()
                    lastTapAt = now
                }
                scheduleFade()
                return true
            }
            MotionEvent.ACTION_CANCEL -> { scheduleFade(); return true }
        }
        return true
    }

    private fun performPrimaryAction() {
        if (!recording) {
            val intent = Intent(this, CapturePermissionActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(intent)
        } else {
            sendRecording(if (paused) RecordingService.ACTION_RESUME else RecordingService.ACTION_STOP)
            if (!paused) Toast.makeText(this, "Đang lưu video…", Toast.LENGTH_SHORT).show()
        }
        bubble.performHapticFeedback(android.view.HapticFeedbackConstants.CONTEXT_CLICK)
    }

    private fun sendRecording(action: String) {
        startService(Intent(this, RecordingService::class.java).setAction(action))
    }

    private fun showMenu() {
        if (menu != null) return
        val panel = FrameLayout(this)
        val p = WindowManager.LayoutParams(dp(210), dp(210),
            if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT).apply { gravity = Gravity.TOP or Gravity.START; x = (params.x - dp(130)).coerceAtLeast(0); y = (params.y - dp(120)).coerceAtLeast(0) }
        val actions = listOf(
            Triple("Tối ưu", 0) { runAutoOptimize() },
            Triple(if (paused) "Tiếp tục" else "Tạm dừng", 1) { sendRecording(if (paused) RecordingService.ACTION_RESUME else RecordingService.ACTION_PAUSE) },
            Triple("Chụp", 2) { Toast.makeText(this, "Chụp màn hình đang được hoàn thiện", Toast.LENGTH_SHORT).show() },
            Triple("Cài đặt", 3) { startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) },
            Triple("Ẩn", 4) { toggleCompact() }
        )
        actions.forEach { (label, index, action) ->
            val item = TextView(this).apply {
                text = label; textSize = 12f; gravity = Gravity.CENTER; setTextColor(Color.WHITE)
                background = circle(if (index == 0) 0xFF3949AB.toInt() else 0xFF30343D.toInt())
                setOnClickListener { action(); closeMenu(); scheduleFade() }
            }
            val positions = arrayOf(
                Gravity.TOP or Gravity.CENTER_HORIZONTAL, Gravity.TOP or Gravity.END,
                Gravity.BOTTOM or Gravity.END, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL,
                Gravity.BOTTOM or Gravity.START
            )
            panel.addView(item, FrameLayout.LayoutParams(dp(76), dp(48), positions[index]).apply {
                setMargins(dp(8), dp(8), dp(8), dp(8))
            })
        }
        menu = panel
        wm.addView(panel, p)
        panel.alpha = 0f; panel.animate().alpha(1f).setDuration(220).start()
    }

    private fun runAutoOptimize() {
        Toast.makeText(this, "Đang phân tích thiết bị…", Toast.LENGTH_SHORT).show()
        Thread({
            val result = runCatching { DeviceCapabilityAnalyzer(applicationContext).analyze() }
            result.onSuccess {
                RecorderConfigStore.save(applicationContext, it.recommended)
                handler.post { Toast.makeText(this, "Đã tối ưu cấu hình quay", Toast.LENGTH_SHORT).show() }
            }.onFailure {
                handler.post { Toast.makeText(this, "Không thể tối ưu: ${it.message}", Toast.LENGTH_SHORT).show() }
            }
        }, "Overlay-AutoOptimize").start()
    }

    private fun closeMenu() { menu?.let { runCatching { wm.removeView(it) } }; menu = null }
    private fun toggleCompact() {
        compact = !compact
        val targetW = if (compact) dp(12) else dp(64)
        params.width = targetW; params.height = if (compact) dp(52) else dp(64)
        params.x = if (params.x + dp(32) < screenWidth() / 2) -dp(4) else screenWidth() - targetW + dp(4)
        wm.updateViewLayout(bubble, params)
        bubble.alpha = if (compact) .55f else 1f
        render()
    }

    private fun snapToEdge() {
        val width = if (compact) dp(12) else dp(64)
        val left = params.x + width / 2 < screenWidth() / 2
        params.x = if (left) dp(8) else screenWidth() - width - dp(8)
        params.y = params.y.coerceIn(dp(8), screenHeight() - dp(72))
        wm.updateViewLayout(bubble, params)
        bubble.animate().translationX(0f).setDuration(180).start()
    }

    private fun render() {
        val glyph = bubble.getChildAt(0) as TextView
        glyph.text = when { paused -> "Ⅱ"; recording -> "■"; else -> "●" }
        glyph.textSize = if (recording) 18f else 22f
        glyph.setTextColor(Color.WHITE)
        bubble.background = null
        glyph.background = circle(when { paused -> 0xFFFB8C00.toInt(); recording -> 0xFFE53935.toInt(); else -> 0xD91F1F1F.toInt() })
        bubble.contentDescription = when { paused -> "Đang tạm dừng quay màn hình – nhấn để tiếp tục"; recording -> "Nút quay màn hình – Nhấn để dừng"; else -> "Nút quay màn hình – Nhấn để bắt đầu" }
    }

    private fun circle(color: Int) = GradientDrawable().apply {
        shape = GradientDrawable.OVAL; setColor(color); setStroke(dp(1), 0x33FFFFFF); cornerRadius = dp(30).toFloat()
    }
    private fun scheduleFade() { handler.removeCallbacks(idleFade); handler.postDelayed(idleFade, 3000) }
    private fun screenWidth() = resources.displayMetrics.widthPixels
    private fun screenHeight() = resources.displayMetrics.heightPixels
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null); closeMenu()
        runCatching { unregisterReceiver(stateReceiver) }
        runCatching { wm.removeView(bubble) }
        super.onDestroy()
    }
    override fun onBind(intent: Intent?): IBinder? = null
}
package com.personal.interpreter.overlay

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.IBinder
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.app.NotificationCompat
import com.personal.interpreter.core.SessionBridge
import com.personal.interpreter.data.AudioInputMode
import com.personal.interpreter.data.LiveCaptionState
import com.personal.interpreter.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

class FloatingCaptionService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var windowManager: WindowManager? = null
    private var overlayView: View? = null
    private var layoutParams: WindowManager.LayoutParams? = null

    private var statusBadgeView: TextView? = null
    private var pauseButtonView: TextView? = null
    private var englishTextView: TextView? = null
    private var thaiTextView: TextView? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }

        startAsForeground()
        if (overlayView == null) {
            createOverlayView()
            observeCaptions()
        }
        SessionBridge.updateState { it.copy(isPopupVisible = true) }
        return START_STICKY
    }

    private fun startAsForeground() {
        createNotificationChannel()
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Live Interpreter: โหมด Popup ซับไตเติล")
            .setContentText("กำลังแสดงซับไตเติลลอยทับวิดีโอ")
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setOngoing(true)
            .setContentIntent(pendingIntent)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun createOverlayView() {
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        windowManager = wm

        val displayWidth = resources.displayMetrics.widthPixels
        val popupWidth = (displayWidth * 0.72f).toInt().coerceIn(dp(300), dp(680))

        val params = WindowManager.LayoutParams(
            popupWidth,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            x = 0
            y = (resources.displayMetrics.heightPixels * 0.70f).toInt()
        }
        layoutParams = params

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(10), dp(16), dp(14))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(18).toFloat()
                setColor(Color.parseColor("#E3111827"))
                setStroke(dp(1), Color.parseColor("#44FFFFFF"))
            }
            elevation = dp(8).toFloat()
        }

        // Top control & drag bar
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        val statusBadge = TextView(this).apply {
            text = "● ซับไตเติลสด"
            setTextColor(Color.parseColor("#93C5FD"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        statusBadgeView = statusBadge

        val pauseBtn = makeHeaderButton("⏸") {
            SessionBridge.onTogglePauseFromOverlay?.invoke()
        }
        pauseButtonView = pauseBtn

        val expandBtn = makeHeaderButton("⤢") {
            val openApp = Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            }
            startActivity(openApp)
        }

        val closeBtn = makeHeaderButton("✕") {
            stopSelf()
        }

        header.addView(statusBadge)
        header.addView(pauseBtn)
        header.addView(expandBtn)
        header.addView(closeBtn)

        // English live line (word-by-word)
        val englishTv = TextView(this).apply {
            text = "รอรับเสียงภาษาอังกฤษ..."
            setTextColor(Color.parseColor("#D1D5DB"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.START
            setPadding(0, dp(6), 0, dp(4))
        }
        englishTextView = englishTv

        // Thai translation line
        val thaiTv = TextView(this).apply {
            text = "คำแปลภาษาไทยจะแสดงที่นี่"
            setTextColor(Color.parseColor("#FFFFFF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 4
            ellipsize = TextUtils.TruncateAt.END
        }
        thaiTextView = thaiTv

        root.addView(header)
        root.addView(englishTv)
        root.addView(thaiTv)

        attachDragListener(root, wm, params)

        overlayView = root
        wm.addView(root, params)
    }

    private fun makeHeaderButton(label: String, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = label
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(4), dp(10), dp(4))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(10).toFloat()
                setColor(Color.parseColor("#2AFFFFFF"))
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginStart = dp(6)
            }
            setOnClickListener { onClick() }
        }
    }

    private fun attachDragListener(
        view: View,
        wm: WindowManager,
        params: WindowManager.LayoutParams
    ) {
        var initialX = 0
        var initialY = 0
        var initialTouchX = 0f
        var initialTouchY = 0f

        view.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    params.x = initialX + (event.rawX - initialTouchX).toInt()
                    params.y = initialY + (event.rawY - initialTouchY).toInt()
                    runCatching { wm.updateViewLayout(view, params) }
                    true
                }

                else -> false
            }
        }
    }

    private fun observeCaptions() {
        serviceScope.launch {
            SessionBridge.captionState.collectLatest { state ->
                renderState(state)
            }
        }
    }

    private fun renderState(state: LiveCaptionState) {
        val modeLabel = if (state.mode == AudioInputMode.SYSTEM_AUDIO) "เสียงระบบ" else "ไมค์"
        val statusIcon = when {
            !state.isListening -> "○ หยุดอยู่"
            state.isPaused -> "⏸ หยุดชั่วคราว"
            else -> "● กำลังฟัง ($modeLabel)"
        }
        statusBadgeView?.text = statusIcon
        pauseButtonView?.text = if (state.isPaused || !state.isListening) "▶" else "⏸"

        val enText = when {
            state.partialEnglish.isNotBlank() -> state.partialEnglish
            state.latestEnglish.isNotBlank() -> state.latestEnglish
            else -> "รอรับเสียงภาษาอังกฤษ..."
        }
        val thText = when {
            state.partialEnglish.isNotBlank() && state.partialThai.isNotBlank() -> state.partialThai
            state.latestThai.isNotBlank() -> state.latestThai
            else -> "คำแปลภาษาไทยจะแสดงที่นี่"
        }

        englishTextView?.text = enText
        thaiTextView?.text = thText
    }

    override fun onDestroy() {
        SessionBridge.updateState { it.copy(isPopupVisible = false) }
        SessionBridge.onPopupClosed?.invoke()
        overlayView?.let { view ->
            runCatching { windowManager?.removeView(view) }
        }
        overlayView = null
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun dp(value: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            resources.displayMetrics
        ).toInt()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NotificationManager::class.java)
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Floating Subtitle Overlay",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "แสดงซับไตเติลแปลภาษาแบบ Popup ลอยทับวิดีโอ"
            }
            manager.createNotificationChannel(channel)
        }
    }

    companion object {
        private const val CHANNEL_ID = "floating_caption_channel"
        private const val NOTIFICATION_ID = 2002
        const val ACTION_START = "com.personal.interpreter.ACTION_START_POPUP"
        const val ACTION_STOP = "com.personal.interpreter.ACTION_STOP_POPUP"
    }
}


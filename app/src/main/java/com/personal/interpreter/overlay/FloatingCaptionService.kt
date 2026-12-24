package com.personal.interpreter.overlay

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.IBinder
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.app.NotificationCompat
import com.personal.interpreter.core.SessionBridge
import com.personal.interpreter.data.AudioInputMode
import com.personal.interpreter.data.LiveCaptionState
import com.personal.interpreter.data.SettingsStore
import com.personal.interpreter.data.TranslationItem
import com.personal.interpreter.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

class FloatingCaptionService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var settingsStore: SettingsStore

    private var windowManager: WindowManager? = null
    private var overlayView: View? = null
    private var layoutParams: WindowManager.LayoutParams? = null

    private var statusBadgeView: TextView? = null
    private var pauseButtonView: TextView? = null
    private var scrollView: ScrollView? = null
    private var historyContainer: LinearLayout? = null
    private var liveCardContainer: LinearLayout? = null
    private var liveEnglishTextView: TextView? = null
    private var liveThaiTextView: TextView? = null

    private var lastRenderedHistorySignature: Int = 0
    private var lastRenderedFontScale: Float = -1f

    override fun onCreate() {
        super.onCreate()
        settingsStore = SettingsStore(applicationContext)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }

        startAsForeground()
        if (overlayView == null) {
            createOverlayView()
            observeSession()
        }
        SessionBridge.updateState { it.copy(isPopupVisible = true) }
        return START_STICKY
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val wm = windowManager ?: return
        val view = overlayView ?: return
        val params = layoutParams ?: return

        val displayW = resources.displayMetrics.widthPixels
        val displayH = resources.displayMetrics.heightPixels
        val maxW = (displayW - dp(16)).coerceAtLeast(dp(260))
        val maxH = (displayH * 0.85f).toInt().coerceAtLeast(dp(140))

        params.width = params.width.coerceIn(dp(260), maxW)
        params.height = params.height.coerceIn(dp(125), maxH)
        params.x = params.x.coerceIn(0, (displayW - params.width).coerceAtLeast(0))
        params.y = params.y.coerceIn(0, (displayH - params.height).coerceAtLeast(0))
        runCatching { wm.updateViewLayout(view, params) }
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
            .setContentText("ลากหัวกล่องเพื่อย้าย • ลากมุมขวาล่างเพื่อปรับขนาด")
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

        val displayW = resources.displayMetrics.widthPixels
        val displayH = resources.displayMetrics.heightPixels

        val savedWidthDp = settingsStore.getPopupWidthDp()
        val initialW = if (savedWidthDp > 0) {
            dp(savedWidthDp)
        } else {
            (displayW * 0.72f).toInt()
        }.coerceIn(dp(260), (displayW - dp(16)).coerceAtLeast(dp(260)))

        val initialH = dp(settingsStore.getPopupHeightDp())
            .coerceIn(dp(125), (displayH * 0.85f).toInt().coerceAtLeast(dp(160)))

        val startX = ((displayW - initialW) / 2).coerceAtLeast(dp(8))
        val startY = (displayH - initialH - dp(48)).coerceAtLeast(dp(24))

        val params = WindowManager.LayoutParams(
            initialW,
            initialH,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            // Top-Start gravity keeps top-left corner fixed when dragging bottom-right resize grip
            gravity = Gravity.TOP or Gravity.START
            x = startX
            y = startY
        }
        layoutParams = params

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(8), dp(14), dp(4))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(18).toFloat()
                setColor(Color.parseColor("#EA111827"))
                setStroke(dp(1), Color.parseColor("#4DFFFFFF"))
            }
            elevation = dp(8).toFloat()
        }

        // 1. Top Drag & Control Header
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(2), 0, dp(6))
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

        val fontDownBtn = makeHeaderButton("A-") {
            SessionBridge.onAdjustPopupFontScale?.invoke(-0.10f)
        }
        val fontUpBtn = makeHeaderButton("A+") {
            SessionBridge.onAdjustPopupFontScale?.invoke(0.10f)
        }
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
        header.addView(fontDownBtn)
        header.addView(fontUpBtn)
        header.addView(pauseBtn)
        header.addView(expandBtn)
        header.addView(closeBtn)

        // Attach move drag to header & statusBadge so ScrollView remains free to scroll vertically
        attachMoveDragListener(header, root, wm, params)
        attachMoveDragListener(statusBadge, root, wm, params)

        // 2. Center Scrollable Multi-Message Transcript + Live Partial Box
        val sv = ScrollView(this).apply {
            isVerticalScrollBarEnabled = true
            isFillViewport = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }
        scrollView = sv

        val scrollContent = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        val historyCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        historyContainer = historyCol

        val liveBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(12).toFloat()
                setColor(Color.parseColor("#243B82F6"))
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(4)
            }
        }
        liveCardContainer = liveBox

        val liveEn = TextView(this).apply {
            text = "รอรับเสียงภาษาอังกฤษ..."
            setTextColor(Color.parseColor("#D1D5DB"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        }
        liveEnglishTextView = liveEn

        val liveTh = TextView(this).apply {
            text = "คำแปลภาษาไทยจะแสดงที่นี่"
            setTextColor(Color.parseColor("#FFFFFF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, dp(3), 0, 0)
        }
        liveThaiTextView = liveTh

        liveBox.addView(liveEn)
        liveBox.addView(liveTh)

        scrollContent.addView(historyCol)
        scrollContent.addView(liveBox)
        sv.addView(scrollContent)

        // 3. Bottom Footer Bar with Corner Resize Grip (◢)
        val footer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        val hintTv = TextView(this).apply {
            text = "เลื่อนอ่านย้อนหลังได้ • ลากมุมขวาเพื่อย่อ/ขยาย"
            setTextColor(Color.parseColor("#809CA3AF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        // Allow dragging footer hint to move window too
        attachMoveDragListener(hintTv, root, wm, params)

        val resizeGrip = TextView(this).apply {
            text = "◢"
            setTextColor(Color.parseColor("#CC93C5FD"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            gravity = Gravity.BOTTOM or Gravity.END
            setPadding(dp(16), dp(2), dp(2), dp(2))
        }
        attachResizeDragListener(resizeGrip, root, wm, params)

        footer.addView(hintTv)
        footer.addView(resizeGrip)

        root.addView(header)
        root.addView(sv)
        root.addView(footer)

        overlayView = root
        wm.addView(root, params)
    }

    private fun makeHeaderButton(label: String, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = label
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            gravity = Gravity.CENTER
            setPadding(dp(9), dp(4), dp(9), dp(4))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(10).toFloat()
                setColor(Color.parseColor("#2AFFFFFF"))
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginStart = dp(5)
            }
            setOnClickListener { onClick() }
        }
    }

    private fun attachMoveDragListener(
        dragHandle: View,
        rootView: View,
        wm: WindowManager,
        params: WindowManager.LayoutParams
    ) {
        var initialX = 0
        var initialY = 0
        var initialTouchX = 0f
        var initialTouchY = 0f

        dragHandle.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val maxX = (resources.displayMetrics.widthPixels - dp(80)).coerceAtLeast(0)
                    val maxY = (resources.displayMetrics.heightPixels - dp(60)).coerceAtLeast(0)
                    params.x = (initialX + (event.rawX - initialTouchX).toInt()).coerceIn(-dp(40), maxX)
                    params.y = (initialY + (event.rawY - initialTouchY).toInt()).coerceIn(0, maxY)
                    runCatching { wm.updateViewLayout(rootView, params) }
                    true
                }

                else -> false
            }
        }
    }

    private fun attachResizeDragListener(
        gripView: View,
        rootView: View,
        wm: WindowManager,
        params: WindowManager.LayoutParams
    ) {
        var startW = 0
        var startH = 0
        var startRawX = 0f
        var startRawY = 0f

        gripView.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    startW = params.width
                    startH = params.height
                    startRawX = event.rawX
                    startRawY = event.rawY
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val displayW = resources.displayMetrics.widthPixels
                    val displayH = resources.displayMetrics.heightPixels
                    val maxW = (displayW - dp(12)).coerceAtLeast(dp(260))
                    val maxH = (displayH * 0.85f).toInt().coerceAtLeast(dp(140))

                    params.width = (startW + (event.rawX - startRawX).toInt()).coerceIn(dp(260), maxW)
                    params.height = (startH + (event.rawY - startRawY).toInt()).coerceIn(dp(125), maxH)
                    runCatching { wm.updateViewLayout(rootView, params) }
                    true
                }

                MotionEvent.ACTION_UP,
                MotionEvent.ACTION_CANCEL -> {
                    settingsStore.setPopupSizeDp(pxToDp(params.width), pxToDp(params.height))
                    true
                }

                else -> false
            }
        }
    }

    private fun observeSession() {
        serviceScope.launch {
            combine(SessionBridge.items, SessionBridge.captionState) { items, state ->
                items to state
            }.collectLatest { (items, state) ->
                renderSession(items, state)
            }
        }
    }

    private fun renderSession(items: List<TranslationItem>, state: LiveCaptionState) {
        val wasNearBottom = isScrollNearBottom()

        val modeLabel = if (state.mode == AudioInputMode.SYSTEM_AUDIO) "เสียงระบบ" else "ไมค์"
        val voiceDot = if (state.audioLevel > 0.08f) "🟢" else "●"
        val statusText = when {
            state.isModelLoading -> "⏳ กำลังเตรียมโมเดล..."
            !state.isListening -> "○ หยุดอยู่ (${items.size} ข้อความ)"
            state.isPaused -> "⏸ หยุดชั่วคราว (${items.size})"
            else -> "$voiceDot กำลังฟัง ($modeLabel • ${items.size})"
        }
        statusBadgeView?.text = statusText
        statusBadgeView?.setTextColor(
            if (state.isListening && !state.isPaused) Color.parseColor("#86EFAC")
            else Color.parseColor("#93C5FD")
        )
        pauseButtonView?.text = if (state.isPaused || !state.isListening) "▶" else "⏸"

        val scale = state.popupFontScale.coerceIn(0.85f, 1.40f)

        // Rebuild history rows ONLY when items list or font scale actually changed
        val recentItems = items.takeLast(MAX_POPUP_HISTORY_ITEMS)
        val signature = computeHistorySignature(recentItems)
        if (signature != lastRenderedHistorySignature || scale != lastRenderedFontScale) {
            lastRenderedHistorySignature = signature
            lastRenderedFontScale = scale
            rebuildHistoryViews(recentItems, scale)
        }

        // Render live ongoing sentence box at bottom
        liveEnglishTextView?.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f * scale)
        liveThaiTextView?.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17.5f * scale)

        when {
            state.partialEnglish.isNotBlank() -> {
                liveCardContainer?.visibility = View.VISIBLE
                liveEnglishTextView?.visibility = View.VISIBLE
                liveEnglishTextView?.text = state.partialEnglish
                if (state.partialThai.isNotBlank()) {
                    liveThaiTextView?.visibility = View.VISIBLE
                    liveThaiTextView?.text = state.partialThai
                } else {
                    liveThaiTextView?.visibility = View.GONE
                }
            }

            recentItems.isEmpty() -> {
                liveCardContainer?.visibility = View.VISIBLE
                liveEnglishTextView?.visibility = View.VISIBLE
                liveThaiTextView?.visibility = View.VISIBLE
                liveEnglishTextView?.text = "รอรับเสียงภาษาอังกฤษ..."
                liveThaiTextView?.text = "คำแปลภาษาไทยจะแสดงที่นี่ (ขยายกล่องเพื่อดูหลายข้อความ)"
            }

            else -> {
                // Hide live box when idle and history cards are already visible
                liveCardContainer?.visibility = View.GONE
            }
        }

        if (wasNearBottom) {
            scrollView?.post {
                scrollView?.fullScroll(View.FOCUS_DOWN)
            }
        }
    }

    private fun rebuildHistoryViews(recentItems: List<TranslationItem>, scale: Float) {
        val container = historyContainer ?: return
        container.removeAllViews()

        recentItems.forEachIndexed { index, item ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(4), dp(6), dp(4), dp(6))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            }

            val enTv = TextView(this).apply {
                text = item.originalText
                setTextColor(Color.parseColor("#B8C4D4"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f * scale)
            }

            val thTv = TextView(this).apply {
                text = item.translatedText
                setTextColor(
                    if (item.isTranslating) Color.parseColor("#93C5FD")
                    else Color.parseColor("#FFFFFF")
                )
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f * scale)
                typeface = Typeface.DEFAULT_BOLD
                setPadding(0, dp(2), 0, 0)
            }

            row.addView(enTv)
            row.addView(thTv)
            container.addView(row)

            if (index < recentItems.lastIndex) {
                val divider = View(this).apply {
                    setBackgroundColor(Color.parseColor("#24FFFFFF"))
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        dp(1)
                    )
                }
                container.addView(divider)
            }
        }
    }

    private fun computeHistorySignature(items: List<TranslationItem>): Int {
        var hash = items.size
        for (item in items) {
            hash = 31 * hash + item.id.hashCode()
            hash = 31 * hash + item.translatedText.hashCode()
            hash = 31 * hash + item.isTranslating.hashCode()
        }
        return hash
    }

    private fun isScrollNearBottom(): Boolean {
        val sv = scrollView ?: return true
        val child = sv.getChildAt(0) ?: return true
        val diff = child.height - (sv.scrollY + sv.height)
        return diff <= dp(64)
    }

    override fun onDestroy() {
        SessionBridge.updateState { it.copy(isPopupVisible = false) }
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

    private fun pxToDp(px: Int): Int {
        val density = resources.displayMetrics.density.coerceAtLeast(1f)
        return (px / density).toInt()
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
        private const val NOTIFICATION_ID = 2102
        private const val MAX_POPUP_HISTORY_ITEMS = 25
        const val ACTION_START = "com.personal.interpreter.ACTION_START_POPUP"
        const val ACTION_STOP = "com.personal.interpreter.ACTION_STOP_POPUP"
    }
}

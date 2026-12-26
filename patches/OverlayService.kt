package com.blitzwr.monitor

import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.IBinder
import android.view.Gravity
import android.view.MotionEvent
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

class OverlayService : Service() {
    private lateinit var wm: WindowManager
    private var bubble: TextView? = null
    private var panel: LinearLayout? = null
    private var content: TextView? = null
    private var panelVisible = false
    private var lastLookupKey = ""
    private var lastLookupAt = 0L
    private var lookupRunning = false
    private var resultsDisplayed = false
    private var latestStatus = "Список ще не отримано"
    private var bubbleX = 12
    private var bubbleY = 430
    private val handler = android.os.Handler(android.os.Looper.getMainLooper())

    private val pendingNames = linkedSetOf<String>()
    private val lookupRunnable = Runnable { startLookup() }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == ScreenCaptureService.ACTION_OCR_NEW_ROSTER) {
                handler.removeCallbacks(lookupRunnable)
                pendingNames.clear()
                lookupRunning = false
                resultsDisplayed = false
                lastLookupKey = ""
                lastLookupAt = 0L
                latestStatus = "Новий бій: зчитую склад команд…"
                content?.text = latestStatus
                return
            }
            if (intent?.action == ScreenCaptureService.ACTION_OCR_CAPTURE_STARTED) {
                // Close the table once when a new capture session starts.
                if (panelVisible) {
                    panel?.let { if (it.isAttachedToWindow) wm.removeView(it) }
                    panel = null
                    content = null
                    panelVisible = false
                }
                return
            }
            if (intent?.action == ScreenCaptureService.ACTION_OCR_STATUS) {
                if (!resultsDisplayed && !lookupRunning) {
                    latestStatus = intent.getStringExtra(ScreenCaptureService.EXTRA_STATUS)
                        ?: latestStatus
                }
                return
            }
            // Once the WR table is ready, ignore late OCR fragments from the
            // same battle. They used to overwrite the table with a loading
            // message and start another lookup, causing visible flicker.
            if (resultsDisplayed || lookupRunning) return

            val incoming = intent
                ?.getStringArrayListExtra(ScreenCaptureService.EXTRA_NAMES)
                .orEmpty()
                .map { it.trim() }
                .filter { it.length in 3..24 }

            if (incoming.isEmpty()) return
            latestStatus = "Зчитано ${incoming.size} нікнеймів…"
            for (name in incoming) {
                if (pendingNames.size >= 14) break
                pendingNames.add(name)
            }
            if (pendingNames.isEmpty()) return

            handler.removeCallbacks(lookupRunnable)
            if (pendingNames.size >= 14) {
                handler.post(lookupRunnable)
            } else {
                content?.text = "Зчитано ${pendingNames.size} гравців…\nЗбираю список гравців"
                handler.postDelayed(lookupRunnable, 350L)
            }
        }
    }

    private fun startLookup() {
        val names = pendingNames.toList().take(14)
        if (names.isEmpty()) return
        val key = names.joinToString("|")
        if (lookupRunning || resultsDisplayed) return
        val now = android.os.SystemClock.elapsedRealtime()
        if (key == lastLookupKey && now - lastLookupAt < 15000L) {
            // Duplicate OCR delivery for the same roster: do nothing.
            // Never replace a loading state or a completed WR table with a
            // misleading "waiting" message.
            return
        }
        lastLookupKey = key
        lastLookupAt = now
        lookupRunning = true
        latestStatus = "Зчитано ${names.size} гравців\nЗапитую акаунти EU…"
        content?.text = latestStatus
        WargamingApi.lookup(this, names) { players, error ->
            handler.post {
                // Persist the completed table even when the floating panel is closed.
                // The user may reopen it after the API callback has finished.
                latestStatus = buildString {
                    append("ГРАВЕЦЬ                         WR\n")
                    append("──────────────────────────\n")
                    if (players.isEmpty()) {
                        append("Гравців не знайдено")
                    } else {
                        players.forEach { append(it.nickname).append("     ").append(it.winRate).append('\n') }
                    }
                    append("\nWargaming EU")
                    if (error != null) {
                        append("\nПомилка: ").append(error)
                        append("\nВідправлено в API:")
                        names.forEachIndexed { index, nickname ->
                            append("\n").append(index + 1).append(". ").append(nickname)
                        }
                    }
                }
                content?.text = latestStatus
                lookupRunning = false
                resultsDisplayed = true
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        createBubble()
        val filter = IntentFilter(ScreenCaptureService.ACTION_OCR_RESULT).apply {
            addAction(ScreenCaptureService.ACTION_OCR_STATUS)
            addAction(ScreenCaptureService.ACTION_OCR_CAPTURE_STARTED)
            addAction(ScreenCaptureService.ACTION_OCR_NEW_ROSTER)
        }
        if (android.os.Build.VERSION.SDK_INT >= 33) registerReceiver(receiver, filter, RECEIVER_NOT_EXPORTED)
        else @Suppress("DEPRECATION") registerReceiver(receiver, filter)
    }

    private fun createBubble() {
        val dot = TextView(this).apply {
            text = "WR"; textSize = 12f; gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xFF1769D2.toInt())
                setStroke(dp(2), 0xFF9CCBFF.toInt())
            }
            elevation = dp(8).toFloat()
        }
        val params = WindowManager.LayoutParams(
            dp(52), dp(52), WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP or Gravity.END; x = bubbleX; y = bubbleY }
        var downX = 0f; var downY = 0f; var startX = bubbleX; var startY = bubbleY
        var moved = false
        dot.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> { downX = e.rawX; downY = e.rawY; startX = params.x; startY = params.y; moved = false; true }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (e.rawX - downX).toInt(); val dy = (e.rawY - downY).toInt()
                    if (kotlin.math.abs(dx) + kotlin.math.abs(dy) > dp(5)) moved = true
                    params.x = (startX - dx).coerceAtLeast(0)
                    params.y = (startY + dy).coerceAtLeast(0)
                    bubbleX = params.x; bubbleY = params.y
                    wm.updateViewLayout(dot, params); true
                }
                MotionEvent.ACTION_UP -> { if (!moved) togglePanel(); true }
                else -> false
            }
        }
        wm.addView(dot, params)
        bubble = dot
    }

    private fun togglePanel() {
        if (panelVisible) {
            panel?.let { wm.removeView(it) }
            panel = null
            panelVisible = false
            sendBroadcast(Intent(ScreenCaptureService.ACTION_OCR_PAUSE)
                .setPackage(packageName)
                .putExtra(ScreenCaptureService.EXTRA_PAUSED, false))
            return
        }
        // Keep the panel centered at the bottom: both team rosters are drawn
        // in the upper left/right corners during countdown and on the side columns
        // during loading. A right-side panel hides the enemy nicknames from OCR.
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = GradientDrawable().apply {
                setColor(0xF21B2430.toInt())
                cornerRadius = dp(16).toFloat()
                setStroke(dp(1), 0xFF52708E.toInt())
            }
            elevation = dp(12).toFloat()
        }
        val header = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        header.addView(TextView(this).apply {
            text = "BLITZ WR  ·  EU"; textSize = 14f; setTextColor(Color.WHITE)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        header.addView(TextView(this).apply {
            text = "✕"; textSize = 18f; setTextColor(0xFFFFC078.toInt())
            setPadding(dp(12), dp(2), dp(2), dp(2))
            setOnClickListener { togglePanel() }
        })
        box.addView(header)
        box.addView(TextView(this).apply {
            text = "Натисни крапку, щоб сховати таблицю"
            textSize = 10f; setTextColor(0xFF9FB0C2.toInt())
            setPadding(0, dp(4), 0, dp(8))
        })
        content = TextView(this).apply {
            text = latestStatus
            textSize = 12f; setTextColor(0xFFF4F6FA.toInt())
            typeface = android.graphics.Typeface.MONOSPACE
            setPadding(0, dp(6), 0, dp(4))
        }
        val scroll = ScrollView(this).apply { addView(content) }
        box.addView(scroll, LinearLayout.LayoutParams(dp(290), dp(250)))
        val p = WindowManager.LayoutParams(
            dp(294), WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL; x = 0; y = dp(8) }
        wm.addView(box, p)
        panel = box; panelVisible = true
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    override fun onDestroy() {
        try { unregisterReceiver(receiver) } catch (_: Exception) { }
        panel?.let { if (it.isAttachedToWindow) wm.removeView(it) }
        bubble?.let { if (it.isAttachedToWindow) wm.removeView(it) }
        panel = null; bubble = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}


package com.blitzwr.monitor

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.util.DisplayMetrics
import android.view.WindowManager
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions

class ScreenCaptureService : Service() {

    companion object {
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        const val ACTION_OCR_RESULT = "com.blitzwr.monitor.OCR_RESULT"
        const val EXTRA_NAMES = "names"
        const val ACTION_OCR_STATUS = "com.blitzwr.monitor.OCR_STATUS"
        const val EXTRA_STATUS = "status"
        const val ACTION_OCR_PAUSE = "com.blitzwr.monitor.OCR_PAUSE"
        const val EXTRA_PAUSED = "paused"
        private const val CHANNEL_ID = "blitz_ocr"

        private val NICK_PATTERN =
            Regex("^[A-Za-z0-9_.-]{3,24}$")

        private val IGNORED = setOf(
            "BLITZ", "MONITOR", "STATISTICS", "WR",
            "EU", "WOT", "READY", "VICTORY", "DEFEAT"
        )
    }

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var lastText = ""
    private val leftCollectedNames = linkedSetOf<String>()
    private val rightCollectedNames = linkedSetOf<String>()
    private var processing = false
    private var lastFrameAt = 0L
    private var lastDiagnosticAt = 0L
    @Volatile private var rosterCaptured = false
    private var firstRosterHitAt = 0L
    @Volatile private var paused = false
    private val pauseReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            paused = intent?.getBooleanExtra(EXTRA_PAUSED, false) ?: false
        }
    }

    private val recognizer by lazy {
        TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    }

    private lateinit var worker: HandlerThread
    private lateinit var handler: Handler

    override fun onCreate() {
        super.onCreate()
        worker = HandlerThread("blitz-ocr").also { it.start() }
        handler = Handler(worker.looper)
        createNotificationChannel()
        val pauseFilter = android.content.IntentFilter(ACTION_OCR_PAUSE)
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(pauseReceiver, pauseFilter, RECEIVER_NOT_EXPORTED)
        else @Suppress("DEPRECATION") registerReceiver(pauseReceiver, pauseFilter)
    }

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int
    ): Int {
        startForeground(21, notification())

        val resultCode =
            intent?.getIntExtra(EXTRA_RESULT_CODE, 0) ?: 0

        val data = if (Build.VERSION.SDK_INT >= 33) {
            intent?.getParcelableExtra(
                EXTRA_RESULT_DATA,
                Intent::class.java
            )
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra(EXTRA_RESULT_DATA)
        }

        if (data == null) {
            stopSelf()
            return START_NOT_STICKY
        }

        val manager =
            getSystemService(Context.MEDIA_PROJECTION_SERVICE)
                    as MediaProjectionManager

        projection = manager.getMediaProjection(resultCode, data)

        projection?.registerCallback(
            object : MediaProjection.Callback() {
                override fun onStop() {
                    stopSelf()
                }
            },
            handler
        )

        startCapture()
        return START_NOT_STICKY
    }

    
    private fun extractNickname(result: Text): String? {
    val ignored = IGNORED + setOf(
        "PING", "FPS", "API", "OCR", "SEARCH", "INVALID", "ACCOUNT",
        "STATISTICS", "MONITOR", "BLITZWR", "EUROPE", "EU", "ATTACK",
        "READY", "PLAYER", "TBT", "M103", "T92E1"
    )
    val clanTag = Regex("\\[[A-Za-z0-9_-]{1,12}\\]")
    val valid = Regex("^[A-Za-z0-9_.-]{3,24}$")

    // Each input bitmap is one roster row and only the nickname column.
    // Prefer a complete token, not arbitrary fragments from a whole-screen OCR pass.
    val candidates = result.textBlocks.flatMap { it.lines }
        .map { it.text.trim().replace(Regex("\\s+"), "") }
        .map { clanTag.replace(it, "") }
        .map { it.trim('[', ']', '(', ')', '.', ':', ';', ',', '|') }
        .filter { it.length in 3..24 && it.matches(valid) }
        .filter { it.any(Char::isLetter) && it.uppercase() !in ignored }
        .distinctBy { it.lowercase() }

    return candidates.maxByOrNull { it.length }
}

    private fun startCapture() {
        val metrics = DisplayMetrics()

        @Suppress("DEPRECATION")
        (getSystemService(WINDOW_SERVICE) as WindowManager)
            .defaultDisplay.getRealMetrics(metrics)

        val width = metrics.widthPixels
        val height = metrics.heightPixels

        reader = ImageReader.newInstance(
            width,
            height,
            PixelFormat.RGBA_8888,
            2
        )

        reader?.setOnImageAvailableListener({ source ->
            val image = source.acquireLatestImage()
                ?: return@setOnImageAvailableListener

            val now = android.os.SystemClock.elapsedRealtime()

            if (rosterCaptured || processing || now - lastFrameAt < 250L) {
                image.close()
                return@setOnImageAvailableListener
            }

            processing = true
            lastFrameAt = now

            try {
                val plane = image.planes[0]
                val rowPadding =
                    plane.rowStride - plane.pixelStride * width

                val bitmap = Bitmap.createBitmap(
                    width + rowPadding / plane.pixelStride,
                    height,
                    Bitmap.Config.ARGB_8888
                )

                bitmap.copyPixelsFromBuffer(plane.buffer)

                // The Blitz roster is seven fixed-height rows on each screen edge.
                // OCR each nickname cell separately: tank names, tiers and HUD text
                // cannot be merged into the same recognized line.
                val rosterBottom = (height * 0.29f).toInt().coerceAtMost(height)
                val rowHeight = rosterBottom / 7
                val leftStart = (width * 0.060f).toInt().coerceAtLeast(0)
                val leftEnd = (width * 0.185f).toInt().coerceAtMost(width)
                val rightStart = (width * 0.865f).toInt().coerceAtLeast(0)
                val rightEnd = (width * 0.985f).toInt().coerceAtMost(width)

                val rowBitmaps = mutableListOf<Bitmap>()
                for (row in 0 until 7) {
                    val y = row * rowHeight
                    val h = if (row == 6) rosterBottom - y else rowHeight
                    if (h <= 0) continue
                    val leftCell = Bitmap.createBitmap(bitmap, leftStart, y,
                        (leftEnd - leftStart).coerceAtLeast(1), h)
                    val rightCell = Bitmap.createBitmap(bitmap, rightStart, y,
                        (rightEnd - rightStart).coerceAtLeast(1), h)
                    rowBitmaps.add(Bitmap.createScaledBitmap(leftCell,
                        leftCell.width * 3, leftCell.height * 3, true))
                    rowBitmaps.add(Bitmap.createScaledBitmap(rightCell,
                        rightCell.width * 3, rightCell.height * 3, true))
                    leftCell.recycle()
                    rightCell.recycle()
                }
                bitmap.recycle()

                val rowTasks = rowBitmaps.map { cell ->
                    recognizer.process(InputImage.fromBitmap(cell, 0))
                }
                com.google.android.gms.tasks.Tasks.whenAllSuccess<Text>(rowTasks)
                    .addOnSuccessListener { results ->
                        val leftNames = linkedSetOf<String>()
                        val rightNames = linkedSetOf<String>()
                        val rowDiagnostics = mutableListOf<String>()
                        results.forEachIndexed { index, textResult ->
                            val side = if (index % 2 == 0) "L" else "R"
                            val row = index / 2 + 1
                            val raw = textResult.text.replace(Regex("\\s+"), " ").trim()
                                .take(48).ifBlank { "<пусто>" }
                            val nick = extractNickname(textResult)
                            if (nick != null) {
                                if (index % 2 == 0) leftNames.add(nick) else rightNames.add(nick)
                                rowDiagnostics.add("$side$row: $raw => $nick")
                            } else {
                                rowDiagnostics.add("$side$row: $raw => ВІДХИЛЕНО")
                            }
                        }

                        val now = android.os.SystemClock.elapsedRealtime()
                        if (now - lastDiagnosticAt >= 1200L) {
                            lastDiagnosticAt = now
                            val status = buildString {
                                append("OCR: L ${leftNames.size}/7, R ${rightNames.size}/7\n")
                                append("Зібрано: ${leftCollectedNames.size + rightCollectedNames.size}/14\n")
                                append(rowDiagnostics.joinToString("\\n"))
                            }
                            sendBroadcast(Intent(ACTION_OCR_STATUS)
                                .setPackage(packageName)
                                .putExtra(EXTRA_STATUS, status))
                        }

                        // A roster is considered visible when several independent
                        // row cells are readable on both sides.
                        val rosterVisible = leftNames.size >= 2 && rightNames.size >= 2
                        if (rosterVisible) {
                            if (firstRosterHitAt == 0L) firstRosterHitAt = now
                            leftNames.forEach { if (leftCollectedNames.size < 7) leftCollectedNames.add(it) }
                            rightNames.forEach { if (rightCollectedNames.size < 7) rightCollectedNames.add(it) }
                        } else if (!rosterCaptured &&
                            (leftCollectedNames.isEmpty() || rightCollectedNames.isEmpty())) {
                            firstRosterHitAt = 0L
                        }

                        val elapsed = if (firstRosterHitAt == 0L) 0L else now - firstRosterHitAt
                        val snapshot = (leftCollectedNames.take(7) + rightCollectedNames.take(7))
                            .distinctBy { it.lowercase() }.take(14)
                        if (!rosterCaptured && snapshot.isNotEmpty() &&
                            (snapshot.size >= 14 || (firstRosterHitAt != 0L && elapsed >= 2500L))) {
                            rosterCaptured = true
                            lastText = snapshot.joinToString("|")
                            sendBroadcast(Intent(ACTION_OCR_RESULT)
                                .setPackage(packageName)
                                .putStringArrayListExtra(EXTRA_NAMES, ArrayList(snapshot)))
                        }
                    }
                    .addOnFailureListener {
                        if (now - lastDiagnosticAt >= 1200L) {
                            lastDiagnosticAt = now
                            sendBroadcast(Intent(ACTION_OCR_STATUS)
                                .setPackage(packageName)
                                .putExtra(EXTRA_STATUS, "Помилка OCR: не вдалося прочитати рядки"))
                        }
                    }
                    .addOnCompleteListener {
                        rowBitmaps.forEach { if (!it.isRecycled) it.recycle() }
                        processing = false
                    }

            } catch (_: Exception) {
                processing = false
            } finally {
                image.close()
            }

        }, handler)

        virtualDisplay = projection?.createVirtualDisplay(
            "BlitzWR-OCR",
            width,
            height,
            metrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader?.surface,
            null,
            handler
        )
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Blitz WR screen reading",
                NotificationManager.IMPORTANCE_LOW
            )

            getSystemService(NotificationManager::class.java)
                .createNotificationChannel(channel)
        }
    }

    private fun notification(): Notification {
        return if (Build.VERSION.SDK_INT >= 26) {
            Notification.Builder(this, CHANNEL_ID)
                .setContentTitle("Blitz WR Monitor")
                .setContentText("OCR читає нікнейми гравців")
                .setSmallIcon(android.R.drawable.ic_menu_view)
                .build()
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
                .setContentTitle("Blitz WR Monitor")
                .setContentText("OCR активний")
                .setSmallIcon(android.R.drawable.ic_menu_view)
                .build()
        }
    }

    override fun onDestroy() {
        try { unregisterReceiver(pauseReceiver) } catch (_: Exception) { }
        virtualDisplay?.release()
        reader?.close()
        projection?.stop()
        recognizer.close()
        worker.quitSafely()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}

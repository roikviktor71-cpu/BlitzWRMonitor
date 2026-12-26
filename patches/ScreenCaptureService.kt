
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

    
private fun extractNicknames(result: Text): List<String> {
    val ignored = IGNORED + setOf(
        "PING", "FPS", "API", "OCR", "SEARCH", "INVALID",
        "ACCOUNT", "STATISTICS", "MONITOR", "BLITZWR",
        "EUROPE", "EU", "ATTACK", "READY", "PLAYER"
    )

    // The crop is restricted to the nickname column. Remove a clan tag
    // whether the game renders it before or after the account nickname.
    val clanPrefix = Regex("^\\s*\\[[A-Za-z0-9_-]{1,10}\\]\\s*")
    val clanSuffix = Regex("\\s*\\[[A-Za-z0-9_-]{1,10}\\]\\s*$")
    val nickPattern = Regex("^[A-Za-z0-9_.-]{3,24}$")
    val found = linkedSetOf<String>()

    for (line in result.textBlocks.flatMap { it.lines }) {
        // Ignore low-confidence OCR fragments instead of treating broken
        // pieces of tank labels as real player accounts.
        // ML Kit may return null confidence for a valid line. Only reject
        // a line when confidence is explicitly present and genuinely low.
        val confidence = line.confidence
        if (confidence != null && confidence < 0.35f) continue
        var value = line.text.trim()
        value = clanPrefix.replace(value, "")
        value = clanSuffix.replace(value, "")
        // OCR sometimes leaves a small gap between a clan tag and nickname.
        value = value.trim().replace(Regex("\\s+"), "")
        val nick = value.trim('.', '_', '-')
        if (nick.length !in 3..24 || !nick.matches(nickPattern)) continue
        if (nick.uppercase() in ignored) continue
        // Reject tank tiers/short labels and purely numeric OCR fragments.
        if (nick.none(Char::isLetter) || nick.length < 4) continue
        found.add(nick)
    }
    return found.toList()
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

                // The roster has two narrow name columns. Crop those columns
                // and enlarge them before OCR instead of recognizing the whole HUD.
                val top = 0
                val bottom = (height * 0.30f).toInt().coerceAtMost(height)
                val cropHeight = (bottom - top).coerceAtLeast(1)
                // Landscape Blitz roster: left nicknames are beside tank names;
                // enemy nicknames are in the far-right column.
                // Focus on the actual player-name columns and exclude most
                // tank labels, tier badges and edge decorations.
                val leftStart = (width * 0.072f).toInt().coerceAtLeast(0)
                val leftEnd = (width * 0.175f).toInt().coerceAtMost(width)
                val rightStart = (width * 0.875f).toInt().coerceAtLeast(0)
                val rightEnd = (width * 0.965f).toInt().coerceAtMost(width)

                val leftSmall = Bitmap.createBitmap(bitmap, leftStart, top,
                    (leftEnd - leftStart).coerceAtLeast(1), cropHeight)
                val rightSmall = Bitmap.createBitmap(bitmap, rightStart, top,
                    (rightEnd - rightStart).coerceAtLeast(1), cropHeight)
                bitmap.recycle()

                val leftCrop = Bitmap.createScaledBitmap(leftSmall,
                    leftSmall.width * 3, leftSmall.height * 3, true)
                val rightCrop = Bitmap.createScaledBitmap(rightSmall,
                    rightSmall.width * 3, rightSmall.height * 3, true)
                leftSmall.recycle()
                rightSmall.recycle()

                recognizer.process(InputImage.fromBitmap(leftCrop, 0))
                    .addOnSuccessListener { leftResult ->
                        recognizer.process(InputImage.fromBitmap(rightCrop, 0))
                            .addOnSuccessListener { rightResult ->
                                val leftNames = extractNicknames(leftResult)
                                    .distinctBy { it.lowercase() }
                                val rightNames = extractNicknames(rightResult)
                                    .distinctBy { it.lowercase() }

                                // Queue time can be minutes. Start the 2.5-second
                                // collection window ONLY when the centered battle
                                // roster is actually visible in both columns.
                                val rosterVisible = leftNames.size >= 2 && rightNames.size >= 2
                                val now = android.os.SystemClock.elapsedRealtime()
                                if (now - lastDiagnosticAt >= 1200L) {
                                    lastDiagnosticAt = now
                                    val status = "OCR: ліворуч ${leftNames.size}/7, праворуч ${rightNames.size}/7\nЗібрано: ${leftCollectedNames.size + rightCollectedNames.size}/14"
                                    sendBroadcast(Intent(ACTION_OCR_STATUS)
                                        .setPackage(packageName)
                                        .putExtra(EXTRA_STATUS, status))
                                }
                                if (rosterVisible) {
                                    if (firstRosterHitAt == 0L) firstRosterHitAt = now
                                    leftNames.forEach { if (leftCollectedNames.size < 7) leftCollectedNames.add(it) }
                                    rightNames.forEach { if (rightCollectedNames.size < 7) rightCollectedNames.add(it) }
                                } else if (!rosterCaptured) {
                                    // Keep names already recognized: OCR may miss a row for
                                    // one frame because of animation, effects, or compression.
                                    if (leftCollectedNames.isEmpty() || rightCollectedNames.isEmpty()) {
                                        firstRosterHitAt = 0L
                                    }
                                }

                                val elapsed = if (firstRosterHitAt == 0L) 0L
                                    else now - firstRosterHitAt
                                val snapshot = (leftCollectedNames.take(7) + rightCollectedNames.take(7))
                                if (!rosterCaptured && snapshot.isNotEmpty() &&
                                    (snapshot.size >= 14 || (firstRosterHitAt != 0L && elapsed >= 2500L))) {
                                    rosterCaptured = true
                                    val finalSnapshot = snapshot.distinctBy { it.lowercase() }.take(14)
                                    lastText = snapshot.joinToString("|")
                                    sendBroadcast(Intent(ACTION_OCR_RESULT)
                                        .setPackage(packageName)
                                        .putStringArrayListExtra(EXTRA_NAMES, ArrayList(finalSnapshot)))
                                }
                            }
                            .addOnCompleteListener {
                                leftCrop.recycle()
                                rightCrop.recycle()
                                processing = false
                            }
                    }
                    .addOnFailureListener {
                        leftCrop.recycle()
                        rightCrop.recycle()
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

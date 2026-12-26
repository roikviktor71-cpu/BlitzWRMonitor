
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
    private val collectedNames = linkedSetOf<String>()
    private var processing = false
    private var lastFrameAt = 0L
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

    // Game roster lines may show a clan tag before or after the nickname.
    // Keep only the account nickname; the clan tag is not part of the API name.
    val tagged = Regex("(?:\\[)?[A-Za-z0-9_-]{2,10}\\]\\s*([A-Za-z0-9_.-]{3,24})")
    val plain = Regex("([A-Za-z0-9_.-]{3,24})(?:\\s*\\[[A-Za-z0-9_-]{2,10}\\])?")
    val found = linkedSetOf<String>()

    for (line in result.textBlocks.flatMap { it.lines }) {
        val value = line.text.trim()
        val taggedMatch = tagged.find(value)
        val candidate = taggedMatch?.groupValues?.get(1)
            ?: plain.find(value)?.groupValues?.get(1)
            ?: continue
        val nick = candidate.trim('.', '_', '-')
        if (nick.length !in 3..24) continue
        if (!nick.matches(NICK_PATTERN)) continue
        if (nick.uppercase() in ignored) continue
        if (nick.any(Char::isDigit) || nick.any(Char::isLowerCase)) {
            found.add(nick)
        }
    }
    return found.take(14)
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
                val top = (height * 0.25f).toInt().coerceAtLeast(0)
                val bottom = (height * 0.78f).toInt().coerceAtMost(height)
                val cropHeight = (bottom - top).coerceAtLeast(1)
                val leftStart = (width * 0.11f).toInt().coerceAtLeast(0)
                val leftEnd = (width * 0.34f).toInt().coerceAtMost(width)
                val rightStart = (width * 0.73f).toInt().coerceAtLeast(0)
                val rightEnd = (width * 0.94f).toInt().coerceAtMost(width)

                val leftSmall = Bitmap.createBitmap(bitmap, leftStart, top,
                    (leftEnd - leftStart).coerceAtLeast(1), cropHeight)
                val rightSmall = Bitmap.createBitmap(bitmap, rightStart, top,
                    (rightEnd - rightStart).coerceAtLeast(1), cropHeight)
                bitmap.recycle()

                val leftCrop = Bitmap.createScaledBitmap(leftSmall,
                    leftSmall.width * 2, leftSmall.height * 2, true)
                val rightCrop = Bitmap.createScaledBitmap(rightSmall,
                    rightSmall.width * 2, rightSmall.height * 2, true)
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
                                val rosterVisible = leftNames.size >= 3 && rightNames.size >= 3
                                val now = android.os.SystemClock.elapsedRealtime()
                                if (rosterVisible) {
                                    if (firstRosterHitAt == 0L) firstRosterHitAt = now
                                    (leftNames + rightNames).forEach { candidate ->
                                        if (collectedNames.size < 14) collectedNames.add(candidate)
                                    }
                                } else if (!rosterCaptured) {
                                    // Ignore isolated HUD/player labels while matchmaking.
                                    firstRosterHitAt = 0L
                                    collectedNames.clear()
                                }

                                val elapsed = if (firstRosterHitAt == 0L) 0L
                                    else now - firstRosterHitAt
                                if (!rosterCaptured && rosterVisible && collectedNames.isNotEmpty() &&
                                    (collectedNames.size >= 14 || elapsed >= 2500L)) {
                                    rosterCaptured = true
                                    val snapshot = collectedNames.toList().take(14)
                                    lastText = snapshot.joinToString("|")
                                    sendBroadcast(Intent(ACTION_OCR_RESULT)
                                        .setPackage(packageName)
                                        .putStringArrayListExtra(EXTRA_NAMES, ArrayList(snapshot)))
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

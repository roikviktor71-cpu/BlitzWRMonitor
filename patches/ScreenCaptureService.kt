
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

    
private fun extractNicknames(
    result: Text,
    screenWidth: Int,
    screenHeight: Int
): List<String> {

    val ignored = IGNORED + setOf(
        "PING", "FPS", "API", "OCR", "SEARCH",
        "INVALID", "ACCOUNT", "STATISTICS",
        "MONITOR", "BLITZWR", "BLITZWRMONITOR",
        "EUROPE", "EU", "ATTACK", "READY"
    )

    val rosterLines = result.textBlocks
        .filter { block ->
            val bounds = block.boundingBox
                ?: return@filter false

            // Player names appear in two different layouts:
            // a full-screen roster before battle, then two side columns
            // during the battle intro. Scan nearly the whole screen.
            bounds.top >= screenHeight * 0.04 &&
            bounds.bottom <= screenHeight * 0.96 &&
            (
                bounds.left <= screenWidth * 0.49 ||
                bounds.right >= screenWidth * 0.51
            )
        }
        .flatMap { it.lines }
        .joinToString(" ") { it.text }

    return Regex("[A-Za-z][A-Za-z0-9_.-]{2,23}")
        .findAll(rosterLines)
        .map { it.value.trim('.', '_', '-') }
        .filter { it.length in 3..24 }
        .filter { NICK_PATTERN.matches(it) }
        .filter { it.uppercase() !in ignored }
        .filter { !it.uppercase().startsWith("BLITZWR") }
        .filter {
            it.any(Char::isDigit) ||
            it.any(Char::isLowerCase)
        }
        .distinctBy { it.lowercase() }
        .take(14)
        .toList()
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

            if (processing || now - lastFrameAt < 250L) {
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

                val cropped = Bitmap.createBitmap(
                    bitmap, 0, 0, width, height
                )
                bitmap.recycle()

                recognizer.process(
                    InputImage.fromBitmap(cropped, 0)
                )
                    .addOnSuccessListener { result ->
                        val detected = extractNicknames(result, width, height)
                        val before = collectedNames.size
                        detected.forEach { collectedNames.add(it) }

                        // Keep names found in earlier frames: the in-game roster
                        // is visible only briefly and OCR may see different rows
                        // on consecutive frames.
                        val names = collectedNames.toList().take(14)
                        val joined = names.joinToString("|")

                        if (names.isNotEmpty() && (joined != lastText || collectedNames.size > before)) {
                            lastText = joined
                            sendBroadcast(
                                Intent(ACTION_OCR_RESULT)
                                    .setPackage(packageName)
                                    .putStringArrayListExtra(EXTRA_NAMES, ArrayList(names))
                            )
                        }
                    }
                    .addOnCompleteListener {
                        cropped.recycle()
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
        virtualDisplay?.release()
        reader?.close()
        projection?.stop()
        recognizer.close()
        worker.quitSafely()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}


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
import com.paddle.ocr.PaddleOCR
import com.paddle.ocr.PaddleOCRConfig
import com.paddle.ocr.EngineConfig
import com.paddle.ocr.util.OpenCVUtils
import kotlinx.coroutines.runBlocking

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
        const val ACTION_OCR_CAPTURE_STARTED = "com.blitzwr.monitor.OCR_CAPTURE_STARTED"
        const val ACTION_OCR_NEW_ROSTER = "com.blitzwr.monitor.OCR_NEW_ROSTER"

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
    // Per-row voting prevents one bad OCR frame from poisoning a player's name.
    private val leftVotes = Array(7) { mutableMapOf<String, Int>() }
    private val rightVotes = Array(7) { mutableMapOf<String, Int>() }
    private var processing = false
    private var lastFrameAt = 0L
    private var lastDiagnosticAt = 0L
    @Volatile private var rosterCaptured = false
    @Volatile private var captureNoticeSent = false
    private var firstRosterHitAt = 0L
    private var lastCapturedRosterFingerprint = ""
    @Volatile private var paused = false
    private val pauseReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            paused = intent?.getBooleanExtra(EXTRA_PAUSED, false) ?: false
        }
    }

    @Volatile private var paddleOcr: PaddleOCR? = null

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



    private fun startCapture() {
        val metrics = DisplayMetrics()

        @Suppress("DEPRECATION")
        (getSystemService(WINDOW_SERVICE) as WindowManager)
            .defaultDisplay.getRealMetrics(metrics)

        // MediaProjection must use the currently rotated display dimensions.
        // On some Android devices getRealMetrics() still reports the natural
        // portrait dimensions while the game is already in landscape.
        val display = (getSystemService(WINDOW_SERVICE) as WindowManager).defaultDisplay
        @Suppress("DEPRECATION")
        val rotation = display.rotation
        var width = metrics.widthPixels
        var height = metrics.heightPixels
        if ((rotation == android.view.Surface.ROTATION_90 ||
             rotation == android.view.Surface.ROTATION_270) && width < height) {
            val swap = width
            width = height
            height = swap
        }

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

            if (processing || now - lastFrameAt < 350L) {
                image.close()
                return@setOnImageAvailableListener
            }

            processing = true
            lastFrameAt = now
            // Use the dimensions of the actual MediaProjection frame. Android may
            // report natural-orientation metrics while the captured frame is rotated.
            // Notify the overlay once, not on every captured frame. Repeated
            // broadcasts made the table close immediately whenever it was opened.
            if (!captureNoticeSent) {
                captureNoticeSent = true
                sendBroadcast(Intent(ACTION_OCR_CAPTURE_STARTED).setPackage(packageName))
            }

            try {
                val plane = image.planes[0]
                val frameWidth = image.width
                val frameHeight = image.height
                val rowPadding =
                    plane.rowStride - plane.pixelStride * frameWidth

                val paddedBitmap = Bitmap.createBitmap(
                    frameWidth + rowPadding / plane.pixelStride,
                    frameHeight,
                    Bitmap.Config.ARGB_8888
                )
                paddedBitmap.copyPixelsFromBuffer(plane.buffer)
                val croppedFrame = Bitmap.createBitmap(paddedBitmap, 0, 0, frameWidth, frameHeight)
                paddedBitmap.recycle()

                // Some Android builds deliver a portrait-sized projection buffer
                // even while the game is landscape. Rotate that actual frame before
                // applying normalized roster regions.
                val bitmap = if (croppedFrame.width <= croppedFrame.height) {
                    val matrix = android.graphics.Matrix().apply { postRotate(90f) }
                    Bitmap.createBitmap(
                        croppedFrame, 0, 0, croppedFrame.width, croppedFrame.height,
                        matrix, true
                    ).also { croppedFrame.recycle() }
                } else croppedFrame

                val captureWidth = bitmap.width
                val captureHeight = bitmap.height
                if (now - lastDiagnosticAt >= 1500L) {
                    lastDiagnosticAt = now
                    sendBroadcast(Intent(ACTION_OCR_STATUS).setPackage(packageName)
                        .putExtra(EXTRA_STATUS, "Кадр захоплено: " + captureWidth + "×" + captureHeight + ". Шукаю список команд…"))
                }

                // PaddleOCR PP-OCRv6: one full-frame detection pass. Detected
                // text boxes are grouped into player rows by their actual geometry.
                val frameBitmap = bitmap
                val paddle = paddleOcr ?: synchronized(this@ScreenCaptureService) {
                    paddleOcr ?: runBlocking {
                        check(OpenCVUtils.init(this@ScreenCaptureService)) {
                            "OpenCV native library failed to initialize"
                        }
                        PaddleOCR.create(
                            context = this@ScreenCaptureService,
                            config = PaddleOCRConfig(
                                detThresh = 0.25f,
                                detBoxThresh = 0.45f,
                                recScoreThresh = 0.0f,
                                recBatchSize = 4
                            ),
                            engineConfig = EngineConfig(numThreads = 4),
                            detModelAssetPath = "models/det/inference.onnx",
                            recModelAssetPath = "models/rec/inference.onnx",
                            recConfigAssetPath = "models/rec/inference.yml"
                        )
                    }.also { paddleOcr = it }
                }

                val ocrResult = runBlocking { paddle.recognize(frameBitmap) }
                val normalizedWidth = frameBitmap.width.toFloat()
                val normalizedHeight = frameBitmap.height.toFloat()
                // Only treat a frame as the pre-battle roster when both team headers are visible.
                // This avoids harvesting HUD text from an already-running battle.
                val fullOcrText = ocrResult.results.joinToString(" ") { it.text }
                    .uppercase(java.util.Locale.ROOT)
                val rosterScreenDetected =
                    (fullOcrText.contains("СОЮЗНИК") || fullOcrText.contains("ALLIES")) &&
                    (fullOcrText.contains("СУПРОТИВНИК") || fullOcrText.contains("ENEMIES"))
                val knownTankNames = TankCatalog.names(this@ScreenCaptureService)

                data class DetectedText(val x: Float, val y: Float, val text: String, val confidence: Float)
                val detected = ocrResult.results.mapNotNull { item ->
                    val pts = item.box.points
                    if (pts.isEmpty() || item.text.isBlank()) null
                    else DetectedText(
                        x = pts.map { it.x }.average().toFloat() / normalizedWidth,
                        y = pts.map { it.y }.average().toFloat() / normalizedHeight,
                        text = item.text.trim(),
                        confidence = item.confidence
                    )
                }.filter { it.y in 0.25f..0.78f }
                frameBitmap.recycle()

                val leftFrame = Array(7) { mutableMapOf<String, Int>() }
                val rightFrame = Array(7) { mutableMapOf<String, Int>() }
                val diagnostics = mutableListOf<String>()

                fun collectSide(side: String, minX: Float, maxX: Float,
                                target: Array<MutableMap<String, Int>>) {
                    val words = detected.filter { it.x in minX..maxX }
                        .sortedWith(compareBy<DetectedText> { it.y }.thenBy { it.x })
                    val rows = mutableListOf<MutableList<DetectedText>>()
                    for (word in words) {
                        val row = rows.firstOrNull { existing ->
                            kotlin.math.abs(existing.map { it.y }.average().toFloat() - word.y) < 0.020f
                        }
                        if (row == null) rows.add(mutableListOf(word)) else row.add(word)
                    }
                    rows.sortBy { row -> row.map { it.y }.average() }
                    rows.take(7).forEachIndexed { index, row ->
                        val raw = row.sortedBy { it.x }.joinToString(" ") { it.text }
                        val parsed = NicknameRowParser.parse(raw, knownTankNames)
                        // On the loading roster, the name column can be separated from
                        // the tank label. Accept a clean nickname token even when no tank
                        // catalogue entry is present in the same OCR row.
                        val cleanRaw = Regex("\\[[^\\]]{1,20}]").replace(raw, " ")
                            .replace(Regex("[^A-Za-z0-9_.\\- ]"), " ")
                        val fallbackNickname = cleanRaw.split(Regex("\\s+"))
                            .filter { it.matches(NICK_PATTERN) && it.any(Char::isLetter) }
                            .maxByOrNull { it.length }
                        val nickname = parsed?.nickname ?: fallbackNickname
                        if (nickname != null && nickname.matches(NICK_PATTERN)) {
                            val key = nickname.lowercase()
                            target[index][key] = (target[index][key] ?: 0) + 1
                            diagnostics.add("$side${index + 1}: $raw => $nickname")
                        } else if (raw.isNotBlank()) {
                            diagnostics.add("$side${index + 1}: $raw => skip")
                        }
                    }
                }

                // Match the actual pre-battle roster rows on the S22+ landscape capture.
                // Player names sit below the header; exclude the centre and side HUD.
                collectSide("L", 0.105f, 0.365f, leftFrame)
                collectSide("R", 0.720f, 0.935f, rightFrame)

                fun mergeFrameVotes(source: Array<MutableMap<String, Int>>,
                                    target: Array<MutableMap<String, Int>>) {
                    source.forEachIndexed { row, values ->
                        values.forEach { (name, count) ->
                            target[row][name] = (target[row][name] ?: 0) + count
                        }
                    }
                }
                val leftVisibleRows = leftFrame.count { it.isNotEmpty() }
                val rightVisibleRows = rightFrame.count { it.isNotEmpty() }
                val rosterGeometryValid = leftVisibleRows >= 5 && rightVisibleRows >= 5
                fun frameFingerprint(rows: Array<MutableMap<String, Int>>): String =
                    rows.map { row -> row.maxByOrNull { it.value }?.key ?: "_" }.joinToString(",")

                val currentFingerprint = frameFingerprint(leftFrame) + "|" + frameFingerprint(rightFrame)
                if (rosterCaptured && rosterGeometryValid && currentFingerprint != lastCapturedRosterFingerprint) {
                    rosterCaptured = false
                    firstRosterHitAt = 0L
                    leftVotes.forEach { it.clear() }
                    rightVotes.forEach { it.clear() }
                    leftCollectedNames.clear()
                    rightCollectedNames.clear()
                    sendBroadcast(Intent(ACTION_OCR_NEW_ROSTER).setPackage(packageName))
                }
                if (!rosterCaptured && rosterGeometryValid) {
                    mergeFrameVotes(leftFrame, leftVotes)
                    mergeFrameVotes(rightFrame, rightVotes)
                }
                fun stable(votes: Array<MutableMap<String, Int>>): List<String> =
                    votes.mapNotNull { row ->
                        row.entries.filter { it.value >= 2 }.maxByOrNull { it.value }?.key
                    }
                val leftNames = stable(leftVotes)
                val rightNames = stable(rightVotes)
                val frameNow = android.os.SystemClock.elapsedRealtime()
                if (frameNow - lastDiagnosticAt >= 700L) {
                    lastDiagnosticAt = frameNow
                    val status = buildString {
                        append("PaddleOCR PP-OCRv6: L ${leftNames.size}/7, R ${rightNames.size}/7\\n")
                        append("Экран команд: ${if (rosterScreenDetected) "ДА" else "нет"}; ")
                        append("Кадр: ${normalizedWidth.toInt()}x${normalizedHeight.toInt()}; ")
                        append("детекций=${ocrResult.lineCount}; время=${ocrResult.totalTimeMs}ms\\n")
                        append("RAW: ").append(ocrResult.results.take(20).joinToString(" | ") { it.text }.take(220)).append("\\n")
                        append("Строки команд:\\n")
                        append(diagnostics.take(14).joinToString("\\n"))
                    }
                    sendBroadcast(Intent(ACTION_OCR_STATUS).setPackage(packageName)
                        .putExtra(EXTRA_STATUS, status))
                }

                leftCollectedNames.clear()
                leftCollectedNames.addAll(leftNames.take(7))
                rightCollectedNames.clear()
                rightCollectedNames.addAll(rightNames.take(7))
                val total = leftCollectedNames.size + rightCollectedNames.size
                val bothTeamsPresent = leftCollectedNames.size >= 5 && rightCollectedNames.size >= 5
                if (bothTeamsPresent && firstRosterHitAt == 0L) firstRosterHitAt = frameNow
                if (!bothTeamsPresent) firstRosterHitAt = 0L
                val elapsed = if (firstRosterHitAt == 0L) 0L else frameNow - firstRosterHitAt
                if (!rosterCaptured && bothTeamsPresent && total >= 10 && (total >= 12 || elapsed >= 1500L)) {
                    lastCapturedRosterFingerprint = frameFingerprint(leftFrame) + "|" + frameFingerprint(rightFrame)
                    rosterCaptured = true
                    val snapshot = (leftCollectedNames.toList() + rightCollectedNames.toList())
                        .distinctBy { it.lowercase() }.take(14)
                    sendBroadcast(Intent(ACTION_OCR_RESULT).setPackage(packageName)
                        .putStringArrayListExtra(EXTRA_NAMES, ArrayList(snapshot)))
                }
            } catch (e: Exception) {
                val now = android.os.SystemClock.elapsedRealtime()
                if (now - lastDiagnosticAt >= 1000L) {
                    lastDiagnosticAt = now
                    sendBroadcast(Intent(ACTION_OCR_STATUS).setPackage(packageName)
                        .putExtra(EXTRA_STATUS, "PaddleOCR error: ${e.javaClass.simpleName}: ${e.message}"))
                }
            } finally {
                processing = false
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
        paddleOcr?.let { ocr -> runBlocking { ocr.release() } }
        worker.quitSafely()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}

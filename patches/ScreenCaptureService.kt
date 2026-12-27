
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

                // Two layouts are used by WoT Blitz:
                // 1) loading roster centered vertically; 2) pre-battle countdown roster in the top corners.
                // Coordinates are normalized to the captured frame, so resolution/density do not matter.
                data class TeamCrop(val bitmap: Bitmap, val side: String, val layout: String)
                fun crop(nx1: Float, ny1: Float, nx2: Float, ny2: Float, side: String, layout: String): TeamCrop {
                    val x1 = (captureWidth * nx1).toInt().coerceIn(0, captureWidth - 1)
                    val y1 = (captureHeight * ny1).toInt().coerceIn(0, captureHeight - 1)
                    val x2 = (captureWidth * nx2).toInt().coerceIn(x1 + 1, captureWidth)
                    val y2 = (captureHeight * ny2).toInt().coerceIn(y1 + 1, captureHeight)
                    val part = Bitmap.createBitmap(bitmap, x1, y1, x2 - x1, y2 - y1)
                    // Keep text near ML Kit's recommended native character size.
                    // Loading roster glyphs are already ~16-20 px high; countdown
                    // glyphs are smaller, so a modest 1.5x enlargement is sufficient.
                    val scale = 1.5f
                    val scaled = Bitmap.createScaledBitmap(
                        part, (part.width * scale).toInt(), (part.height * scale).toInt(), true
                    )
                    part.recycle()
                    return TeamCrop(scaled, side, layout)
                }
                val crops = listOf(
                    // Loading roster is pinned to the TOP corners on the captured in-battle frame.
                    // Nickname-only strips calibrated from the user's 2340x1080 screenshot.
                    // Left and right strips exclude tank labels and the center of the screen.
                    crop(0.055f, 0.000f, 0.195f, 0.290f, "L", "loading"),
                    crop(0.820f, 0.000f, 0.975f, 0.290f, "R", "loading"),
                    // Countdown screen: compact roster is pinned to the top left/right.
                    crop(0.060f, 0.000f, 0.185f, 0.295f, "L", "countdown"),
                    crop(0.905f, 0.000f, 0.985f, 0.295f, "R", "countdown")
                )
                // Full-frame OCR is a control sample for MediaProjection and crop alignment.
                val fullFrame = bitmap.copy(Bitmap.Config.ARGB_8888, false)
                bitmap.recycle()

                val tasks = crops.map { recognizer.process(InputImage.fromBitmap(it.bitmap, 0)) } +
                    recognizer.process(InputImage.fromBitmap(fullFrame, 0))
                com.google.android.gms.tasks.Tasks.whenAllSuccess<Text>(tasks)
                    .addOnSuccessListener { results ->
                    val rowDiagnostics = mutableListOf<String>()
                    // Full vehicle catalogue (English/Russian/Ukrainian aliases) is bundled
                    // in the APK. It lets us split nickname, tank prefix and camouflage suffix.
                    val knownTankNames = TankCatalog.names(this@ScreenCaptureService)
                    val layoutScores = mutableMapOf("loading" to 0, "countdown" to 0)
                    val frameVotes = mutableMapOf(
                        "loadingL" to Array(7) { mutableMapOf<String, Int>() },
                        "loadingR" to Array(7) { mutableMapOf<String, Int>() },
                        "countdownL" to Array(7) { mutableMapOf<String, Int>() },
                        "countdownR" to Array(7) { mutableMapOf<String, Int>() }
                    )

                    fun addCropVotes(result: Text, cropInfo: TeamCrop) {
                        val rowHeight = (cropInfo.bitmap.height.toFloat() / 7f)
                        val key = cropInfo.layout + cropInfo.side
                        val votes = frameVotes.getValue(key)
                        for (line in result.textBlocks.flatMap { it.lines }) {
                            val box = line.boundingBox ?: continue
                            val row = (box.centerY() / rowHeight).toInt().coerceIn(0, 6)
                            val raw = line.text.trim()
                            // ML Kit exposes word-level boxes. On the countdown HUD, use
                            // only the half of each team row where the nickname is drawn;
                            // never choose a tank label from the opposite half of the line.
                            val elements = line.elements
                            val nicknameElements = if (cropInfo.layout == "countdown") {
                                elements.filter { element ->
                                    val elementBox = element.boundingBox
                                    elementBox != null && if (cropInfo.side == "L") {
                                        elementBox.centerX() <= cropInfo.bitmap.width * 0.58f
                                    } else {
                                        elementBox.centerX() >= cropInfo.bitmap.width * 0.42f
                                    }
                                }
                            } else elements
                            val nicknameText = nicknameElements.joinToString(" ") { it.text }
                            val sourceText = if (nicknameText.isBlank()) raw else nicknameText
                            val noClan = Regex("\\[[A-Za-z0-9_-]{1,12}\\]").replace(sourceText, " ")
                            val tokens = Regex("[A-Za-z0-9_.-]{3,24}")
                                .findAll(noClan).map { it.value }
                                .filter { it.any(Char::isLetter) && it.uppercase() !in IGNORED }
                                .filterNot { it.matches(Regex("(?i)^(M|T|IS|E|VK|AMX|Pz|Jg|WZ|Object|Obj|Type|Centurion|Sheridan|Elefant|Brawler)[0-9A-Za-z-]*$")) }
                                .toList()
                            // Loading crops are already the narrow nickname columns.
                            // Countdown crops are additionally restricted by word position.
                            // Prefer the full row parser: optional clan tag, nickname,
                            // tank name and optional camouflage/cosmetic suffix. A multi-token
                            // line that cannot be parsed safely is rejected rather than guessed.
                            val parsedRow = NicknameRowParser.parse(raw, knownTankNames)
                            // Never promote an arbitrary single word (tank label, HUD text,
                            // or clan fragment) to a player nickname.
                            val token = parsedRow?.nickname
                            if (token != null) {
                                val normalized = token.lowercase()
                                votes[row][normalized] = (votes[row][normalized] ?: 0) + 1
                                layoutScores[cropInfo.layout] = layoutScores.getValue(cropInfo.layout) + 1
                                rowDiagnostics.add("${cropInfo.layout}-${cropInfo.side}${row + 1}: $raw => $token")
                            } else if (raw.isNotBlank()) {
                                rowDiagnostics.add("${cropInfo.layout}-${cropInfo.side}${row + 1}: $raw => skip")
                            }
                        }
                    }

                    results.forEachIndexed { index, result ->
                        if (index < crops.size) addCropVotes(result, crops[index])
                    }
                    val fullFrameText = results.last().text

                    // Extract nicknames from the full frame using ML Kit word boxes.
                    // This avoids fixed crop row assumptions and excludes adjacent tank labels.
                    val fullLeft = Array(7) { mutableMapOf<String, Int>() }
                    val fullRight = Array(7) { mutableMapOf<String, Int>() }
                    val fullDiagnostics = mutableListOf<String>()
                    // Reconstruct roster rows from ML Kit word boxes across a wide
                    // team column. Do not assume one OCR Line equals one player row:
                    // ML Kit may split the tank, nickname and clan tag into separate lines.
                    fun addFullSide(side: String, minX: Float, maxX: Float, target: Array<MutableMap<String, Int>>) {
                        data class Word(val y: Float, val x: Float, val text: String)
                        val words = results.last().textBlocks.flatMap { it.lines }
                            .flatMap { line -> line.elements.mapNotNull { element ->
                                val b = element.boundingBox ?: return@mapNotNull null
                                val x = b.centerX().toFloat() / captureWidth.toFloat()
                                val y = b.centerY().toFloat() / captureHeight.toFloat()
                                if (y !in 0.0f..0.30f || x < minX || x > maxX) null
                                else Word(y, x, element.text.trim())
                            } }
                            .sortedWith(compareBy<Word> { it.y }.thenBy { it.x })

                        val rows = mutableListOf<MutableList<Word>>()
                        for (word in words) {
                            val row = rows.firstOrNull { existing ->
                                kotlin.math.abs(existing.map { it.y }.average().toFloat() - word.y) < 0.018f
                            }
                            if (row == null) rows.add(mutableListOf(word)) else row.add(word)
                        }
                        rows.sortBy { row -> row.map { it.y }.average() }
                        rows.forEachIndexed { index, row ->
                            val ordered = row.sortedBy { it.x }
                            val rawRow = ordered.joinToString(" ") { it.text }
                            val parsed = NicknameRowParser.parse(rawRow, knownTankNames)
                            val nickname = parsed?.nickname ?: return@forEachIndexed
                            if (!nickname.matches(NICK_PATTERN)) return@forEachIndexed
                            val key = nickname.lowercase()
                            target[index.coerceIn(0, 6)][key] =
                                (target[index.coerceIn(0, 6)][key] ?: 0) + 1
                            fullDiagnostics.add("FULL-" + side + (index + 1) + ": " +
                                rawRow.take(48) + " => " + nickname)
                        }
                    }
                    addFullSide("L", 0.045f, 0.315f, fullLeft)
                    addFullSide("R", 0.685f, 0.985f, fullRight)
                    val useFullFrame = fullLeft.count { it.isNotEmpty() } >= 4 && fullRight.count { it.isNotEmpty() } >= 4
                    val selectedLayout = if (layoutScores.getValue("countdown") > layoutScores.getValue("loading"))
                        "countdown" else "loading"
                    val leftFrame = if (useFullFrame) fullLeft else frameVotes.getValue(selectedLayout + "L")
                    val rightFrame = if (useFullFrame) fullRight else frameVotes.getValue(selectedLayout + "R")

                    // A fresh 8+ row roster after a completed battle means a new match.
                    // Keep the projection alive between battles instead of permanently
                    // disabling OCR after the first result.
                    val leftVisibleRows = leftFrame.count { it.isNotEmpty() }
                    val rightVisibleRows = rightFrame.count { it.isNotEmpty() }
                    val visibleRosterRows = leftVisibleRows + rightVisibleRows
                    // A real 7v7 roster has repeated, aligned rows on BOTH sides.
                    // Never treat isolated HUD labels, tank names or battle text as a roster.
                    val rosterGeometryValid = leftVisibleRows >= 5 && rightVisibleRows >= 5
                    fun frameFingerprint(rows: Array<MutableMap<String, Int>>): String =
                        rows.map { row -> row.maxByOrNull { it.value }?.key ?: "_" }
                            .joinToString(",")
                    val currentFingerprint = frameFingerprint(leftFrame) + "|" +
                        frameFingerprint(rightFrame)
                    // Do not mistake the still-visible roster from the same battle
                    // for a new match. Rearm only after a different full roster appears.
                    if (rosterCaptured && rosterGeometryValid &&
                        currentFingerprint != lastCapturedRosterFingerprint) {
                        rosterCaptured = false
                        firstRosterHitAt = 0L
                        leftVotes.forEach { it.clear() }
                        rightVotes.forEach { it.clear() }
                        leftCollectedNames.clear()
                        rightCollectedNames.clear()
                        sendBroadcast(Intent(ACTION_OCR_NEW_ROSTER).setPackage(packageName))
                    }

                    fun mergeFrameVotes(source: Array<MutableMap<String, Int>>, target: Array<MutableMap<String, Int>>) {
                        source.forEachIndexed { row, values ->
                            values.forEach { (name, count) -> target[row][name] = (target[row][name] ?: 0) + count }
                        }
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
                    if (frameNow - lastDiagnosticAt >= 500L) {
                        lastDiagnosticAt = frameNow
                        val status = buildString {
                            append("OCR " + (if (useFullFrame) "FULL" else selectedLayout) + ": L ${leftNames.size}/7, R ${rightNames.size}/7\n")
                            append("Кадр: ${captureWidth}x${captureHeight}; loading=${layoutScores.getValue("loading")}, countdown=${layoutScores.getValue("countdown")}\n")
                            val rawLeftIndex = if (selectedLayout == "loading") 0 else 2
                            val rawRightIndex = if (selectedLayout == "loading") 1 else 3
                            append("RAW L: ").append(results[rawLeftIndex].text.take(110).replace('\n', ' ')).append("\n")
                            append("RAW R: ").append(results[rawRightIndex].text.take(110).replace('\n', ' ')).append("\n")
                            append("FULL: ").append(fullFrameText.take(180).replace('\n', ' ')).append("\n")
                            append("Зібрано: ${leftNames.size + rightNames.size}/14\n")
                            append("FULL-ROWS:\n")
                            append(fullDiagnostics.take(14).joinToString("\n"))
                            append("\nCROP-ROWS:\n")
                            append(rowDiagnostics.take(6).joinToString("\n"))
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
                    if (!rosterCaptured && bothTeamsPresent && total >= 10 &&
                        (total >= 12 || elapsed >= 1500L)) {
                        lastCapturedRosterFingerprint = frameFingerprint(leftFrame) + "|" +
                            frameFingerprint(rightFrame)
                        rosterCaptured = true
                        val snapshot = (leftCollectedNames.toList() + rightCollectedNames.toList())
                            .distinctBy { it.lowercase() }.take(14)
                        sendBroadcast(Intent(ACTION_OCR_RESULT).setPackage(packageName)
                            .putStringArrayListExtra(EXTRA_NAMES, ArrayList(snapshot)))
                    }
                }.addOnFailureListener {
                    val now = android.os.SystemClock.elapsedRealtime()
                    if (now - lastDiagnosticAt >= 500L) {
                        lastDiagnosticAt = now
                        sendBroadcast(Intent(ACTION_OCR_STATUS)
                            .setPackage(packageName)
                            .putExtra(EXTRA_STATUS, "Помилка OCR: не вдалося прочитати колонки"))
                    }
                }.addOnCompleteListener {
                    crops.forEach { if (!it.bitmap.isRecycled) it.bitmap.recycle() }
                    if (!fullFrame.isRecycled) fullFrame.recycle()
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

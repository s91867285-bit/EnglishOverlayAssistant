package com.example.englishoverlay.ocr

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.SystemClock
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.example.englishoverlay.ai.AIService
import com.example.englishoverlay.common.AiStatus
import com.example.englishoverlay.common.AppState
import com.example.englishoverlay.memory.ChineseMatcher
import com.example.englishoverlay.memory.MatchLevel
import com.example.englishoverlay.memory.MemoryRepository
import com.example.englishoverlay.memory.RecitationDebug
import com.example.englishoverlay.memory.RecitationGate
import com.example.englishoverlay.overlay.OverlayService
import com.example.englishoverlay.speech.SpeechHub
import com.example.englishoverlay.translation.TranslationService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 屏幕捕获 + OCR 前台服务（mediaProjection 类型）。
 *
 * Android 14+ 生命周期要点（严格按顺序）：
 * 1. 先 startForeground(..., FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)；
 * 2. 再 MediaProjectionManager.getMediaProjection(resultCode, data)
 *    （授权 Intent 只能用一次，每次 start 必须来自新的用户授权）；
 * 3. createVirtualDisplay 之前必须 registerCallback；
 * 4. 投影被系统/用户停止时 onStop 回调里释放全部资源并 stopSelf。
 *
 * 帧处理：ImageReader 回调在专用 HandlerThread 上，节流 ≥1200ms，
 * OCR 进行中直接丢帧；Bitmap 降采样到宽 ≤1080 后送 ML Kit，用完即回收。
 * AI 纠错/翻译在独立协程里异步跑，绝不阻塞 OCR 帧循环；
 * 新一轮识别结果与上一轮相同时不重复触发 AI（省流量/费用）。
 * 面板展开时（[OverlayService.isPanelVisible]）暂停识别，避免把面板上的
 * 英文又识别回去形成回环；收起为悬浮球（无文字）后自动恢复。
 */
class ScreenCaptureService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var captureThread: HandlerThread? = null
    private var captureHandler: Handler? = null
    private var ocrEngine: OcrEngine? = null

    /** OCR 正在处理一帧时为 true，其余帧直接丢弃。 */
    private val ocrBusy = AtomicBoolean(false)

    @Volatile
    private var lastProcessAtMs = 0L

    /** 上一轮已处理的分段，用于去重、避免重复触发 AI。 */
    @Volatile
    private var lastSegments: List<String> = emptyList()

    /** 连续识别为空的帧数，达到 2 才清空状态，避免滚动/转场时闪烁清屏。 */
    @Volatile
    private var emptyStreak = 0

    private var aiJob: Job? = null

    /** V4 背诵辅助防重复朗读闸门。 */
    private val recitationGate = RecitationGate()

    /** 背诵模式连续无中文帧数，达到阈值后重置闸门（同句再出现可重读）。 */
    @Volatile
    private var recitationEmptyStreak = 0

    /** 当前 VirtualDisplay 的尺寸，旋转/分辨率变化时据此判断是否重建。 */
    @Volatile
    private var displayWidth = 0

    @Volatile
    private var displayHeight = 0

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            // 用户在系统通知里停止了投影，或系统回收：释放并退出。
            Log.i(TAG, "MediaProjection stopped by system/user")
            releaseCapture(stopProjection = false)
            AppState.isScanning.value = false
            stopSelf()
        }
    }

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit
        override fun onDisplayChanged(displayId: Int) {
            if (displayId != Display.DEFAULT_DISPLAY) return
            // 旋转等导致尺寸变化时在捕获线程重建 VirtualDisplay（防抖：尺寸相同则跳过）。
            captureHandler?.post { maybeRebuildVirtualDisplay() }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                releaseCapture(stopProjection = true)
                AppState.isScanning.value = false
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_START -> {
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Int.MIN_VALUE)
                val data: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(EXTRA_DATA, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(EXTRA_DATA)
                }
                if (resultCode == Int.MIN_VALUE || data == null) {
                    Log.e(TAG, "ACTION_START missing resultCode/data")
                    AppState.lastError.value = "录屏授权数据缺失，请重新授权"
                    stopSelf()
                    return START_NOT_STICKY
                }
                startCapture(resultCode, data)
            }
            else -> {
                // 无 action 的启动（如系统重启服务）没有授权数据，无法捕获，直接退出。
                Log.w(TAG, "onStartCommand without ACTION_START, stopping")
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    private fun startCapture(resultCode: Int, data: Intent) {
        // 重复启动（用户重新授权）：先释放旧投影再用新授权建新的。
        if (mediaProjection != null) releaseCapture(stopProjection = true)

        // 1) 必须先进入前台（带 mediaProjection 类型），否则 Android 14+ 会抛 SecurityException。
        createNotificationChannel()
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID, notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }

        // 2) 再取 MediaProjection。
        val manager = getSystemService(MediaProjectionManager::class.java)
        val projection = try {
            manager.getMediaProjection(resultCode, data)
        } catch (e: Exception) {
            Log.e(TAG, "getMediaProjection failed", e)
            AppState.lastError.value = "获取录屏权限失败：${e.message}"
            stopSelf()
            return
        }
        if (projection == null) {
            AppState.lastError.value = "获取录屏权限失败，请重新授权"
            stopSelf()
            return
        }
        mediaProjection = projection

        // 3) 建 VirtualDisplay 前注册回调（Android 14 起为硬性要求）。
        projection.registerCallback(projectionCallback, captureHandlerOrCreate())

        ocrEngine = OcrEngine()
        recitationGate.reset()
        recitationEmptyStreak = 0
        lastSegments = emptyList()
        emptyStreak = 0
        lastProcessAtMs = 0L

        val dm = getSystemService(DisplayManager::class.java)
        dm.registerDisplayListener(displayListener, captureHandler)

        // 4) ImageReader + VirtualDisplay。
        if (!createVirtualDisplay()) {
            AppState.lastError.value = "创建虚拟屏幕失败"
            releaseCapture(stopProjection = true)
            stopSelf()
            return
        }
        AppState.isScanning.value = true
        AppState.lastError.value = null
        Log.i(TAG, "Screen capture started ${displayWidth}x$displayHeight")
    }

    private fun captureHandlerOrCreate(): Handler {
        captureHandler?.let { return it }
        val thread = HandlerThread("screen-capture").apply { start() }
        captureThread = thread
        return Handler(thread.looper).also { captureHandler = it }
    }

    /** 按当前真实屏幕尺寸创建 ImageReader + VirtualDisplay。调用前 mediaProjection 必须就绪。 */
    private fun createVirtualDisplay(): Boolean {
        val projection = mediaProjection ?: return false
        val (width, height, densityDpi) = realDisplaySize()
        if (width <= 0 || height <= 0) return false

        val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
        reader.setOnImageAvailableListener({ r -> onImageAvailable(r) }, captureHandlerOrCreate())
        val display = try {
            projection.createVirtualDisplay(
                VIRTUAL_DISPLAY_NAME, width, height, densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                reader.surface, null, captureHandler
            )
        } catch (e: Exception) {
            Log.e(TAG, "createVirtualDisplay failed", e)
            reader.close()
            return false
        }
        if (display == null) {
            reader.close()
            return false
        }
        imageReader = reader
        virtualDisplay = display
        displayWidth = width
        displayHeight = height
        return true
    }

    /** 屏幕旋转/尺寸变化后重建 VirtualDisplay；在捕获线程执行，避免与帧回调竞态。 */
    private fun maybeRebuildVirtualDisplay() {
        if (mediaProjection == null) return
        val (width, height, _) = realDisplaySize()
        if (width == displayWidth && height == displayHeight) return
        Log.i(TAG, "Display size changed ${displayWidth}x$displayHeight -> ${width}x$height, rebuilding")
        virtualDisplay?.release()
        virtualDisplay = null
        imageReader?.close()
        imageReader = null
        if (!createVirtualDisplay()) {
            AppState.lastError.value = "屏幕旋转后重建捕获失败"
            releaseCapture(stopProjection = true)
            AppState.isScanning.value = false
            stopSelf()
        }
    }

    private fun realDisplaySize(): Triple<Int, Int, Int> {
        val wm = getSystemService(WindowManager::class.java)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.currentWindowMetrics.bounds
            Triple(bounds.width(), bounds.height(), resources.displayMetrics.densityDpi)
        } else {
            @Suppress("DEPRECATION")
            val metrics = DisplayMetrics().also { wm.defaultDisplay.getRealMetrics(it) }
            Triple(metrics.widthPixels, metrics.heightPixels, metrics.densityDpi)
        }
    }

    /** 帧回调（捕获线程）：节流、丢帧、转 Bitmap、异步 OCR。 */
    private fun onImageAvailable(reader: ImageReader) {
        val image: Image = try {
            reader.acquireLatestImage()
        } catch (e: Exception) {
            Log.w(TAG, "acquireLatestImage failed", e)
            null
        } ?: return

        try {
            val now = SystemClock.elapsedRealtime()
            val throttled = now - lastProcessAtMs < THROTTLE_MS
            // 面板展开时也持续实时识别：流水线按面板矩形排除面板自身区域，
            // 班级小管家切到下一句时屏幕变化触发新帧，自动更新面板。
            if (throttled || !ocrBusy.compareAndSet(false, true)) {
                return // finally 里关闭 image 丢弃这一帧
            }
            lastProcessAtMs = now

            val bitmap = imageToBitmap(image) ?: run {
                ocrBusy.set(false)
                return
            }
            val scaled = downsample(bitmap)
            if (scaled !== bitmap) bitmap.recycle()

            serviceScope.launch {
                try {
                    val startedAt = SystemClock.elapsedRealtime()
                    val blocks = ocrEngine?.recognizeBlocks(scaled) ?: emptyList()
                    val result = OcrPipeline.process(
                        blocks, scaled.width, scaled.height, AppState.ballNorm, AppState.panelRectNorm
                    )
                    result.elapsedMs = SystemClock.elapsedRealtime() - startedAt
                    AppState.ocrDebugResult.value = result
                    if (AppState.ocrDebugEnabled.value) {
                        // 调试开启时保留最近一帧（仅本地内存，不上传）。
                        val copy = scaled.copy(Bitmap.Config.ARGB_8888, false)
                        AppState.ocrDebugBitmap?.recycle()
                        AppState.ocrDebugBitmap = copy
                    }
                    if (AppState.recitationMode.value) {
                        // 背诵辅助：只走本地中文检索+朗读，绝不保存、不调 AI 翻译。
                        handleRecitation(blocks, scaled.width, scaled.height)
                    } else {
                        handleOcrResult(result)
                    }
                    AppState.lastOcrAtMs = SystemClock.elapsedRealtime()
                    AppState.ocrFrameSeq.value += 1
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e(TAG, "OCR failed", e)
                    AppState.lastError.value = "识别失败：${e.message}"
                } finally {
                    scaled.recycle()
                    ocrBusy.set(false)
                }
            }
        } finally {
            image.close()
        }
    }

    private fun imageToBitmap(image: Image): Bitmap? {
        val plane = image.planes.firstOrNull() ?: return null
        val buffer: ByteBuffer = plane.buffer
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        val rowPadding = rowStride - pixelStride * image.width
        if (pixelStride <= 0 || rowStride <= 0) return null
        val paddedWidth = image.width + rowPadding / pixelStride
        val padded = Bitmap.createBitmap(paddedWidth, image.height, Bitmap.Config.ARGB_8888)
        padded.copyPixelsFromBuffer(buffer)
        if (rowPadding == 0) return padded
        val cropped = Bitmap.createBitmap(padded, 0, 0, image.width, image.height)
        padded.recycle()
        return cropped
    }

    /** 降采样到宽 ≤[MAX_OCR_WIDTH]，显著降低 ML Kit 耗时，英文识别精度基本不受影响。 */
    private fun downsample(bitmap: Bitmap): Bitmap {
        if (bitmap.width <= MAX_OCR_WIDTH) return bitmap
        val scale = MAX_OCR_WIDTH.toFloat() / bitmap.width
        val targetHeight = (bitmap.height * scale).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(bitmap, MAX_OCR_WIDTH, targetHeight, true)
    }

    /**
     * V4 背诵辅助一帧：提取中文候选 → 本地记忆库分级匹配 →
     * 高置信自动朗读已存英文，中等置信等用户在面板确认，低置信不读。
     * 全程本地，不依赖 Gemini/网络；绝不写入记忆库。
     */
    private suspend fun handleRecitation(
        blocks: List<OcrTextBlock>, imageWidth: Int, imageHeight: Int
    ) {
        val startedAt = SystemClock.elapsedRealtime()
        val candidates = ChineseOcrExtractor.extract(
            blocks, imageWidth, imageHeight, AppState.ballNorm, AppState.panelRectNorm
        )
        if (candidates.isEmpty()) {
            recitationEmptyStreak++
            if (recitationEmptyStreak >= RECITATION_EMPTY_RESET) recitationGate.reset()
            AppState.recitationDebug.value = RecitationDebug(
                reason = "未识别到中文（请对准背诵页面中文）",
                elapsedMs = SystemClock.elapsedRealtime() - startedAt
            )
            return
        }
        recitationEmptyStreak = 0
        val pairs = runCatching { MemoryRepository.pairs() }.getOrElse {
            AppState.recitationDebug.value = RecitationDebug(
                recognizedChinese = candidates.first().text,
                reason = "读取记忆库失败：${it.message}",
                elapsedMs = SystemClock.elapsedRealtime() - startedAt
            )
            return
        }
        // 多个中文候选逐一匹配，取置信度最高者（页面主句优先于杂项）。
        var bestResult: com.example.englishoverlay.memory.ChineseMatchResult? = null
        var bestCandidate = candidates.first().text
        for (candidate in candidates.take(5)) {
            val result = ChineseMatcher.match(candidate.text, pairs)
            if (bestResult == null || result.confidence > bestResult.confidence) {
                bestResult = result
                bestCandidate = candidate.text
            }
            if (result.level == MatchLevel.HIGH) break
        }
        val result = bestResult ?: return
        val pair = result.best
        var spoken = false
        var pending = false
        when (result.level) {
            MatchLevel.HIGH -> {
                if (pair != null && recitationGate.shouldSpeak(bestCandidate, pair.id)) {
                    SpeechHub.init(this)
                    SpeechHub.manager.speak(pair.english)
                    recitationGate.markSpoken(bestCandidate, pair.id)
                    spoken = true
                }
            }
            MatchLevel.MEDIUM -> {
                val key = if (pair == null) "" else
                    pair.id.toString() + ":" + ChineseMatcher.normalize(bestCandidate)
                pending = pair != null && key != AppState.recitationConfirmedKey
            }
            MatchLevel.NONE -> {
                // 切到无匹配新中文：重置闸门，之后回到已读句可再读。
                recitationGate.reset()
            }
        }
        AppState.recitationDebug.value = RecitationDebug(
            recognizedChinese = result.cleanedChinese.ifBlank { bestCandidate },
            matchedChinese = pair?.chinese ?: "",
            selectedEnglish = if (result.level == MatchLevel.NONE) "" else pair?.english ?: "",
            confidence = result.confidence,
            level = result.level,
            method = result.method,
            reason = result.reason,
            spoken = spoken,
            elapsedMs = SystemClock.elapsedRealtime() - startedAt,
            pendingConfirm = pending,
            matchedItemId = pair?.id ?: -1L
        )
    }

    /**
     * 流水线结果写 AppState，并异步触发 AI 纠错/翻译（不阻塞帧循环）。
     * 原始 OCR 与候选分开保存；AI 只接收已筛选候选 segments。
     */
    private fun handleOcrResult(result: OcrPipelineResult) {
        AppState.rawOcrText.value = result.rawText
        val segments = result.segments

        if (segments.isEmpty()) {
            emptyStreak++
            if (emptyStreak >= (if (OverlayService.isPanelVisible) EMPTY_CLEAR_THRESHOLD_PANEL else EMPTY_CLEAR_THRESHOLD) && lastSegments.isNotEmpty()) {
                lastSegments = emptyList()
                aiJob?.cancel()
                AppState.segments.value = emptyList()
                AppState.correctedText.value = ""
                AppState.translationText.value = ""
                AppState.aiStatus.value = AiStatus.IDLE
            }
            return
        }
        emptyStreak = 0

        if (normalizeSegments(segments) == normalizeSegments(lastSegments)) return // 内容没变（忽略标点/大小写抖动），不重复翻译、不闪烁
        lastSegments = segments
        AppState.segments.value = segments
        // 新内容到来，先清掉旧的纠错/翻译，避免面板显示错位。
        AppState.correctedText.value = ""
        AppState.translationText.value = ""

        triggerTranslation(segments)
    }

    private fun normalizeSegments(segments: List<String>): String =
        segments.joinToString(" ").lowercase().replace(Regex("[^a-z0-9 ]"), " ")
            .replace(Regex("\\s+"), " ").trim()

    private fun triggerTranslation(segments: List<String>) {
        aiJob?.cancel()
        val aiEnabled = runCatching { AIService.config().enabled }.getOrDefault(false)
        AppState.aiStatus.value = when {
            !aiEnabled -> AiStatus.DISABLED
            !hasNetwork() -> AiStatus.WAITING_NETWORK
            else -> AiStatus.ANALYZING
        }
        aiJob = serviceScope.launch {
            try {
                val result = TranslationService.process(segments)
                // 期间屏幕内容又变了则丢弃过期结果。
                if (AppState.segments.value != segments) return@launch
                AppState.correctedText.value = result.corrected
                AppState.translationText.value = result.translation
                AppState.ocrDebugResult.value?.afterAiText = result.corrected
                AppState.aiStatus.value = when {
                    !aiEnabled -> AiStatus.DISABLED
                    result.translation.isNotBlank() || result.corrected.isNotBlank() -> AiStatus.DONE
                    else -> AiStatus.FAILED
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "TranslationService.process failed", e)
                if (AppState.segments.value == segments) {
                    AppState.aiStatus.value = AiStatus.FAILED
                    AppState.lastError.value = "翻译处理失败：${e.message}"
                }
            }
        }
    }

    private fun hasNetwork(): Boolean {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return false
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    /** 释放捕获相关全部资源（不含协程作用域，onDestroy 再取消）。可重复调用。 */
    private fun releaseCapture(stopProjection: Boolean) {
        aiJob?.cancel()
        aiJob = null
        runCatching {
            getSystemService(DisplayManager::class.java)
                .unregisterDisplayListener(displayListener)
        }
        virtualDisplay?.release()
        virtualDisplay = null
        imageReader?.close()
        imageReader = null
        mediaProjection?.let { projection ->
            runCatching { projection.unregisterCallback(projectionCallback) }
            if (stopProjection) runCatching { projection.stop() }
        }
        mediaProjection = null
        ocrEngine?.close()
        ocrEngine = null
        ocrBusy.set(false)
        displayWidth = 0
        displayHeight = 0
    }

    override fun onDestroy() {
        releaseCapture(stopProjection = true)
        AppState.isScanning.value = false
        serviceScope.cancel()
        captureThread?.quitSafely()
        captureThread = null
        captureHandler = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        super.onDestroy()
    }

    // ---- 常驻通知 ----

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID, "屏幕识别", NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "英语悬浮助手屏幕识别运行状态"
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        // 用类名引用 MainActivity，避免 ocr 包对 app 包的编译期耦合。
        val openIntent = Intent().setClassName(packageName, "$packageName.app.MainActivity")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val openPending = PendingIntent.getActivity(
            this, 0, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = Intent(this, ScreenCaptureService::class.java).setAction(ACTION_STOP)
        val stopPending = PendingIntent.getService(
            this, 1, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle("英语悬浮助手正在识别屏幕")
            .setContentText("点按打开应用；展开面板时自动暂停识别")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openPending)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "停止识别", stopPending)
            .build()
    }

    companion object {
        private const val TAG = "ScreenCaptureService"
        private const val CHANNEL_ID = "screen_capture"
        private const val NOTIFICATION_ID = 1001
        private const val VIRTUAL_DISPLAY_NAME = "EnglishOverlayCapture"

        /** 帧节流下限：两次 OCR 至少间隔 1400ms（面板展开实时识别约 1.5~2 秒一帧）。 */
        private const val THROTTLE_MS = 1400L

        /** OCR 输入最大宽度。 */
        private const val MAX_OCR_WIDTH = 1080

        /** 连续多少帧无英文才清空已识别内容。 */
        private const val EMPTY_CLEAR_THRESHOLD = 2
        /** 面板展开实时识别时多等几帧空结果再清空，避免切句过渡帧闪烁。 */
        private const val EMPTY_CLEAR_THRESHOLD_PANEL = 4

        /** 背诵模式连续无中文帧数达到此值重置防重复闸门。 */
        private const val RECITATION_EMPTY_RESET = 3

        const val ACTION_START = "com.example.englishoverlay.action.START_CAPTURE"
        const val ACTION_STOP = "com.example.englishoverlay.action.STOP_CAPTURE"
        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_DATA = "extra_data"

        /** 以用户刚授权的录屏结果启动前台捕获服务。 */
        fun start(ctx: Context, resultCode: Int, data: Intent) {
            val intent = Intent(ctx, ScreenCaptureService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_RESULT_CODE, resultCode)
                putExtra(EXTRA_DATA, data)
            }
            ContextCompat.startForegroundService(ctx, intent)
        }

        fun stop(ctx: Context) {
            val intent = Intent(ctx, ScreenCaptureService::class.java).setAction(ACTION_STOP)
            // 服务可能已不在运行；startService 在后台受限时兜底 stopService。
            runCatching { ctx.startService(intent) }
                .onFailure { ctx.stopService(Intent(ctx, ScreenCaptureService::class.java)) }
        }
    }
}

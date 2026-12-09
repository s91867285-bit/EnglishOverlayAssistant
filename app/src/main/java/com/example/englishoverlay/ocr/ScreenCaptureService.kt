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
 *
 * V4.1 隐藏截帧：面板展开时不再只靠排除面板矩形（被面板盖住的英文/
 * 背诵中文会漏识别）。收到一帧先丢弃并请求悬浮窗把面板 alpha 设为 0，
 * 等沉降时间后微移触发一帧无面板的干净画面，截到该帧转 Bitmap 后
 * 立即恢复面板再 OCR；干净帧不做面板矩形排除。英文与背诵中文同理。
 * 看门狗保证超时必恢复面板、清状态，下一周期重试，不死锁不停滞。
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

    // ---- V4.1 隐藏截帧状态（捕获线程读写，volatile 供释放/看门狗跨线程看）----
    /** 已请求隐藏面板、正等沉降后的干净帧。 */
    @Volatile
    private var pendingHiddenCapture = false

    /** 干净帧最早可接受时刻（隐藏请求时刻 + 沉降 + 余量），之前的帧可能仍含面板。 */
    @Volatile
    private var hiddenCaptureReadyAtMs = 0L

    /** 隐藏截帧代次，看门狗只处理自己那一代，避免误恢复新一轮。 */
    @Volatile
    private var hiddenCaptureGeneration = 0

    private var hiddenCaptureWatchdog: Runnable? = null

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

    /**
     * 帧回调（捕获线程）：节流、丢帧、转 Bitmap、异步 OCR。
     *
     * 面板展开时走隐藏截帧两段式：
     * 1) 第一帧（含面板）丢弃，请求悬浮窗 alpha=0 隐藏面板；
     * 2) 沉降期内的帧丢弃（可能仍含面板，悬浮窗沉降后微移会再触发一帧）；
     * 3) 沉降后第一帧为干净帧：转 Bitmap 后立即恢复面板，OCR 不排除面板区域。
     * 看门狗超时恢复面板并清状态，实时周期下一轮重试，绝不卡在隐藏态。
     */
    private fun onImageAvailable(reader: ImageReader) {
        val image: Image = try {
            reader.acquireLatestImage()
        } catch (e: Exception) {
            Log.w(TAG, "acquireLatestImage failed", e)
            null
        } ?: return

        try {
            val now = SystemClock.elapsedRealtime()

            if (pendingHiddenCapture) {
                if (now < hiddenCaptureReadyAtMs) {
                    return // 沉降期：这一帧可能仍含面板，丢弃等微移触发的干净帧
                }
                // 沉降后的干净帧：先占 OCR 槽位，再截取并恢复面板。
                if (!ocrBusy.compareAndSet(false, true)) {
                    finishHiddenCapture(restorePanel = true)
                    return
                }
                lastProcessAtMs = now
                val bitmap = imageToBitmap(image)
                // Bitmap 已复制完成，立刻恢复面板，隐藏时长最短；OCR 在后台跑。
                finishHiddenCapture(restorePanel = true)
                if (bitmap == null) {
                    ocrBusy.set(false)
                    return
                }
                launchOcr(bitmap, cleanFrame = true)
                return
            }

            if (ocrBusy.get()) {
                return // OCR 忙：丢帧且不消费手动强制标记，等下一帧
            }
            val force = forceNextCapture.getAndSet(false)
            if (!force && now - lastProcessAtMs < THROTTLE_MS) {
                return // 节流：finally 里关闭 image 丢弃这一帧
            }

            if (OverlayService.isPanelVisible) {
                // 面板展开：不识别含面板的帧，先隐藏面板等干净帧。
                // 隐藏失败（面板刚收起等竞态）则退回普通帧 + 矩形排除兜底。
                if (OverlayService.hidePanelForCapture()) {
                    pendingHiddenCapture = true
                    hiddenCaptureReadyAtMs =
                        now + OverlayService.CAPTURE_HIDE_SETTLE_MS + HIDE_READY_MARGIN_MS
                    lastProcessAtMs = now
                    scheduleHiddenCaptureWatchdog()
                    return
                }
            }

            if (!ocrBusy.compareAndSet(false, true)) return
            lastProcessAtMs = now
            val bitmap = imageToBitmap(image) ?: run {
                ocrBusy.set(false)
                return
            }
            launchOcr(bitmap, cleanFrame = false)
        } finally {
            image.close()
        }
    }

    /** 看门狗：干净帧迟迟不来（如画面冻结）时恢复面板、清状态，下一周期重试。 */
    private fun scheduleHiddenCaptureWatchdog() {
        hiddenCaptureWatchdog?.let { captureHandler?.removeCallbacks(it) }
        val generation = ++hiddenCaptureGeneration
        val watchdog = Runnable {
            if (pendingHiddenCapture && generation == hiddenCaptureGeneration) {
                Log.w(TAG, "Hidden capture timed out, restoring panel")
                finishHiddenCapture(restorePanel = true)
                // 允许下一帧立即重试，不被节流挡住造成停滞。
                lastProcessAtMs = 0L
            }
        }
        hiddenCaptureWatchdog = watchdog
        captureHandler?.postDelayed(watchdog, HIDDEN_CAPTURE_TIMEOUT_MS)
    }

    /** 结束一轮隐藏截帧：清状态、撤看门狗、按需恢复面板（幂等）。 */
    private fun finishHiddenCapture(restorePanel: Boolean) {
        pendingHiddenCapture = false
        hiddenCaptureGeneration++
        hiddenCaptureWatchdog?.let { captureHandler?.removeCallbacks(it) }
        hiddenCaptureWatchdog = null
        if (restorePanel) OverlayService.restorePanelAfterCapture()
    }

    /**
     * 把已截取的 Bitmap 降采样后异步 OCR。
     * [cleanFrame]=true 表示截帧时面板已隐藏：不排除面板矩形，
     * 被面板盖住的英文/背诵中文照常识别；false 时矩形排除兜底。
     */
    private fun launchOcr(bitmap: Bitmap, cleanFrame: Boolean) {
        val scaled = downsample(bitmap)
        if (scaled !== bitmap) bitmap.recycle()
        val panelRect = if (cleanFrame) null else AppState.panelRectNorm
        serviceScope.launch {
            try {
                val startedAt = SystemClock.elapsedRealtime()
                val blocks = ocrEngine?.recognizeBlocks(scaled) ?: emptyList()
                val result = OcrPipeline.process(
                    blocks, scaled.width, scaled.height, AppState.ballNorm, panelRect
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
                    handleRecitation(blocks, scaled.width, scaled.height, panelRect)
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
        blocks: List<OcrTextBlock>, imageWidth: Int, imageHeight: Int,
        panelRect: FloatArray?
    ) {
        val startedAt = SystemClock.elapsedRealtime()
        val candidates = ChineseOcrExtractor.extract(
            blocks, imageWidth, imageHeight, AppState.ballNorm, panelRect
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
        // 若正处隐藏截帧中途被停止，先恢复面板，绝不把面板留在 alpha=0。
        if (pendingHiddenCapture) finishHiddenCapture(restorePanel = true)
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
            .setContentText("点按打开应用；展开面板时实时识别（截帧瞬间短暂隐藏面板）")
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

        /** 隐藏请求到可接受干净帧的额外余量（主线程贴 alpha + 合成延迟）。 */
        private const val HIDE_READY_MARGIN_MS = 40L

        /** 隐藏截帧看门狗：超时恢复面板并允许下一帧重试。 */
        private const val HIDDEN_CAPTURE_TIMEOUT_MS = 900L

        /** 手动 ↻ 重新识别：下一帧绕过节流（仍走隐藏截帧）。 */
        private val forceNextCapture = AtomicBoolean(false)

        /** 面板 ↻ 点击时调用：让紧接着触发的那一帧不被节流丢弃。 */
        fun requestForceCapture() {
            forceNextCapture.set(true)
        }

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

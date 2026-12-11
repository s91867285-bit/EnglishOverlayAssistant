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
import com.example.englishoverlay.common.AppSettings
import com.example.englishoverlay.common.AppState
import com.example.englishoverlay.memory.ChineseMatcher
import com.example.englishoverlay.memory.MatchLevel
import com.example.englishoverlay.memory.MemoryRepository
import com.example.englishoverlay.memory.RecitationDebug
import com.example.englishoverlay.memory.RecitationGate
import com.example.englishoverlay.overlay.OverlayService
import com.example.englishoverlay.overlay.OverlayTileService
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
 * 帧处理：ImageReader 回调在专用 HandlerThread 上，节流按设置「识别间隔」
 * （AppSettings.ocrIntervalMs，0.8–4.0 秒，默认 1.4 秒），
 * OCR 进行中直接丢帧；Bitmap 降采样到宽 ≤1080 后送 ML Kit，用完即回收。
 * AI 纠错/翻译在独立协程里异步跑，绝不阻塞 OCR 帧循环；
 * 新一轮识别结果与上一轮相同时不重复触发 AI（省流量/费用）。
 *
 * V4.2 防闪烁截帧：默认面板可见截屏 + 面板矩形排除，绝不隐藏面板
 * （V4.1 每约 1.8 秒隐藏一次造成真机反复闪烁）。只有手动 ↻、或可见
 * 截屏找不到目标内容（英文模式无英文/背诵模式无中文，疑似被面板
 * 盖住）时才隐藏截一帧干净画面，且限频 ≥5 秒、拖动面板期间及拖动
 * 结束后 1 秒内禁止、连续无目标隐藏至多 2 次后停手（展开/拖动/切
 * 模式后重置）；隐藏沉降压到约 2 帧，截到 Bitmap 立即恢复。可见
 * 截屏已识别到内容时绝不隐藏。干净帧不做面板矩形排除，被盖住的
 * 英文/背诵中文照常识别。看门狗保证超时必恢复面板。
 *
 * V4.2 授权撤销：MediaProjection.Callback.onStop（系统录屏抢占等）
 * 幂等清理——停截屏/实时识别、置 AppState.captureRevoked、收起面板
 * 保留悬浮球（点击重新授权）、同步磁贴，绝不留僵尸悬浮窗。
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

    // ---- V4.2 隐藏截帧限频/兜底状态 ----
    /** 上次发起隐藏截帧时刻（限频基准）。 */
    @Volatile
    private var lastHiddenCaptureAtMs = 0L

    /** 可见截屏无目标、等待下一帧隐藏兜底。 */
    @Volatile
    private var needHiddenFallback = false

    /** 上次干净帧是否找到目标（true=内容疑似在面板下，可见空帧不清屏）。 */
    @Volatile
    private var lastHiddenHadTarget = false

    /** 连续干净帧无目标次数，达到上限停手防反复闪烁。 */
    @Volatile
    private var hiddenNoTargetStreak = 0

    /** 定时触发帧（限频到期/干净帧后复查可见区）的 Runnable，防重复排程。 */
    private var scheduledTrigger: Runnable? = null

    /** onStop 幂等闸门：重复回调只清理一次；每次 startCapture 重置。 */
    private val projectionStopHandled = AtomicBoolean(false)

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
            // 系统录屏抢占/用户停止/系统回收（回调在捕获线程）。
            // 幂等：重复 onStop 只清理一次，绝不留僵尸悬浮窗。
            if (!projectionStopHandled.compareAndSet(false, true)) return
            Log.i(TAG, "MediaProjection stopped by system/user")
            releaseCapture(stopProjection = false)
            AppState.captureRevoked.value = true
            AppState.isScanning.value = false
            AppState.lastError.value = "录屏授权已被系统停止，点悬浮球重新授权"
            // 收起面板、保留悬浮球并提示；磁贴状态同步为未启动。
            OverlayService.onCaptureRevoked()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                OverlayTileService.requestUpdate(this@ScreenCaptureService)
            }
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
        // V7.9 防闪退：启动/停止任一步异常只停服务报错，绝不拖垮进程。
        return try {
            handleStartCommand(intent)
        } catch (e: Exception) {
            Log.e(TAG, "onStartCommand failed", e)
            AppState.isScanning.value = false
            AppState.lastError.value = "屏幕识别启动失败，请重试"
            runCatching { releaseCapture(stopProjection = true) }
            stopSelf()
            START_NOT_STICKY
        }
    }

    private fun handleStartCommand(intent: Intent?): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                // notifyRevoked=false 为主动关闭（关悬浮窗/磁贴关/主界面停），
                // 不弹撤销提示；通知栏「停止识别」默认 true，保留悬浮球待重新授权。
                val notifyRevoked = intent.getBooleanExtra(EXTRA_NOTIFY_REVOKED, true)
                projectionStopHandled.set(true) // 主动停止后 onStop 不再重复清理
                releaseCapture(stopProjection = true)
                if (notifyRevoked) AppState.captureRevoked.value = true
                AppState.isScanning.value = false
                if (notifyRevoked) {
                    AppState.lastError.value = "识别已停止，点悬浮球重新授权"
                    OverlayService.onCaptureRevoked()
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    OverlayTileService.requestUpdate(this)
                }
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
        try {
            startCaptureInternal(resultCode, data)
        } catch (e: Exception) {
            // startForeground SecurityException（vivo 后台限制/类型权限）、
            // registerCallback、OcrEngine 初始化等任一失败都走这里：
            // 清理 + 报错 + 停服务，不闪退（V7.9 启动闪退主修复）。
            Log.e(TAG, "startCapture failed", e)
            AppState.isScanning.value = false
            AppState.lastError.value = "屏幕识别启动失败，请重试"
            runCatching { releaseCapture(stopProjection = true) }
            stopSelf()
        }
    }

    private fun startCaptureInternal(resultCode: Int, data: Intent) {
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
        projectionStopHandled.set(false)
        resetHiddenFallbackState(clearRateLimit = true)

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
        AppState.captureRevoked.value = false
        AppState.lastError.value = null
        instance = this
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
     * V4.2 防闪烁门控：默认面板可见截屏 + 矩形排除，绝不隐藏。
     * 仅当手动 ↻（forceHiddenCapture）或可见截屏无目标已置
     * [needHiddenFallback] 时才隐藏截帧，且须过限频（≥5 秒，手动
     * 除外）与拖动守卫（拖动中/拖动结束后 1 秒内禁止，手动仅禁
     * 拖动中）。隐藏两段式：丢弃含面板帧并请求 alpha=0 → 沉降约
     * 2 帧后微移触发干净帧 → 转 Bitmap 立即恢复面板再 OCR。
     * 看门狗超时恢复面板并清状态，绝不卡在隐藏态。
     */
    private fun onImageAvailable(reader: ImageReader) {
        val image: Image = try {
            reader.acquireLatestImage()
        } catch (e: Exception) {
            Log.w(TAG, "acquireLatestImage failed", e)
            null
        } ?: return

        // 是否已把帧交给 launchOcr（其协程 finally 负责复位 ocrBusy）；
        // 未交出却异常时在 catch 里复位，绝不卡死在 ocrBusy=true。
        var ocrLaunched = false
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
                ocrLaunched = launchOcr(bitmap, cleanFrame = true)
                return
            }

            // 隐私/耗电：面板收起只剩悬浮球时，普通模式暂停 OCR 与 AI
            // （不识别、不上传）；记忆/背诵模式保持原行为（收起也要继续
            // 识别切句/自动朗读）。展开面板后下一帧自动恢复。
            if (!OverlayService.isPanelVisible &&
                !AppState.memoryMode.value && !AppState.recitationMode.value
            ) {
                return
            }

            if (ocrBusy.get()) {
                return // OCR 忙：丢帧且不消费手动/兜底标记，等下一帧
            }

            val manualHidden = forceHiddenCapture.get()
            val fallbackHidden = needHiddenFallback
            val panelVisible = OverlayService.isPanelVisible
            val dragBlocked = OverlayService.isPanelDragging ||
                (OverlayService.lastPanelDragEndAtMs > 0 &&
                    now - OverlayService.lastPanelDragEndAtMs < DRAG_HIDE_GUARD_MS)
            val rateBlocked = lastHiddenCaptureAtMs > 0 &&
                now - lastHiddenCaptureAtMs < HIDDEN_CAPTURE_MIN_INTERVAL_MS
            // 本帧是否走隐藏截帧：手动绕过限频与拖动后守卫（仅禁拖动中，
            // 点按钮时本就不在拖动）；兜底必须同时过限频与拖动守卫。
            val wantHidden = panelVisible && when {
                manualHidden -> !OverlayService.isPanelDragging
                fallbackHidden -> !dragBlocked && !rateBlocked
                else -> false
            }
            // 节流：间隔真接线到设置「识别间隔」（每帧读最新值，改动立即
            // 生效）；手动/可立即执行的兜底帧绕过节流，避免等到下一周期。
            val bypassThrottle = forceNextCapture.get() || wantHidden
            val throttleMs = AppSettings.current.ocrIntervalMs.toLong()
            if (!bypassThrottle && now - lastProcessAtMs < throttleMs) {
                return // 节流：finally 里关闭 image 丢弃这一帧
            }

            if (wantHidden) {
                // 隐藏失败（面板刚收起等竞态）则退回普通帧 + 矩形排除兜底。
                if (OverlayService.hidePanelForCapture()) {
                    forceNextCapture.set(false)
                    forceHiddenCapture.set(false)
                    needHiddenFallback = false
                    cancelScheduledTrigger()
                    lastHiddenCaptureAtMs = now
                    pendingHiddenCapture = true
                    hiddenCaptureReadyAtMs =
                        now + OverlayService.CAPTURE_HIDE_SETTLE_MS + HIDE_READY_MARGIN_MS
                    lastProcessAtMs = now
                    scheduleHiddenCaptureWatchdog()
                    return
                }
                // 隐藏没成功：清手动标记按可见帧处理，兜底标记保留待重试。
                forceHiddenCapture.set(false)
            }

            // 默认路径：面板可见截屏（矩形排除在 launchOcr 内处理），不闪烁。
            forceNextCapture.set(false)
            if (!panelVisible) forceHiddenCapture.set(false)
            if (!ocrBusy.compareAndSet(false, true)) return
            lastProcessAtMs = now
            val bitmap = imageToBitmap(image) ?: run {
                ocrBusy.set(false)
                return
            }
            ocrLaunched = launchOcr(bitmap, cleanFrame = false)
        } catch (e: Exception) {
            // 帧回调任何异常都不能崩服务或卡死 ocrBusy；下一帧继续。
            Log.e(TAG, "onImageAvailable failed", e)
            if (!ocrLaunched) ocrBusy.set(false)
            if (pendingHiddenCapture) finishHiddenCapture(restorePanel = true)
        } finally {
            runCatching { image.close() }
        }
    }

    /**
     * 一帧 OCR 完成后的目标判定，驱动隐藏兜底状态机（任意线程可调）：
     * - 可见帧有目标：绝不隐藏，清兜底与连空计数。
     * - 可见帧无目标：疑似被面板盖住，置兜底标记并排程触发帧
     *   （限频未到则等到期；连续干净帧无目标已达上限则停手）。
     * - 干净帧有目标：内容在面板下，5 秒后先复查可见区（面板可能
     *   已被拖开），可见仍无目标才再隐藏，跟踪切句。
     * - 干净帧无目标：连空计数+1，未达上限 5 秒后复查，达上限停手，
     *   直到展开/拖动/切模式重置，避免无内容页面反复闪烁。
     */
    private fun onOcrTargetResult(cleanFrame: Boolean, hadTarget: Boolean) {
        if (!OverlayService.isPanelVisible) {
            needHiddenFallback = false
            cancelScheduledTrigger()
            return
        }
        if (hadTarget) {
            hiddenNoTargetStreak = 0
            if (cleanFrame) {
                lastHiddenHadTarget = true
                needHiddenFallback = false
                scheduleCaptureTrigger(HIDDEN_CAPTURE_MIN_INTERVAL_MS)
            } else {
                needHiddenFallback = false
                cancelScheduledTrigger()
            }
            return
        }
        if (cleanFrame) {
            lastHiddenHadTarget = false
            hiddenNoTargetStreak++
            needHiddenFallback = false
            if (hiddenNoTargetStreak < MAX_HIDDEN_NO_TARGET_STREAK) {
                scheduleCaptureTrigger(HIDDEN_CAPTURE_MIN_INTERVAL_MS)
            } else {
                cancelScheduledTrigger()
                Log.i(TAG, "Hidden fallback paused after $hiddenNoTargetStreak empty clean frames")
            }
            return
        }
        // 可见帧无目标。
        if (hiddenNoTargetStreak >= MAX_HIDDEN_NO_TARGET_STREAK && !lastHiddenHadTarget) {
            needHiddenFallback = false
            return // 已确认面板下也无内容，停手防闪烁；状态变化后重置
        }
        needHiddenFallback = true
        val now = SystemClock.elapsedRealtime()
        val rateWaitMs = if (lastHiddenCaptureAtMs > 0) {
            (lastHiddenCaptureAtMs + HIDDEN_CAPTURE_MIN_INTERVAL_MS - now).coerceAtLeast(0)
        } else {
            0L
        }
        // 限频已过：尽快微移触发下一帧走隐藏；未过：到期再触发。
        scheduleCaptureTrigger(if (rateWaitMs > 0) rateWaitMs else FALLBACK_TRIGGER_DELAY_MS)
    }

    /** 排程一次面板微移触发帧（去重：新排程覆盖旧排程）。 */
    private fun scheduleCaptureTrigger(delayMs: Long) {
        val handler = captureHandler ?: return
        scheduledTrigger?.let { handler.removeCallbacks(it) }
        val trigger = Runnable {
            scheduledTrigger = null
            if (!OverlayService.isPanelVisible || AppState.captureRevoked.value) {
                return@Runnable
            }
            if (OverlayService.isPanelDragging) {
                // 拖动中不触发，等拖动守卫过后再试。
                scheduleCaptureTrigger(DRAG_HIDE_GUARD_MS)
                return@Runnable
            }
            OverlayService.requestCaptureNudge()
        }
        scheduledTrigger = trigger
        handler.postDelayed(trigger, delayMs)
    }

    private fun cancelScheduledTrigger() {
        scheduledTrigger?.let { captureHandler?.removeCallbacks(it) }
        scheduledTrigger = null
    }

    /** 重置隐藏兜底状态（展开/拖动结束/切模式/重新授权时）。 */
    private fun resetHiddenFallbackState(clearRateLimit: Boolean) {
        needHiddenFallback = false
        lastHiddenHadTarget = false
        hiddenNoTargetStreak = 0
        if (clearRateLimit) lastHiddenCaptureAtMs = 0L
        cancelScheduledTrigger()
    }

    /** 看门狗：干净帧迟迟不来（如画面冻结）时恢复面板、清状态，下一周期重试。 */
    private fun scheduleHiddenCaptureWatchdog() {
        hiddenCaptureWatchdog?.let { captureHandler?.removeCallbacks(it) }
        val generation = ++hiddenCaptureGeneration
        val watchdog = Runnable {
            if (pendingHiddenCapture && generation == hiddenCaptureGeneration) {
                Log.w(TAG, "Hidden capture timed out, restoring panel")
                finishHiddenCapture(restorePanel = true)
                // 超时按一次无目标干净帧计，防止反复隐藏闪烁；不被节流挡住。
                lastProcessAtMs = 0L
                onOcrTargetResult(cleanFrame = true, hadTarget = false)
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
     *
     * @return true=已交给 OCR 协程（其 finally 复位 ocrBusy 并回收 Bitmap）；
     * false=降采样等前置步骤失败，已在此复位 ocrBusy 并回收，调用方勿再处理。
     */
    private fun launchOcr(bitmap: Bitmap, cleanFrame: Boolean): Boolean {
        val scaled = try {
            downsample(bitmap)
        } catch (e: Exception) {
            Log.e(TAG, "downsample failed", e)
            runCatching { bitmap.recycle() }
            ocrBusy.set(false)
            return false
        }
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
                val recitation = AppState.recitationMode.value
                val hadTarget: Boolean
                if (recitation) {
                    // 背诵辅助：只走本地中文检索+朗读，绝不保存、不调 AI 翻译。
                    hadTarget = handleRecitation(
                        blocks, scaled.width, scaled.height, panelRect, cleanFrame
                    )
                } else {
                    hadTarget = result.segments.isNotEmpty()
                    handleOcrResult(
                        result, cleanFrame, blocks, scaled.width, scaled.height, panelRect
                    )
                }
                // 模式在 OCR 期间被切换则本帧判定作废，下一帧按新模式重判。
                if (AppState.recitationMode.value == recitation) {
                    onOcrTargetResult(cleanFrame, hadTarget)
                } else {
                    resetHiddenFallbackState(clearRateLimit = true)
                }
                AppState.lastOcrAtMs = SystemClock.elapsedRealtime()
                AppState.ocrFrameSeq.value += 1
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "OCR failed", e)
                AppState.lastError.value = "识别失败：${e.message}"
            } finally {
                runCatching { scaled.recycle() }
                ocrBusy.set(false)
            }
        }
        return true
    }

    /**
     * Image 平面转 Bitmap：严格校验尺寸/pixelStride/rowStride/buffer 长度，
     * 任何异常返回 null（调用方复位 ocrBusy），绝不崩帧回调。
     */
    private fun imageToBitmap(image: Image): Bitmap? {
        var padded: Bitmap? = null
        return try {
            val width = image.width
            val height = image.height
            if (width <= 0 || height <= 0) return null
            val plane = image.planes.firstOrNull() ?: return null
            val buffer: ByteBuffer = plane.buffer ?: return null
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            // RGBA_8888 每像素 4 字节；stride 异常（过小/负数）直接放弃本帧。
            if (pixelStride <= 0 || pixelStride > 8) return null
            if (rowStride < pixelStride * width) return null
            val rowPadding = rowStride - pixelStride * width
            if (rowPadding % pixelStride != 0) return null
            // buffer 必须足够容纳最后一行像素（最后一行可无 padding）。
            val needed = rowStride.toLong() * (height - 1) + pixelStride.toLong() * width
            if (buffer.remaining().toLong() < needed) return null
            val paddedWidth = width + rowPadding / pixelStride
            if (paddedWidth <= 0 || paddedWidth > width + 4096) return null
            val bmp = Bitmap.createBitmap(paddedWidth, height, Bitmap.Config.ARGB_8888)
            padded = bmp
            bmp.copyPixelsFromBuffer(buffer)
            if (rowPadding == 0) {
                padded = null // 所有权移交调用方
                return bmp
            }
            val cropped = Bitmap.createBitmap(bmp, 0, 0, width, height)
            bmp.recycle()
            padded = null
            cropped
        } catch (e: Exception) {
            Log.e(TAG, "imageToBitmap failed", e)
            runCatching { padded?.recycle() }
            null
        }
    }

    /** 降采样到宽 ≤[MAX_OCR_WIDTH]，显著降低 ML Kit 耗时，英文识别精度基本不受影响。 */
    private fun downsample(bitmap: Bitmap): Bitmap {
        if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) return bitmap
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
    /** 返回本帧是否识别到中文目标（驱动隐藏兜底状态机）。 */
    private suspend fun handleRecitation(
        blocks: List<OcrTextBlock>, imageWidth: Int, imageHeight: Int,
        panelRect: FloatArray?, cleanFrame: Boolean
    ): Boolean {
        val startedAt = SystemClock.elapsedRealtime()
        val candidates = ChineseOcrExtractor.extract(
            blocks, imageWidth, imageHeight, AppState.ballNorm, panelRect
        )
        if (candidates.isEmpty()) {
            // 可见帧无中文但上次干净帧有：中文在面板下，不清面板显示、
            // 不重置防重复闸门，等限频干净帧复查切句。
            if (!cleanFrame && lastHiddenHadTarget) return false
            recitationEmptyStreak++
            if (recitationEmptyStreak >= RECITATION_EMPTY_RESET) recitationGate.reset()
            AppState.recitationDebug.value = RecitationDebug(
                reason = "未识别到中文（请对准背诵页面中文）",
                elapsedMs = SystemClock.elapsedRealtime() - startedAt
            )
            return false
        }
        recitationEmptyStreak = 0
        // 不用 runCatching：协程取消（CancellationException）必须重抛。
        val pairs = try {
            MemoryRepository.pairs()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppState.recitationDebug.value = RecitationDebug(
                recognizedChinese = candidates.first().text,
                reason = "读取记忆库失败：${e.message}",
                elapsedMs = SystemClock.elapsedRealtime() - startedAt
            )
            return true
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
        val result = bestResult ?: return true
        val pair = result.best
        var spoken = false
        var pending = false
        when (result.level) {
            MatchLevel.HIGH -> {
                if (pair != null && recitationGate.shouldSpeak(bestCandidate, pair.id)) {
                    SpeechHub.init(this)
                    val speech = SpeechHub.managerOrNull
                    if (speech != null) {
                        speech.speak(pair.english)
                        recitationGate.markSpoken(bestCandidate, pair.id)
                        spoken = true
                    }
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
            matchedChinese = result.matchedChineseText.ifBlank { pair?.chinese ?: "" },
            selectedEnglish = if (result.level == MatchLevel.NONE) "" else pair?.english ?: "",
            confidence = result.confidence,
            level = result.level,
            method = result.method,
            reason = result.reason,
            spoken = spoken,
            elapsedMs = SystemClock.elapsedRealtime() - startedAt,
            pendingConfirm = pending,
            matchedItemId = pair?.id ?: -1L,
            matchedSource = result.matchedSource
        )
        return true
    }

    /**
     * 流水线结果写 AppState，并异步触发 AI 纠错/翻译（不阻塞帧循环）。
     * 原始 OCR 与候选分开保存；AI 只接收已筛选候选 segments。
     */
    private fun handleOcrResult(
        result: OcrPipelineResult, cleanFrame: Boolean,
        blocks: List<OcrTextBlock>, imageWidth: Int, imageHeight: Int,
        panelRect: FloatArray?
    ) {
        AppState.rawOcrText.value = result.rawText
        val segments = result.segments
        // V4.3 同帧提取页面中文（排除 UI 词/面板/状态栏），记忆配对首选；
        // 与英文同帧更新，避免切句后中文还停在上一句造成错配。
        val pageChinese = ChineseOcrExtractor.extract(
            blocks, imageWidth, imageHeight, AppState.ballNorm, panelRect
        ).firstOrNull()?.text.orEmpty()

        if (segments.isEmpty()) {
            // 可见帧无英文但上次干净帧有：英文在面板下，保留面板显示，
            // 不计入清屏连空，等限频干净帧复查切句，避免显示闪烁清掉。
            if (!cleanFrame && lastHiddenHadTarget) return
            if (pageChinese.isNotEmpty()) AppState.pageChineseText.value = pageChinese
            emptyStreak++
            if (emptyStreak >= (if (OverlayService.isPanelVisible) EMPTY_CLEAR_THRESHOLD_PANEL else EMPTY_CLEAR_THRESHOLD) && lastSegments.isNotEmpty()) {
                lastSegments = emptyList()
                aiJob?.cancel()
                AppState.segments.value = emptyList()
                AppState.correctedText.value = ""
                AppState.translationText.value = ""
                AppState.pageChineseText.value = ""
                AppState.aiStatus.value = AiStatus.IDLE
            }
            return
        }
        emptyStreak = 0

        if (normalizeSegments(segments) == normalizeSegments(lastSegments)) {
            // 英文没变但页面中文可能刚识别到，补上供配对（不重复翻译）。
            if (pageChinese.isNotEmpty()) AppState.pageChineseText.value = pageChinese
            return
        }
        lastSegments = segments
        AppState.segments.value = segments
        AppState.pageChineseText.value = pageChinese
        // 新内容到来，先清掉旧的纠错/翻译，避免面板显示错位。
        AppState.correctedText.value = ""
        AppState.translationText.value = ""

        triggerTranslation(segments)
    }

    private fun normalizeSegments(segments: List<String>): String =
        segments.joinToString(" ").lowercase().replace(NON_ALNUM_REGEX, " ")
            .replace(WHITESPACE_REGEX, " ").trim()

    private fun triggerTranslation(segments: List<String>) {
        // OCR 期间面板已收起且非记忆/背诵模式：不触发 AI（隐私/耗电），
        // 展开后下一帧识别到新内容会重新触发。
        if (!OverlayService.isPanelVisible &&
            !AppState.memoryMode.value && !AppState.recitationMode.value
        ) {
            return
        }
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
                    // 只有真 AI 结果算完成；本地粗译兜底不算（防空/粗中文入库）。
                    result.aiUsed && result.translation.isNotBlank() -> AiStatus.DONE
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
        cancelScheduledTrigger()
        needHiddenFallback = false
        forceNextCapture.set(false)
        forceHiddenCapture.set(false)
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
        if (instance === this) instance = null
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
            .setContentText("点按打开应用；展开面板时实时识别")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openPending)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "停止识别", stopPending)
            .build()
    }

    companion object {
        private val NON_ALNUM_REGEX = Regex("[^a-z0-9 ]")
        private val WHITESPACE_REGEX = Regex("\\s+")
        private const val TAG = "ScreenCaptureService"
        private const val CHANNEL_ID = "screen_capture"
        private const val NOTIFICATION_ID = 1001
        private const val VIRTUAL_DISPLAY_NAME = "EnglishOverlayCapture"

        /** OCR 输入最大宽度。 */
        private const val MAX_OCR_WIDTH = 1080

        /** 连续多少帧无英文才清空已识别内容。 */
        private const val EMPTY_CLEAR_THRESHOLD = 2
        /** 面板展开实时识别时多等几帧空结果再清空，避免切句过渡帧闪烁。 */
        private const val EMPTY_CLEAR_THRESHOLD_PANEL = 4

        /** 背诵模式连续无中文帧数达到此值重置防重复闸门。 */
        private const val RECITATION_EMPTY_RESET = 3

        /** 隐藏请求到可接受干净帧的额外余量（主线程贴 alpha + 合成延迟，约 1 帧）。 */
        private const val HIDE_READY_MARGIN_MS = 17L

        /** V4.2 隐藏截帧限频：两次兜底隐藏至少间隔 5 秒（手动 ↻ 除外）。 */
        private const val HIDDEN_CAPTURE_MIN_INTERVAL_MS = 5000L

        /** 拖动面板结束后禁止隐藏截帧的守卫时长。 */
        private const val DRAG_HIDE_GUARD_MS = 1000L

        /** 连续干净帧无目标达到此数后停手，直到展开/拖动/切模式重置。 */
        private const val MAX_HIDDEN_NO_TARGET_STREAK = 2

        /** 可见无目标且限频已过时，微移触发隐藏帧前的短延迟。 */
        private const val FALLBACK_TRIGGER_DELAY_MS = 60L

        /** 隐藏截帧看门狗：超时恢复面板并允许下一帧重试。 */
        private const val HIDDEN_CAPTURE_TIMEOUT_MS = 900L

        /** 手动 ↻ 重新识别：下一帧绕过节流。 */
        private val forceNextCapture = AtomicBoolean(false)

        /** 手动 ↻ 允许这一次隐藏截帧（绕过限频，盖住也能识别）。 */
        private val forceHiddenCapture = AtomicBoolean(false)

        /** 当前运行实例（面板展开/拖动/收起时重置兜底状态用）。 */
        @Volatile
        private var instance: ScreenCaptureService? = null

        /** 面板 ↻ 点击时调用：下一帧绕过节流并走一次隐藏截帧。 */
        fun requestForceCapture() {
            forceNextCapture.set(true)
            forceHiddenCapture.set(true)
        }

        /** 面板展开/拖动结束/切模式：重置连空计数并允许一次隐藏兜底检查。 */
        fun onPanelExpandedOrMoved() {
            instance?.resetHiddenFallbackState(clearRateLimit = true)
        }

        /** 面板收起：取消兜底排程，不再隐藏截帧；普通模式同时取消在途 AI。 */
        fun onPanelCollapsed() {
            val svc = instance ?: return
            svc.resetHiddenFallbackState(clearRateLimit = false)
            if (!AppState.memoryMode.value && !AppState.recitationMode.value) {
                svc.aiJob?.cancel()
                svc.aiJob = null
            }
        }

        const val ACTION_START = "com.example.englishoverlay.action.START_CAPTURE"
        const val ACTION_STOP = "com.example.englishoverlay.action.STOP_CAPTURE"
        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_DATA = "extra_data"
        const val EXTRA_NOTIFY_REVOKED = "extra_notify_revoked"

        /** 以用户刚授权的录屏结果启动前台捕获服务。 */
        fun start(ctx: Context, resultCode: Int, data: Intent) {
            val intent = Intent(ctx, ScreenCaptureService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_RESULT_CODE, resultCode)
                putExtra(EXTRA_DATA, data)
            }
            ContextCompat.startForegroundService(ctx, intent)
        }

        /**
         * 停止捕获。[notifyRevoked]=true（默认，通知栏停止等）保留悬浮球
         * 并提示重新授权；主动关闭全套时传 false，不弹撤销提示。
         */
        fun stop(ctx: Context, notifyRevoked: Boolean = true) {
            val intent = Intent(ctx, ScreenCaptureService::class.java)
                .setAction(ACTION_STOP)
                .putExtra(EXTRA_NOTIFY_REVOKED, notifyRevoked)
            // 服务可能已不在运行；startService 在后台受限时兜底 stopService。
            runCatching { ctx.startService(intent) }
                .onFailure { ctx.stopService(Intent(ctx, ScreenCaptureService::class.java)) }
        }
    }
}

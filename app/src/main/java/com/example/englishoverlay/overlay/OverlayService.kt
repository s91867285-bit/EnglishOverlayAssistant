package com.example.englishoverlay.overlay

import android.animation.ValueAnimator
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.AttributeSet
import android.text.method.ScrollingMovementMethod
import android.util.Log
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import com.example.englishoverlay.R
import com.example.englishoverlay.app.CaptureAuthActivity
import com.example.englishoverlay.common.AiStatus
import com.example.englishoverlay.common.AppState
import com.example.englishoverlay.memory.ChineseMatcher
import com.example.englishoverlay.memory.MatchLevel
import com.example.englishoverlay.ai.AIService
import com.example.englishoverlay.memory.MemoryRepository
import com.example.englishoverlay.memory.SavePairing
import com.example.englishoverlay.translation.TranslationService
import com.example.englishoverlay.ocr.ScreenCaptureService
import com.example.englishoverlay.speech.SpeechHub
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.abs
import kotlin.math.min

/**
 * 悬浮球 + 展开面板。
 *
 * 记忆模式状态机（严格按 SPEC）：
 * - 普通：[开始记忆 / 朗读(暂停/继续) / 收起 / 关闭]
 * - 记忆中：[结束记忆 / 朗读并记忆 / 收起 / 关闭]
 * 进入记忆后朗读按钮立即变「朗读并记忆」；只有点它才保存到当前 session。
 * V4.3：页面中文优先配对、AI 翻译作别名；中文未就绪绝不存空中文——
 * AI 可用则等待翻译回来自动保存，未启用/超时明确不保存。
 * 结束记忆关闭 session。开始/结束记忆本身不保存任何内容。
 *
 * 面板展开期间持续实时识别（V4.2 防闪烁）：默认面板可见截屏 + 面板
 * 矩形排除，绝不隐藏面板；只有手动 ↻、或可见截屏找不到目标内容
 * （疑似被面板盖住）时才限频短暂隐藏截一帧干净画面（见
 * [hidePanelForCapture]，捕获服务负责限频/拖动守卫）。班级小管家切句
 * 触发新帧自动更新；另有约 1.8 秒周期兜底触发，内容未变化不重复
 * 翻译。收起/关闭停止实时触发。录屏授权被系统撤销时收起面板、保留
 * 悬浮球，点击悬浮球走透明跳板重新授权，不留僵尸面板。
 */
class OverlayService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val mainHandler = Handler(Looper.getMainLooper())

    private lateinit var windowManager: WindowManager
    private var ballView: View? = null
    private var panelView: View? = null
    private var ballParams: WindowManager.LayoutParams? = null
    private var panelParams: WindowManager.LayoutParams? = null

    // 面板控件
    private var tvEnglish: TextView? = null
    private var tvTranslation: TextView? = null
    private var tvAiStatus: TextView? = null
    private var btnPlay: Button? = null
    private var btnReRecognize: Button? = null
    private var btnMemory: Button? = null
    private var btnRecitation: Button? = null
    private var btnCollapse: Button? = null
    private var btnClose: Button? = null
    private var capsuleBar: GlassCapsuleBar? = null

    // 悬浮球控件
    private var ballCore: View? = null
    private var ringInner: View? = null
    private var ringOuter: View? = null

    private var panelBorder: GlassPanelDrawable? = null
    private var ballGlass: LiquidGlassBallDrawable? = null
    private var sheenAnimator: ValueAnimator? = null
    private var highlightAnimator: ValueAnimator? = null
    private var scanAnimator: ValueAnimator? = null
    private var successRestore: Runnable? = null

    /** 记忆 session 的串行操作链（开始/结束/保存排队执行，避免竞态）。 */
    private var memoryJob: Job? = null
    private var closing = false

    /** 防重复保存：同一文本 2 秒内只存一次（朗读照常）。 */
    private var lastSavedText: String? = null
    private var lastSavedAtMs = 0L

    /** V4.3 正在等待翻译/保存中的英文（按钮显示等待状态，防重复点存）。 */
    private var savingText: String? = null
    private var savingWaitingAi = false

    /** 首次 segments 发射不闪绿（那是旧状态回放，不是新识别成功）。 */
    private var firstSegmentsEmission = true

    // ---- 截帧前隐藏面板（V4.1）----
    /** 当前是否正为截一帧干净画面而把面板 alpha 设为 0。 */
    @Volatile
    private var hiddenForCapture = false

    /** 展开/收起/关闭时自增；隐藏/恢复只认同一代，避免与收起动画打架。 */
    @Volatile
    private var panelGeneration = 0

    /** 隐藏后微移方向（交替 ±1px 触发一帧，净位移至多 1px）。 */
    private var captureNudgeDirection = 1

    private var captureNudgeRunnable: Runnable? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        if (!Settings.canDrawOverlays(this)) {
            Log.e(TAG, "No overlay permission")
            AppState.lastError.value = "未授予悬浮窗权限"
            stopSelf()
            return
        }
        SpeechHub.init(this) // 幂等，Application 已 init 时无效果
        windowManager = getSystemService(WindowManager::class.java)
        createBall()
        createPanel()
        observeState()
        instance = this
        AppState.overlayRunning.value = true
        if (pendingExpandPanel) {
            // 磁贴/重新授权后要求直接展开（服务刚建好时兑现）。
            pendingExpandPanel = false
            mainHandler.post { if (!AppState.captureRevoked.value) expandPanel() }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            OverlayTileService.requestUpdate(this)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int =
        START_NOT_STICKY

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // 旋转后把球/面板钳回屏幕内，面板宽度按新屏宽重算。
        ballView?.let { view ->
            ballParams?.let { p ->
                p.x = p.x.coerceIn(0, (screenWidth() - view.width).coerceAtLeast(0))
                p.y = p.y.coerceIn(0, (screenHeight() - view.height).coerceAtLeast(0))
                safeUpdateLayout(view, p)
            }
        }
        panelView?.let { view ->
            panelParams?.let { p ->
                p.width = panelWidth()
                p.x = p.x.coerceIn(0, (screenWidth() - p.width).coerceAtLeast(0))
                p.y = p.y.coerceIn(0, (screenHeight() - dp(190)).coerceAtLeast(0))
                safeUpdateLayout(view, p)
            }
        }
        if (isPanelVisible) publishPanelRect()
    }

    override fun onDestroy() {
        isPanelVisible = false
        isPanelDragging = false
        lastPanelDragEndAtMs = 0L
        panelGeneration++
        hiddenForCapture = false
        captureNudgeRunnable?.let { mainHandler.removeCallbacks(it) }
        captureNudgeRunnable = null
        if (instance === this) instance = null
        AppState.overlayRunning.value = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            OverlayTileService.requestUpdate(this)
        }
        stopRealtimeRecognize()
        AppState.panelRectNorm = null
        scanAnimator?.cancel()
        sheenAnimator?.cancel()
        highlightAnimator?.cancel()
        successRestore?.let { mainHandler.removeCallbacks(it) }
        runCatching { SpeechHub.manager.stop() }
        ballView?.let { runCatching { windowManager.removeView(it) } }
        panelView?.let { runCatching { windowManager.removeView(it) } }
        ballView = null
        panelView = null
        AppState.ballNorm = null
        scope.cancel()
        super.onDestroy()
    }

    // ---------------- 窗口创建 ----------------

    private fun overlayType(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

    private fun baseParams(width: Int, height: Int): WindowManager.LayoutParams =
        WindowManager.LayoutParams(
            width, height, overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP or Gravity.START }

    private fun createBall() {
        val view = LayoutInflater.from(this).inflate(R.layout.layout_overlay_ball, null)
        ballCore = view.findViewById(R.id.vBallCore)
        ringInner = view.findViewById(R.id.vRingInner)
        ringOuter = view.findViewById(R.id.vRingOuter)
        ballGlass = LiquidGlassBallDrawable()
        ballCore?.background = ballGlass
        // 静态高光层由液态玻璃 drawable 动态绘制，隐藏旧的固定高光。
        view.findViewById<View>(R.id.vBallHighlight).visibility = View.GONE
        ringInner?.background = ringDrawable()
        ringOuter?.background = ringDrawable()
        view.findViewById<ImageView>(R.id.ivBallIcon).setImageDrawable(WaveBarsDrawable(dp(26)))

        val params = baseParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT
        ).apply {
            x = screenWidth() - dp(76)
            y = dp(180)
        }
        attachDrag(
            view, params, onClick = { onBallClicked() },
            onPress = { pressed -> onBallPress(pressed) },
            onDragVelocity = { vx, vy -> onBallDragVelocity(vx, vy) }
        )
        ballView = view
        ballParams = params
        windowManager.addView(view, params)
        publishBallNorm()
    }

    private fun createPanel() {
        val view = LayoutInflater.from(this).inflate(R.layout.layout_overlay_panel, null)
        tvEnglish = view.findViewById(R.id.tvEnglish)
        tvTranslation = view.findViewById(R.id.tvTranslation)
        tvAiStatus = view.findViewById(R.id.tvAiStatus)
        btnPlay = view.findViewById(R.id.btnPlay)
        btnReRecognize = view.findViewById(R.id.btnReRecognize)
        btnMemory = view.findViewById(R.id.btnMemory)
        btnRecitation = view.findViewById(R.id.btnRecitation)
        btnCollapse = view.findViewById(R.id.btnCollapse)
        btnClose = view.findViewById(R.id.btnClose)
        capsuleBar = view.findViewById(R.id.capsuleBar)

        panelBorder = GlassPanelDrawable(cornerRadiusPx = dp(22).toFloat(), strokePx = dp(1).toFloat())
        view.elevation = dp(16).toFloat()
        view.background = panelBorder
        // 状态 chip 背景由布局 bg_glass_chip 提供。

        listOf(tvEnglish, tvTranslation).forEach { tv ->
            tv?.movementMethod = ScrollingMovementMethod()
            tv?.isVerticalScrollBarEnabled = true
        }

        btnPlay?.setOnClickListener { onPlayClicked() }
        btnReRecognize?.setOnClickListener { forceReRecognize() }
        btnMemory?.setOnClickListener { onMemoryClicked() }
        btnRecitation?.setOnClickListener { onRecitationClicked() }
        btnCollapse?.setOnClickListener { collapsePanel() }
        btnClose?.setOnClickListener { closeOverlay() }
        // 连体椭圆胶囊：按钮透明、无独立背景/按压动画，玻璃底与滑动高光
        // 全部由 GlassCapsuleBar 绘制；触摸由胶囊统一处理（按下滑动、
        // 松手触发停留按钮），点击仍走各按钮 OnClickListener（performClick）。
        listOf(btnPlay, btnReRecognize, btnMemory, btnRecitation, btnCollapse, btnClose).forEach { btn ->
            btn?.let {
                it.background = null
                it.stateListAnimator = null
                it.elevation = 0f
            }
        }
        refreshPlayButton()
        refreshMemoryButton()
        refreshRecitationButton()

        val params = baseParams(panelWidth(), WindowManager.LayoutParams.WRAP_CONTENT).apply {
            // V4.1 矮胖型：宽约占屏 82%、总高压缩，初始靠左下（避开中央录音区）；
            // 可任意拖动不吸附。默认可见截屏+矩形排除；无目标时限频隐藏截帧兜底。
            x = dp(4)
            // V4.3 初始再靠下：尽量不盖班级小管家中央录音键/「点击录音」，
            // 仍可任意拖动不吸附。
            y = (screenHeight() * 0.70f).toInt()
                .coerceAtMost((screenHeight() - dp(200)).coerceAtLeast(0))
            // 不使用 FLAG_BLUR_BEHIND：部分机型会把模糊扩散到整屏并阻挡背景触摸。
            // 窗口只占面板自身区域 + FLAG_NOT_TOUCH_MODAL（见 baseParams），
            // 背景保持清晰且可正常触屏；玻璃感由面板内半透明渐变/高光模拟。
            dimAmount = 0f
        }
        // 整个面板非按钮区域可拖动（标题栏/英文/翻译/空白区），按钮点击不受影响。
        attachPanelDrag(view, params)
        view.visibility = View.GONE
        panelView = view
        panelParams = params
        windowManager.addView(view, params)
    }

    // ---------------- 状态观察 ----------------

    private fun observeState() {
        scope.launch {
            AppState.segments.collect { segments ->
                refreshTexts()
                if (firstSegmentsEmission) {
                    firstSegmentsEmission = false
                } else if (segments.isNotEmpty()) {
                    flashBallSuccess()
                }
            }
        }
        scope.launch {
            AppState.correctedText.collect { refreshTexts() }
        }
        scope.launch {
            AppState.translationText.collect { refreshTexts() }
        }
        scope.launch {
            AppState.pageChineseText.collect { refreshTexts() }
        }
        scope.launch {
            AppState.aiStatus.collect { status ->
                if (!AppState.recitationMode.value) tvAiStatus?.text = aiStatusText(status)
            }
        }
        scope.launch {
            AppState.memoryMode.collect {
                refreshMemoryButton()
                refreshPlayButton()
            }
        }
        scope.launch {
            AppState.recitationMode.collect {
                refreshRecitationButton()
                refreshPlayButton()
                refreshTexts()
            }
        }
        scope.launch {
            AppState.recitationDebug.collect { if (AppState.recitationMode.value) refreshTexts() }
        }
        scope.launch {
            AppState.isScanning.collect { scanning ->
                if (scanning) startScanAnimation() else stopScanAnimation()
            }
        }
        scope.launch {
            SpeechHub.manager.isSpeaking.collect { refreshPlayButton() }
        }
        scope.launch {
            SpeechHub.manager.isPaused.collect { refreshPlayButton() }
        }
    }

    private fun aiStatusText(status: AiStatus): String = when (status) {
        AiStatus.IDLE -> "等待识别"
        AiStatus.ANALYZING -> "正在分析"
        AiStatus.TRANSLATING -> "正在翻译"
        AiStatus.DONE -> "已完成"
        AiStatus.WAITING_NETWORK -> "等待网络"
        AiStatus.FAILED -> "处理失败"
        AiStatus.DISABLED -> "AI 未启用"
    }

    private fun refreshTexts() {
        if (AppState.recitationMode.value) {
            val debug = AppState.recitationDebug.value
            tvEnglish?.text = when {
                debug.selectedEnglish.isNotBlank() -> debug.selectedEnglish
                debug.recognizedChinese.isNotBlank() -> "未找到对应英文"
                else -> "等待识别中文…"
            }
            tvTranslation?.text = buildString {
                if (debug.recognizedChinese.isNotBlank()) {
                    append("中文：").append(debug.recognizedChinese).append('\n')
                }
                append(debug.reason)
                if (debug.elapsedMs > 0) append(" · 检索 ").append(debug.elapsedMs).append("ms")
            }
            tvAiStatus?.text = when {
                debug.pendingConfirm -> "等待确认"
                debug.level == MatchLevel.HIGH -> "已匹配 ${(debug.confidence * 100).toInt()}%"
                debug.recognizedChinese.isNotBlank() -> "未匹配"
                else -> "背诵辅助·实时"
            }
            refreshPlayButton()
            return
        }
        val segments = AppState.segments.value
        val corrected = AppState.correctedText.value
        tvEnglish?.text = when {
            corrected.isNotBlank() -> corrected
            segments.isNotEmpty() -> segments.joinToString("\n")
            else -> "等待识别英文…"
        }
        // 页面中文优先展示（记忆配对就用它），无页面中文才显示 AI 翻译。
        val pageChinese = AppState.pageChineseText.value
        val translation = AppState.translationText.value
        tvTranslation?.text = when {
            pageChinese.isNotBlank() -> pageChinese
            translation.isNotBlank() -> translation
            else -> "暂无翻译"
        }
    }

    /** 当前可朗读/可保存的英文：优先 AI 纠错文本，否则分段拼接。 */
    private fun currentEnglishText(): String {
        val corrected = AppState.correctedText.value.trim()
        if (corrected.isNotEmpty()) return corrected
        return AppState.segments.value.joinToString(" ").trim()
    }

    // ---------------- 按钮行为 ----------------

    private fun onPlayClicked() {
        if (AppState.recitationMode.value) {
            // 中等置信候选确认朗读；已匹配则手动重读。朗读记忆库已存英文。
            val debug = AppState.recitationDebug.value
            val english = debug.selectedEnglish.trim()
            if (english.isEmpty()) {
                toast("暂无可朗读的匹配英文")
                return
            }
            SpeechHub.manager.speak(english)
            if (debug.pendingConfirm) {
                AppState.recitationConfirmedKey =
                    debug.matchedItemId.toString() + ":" +
                        ChineseMatcher.normalize(debug.recognizedChinese)
                AppState.recitationDebug.value = debug.copy(
                    pendingConfirm = false, spoken = true,
                    reason = "已确认并朗读候选英文"
                )
            }
            return
        }
        if (AppState.memoryMode.value) {
            speakAndRemember()
            return
        }
        val speech = SpeechHub.manager
        when {
            speech.isSpeaking.value -> speech.pause()
            speech.isPaused.value -> speech.resume()
            else -> {
                val text = currentEnglishText()
                if (text.isEmpty()) toast("暂无可朗读内容，先对准英文等待识别")
                else speech.speak(text)
            }
        }
    }

    /**
     * 记忆模式下唯一的保存入口：朗读立即读，保存按 V4.3 配对规则：
     * 页面中文优先、AI 翻译作别名；中文未就绪绝不存空中文——
     * AI 可用则等待翻译回来自动保存，未启用/超时明确不保存。
     */
    private fun speakAndRemember() {
        val text = currentEnglishText()
        if (text.isEmpty()) {
            toast("暂无可记忆内容，先对准英文等待识别")
            return
        }
        // 先朗读（不等保存/翻译），再处理保存。
        SpeechHub.manager.speak(text)

        if (savingText == text) {
            toast("这句正在保存中，请稍候")
            return
        }
        val now = SystemClock.elapsedRealtime()
        if (text == lastSavedText && now - lastSavedAtMs < SAVE_DEDUPE_MS) return

        // 快照点击瞬间的配对材料，之后页面切句不影响本次保存。
        val original = AppState.segments.value.joinToString(" ").ifBlank { text }
        val corrected = AppState.correctedText.value
        val pageChinese = AppState.pageChineseText.value
        val aiTranslation = if (AppState.aiStatus.value == AiStatus.DONE) {
            AppState.translationText.value
        } else {
            ""
        }
        val aiAvailable = runCatching {
            val config = AIService.config()
            config.enabled && config.apiKey.isNotBlank()
        }.getOrDefault(false)
        val plan = SavePairing.plan(pageChinese, aiTranslation, aiAvailable)

        when (plan.decision) {
            SavePairing.Decision.FAIL_NO_CHINESE -> {
                // 不产生空中文垃圾记录；不登记防重复，用户补好条件可再点。
                toast("中文未就绪，未保存：请启用 AI 翻译，或等页面中文出现后再点")
            }
            SavePairing.Decision.WAIT_FOR_AI -> {
                savingText = text
                savingWaitingAi = true
                refreshPlayButton()
                toast("等待翻译完成自动保存…")
                enqueueMemoryOp {
                    try {
                        // 直接为快照英文翻译，页面切句也不会错配。
                        val processed = withTimeoutOrNull(SAVE_WAIT_AI_MS) {
                            TranslationService.process(listOf(original))
                        }
                        val aiText = if (processed?.aiUsed == true) {
                            processed.translation
                        } else {
                            ""
                        }
                        val finalPlan = SavePairing.afterWait(aiText)
                        if (finalPlan.decision == SavePairing.Decision.SAVE_NOW) {
                            saveRecord(
                                text, original,
                                processed?.corrected?.ifBlank { corrected } ?: corrected,
                                finalPlan, aiProcessed = true
                            )
                        } else {
                            toast("中文未就绪，未保存：翻译超时或失败，请重试")
                        }
                    } finally {
                        clearSavingState(text)
                    }
                }
            }
            SavePairing.Decision.SAVE_NOW -> {
                savingText = text
                savingWaitingAi = false
                refreshPlayButton()
                enqueueMemoryOp {
                    try {
                        saveRecord(
                            text, original, corrected, plan,
                            aiProcessed = aiTranslation.isNotBlank()
                        )
                    } finally {
                        clearSavingState(text)
                    }
                }
            }
        }
    }

    private fun clearSavingState(text: String) {
        if (savingText == text) {
            savingText = null
            savingWaitingAi = false
            refreshPlayButton()
        }
    }

    /**
     * 落库一条中英文对应（中文必非空，调用方已按 SavePairing 决策）。
     * 同会话同英文同中文不重复存；页面中文先存、AI 别名后到时异步补。
     */
    private suspend fun saveRecord(
        text: String,
        original: String,
        corrected: String,
        plan: SavePairing.Plan,
        aiProcessed: Boolean
    ) {
        val sessionId = ensureSession()
        val duplicate = MemoryRepository.findDuplicate(sessionId, text, plan.chinese)
        if (duplicate != null) {
            if (plan.chineseAlias.isNotBlank() && duplicate.chineseAlias.isBlank()) {
                MemoryRepository.updateItemAlias(duplicate.id, plan.chineseAlias)
            }
            lastSavedText = text
            lastSavedAtMs = SystemClock.elapsedRealtime()
            toast("这句已在记忆库，未重复保存")
            return
        }
        val itemId = MemoryRepository.addItem(
            sessionId = sessionId,
            original = original,
            corrected = corrected,
            translation = plan.chinese,
            chineseAlias = plan.chineseAlias,
            aiProcessed = aiProcessed,
            status = STATUS_DONE
        )
        lastSavedText = text
        lastSavedAtMs = SystemClock.elapsedRealtime()
        toast(
            if (plan.chineseAlias.isNotBlank()) {
                "已保存到记忆（页面中文+AI别名）"
            } else {
                "已保存到记忆"
            }
        )
        if (plan.fetchAliasLater) {
            // 页面中文已存好；AI 别名异步补，不阻塞后续保存/结束记忆，
            // 失败不影响已存配对。
            scope.launch {
                runCatching {
                    val processed = withTimeoutOrNull(SAVE_WAIT_AI_MS) {
                        TranslationService.process(listOf(original))
                    }
                    val alias = if (processed?.aiUsed == true) {
                        processed.translation.trim()
                    } else {
                        ""
                    }
                    if (alias.isNotEmpty() && !SavePairing.sameChinese(plan.chinese, alias)) {
                        MemoryRepository.updateItemAlias(itemId, alias)
                    }
                }
            }
        }
    }

    private fun onMemoryClicked() {
        if (AppState.memoryMode.value) endMemory() else startMemory()
    }

    private fun startMemory() {
        // 两模式互斥：进入记忆模式先退出背诵辅助。
        AppState.recitationMode.value = false
        // 立即切换 UI（朗读按钮马上变「朗读并记忆」），session 异步创建。
        AppState.memoryMode.value = true
        enqueueMemoryOp {
            val id = MemoryRepository.startSession()
            AppState.currentSessionId.value = id
            toast("记忆模式已开始，点「朗读并记忆」保存")
        }
    }

    /** 背诵辅助开关：与记忆模式互斥，开启后实时识别中文并本地匹配自动朗读，绝不保存。 */
    private fun onRecitationClicked() {
        if (AppState.recitationMode.value) {
            AppState.recitationMode.value = false
            AppState.recitationConfirmedKey = ""
            ScreenCaptureService.onPanelExpandedOrMoved()
            toast("背诵辅助已结束")
            refreshTexts()
        } else {
            if (AppState.memoryMode.value) endMemory()
            AppState.recitationConfirmedKey = ""
            AppState.recitationMode.value = true
            toast("背诵辅助已开启：对准中文背诵页面，自动匹配朗读")
            forceReRecognize()
        }
        refreshRecitationButton()
        refreshPlayButton()
    }

    private fun refreshRecitationButton() {
        val on = AppState.recitationMode.value
        btnRecitation?.text = if (on) "结束背诵" else "背诵辅助"
        // 激活态：胶囊内该段常驻橙色玻璃晕染（与白色滑动高光区分）。
        capsuleBar?.setSegmentTint(2, if (on) Color.parseColor("#B45309") else null)
        btnRecitation?.setTextColor(Color.parseColor("#FDE68A"))
    }

    private fun endMemory() {
        AppState.memoryMode.value = false
        enqueueMemoryOp {
            val id = AppState.currentSessionId.value
            if (id != null) MemoryRepository.endSession(id)
            AppState.currentSessionId.value = null
            toast("记忆已结束")
        }
    }

    /** 记忆相关 DB 操作串行排队；失败时回滚记忆模式并提示。 */
    private fun enqueueMemoryOp(block: suspend () -> Unit) {
        val previous = memoryJob
        memoryJob = scope.launch {
            try {
                previous?.join()
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Memory operation failed", e)
                AppState.lastError.value = "记忆操作失败：${e.message}"
                toast("记忆操作失败：${e.message}")
                // 开始记忆失败时不要停留在假的记忆模式。
                if (AppState.currentSessionId.value == null) {
                    AppState.memoryMode.value = false
                }
            }
        }
    }

    /** 调用前已 join 前序操作；session 还没建好则现场补建。 */
    private suspend fun ensureSession(): Long {
        AppState.currentSessionId.value?.let { return it }
        val id = MemoryRepository.startSession()
        AppState.currentSessionId.value = id
        return id
    }

    /** 关闭：结束记忆（如在记忆中）、停止朗读与屏幕识别、移除悬浮窗。 */
    private fun closeOverlay() {
        if (closing) return
        closing = true
        panelGeneration++
        hiddenForCapture = false
        captureNudgeRunnable?.let { mainHandler.removeCallbacks(it) }
        captureNudgeRunnable = null
        scope.launch {
            try {
                if (AppState.memoryMode.value) {
                    AppState.memoryMode.value = false
                    val previous = memoryJob
                    previous?.join()
                    AppState.currentSessionId.value?.let { MemoryRepository.endSession(it) }
                    AppState.currentSessionId.value = null
                }
            } catch (e: Exception) {
                Log.e(TAG, "End session on close failed", e)
            }
            AppState.recitationMode.value = false
            runCatching { SpeechHub.manager.stop() }
            ScreenCaptureService.stop(this@OverlayService, notifyRevoked = false)
            stopSelf()
        }
    }

    // ---------------- 按钮文案/图标 ----------------

    private fun refreshMemoryButton() {
        val memory = AppState.memoryMode.value
        btnMemory?.text = if (memory) "结束记忆" else "开始记忆"
        capsuleBar?.setSegmentTint(1, if (memory) Color.parseColor("#B45309") else null)
        btnMemory?.setTextColor(Color.parseColor(if (memory) "#FDE68A" else "#A5F3FC"))
    }

    private fun refreshPlayButton() {
        val btn = btnPlay ?: return
        val speech = runCatching { SpeechHub.manager }.getOrNull()
        val speaking = speech?.isSpeaking?.value == true
        val paused = speech?.isPaused?.value == true
        when {
            AppState.recitationMode.value -> {
                val pending = AppState.recitationDebug.value.pendingConfirm
                btn.text = if (pending) "确认朗读" else "朗读"
                capsuleBar?.setSegmentTint(
                    0, Color.parseColor(if (pending) "#B45309" else "#0EA5E9")
                )
                setPlayIcon(btn, pause = false)
            }
            AppState.memoryMode.value -> {
                // 记忆中恒为「朗读并记忆」；等待翻译/保存中显示等待状态。
                btn.text = when {
                    savingText != null && savingWaitingAi -> "等待翻译…"
                    savingText != null -> "保存中…"
                    else -> "朗读并记忆"
                }
                capsuleBar?.setSegmentTint(0, Color.parseColor("#059669"))
                setPlayIcon(btn, pause = false)
            }
            speaking -> {
                btn.text = "暂停"
                capsuleBar?.setSegmentTint(0, Color.parseColor("#0EA5E9"))
                setPlayIcon(btn, pause = true)
            }
            paused -> {
                btn.text = "继续"
                capsuleBar?.setSegmentTint(0, Color.parseColor("#0EA5E9"))
                setPlayIcon(btn, pause = false)
            }
            else -> {
                btn.text = "朗读"
                capsuleBar?.setSegmentTint(0, Color.parseColor("#0EA5E9"))
                setPlayIcon(btn, pause = false)
            }
        }
    }

    private fun setPlayIcon(btn: Button, pause: Boolean) {
        val icon = PlayPauseDrawable(dp(13), pause)
        btn.setCompoundDrawablesWithIntrinsicBounds(icon, null, null, null)
        btn.compoundDrawablePadding = dp(3)
    }

    // ---------------- 展开/收起动画 ----------------

    /**
     * 悬浮球点击：录屏授权已被撤销/识别未运行时不展开僵尸面板，
     * 改走透明跳板重新授权（成功后自动展开，回到之前的前台应用）。
     */
    private fun onBallClicked() {
        if (AppState.captureRevoked.value || !AppState.isScanning.value) {
            toast("录屏授权已停止，正在重新授权")
            CaptureAuthActivity.launch(this, expandPanel = true)
        } else {
            expandPanel()
        }
    }

    /**
     * V4.2 录屏授权被系统/用户停止（系统录屏抢占、通知里停止等）：
     * 立即收起面板、停实时识别、恢复悬浮球并明确提示；悬浮球点击
     * 走重新授权。绝不留「面板还在但识别已退出」的僵尸状态。
     * 可从任意线程调用（内部切主线程）；关闭流程中忽略。
     */
    private fun onCaptureRevokedInternal() {
        mainHandler.post {
            if (closing) return@post
            panelGeneration++
            hiddenForCapture = false
            captureNudgeRunnable?.let { mainHandler.removeCallbacks(it) }
            captureNudgeRunnable = null
            isPanelDragging = false
            stopRealtimeRecognize()
            runCatching { SpeechHub.manager.stop() }
            panelView?.let { panel ->
                panel.animate().cancel()
                panel.alpha = 1f
                panel.scaleX = 1f
                panel.scaleY = 1f
                panel.visibility = View.GONE
            }
            isPanelVisible = false
            AppState.panelRectNorm = null
            ballView?.let { ball ->
                ball.animate().cancel()
                ball.visibility = View.VISIBLE
                ball.alpha = 1f
                ball.scaleX = 1f
                ball.scaleY = 1f
            }
            publishBallNorm()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                OverlayTileService.requestUpdate(this)
            }
            toast("录屏已停止：点悬浮球重新授权")
        }
    }

    private fun expandPanel() {
        val panel = panelView ?: return
        val ball = ballView ?: return
        if (isPanelVisible) return
        panelGeneration++
        hiddenForCapture = false
        isPanelVisible = true
        // 首次展开允许一次隐藏兜底检查（先可见截屏，无目标才隐藏）。
        ScreenCaptureService.onPanelExpandedOrMoved()
        AppState.ballNorm = null // 球已隐藏，不再排除球区域
        publishPanelRect()
        startRealtimeRecognize()
        panel.animate().cancel()
        ball.animate().cancel()
        panel.visibility = View.VISIBLE
        panel.alpha = 0f
        panel.scaleX = 0.85f
        panel.scaleY = 0.85f
        panel.pivotX = if ((ballParams?.x ?: 0) > screenWidth() / 2) {
            panelWidth().toFloat()
        } else {
            0f
        }
        panel.pivotY = 0f
        panel.animate().alpha(1f).scaleX(1f).scaleY(1f)
            .setDuration(260)
            .setInterpolator(OvershootInterpolator(1.5f))
            .start()
        ball.animate().alpha(0f).scaleX(0.6f).scaleY(0.6f)
            .setDuration(160)
            .withEndAction { ball.visibility = View.GONE }
            .start()
        startSheenAnimation()
    }

    // ---------------- 面板展开实时识别 ----------------

    private var realtimeRunnable: Runnable? = null
    private var nudgeDirection = 1

    /** 上报展开面板归一化矩形，OCR 流水线据此排除面板自身文字。 */
    private fun publishPanelRect() {
        val p = panelParams ?: return
        val sw = screenWidth().coerceAtLeast(1)
        val sh = screenHeight().coerceAtLeast(1)
        val panelH = panelView?.height?.takeIf { it > 0 } ?: dp(190)
        AppState.panelRectNorm = floatArrayOf(
            p.x.toFloat() / sw,
            p.y.toFloat() / sh,
            (p.x + p.width).toFloat() / sw,
            (p.y + panelH).toFloat() / sh
        )
    }

    /**
     * 展开期间约 1.8 秒检查一次：屏幕内容变化（切句）本身会触发新帧；
     * 若超过约 1.6 秒没有新 OCR 结果（帧被节流丢弃或画面静止），
     * 以面板 1px 微移强制触发一帧；捕获服务默认可见截屏+矩形排除，
     * 仅无目标/手动时限频隐藏截帧，识别串行执行、不重叠、不闪烁。
     */
    private fun startRealtimeRecognize() {
        stopRealtimeRecognize()
        val runnable = object : Runnable {
            override fun run() {
                if (!isPanelVisible || AppState.captureRevoked.value) return
                publishPanelRect()
                val idleMs = SystemClock.elapsedRealtime() - AppState.lastOcrAtMs
                if (idleMs > REALTIME_IDLE_MS) nudgePanelForFrame()
                mainHandler.postDelayed(this, REALTIME_INTERVAL_MS)
            }
        }
        realtimeRunnable = runnable
        mainHandler.postDelayed(runnable, REALTIME_INTERVAL_MS)
    }

    private fun stopRealtimeRecognize() {
        realtimeRunnable?.let { mainHandler.removeCallbacks(it) }
        realtimeRunnable = null
    }

    /** 面板左右 1px 交替微移，触发一帧屏幕捕获（肉眼基本无感）。 */
    private fun nudgePanelForFrame() {
        val view = panelView ?: return
        val p = panelParams ?: return
        nudgeDirection = -nudgeDirection
        p.x = (p.x + nudgeDirection)
            .coerceIn(0, (screenWidth() - p.width).coerceAtLeast(0))
        safeUpdateLayout(view, p)
        publishPanelRect()
    }

    /** 手动重新识别（↻小图标）：立即强制触发一帧，并允许这一次隐藏截帧（盖住也能识别）。 */
    private fun forceReRecognize() {
        if (!isPanelVisible) return
        tvAiStatus?.text = "正在识别"
        publishPanelRect()
        // 下一帧绕过节流并走隐藏截帧（用户主动触发的一次闪烁可接受）；
        // 微移一次触发该帧即可，不再二次微移。
        ScreenCaptureService.requestForceCapture()
        nudgePanelForFrame()
    }

    private fun collapsePanel() {
        val panel = panelView ?: return
        val ball = ballView ?: return
        if (!isPanelVisible) return
        panelGeneration++
        hiddenForCapture = false
        captureNudgeRunnable?.let { mainHandler.removeCallbacks(it) }
        captureNudgeRunnable = null
        stopRealtimeRecognize()
        isPanelDragging = false
        ScreenCaptureService.onPanelCollapsed()
        panel.animate().cancel()
        ball.animate().cancel()
        panel.animate().alpha(0f).scaleX(0.85f).scaleY(0.85f)
            .setDuration(200)
            .setInterpolator(DecelerateInterpolator())
            .withEndAction {
                panel.visibility = View.GONE
                AppState.panelRectNorm = null
                publishBallNorm()
                isPanelVisible = false
                stopSheenAnimation()
            }
            .start()
        ball.visibility = View.VISIBLE
        ball.alpha = 0f
        ball.scaleX = 0.6f
        ball.scaleY = 0.6f
        ball.animate().alpha(1f).scaleX(1f).scaleY(1f)
            .setDuration(240)
            .setInterpolator(OvershootInterpolator(1.4f))
            .start()
    }

    // ---------------- 悬浮球动画 ----------------

    /** 扫描音波：双圈交替扩散淡出。 */
    private fun startScanAnimation() {
        if (scanAnimator?.isRunning == true) return
        scanAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1400
            repeatCount = ValueAnimator.INFINITE
            addUpdateListener { anim ->
                val t = anim.animatedValue as Float
                applyRing(ringInner, t)
                applyRing(ringOuter, (t + 0.5f) % 1f)
            }
            start()
        }
    }

    private fun applyRing(ring: View?, phase: Float) {
        ring ?: return
        val scale = 0.72f + 0.38f * phase
        ring.scaleX = scale
        ring.scaleY = scale
        ring.alpha = 0.55f * (1f - phase)
    }

    private fun stopScanAnimation() {
        scanAnimator?.cancel()
        scanAnimator = null
        ringInner?.alpha = 0f
        ringOuter?.alpha = 0f
    }

    /** 识别到新英文时球体绿色闪烁 + 弹性放大。 */
    private fun flashBallSuccess() {
        val core = ballCore ?: return
        if (ballView?.visibility != View.VISIBLE) return
        successRestore?.let { mainHandler.removeCallbacks(it) }
        ballGlass?.success = true
        core.invalidate()
        core.animate().cancel()
        core.scaleX = 1f
        core.scaleY = 1f
        core.animate().scaleX(1.18f).scaleY(1.18f).setDuration(140)
            .withEndAction {
                core.animate().scaleX(1f).scaleY(1f).setDuration(220)
                    .setInterpolator(OvershootInterpolator(2f)).start()
            }
            .start()
        val restore = Runnable {
            ballGlass?.success = false
            core.invalidate()
        }
        successRestore = restore
        mainHandler.postDelayed(restore, 700)
    }

    /**
     * 面板展开时一道高光扫过玻璃表面（一次性，约 700ms 后停止）。
     * 静止时零动画、零重绘，对齐 Liquid Glass 的静止零渲染原则。
     */
    private fun startSheenAnimation() {
        sheenAnimator?.cancel()
        sheenAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 700
            addUpdateListener { anim ->
                panelBorder?.sheen = anim.animatedValue as Float
                panelView?.invalidate()
            }
            start()
        }
    }

    private fun stopSheenAnimation() {
        sheenAnimator?.cancel()
        sheenAnimator = null
        panelBorder?.sheen = -1f
    }

    /** 悬浮球按压：液态膨胀（swell），松手弹簧回弹。 */
    private fun onBallPress(pressed: Boolean) {
        val core = ballCore ?: return
        if (pressed) {
            highlightAnimator?.cancel()
            core.animate().cancel()
            core.animate().scaleX(1.14f).scaleY(1.14f).setDuration(160)
                .setInterpolator(OvershootInterpolator(2.2f)).start()
        } else {
            core.animate().cancel()
            core.animate().scaleX(1f).scaleY(1f).setDuration(420)
                .setInterpolator(OvershootInterpolator(3.2f)).start()
            animateHighlightHome()
        }
    }

    /** 拖动时高光朝运动方向偏移，并带一点液态拉伸；只在变化明显时重绘。 */
    private fun onBallDragVelocity(vx: Float, vy: Float) {
        val glass = ballGlass ?: return
        val core = ballCore ?: return
        val tx = (vx / dp(26)).coerceIn(-1f, 1f)
        val ty = (vy / dp(26)).coerceIn(-1f, 1f)
        if (kotlin.math.abs(tx - glass.highlightX) > 0.04f ||
            kotlin.math.abs(ty - glass.highlightY) > 0.04f
        ) {
            glass.highlightX = tx
            glass.highlightY = ty
            core.invalidate()
        }
        val stretch = (kotlin.math.abs(vx) + kotlin.math.abs(vy)) / dp(220)
        val sx = 1.14f + stretch.coerceAtMost(0.08f)
        core.scaleX = sx
        core.scaleY = 2.28f - sx
    }

    /** 松手后高光平滑回到左上默认位置。 */
    private fun animateHighlightHome() {
        val glass = ballGlass ?: return
        val core = ballCore ?: return
        val fromX = glass.highlightX
        val fromY = glass.highlightY
        highlightAnimator?.cancel()
        highlightAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 360
            addUpdateListener { anim ->
                val t = anim.animatedValue as Float
                glass.highlightX = fromX + (0f - fromX) * t
                glass.highlightY = fromY + (0f - fromY) * t
                core.invalidate()
            }
            start()
        }
    }

    // ---------------- 拖动 / 弹性 ----------------

    /**
     * 给窗口视图挂拖动：移动超过阈值算拖动，否则算点击触发 [onClick]。
     * [onMoved] 用于面板标题栏拖动时刷新的是面板窗口而非标题栏本身。
     */
    private fun attachDrag(
        handle: View,
        params: WindowManager.LayoutParams,
        onClick: (() -> Unit)?,
        onMoved: (() -> Unit)? = null,
        onPress: ((Boolean) -> Unit)? = null,
        onDragVelocity: ((Float, Float) -> Unit)? = null
    ) {
        var downRawX = 0f
        var downRawY = 0f
        var lastRawX = 0f
        var lastRawY = 0f
        var startX = 0
        var startY = 0
        var dragging = false
        handle.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    lastRawX = event.rawX
                    lastRawY = event.rawY
                    startX = params.x
                    startY = params.y
                    dragging = false
                    onPress?.invoke(true)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    if (!dragging && abs(dx) + abs(dy) > dp(8)) dragging = true
                    if (dragging) {
                        onDragVelocity?.invoke(event.rawX - lastRawX, event.rawY - lastRawY)
                        lastRawX = event.rawX
                        lastRawY = event.rawY
                        val clampW = if (params.width > 0) params.width else view.width
                        val clampH = if (onMoved != null) dp(160) else view.height
                        params.x = (startX + dx).toInt()
                            .coerceIn(0, (screenWidth() - clampW).coerceAtLeast(0))
                        params.y = (startY + dy).toInt()
                            .coerceIn(0, (screenHeight() - clampH).coerceAtLeast(0))
                        if (onMoved != null) onMoved() else { safeUpdateLayout(view, params); publishBallNorm() }
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    onPress?.invoke(false)
                    if (!dragging && event.actionMasked == MotionEvent.ACTION_UP) {
                        onClick?.invoke()
                    }
                    // 拖到哪停在哪：不吸附边缘，仅在拖动中做屏幕边界钳制。
                    true
                }
                else -> false
            }
        }
    }

    /** 上报悬浮球归一化位置，OCR 流水线据此排除悬浮球自身区域。 */
    private fun publishBallNorm() {
        val p = ballParams ?: return
        val sw = screenWidth().coerceAtLeast(1)
        val sh = screenHeight().coerceAtLeast(1)
        AppState.ballNorm = floatArrayOf(
            (p.x + dp(32)).toFloat() / sw,
            (p.y + dp(32)).toFloat() / sh,
            dp(32).toFloat() / sw
        )
    }


    /**
     * 整面板拖动：递归给所有非 Button 子视图挂同一拖动监听。
     * 超过阈值才移动窗口（任意位置停留、不吸附、边界钳制）；
     * 未超阈值的点按不做任何事，按钮未挂监听，点击照常触发。
     */
    private fun attachPanelDrag(root: View, params: WindowManager.LayoutParams) {
        var downRawX = 0f
        var downRawY = 0f
        var startX = 0
        var startY = 0
        var dragging = false
        val listener = View.OnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    startX = params.x
                    startY = params.y
                    dragging = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    if (!dragging && abs(dx) + abs(dy) > dp(10)) {
                        dragging = true
                        isPanelDragging = true // 拖动期间禁止隐藏截帧，防闪烁
                    }
                    if (dragging) {
                        val panelH = panelView?.height?.takeIf { it > 0 } ?: dp(190)
                        params.x = (startX + dx).toInt()
                            .coerceIn(0, (screenWidth() - params.width).coerceAtLeast(0))
                        params.y = (startY + dy).toInt()
                            .coerceIn(0, (screenHeight() - panelH).coerceAtLeast(0))
                        panelView?.let { safeUpdateLayout(it, params) }
                        publishPanelRect()
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (dragging) {
                        // 拖动结束：记录时刻（其后 1 秒内禁止隐藏截帧），
                        // 面板换了位置，允许重新做一次隐藏兜底检查。
                        lastPanelDragEndAtMs = SystemClock.elapsedRealtime()
                        ScreenCaptureService.onPanelExpandedOrMoved()
                    }
                    dragging = false
                    isPanelDragging = false
                    publishPanelRect()
                    true
                }
                else -> false
            }
        }
        fun bind(view: View) {
            if (view is Button) return
            // 胶囊按钮排触摸优先滑动选择，整棵子树不挂面板拖动，防误拖。
            if (view.id == R.id.capsuleBar) return
            view.setOnTouchListener(listener)
            if (view is ViewGroup) {
                for (i in 0 until view.childCount) bind(view.getChildAt(i))
            }
        }
        bind(root)
    }

    private fun ringDrawable(): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(Color.TRANSPARENT)
        setStroke(dp(1), Color.argb(170, 125, 211, 252))
    }

    // ---------------- 工具 ----------------

    private fun safeUpdateLayout(view: View, params: WindowManager.LayoutParams) {
        runCatching { windowManager.updateViewLayout(view, params) }
            .onFailure { Log.w(TAG, "updateViewLayout failed", it) }
    }

    /** V4.1 矮胖型：面板宽约占屏 82%（上限 640dp），高度靠布局压缩，保留玻璃质感。 */
    private fun panelWidth(): Int =
        min((screenWidth() * 0.82f).toInt(), dp(640)).coerceAtLeast(dp(280))

    private fun screenWidth(): Int = resources.displayMetrics.widthPixels

    private fun screenHeight(): Int = resources.displayMetrics.heightPixels

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    private fun toast(message: String) {
        mainHandler.post { Toast.makeText(this, message, Toast.LENGTH_SHORT).show() }
    }

    // ---------------- 截帧前隐藏面板（V4.1） ----------------

    /**
     * 捕获服务请求截一帧不含面板的干净画面：主线程把面板 alpha 设为 0，
     * 等 [CAPTURE_HIDE_SETTLE_MS] 让合成器产出无面板帧后，面板在 alpha=0
     * 状态下微移 1px 强制触发一帧（静止画面也保证有帧，不会停滞）。
     * 返回 false 表示面板未展开/已在隐藏中，调用方按普通帧处理。
     * 截到帧后调用方必须调 [restorePanelAfterCapture] 恢复（看门狗兜底）。
     */
    private fun hidePanelForCaptureInternal(): Boolean {
        if (!isPanelVisible || hiddenForCapture) return false
        val panel = panelView ?: return false
        hiddenForCapture = true
        val generation = panelGeneration
        mainHandler.post {
            if (!hiddenForCapture || generation != panelGeneration || !isPanelVisible) {
                return@post
            }
            panel.animate().cancel()
            panel.alpha = 0f
            val nudge = Runnable {
                captureNudgeRunnable = null
                if (!hiddenForCapture || generation != panelGeneration) return@Runnable
                // alpha=0 时微移 1px：画面上看不见，但镜像帧内容变化，
                // VirtualDisplay 必产出一帧无面板画面供捕获服务取用。
                val params = panelParams ?: return@Runnable
                captureNudgeDirection = -captureNudgeDirection
                val maxX = (screenWidth() - params.width).coerceAtLeast(0)
                var nextX = (params.x + captureNudgeDirection).coerceIn(0, maxX)
                if (nextX == params.x) {
                    captureNudgeDirection = -captureNudgeDirection
                    nextX = (params.x + captureNudgeDirection).coerceIn(0, maxX)
                }
                params.x = nextX
                safeUpdateLayout(panel, params)
            }
            captureNudgeRunnable = nudge
            mainHandler.postDelayed(nudge, CAPTURE_HIDE_SETTLE_MS)
        }
        return true
    }

    /** 截到干净帧（或超时）后恢复面板显示；已收起/关闭则不恢复。 */
    private fun restorePanelAfterCaptureInternal() {
        if (!hiddenForCapture) return
        hiddenForCapture = false
        captureNudgeRunnable?.let { mainHandler.removeCallbacks(it) }
        captureNudgeRunnable = null
        val generation = panelGeneration
        mainHandler.post {
            val panel = panelView ?: return@post
            if (generation != panelGeneration || !isPanelVisible) return@post
            panel.animate().cancel()
            panel.alpha = 1f
            panel.scaleX = 1f
            panel.scaleY = 1f
            publishPanelRect()
        }
    }

    companion object {
        private const val TAG = "OverlayService"
        private const val SAVE_DEDUPE_MS = 2000L
        /** V4.3 等待 AI 翻译自动保存的上限。 */
        private const val SAVE_WAIT_AI_MS = 25_000L
        private const val REALTIME_INTERVAL_MS = 1800L
        private const val REALTIME_IDLE_MS = 1600L

        // MemoryItem.status 取值（见 SPEC memory 包），用字面量避免对实体类的耦合。
        private const val STATUS_DONE = "DONE"

        /** 面板是否展开（展开期间实时识别，默认可见截屏不隐藏）。 */
        @Volatile
        var isPanelVisible: Boolean = false
            private set

        /** 当前运行实例（捕获服务请求隐藏/恢复面板用）；onDestroy 清空。 */
        @Volatile
        private var instance: OverlayService? = null

        /**
         * 隐藏后等合成器产出无面板帧的沉降时间（V4.2 压到约 2 帧 @60Hz，
         * 随后微移强制触发干净帧；隐藏总时长约 50~90ms）。
         */
        const val CAPTURE_HIDE_SETTLE_MS = 34L

        /** 面板是否正在被拖动（拖动期间捕获服务禁止隐藏截帧）。 */
        @Volatile
        var isPanelDragging: Boolean = false
            private set

        /** 面板最近一次拖动结束时刻（其后 1 秒内禁止隐藏截帧）。 */
        @Volatile
        var lastPanelDragEndAtMs: Long = 0L
            private set

        /** 授权成功后要求展开面板（服务未建好时先记下，onCreate 兑现）。 */
        @Volatile
        private var pendingExpandPanel = false

        /** 请求展开面板：服务在跑直接展开，未建好则记下待 onCreate 展开。 */
        fun requestExpandPanel() {
            val svc = instance
            if (svc == null) {
                pendingExpandPanel = true
            } else {
                svc.mainHandler.post {
                    if (!AppState.captureRevoked.value) svc.expandPanel()
                }
            }
        }

        /** 录屏授权被撤销：收起面板、保留悬浮球（任意线程可调，幂等）。 */
        fun onCaptureRevoked() {
            instance?.onCaptureRevokedInternal()
        }

        /** 捕获服务限频兜底触发：面板 1px 微移生成一帧（拖动/隐藏中跳过）。 */
        fun requestCaptureNudge() {
            val svc = instance ?: return
            svc.mainHandler.post {
                if (isPanelVisible && !isPanelDragging && !svc.hiddenForCapture) {
                    svc.nudgePanelForFrame()
                }
            }
        }

        /**
         * 请求为截帧短暂隐藏面板。true=已进入隐藏流程，调用方应丢弃当前
         * 含面板的帧、等沉降后到达的干净帧；false=面板未展开，按普通帧处理。
         */
        fun hidePanelForCapture(): Boolean =
            instance?.hidePanelForCaptureInternal() ?: false

        /** 截到干净帧或超时后恢复面板（幂等）。 */
        fun restorePanelAfterCapture() {
            instance?.restorePanelAfterCaptureInternal()
        }

        fun start(ctx: Context) {
            runCatching { ctx.startService(Intent(ctx, OverlayService::class.java)) }
                .onFailure { Log.e(TAG, "start OverlayService failed", it) }
        }

        fun stop(ctx: Context) {
            ctx.stopService(Intent(ctx, OverlayService::class.java))
        }
    }
}

/**
 * Liquid Glass 面板：半透明渐变填充 + 顶部高光 + 边缘折射双描边
 * （外圈上/左亮、底部暗，内圈暗边），展开时一道高光扫过（[sheen] 0..1，-1 为无）。
 * 静止时不动画、不重绘；不用窗口背景模糊（会扩散整屏并挡触摸），玻璃感全靠面板内绘制。
 */
private class GlassPanelDrawable(
    private val cornerRadiusPx: Float,
    private val strokePx: Float
) : Drawable() {

    var sheen: Float = -1f

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val highlightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = strokePx * 1.5f
    }
    private val innerRimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = strokePx
        color = Color.argb(70, 0, 0, 0)
    }
    private val sheenPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

    override fun draw(canvas: Canvas) {
        val b = bounds
        val rect = RectF(
            b.left + strokePx, b.top + strokePx,
            b.right - strokePx, b.bottom - strokePx
        )
        // 半透明玻璃填充（更通透，透出面板后方内容但不模糊整屏）
        fillPaint.shader = LinearGradient(
            b.left.toFloat(), b.top.toFloat(), b.right.toFloat(), b.bottom.toFloat(),
            intArrayOf(
                Color.parseColor("#8C3D5878"),
                Color.parseColor("#732A3F5C"),
                Color.parseColor("#661A2A44")
            ), null, Shader.TileMode.CLAMP
        )
        canvas.drawRoundRect(rect, cornerRadiusPx, cornerRadiusPx, fillPaint)
        // 顶部玻璃高光
        highlightPaint.shader = LinearGradient(
            b.left.toFloat(), b.top.toFloat(), b.left.toFloat(), b.top + b.height() * 0.38f,
            intArrayOf(
                Color.argb(118, 255, 255, 255),
                Color.argb(38, 255, 255, 255),
                Color.argb(0, 255, 255, 255)
            ), floatArrayOf(0f, 0.35f, 1f), Shader.TileMode.CLAMP
        )
        canvas.drawRoundRect(rect, cornerRadiusPx, cornerRadiusPx, highlightPaint)
        // 底部焦散：下边缘一道柔和的青白反光，模拟光线穿过玻璃底部汇聚。
        highlightPaint.shader = LinearGradient(
            b.left.toFloat(), b.bottom - b.height() * 0.22f,
            b.left.toFloat(), b.bottom.toFloat(),
            intArrayOf(Color.argb(0, 165, 243, 252), Color.argb(52, 165, 243, 252)),
            null, Shader.TileMode.CLAMP
        )
        canvas.drawRoundRect(rect, cornerRadiusPx, cornerRadiusPx, highlightPaint)
        // 展开时高光扫过
        if (sheen in 0f..1f) {
            val clip = Path().apply {
                addRoundRect(rect, cornerRadiusPx, cornerRadiusPx, Path.Direction.CW)
            }
            canvas.save()
            canvas.clipPath(clip)
            val bandW = b.width() * 0.45f
            val cx = b.left - bandW + (b.width() + bandW * 2) * sheen
            sheenPaint.shader = LinearGradient(
                cx - bandW, b.top.toFloat(), cx + bandW, b.bottom.toFloat(),
                intArrayOf(
                    Color.argb(0, 255, 255, 255),
                    Color.argb(56, 255, 255, 255),
                    Color.argb(0, 255, 255, 255)
                ), null, Shader.TileMode.CLAMP
            )
            canvas.drawRect(
                cx - bandW, b.top.toFloat(), cx + bandW, b.bottom.toFloat(), sheenPaint
            )
            canvas.restore()
        }
        // 边缘折射：外圈描边上/左高光、底部转暗
        rimPaint.shader = LinearGradient(
            b.left.toFloat(), b.top.toFloat(), b.right.toFloat(), b.bottom.toFloat(),
            intArrayOf(
                Color.argb(255, 255, 255, 255),
                Color.argb(165, 186, 230, 253),
                Color.argb(70, 15, 23, 42)
            ), null, Shader.TileMode.CLAMP
        )
        canvas.drawRoundRect(rect, cornerRadiusPx, cornerRadiusPx, rimPaint)
        // 内圈暗边，增强玻璃厚度感
        val inner = RectF(rect).apply { inset(strokePx * 1.6f, strokePx * 1.6f) }
        canvas.drawRoundRect(
            inner, cornerRadiusPx - strokePx * 1.6f, cornerRadiusPx - strokePx * 1.6f,
            innerRimPaint
        )
    }

    override fun setAlpha(alpha: Int) {
        fillPaint.alpha = alpha
        highlightPaint.alpha = alpha
        rimPaint.alpha = alpha
        innerRimPaint.alpha = alpha
        sheenPaint.alpha = alpha
    }

    override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) {
        fillPaint.colorFilter = colorFilter
        highlightPaint.colorFilter = colorFilter
        rimPaint.colorFilter = colorFilter
        innerRimPaint.colorFilter = colorFilter
        sheenPaint.colorFilter = colorFilter
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

/**
 * Liquid Glass 悬浮球：径向渐变模拟透镜折射，外圈亮边 + 内圈暗边双描边，
 * 镜面高光位置由 [highlightX]/[highlightY]（-1..1）驱动，随拖动方向移动。
 */
private class LiquidGlassBallDrawable : Drawable() {

    var success: Boolean = false
    var highlightX: Float = 0f
    var highlightY: Float = 0f

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val innerRimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.argb(80, 8, 20, 40)
    }
    private val specularPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val causticPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        color = Color.argb(120, 224, 242, 254)
    }

    override fun draw(canvas: Canvas) {
        val b = bounds
        val cx = b.exactCenterX()
        val cy = b.exactCenterY()
        val r = min(b.width(), b.height()) / 2f
        val hx = cx - r * 0.38f + highlightX * r * 0.34f
        val hy = cy - r * 0.42f + highlightY * r * 0.34f
        // 透镜填充：径向渐变中心偏向高光，边缘加深模拟折射
        fillPaint.shader = RadialGradient(
            hx, hy, r * 1.55f,
            if (success) {
                intArrayOf(
                    Color.parseColor("#D96EE7B7"),
                    Color.parseColor("#B310B981"),
                    Color.parseColor("#CC065F46")
                )
            } else {
                intArrayOf(
                    Color.parseColor("#B38EEBFF"),
                    Color.parseColor("#8C38BDF8"),
                    Color.parseColor("#995B21B6")
                )
            },
            floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, r, fillPaint)
        // 内圈暗边（玻璃厚度）
        innerRimPaint.strokeWidth = r * 0.07f
        canvas.drawCircle(cx, cy, r * 0.93f, innerRimPaint)
        // 外圈亮边：上/左亮、底部暗
        rimPaint.strokeWidth = r * 0.055f
        rimPaint.shader = LinearGradient(
            b.left.toFloat(), b.top.toFloat(), b.right.toFloat(), b.bottom.toFloat(),
            intArrayOf(
                Color.argb(235, 255, 255, 255),
                Color.argb(120, 186, 230, 253),
                Color.argb(60, 30, 27, 75)
            ), null, Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, r * 0.985f, rimPaint)
        // 底部焦散亮弧
        causticPaint.strokeWidth = r * 0.06f
        canvas.drawArc(
            RectF(cx - r * 0.78f, cy - r * 0.78f, cx + r * 0.78f, cy + r * 0.78f),
            35f, 70f, false, causticPaint
        )
        // 镜面高光（随拖动移动的椭圆亮斑）
        specularPaint.shader = RadialGradient(
            hx, hy, r * 0.42f,
            intArrayOf(Color.argb(245, 255, 255, 255), Color.argb(0, 255, 255, 255)),
            null, Shader.TileMode.CLAMP
        )
        canvas.save()
        canvas.rotate(-28f, hx, hy)
        canvas.drawOval(
            RectF(hx - r * 0.34f, hy - r * 0.2f, hx + r * 0.34f, hy + r * 0.2f),
            specularPaint
        )
        canvas.restore()
    }

    override fun setAlpha(alpha: Int) {
        fillPaint.alpha = alpha
        rimPaint.alpha = alpha
        innerRimPaint.alpha = alpha
        specularPaint.alpha = alpha
        causticPaint.alpha = alpha
    }

    override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) {
        fillPaint.colorFilter = colorFilter
        rimPaint.colorFilter = colorFilter
        innerRimPaint.colorFilter = colorFilter
        specularPaint.colorFilter = colorFilter
        causticPaint.colorFilter = colorFilter
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

/** 悬浮球上的白色音波条图标。 */
private class WaveBarsDrawable(private val sizePx: Int) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }
    private val heights = floatArrayOf(0.35f, 0.65f, 1f, 0.65f, 0.35f)

    override fun draw(canvas: Canvas) {
        val b = bounds
        val barWidth = b.width() / 9f
        val gap = barWidth
        var x = b.left + (b.width() - (barWidth * 5 + gap * 4)) / 2f
        for (h in heights) {
            val barHeight = b.height() * h
            val top = b.top + (b.height() - barHeight) / 2f
            canvas.drawRoundRect(
                RectF(x, top, x + barWidth, top + barHeight),
                barWidth / 2, barWidth / 2, paint
            )
            x += barWidth + gap
        }
    }

    override fun getIntrinsicWidth(): Int = sizePx
    override fun getIntrinsicHeight(): Int = sizePx
    override fun setAlpha(alpha: Int) { paint.alpha = alpha }
    override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) {
        paint.colorFilter = colorFilter
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

/** 播放（三角）/ 暂停（双竖条）图标。 */
private class PlayPauseDrawable(private val sizePx: Int, private val pause: Boolean) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }

    override fun draw(canvas: Canvas) {
        val b = bounds
        if (pause) {
            val barWidth = b.width() * 0.28f
            val top = b.top + b.height() * 0.15f
            val bottom = b.bottom - b.height() * 0.15f
            canvas.drawRoundRect(
                RectF(b.left + b.width() * 0.14f, top, b.left + b.width() * 0.14f + barWidth, bottom),
                barWidth / 3, barWidth / 3, paint
            )
            canvas.drawRoundRect(
                RectF(b.right - b.width() * 0.14f - barWidth, top, b.right - b.width() * 0.14f, bottom),
                barWidth / 3, barWidth / 3, paint
            )
        } else {
            val path = Path().apply {
                moveTo(b.left + b.width() * 0.22f, b.top + b.height() * 0.14f)
                lineTo(b.left + b.width() * 0.22f, b.bottom - b.height() * 0.14f)
                lineTo(b.right - b.width() * 0.16f, b.top + b.height() * 0.5f)
                close()
            }
            canvas.drawPath(path, paint)
        }
    }

    override fun getIntrinsicWidth(): Int = sizePx
    override fun getIntrinsicHeight(): Int = sizePx
    override fun setAlpha(alpha: Int) { paint.alpha = alpha }
    override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) {
        paint.colorFilter = colorFilter
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

/**
 * 连体椭圆玻璃胶囊按钮排（V4.3，用户要求：每个按钮连接成一个椭圆形，
 * 按钮之间滑动严格遵循玻璃动效）。
 *
 * 结构：单一全圆角椭圆玻璃底（半透明渐变 + 折射双描边 + 顶部高光 +
 * 底部焦散），内部六个透明按钮无间隙、无独立圆角，仅细分隔线；
 * 激活段（记忆中/背诵中/朗读状态色）以常驻彩色玻璃晕染区分。
 *
 * 玻璃滑动动效：一块白色玻璃高光滑块（lens）在胶囊内滑动——
 * 按下时从手指处弹性长出并滑到所在按钮，滑动跨按钮时弹簧过冲
 * （Overshoot）跟随，快速滑动时滑块沿运动方向拉伸、高光偏移，
 * 同段内被手指磁吸微偏；松手回弹定格后淡出。静止时零动画零重绘，
 * 只在触摸/滑动/回弹期间 invalidate。
 *
 * 交互语义：按下滑动、松手触发手指停留的按钮（performClick，原
 * OnClickListener 不变）；滑出胶囊松手不触发；单点照常触发。
 * 触摸被胶囊拦截，面板拖动监听不挂胶囊子树，滑动不误拖面板。
 */
class GlassCapsuleBar @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : FrameLayout(context, attrs, defStyleAttr) {

    private val density = resources.displayMetrics.density
    private fun dpF(v: Float): Float = v * density

    /** 激活段常驻晕染：段下标 -> 颜色；null 移除。 */
    private val segmentTints = mutableMapOf<Int, Int>()

    // 高光滑块状态
    private var lensCenterX = 0f
    private var lensWidth = 0f
    private var lensAlpha = 0f
    private var lensStretch = 1f
    private var highlightShift = 0f
    private var targetIndex = -1
    private var touching = false
    private var lastTouchX = 0f
    private var lastTouchTimeMs = 0L

    private var lensAnimator: ValueAnimator? = null
    private var fadeAnimator: ValueAnimator? = null
    private var decayAnimator: ValueAnimator? = null

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val highlightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dpF(1.2f)
    }
    private val innerRimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dpF(1f)
        color = Color.argb(70, 0, 0, 0)
    }
    private val tintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val dividerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dpF(0.7f)
        color = Color.argb(46, 255, 255, 255)
    }
    private val lensPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val lensRimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dpF(1.1f)
    }
    private val specularPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val causticPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dpF(1.6f)
        color = Color.argb(90, 186, 230, 253)
    }

    init {
        setWillNotDraw(false)
        isClickable = true
        isFocusable = false
    }

    /** 设置/清除某段常驻激活晕染（记忆中、背诵中、朗读状态色）。 */
    fun setSegmentTint(index: Int, color: Int?) {
        if (color == null) segmentTints.remove(index) else segmentTints[index] = color
        invalidate()
    }

    private fun segments(): List<View> {
        val row = getChildAt(0) as? ViewGroup ?: return emptyList()
        return (0 until row.childCount).map { row.getChildAt(it) }
    }

    private fun segmentIndexAt(x: Float): Int {
        val segs = segments()
        if (segs.isEmpty()) return -1
        segs.forEachIndexed { i, v -> if (x >= v.left && x < v.right) return i }
        return if (x < segs.first().left) 0 else segs.lastIndex
    }

    private fun segmentCenter(index: Int): Float {
        val v = segments().getOrNull(index) ?: return width / 2f
        return (v.left + v.right) / 2f
    }

    private fun segmentLensWidth(index: Int): Float {
        val v = segments().getOrNull(index) ?: return dpF(48f)
        return (v.width - dpF(5f)).coerceAtLeast(dpF(24f))
    }

    // ---------------- 绘制 ----------------

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width == 0 || height == 0) return
        val radius = height / 2f
        val rect = RectF(dpF(0.8f), dpF(0.8f), width - dpF(0.8f), height - dpF(0.8f))

        // 单一椭圆玻璃底：对角半透明渐变
        fillPaint.shader = LinearGradient(
            0f, 0f, width.toFloat(), height.toFloat(),
            intArrayOf(
                Color.argb(196, 38, 58, 92),
                Color.argb(172, 18, 30, 54),
                Color.argb(188, 10, 20, 40)
            ), null, Shader.TileMode.CLAMP
        )
        canvas.drawRoundRect(rect, radius, radius, fillPaint)

        val capsuleClip = Path().apply {
            addRoundRect(rect, radius, radius, Path.Direction.CW)
        }
        canvas.save()
        canvas.clipPath(capsuleClip)

        // 激活段常驻彩色晕染（在滑动高光之下，与白色 lens 区分）
        val segs = segments()
        for ((index, color) in segmentTints) {
            val v = segs.getOrNull(index) ?: continue
            val inset = dpF(3f)
            val segRect = RectF(v.left + dpF(2f), inset, v.right - dpF(2f), height - inset)
            val segRadius = (height - inset * 2) / 2f
            tintPaint.shader = LinearGradient(
                segRect.left, segRect.top, segRect.left, segRect.bottom,
                intArrayOf(
                    Color.argb(168, Color.red(color), Color.green(color), Color.blue(color)),
                    Color.argb(104, Color.red(color) / 2, Color.green(color) / 2, Color.blue(color) / 2)
                ), null, Shader.TileMode.CLAMP
            )
            canvas.drawRoundRect(segRect, segRadius, segRadius, tintPaint)
        }

        // 细分隔线（首尾段不画，贴近椭圆两端处缩短）
        for (i in 1 until segs.size) {
            val x = segs[i].left.toFloat()
            canvas.drawLine(x, dpF(11f), x, height - dpF(11f), dividerPaint)
        }

        // 顶部玻璃高光
        highlightPaint.shader = LinearGradient(
            0f, 0f, 0f, height * 0.58f,
            intArrayOf(Color.argb(92, 255, 255, 255), Color.argb(0, 255, 255, 255)),
            null, Shader.TileMode.CLAMP
        )
        canvas.drawRect(rect, highlightPaint)

        // 玻璃高光滑块（lens）：白玻璃填充 + 折射描边 + 偏移镜面高光 + 底部焦散
        if (lensAlpha > 0.01f && lensWidth > 0f) {
            val a = lensAlpha.coerceIn(0f, 1f)
            val w = lensWidth * lensStretch
            val inset = dpF(3f)
            val lensRect = RectF(
                (lensCenterX - w / 2f).coerceAtLeast(dpF(2f)),
                inset,
                (lensCenterX + w / 2f).coerceAtMost(width - dpF(2f)),
                height - inset
            )
            val lensRadius = (height - inset * 2) / 2f
            lensPaint.shader = LinearGradient(
                lensRect.left, lensRect.top, lensRect.right, lensRect.bottom,
                intArrayOf(
                    Color.argb((118 * a).toInt(), 255, 255, 255),
                    Color.argb((52 * a).toInt(), 186, 230, 253),
                    Color.argb((26 * a).toInt(), 125, 211, 252)
                ), null, Shader.TileMode.CLAMP
            )
            canvas.drawRoundRect(lensRect, lensRadius, lensRadius, lensPaint)
            // 镜面高光椭圆：随滑动方向偏移
            val specCx = lensRect.centerX() + highlightShift
            val specW = lensRect.width() * 0.52f
            specularPaint.shader = RadialGradient(
                specCx, lensRect.top + lensRect.height() * 0.26f,
                specW.coerceAtLeast(1f),
                intArrayOf(Color.argb((150 * a).toInt(), 255, 255, 255), Color.argb(0, 255, 255, 255)),
                null, Shader.TileMode.CLAMP
            )
            canvas.save()
            canvas.scale(1f, 0.42f, specCx, lensRect.top + lensRect.height() * 0.26f)
            canvas.drawCircle(specCx, lensRect.top + lensRect.height() * 0.26f, specW, specularPaint)
            canvas.restore()
            // 底部焦散弧
            causticPaint.alpha = (120 * a).toInt()
            val causticRect = RectF(lensRect).apply { inset(dpF(4f), dpF(2.5f)) }
            canvas.drawArc(causticRect, 18f, 144f, false, causticPaint)
            // 折射描边：上亮下暗
            lensRimPaint.shader = LinearGradient(
                lensRect.left, lensRect.top, lensRect.left, lensRect.bottom,
                intArrayOf(
                    Color.argb((215 * a).toInt(), 255, 255, 255),
                    Color.argb((70 * a).toInt(), 186, 230, 253),
                    Color.argb((46 * a).toInt(), 15, 23, 42)
                ), null, Shader.TileMode.CLAMP
            )
            canvas.drawRoundRect(lensRect, lensRadius, lensRadius, lensRimPaint)
        }
        canvas.restore()

        // 胶囊折射双描边：外亮边（左上亮、右下暗）+ 内暗边
        rimPaint.shader = LinearGradient(
            0f, 0f, width.toFloat(), height.toFloat(),
            intArrayOf(
                Color.argb(220, 255, 255, 255),
                Color.argb(96, 186, 230, 253),
                Color.argb(44, 15, 23, 42)
            ), null, Shader.TileMode.CLAMP
        )
        canvas.drawRoundRect(rect, radius, radius, rimPaint)
        val inner = RectF(rect).apply { inset(dpF(1.6f), dpF(1.6f)) }
        canvas.drawRoundRect(inner, radius - dpF(1.6f), radius - dpF(1.6f), innerRimPaint)
    }

    // ---------------- 动效 ----------------

    /** 弹簧滑动：中心与宽度以 Overshoot 过冲到目标段，透明度快速升满。 */
    private fun animateLensTo(index: Int, fromX: Float?, durationMs: Long, overshoot: Float) {
        lensAnimator?.cancel()
        fadeAnimator?.cancel()
        val startCenter = if (lensAlpha < 0.05f && fromX != null) fromX else lensCenterX
        val startWidth = if (lensAlpha < 0.05f) segmentLensWidth(index) * 0.55f else lensWidth
        val startAlpha = lensAlpha
        val endCenter = segmentCenter(index)
        val endWidth = segmentLensWidth(index)
        lensAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = durationMs
            interpolator = OvershootInterpolator(overshoot)
            addUpdateListener { anim ->
                val f = anim.animatedValue as Float
                lensCenterX = startCenter + (endCenter - startCenter) * f
                lensWidth = startWidth + (endWidth - startWidth) * f
                lensAlpha = (startAlpha + (1f - startAlpha) * f.coerceIn(0f, 1f)).coerceIn(0f, 1f)
                invalidate()
            }
            start()
        }
    }

    /** 松手定格：回弹到段中心（拉伸/高光偏移归零）后淡出。 */
    private fun settleAndFade(index: Int) {
        lensAnimator?.cancel()
        decayAnimator?.cancel()
        val startCenter = lensCenterX
        val startWidth = lensWidth * lensStretch
        val startShift = highlightShift
        val endCenter = segmentCenter(index)
        val endWidth = segmentLensWidth(index)
        lensAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 260
            interpolator = OvershootInterpolator(2.2f)
            addUpdateListener { anim ->
                val f = anim.animatedValue as Float
                lensCenterX = startCenter + (endCenter - startCenter) * f
                lensWidth = startWidth + (endWidth - startWidth) * f
                lensStretch = 1f
                highlightShift = startShift * (1f - f.coerceIn(0f, 1f))
                invalidate()
            }
            start()
        }
        fadeLens(delayMs = 240)
    }

    private fun fadeLens(delayMs: Long = 0) {
        fadeAnimator?.cancel()
        val startAlpha = lensAlpha
        fadeAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 220
            startDelay = delayMs
            addUpdateListener { anim ->
                val f = anim.animatedValue as Float
                lensAlpha = startAlpha * (1f - f)
                if (lensAlpha <= 0.01f) {
                    lensAlpha = 0f
                    lensStretch = 1f
                    highlightShift = 0f
                }
                invalidate()
            }
            start()
        }
    }

    /** 滑动拉伸/高光偏移衰减回静止形态（只在触摸期间运行）。 */
    private fun decayStretch() {
        decayAnimator?.cancel()
        val startStretch = lensStretch
        val startShift = highlightShift
        decayAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 200
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                val f = anim.animatedValue as Float
                lensStretch = startStretch + (1f - startStretch) * f
                highlightShift = startShift * (1f - f)
                invalidate()
            }
            start()
        }
    }

    // ---------------- 触摸 ----------------

    override fun onInterceptTouchEvent(event: MotionEvent): Boolean {
        // 胶囊统一处理按下/滑动/松手，按钮不直接收触摸（防误拖面板）。
        return event.actionMasked == MotionEvent.ACTION_DOWN
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                touching = true
                lastTouchX = event.x
                lastTouchTimeMs = SystemClock.elapsedRealtime()
                targetIndex = segmentIndexAt(event.x)
                if (targetIndex >= 0) {
                    animateLensTo(targetIndex, fromX = event.x, durationMs = 280, overshoot = 1.6f)
                }
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (!touching) return true
                val now = SystemClock.elapsedRealtime()
                val dt = (now - lastTouchTimeMs).coerceAtLeast(1L)
                val velocityX = (event.x - lastTouchX) / dt * 1000f // px/s
                lastTouchX = event.x
                lastTouchTimeMs = now
                val index = segmentIndexAt(event.x)
                if (index >= 0 && index != targetIndex) {
                    // 跨按钮：弹簧过冲滑到新段，轻触感确认换段
                    targetIndex = index
                    performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    animateLensTo(index, fromX = null, durationMs = 230, overshoot = 1.9f)
                } else if (index >= 0) {
                    // 同段磁吸微偏：滑块被手指轻轻拉向一侧
                    lensAnimator?.cancel()
                    val center = segmentCenter(index)
                    lensCenterX = center + (event.x - center) * 0.16f
                    lensWidth = segmentLensWidth(index)
                    lensAlpha = 1f
                    invalidate()
                }
                // 快速滑动：沿运动方向拉伸 + 高光偏移，随后衰减
                val stretch = 1f + (abs(velocityX) / 5200f).coerceAtMost(0.30f)
                if (stretch > lensStretch) lensStretch = stretch
                highlightShift = (velocityX * 0.012f).coerceIn(-dpF(16f), dpF(16f))
                decayStretch()
                invalidate()
                return true
            }
            MotionEvent.ACTION_UP -> {
                touching = false
                val inside = event.x >= -dpF(6f) && event.x <= width + dpF(6f) &&
                    event.y >= -dpF(10f) && event.y <= height + dpF(10f)
                val index = if (inside) segmentIndexAt(event.x) else -1
                if (index >= 0) {
                    // 松手触发手指停留的按钮；滑块回弹定格后淡出
                    targetIndex = index
                    segments().getOrNull(index)?.performClick()
                    settleAndFade(index)
                } else {
                    // 滑出胶囊松手：不触发，滑块直接淡出
                    fadeLens()
                }
                performClick()
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                touching = false
                fadeLens()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    override fun onDetachedFromWindow() {
        lensAnimator?.cancel()
        fadeAnimator?.cancel()
        decayAnimator?.cancel()
        lensAlpha = 0f
        touching = false
        super.onDetachedFromWindow()
    }
}

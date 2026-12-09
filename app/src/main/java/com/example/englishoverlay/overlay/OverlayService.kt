package com.example.englishoverlay.overlay

import android.animation.ValueAnimator
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.Rect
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
import android.view.Choreographer
import android.view.HapticFeedbackConstants
import android.view.VelocityTracker
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.animation.AnticipateInterpolator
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
import com.example.englishoverlay.common.AnimationHint
import com.example.englishoverlay.common.AppState
import com.example.englishoverlay.common.HighRefresh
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
    private var panelHeader: View? = null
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

    // ---- V4.6 整体悬浮窗拖动玻璃动效（大幅增强）----
    // V4.5 参数太克制真机几乎看不见；V4.6 拉开幅度：倾斜 ±4°、沿运动
    // 方向拉伸最高约 3.5%、垂直反向压缩约 1.5%、浮起放大 3%、阴影
    // dp16->dp44、高光大幅偏移 + sheen 扫光（拖动开始/松手各一次）、
    // 折射描边随速度变亮、内容视差。松手弹簧（阻尼比约 0.5）可见过冲。
    // 帧循环只在拖动/回弹期间运行，静止零动画零重绘。
    private var panelDragFxRunning = false
    private var panelDragFxLastNanos = 0L
    private var panelDragActive = false      // 手指拖动中（目标值跟随速度）
    private var panelFxRotation = 0f        // 当前倾斜角（度，钳制 ±4）
    private var panelFxScaleX = 1f
    private var panelFxScaleY = 1f
    private var panelFxElevation = 0f       // 当前阴影高度 px（静止 dp16）
    private var panelFxShiftX = 0f          // 高光偏移 -1..1
    private var panelFxShiftY = 0f
    private var panelFxTargetRotation = 0f
    private var panelFxTargetScaleX = 1f
    private var panelFxTargetScaleY = 1f
    private var panelFxTargetShiftX = 0f
    private var panelFxTargetShiftY = 0f
    private var panelFxRimGlow = 0f         // 折射描边亮度 0..1（随拖动速度）
    private var panelFxTargetRimGlow = 0f
    // 松手弹簧速度（rotation/scale/elevation 各一份）
    private var panelFxVelRotation = 0f
    private var panelFxVelScaleX = 0f
    private var panelFxVelScaleY = 0f
    private var panelFxVelElevation = 0f
    private val panelDragFxCallback = Choreographer.FrameCallback { t -> onPanelDragFxFrame(t) }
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
        ballView?.let {
            HighRefresh.clearSurfaceFrameRate(it)
            runCatching { windowManager.removeView(it) }
        }
        panelView?.let {
            HighRefresh.clearSurfaceFrameRate(it)
            runCatching { windowManager.removeView(it) }
        }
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
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            // 144 帧优化：窗口高刷投票（实际申请 min(144, 设备最高刷新率)）。
            // 只是向系统投票，最终刷新率由系统调度/用户设置决定。
            HighRefresh.applyPreferredRefreshRate(this, this@OverlayService)
        }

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
        panelHeader = view.findViewById(R.id.panelHeader)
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
            resetPanelDragFx()
            stopRealtimeRecognize()
            runCatching { SpeechHub.manager.stop() }
            panelView?.let { panel ->
                HighRefresh.clearSurfaceFrameRate(panel)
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
        resetPanelDragFx()
        panel.animate().cancel()
        ball.animate().cancel()
        // 展开动画期间对面板窗口 Surface 投高帧率票（API 30+/31+）。
        HighRefresh.requestSurfaceFrameRate(panel, HighRefresh.targetFps(this))
        // V4.6 展开：以悬浮球中心为变换轴，面板弹性长出（scale 0.7->1
        // 过冲、alpha、高光扫过、折射边亮起后衰减），球同步收缩消失。
        val panelH = panel.height.takeIf { it > 0 } ?: dp(190)
        val ballCx = (ballParams?.x ?: 0) + (ballView?.width?.takeIf { it > 0 } ?: dp(64)) / 2f
        val ballCy = (ballParams?.y ?: 0) + (ballView?.height?.takeIf { it > 0 } ?: dp(64)) / 2f
        panel.pivotX = (ballCx - (panelParams?.x ?: 0)).coerceIn(0f, panelWidth().toFloat())
        panel.pivotY = (ballCy - (panelParams?.y ?: 0)).coerceIn(0f, panelH.toFloat())
        panel.visibility = View.VISIBLE
        panel.alpha = 0f
        panel.scaleX = 0.7f
        panel.scaleY = 0.7f
        panel.elevation = dp(16).toFloat()
        panelBorder?.rimGlow = 1f
        panel.invalidate()
        panel.animate().alpha(1f).scaleX(1f).scaleY(1f)
            .setDuration(430)
            .setInterpolator(OvershootInterpolator(1.9f))
            .start()
        ball.animate().alpha(0f).scaleX(0.5f).scaleY(0.5f)
            .setDuration(200)
            .withEndAction { ball.visibility = View.GONE }
            .start()
        startSheenAnimation(decayRimGlow = true)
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
        resetPanelDragFx()
        ScreenCaptureService.onPanelCollapsed()
        panel.animate().cancel()
        ball.animate().cancel()
        // V4.6 收起：以悬浮球中心为轴反向收缩回球（先微胀再收），
        // 折射边亮起；球延迟弹性长回。
        val panelH = panel.height.takeIf { it > 0 } ?: dp(190)
        val ballCx = (ballParams?.x ?: 0) + (ballView?.width?.takeIf { it > 0 } ?: dp(64)) / 2f
        val ballCy = (ballParams?.y ?: 0) + (ballView?.height?.takeIf { it > 0 } ?: dp(64)) / 2f
        panel.pivotX = (ballCx - (panelParams?.x ?: 0)).coerceIn(0f, panelWidth().toFloat())
        panel.pivotY = (ballCy - (panelParams?.y ?: 0)).coerceIn(0f, panelH.toFloat())
        panelBorder?.rimGlow = 0.85f
        panel.invalidate()
        startSheenAnimation(decayRimGlow = true)
        panel.animate().alpha(0f).scaleX(0.7f).scaleY(0.7f)
            .setDuration(320)
            .setInterpolator(AnticipateInterpolator(1.1f))
            .withEndAction {
                panel.visibility = View.GONE
                // 收起后恢复默认帧率投票，避免常驻高刷耗电。
                HighRefresh.clearSurfaceFrameRate(panel)
                AppState.panelRectNorm = null
                publishBallNorm()
                isPanelVisible = false
                panelBorder?.rimGlow = 0f
                stopSheenAnimation()
            }
            .start()
        ball.visibility = View.VISIBLE
        ball.alpha = 0f
        ball.scaleX = 0.5f
        ball.scaleY = 0.5f
        ball.animate().alpha(1f).scaleX(1f).scaleY(1f)
            .setStartDelay(70)
            .setDuration(400)
            .setInterpolator(OvershootInterpolator(2.2f))
            .start()
    }

    // ---------------- 悬浮球动画 ----------------

    /** 扫描音波：双圈交替扩散淡出。 */
    private fun startScanAnimation() {
        if (scanAnimator?.isRunning == true) return
        ballView?.let { HighRefresh.requestSurfaceFrameRate(it, HighRefresh.targetFps(this)) }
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
        ballView?.let { HighRefresh.clearSurfaceFrameRate(it) }
        ringInner?.alpha = 0f
        ringOuter?.alpha = 0f
    }

    /** 识别到新英文时球体绿色闪烁 + 弹性放大。 */
    private fun flashBallSuccess() {
        val core = ballCore ?: return
        if (ballView?.visibility != View.VISIBLE) return
        successRestore?.let { mainHandler.removeCallbacks(it) }
        ballView?.let { HighRefresh.requestSurfaceFrameRate(it, HighRefresh.targetFps(this)) }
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
            if (scanAnimator?.isRunning != true) {
                ballView?.let { HighRefresh.clearSurfaceFrameRate(it) }
            }
        }
        successRestore = restore
        mainHandler.postDelayed(restore, 700)
    }

    /**
     * 面板展开时一道高光扫过玻璃表面（一次性，约 700ms 后停止）。
     * 静止时零动画、零重绘，对齐 Liquid Glass 的静止零渲染原则。
     */
    /**
     * 一道 sheen 扫光。展开/收起时 [decayRimGlow] 让折射边亮起后随
     * 扫光衰减；拖动开始/松手时 rimGlow 由拖动帧循环接管，不在此衰减。
     */
    private fun startSheenAnimation(decayRimGlow: Boolean = false) {
        sheenAnimator?.cancel()
        sheenAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 650
            addUpdateListener { anim ->
                val t = anim.animatedValue as Float
                panelBorder?.sheen = t
                if (decayRimGlow) panelBorder?.rimGlow = 1f - t
                panelView?.invalidate()
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    // 展开动画结束且胶囊未在滑动：恢复默认帧率投票，
                    // 静止展开不常驻高刷；滑动时胶囊会重新投票。
                    if (capsuleBar?.isTouchingOrAnimating != true && !panelDragFxRunning) {
                        panelView?.let { HighRefresh.clearSurfaceFrameRate(it) }
                    }
                }
            })
            start()
        }
    }

    private fun stopSheenAnimation() {
        sheenAnimator?.cancel()
        sheenAnimator = null
        panelBorder?.sheen = -1f
    }

    /** V4.6 悬浮球按压：明显收缩到约 0.9，松手弹簧弹回（可见过冲）。 */
    private fun onBallPress(pressed: Boolean) {
        val core = ballCore ?: return
        if (pressed) {
            ballView?.let { HighRefresh.requestSurfaceFrameRate(it, HighRefresh.targetFps(this)) }
            highlightAnimator?.cancel()
            core.animate().cancel()
            core.animate().scaleX(0.9f).scaleY(0.9f).setDuration(140)
                .setInterpolator(DecelerateInterpolator()).start()
        } else {
            core.animate().cancel()
            core.animate().scaleX(1f).scaleY(1f).setDuration(480)
                .setInterpolator(OvershootInterpolator(3.4f)).start()
            animateHighlightHome()
        }
    }

    /**
     * V4.6 拖动：高光大幅朝运动方向偏移，球体沿速度分量液态拉伸
     * （单轴最高约 +8%、垂直反向压缩），浮起基准 1.03；只在变化
     * 明显时重绘。vx/vy 为单次 MOVE 的像素位移。
     */
    private fun onBallDragVelocity(vx: Float, vy: Float) {
        val glass = ballGlass ?: return
        val core = ballCore ?: return
        val tx = (vx / dp(13)).coerceIn(-1f, 1f)
        val ty = (vy / dp(13)).coerceIn(-1f, 1f)
        if (kotlin.math.abs(tx - glass.highlightX) > 0.03f ||
            kotlin.math.abs(ty - glass.highlightY) > 0.03f
        ) {
            glass.highlightX = tx
            glass.highlightY = ty
            core.invalidate()
        }
        val stretchX = (kotlin.math.abs(vx) / dp(80)).coerceAtMost(0.08f)
        val stretchY = (kotlin.math.abs(vy) / dp(80)).coerceAtMost(0.08f)
        core.animate().cancel()
        core.scaleX = 1.03f + stretchX - stretchY * 0.55f
        core.scaleY = 1.03f + stretchY - stretchX * 0.55f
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
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    // 按压/拖动动效结束：球窗口恢复默认帧率投票。
                    if (scanAnimator?.isRunning != true) {
                        ballView?.let { HighRefresh.clearSurfaceFrameRate(it) }
                    }
                }
            })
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
        var tracker: VelocityTracker? = null
        val listener = View.OnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    startX = params.x
                    startY = params.y
                    dragging = false
                    tracker?.recycle()
                    tracker = VelocityTracker.obtain().also { it.addMovement(event) }
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    tracker?.addMovement(event)
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    if (!dragging && abs(dx) + abs(dy) > dp(10)) {
                        dragging = true
                        isPanelDragging = true // 拖动期间禁止隐藏截帧，防闪烁
                        beginPanelDragFx()
                    }
                    if (dragging) {
                        tracker?.computeCurrentVelocity(1000)
                        updatePanelDragFxTargets(
                            tracker?.xVelocity ?: 0f,
                            tracker?.yVelocity ?: 0f
                        )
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
                    tracker?.recycle()
                    tracker = null
                    if (dragging) {
                        // 拖动结束：记录时刻（其后 1 秒内禁止隐藏截帧），
                        // 面板换了位置，允许重新做一次隐藏兜底检查；
                        // 玻璃动效弹簧回弹到静止形态（与位置停留无关，不吸附）。
                        lastPanelDragEndAtMs = SystemClock.elapsedRealtime()
                        ScreenCaptureService.onPanelExpandedOrMoved()
                        endPanelDragFx()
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

    // ---------------- V4.6 面板拖动玻璃动效（大幅增强） ----------------

    /** 拖动越过阈值：浮起（阴影目标加深）、投高帧率票、启动帧循环。 */
    private fun beginPanelDragFx() {
        val panel = panelView ?: return
        panel.animate().cancel()
        // 以面板中心为变换轴（此时 scale=1/rotation=0，切换无跳变）
        if (panel.width > 0) panel.pivotX = panel.width / 2f
        if (panel.height > 0) panel.pivotY = panel.height / 2f
        if (panelFxElevation <= 0f) panelFxElevation = dp(16).toFloat()
        panelDragActive = true
        panelFxVelRotation = 0f
        panelFxVelScaleX = 0f
        panelFxVelScaleY = 0f
        panelFxVelElevation = 0f
        HighRefresh.requestSurfaceFrameRate(panel, HighRefresh.targetFps(this))
        if (!panelDragFxRunning) {
            panelDragFxRunning = true
            panelDragFxLastNanos = 0L
            Choreographer.getInstance().postFrameCallback(panelDragFxCallback)
        }
        // 拖动开始一道 sheen 扫光（rimGlow 由帧循环按速度接管）
        startSheenAnimation()
    }

    /**
     * V4.6 拖动速度 -> 动效目标（幅度拉开到明显可见）：
     * 横向速度倾斜 ±4°；沿运动方向拉伸最高约 +3.5%、垂直反向
     * 压缩约 1.5%；整体浮起放大 3%；高光大幅偏移（速度约
     * 1400px/s 即饱和）；折射描边亮度随速度模长升至 1。
     * 位置仍 1:1 跟手（窗口坐标由拖动监听直接决定），动效只是形态层。
     */
    private fun updatePanelDragFxTargets(vx: Float, vy: Float) {
        panelFxTargetRotation = (vx * 0.0022f).coerceIn(-4f, 4f)
        val stretchX = (abs(vx) / 90000f).coerceAtMost(0.035f)
        val stretchY = (abs(vy) / 90000f).coerceAtMost(0.035f)
        val compressX = (abs(vy) / 160000f).coerceAtMost(0.015f)
        val compressY = (abs(vx) / 160000f).coerceAtMost(0.015f)
        panelFxTargetScaleX = 1.03f + stretchX - compressX
        panelFxTargetScaleY = 1.03f + stretchY - compressY
        panelFxTargetShiftX = (vx / 1400f).coerceIn(-1f, 1f)
        panelFxTargetShiftY = (vy / 1400f).coerceIn(-1f, 1f)
        val speed = kotlin.math.sqrt(vx * vx + vy * vy)
        panelFxTargetRimGlow = (0.35f + speed / 2600f).coerceIn(0f, 1f)
    }

    /** 松手：目标回静止，帧循环切弹簧物理回弹（轻微过冲）。 */
    private fun endPanelDragFx() {
        panelDragActive = false
        panelFxTargetRotation = 0f
        panelFxTargetScaleX = 1f
        panelFxTargetScaleY = 1f
        panelFxTargetShiftX = 0f
        panelFxTargetShiftY = 0f
        panelFxTargetRimGlow = 0f
        // 松手再扫一道 sheen，与弹簧回弹并行
        startSheenAnimation()
        // 弹簧初速度清零，由当前位置与目标的位移自然产生回弹
        panelFxVelRotation = 0f
        panelFxVelScaleX = 0f
        panelFxVelScaleY = 0f
        panelFxVelElevation = 0f
        if (!panelDragFxRunning && panelView != null) {
            panelDragFxRunning = true
            panelDragFxLastNanos = 0L
            Choreographer.getInstance().postFrameCallback(panelDragFxCallback)
        }
    }

    /** 立即复位拖动动效（收起/授权撤销/展开前调用，防残留倾斜）。 */
    private fun resetPanelDragFx() {
        panelDragFxRunning = false
        panelDragActive = false
        Choreographer.getInstance().removeFrameCallback(panelDragFxCallback)
        panelFxRotation = 0f
        panelFxScaleX = 1f
        panelFxScaleY = 1f
        panelFxShiftX = 0f
        panelFxShiftY = 0f
        panelFxRimGlow = 0f
        panelFxTargetRimGlow = 0f
        panelFxElevation = dp(16).toFloat()
        panelBorder?.dragShiftX = 0f
        panelBorder?.dragShiftY = 0f
        panelBorder?.rimGlow = 0f
        applyPanelParallax(0f, 0f)
        panelView?.let { panel ->
            panel.rotation = 0f
            panel.elevation = dp(16).toFloat()
            // scaleX/scaleY 不在此强制：展开/收起动画自行接管
        }
    }

    private fun onPanelDragFxFrame(frameTimeNanos: Long) {
        if (!panelDragFxRunning) return
        val panel = panelView
        if (panel == null) {
            panelDragFxRunning = false
            return
        }
        val dt = if (panelDragFxLastNanos == 0L) {
            1f / HighRefresh.targetFps(this).coerceAtLeast(30f)
        } else {
            ((frameTimeNanos - panelDragFxLastNanos) / 1_000_000_000f)
                .coerceIn(0.001f, 0.05f)
        }
        panelDragFxLastNanos = frameTimeNanos
        val restElevation = dp(16).toFloat()
        val liftElevation = dp(44).toFloat()

        if (panelDragActive) {
            // 拖动中：指数平滑跟随速度目标（k 与帧率无关），形态连续无跳变
            fun smooth(cur: Float, target: Float, k: Float): Float {
                val f = 1f - kotlin.math.exp(-k * dt)
                return cur + (target - cur) * f
            }
            panelFxRotation = smooth(panelFxRotation, panelFxTargetRotation, 14f)
            panelFxScaleX = smooth(panelFxScaleX, panelFxTargetScaleX, 14f)
            panelFxScaleY = smooth(panelFxScaleY, panelFxTargetScaleY, 14f)
            panelFxShiftX = smooth(panelFxShiftX, panelFxTargetShiftX, 12f)
            panelFxShiftY = smooth(panelFxShiftY, panelFxTargetShiftY, 12f)
            panelFxRimGlow = smooth(panelFxRimGlow, panelFxTargetRimGlow, 12f)
            panelFxElevation = smooth(panelFxElevation, liftElevation, 12f)
        } else {
            // 松手弹簧：a = k(target-x) - c*v，k=260、阻尼比约 0.5
            // （c=2*0.5*sqrt(260)≈16.1），可见过冲的液态回弹，
            // 约 350-450ms 落定；高光偏移/描边亮度指数衰减回 0。
            val stiffness = 260f
            val damping = 16.1f
            // 四个量各自半隐式欧拉积分（不用 Pair，帧内零分配）
            panelFxVelRotation +=
                (stiffness * (0f - panelFxRotation) - damping * panelFxVelRotation) * dt
            panelFxRotation += panelFxVelRotation * dt
            panelFxVelScaleX +=
                (stiffness * (1f - panelFxScaleX) - damping * panelFxVelScaleX) * dt
            panelFxScaleX += panelFxVelScaleX * dt
            panelFxVelScaleY +=
                (stiffness * (1f - panelFxScaleY) - damping * panelFxVelScaleY) * dt
            panelFxScaleY += panelFxVelScaleY * dt
            panelFxVelElevation +=
                (stiffness * (restElevation - panelFxElevation) -
                    damping * panelFxVelElevation) * dt
            panelFxElevation += panelFxVelElevation * dt
            val f = 1f - kotlin.math.exp(-9f * dt)
            panelFxShiftX += (0f - panelFxShiftX) * f
            panelFxShiftY += (0f - panelFxShiftY) * f
            panelFxRimGlow += (0f - panelFxRimGlow) * f
        }

        panel.rotation = panelFxRotation
        panel.scaleX = panelFxScaleX
        panel.scaleY = panelFxScaleY
        panel.elevation = panelFxElevation
        // 内容视差：标题/文本与胶囊反向微移，营造玻璃厚度感
        applyPanelParallax(panelFxShiftX, panelFxShiftY)
        val border = panelBorder
        if (border != null &&
            (abs(border.dragShiftX - panelFxShiftX) > 0.01f ||
                abs(border.dragShiftY - panelFxShiftY) > 0.01f ||
                abs(border.rimGlow - panelFxRimGlow) > 0.01f)
        ) {
            border.dragShiftX = panelFxShiftX
            border.dragShiftY = panelFxShiftY
            border.rimGlow = panelFxRimGlow
            panel.invalidate()
        }

        val settled = !panelDragActive &&
            abs(panelFxRotation) < 0.02f && abs(panelFxVelRotation) < 0.5f &&
            abs(panelFxScaleX - 1f) < 0.0008f && abs(panelFxScaleY - 1f) < 0.0008f &&
            abs(panelFxElevation - restElevation) < 0.5f &&
            abs(panelFxShiftX) < 0.01f && abs(panelFxShiftY) < 0.01f &&
            panelFxRimGlow < 0.01f
        if (settled) {
            // 精确复位静止形态，停帧循环、清帧率投票（静止零重绘）
            panelFxRotation = 0f
            panelFxScaleX = 1f
            panelFxScaleY = 1f
            panelFxShiftX = 0f
            panelFxShiftY = 0f
            panelFxRimGlow = 0f
            panelFxElevation = restElevation
            panel.rotation = 0f
            panel.scaleX = 1f
            panel.scaleY = 1f
            panel.elevation = restElevation
            panelBorder?.dragShiftX = 0f
            panelBorder?.dragShiftY = 0f
            panelBorder?.rimGlow = 0f
            applyPanelParallax(0f, 0f)
            panel.invalidate()
            panelDragFxRunning = false
            if (capsuleBar?.isTouchingOrAnimating != true) {
                HighRefresh.clearSurfaceFrameRate(panel)
            }
            return
        }
        Choreographer.getInstance().postFrameCallback(panelDragFxCallback)
    }

    /**
     * V4.6 内容视差：标题/英文/翻译反向微移（最高约 2dp/1.5dp），
     * 胶囊同向微移（约 1.2dp），与高光层错动营造玻璃厚度。
     * 只改 translation，不触发布局；静止时归零。
     */
    private fun applyPanelParallax(shiftX: Float, shiftY: Float) {
        val contentX = -shiftX * dp(2)
        val contentY = -shiftY * dp(2) * 0.75f
        panelHeader?.translationX = contentX
        panelHeader?.translationY = contentY
        tvEnglish?.translationX = contentX
        tvEnglish?.translationY = contentY
        tvTranslation?.translationX = contentX
        tvTranslation?.translationY = contentY
        capsuleBar?.translationX = shiftX * dp(1) * 1.2f
        capsuleBar?.translationY = shiftY * dp(1) * 0.9f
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

    /** 拖动高光偏移 -1..1：顶部高光/折射随拖动方向大幅移动（V4.6）。 */
    var dragShiftX: Float = 0f
    var dragShiftY: Float = 0f

    /** V4.6 折射描边亮度 0..1：拖动速度/展开收起时升至 1，静止为 0。 */
    var rimGlow: Float = 0f

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val highlightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val causticPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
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
    // V4.6 rimGlow 专用：外圈发光描边 + 高光叠加（alpha 随 rimGlow 调制）
    private val rimGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.argb(255, 186, 230, 253)
    }
    private val glowHighlightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

    // 144 帧零分配：RectF/Path/渐变全部缓存，bounds 变化时才重建；
    // sheen 扫光渐变用 Matrix 平移复用，draw 内不创建对象。
    private val rect = RectF()
    private val innerRect = RectF()
    private val clipPath = Path()
    private val sheenMatrix = Matrix()
    private val highlightMatrix = Matrix()
    private var highlightGradient: LinearGradient? = null
    private var sheenGradient: LinearGradient? = null
    private var sheenBandW = 0f

    override fun onBoundsChange(bounds: Rect) {
        super.onBoundsChange(bounds)
        val b = bounds
        rect.set(b.left + strokePx, b.top + strokePx, b.right - strokePx, b.bottom - strokePx)
        innerRect.set(rect)
        innerRect.inset(strokePx * 1.6f, strokePx * 1.6f)
        clipPath.reset()
        clipPath.addRoundRect(rect, cornerRadiusPx, cornerRadiusPx, Path.Direction.CW)
        fillPaint.shader = LinearGradient(
            b.left.toFloat(), b.top.toFloat(), b.right.toFloat(), b.bottom.toFloat(),
            intArrayOf(
                Color.parseColor("#8C3D5878"),
                Color.parseColor("#732A3F5C"),
                Color.parseColor("#661A2A44")
            ), null, Shader.TileMode.CLAMP
        )
        highlightGradient = LinearGradient(
            b.left.toFloat(), b.top.toFloat(), b.left.toFloat(), b.top + b.height() * 0.38f,
            intArrayOf(
                Color.argb(118, 255, 255, 255),
                Color.argb(38, 255, 255, 255),
                Color.argb(0, 255, 255, 255)
            ), floatArrayOf(0f, 0.35f, 1f), Shader.TileMode.CLAMP
        )
        highlightPaint.shader = highlightGradient
        causticPaint.shader = LinearGradient(
            b.left.toFloat(), b.bottom - b.height() * 0.22f,
            b.left.toFloat(), b.bottom.toFloat(),
            intArrayOf(Color.argb(0, 165, 243, 252), Color.argb(52, 165, 243, 252)),
            null, Shader.TileMode.CLAMP
        )
        rimPaint.shader = LinearGradient(
            b.left.toFloat(), b.top.toFloat(), b.right.toFloat(), b.bottom.toFloat(),
            intArrayOf(
                Color.argb(255, 255, 255, 255),
                Color.argb(165, 186, 230, 253),
                Color.argb(70, 15, 23, 42)
            ), null, Shader.TileMode.CLAMP
        )
        // sheen 基准渐变：以 0 为中心、带宽为单位，draw 时 Matrix 平移。
        sheenBandW = b.width() * 0.55f
        sheenGradient = LinearGradient(
            -sheenBandW, b.top.toFloat(), sheenBandW, b.bottom.toFloat(),
            intArrayOf(
                Color.argb(0, 255, 255, 255),
                Color.argb(115, 255, 255, 255),
                Color.argb(0, 255, 255, 255)
            ), null, Shader.TileMode.CLAMP
        )
        sheenPaint.shader = sheenGradient
    }

    override fun draw(canvas: Canvas) {
        val b = bounds
        // 半透明玻璃填充（更通透，透出面板后方内容但不模糊整屏）
        canvas.drawRoundRect(rect, cornerRadiusPx, cornerRadiusPx, fillPaint)
        // 顶部玻璃高光（拖动时随方向偏移，Matrix 平移缓存渐变零分配）
        if (dragShiftX != 0f || dragShiftY != 0f) {
            highlightMatrix.setTranslate(
                dragShiftX * b.width() * 0.22f,
                dragShiftY * b.height() * 0.14f
            )
            highlightGradient?.setLocalMatrix(highlightMatrix)
        } else {
            highlightGradient?.setLocalMatrix(null)
        }
        canvas.drawRoundRect(rect, cornerRadiusPx, cornerRadiusPx, highlightPaint)
        // V4.6 rimGlow：顶部高光再叠一层提亮，玻璃面随速度「亮起来」
        if (rimGlow > 0.01f) {
            glowHighlightPaint.shader = highlightGradient
            glowHighlightPaint.alpha = (rimGlow * 200f).toInt().coerceIn(0, 255)
            canvas.drawRoundRect(rect, cornerRadiusPx, cornerRadiusPx, glowHighlightPaint)
        }
        // 底部焦散：下边缘一道柔和的青白反光，模拟光线穿过玻璃底部汇聚。
        canvas.drawRoundRect(rect, cornerRadiusPx, cornerRadiusPx, causticPaint)
        // 展开时高光扫过（Matrix 平移缓存渐变，零分配）
        if (sheen in 0f..1f) {
            canvas.save()
            canvas.clipPath(clipPath)
            val cx = b.left - sheenBandW + (b.width() + sheenBandW * 2) * sheen
            sheenMatrix.setTranslate(cx, 0f)
            sheenGradient?.setLocalMatrix(sheenMatrix)
            canvas.drawRect(
                cx - sheenBandW, b.top.toFloat(), cx + sheenBandW, b.bottom.toFloat(), sheenPaint
            )
            canvas.restore()
        }
        // 边缘折射：外圈描边上/左高光、底部转暗
        canvas.drawRoundRect(rect, cornerRadiusPx, cornerRadiusPx, rimPaint)
        // V4.6 折射边发光：rimGlow 越高描边越亮越粗（速度调制）
        if (rimGlow > 0.01f) {
            rimGlowPaint.strokeWidth = strokePx * (1.6f + 2.2f * rimGlow)
            rimGlowPaint.alpha = (rimGlow * 215f).toInt().coerceIn(0, 255)
            canvas.drawRoundRect(rect, cornerRadiusPx, cornerRadiusPx, rimGlowPaint)
        }
        // 内圈暗边，增强玻璃厚度感
        canvas.drawRoundRect(
            innerRect, cornerRadiusPx - strokePx * 1.6f, cornerRadiusPx - strokePx * 1.6f,
            innerRimPaint
        )
    }

    override fun setAlpha(alpha: Int) {
        fillPaint.alpha = alpha
        highlightPaint.alpha = alpha
        causticPaint.alpha = alpha
        rimPaint.alpha = alpha
        innerRimPaint.alpha = alpha
        sheenPaint.alpha = alpha
        // rimGlowPaint/glowHighlightPaint 的 alpha 在 draw 内按 rimGlow 调制，
        // 不在此覆盖（展开 alpha 动画期间发光层略提前显现，可接受）。
    }

    override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) {
        fillPaint.colorFilter = colorFilter
        highlightPaint.colorFilter = colorFilter
        causticPaint.colorFilter = colorFilter
        rimPaint.colorFilter = colorFilter
        innerRimPaint.colorFilter = colorFilter
        sheenPaint.colorFilter = colorFilter
        rimGlowPaint.colorFilter = colorFilter
        glowHighlightPaint.colorFilter = colorFilter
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

    // 144 帧零分配：渐变以原点为基准缓存，draw 时 Matrix 平移/缩放复用；
    // RectF 缓存，bounds 变化时才重建。success 两套填充渐变预建切换。
    private val arcRect = RectF()
    private val ovalRect = RectF()
    private val fillMatrix = Matrix()
    private val specularMatrix = Matrix()
    private var fillGradientNormal: RadialGradient? = null
    private var fillGradientSuccess: RadialGradient? = null
    private var specularGradient: RadialGradient? = null
    private var radius = 0f

    override fun onBoundsChange(bounds: Rect) {
        super.onBoundsChange(bounds)
        val b = bounds
        radius = min(b.width(), b.height()) / 2f
        val r = radius
        // 基准径向渐变：中心原点、半径 1，draw 时按高光位置 Matrix 变换。
        fillGradientNormal = RadialGradient(
            0f, 0f, 1f,
            intArrayOf(
                Color.parseColor("#B38EEBFF"),
                Color.parseColor("#8C38BDF8"),
                Color.parseColor("#995B21B6")
            ),
            floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP
        )
        fillGradientSuccess = RadialGradient(
            0f, 0f, 1f,
            intArrayOf(
                Color.parseColor("#D96EE7B7"),
                Color.parseColor("#B310B981"),
                Color.parseColor("#CC065F46")
            ),
            floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP
        )
        specularGradient = RadialGradient(
            0f, 0f, 1f,
            intArrayOf(Color.argb(245, 255, 255, 255), Color.argb(0, 255, 255, 255)),
            null, Shader.TileMode.CLAMP
        )
        specularPaint.shader = specularGradient
        rimPaint.shader = LinearGradient(
            b.left.toFloat(), b.top.toFloat(), b.right.toFloat(), b.bottom.toFloat(),
            intArrayOf(
                Color.argb(235, 255, 255, 255),
                Color.argb(120, 186, 230, 253),
                Color.argb(60, 30, 27, 75)
            ), null, Shader.TileMode.CLAMP
        )
        innerRimPaint.strokeWidth = r * 0.07f
        rimPaint.strokeWidth = r * 0.055f
        causticPaint.strokeWidth = r * 0.06f
    }

    override fun draw(canvas: Canvas) {
        val b = bounds
        val cx = b.exactCenterX()
        val cy = b.exactCenterY()
        val r = radius
        val hx = cx - r * 0.38f + highlightX * r * 0.52f
        val hy = cy - r * 0.42f + highlightY * r * 0.52f
        // 透镜填充：径向渐变中心偏向高光，边缘加深模拟折射
        val fillGradient = if (success) fillGradientSuccess else fillGradientNormal
        fillMatrix.setScale(r * 1.55f, r * 1.55f)
        fillMatrix.postTranslate(hx, hy)
        fillGradient?.setLocalMatrix(fillMatrix)
        fillPaint.shader = fillGradient
        canvas.drawCircle(cx, cy, r, fillPaint)
        // 内圈暗边（玻璃厚度）
        canvas.drawCircle(cx, cy, r * 0.93f, innerRimPaint)
        // 外圈亮边：上/左亮、底部暗
        canvas.drawCircle(cx, cy, r * 0.985f, rimPaint)
        // 底部焦散亮弧
        arcRect.set(cx - r * 0.78f, cy - r * 0.78f, cx + r * 0.78f, cy + r * 0.78f)
        canvas.drawArc(arcRect, 35f, 70f, false, causticPaint)
        // 镜面高光（随拖动移动的椭圆亮斑）
        specularMatrix.setScale(r * 0.42f, r * 0.42f)
        specularMatrix.postTranslate(hx, hy)
        specularGradient?.setLocalMatrix(specularMatrix)
        ovalRect.set(hx - r * 0.34f, hy - r * 0.2f, hx + r * 0.34f, hy + r * 0.2f)
        canvas.save()
        canvas.rotate(-28f, hx, hy)
        canvas.drawOval(ovalRect, specularPaint)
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
    private val barRect = RectF() // 零分配复用

    override fun draw(canvas: Canvas) {
        val b = bounds
        val barWidth = b.width() / 9f
        val gap = barWidth
        var x = b.left + (b.width() - (barWidth * 5 + gap * 4)) / 2f
        for (h in heights) {
            val barHeight = b.height() * h
            val top = b.top + (b.height() - barHeight) / 2f
            barRect.set(x, top, x + barWidth, top + barHeight)
            canvas.drawRoundRect(barRect, barWidth / 2, barWidth / 2, paint)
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
    private val barRect = RectF() // 零分配复用
    private val playPath = Path()

    override fun draw(canvas: Canvas) {
        val b = bounds
        if (pause) {
            val barWidth = b.width() * 0.28f
            val top = b.top + b.height() * 0.15f
            val bottom = b.bottom - b.height() * 0.15f
            barRect.set(b.left + b.width() * 0.14f, top, b.left + b.width() * 0.14f + barWidth, bottom)
            canvas.drawRoundRect(barRect, barWidth / 3, barWidth / 3, paint)
            barRect.set(b.right - b.width() * 0.14f - barWidth, top, b.right - b.width() * 0.14f, bottom)
            canvas.drawRoundRect(barRect, barWidth / 3, barWidth / 3, paint)
        } else {
            playPath.reset()
            playPath.moveTo(b.left + b.width() * 0.22f, b.top + b.height() * 0.14f)
            playPath.lineTo(b.left + b.width() * 0.22f, b.bottom - b.height() * 0.14f)
            playPath.lineTo(b.right - b.width() * 0.16f, b.top + b.height() * 0.5f)
            playPath.close()
            canvas.drawPath(playPath, paint)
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
 * 连体椭圆玻璃胶囊按钮排（V4.3 连体椭圆，V4.4 真跟手滑动重做）。
 *
 * 结构：单一全圆角椭圆玻璃底（半透明渐变 + 折射双描边 + 顶部高光 +
 * 底部焦散），内部六个透明按钮无间隙、无独立圆角，仅细分隔线；
 * 激活段（记忆中/背诵中/朗读状态色）以常驻彩色玻璃晕染区分，
 * 与白色滑动 lens 层级分离（晕染在下、lens 在上、文字最上）。
 *
 * 真跟手滑动（V4.4，修复 V4.3 按段位跳变造成的「瞬移」）：
 * MOVE 时滑块中心每一帧直接等于手指 x（钳制在胶囊内），段位判定
 * 只用于松手吸附目标与触发，绝不参与 MOVE 定位；滑块宽度随中心
 * 位置在相邻按钮宽度之间连续插值；VelocityTracker 速度驱动液态
 * 拉伸（快滑拉长、慢滑恢复）与高光方向偏移，全部连续平滑。
 * 按下时滑块在手指处长出并轻微收缩（pressScale 0.97）作触摸反馈；
 * 松手瞬间立即触发手指所在区域按钮（不等吸附、不需停留），
 * 同时以手指速度为初速度用弹簧物理（刚度/阻尼积分，带轻微过冲）
 * 回弹吸附到同一按钮中心，触发与动画并行。
 *
 * 交互语义：移动小且时长短=点击触发按下段；滑动后松手触发吸附到
 * 的按钮（松手即触发，不等弹簧落定，保证响应）；滑出胶囊松手不
 * 触发；胶囊拦截触摸、面板拖动监听不挂胶囊子树，不误拖面板。
 *
 * 性能：Choreographer vsync 帧循环只在触摸/弹簧/淡出期间运行，
 * 静止零动画零重绘；onDraw 零分配（Paint/Path/RectF/渐变缓存，
 * Matrix 变换 + Paint.alpha）；invalidate 只脏滑块新旧并集；
 * 滑动期间保留 HighRefresh 高帧率投票 + ADPF 提示，结束清票关会话。
 */
class GlassCapsuleBar @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : FrameLayout(context, attrs, defStyleAttr) {

    private val density = resources.displayMetrics.density
    private fun dpF(v: Float): Float = v * density

    /** 申请帧率 = min(144, 设备最高刷新率)，构造时算一次缓存。 */
    private val targetFps = HighRefresh.targetFps(context)

    /** ADPF 提示会话：滑动动画期间开启，每帧上报绘制耗时，结束关闭。 */
    private val animationHint = AnimationHint(context, targetFps)

    // 激活段常驻晕染（数组存储，onDraw 零分配迭代）
    private var tintColors = IntArray(8)
    private var tintPresent = BooleanArray(8)
    private var tintGradients = arrayOfNulls<LinearGradient>(8)
    private var tintGradientColor = IntArray(8)
    private var tintGradientLeft = IntArray(8)
    private var tintGradientRight = IntArray(8)

    // 段视图缓存（onLayout 时刷新，触摸/绘制不建集合）
    private var segmentViews: Array<View> = emptyArray()

    // ---- 高光滑块状态（V4.4 真跟手状态机） ----
    private var lensCenterX = 0f
    private var lensWidth = 0f
    private var lensAlpha = 0f
    private var lensStretch = 1f
    private var highlightShift = 0f

    /** 按下收缩反馈：触摸中趋向 0.97，松开回弹 1.0（帧循环平滑）。 */
    private var pressScale = 1f

    /** 按下长出因子：0.72 -> 1.0，滑块在手指处弹性长出。 */
    private var growFactor = 1f

    private var touching = false

    /**
     * V4.5 触摸意图：DOWN 后先待判定（只按压反馈、滑块不长出），
     * 移动超 10dp 才判定滑动进入真跟手；未超阈值松手 = 点按。
     */
    private var sliding = false
    private var pressIndex = -1       // 待判定按压段
    private var pressGlow = 0f        // 按压高光强度 0..1（平滑）
    private var pressSegScale = 1f    // 被按段收缩（文字/图标强调）
    private var tapActive = false     // 点按扩散动画进行中
    private var tapIndex = -1
    private var tapProgress = 0f      // 0..1，约 340ms
    private var tapX = 0f
    private var tapY = 0f
    private var downX = 0f
    private var downY = 0f
    private var downTimeMs = 0L
    private var maxMoveDist = 0f
    private var downIndex = -1
    private var hoverIndex = -1
    private var velocityTracker: VelocityTracker? = null
    private var fingerVelocityX = 0f

    // 弹簧吸附状态（松手后）：中心/宽度以物理积分趋向目标段
    private var springActive = false
    private var springTargetX = 0f
    private var springTargetWidth = 0f
    private var springVelocity = 0f // px/s，初速度 = 手指松手速度（钳制）

    // 淡出状态（弹簧落定后保持一小段时间再淡出）
    private var fadeActive = false
    private var fadeHoldUntilMs = 0L

    /** 上一帧滑块脏区左右界（脏区并集 invalidate 用）。 */
    private var lastLensDirtyLeft = -1f
    private var lastLensDirtyRight = -1f

    // Choreographer 帧循环：只在触摸/弹簧/淡出期间运行，静止零重绘。
    private var frameLoopRunning = false
    private var lastFrameTimeNanos = 0L
    private val frameCallback = Choreographer.FrameCallback { frameTimeNanos ->
        onAnimationFrame(frameTimeNanos)
    }

    /** 是否正在触摸滑动或播放滑块动画（面板展开动画结束清票判断用）。 */
    val isTouchingOrAnimating: Boolean
        get() = touching || frameLoopRunning || tapActive

    private fun startFrameLoop() {
        if (frameLoopRunning) return
        frameLoopRunning = true
        lastFrameTimeNanos = 0L
        Choreographer.getInstance().postFrameCallback(frameCallback)
    }

    private fun stopFrameLoop() {
        if (!frameLoopRunning) return
        frameLoopRunning = false
        Choreographer.getInstance().removeFrameCallback(frameCallback)
    }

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
    // V4.5 点按/按压反馈绘制（缓存 Paint/渐变，onDraw 零分配）
    private val pressPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val tapPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

    // 零分配绘制缓存：RectF/Path/Matrix 全部复用
    private val capsuleRect = RectF()
    private val innerRect = RectF()
    private val segRect = RectF()
    private val lensRect = RectF()
    private val causticRect = RectF()
    private val clipPath = Path()
    private val pressRect = RectF()
    private val tapClipPath = Path()
    private val pressMatrix = Matrix()
    private val lensMatrix = Matrix()
    private val lensRimMatrix = Matrix()
    private val specularMatrix = Matrix()

    // 滑块基准渐变（单位坐标，draw 时 Matrix 变换 + Paint.alpha 控透明度，
    // 颜色 alpha 与 V4.3 原值一致，质感不降级）
    private val lensGradient = LinearGradient(
        0f, 0f, 1f, 1f,
        intArrayOf(
            Color.argb(118, 255, 255, 255),
            Color.argb(52, 186, 230, 253),
            Color.argb(26, 125, 211, 252)
        ), null, Shader.TileMode.CLAMP
    )
    private val lensRimGradient = LinearGradient(
        0f, 0f, 0f, 1f,
        intArrayOf(
            Color.argb(215, 255, 255, 255),
            Color.argb(70, 186, 230, 253),
            Color.argb(46, 15, 23, 42)
        ), null, Shader.TileMode.CLAMP
    )
    private val specularGradient = RadialGradient(
        0f, 0f, 1f,
        intArrayOf(Color.argb(150, 255, 255, 255), Color.argb(0, 255, 255, 255)),
        null, Shader.TileMode.CLAMP
    )
    // 按压段玻璃高光：单位径向渐变，draw 时 Matrix 缩放到段内
    private val pressGradient = RadialGradient(
        0f, 0f, 1f,
        intArrayOf(
            Color.argb(120, 255, 255, 255),
            Color.argb(46, 186, 230, 253),
            Color.argb(0, 125, 211, 252)
        ), null, Shader.TileMode.CLAMP
    )

    init {
        setWillNotDraw(false)
        isClickable = true
        isFocusable = false
        pressPaint.shader = pressGradient
        lensPaint.shader = lensGradient
        lensRimPaint.shader = lensRimGradient
        specularPaint.shader = specularGradient
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w == 0 || h == 0) return
        // 静态玻璃渐变只在尺寸变化时重建，onDraw 不再创建渐变。
        capsuleRect.set(dpF(0.8f), dpF(0.8f), w - dpF(0.8f), h - dpF(0.8f))
        innerRect.set(capsuleRect)
        innerRect.inset(dpF(1.6f), dpF(1.6f))
        clipPath.reset()
        clipPath.addRoundRect(capsuleRect, h / 2f, h / 2f, Path.Direction.CW)
        fillPaint.shader = LinearGradient(
            0f, 0f, w.toFloat(), h.toFloat(),
            intArrayOf(
                Color.argb(196, 38, 58, 92),
                Color.argb(172, 18, 30, 54),
                Color.argb(188, 10, 20, 40)
            ), null, Shader.TileMode.CLAMP
        )
        highlightPaint.shader = LinearGradient(
            0f, 0f, 0f, h * 0.58f,
            intArrayOf(Color.argb(92, 255, 255, 255), Color.argb(0, 255, 255, 255)),
            null, Shader.TileMode.CLAMP
        )
        rimPaint.shader = LinearGradient(
            0f, 0f, w.toFloat(), h.toFloat(),
            intArrayOf(
                Color.argb(220, 255, 255, 255),
                Color.argb(96, 186, 230, 253),
                Color.argb(44, 15, 23, 42)
            ), null, Shader.TileMode.CLAMP
        )
        // 段晕染渐变随尺寸失效，下次绘制按新尺寸重建
        tintGradients.fill(null)
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        val row = getChildAt(0) as? ViewGroup ?: return
        if (segmentViews.size != row.childCount) {
            segmentViews = Array(row.childCount) { row.getChildAt(it) }
        } else {
            for (i in segmentViews.indices) segmentViews[i] = row.getChildAt(i)
        }
        // layout 后预建晕染渐变，onDraw 不再创建渐变
        for (i in segmentViews.indices) {
            if (i < tintColors.size && tintPresent[i]) buildTintGradient(i)
        }
    }

    /** 按当前段位置/颜色预建晕染渐变并缓存（setSegmentTint/onLayout 调用）。 */
    private fun buildTintGradient(index: Int) {
        val v = segmentViews.getOrNull(index) ?: return
        if (height == 0 || index >= tintColors.size || !tintPresent[index]) return
        val color = tintColors[index]
        val inset = dpF(3f)
        tintGradients[index] = LinearGradient(
            v.left + dpF(2f), inset, v.left + dpF(2f), height - inset,
            intArrayOf(
                Color.argb(168, Color.red(color), Color.green(color), Color.blue(color)),
                Color.argb(104, Color.red(color) / 2, Color.green(color) / 2, Color.blue(color) / 2)
            ), null, Shader.TileMode.CLAMP
        )
        tintGradientColor[index] = color
        tintGradientLeft[index] = v.left
        tintGradientRight[index] = v.right
    }

    /** 设置/清除某段常驻激活晕染（记忆中、背诵中、朗读状态色）。 */
    fun setSegmentTint(index: Int, color: Int?) {
        if (index < 0) return
        ensureTintCapacity(index)
        if (color == null) {
            tintPresent[index] = false
        } else {
            tintPresent[index] = true
            tintColors[index] = color
            buildTintGradient(index)
        }
        // 只脏该段区域；尚未 layout 时整块刷新
        val v = segmentViews.getOrNull(index)
        if (v != null && width > 0) {
            invalidate(v.left, 0, v.right, height)
        } else {
            invalidate()
        }
    }

    private fun ensureTintCapacity(index: Int) {
        if (index < tintColors.size) return
        val newSize = maxOf(index + 1, tintColors.size * 2)
        tintColors = tintColors.copyOf(newSize)
        tintPresent = tintPresent.copyOf(newSize)
        tintGradients = tintGradients.copyOf(newSize)
        tintGradientColor = tintGradientColor.copyOf(newSize)
        tintGradientLeft = tintGradientLeft.copyOf(newSize)
        tintGradientRight = tintGradientRight.copyOf(newSize)
    }

    private fun segmentIndexAt(x: Float): Int {
        val segs = segmentViews
        if (segs.isEmpty()) return -1
        for (i in segs.indices) {
            val v = segs[i]
            if (x >= v.left && x < v.right) return i
        }
        return if (x < segs[0].left) 0 else segs.lastIndex
    }

    private fun segmentCenter(index: Int): Float {
        val v = segmentViews.getOrNull(index) ?: return width / 2f
        return (v.left + v.right) / 2f
    }

    private fun segmentLensWidth(index: Int): Float {
        val v = segmentViews.getOrNull(index) ?: return dpF(48f)
        return (v.width - dpF(5f)).coerceAtLeast(dpF(24f))
    }

    /**
     * 只脏滑块新旧位置并集（纵向整高，横向并集），避免整胶囊重绘；
     * 滑块消失后脏区回到上一帧位置，保证残影被擦除。
     */
    private fun invalidateLens() {
        if (width == 0 || height == 0) {
            invalidate()
            return
        }
        val pad = dpF(6f)
        val half = lensWidth * lensStretch / 2f
        var left = lensCenterX - half - pad
        var right = lensCenterX + half + pad
        if (lastLensDirtyLeft >= 0f) {
            if (lastLensDirtyLeft < left) left = lastLensDirtyLeft
            if (lastLensDirtyRight > right) right = lastLensDirtyRight
        }
        lastLensDirtyLeft = lensCenterX - half - pad
        lastLensDirtyRight = lensCenterX + half + pad
        invalidate(
            left.toInt().coerceAtLeast(0), 0,
            right.toInt().coerceAtMost(width) + 1, height
        )
    }

    /** 只脏某一段区域（按压/点按反馈用）。 */
    private fun invalidateSegment(index: Int) {
        val v = segmentViews.getOrNull(index)
        if (v != null && width > 0) invalidate(v.left, 0, v.right, height) else invalidate()
    }

    /** 被按/被点段的文字图标缩放（变换不影响布局），变化小则不重复设置。 */
    private fun applySegmentScale(index: Int, scale: Float) {
        val v = segmentViews.getOrNull(index) ?: return
        if (abs(v.scaleX - scale) > 0.0005f) {
            v.scaleX = scale
            v.scaleY = scale
        }
    }

    private fun resetSegmentScales() {
        for (v in segmentViews) {
            if (v.scaleX != 1f || v.scaleY != 1f) {
                v.scaleX = 1f
                v.scaleY = 1f
            }
        }
        pressSegScale = 1f
    }

    // ---------------- 绘制（零分配） ----------------

    override fun onDraw(canvas: Canvas) {
        val frameStartNanos = if (animationHint.isActive) System.nanoTime() else 0L
        super.onDraw(canvas)
        if (width == 0 || height == 0) return
        val radius = height / 2f

        // 单一椭圆玻璃底：对角半透明渐变（onSizeChanged 缓存）
        canvas.drawRoundRect(capsuleRect, radius, radius, fillPaint)

        canvas.save()
        canvas.clipPath(clipPath)

        // 激活段常驻彩色晕染（在滑动高光之下，与白色 lens 区分）
        val segs = segmentViews
        val tintCount = minOf(segs.size, tintColors.size)
        for (index in 0 until tintCount) {
            if (!tintPresent[index]) continue
            val v = segs[index]
            val color = tintColors[index]
            val inset = dpF(3f)
            segRect.set(v.left + dpF(2f), inset, v.right - dpF(2f), height - inset)
            val segRadius = (height - inset * 2) / 2f
            // 晕染渐变已在 setSegmentTint/onLayout 预建缓存，onDraw 零分配；
            // 缓存与当前颜色/位置不一致时本帧跳过晕染，layout 后自动补建。
            val gradient = tintGradients[index]
            if (gradient == null || tintGradientColor[index] != color ||
                tintGradientLeft[index] != v.left || tintGradientRight[index] != v.right
            ) {
                continue
            }
            tintPaint.shader = gradient
            canvas.drawRoundRect(segRect, segRadius, segRadius, tintPaint)
        }

        // 细分隔线（首尾段不画，贴近椭圆两端处缩短）
        for (i in 1 until segs.size) {
            val x = segs[i].left.toFloat()
            canvas.drawLine(x, dpF(11f), x, height - dpF(11f), dividerPaint)
        }

        // 顶部玻璃高光（缓存渐变）
        canvas.drawRect(capsuleRect, highlightPaint)

        // V4.5 待判定按压反馈：被触段玻璃高光微亮（滑块不长出、不移动）
        if (pressGlow > 0.01f && pressIndex in segs.indices) {
            val v = segs[pressIndex]
            val inset = dpF(3f)
            pressRect.set(v.left + dpF(2f), inset, v.right - dpF(2f), height - inset)
            val segRadius = (height - inset * 2) / 2f
            pressMatrix.setScale(pressRect.width() * 0.62f, pressRect.height() * 0.95f)
            pressMatrix.postTranslate(pressRect.centerX(), pressRect.centerY())
            pressGradient.setLocalMatrix(pressMatrix)
            pressPaint.alpha = (pressGlow * 255f).toInt()
            canvas.drawRoundRect(pressRect, segRadius, segRadius, pressPaint)
        }

        // V4.5 点按扩散：高光自触点在被点段内扩散亮起后消散，
        // 只作用于被点按钮，滑块不横穿胶囊。
        if (tapActive && tapIndex in segs.indices) {
            val v = segs[tapIndex]
            val inset = dpF(3f)
            pressRect.set(v.left + dpF(2f), inset, v.right - dpF(2f), height - inset)
            val segRadius = (height - inset * 2) / 2f
            val p = tapProgress.coerceIn(0f, 1f)
            // 段内整体亮起（sin 包络）+ 触点扩散圆
            tapPaint.shader = null
            tapPaint.color = Color.WHITE
            tapPaint.alpha = (kotlin.math.sin(p * Math.PI).toFloat() * 88f).toInt()
            canvas.drawRoundRect(pressRect, segRadius, segRadius, tapPaint)
            tapClipPath.reset()
            tapClipPath.addRoundRect(pressRect, segRadius, segRadius, Path.Direction.CW)
            canvas.save()
            canvas.clipPath(tapClipPath)
            val radius = (0.18f + 0.82f * p) * pressRect.width() * 0.78f
            val fade = (1f - p) * (1f - p)
            tapPaint.alpha = (fade * 170f).toInt()
            canvas.drawCircle(tapX, tapY, radius, tapPaint)
            canvas.restore()
        }

        // 玻璃高光滑块（lens）：白玻璃填充 + 折射描边 + 偏移镜面高光 + 底部焦散
        if (lensAlpha > 0.01f && lensWidth > 0f) {
            val a = lensAlpha.coerceIn(0f, 1f)
            val w = lensWidth * lensStretch * pressScale
            val inset = dpF(3f)
            // 按下收缩：滑块高度随 pressScale 轻微收窄并保持垂直居中
            val lensH = (height - inset * 2) * pressScale
            val lensTop = (height - lensH) / 2f
            lensRect.set(
                (lensCenterX - w / 2f).coerceAtLeast(dpF(2f)),
                lensTop,
                (lensCenterX + w / 2f).coerceAtMost(width - dpF(2f)),
                lensTop + lensH
            )
            val lensRadius = lensH / 2f
            val alpha255 = (a * 255f).toInt()
            // 基准渐变 Matrix 变换到滑块位置，Paint.alpha 控整体透明度
            lensMatrix.setScale(lensRect.width(), lensRect.height())
            lensMatrix.postTranslate(lensRect.left, lensRect.top)
            lensGradient.setLocalMatrix(lensMatrix)
            lensPaint.alpha = alpha255
            canvas.drawRoundRect(lensRect, lensRadius, lensRadius, lensPaint)
            // 镜面高光椭圆：随滑动方向偏移
            val specCx = lensRect.centerX() + highlightShift
            val specCy = lensRect.top + lensRect.height() * 0.26f
            val specW = lensRect.width() * 0.52f
            specularMatrix.setScale(specW.coerceAtLeast(1f), specW.coerceAtLeast(1f))
            specularMatrix.postTranslate(specCx, specCy)
            specularGradient.setLocalMatrix(specularMatrix)
            specularPaint.alpha = alpha255
            canvas.save()
            canvas.scale(1f, 0.42f, specCx, specCy)
            canvas.drawCircle(specCx, specCy, specW, specularPaint)
            canvas.restore()
            // 底部焦散弧
            causticPaint.alpha = (120 * a).toInt()
            causticRect.set(lensRect)
            causticRect.inset(dpF(4f), dpF(2.5f))
            canvas.drawArc(causticRect, 18f, 144f, false, causticPaint)
            // 折射描边：上亮下暗
            lensRimMatrix.setScale(1f, lensRect.height())
            lensRimMatrix.postTranslate(lensRect.left, lensRect.top)
            lensRimGradient.setLocalMatrix(lensRimMatrix)
            lensRimPaint.alpha = alpha255
            canvas.drawRoundRect(lensRect, lensRadius, lensRadius, lensRimPaint)
        }
        canvas.restore()

        // 胶囊折射双描边：外亮边（左上亮、右下暗）+ 内暗边（缓存渐变）
        canvas.drawRoundRect(capsuleRect, radius, radius, rimPaint)
        canvas.drawRoundRect(innerRect, radius - dpF(1.6f), radius - dpF(1.6f), innerRimPaint)

        // ADPF：上报本帧实际绘制耗时，系统据此升频/选核
        if (frameStartNanos != 0L) animationHint.reportFrame(frameStartNanos)
    }

    // ---------------- 动效状态机（V4.4 真跟手） ----------------

    /** 滑动动画开始：投高帧率票 + 开 ADPF 会话（幂等）。 */
    private fun beginAnimationHints() {
        HighRefresh.requestSurfaceFrameRate(this, targetFps)
        animationHint.start()
    }

    /** 动画全部结束：关 ADPF、清帧率投票，静止不常驻高刷/升频。 */
    private fun endAnimationHints() {
        animationHint.close()
        HighRefresh.clearSurfaceFrameRate(this)
    }

    /** 滑块中心钳制范围：允许贴到胶囊两端附近，超出部分被胶囊裁切呈液态感。 */
    private fun clampLensCenter(x: Float): Float =
        x.coerceIn(dpF(20f), (width - dpF(20f)).coerceAtLeast(dpF(20f)))

    /**
     * 滑块宽度随中心位置连续插值：在相邻段中心之间按位置比例
     * 在两段宽度间线性过渡，端段外取端段宽度。无跳变。
     */
    private fun interpolatedLensWidth(centerX: Float): Float {
        val segs = segmentViews
        if (segs.isEmpty()) return dpF(48f)
        if (segs.size == 1) return segmentLensWidth(0)
        val firstCenter = segmentCenter(0)
        val lastCenter = segmentCenter(segs.lastIndex)
        if (centerX <= firstCenter) return segmentLensWidth(0)
        if (centerX >= lastCenter) return segmentLensWidth(segs.lastIndex)
        for (i in 0 until segs.lastIndex) {
            val c0 = segmentCenter(i)
            val c1 = segmentCenter(i + 1)
            if (centerX in c0..c1) {
                val t = if (c1 > c0) (centerX - c0) / (c1 - c0) else 0f
                val w0 = segmentLensWidth(i)
                val w1 = segmentLensWidth(i + 1)
                return w0 + (w1 - w0) * t
            }
        }
        return segmentLensWidth(segmentIndexAt(centerX).coerceAtLeast(0))
    }

    /** 速度 -> 目标拉伸：快滑拉长（最高 +32%），慢滑回 1.0。 */
    private fun stretchForVelocity(velocityX: Float): Float =
        1f + (abs(velocityX) / 6500f).coerceAtMost(0.32f)

    /** 速度 -> 高光偏移目标：随方向偏移，钳制 ±16dp。 */
    private fun shiftForVelocity(velocityX: Float): Float =
        (velocityX * 0.010f).coerceIn(-dpF(16f), dpF(16f))

    /**
     * vsync 帧循环：触摸中平滑 alpha/收缩/长出/拉伸衰减（位置由
     * MOVE 直接决定，帧循环不改中心，无磁吸无跳变）；松手后弹簧
     * 物理积分吸附；落定后保持再淡出；全部结束停循环清投票。
     */
    private fun onAnimationFrame(frameTimeNanos: Long) {
        if (!frameLoopRunning) return
        val dtSec = if (lastFrameTimeNanos == 0L) {
            1f / targetFps.coerceAtLeast(30f)
        } else {
            ((frameTimeNanos - lastFrameTimeNanos) / 1_000_000_000f)
                .coerceIn(0.001f, 0.05f)
        }
        lastFrameTimeNanos = frameTimeNanos

        // 指数平滑系数（与帧率无关）：k 越大跟随越快
        fun smooth(current: Float, target: Float, k: Float): Float {
            val f = 1f - kotlin.math.exp(-k * dtSec)
            return current + (target - current) * f
        }

        if (touching && !sliding) {
            // V4.5 待判定：只做按压反馈（被触段高光微亮+收缩），
            // 滑块不长出、不移动；上一轮残留滑块快速淡出。
            pressGlow = smooth(pressGlow, 1f, 20f)
            pressSegScale = smooth(pressSegScale, 0.94f, 20f)
            applySegmentScale(pressIndex, pressSegScale)
            if (lensAlpha > 0.01f) {
                lensAlpha = smooth(lensAlpha, 0f, 24f)
                invalidateLens()
            }
            invalidateSegment(pressIndex)
            Choreographer.getInstance().postFrameCallback(frameCallback)
            return
        }

        if (touching) {
            // 滑动中：按压反馈退场，段缩放回 1，滑块真跟手（V4.4）
            pressGlow = smooth(pressGlow, 0f, 20f)
            pressSegScale = smooth(pressSegScale, 1f, 20f)
            applySegmentScale(pressIndex, pressSegScale)
            lensAlpha = smooth(lensAlpha, 1f, 22f)
            pressScale = smooth(pressScale, 0.97f, 18f)
            growFactor = smooth(growFactor, 1f, 16f)
            // 拉伸/高光向当前手指速度目标平滑；手指停住时速度归零自然恢复
            lensStretch = smooth(lensStretch, stretchForVelocity(fingerVelocityX), 14f)
            highlightShift = smooth(highlightShift, shiftForVelocity(fingerVelocityX), 14f)
            lensWidth = interpolatedLensWidth(lensCenterX) * growFactor
            invalidateLens()
            if (pressGlow > 0.01f) invalidateSegment(pressIndex)
            Choreographer.getInstance().postFrameCallback(frameCallback)
            return
        }

        pressScale = smooth(pressScale, 1f, 16f)
        growFactor = smooth(growFactor, 1f, 16f)
        // 松手后按压高光衰减（点按/长按/取消共用）
        if (pressGlow > 0.01f) {
            pressGlow = smooth(pressGlow, 0f, 18f)
            if (pressGlow <= 0.01f) pressGlow = 0f
            invalidateSegment(pressIndex)
        }

        if (tapActive) {
            // 点按扩散约 340ms；段缩放 0.94 -> 1.035 过冲 -> 1.0 回弹
            tapProgress += dtSec / 0.34f
            val p = tapProgress.coerceIn(0f, 1f)
            pressSegScale = if (p < 0.4f) {
                val t = p / 0.4f
                0.94f + (1.035f - 0.94f) * (1f - (1f - t) * (1f - t))
            } else {
                val t = (p - 0.4f) / 0.6f
                1.035f + (1f - 1.035f) * t * t
            }
            applySegmentScale(tapIndex, pressSegScale)
            invalidateSegment(tapIndex)
            // 上一轮滑块残留同步淡出，点按不带出滑块
            if (lensAlpha > 0.01f) {
                lensAlpha = smooth(lensAlpha, 0f, 24f)
                if (lensAlpha <= 0.01f) lensAlpha = 0f
                invalidateLens()
            }
            if (tapProgress >= 1f) {
                tapActive = false
                tapProgress = 0f
                resetSegmentScales()
                invalidateSegment(tapIndex)
                if (!springActive && !fadeActive && pressGlow <= 0.01f) {
                    stopFrameLoop()
                    endAnimationHints()
                    return
                }
            }
            Choreographer.getInstance().postFrameCallback(frameCallback)
            return
        }

        if (springActive) {
            // 弹簧物理：a = k*(target-x) - c*v，半隐式欧拉积分。
            // k=484（omega=22rad/s），阻尼比 0.72 -> c=31.7，轻微过冲的液态回弹。
            val stiffness = 484f
            val damping = 31.7f
            val accel = stiffness * (springTargetX - lensCenterX) - damping * springVelocity
            springVelocity += accel * dtSec
            lensCenterX += springVelocity * dtSec
            lensWidth = smooth(lensWidth, springTargetWidth, 18f)
            lensAlpha = smooth(lensAlpha, 1f, 22f)
            lensStretch = smooth(lensStretch, stretchForVelocity(springVelocity), 14f)
            highlightShift = smooth(highlightShift, shiftForVelocity(springVelocity), 14f)
            val settled = abs(springTargetX - lensCenterX) < dpF(0.5f) &&
                abs(springVelocity) < dpF(30f)
            if (settled) {
                springActive = false
                lensCenterX = springTargetX
                lensWidth = springTargetWidth
                springVelocity = 0f
                fadeActive = true
                fadeHoldUntilMs = SystemClock.elapsedRealtime() + 140L
            }
            invalidateLens()
            Choreographer.getInstance().postFrameCallback(frameCallback)
            return
        }

        if (fadeActive) {
            if (SystemClock.elapsedRealtime() >= fadeHoldUntilMs) {
                lensAlpha = smooth(lensAlpha, 0f, 16f)
                lensStretch = smooth(lensStretch, 1f, 14f)
                highlightShift = smooth(highlightShift, 0f, 14f)
            }
            if (lensAlpha <= 0.01f) {
                lensAlpha = 0f
                lensStretch = 1f
                highlightShift = 0f
                pressScale = 1f
                fadeActive = false
                invalidateLens()
                if (pressGlow <= 0.01f && !tapActive) {
                    stopFrameLoop()
                    endAnimationHints()
                    return
                }
                Choreographer.getInstance().postFrameCallback(frameCallback)
                return
            }
            invalidateLens()
            Choreographer.getInstance().postFrameCallback(frameCallback)
            return
        }

        // 无触摸无弹簧无淡出无点按：按压高光衰减完才停循环（静止零重绘）
        if (pressGlow > 0.01f) {
            Choreographer.getInstance().postFrameCallback(frameCallback)
            return
        }
        resetSegmentScales()
        stopFrameLoop()
        endAnimationHints()
    }

    /**
     * 松手吸附：以手指速度为初速度（钳制 ±2600px/s 防惯性失控）
     * 弹簧吸附到目标段中心，落定后淡出。triggerIndex>=0 时松手
     * 立即触发该按钮（不等落定）；-1 表示滑出/取消不触发。
     */
    private fun releaseWithSpring(targetIndex: Int, initialVelocity: Float, triggerIndex: Int) {
        if (targetIndex >= 0) {
            springTargetX = segmentCenter(targetIndex)
            springTargetWidth = segmentLensWidth(targetIndex)
        } else {
            springTargetX = lensCenterX
            springTargetWidth = lensWidth
        }
        springVelocity = initialVelocity.coerceIn(-2600f, 2600f)
        springActive = true
        fadeActive = false
        beginAnimationHints()
        startFrameLoop()
        if (triggerIndex >= 0) {
            segmentViews.getOrNull(triggerIndex)?.performClick()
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
                // V4.5 意图待判定：不默认滑动。只记按下段并做按压反馈，
                // 滑块不长出、不移动；移动超 10dp 才判定滑动。
                sliding = false
                springActive = false
                fadeActive = false
                tapActive = false
                tapProgress = 0f
                resetSegmentScales()
                downX = event.x
                downY = event.y
                downTimeMs = SystemClock.elapsedRealtime()
                maxMoveDist = 0f
                downIndex = segmentIndexAt(event.x)
                hoverIndex = downIndex
                pressIndex = downIndex
                fingerVelocityX = 0f
                velocityTracker?.recycle()
                velocityTracker = VelocityTracker.obtain().also { it.addMovement(event) }
                // 滑块保持隐藏（上一轮残留由帧循环快速淡出），长出因子预置
                growFactor = 0.72f
                lensStretch = 1f
                highlightShift = 0f
                beginAnimationHints()
                startFrameLoop()
                invalidateSegment(pressIndex)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (!touching) return true
                velocityTracker?.addMovement(event)
                velocityTracker?.computeCurrentVelocity(1000)
                fingerVelocityX = velocityTracker?.xVelocity ?: 0f
                val dist = kotlin.math.hypot(event.x - downX, event.y - downY)
                if (dist > maxMoveDist) maxMoveDist = dist
                if (!sliding) {
                    // 待判定：未超 10dp 只保持按压反馈，不滑动、不长滑块
                    if (dist <= dpF(10f)) return true
                    // 判定为滑动：滑块在手指处平滑长出，进入 V4.4 真跟手
                    sliding = true
                    lensCenterX = clampLensCenter(event.x)
                    growFactor = 0.72f
                    lensWidth = interpolatedLensWidth(lensCenterX) * growFactor
                    hoverIndex = segmentIndexAt(event.x)
                    performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    invalidateLens()
                    return true
                }
                // 真跟手：中心每一帧直接等于手指 x，段位不参与定位
                lensCenterX = clampLensCenter(event.x)
                lensWidth = interpolatedLensWidth(lensCenterX) * growFactor
                // 跨段仅轻触感提示，不改变滑块位置（无瞬移）
                val index = segmentIndexAt(event.x)
                if (index >= 0 && index != hoverIndex) {
                    hoverIndex = index
                    performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                }
                invalidateLens()
                return true
            }
            MotionEvent.ACTION_UP -> {
                if (!touching) return true
                touching = false
                velocityTracker?.addMovement(event)
                velocityTracker?.computeCurrentVelocity(1000)
                val velocityX = velocityTracker?.xVelocity ?: 0f
                velocityTracker?.recycle()
                velocityTracker = null
                fingerVelocityX = 0f
                val inside = event.x >= -dpF(6f) && event.x <= width + dpF(6f) &&
                    event.y >= -dpF(10f) && event.y <= height + dpF(10f)
                val durationMs = SystemClock.elapsedRealtime() - downTimeMs
                if (!sliding) {
                    // 点按判定：未超滑动阈值。长按静止（>500ms）不误触发，
                    // 按压反馈衰减即可；正常点按松手即时触发被点按钮，
                    // 并播放该段专属扩散/回弹动画（滑块不横穿胶囊）。
                    val index = downIndex
                    if (inside && index >= 0 && durationMs <= 500L &&
                        segmentIndexAt(event.x) == index
                    ) {
                        tapIndex = index
                        tapX = event.x
                        tapY = event.y
                        tapProgress = 0f
                        tapActive = true
                        beginAnimationHints()
                        startFrameLoop()
                        invalidateSegment(index)
                        segmentViews.getOrNull(index)?.performClick()
                    } else {
                        // 长按/滑出小范围松手：不触发，按压高光由帧循环衰减
                        startFrameLoop()
                    }
                    performClick()
                    return true
                }
                sliding = false
                if (!inside) {
                    // 滑出胶囊松手：不触发，弹簧回最近段中心后淡出
                    val nearest = segmentIndexAt(lensCenterX)
                    releaseWithSpring(nearest, velocityX, triggerIndex = -1)
                } else {
                    // 滑动：松手瞬间立即触发手指/滑块当前所在区域的按钮，
                    // 不等弹簧吸附、不需停留确认；弹簧带初速度回弹到同一段，
                    // 触发与动画并行，动画不阻塞反应。
                    val index = segmentIndexAt(event.x)
                    releaseWithSpring(index, velocityX, triggerIndex = index)
                }
                performClick()
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                val wasSliding = sliding
                touching = false
                sliding = false
                velocityTracker?.recycle()
                velocityTracker = null
                fingerVelocityX = 0f
                if (wasSliding) {
                    // 滑动取消不触发，弹簧回最近段后淡出
                    releaseWithSpring(segmentIndexAt(lensCenterX), 0f, triggerIndex = -1)
                } else {
                    // 待判定取消：不触发，按压反馈衰减
                    startFrameLoop()
                }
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
        stopFrameLoop()
        velocityTracker?.recycle()
        velocityTracker = null
        springActive = false
        fadeActive = false
        sliding = false
        tapActive = false
        pressGlow = 0f
        resetSegmentScales()
        animationHint.close()
        HighRefresh.clearSurfaceFrameRate(this)
        lensAlpha = 0f
        touching = false
        super.onDetachedFromWindow()
    }
}

package com.example.englishoverlay.overlay

import android.animation.ValueAnimator
import android.app.Service
import android.content.Context
import android.content.Intent
import android.view.ContextThemeWrapper
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Shader
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.AttributeSet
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
import android.view.animation.AccelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.Button
import android.widget.ImageButton
import android.widget.ScrollView
import android.widget.LinearLayout
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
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
 * 记忆模式状态机（严格按 SPEC；深夜词典视觉：标题栏图标收起/关闭/刷新，
 * 操作栏三段 朗读/记忆/背诵，记忆与背诵互斥置灰）：
 * - 普通：[记忆 / 朗读(暂停/继续)]
 * - 记忆中：[结束记忆 / 朗读并记忆]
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
    // 深夜词典新增控件
    private var vTopBar: View? = null
    private var vStatusDot: View? = null
    private var errorBar: View? = null
    private var tvError: TextView? = null
    private var contentScroll: MaxHeightScrollView? = null
    private var skeletonBox: View? = null
    private var tvExpand: TextView? = null
    private var tvRawToggle: TextView? = null
    private var tvRecitationMeta: TextView? = null
    private var vPlayProgress: View? = null
    private var skeletonAnimator: ValueAnimator? = null
    private var equalizerAnimator: ValueAnimator? = null
    private var ringAnimator: ValueAnimator? = null
    private var englishExpanded = false
    private var showRawEnglish = false
    private var lastCorrectedForRaw = ""
    private var savedCountInSession = 0
    private var dismissedError: String? = null
    private var lastMatchedFlashKey = ""
    private var playIconKind = -1
    private val equalizerDrawable by lazy { EqualizerDrawable(dp(20), token(R.color.on_accent)) }

    // 悬浮球控件
    private var ballCore: View? = null
    private var ringInner: View? = null   // 记忆中右上 accent 点
    private var ringOuter: View? = null   // 状态外环
    private var ballAiDot: View? = null   // AI 启用右下 mint 点（旧 vBallHighlight）

    // ---- 面板拖动动效（V5.2 恢复 V4.6 玻璃数值）----
    // 倾斜 ±4°、拉伸约 3.5%、浮起缩放 3%、elevation dp44、高光随速度
    // 大幅移动、rimGlow 边缘随速度增亮、拖动开始/松手扫光 sheen、
    // 内容视差、松手弹簧过冲。帧循环只在拖动/回弹期间运行，静止零动画。
    // 面板底仍 ≥96% 不透明，玻璃感靠高光/扫光/边缘光，不透字。
    private var panelDragFxRunning = false
    private var panelDragFxLastNanos = 0L
    private var panelDragActive = false
    private var panelFxRotation = 0f        // 倾斜角（度，钳制 ±4，V4.6）
    private var panelFxScaleX = 1f
    private var panelFxScaleY = 1f
    private var panelFxElevation = 0f       // 阴影高度 px（静止 dp8，拖动 dp44）
    private var panelFxHighlight = 0f       // 高光横移 px（钳制 ±dp28）
    private var panelFxRimGlow = 0f         // 边缘光强度 0..1（随速度增亮）
    private var panelFxParallaxX = 0f       // 内容视差 px（钳制 ±dp6）
    private var panelFxParallaxY = 0f
    private var panelFxTargetRotation = 0f
    private var panelFxTargetScaleX = 1f
    private var panelFxTargetScaleY = 1f
    private var panelFxTargetHighlight = 0f
    private var panelFxTargetRimGlow = 0f
    private var panelFxTargetParallaxX = 0f
    private var panelFxTargetParallaxY = 0f
    private var panelFxVelRotation = 0f
    private var panelFxVelScaleX = 0f
    private var panelFxVelScaleY = 0f
    private var panelFxVelElevation = 0f
    private var panelFxVelHighlight = 0f
    private var panelFxVelRimGlow = 0f
    private var panelFxVelParallaxX = 0f
    private var panelFxVelParallaxY = 0f
    private val panelDragFxCallback = Choreographer.FrameCallback { t -> onPanelDragFxFrame(t) }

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
        runCatching { SpeechHub.init(this) } // 幂等，Application 已 init 时无效果
            .onFailure { Log.e(TAG, "SpeechHub init failed", it) }
        windowManager = getSystemService(WindowManager::class.java)
        // V5.1 闪退修复：悬浮窗创建任一步失败都不许拖垮进程。
        // 球失败走程序化兜底球；面板失败保留球、点球时重试创建。
        runCatching { createBall() }.onFailure { e ->
            Log.e(TAG, "createBall failed, using fallback ball", e)
            AppState.lastError.value = "悬浮球创建失败，已用兜底球：${e.message}"
            runCatching { createFallbackBall() }
                .onFailure { Log.e(TAG, "createFallbackBall failed", it) }
        }
        runCatching { createPanel() }.onFailure { e ->
            Log.e(TAG, "createPanel failed, will retry on ball tap", e)
            AppState.lastError.value = "悬浮面板创建失败，点悬浮球重试：${e.message}"
            panelView = null
            panelParams = null
        }
        runCatching { observeState() }
            .onFailure { Log.e(TAG, "observeState failed", it) }
        instance = this
        AppState.overlayRunning.value = ballView != null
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
                p.y = p.y.coerceIn(0, (screenHeight() - dp(240)).coerceAtLeast(0))
                safeUpdateLayout(view, p)
            }
        }
        contentScroll?.maxHeightPx = (screenHeight() * 0.40f).toInt()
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
        skeletonAnimator?.cancel()
        equalizerAnimator?.cancel()
        ringAnimator?.cancel()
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

/**
     * V5.1：Service 上下文不保证带应用主题，悬浮窗布局/矢量图里的主题
     * 属性在 vivo 等机型上可能解析失败导致 inflation 崩溃。显式套
     * 应用主题再 inflate，与主界面 Activity 上下文保持一致。
     */
    private fun overlayInflater(): LayoutInflater =
        LayoutInflater.from(ContextThemeWrapper(this, R.style.Theme_EnglishOverlay))

    /** 布局版悬浮球创建失败时的程序化兜底球：纯色圆 + A 字，点击展开/重试面板。 */
    private fun createFallbackBall() {
        if (ballView != null) return
        val size = dp(56)
        val view = TextView(this).apply {
            text = "A"
            textSize = 20f
            gravity = Gravity.CENTER
            setTextColor(token(R.color.text_1))
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(0xCCBFD4EE.toInt(), 0x803D5A7A.toInt(), 0x8C101C2E.toInt())
            ).apply {
                shape = GradientDrawable.OVAL
                setStroke(dp(1).coerceAtLeast(1), 0x73FFFFFF)
            }
            elevation = dp(10).toFloat()
        }
        val params = baseParams(size, size).apply {
            x = screenWidth() - dp(76)
            y = dp(180)
        }
        attachDrag(view, params, onClick = { onBallClicked() })
        ballView = view
        ballParams = params
        windowManager.addView(view, params)
        publishBallNorm()
    }

    private fun createBall() {
        val view = overlayInflater().inflate(R.layout.layout_overlay_ball, null)
        ballCore = view.findViewById(R.id.vBallCore)
        ringInner = view.findViewById(R.id.vRingInner)
        ringOuter = view.findViewById(R.id.vRingOuter)
        ballAiDot = view.findViewById(R.id.vBallHighlight)
        // 球体玻璃质感由 bg_ball 径向渐变 + GlassBallLayout 高光/扫光提供，与状态环共存。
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
        refreshBallState()
    }

    private fun createPanel() {
        val view = overlayInflater().inflate(R.layout.layout_overlay_panel, null)
        panelHeader = view.findViewById(R.id.panelHeader)
        tvEnglish = view.findViewById(R.id.tvEnglish)
        tvTranslation = view.findViewById(R.id.tvTranslation)
        tvAiStatus = view.findViewById(R.id.tvAiStatus)
        vStatusDot = view.findViewById(R.id.vStatusDot)
        vTopBar = view.findViewById(R.id.vTopBar)
        errorBar = view.findViewById(R.id.errorBar)
        tvError = view.findViewById(R.id.tvError)
        contentScroll = view.findViewById(R.id.contentScroll)
        skeletonBox = view.findViewById(R.id.skeletonBox)
        tvExpand = view.findViewById(R.id.tvExpand)
        tvRawToggle = view.findViewById(R.id.tvRawToggle)
        tvRecitationMeta = view.findViewById(R.id.tvRecitationMeta)
        vPlayProgress = view.findViewById(R.id.vPlayProgress)
        btnPlay = view.findViewById(R.id.btnPlay)
        btnReRecognize = view.findViewById(R.id.btnReRecognize)
        btnMemory = view.findViewById(R.id.btnMemory)
        btnRecitation = view.findViewById(R.id.btnRecitation)
        btnCollapse = view.findViewById(R.id.btnCollapse)
        btnClose = view.findViewById(R.id.btnClose)
        capsuleBar = view.findViewById(R.id.capsuleBar)
        contentScroll?.maxHeightPx = (screenHeight() * 0.40f).toInt()
        view.elevation = dp(12).toFloat() // 玻璃面板柔和黑阴影（bg_panel ≥96% 不透明）

        btnPlay?.setOnClickListener { onPlayClicked() }
        btnReRecognize?.setOnClickListener { forceReRecognize() }
        btnMemory?.setOnClickListener { onMemoryClicked() }
        btnRecitation?.setOnClickListener { onRecitationClicked() }
        btnCollapse?.setOnClickListener { collapsePanel() }
        btnClose?.setOnClickListener { closeOverlay() }
        view.findViewById<Button>(R.id.btnRetry)?.setOnClickListener {
            dismissedError = AppState.lastError.value
            errorBar?.visibility = View.GONE
            forceReRecognize()
        }
        tvExpand?.setOnClickListener {
            englishExpanded = !englishExpanded
            tvEnglish?.maxLines = if (englishExpanded) Int.MAX_VALUE else 3
            tvExpand?.text = if (englishExpanded) "收起" else "展开"
        }
        tvRawToggle?.setOnClickListener {
            showRawEnglish = !showRawEnglish
            refreshTexts()
        }
        // 操作栏三段：按钮透明，纯色段底/滑块由 GlassCapsuleBar 绘制；
        // 触摸由其统一处理（真跟手滑动、松手即时触发），点击走 OnClickListener。
        // 记忆/背诵互斥置灰段的点按/长按/滑入松手只提示，不触发。
        capsuleBar?.onDisabledSegment = { index ->
            toast(if (index == 1) "与背诵辅助互斥" else "与记忆模式互斥")
        }
        listOf(btnPlay, btnMemory, btnRecitation, btnReRecognize, btnCollapse, btnClose)
            .forEach { btn ->
                btn?.let {
                    it.background = null; it.stateListAnimator = null; it.elevation = 0f
                    it.setCompoundDrawables(null, null, null, null)
                }
            }
        refreshPlayButton()
        refreshMemoryButton()
        refreshRecitationButton()
        refreshStatusChip()
        refreshTopBar()

        val params = baseParams(panelWidth(), WindowManager.LayoutParams.WRAP_CONTENT).apply {
            x = dp(4)
            y = (screenHeight() * 0.70f).toInt()
                .coerceAtMost((screenHeight() - dp(240)).coerceAtLeast(0))
            dimAmount = 0f
        }
        // 整面板非按钮区可拖动（内容区长内容时纵向内滚、横向/不可滚时拖面板）。
        attachPanelDrag(view, params)
        // 面板高度随内容变化时同步 OCR 排除矩形（用实际尺寸）。
        view.addOnLayoutChangeListener { _: View, _: Int, top: Int, _: Int, bottom: Int, _: Int, oldTop: Int, _: Int, oldBottom: Int ->
            if (isPanelVisible && (bottom - top) != (oldBottom - oldTop)) publishPanelRect()
        }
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
        scope.launch { AppState.correctedText.collect { refreshTexts() } }
        scope.launch { AppState.translationText.collect { refreshTexts() } }
        scope.launch { AppState.pageChineseText.collect { refreshTexts() } }
        scope.launch {
            AppState.aiStatus.collect {
                refreshStatusChip(); refreshTexts(); refreshBallState(); refreshErrorBar()
            }
        }
        scope.launch {
            AppState.memoryMode.collect {
                refreshMemoryButton(); refreshRecitationButton(); refreshPlayButton()
                refreshStatusChip(); refreshTopBar(); refreshBallState()
            }
        }
        scope.launch {
            AppState.recitationMode.collect {
                refreshRecitationButton(); refreshMemoryButton(); refreshPlayButton()
                refreshTexts(); refreshStatusChip(); refreshTopBar(); refreshBallState()
            }
        }
        scope.launch {
            AppState.recitationDebug.collect {
                if (AppState.recitationMode.value) { refreshTexts(); refreshStatusChip() }
            }
        }
        scope.launch {
            AppState.isScanning.collect { scanning ->
                if (scanning) startScanAnimation() else stopScanAnimation()
                refreshBallState()
            }
        }
        scope.launch { AppState.lastError.collect { refreshErrorBar() } }
        scope.launch { SpeechHub.manager.isSpeaking.collect { refreshPlayButton() } }
        scope.launch { SpeechHub.manager.isPaused.collect { refreshPlayButton() } }
    }

    // ---------------- 深夜词典视觉辅助 ----------------

    private fun token(resId: Int): Int = ContextCompat.getColor(this, resId)

    /** 系统移除动画（动画时长缩放为 0）时所有动效时长归零、呼吸/旋转改静态。 */
    private fun reducedMotion(): Boolean = runCatching {
        Settings.Global.getFloat(contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
    }.getOrDefault(false)

    private fun animMs(base: Long): Long = if (reducedMotion()) 0L else base

    private fun aiEnabled(): Boolean = runCatching {
        val c = AIService.config(); c.enabled && c.apiKey.isNotBlank()
    }.getOrDefault(false)

    /** 状态胶囊：颜色只表状态。背诵 > 记忆 > AI > 本地词典。 */
    private fun refreshStatusChip() {
        val dot: Int
        val text: String
        when {
            AppState.recitationMode.value -> {
                val d = AppState.recitationDebug.value
                when {
                    d.pendingConfirm -> { dot = R.drawable.dot_accent; text = "等待确认" }
                    d.level == MatchLevel.HIGH ->
                        { dot = R.drawable.dot_ice; text = "已匹配 ${(d.confidence * 100).toInt()}%" }
                    d.recognizedChinese.isNotBlank() ->
                        { dot = R.drawable.dot_accent; text = "未匹配" }
                    else -> { dot = R.drawable.dot_ice; text = "背诵辅助·对准中文页" }
                }
            }
            AppState.memoryMode.value -> {
                dot = R.drawable.dot_accent
                text = "记忆中·已存${savedCountInSession}条"
            }
            aiEnabled() -> {
                val st = AppState.aiStatus.value
                dot = if (st == AiStatus.FAILED) R.drawable.dot_danger else R.drawable.dot_mint
                text = aiStatusText(st)
            }
            else -> { dot = R.drawable.dot_gray; text = "AI未启用" }
        }
        vStatusDot?.setBackgroundResource(dot)
        tvAiStatus?.text = text
    }

    private fun refreshTopBar() {
        val bar = vTopBar ?: return
        when {
            AppState.memoryMode.value -> {
                bar.setBackgroundColor(token(R.color.accent)); bar.visibility = View.VISIBLE
            }
            AppState.recitationMode.value -> {
                bar.setBackgroundColor(token(R.color.ice)); bar.visibility = View.VISIBLE
            }
            else -> bar.visibility = View.GONE
        }
    }

    /** 错误条：lastError / AI 失败映射，28dp accent_soft + 重试（重新识别）。 */
    private fun refreshErrorBar() {
        val err = AppState.lastError.value?.takeIf { it.isNotBlank() && it != dismissedError }
        val text = err ?: if (AppState.aiStatus.value == AiStatus.FAILED &&
            !AppState.recitationMode.value) "AI 处理失败" else null
        if (text == null) {
            errorBar?.visibility = View.GONE
        } else {
            tvError?.text = text
            errorBar?.visibility = View.VISIBLE
        }
    }

    /** 文字更新交叉淡入 150ms（同文案不动画；移除动画时直接替换）。 */
    private fun setTextFading(tv: TextView?, newText: String) {
        tv ?: return
        if (tv.text?.toString() == newText) return
        tv.text = newText
        if (!reducedMotion() && isPanelVisible) {
            tv.animate().cancel()
            tv.alpha = 0.35f
            tv.animate().alpha(1f).setDuration(150).start()
        } else {
            tv.alpha = 1f
        }
    }

    /** 识别中骨架：纯色条 alpha 呼吸；移除动画改静态；非识别中停动画隐藏。 */
    private fun refreshSkeleton(show: Boolean) {
        val box = skeletonBox ?: return
        if (!show) {
            skeletonAnimator?.cancel(); skeletonAnimator = null
            box.visibility = View.GONE
            return
        }
        box.visibility = View.VISIBLE
        if (reducedMotion()) {
            skeletonAnimator?.cancel(); skeletonAnimator = null
            box.alpha = 0.6f
            return
        }
        if (skeletonAnimator?.isRunning == true) return
        skeletonAnimator = ValueAnimator.ofFloat(0.35f, 0.85f).apply {
            duration = 800
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            addUpdateListener { box.alpha = it.animatedValue as Float }
            start()
        }
    }

    private fun aiStatusText(status: AiStatus): String = when (status) {
        AiStatus.IDLE -> "AI 已启用"
        AiStatus.ANALYZING -> "正在分析"
        AiStatus.TRANSLATING -> "正在翻译"
        AiStatus.DONE -> "AI 已完成"
        AiStatus.WAITING_NETWORK -> "等待网络"
        AiStatus.FAILED -> "处理失败"
        AiStatus.DISABLED -> "本地词典"
    }

    private fun refreshTexts() {
        if (AppState.recitationMode.value) {
            refreshSkeleton(false)
            tvRawToggle?.visibility = View.GONE
            val debug = AppState.recitationDebug.value
            // 识别中文 -> 匹配英文：英文大字，中文译文区，理由/耗时小字元信息。
            setTextFading(tvEnglish, when {
                debug.selectedEnglish.isNotBlank() -> debug.selectedEnglish
                debug.recognizedChinese.isNotBlank() -> "未找到对应英文"
                else -> "对准中文页，我来找英文"
            })
            setTextFading(tvTranslation, when {
                debug.recognizedChinese.isNotBlank() -> "中文：" + debug.recognizedChinese
                else -> "识别中文后自动匹配记忆库英文"
            })
            tvRecitationMeta?.visibility = View.VISIBLE
            tvRecitationMeta?.text = buildString {
                append(debug.reason)
                if (debug.elapsedMs > 0) append(" · 检索 ").append(debug.elapsedMs).append("ms")
            }
            // 匹配成功译文轻闪一次（新匹配键才闪，不重复）。
            val flashKey = debug.matchedItemId.toString() + "|" + debug.selectedEnglish
            if (debug.level == MatchLevel.HIGH && debug.selectedEnglish.isNotBlank() &&
                flashKey != lastMatchedFlashKey) {
                lastMatchedFlashKey = flashKey
                if (!reducedMotion()) {
                    tvTranslation?.animate()?.cancel()
                    tvTranslation?.alpha = 0.25f
                    tvTranslation?.animate()?.alpha(1f)?.setDuration(320)?.start()
                }
            }
            refreshExpandToggle()
            refreshPlayButton()
            return
        }
        tvRecitationMeta?.visibility = View.GONE
        val segments = AppState.segments.value
        val corrected = AppState.correctedText.value
        val raw = segments.joinToString("\n")
        if (corrected != lastCorrectedForRaw) {
            lastCorrectedForRaw = corrected
            showRawEnglish = false
        }
        val hasContent = corrected.isNotBlank() || segments.isNotEmpty()
        val recognizing = AppState.aiStatus.value == AiStatus.ANALYZING ||
            AppState.aiStatus.value == AiStatus.TRANSLATING
        refreshSkeleton(!hasContent && recognizing)
        tvEnglish?.visibility = if (!hasContent && recognizing) View.GONE else View.VISIBLE
        // AI 修正与 OCR 原文不同才给小切换（数据现成：segments vs correctedText）。
        val rawDiffers = corrected.isNotBlank() && raw.isNotBlank() &&
            raw.replace("\n", " ").trim() != corrected.trim()
        tvRawToggle?.visibility = if (rawDiffers) View.VISIBLE else View.GONE
        tvRawToggle?.text = if (showRawEnglish) "查看AI修正后" else "AI修正·查看OCR原文"
        setTextFading(tvEnglish, when {
            showRawEnglish && rawDiffers -> raw
            corrected.isNotBlank() -> corrected
            segments.isNotEmpty() -> raw
            else -> "把英文放到屏幕上，我来读给你"
        })
        tvEnglish?.setTextColor(token(if (hasContent) R.color.text_1 else R.color.text_2))
        // 页面中文优先展示（记忆配对就用它），无页面中文才显示 AI 翻译。
        val pageChinese = AppState.pageChineseText.value
        val translation = AppState.translationText.value
        setTextFading(tvTranslation, when {
            pageChinese.isNotBlank() -> pageChinese
            translation.isNotBlank() -> translation
            hasContent -> "暂无翻译"
            else -> "识别到后自动翻译，点刷新可立即识别"
        })
        tvTranslation?.setTextColor(
            token(if (pageChinese.isNotBlank() || translation.isNotBlank()) R.color.ice else R.color.text_3)
        )
        refreshExpandToggle()
    }

    /** 原文超 3 行才出现「展开/收起」。 */
    private fun refreshExpandToggle() {
        val tv = tvEnglish ?: return
        tv.post {
            val layout = tv.layout ?: return@post
            val truncated = layout.lineCount > 3 ||
                (layout.lineCount == 3 && layout.getEllipsisCount(2) > 0)
            tvExpand?.visibility = if (truncated || englishExpanded) View.VISIBLE else View.GONE
            tvExpand?.text = if (englishExpanded) "收起" else "展开"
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
        savedCountInSession++
        refreshStatusChip()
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
        savedCountInSession = 0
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
        val blocked = AppState.memoryMode.value && !on
        btnRecitation?.text = if (on) "结束背诵" else "背诵辅助"
        btnRecitation?.setTextColor(when {
            blocked -> 0xFF8A93A6.toInt(); on -> 0xFFFFE082.toInt(); else -> 0xFFFFD34D.toInt()
        })
        btnRecitation?.alpha = if (blocked) 0.45f else 1f
        capsuleBar?.setSegmentStyle(2,
            fill = if (on) 0x33FFD34D else null,
            stroke = if (on) 0x99FFD34D.toInt() else null)
        capsuleBar?.setSegmentDisabled(2, blocked)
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
        val on = AppState.memoryMode.value
        val blocked = AppState.recitationMode.value && !on
        btnMemory?.text = if (on) "结束记忆" else "开始记忆"
        btnMemory?.setTextColor(when {
            blocked -> 0xFF8A93A6.toInt(); on -> 0xFFA7F3F0.toInt(); else -> 0xFF6FE3E0.toInt()
        })
        btnMemory?.alpha = if (blocked) 0.45f else 1f
        capsuleBar?.setSegmentStyle(1,
            fill = if (on) 0x336FE3E0 else null,
            stroke = if (on) 0x996FE3E0.toInt() else null)
        capsuleBar?.setSegmentDisabled(1, blocked)
    }

    private fun refreshPlayButton() {
        val btn = btnPlay ?: return
        val speech = runCatching { SpeechHub.manager }.getOrNull()
        val speaking = speech?.isSpeaking?.value == true
        val paused = speech?.isPaused?.value == true
        // 旧版玻璃胶囊：朗读白字无段底，状态只变文案。
        capsuleBar?.setSegmentStyle(0, fill = null, stroke = null)
        btn.setTextColor(0xFFFFFFFF.toInt())
        when {
            AppState.recitationMode.value -> {
                val pending = AppState.recitationDebug.value.pendingConfirm
                btn.text = if (pending) "确认朗读" else "▶ 朗读"
                setPlayIcon(btn, kind = if (speaking) 2 else 0)
            }
            AppState.memoryMode.value -> {
                btn.text = when {
                    savingText != null && savingWaitingAi -> "等待翻译…"
                    savingText != null -> "保存中…"
                    else -> "▶ 朗读并记忆"
                }
                setPlayIcon(btn, kind = if (speaking) 2 else 0)
            }
            speaking -> { btn.text = "❚❚ 暂停"; setPlayIcon(btn, kind = 2) }
            paused -> { btn.text = "▶ 继续"; setPlayIcon(btn, kind = 1) }
            else -> { btn.text = "▶ 朗读"; setPlayIcon(btn, kind = 0) }
        }
        // 播放中：均衡器动画（kind=2）+ 原文下 accent 进度细线；
        // 无 TTS 进度分数可得，细线作状态指示（不伪造百分比）。
        vPlayProgress?.visibility = if (speaking) View.VISIBLE else View.GONE
        if (speaking && !reducedMotion()) {
            if (equalizerAnimator?.isRunning != true) {
                equalizerAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                    duration = 640
                    repeatCount = ValueAnimator.INFINITE
                    addUpdateListener {
                        equalizerDrawable.phase = it.animatedValue as Float
                        equalizerDrawable.invalidateSelf()
                    }
                    start()
                }
            }
        } else {
            equalizerAnimator?.cancel(); equalizerAnimator = null
            equalizerDrawable.phase = 0.35f
        }
    }

    /** kind: 0=ic_volume 1=ic_play 2=均衡器（播放中）。图标 20dp 置于标签上方。 */
    private fun setPlayIcon(btn: Button, kind: Int) {
        // 旧版样式：播放符号在文案内（▶/❚❚），无上方图标。
        if (kind == playIconKind) return
        playIconKind = kind
        btn.setCompoundDrawables(null, null, null, null)
    }

    private fun tintedIcon(resId: Int, colorRes: Int): Drawable {
        // 图标加载失败不许崩：退透明占位，按钮文案仍可用。
        val d = runCatching {
            ContextCompat.getDrawable(
                ContextThemeWrapper(this, R.style.Theme_EnglishOverlay), resId
            )?.mutate()
        }.getOrNull() ?: return ColorDrawable(Color.TRANSPARENT)
        runCatching { d.setTint(token(colorRes)) }
        return d
    }

    private fun setSegmentIcon(btn: Button?, resId: Int, colorRes: Int) {
        btn ?: return
        val icon = tintedIcon(resId, colorRes)
        icon.setBounds(0, 0, dp(20), dp(20))
        btn.setCompoundDrawables(null, icon, null, null)
        btn.compoundDrawablePadding = dp(2)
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
        if (panelView == null) {
            // V5.1：面板创建曾失败时点球重试，仍失败只提示不崩。
            runCatching { createPanel() }.onFailure { e ->
                Log.e(TAG, "createPanel retry failed", e)
                AppState.lastError.value = "悬浮面板创建失败：${e.message}"
                toast("悬浮面板创建失败，请重启应用再试")
            }
        }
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
        // 从球位置缩放展开 220ms ease-out，球同步收缩消失（移除动画时时长 0）。
        val panelH = panel.height.takeIf { it > 0 } ?: dp(240)
        val ballCx = (ballParams?.x ?: 0) + (ballView?.width?.takeIf { it > 0 } ?: dp(64)) / 2f
        val ballCy = (ballParams?.y ?: 0) + (ballView?.height?.takeIf { it > 0 } ?: dp(64)) / 2f
        panel.pivotX = (ballCx - (panelParams?.x ?: 0)).coerceIn(0f, panelWidth().toFloat())
        panel.pivotY = (ballCy - (panelParams?.y ?: 0)).coerceIn(0f, panelH.toFloat())
        panel.visibility = View.VISIBLE
        panel.alpha = 0f
        panel.scaleX = 0.82f
        panel.scaleY = 0.82f
        panel.elevation = dp(24).toFloat()
        // V4.6：展开从球放大带过冲 + 扫光
        (panel as? GlassPanelLayout)?.let { if (!reducedMotion()) it.startSheen() }
        panel.animate().alpha(1f).scaleX(1f).scaleY(1f)
            .setDuration(animMs(280))
            .setInterpolator(OvershootInterpolator(1.4f))
            .withEndAction {
                panel.elevation = dp(12).toFloat()
                if (capsuleBar?.isTouchingOrAnimating != true && !panelDragFxRunning) {
                    HighRefresh.clearSurfaceFrameRate(panel)
                }
                publishPanelRect()
            }
            .start()
        ball.animate().alpha(0f).scaleX(0.55f).scaleY(0.55f)
            .setDuration(animMs(180))
            .withEndAction { ball.visibility = View.GONE }
            .start()
    }

    // ---------------- 面板展开实时识别 ----------------

    private var realtimeRunnable: Runnable? = null
    private var nudgeDirection = 1

    /** 上报展开面板归一化矩形，OCR 流水线据此排除面板自身文字。 */
    private fun publishPanelRect() {
        val p = panelParams ?: return
        val sw = screenWidth().coerceAtLeast(1)
        val sh = screenHeight().coerceAtLeast(1)
        val panelH = panelView?.height?.takeIf { it > 0 } ?: dp(240)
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
        vStatusDot?.setBackgroundResource(R.drawable.dot_accent)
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
        // 收回球位置 180ms ease-in；球同步长回。
        val panelH = panel.height.takeIf { it > 0 } ?: dp(240)
        val ballCx = (ballParams?.x ?: 0) + (ballView?.width?.takeIf { it > 0 } ?: dp(64)) / 2f
        val ballCy = (ballParams?.y ?: 0) + (ballView?.height?.takeIf { it > 0 } ?: dp(64)) / 2f
        panel.pivotX = (ballCx - (panelParams?.x ?: 0)).coerceIn(0f, panelWidth().toFloat())
        panel.pivotY = (ballCy - (panelParams?.y ?: 0)).coerceIn(0f, panelH.toFloat())
        (panel as? GlassPanelLayout)?.let { if (!reducedMotion()) it.startSheen() }
        panel.animate().alpha(0f).scaleX(0.82f).scaleY(0.82f)
            .setDuration(animMs(220))
            .setInterpolator(AccelerateInterpolator())
            .withEndAction {
                panel.visibility = View.GONE
                HighRefresh.clearSurfaceFrameRate(panel)
                AppState.panelRectNorm = null
                publishBallNorm()
                isPanelVisible = false
            }
            .start()
        ball.visibility = View.VISIBLE
        ball.alpha = 0f
        ball.scaleX = 0.55f
        ball.scaleY = 0.55f
        // V4.6：收起缩回球、球长回带过冲 + 扫光
        (ballCore as? GlassBallLayout)?.let { if (!reducedMotion()) it.startSheen() }
        ball.animate().alpha(1f).scaleX(1f).scaleY(1f)
            .setDuration(animMs(260))
            .setInterpolator(OvershootInterpolator(1.8f))
            .start()
        refreshBallState()
    }

    // ---------------- 悬浮球动画 ----------------

    /**
     * 悬浮球状态环（颜色只表状态）：记忆 accent 实环+右上点；背诵 ice 实环；
     * 识别中（AI 分析/翻译）accent 细环缓慢旋转；AI 启用右下 mint 点；空闲无环。
     * isScanning 是录屏运行态而非单帧识别，故旋转环以 aiStatus 为准，
     * 避免常驻旋转。静止零动画（旋转仅识别中且未移除动画）。
     */
    private fun refreshBallState() {
        val ring = ringOuter ?: return
        ringInner?.visibility = if (AppState.memoryMode.value) View.VISIBLE else View.GONE
        ballAiDot?.visibility = if (aiEnabled()) View.VISIBLE else View.GONE
        val recognizing = AppState.aiStatus.value == AiStatus.ANALYZING ||
            AppState.aiStatus.value == AiStatus.TRANSLATING
        when {
            AppState.memoryMode.value -> {
                stopRingRotation()
                ring.background = ringDrawable(token(R.color.accent), dp(2))
                ring.rotation = 0f; ring.alpha = 1f; ring.visibility = View.VISIBLE
            }
            AppState.recitationMode.value -> {
                stopRingRotation()
                ring.background = ringDrawable(token(R.color.ice), dp(2))
                ring.rotation = 0f; ring.alpha = 1f; ring.visibility = View.VISIBLE
            }
            recognizing -> {
                // 细环带缺口（虚线描边）旋转才可见；移除动画时静态显示。
                ring.background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.TRANSPARENT)
                    setStroke(dp(2), token(R.color.accent), dp(10).toFloat(), dp(7).toFloat())
                }
                ring.alpha = 1f; ring.visibility = View.VISIBLE
                if (!reducedMotion() && ballView?.visibility == View.VISIBLE &&
                    ringAnimator?.isRunning != true) {
                    ringAnimator = ValueAnimator.ofFloat(0f, 360f).apply {
                        duration = 2400
                        repeatCount = ValueAnimator.INFINITE
                        interpolator = android.view.animation.LinearInterpolator()
                        addUpdateListener { ring.rotation = it.animatedValue as Float }
                        start()
                    }
                }
            }
            else -> {
                stopRingRotation()
                ring.visibility = View.GONE
            }
        }
    }

    private fun stopRingRotation() {
        ringAnimator?.cancel(); ringAnimator = null
        ringOuter?.rotation = 0f
    }

    private fun startScanAnimation() {
        ballView?.let { HighRefresh.requestSurfaceFrameRate(it, HighRefresh.targetFps(this)) }
        refreshBallState()
    }

    private fun stopScanAnimation() {
        ballView?.let { HighRefresh.clearSurfaceFrameRate(it) }
        refreshBallState()
    }

    /** 识别到新英文：球体轻微弹性放大一次（无颜色闪烁）。 */
    private fun flashBallSuccess() {
        val core = ballCore ?: return
        if (ballView?.visibility != View.VISIBLE || reducedMotion()) return
        ballView?.let { HighRefresh.requestSurfaceFrameRate(it, HighRefresh.targetFps(this)) }
        core.animate().cancel()
        core.scaleX = 1f; core.scaleY = 1f
        core.animate().scaleX(1.08f).scaleY(1.08f).setDuration(120)
            .withEndAction {
                core.animate().scaleX(1f).scaleY(1f).setDuration(200)
                    .setInterpolator(OvershootInterpolator(1.6f))
                    .withEndAction {
                        if (ringAnimator?.isRunning != true) {
                            ballView?.let { HighRefresh.clearSurfaceFrameRate(it) }
                        }
                    }.start()
            }
            .start()
    }

    /** V4.6：球按压缩小约 0.9 + 扫光，松手弹簧过冲回弹。 */
    private fun onBallPress(pressed: Boolean) {
        val core = ballCore ?: return
        if (pressed) {
            ballView?.let { HighRefresh.requestSurfaceFrameRate(it, HighRefresh.targetFps(this)) }
            (core as? GlassBallLayout)?.let { if (!reducedMotion()) it.startSheen() }
            core.animate().cancel()
            core.animate().scaleX(0.90f).scaleY(0.90f).setDuration(animMs(120))
                .setInterpolator(DecelerateInterpolator()).start()
        } else {
            (core as? GlassBallLayout)?.setGlassShift(0f, 0f)
            core.animate().cancel()
            core.animate().scaleX(1f).scaleY(1f).setDuration(animMs(340))
                .setInterpolator(OvershootInterpolator(2.2f))
                .withEndAction {
                    if (ringAnimator?.isRunning != true) {
                        ballView?.let { HighRefresh.clearSurfaceFrameRate(it) }
                    }
                }.start()
        }
    }

    /** V4.6：球拖动液态拉伸约 8%，高光随拖动方向移动。 */
    private fun onBallDragVelocity(vx: Float, vy: Float) {
        val core = ballCore ?: return
        val stretchX = (kotlin.math.abs(vx) / dp(90)).coerceAtMost(0.08f)
        val stretchY = (kotlin.math.abs(vy) / dp(90)).coerceAtMost(0.08f)
        core.animate().cancel()
        core.scaleX = 1f + stretchX - stretchY * 0.5f
        core.scaleY = 1f + stretchY - stretchX * 0.5f
        (core as? GlassBallLayout)?.setGlassShift(
            (vx * 0.6f).coerceIn(-dp(10).toFloat(), dp(10).toFloat()),
            (vy * 0.6f).coerceIn(-dp(10).toFloat(), dp(10).toFloat())
        )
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
     * 整面板拖动：非按钮/非可点区拖动（任意位置停留、不吸附、边界钳制）。
     * 内容区（contentScroll）长内容时纵向内滚优先：横向主导、或内容不可
     * 纵滚时才转面板拖动；短内容（常态）整面板可拖。操作栏子树不挂，
     * 滑动选择优先，防误拖。
     */
    private fun attachPanelDrag(root: View, params: WindowManager.LayoutParams) {
        var downRawX = 0f
        var downRawY = 0f
        var startX = 0
        var startY = 0
        var dragging = false
        var tracker: VelocityTracker? = null

        fun beginDrag() {
            dragging = true
            isPanelDragging = true // 拖动期间禁止隐藏截帧，防闪烁
            beginPanelDragFx()
        }
        fun moveDrag(event: MotionEvent) {
            tracker?.computeCurrentVelocity(1000)
            updatePanelDragFxTargets(tracker?.xVelocity ?: 0f, tracker?.yVelocity ?: 0f)
            val panelH = panelView?.height?.takeIf { it > 0 } ?: dp(240)
            params.x = (startX + (event.rawX - downRawX)).toInt()
                .coerceIn(0, (screenWidth() - params.width).coerceAtLeast(0))
            params.y = (startY + (event.rawY - downRawY)).toInt()
                .coerceIn(0, (screenHeight() - panelH).coerceAtLeast(0))
            panelView?.let { safeUpdateLayout(it, params) }
            publishPanelRect()
        }
        fun endDrag() {
            tracker?.recycle(); tracker = null
            if (dragging) {
                lastPanelDragEndAtMs = SystemClock.elapsedRealtime()
                ScreenCaptureService.onPanelExpandedOrMoved()
                endPanelDragFx()
            }
            dragging = false
            isPanelDragging = false
            publishPanelRect()
        }
        fun down(event: MotionEvent) {
            downRawX = event.rawX; downRawY = event.rawY
            startX = params.x; startY = params.y
            dragging = false
            tracker?.recycle()
            tracker = VelocityTracker.obtain().also { it.addMovement(event) }
        }

        val listener = View.OnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> { down(event); true }
                MotionEvent.ACTION_MOVE -> {
                    tracker?.addMovement(event)
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    if (!dragging && abs(dx) + abs(dy) > dp(10)) beginDrag()
                    if (dragging) moveDrag(event)
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { endDrag(); true }
                else -> false
            }
        }
        // 内容区：先让 ScrollView 纵滚；横向主导或不可纵滚且超阈值才接管拖面板。
        val contentListener = View.OnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> { down(event); false }
                MotionEvent.ACTION_MOVE -> {
                    tracker?.addMovement(event)
                    if (!dragging) {
                        val dx = event.rawX - downRawX
                        val dy = event.rawY - downRawY
                        val scrollable = view.canScrollVertically(1) || view.canScrollVertically(-1)
                        if (abs(dx) + abs(dy) > dp(10) &&
                            (abs(dx) > abs(dy) || !scrollable)) beginDrag()
                    }
                    if (dragging) { moveDrag(event); true } else false
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val was = dragging; endDrag(); was
                }
                else -> false
            }
        }
        fun bind(view: View) {
            if (view is Button || view is ImageButton) return
            if (view.id == R.id.capsuleBar) return
            if (view.id == R.id.contentScroll) {
                view.setOnTouchListener(contentListener)
                return // 内容子树不逐个挂，保内滚与展开/原文切换点击
            }
            if (view.isClickable) return
            view.setOnTouchListener(listener)
            if (view is ViewGroup) {
                for (i in 0 until view.childCount) bind(view.getChildAt(i))
            }
        }
        bind(root)
    }

    // ---------------- 面板拖动动效（V5.2 恢复 V4.6 玻璃数值） ----------------

    /** 拖动越过阈值：浮起（elevation→dp44）、扫光、投高帧率票、启动帧循环。 */
    private fun beginPanelDragFx() {
        val panel = panelView ?: return
        panel.animate().cancel()
        if (panel.width > 0) panel.pivotX = panel.width / 2f
        if (panel.height > 0) panel.pivotY = panel.height / 2f
        if (panelFxElevation <= 0f) panelFxElevation = dp(12).toFloat()
        panelDragActive = true
        panelFxVelRotation = 0f; panelFxVelScaleX = 0f
        panelFxVelScaleY = 0f; panelFxVelElevation = 0f
        panelFxVelHighlight = 0f; panelFxVelRimGlow = 0f
        panelFxVelParallaxX = 0f; panelFxVelParallaxY = 0f
        if (!reducedMotion()) (panel as? GlassPanelLayout)?.startSheen()
        HighRefresh.requestSurfaceFrameRate(panel, HighRefresh.targetFps(this))
        if (!panelDragFxRunning) {
            panelDragFxRunning = true
            panelDragFxLastNanos = 0L
            Choreographer.getInstance().postFrameCallback(panelDragFxCallback)
        }
    }

    /**
     * 速度 -> V4.6 目标：倾斜 ±4°、浮起 1.03 + 拉伸最高约 3.5%（交叉挤压）、
     * 高光横移 ±dp28、rimGlow 随速度增亮、内容视差 ±dp6。位置 1:1 跟手。
     */
    private fun updatePanelDragFxTargets(vx: Float, vy: Float) {
        panelFxTargetRotation = (vx * 0.0022f).coerceIn(-4f, 4f)
        val stretchX = (abs(vx) / 60000f).coerceAtMost(0.035f)
        val stretchY = (abs(vy) / 60000f).coerceAtMost(0.035f)
        panelFxTargetScaleX = 1.03f + stretchX - stretchY * 0.4f
        panelFxTargetScaleY = 1.03f + stretchY - stretchX * 0.4f
        panelFxTargetHighlight = (vx * 0.01f)
            .coerceIn(-dp(28).toFloat(), dp(28).toFloat())
        val speed = kotlin.math.hypot(vx, vy)
        panelFxTargetRimGlow = (0.3f + speed / 2500f).coerceAtMost(1f)
        panelFxTargetParallaxX = (-vx * 0.0016f)
            .coerceIn(-dp(6).toFloat(), dp(6).toFloat())
        panelFxTargetParallaxY = (-vy * 0.0016f)
            .coerceIn(-dp(6).toFloat(), dp(6).toFloat())
    }

    /** 松手：扫光 + 目标回静止，弹簧物理回弹带过冲（V4.6）。 */
    private fun endPanelDragFx() {
        panelDragActive = false
        panelFxTargetRotation = 0f
        panelFxTargetScaleX = 1f
        panelFxTargetScaleY = 1f
        panelFxTargetHighlight = 0f
        panelFxTargetRimGlow = 0f
        panelFxTargetParallaxX = 0f
        panelFxTargetParallaxY = 0f
        if (!reducedMotion()) (panelView as? GlassPanelLayout)?.startSheen()
        if (!panelDragFxRunning && panelView != null) {
            panelDragFxRunning = true
            panelDragFxLastNanos = 0L
            Choreographer.getInstance().postFrameCallback(panelDragFxCallback)
        }
    }

    /** 立即复位拖动动效（收起/授权撤销/展开前，防残留倾斜/视差/边缘光）。 */
    private fun resetPanelDragFx() {
        panelDragFxRunning = false
        panelDragActive = false
        Choreographer.getInstance().removeFrameCallback(panelDragFxCallback)
        panelFxRotation = 0f; panelFxScaleX = 1f; panelFxScaleY = 1f
        panelFxElevation = dp(12).toFloat()
        panelFxHighlight = 0f; panelFxRimGlow = 0f
        panelFxParallaxX = 0f; panelFxParallaxY = 0f
        panelView?.let { panel ->
            panel.rotation = 0f
            panel.scaleX = 1f; panel.scaleY = 1f
            panel.elevation = dp(12).toFloat()
            (panel as? GlassPanelLayout)?.setGlassFx(0f, 0f)
        }
        contentScroll?.translationX = 0f
        contentScroll?.translationY = 0f
        panelHeader?.translationX = 0f
        panelHeader?.translationY = 0f
    }

    private fun onPanelDragFxFrame(frameTimeNanos: Long) {
        if (!panelDragFxRunning) return
        val panel = panelView
        if (panel == null) { panelDragFxRunning = false; return }
        val dt = if (panelDragFxLastNanos == 0L) {
            1f / HighRefresh.targetFps(this).coerceAtLeast(30f)
        } else {
            ((frameTimeNanos - panelDragFxLastNanos) / 1_000_000_000f).coerceIn(0.001f, 0.05f)
        }
        panelDragFxLastNanos = frameTimeNanos
        val restElevation = dp(12).toFloat()
        val liftElevation = dp(44).toFloat() // V4.6 拖动浮起阴影
        if (reducedMotion()) {
            panel.rotation = 0f; panel.scaleX = 1f; panel.scaleY = 1f
            panel.elevation = if (panelDragActive) dp(20).toFloat() else restElevation
            (panel as? GlassPanelLayout)?.setGlassFx(0f, 0f)
            contentScroll?.translationX = 0f; contentScroll?.translationY = 0f
            panelHeader?.translationX = 0f; panelHeader?.translationY = 0f
            if (!panelDragActive) {
                panelDragFxRunning = false
                if (capsuleBar?.isTouchingOrAnimating != true) {
                    HighRefresh.clearSurfaceFrameRate(panel)
                }
                return
            }
            Choreographer.getInstance().postFrameCallback(panelDragFxCallback)
            return
        }
        if (panelDragActive) {
            fun smooth(cur: Float, target: Float, k: Float): Float {
                val f = 1f - kotlin.math.exp(-k * dt)
                return cur + (target - cur) * f
            }
            panelFxRotation = smooth(panelFxRotation, panelFxTargetRotation, 14f)
            panelFxScaleX = smooth(panelFxScaleX, panelFxTargetScaleX, 14f)
            panelFxScaleY = smooth(panelFxScaleY, panelFxTargetScaleY, 14f)
            panelFxElevation = smooth(panelFxElevation, liftElevation, 12f)
            panelFxHighlight = smooth(panelFxHighlight, panelFxTargetHighlight, 14f)
            panelFxRimGlow = smooth(panelFxRimGlow, panelFxTargetRimGlow, 14f)
            panelFxParallaxX = smooth(panelFxParallaxX, panelFxTargetParallaxX, 14f)
            panelFxParallaxY = smooth(panelFxParallaxY, panelFxTargetParallaxY, 14f)
        } else {
            // 弹簧回弹带过冲（阻尼比约 0.5）：倾斜/缩放/阴影/高光/边缘光/视差同物理
            val stiffness = 300f
            val damping = 15f
            fun spring(cur: Float, target: Float, vel: Float): Pair<Float, Float> {
                val v = vel + (stiffness * (target - cur) - damping * vel) * dt
                return Pair(cur + v * dt, v)
            }
            spring(panelFxRotation, 0f, panelFxVelRotation)
                .let { panelFxRotation = it.first; panelFxVelRotation = it.second }
            spring(panelFxScaleX, 1f, panelFxVelScaleX)
                .let { panelFxScaleX = it.first; panelFxVelScaleX = it.second }
            spring(panelFxScaleY, 1f, panelFxVelScaleY)
                .let { panelFxScaleY = it.first; panelFxVelScaleY = it.second }
            spring(panelFxElevation, restElevation, panelFxVelElevation)
                .let { panelFxElevation = it.first; panelFxVelElevation = it.second }
            spring(panelFxHighlight, 0f, panelFxVelHighlight)
                .let { panelFxHighlight = it.first; panelFxVelHighlight = it.second }
            spring(panelFxRimGlow, 0f, panelFxVelRimGlow)
                .let { panelFxRimGlow = it.first; panelFxVelRimGlow = it.second }
            spring(panelFxParallaxX, 0f, panelFxVelParallaxX)
                .let { panelFxParallaxX = it.first; panelFxVelParallaxX = it.second }
            spring(panelFxParallaxY, 0f, panelFxVelParallaxY)
                .let { panelFxParallaxY = it.first; panelFxVelParallaxY = it.second }
        }
        panel.rotation = panelFxRotation
        panel.scaleX = panelFxScaleX
        panel.scaleY = panelFxScaleY
        panel.elevation = panelFxElevation
        (panel as? GlassPanelLayout)?.setGlassFx(panelFxHighlight, panelFxRimGlow)
        // 内容视差：内容/标题栏反向微移，与面板倾斜拉开层次
        contentScroll?.translationX = panelFxParallaxX
        contentScroll?.translationY = panelFxParallaxY
        panelHeader?.translationX = panelFxParallaxX * 0.6f
        panelHeader?.translationY = panelFxParallaxY * 0.6f
        val settled = !panelDragActive &&
            abs(panelFxRotation) < 0.02f && abs(panelFxVelRotation) < 0.5f &&
            abs(panelFxScaleX - 1f) < 0.0008f && abs(panelFxScaleY - 1f) < 0.0008f &&
            abs(panelFxElevation - restElevation) < 0.5f &&
            abs(panelFxHighlight) < 0.5f && abs(panelFxRimGlow) < 0.01f &&
            abs(panelFxParallaxX) < 0.2f && abs(panelFxParallaxY) < 0.2f
        if (settled) {
            resetPanelDragFx()
            if (capsuleBar?.isTouchingOrAnimating != true) {
                HighRefresh.clearSurfaceFrameRate(panel)
            }
            return
        }
        Choreographer.getInstance().postFrameCallback(panelDragFxCallback)
    }

    private fun ringDrawable(color: Int, strokePx: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.TRANSPARENT)
            setStroke(strokePx, color)
        }

    // ---------------- 工具 ----------------

    private fun safeUpdateLayout(view: View, params: WindowManager.LayoutParams) {
        runCatching { windowManager.updateViewLayout(view, params) }
            .onFailure { Log.w(TAG, "updateViewLayout failed", it) }
    }

    /** 旧版矮胖面板：宽约 82% 屏宽（上限 400dp）。 */
    private fun panelWidth(): Int =
        min((screenWidth() * 0.82f).toInt(), dp(400)).coerceAtLeast(dp(300))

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
 * 内容区 ScrollView：高度自适应，上限为 [maxHeightPx]（40% 屏高），超出内滚。
 */
class MaxHeightScrollView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null, defStyleAttr: Int = 0
) : ScrollView(context, attrs, defStyleAttr) {
    var maxHeightPx: Int = Int.MAX_VALUE
        set(value) { field = value; requestLayout() }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val capped = MeasureSpec.makeMeasureSpec(
            minOf(MeasureSpec.getSize(heightMeasureSpec).takeIf { it > 0 } ?: maxHeightPx, maxHeightPx),
            MeasureSpec.AT_MOST
        )
        super.onMeasure(widthMeasureSpec, capped)
    }
}

/** 播放中均衡器图标：4 根纯色竖条随 [phase] 起伏（零分配，颜色由调用方给 token）。 */
private class EqualizerDrawable(
    private val sizePx: Int, private val barColor: Int
) : Drawable() {
    var phase: Float = 0.35f
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = barColor; style = Paint.Style.FILL
    }
    private val barRect = RectF()
    private val offsets = floatArrayOf(0f, 0.25f, 0.5f, 0.75f)

    override fun draw(canvas: Canvas) {
        val b = bounds
        val barWidth = b.width() / 7f
        var x = b.left + barWidth * 0.5f
        for (off in offsets) {
            val wave = 0.35f + 0.6f *
                kotlin.math.abs(kotlin.math.sin((phase + off) * Math.PI * 2).toFloat())
            val barHeight = b.height() * wave
            val top = b.top + (b.height() - barHeight) / 2f
            barRect.set(x, top, x + barWidth, top + barHeight)
            canvas.drawRoundRect(barRect, barWidth / 2, barWidth / 2, paint)
            x += barWidth * 1.6f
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
 * 操作栏三段（深夜词典视觉 + 保留真跟手滑动物理）。
 *
 * V5.2 恢复 V4.6 玻璃质感：操作栏墨蓝渐变底 + 顶部高光线、滑块
 * 玻璃透镜（渐变填充 + 高光斑随速度移动 + 边缘发光）、速度拉伸放大。
 * 深夜词典配色/三段布局保留，段底颜色只表状态（朗读 accent 实心、
 * 记忆开 accent_soft+accent 描边、背诵开 ice_soft+ice 描边）。
 * 真跟手滑动/意图判定/点按扩散/松手即时触发/弹簧吸附全部保留。
 * 互斥置灰段（setSegmentDisabled）点按/长按/滑入松手不触发、回调提示。
 *
 * 性能：Choreographer 帧循环只在触摸/弹簧/淡出期间运行，静止零重绘；
 * onDraw 零分配；HighRefresh + ADPF 保留；移除动画时点按/弹簧动画跳过。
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

    // 段纯色样式（数组存储，onDraw 零分配迭代）：fill/stroke + 互斥禁用
    private var segFill = IntArray(8)
    private var segFillPresent = BooleanArray(8)
    private var segStroke = IntArray(8)
    private var segStrokePresent = BooleanArray(8)
    private var segDisabled = BooleanArray(8)

    /** 互斥置灰段被点按/长按/滑入松手时回调（不触发该段）。 */
    var onDisabledSegment: ((Int) -> Unit)? = null
    private var longPressFired = false

    /** 低性能/移除动画降级：跳过发光与高光斑叠层，只保留透镜本体+描边。 */
    private var lowFx = false

    private fun reducedMotion(): Boolean = runCatching {
        Settings.Global.getFloat(
            context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
    }.getOrDefault(false)

    // 深夜词典 token（构造时取一次，onDraw 不查资源）
    private val colSurface2 = ContextCompat.getColor(context, R.color.surface_2)
    private val colOutline = ContextCompat.getColor(context, R.color.outline)
    private val colText1 = ContextCompat.getColor(context, R.color.text_1)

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

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL; color = colSurface2
    }
    // 玻璃渐变缓存（onSizeChanged 建，onDraw 零分配；Matrix 平移复用）
    private var barGradient: LinearGradient? = null
    private var lensGradient: LinearGradient? = null
    private val gradientMatrix = Matrix()
    private val highlightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL; color = Color.WHITE
    }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = dpF(3f); color = Color.WHITE
    }
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = dpF(1f); color = 0x66FFFFFF
    }
    private val segFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val segStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = dpF(1f)
    }
    private val dividerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = dpF(1f); color = 0x40FFFFFF
    }
    // 滑块：纯色半透明填充 + 实线描边（无渐变高光）
    private val lensPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL; color = ColorUtils.setAlphaComponent(colText1, 36)
    }
    private val lensRimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = dpF(1.5f); color = colText1
    }
    private val pressPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL; color = ColorUtils.setAlphaComponent(colText1, 30)
    }
    private val tapPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL; color = colText1
    }
    private val capsuleRect = RectF()
    private val segRect = RectF()
    private val lensRect = RectF()
    private val clipPath = Path()
    private val pressRect = RectF()
    private val tapClipPath = Path()

    init {
        setWillNotDraw(false)
        isClickable = true
        isFocusable = false
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w == 0 || h == 0) return
        capsuleRect.set(dpF(0.5f), dpF(0.5f), w - dpF(0.5f), h - dpF(0.5f))
        // 操作栏玻璃底：上亮下暗墨蓝渐变（全不透明，不透字）
        barGradient = LinearGradient(
            0f, 0f, 0f, h.toFloat(),
            intArrayOf(0x8C5A6E8C.toInt(), 0x732E3D57, 0x80141E30.toInt()),
            floatArrayOf(0f, 0.5f, 1f), Shader.TileMode.CLAMP
        )
        // 透镜玻璃填充：单位高度渐变，绘制时 Matrix 缩放/平移到透镜矩形
        lensGradient = LinearGradient(
            0f, 0f, 0f, 1f,
            intArrayOf(
                ColorUtils.setAlphaComponent(Color.WHITE, 120),
                ColorUtils.setAlphaComponent(Color.WHITE, 38),
                ColorUtils.setAlphaComponent(Color.WHITE, 14)
            ),
            floatArrayOf(0f, 0.45f, 1f), Shader.TileMode.CLAMP
        )
        clipPath.reset()
        clipPath.addRoundRect(capsuleRect, h / 2f, h / 2f, Path.Direction.CW)
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        val row = getChildAt(0) as? ViewGroup ?: return
        if (segmentViews.size != row.childCount) {
            segmentViews = Array(row.childCount) { row.getChildAt(it) }
        } else {
            for (i in segmentViews.indices) segmentViews[i] = row.getChildAt(i)
        }
    }

    /** 设置段纯色底/描边（null=无）。朗读 accent、记忆/背诵开关态用。 */
    fun setSegmentStyle(index: Int, fill: Int?, stroke: Int?) {
        if (index < 0) return
        ensureCapacity(index)
        segFillPresent[index] = fill != null
        if (fill != null) segFill[index] = fill
        segStrokePresent[index] = stroke != null
        if (stroke != null) segStroke[index] = stroke
        invalidateSegment(index)
    }

    /** 兼容旧签名：等价于只设段底色。 */
    fun setSegmentTint(index: Int, color: Int?) = setSegmentStyle(index, color, null)

    /** 互斥置灰：该段不触发，点按/长按/滑入松手回调 [onDisabledSegment]。 */
    fun setSegmentDisabled(index: Int, disabled: Boolean) {
        if (index < 0) return
        ensureCapacity(index)
        segDisabled[index] = disabled
    }

    private fun isDisabled(index: Int): Boolean =
        index in segDisabled.indices && segDisabled[index]

    private fun ensureCapacity(index: Int) {
        if (index < segFill.size) return
        val n = maxOf(index + 1, segFill.size * 2)
        segFill = segFill.copyOf(n); segFillPresent = segFillPresent.copyOf(n)
        segStroke = segStroke.copyOf(n); segStrokePresent = segStrokePresent.copyOf(n)
        segDisabled = segDisabled.copyOf(n)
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
        val corner = height / 2f
        // 玻璃操作栏底（墨蓝渐变）+ 顶部高光线 + outline 描边
        fillPaint.shader = barGradient
        canvas.drawRoundRect(capsuleRect, corner, corner, fillPaint)
        fillPaint.shader = null
        highlightPaint.alpha = 34
        canvas.drawLine(
            capsuleRect.left + dpF(14f), capsuleRect.top + dpF(1f),
            capsuleRect.right - dpF(14f), capsuleRect.top + dpF(1f), highlightPaint
        )
        canvas.save()
        canvas.clipPath(clipPath)
        val segs = segmentViews
        // 段纯色底/描边（内缩 3dp、12dp 圆角）
        val segCount = minOf(segs.size, segFill.size)
        for (index in 0 until segCount) {
            if (!segFillPresent[index] && !segStrokePresent[index]) continue
            val v = segs[index]
            val inset = dpF(3f)
            segRect.set(v.left + inset, inset, v.right - inset, height - inset)
            if (segFillPresent[index]) {
                segFillPaint.color = segFill[index]
                canvas.drawRoundRect(segRect, segRect.height() / 2f, segRect.height() / 2f, segFillPaint)
            }
            if (segStrokePresent[index]) {
                segStrokePaint.color = segStroke[index]
                canvas.drawRoundRect(segRect, segRect.height() / 2f, segRect.height() / 2f, segStrokePaint)
            }
        }
        // 段间发丝分隔线
        for (i in 1 until segs.size) {
            val x = segs[i].left.toFloat()
            canvas.drawLine(x, dpF(12f), x, height - dpF(12f), dividerPaint)
        }
        // 待判定按压反馈：被触段纯色微亮
        if (pressGlow > 0.01f && pressIndex in segs.indices) {
            val v = segs[pressIndex]
            val inset = dpF(3f)
            pressRect.set(v.left + inset, inset, v.right - inset, height - inset)
            pressPaint.alpha = (pressGlow * 72f).toInt()
            canvas.drawRoundRect(pressRect, pressRect.height() / 2f, pressRect.height() / 2f, pressPaint)
        }
        // 点按反馈：段内纯色亮起 + 触点扩散圆（alpha 包络，无渐变）
        if (tapActive && tapIndex in segs.indices) {
            val v = segs[tapIndex]
            val inset = dpF(3f)
            pressRect.set(v.left + inset, inset, v.right - inset, height - inset)
            val pr = tapProgress.coerceIn(0f, 1f)
            tapPaint.alpha = (kotlin.math.sin(pr * Math.PI).toFloat() * 88f).toInt()
            canvas.drawRoundRect(pressRect, pressRect.height() / 2f, pressRect.height() / 2f, tapPaint)
            tapClipPath.reset()
            tapClipPath.addRoundRect(pressRect, pressRect.height() / 2f, pressRect.height() / 2f, Path.Direction.CW)
            canvas.save()
            canvas.clipPath(tapClipPath)
            val radius = (0.18f + 0.82f * pr) * pressRect.width() * 0.78f
            tapPaint.alpha = ((1f - pr) * (1f - pr) * 170f).toInt()
            canvas.drawCircle(tapX, tapY, radius, tapPaint)
            canvas.restore()
        }
        // 真跟手玻璃透镜：渐变填充 + 高光斑随速度移动 + 边缘发光随拉伸增亮
        if (lensAlpha > 0.01f && lensWidth > 0f) {
            val a = lensAlpha.coerceIn(0f, 1f)
            val w = lensWidth * lensStretch * pressScale
            val inset = dpF(3f)
            val lensH = (height - inset * 2) * pressScale
            val lensTop = (height - lensH) / 2f
            lensRect.set(
                (lensCenterX - w / 2f).coerceAtLeast(dpF(2f)), lensTop,
                (lensCenterX + w / 2f).coerceAtMost(width - dpF(2f)), lensTop + lensH
            )
            // 边缘发光（速度越快拉伸越大、光晕越亮，V4.6 rimGlow）
            glowPaint.alpha = if (lowFx) 0 else
                (a * ((lensStretch - 1f) * 520f).coerceIn(0f, 150f)).toInt()
            if (glowPaint.alpha > 0) {
                canvas.drawRoundRect(lensRect, lensH / 2f, lensH / 2f, glowPaint)
            }
            lensGradient?.let { gradient ->
                gradientMatrix.setScale(1f, lensH)
                gradientMatrix.postTranslate(lensRect.left, lensTop)
                gradient.setLocalMatrix(gradientMatrix)
                lensPaint.shader = gradient
            }
            lensPaint.alpha = (a * 255f).toInt()
            canvas.drawRoundRect(lensRect, lensH / 2f, lensH / 2f, lensPaint)
            lensPaint.shader = null
            // 高光斑：透镜上部椭圆亮斑，横移 = highlightShift（随速度大幅移动）
            highlightPaint.alpha = if (lowFx) 0 else (a * 84f).toInt()
            val spotHalf = lensRect.width() * 0.30f
            val spotCx = (lensRect.centerX() + highlightShift)
                .coerceIn(lensRect.left + spotHalf, lensRect.right - spotHalf)
            segRect.set(
                spotCx - spotHalf, lensTop + dpF(3f),
                spotCx + spotHalf, lensTop + lensH * 0.42f
            )
            canvas.drawOval(segRect, highlightPaint)
            lensRimPaint.alpha = (a * 235f).toInt()
            canvas.drawRoundRect(lensRect, lensH / 2f, lensH / 2f, lensRimPaint)
            if (!lowFx) {
                // 边缘折射：顶部亮弧 + 底部焦散弧（椭圆弧线，随透镜形变）
                val arcInset = dpF(1.5f)
                segRect.set(lensRect.left + arcInset, lensRect.top + arcInset,
                    lensRect.right - arcInset, lensRect.bottom - arcInset)
                lensRimPaint.alpha = (a * 170f).toInt()
                canvas.drawArc(segRect, 195f, 150f, false, lensRimPaint)
                lensRimPaint.alpha = (a * 80f).toInt()
                canvas.drawArc(segRect, 25f, 130f, false, lensRimPaint)
            }
        }
        canvas.restore()
        canvas.drawRoundRect(capsuleRect, corner, corner, rimPaint)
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

    /** 速度 -> 目标拉伸：快滑液态拉长（V4.6 最高约 +30%），慢滑回 1.0。 */
    private fun stretchForVelocity(velocityX: Float): Float =
        1f + (abs(velocityX) / 9000f).coerceAtMost(0.30f)

    /** 速度 -> 高光偏移目标：随方向大幅偏移，钳制 ±16dp（V4.6）。 */
    private fun shiftForVelocity(velocityX: Float): Float =
        (velocityX * 0.008f).coerceIn(-dpF(16f), dpF(16f))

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
            // 互斥置灰段长按（>500ms）提示一次，不触发。
            if (!longPressFired && isDisabled(pressIndex) &&
                SystemClock.elapsedRealtime() - downTimeMs > 500L) {
                longPressFired = true
                onDisabledSegment?.invoke(pressIndex)
            }
            // 待判定：只做按压反馈（被触段微亮+收缩），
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
            pressScale = smooth(pressScale, 0.94f, 18f) // V4.6 按压缩小
            growFactor = smooth(growFactor, 1f, 16f)
            // 拉伸/高光向当前手指速度目标平滑；手指停住时速度归零自然恢复
            lensStretch = smooth(lensStretch, stretchForVelocity(fingerVelocityX), 14f)
            highlightShift = smooth(highlightShift, shiftForVelocity(fingerVelocityX), 14f)
            // 手指停住不再有 MOVE：速度逐帧衰减，拉伸/高光自然回位不僵住
            fingerVelocityX *= kotlin.math.exp(-7f * dtSec)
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
        if (reducedMotion()) {
            // 移除动画：松手即时触发不变，滑块直接消失不播弹簧。
            lensAlpha = 0f; springActive = false; fadeActive = false
            invalidate()
            if (triggerIndex >= 0) segmentViews.getOrNull(triggerIndex)?.performClick()
            endAnimationHints()
            return
        }
        // V5.5：松手瞬间先触发，弹簧动画随后并行播放，绝不等吸附落定。
        if (triggerIndex >= 0) {
            segmentViews.getOrNull(triggerIndex)?.performClick()
        }
        if (!isAttachedToWindow) return // 触发收起/关闭已摘除面板，不再启动画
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
                longPressFired = false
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
                lowFx = reducedMotion() || targetFps <= 60f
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
                // V5.5：松手判定只看手指当前所在区域，无停留/dwell/防抖。
                // 容差放宽（横 ±24dp、纵 ±28dp）：滑动中拇指自然漂移/快速
                // 滑动过冲端段仍算在胶囊内即时触发；明显滑出才取消。
                val inside = event.x >= -dpF(24f) && event.x <= width + dpF(24f) &&
                    event.y >= -dpF(28f) && event.y <= height + dpF(28f)
                val releaseIndex = segmentIndexAt(event.x.coerceIn(0f, width.toFloat()))
                val durationMs = SystemClock.elapsedRealtime() - downTimeMs
                if (!sliding) {
                    // 点按判定：未超滑动阈值。长按静止（>500ms）不误触发，
                    // 按压反馈衰减即可；正常点按松手即时触发被点按钮，
                    // 并播放该段专属扩散/回弹动画（滑块不横穿胶囊）。
                    val index = downIndex
                    if (inside && releaseIndex >= 0 && releaseIndex != index) {
                        // V5.5：短距离滑动（未超 10dp 意图阈值）已滑入相邻
                        // 区域松手 = 滑动触发，立即触发松手所在区域，
                        // 不要求停留、也不受点按时长门拦截。
                        lensCenterX = clampLensCenter(event.x)
                        lensWidth = interpolatedLensWidth(lensCenterX)
                        lensAlpha = 1f
                        if (isDisabled(releaseIndex)) {
                            onDisabledSegment?.invoke(releaseIndex)
                            releaseWithSpring(releaseIndex, velocityX, triggerIndex = -1)
                        } else {
                            releaseWithSpring(releaseIndex, velocityX, triggerIndex = releaseIndex)
                        }
                    } else if (inside && index >= 0 && isDisabled(index) &&
                        releaseIndex == index) {
                        // 互斥置灰：点按只提示不触发（长按已提示过则不重复）。
                        if (!longPressFired) onDisabledSegment?.invoke(index)
                        startFrameLoop()
                    } else if (inside && index >= 0 && durationMs <= 500L &&
                        releaseIndex == index
                    ) {
                        tapIndex = index
                        tapX = event.x
                        tapY = event.y
                        tapProgress = 0f
                        tapActive = !reducedMotion() // 移除动画：只触发不播扩散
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
                    // 不等弹簧吸附、不需停留确认；弹簧带初速度回弹到同一段。
                    // 滑入互斥置灰段松手：不触发，只提示，弹簧照常落定淡出。
                    val index = releaseIndex
                    if (isDisabled(index)) {
                        onDisabledSegment?.invoke(index)
                        releaseWithSpring(index, velocityX, triggerIndex = -1)
                    } else {
                        releaseWithSpring(index, velocityX, triggerIndex = index)
                    }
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

/**
 * V5.2 玻璃面板容器（恢复 V4.6 质感）：深夜词典布局/配色不变，
 * 在内容之上绘制玻璃层——顶部高光渐变、随拖动速度移动的高光斑、
 * rimGlow 边缘发光、拖动开始/松手/展开收起的斜向扫光 sheen。
 * 面板底 bg_panel ≥96% 不透明，玻璃层 alpha 克制，文字不被压、不透字。
 * 无 ?attr 依赖（V5.1 闪退根因不重引入）；绘制零分配（Paint/Path/渐变缓存）。
 */
class GlassPanelLayout @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null, defStyleAttr: Int = 0
) : LinearLayout(context, attrs, defStyleAttr) {

    private val density = resources.displayMetrics.density
    private fun dpF(v: Float): Float = v * density

    private var highlightShiftPx = 0f
    private var rimGlow = 0f
    private var sheenProgress = -1f // <0 无扫光；0..1 扫光进行中
    private var sheenAnimator: ValueAnimator? = null

    private val clipPath = Path()
    private val sheenPath = Path()
    private val rect = RectF()
    private var topGradient: LinearGradient? = null
    private val topPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val spotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL; color = Color.WHITE
    }
    private val sheenPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL; color = Color.WHITE
    }
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = dpF(1.5f)
        color = ContextCompat.getColor(context, R.color.accent)
    }

    /** 拖动帧循环调用：高光横移 + 边缘光强度（变化才重绘）。 */
    fun setGlassFx(highlightShiftPx: Float, rimGlow: Float) {
        val glow = rimGlow.coerceIn(0f, 1f)
        if (abs(this.highlightShiftPx - highlightShiftPx) < 0.5f &&
            abs(this.rimGlow - glow) < 0.01f) return
        this.highlightShiftPx = highlightShiftPx
        this.rimGlow = glow
        invalidate()
    }

    /** 斜向扫光（拖动开始/松手/展开/收起），约 520ms 扫过面板。 */
    fun startSheen() {
        sheenAnimator?.cancel()
        sheenAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 520
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                sheenProgress = it.animatedValue as Float
                invalidate()
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    sheenProgress = -1f
                    invalidate()
                }
            })
            start()
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w == 0 || h == 0) return
        rect.set(0f, 0f, w.toFloat(), h.toFloat())
        clipPath.reset()
        clipPath.addRoundRect(rect, dpF(24f), dpF(24f), Path.Direction.CW)
        topGradient = LinearGradient(
            0f, 0f, 0f, h * 0.55f,
            intArrayOf(
                ColorUtils.setAlphaComponent(Color.WHITE, 30),
                ColorUtils.setAlphaComponent(Color.WHITE, 8),
                Color.TRANSPARENT
            ),
            floatArrayOf(0f, 0.5f, 1f), Shader.TileMode.CLAMP
        )
    }

    override fun dispatchDraw(canvas: Canvas) {
        super.dispatchDraw(canvas)
        if (width == 0 || height == 0) return
        canvas.save()
        canvas.clipPath(clipPath)
        // 顶部玻璃高光渐变
        topPaint.shader = topGradient
        canvas.drawRect(0f, 0f, width.toFloat(), height * 0.55f, topPaint)
        topPaint.shader = null
        // 高光斑：随拖动速度横移（静止在顶部中央微亮）
        val spotHalf = width * 0.34f
        val spotCx = (width / 2f + highlightShiftPx)
            .coerceIn(spotHalf, width - spotHalf)
        rect.set(spotCx - spotHalf, -height * 0.18f, spotCx + spotHalf, height * 0.30f)
        spotPaint.alpha = 26 + (rimGlow * 44f).toInt()
        canvas.drawOval(rect, spotPaint)
        // 斜向扫光带
        if (sheenProgress in 0f..1f) {
            val bandW = width * 0.36f
            val cx = -bandW + (width + bandW * 2) * sheenProgress
            val skew = height * 0.35f
            sheenPath.reset()
            sheenPath.moveTo(cx - bandW / 2, height.toFloat())
            sheenPath.lineTo(cx - bandW / 2 + skew, 0f)
            sheenPath.lineTo(cx + bandW / 2 + skew, 0f)
            sheenPath.lineTo(cx + bandW / 2, height.toFloat())
            sheenPath.close()
            val envelope = kotlin.math.sin(sheenProgress * Math.PI).toFloat()
            sheenPaint.alpha = (envelope * 52f).toInt()
            canvas.drawPath(sheenPath, sheenPaint)
        }
        canvas.restore()
        // rimGlow 边缘发光（拖动速度越快越亮）
        if (rimGlow > 0.01f) {
            rect.set(dpF(0.75f), dpF(0.75f), width - dpF(0.75f), height - dpF(0.75f))
            rimPaint.alpha = (rimGlow * 170f).toInt()
            canvas.drawRoundRect(rect, dpF(24f), dpF(24f), rimPaint)
        }
    }

    override fun onDetachedFromWindow() {
        sheenAnimator?.cancel()
        sheenAnimator = null
        sheenProgress = -1f
        super.onDetachedFromWindow()
    }
}

/**
 * V5.2 玻璃悬浮球容器（恢复 V4.6 质感）：bg_ball 径向渐变全不透明底，
 * 之上绘制左上高光斑（随拖动移动）、顶部月牙高光、边缘光与扫光；
 * 状态外环/状态点是独立 View，与玻璃层共存互不遮挡。无 ?attr 依赖。
 */
class GlassBallLayout @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null, defStyleAttr: Int = 0
) : FrameLayout(context, attrs, defStyleAttr) {

    private val density = resources.displayMetrics.density
    private fun dpF(v: Float): Float = v * density

    private var shiftX = 0f
    private var shiftY = 0f
    private var sheenProgress = -1f
    private var sheenAnimator: ValueAnimator? = null

    private val clipPath = Path()
    private val sheenPath = Path()
    private val rect = RectF()
    private val spotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL; color = Color.WHITE
    }
    private val sheenPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL; color = Color.WHITE
    }
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = dpF(1.25f); color = Color.WHITE
    }

    /** 拖动时高光斑跟随方向偏移；松手传 (0,0) 回位。 */
    fun setGlassShift(x: Float, y: Float) {
        if (abs(shiftX - x) < 0.5f && abs(shiftY - y) < 0.5f) return
        shiftX = x; shiftY = y
        invalidate()
    }

    /** 按压/展开收起扫光，约 460ms 扫过球面。 */
    fun startSheen() {
        sheenAnimator?.cancel()
        sheenAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 460
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                sheenProgress = it.animatedValue as Float
                invalidate()
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    sheenProgress = -1f
                    invalidate()
                }
            })
            start()
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w == 0 || h == 0) return
        rect.set(0f, 0f, w.toFloat(), h.toFloat())
        clipPath.reset()
        clipPath.addOval(rect, Path.Direction.CW)
    }

    override fun dispatchDraw(canvas: Canvas) {
        super.dispatchDraw(canvas)
        if (width == 0 || height == 0) return
        canvas.save()
        canvas.clipPath(clipPath)
        // 左上高光斑（随拖动偏移）
        val spotR = width * 0.30f
        val cx = width * 0.36f + shiftX
        val cy = height * 0.30f + shiftY
        rect.set(cx - spotR, cy - spotR * 0.72f, cx + spotR, cy + spotR * 0.72f)
        spotPaint.alpha = 74
        canvas.drawOval(rect, spotPaint)
        // 顶部月牙高光
        rect.set(width * 0.16f, height * 0.05f, width * 0.84f, height * 0.34f)
        spotPaint.alpha = 40
        canvas.drawOval(rect, spotPaint)
        // 底部反光（玻璃下缘透光感）
        rect.set(width * 0.22f, height * 0.78f, width * 0.78f, height * 1.02f)
        spotPaint.alpha = 26
        canvas.drawOval(rect, spotPaint)
        // 扫光带
        if (sheenProgress in 0f..1f) {
            val bandW = width * 0.42f
            val bx = -bandW + (width + bandW * 2) * sheenProgress
            val skew = height * 0.35f
            sheenPath.reset()
            sheenPath.moveTo(bx - bandW / 2, height.toFloat())
            sheenPath.lineTo(bx - bandW / 2 + skew, 0f)
            sheenPath.lineTo(bx + bandW / 2 + skew, 0f)
            sheenPath.lineTo(bx + bandW / 2, height.toFloat())
            sheenPath.close()
            val envelope = kotlin.math.sin(sheenProgress * Math.PI).toFloat()
            sheenPaint.alpha = (envelope * 88f).toInt()
            canvas.drawPath(sheenPath, sheenPaint)
        }
        canvas.restore()
        // 旧版双描边：外圈亮边 + 内圈暗边（透镜折射感）
        rect.set(dpF(0.6f), dpF(0.6f), width - dpF(0.6f), height - dpF(0.6f))
        rimPaint.alpha = 150
        canvas.drawOval(rect, rimPaint)
        rect.set(dpF(2.2f), dpF(2.2f), width - dpF(2.2f), height - dpF(2.2f))
        rimPaint.color = 0xFF0A1424.toInt()
        rimPaint.alpha = 70
        canvas.drawOval(rect, rimPaint)
        rimPaint.color = Color.WHITE
        // 底部焦散亮弧
        rect.set(dpF(3f), dpF(3f), width - dpF(3f), height - dpF(3f))
        rimPaint.alpha = 120
        canvas.drawArc(rect, 35f, 110f, false, rimPaint)
    }

    override fun onDetachedFromWindow() {
        sheenAnimator?.cancel()
        sheenAnimator = null
        sheenProgress = -1f
        super.onDetachedFromWindow()
    }
}

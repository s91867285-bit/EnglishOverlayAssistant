package com.example.englishoverlay.overlay

import android.animation.ValueAnimator
import android.app.Service
import android.content.Context
import android.content.Intent
import android.view.ContextThemeWrapper
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Shader
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.os.PowerManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.AttributeSet
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.Choreographer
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
import com.example.englishoverlay.common.LiquidGlassTuning
import com.example.englishoverlay.common.AppSettings
import com.example.englishoverlay.common.AppState
import com.example.englishoverlay.common.Settings as SettingsData
import com.example.englishoverlay.common.ThemeAccent
import com.example.englishoverlay.common.GlassCapsuleBar
import com.example.englishoverlay.common.GlassDrawParams
import com.example.englishoverlay.common.LiquidGlassMath
import com.example.englishoverlay.common.LiquidGlassRefraction
import com.example.englishoverlay.common.springPressTo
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
 * 触发新帧自动更新；另有按设置「识别间隔」的周期兜底触发，内容未变化不重复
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

    // ---- V7.8 空壳悬浮窗 ----
    // 球右侧分支小按钮：点击复制一个外观一模一样的悬浮窗空壳，
    // 不共享屏幕（不启动 MediaProjection、不 OCR、不朗读真实内容）。
    private var branchView: View? = null
    private var branchParams: WindowManager.LayoutParams? = null
    private var shellCounter = 0
    /** V8.1 空壳召唤去抖：800ms 内重复召唤只开一个。 */
    private var lastShellCreateAtMs = 0L
    /** V8.1 onCreate 已建空壳时吞掉紧随的 onStartCommand 召唤，防双开。 */
    private var suppressNextShellSummon = false
    private val shells = mutableListOf<ShellWindow>()

    /** V7.9 完整悬浮窗（球/面板/分支钮）是否已建；空壳独立模式下为 false，
     *  之后正式启动时 ensureFullOverlay() 原地升级，空壳保留。 */
    private var fullOverlayReady = false
    private var stateObserved = false

    private class ShellWindow(
        val index: Int,
        val panel: View,
        val panelParams: WindowManager.LayoutParams,
        var ball: View? = null,
        var ballParams: WindowManager.LayoutParams? = null
    )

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
    // 自定义排版控件：第二行胶囊（两行三列）、原文/译文框（顺序互换）
    private var capsuleBar2: GlassCapsuleBar? = null
    private var capsuleRow: LinearLayout? = null
    private var capsuleRow2: LinearLayout? = null
    private var contentColumn: LinearLayout? = null
    private var englishBox: View? = null
    private var translationBox: View? = null
    private var statusChip: View? = null
    private var tvTitle: TextView? = null
    private var btnRetry: Button? = null
    private var ballLetter: TextView? = null

    /** 当前生效的统一设置快照（AppSettings 流驱动，见 applySettings）。 */
    private var currentSettings: SettingsData = SettingsData.DEFAULT
    /** 已应用到面板的按钮排版/文字顺序（-1 = 面板刚建、尚未应用）。 */
    private var appliedButtonLayout = -1
    private var appliedTextOrder = -1
    /** 自动朗读防重复：最近一次自动/手动朗读的英文。 */
    private var lastAutoReadText = ""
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
    // V7.3 松手惯性滑动：速度 px/s，帧循环内指数衰减，撞边停轴
    private var panelFlingVx = 0f
    private var panelFlingVy = 0f
    private var panelFlingActive = false

    // ---- V7.7 面板弹性尺寸动效 ----
    // 内容长短/模式切换导致宽高变化时，窗口尺寸用弹簧从旧值滑向新值
    // （轻微过冲、速度形变、高光边随速度增亮），不跳变；动画中内容
    // 再变只改目标、保留速度接续。静止零动画，移除动画直接落定。
    private var panelSizeAnimRunning = false
    private var panelSizeAnimLastNanos = 0L
    private var panelAnimW = 0f
    private var panelAnimH = 0f
    private var panelAnimTargetW = 0f
    private var panelAnimTargetH = 0f
    private var panelAnimVelW = 0f
    private var panelAnimVelH = 0f
    /** 展开/收起缩放动画期间抑制尺寸弹簧，避免双动画打架。 */
    private var panelSizeAnimSuppressUntilMs = 0L
    private val panelSizeAnimCallback =
        Choreographer.FrameCallback { t -> onPanelSizeAnimFrame(t) }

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
        // 统一设置先就绪：球/面板按当前设置创建，之后订阅流实时应用。
        runCatching { AppSettings.init(this) }
            .onFailure { Log.e(TAG, "AppSettings init failed", it) }
        currentSettings = AppSettings.current
        // 服务启动前的旧识别文本不自动朗读，只读启动后识别到的新句。
        lastAutoReadText = currentEnglishText()
        if (!Settings.canDrawOverlays(this)) {
            Log.e(TAG, "No overlay permission")
            AppState.lastError.value = "未授予悬浮窗权限"
            pendingShellSummon = false
            stopSelf()
            return
        }
        runCatching { SpeechHub.init(this) } // 幂等，Application 已 init 时无效果
            .onFailure { Log.e(TAG, "SpeechHub init failed", it) }
        windowManager = getSystemService(WindowManager::class.java)
        instance = this
        // 设置订阅只建一次：空壳独立模式也要跟随外观设置，正式启动不重复订阅。
        scope.launch {
            AppSettings.settings.collect { settings ->
                if (settings != currentSettings) {
                    runCatching { applySettings(settings) }
                        .onFailure { Log.e(TAG, "applySettings failed", it) }
                }
            }
        }
        if (pendingShellSummon) {
            // V7.9 主控胶囊空壳召唤：未启动原悬浮窗时只建空壳，
            // 不建球/面板、不共享屏幕、不碰 MediaProjection。
            pendingShellSummon = false
            runCatching { applySettings(currentSettings) }
                .onFailure { Log.e(TAG, "applySettings(shell-only) failed", it) }
            suppressNextShellSummon = true
            createShellWindow()
        } else {
            ensureFullOverlay()
        }
    }

    /**
     * 建完整悬浮窗（球/面板/分支小按钮/状态观察），幂等。
     * 空壳独立模式后正式启动走这里原地升级，已有空壳保留不重建。
     * V7.9 防闪退：每一步独立 runCatching，任一步失败只降级该步，
     * 绝不拖垮进程（旧版 startMemory/展开/磁贴更新未包裹可闪退）。
     */
    private fun ensureFullOverlay() {
        if (fullOverlayReady) return
        fullOverlayReady = true
        // V5.1 闪退修复：悬浮窗创建任一步失败都不许拖垮进程。
        // 球失败走程序化兜底球；面板失败保留球、点球时重试创建。
        runCatching { createBall() }.onFailure { e ->
            Log.e(TAG, "createBall failed, using fallback ball", e)
            AppState.lastError.value = "悬浮球创建失败，已用兜底球"
            runCatching { createFallbackBall() }
                .onFailure { Log.e(TAG, "createFallbackBall failed", it) }
        }
        runCatching { createPanel() }.onFailure { e ->
            Log.e(TAG, "createPanel failed, will retry on ball tap", e)
            AppState.lastError.value = "悬浮面板创建失败，点悬浮球重试"
            panelView = null
            panelParams = null
        }
        runCatching { createBranchButton() }
            .onFailure { Log.e(TAG, "createBranchButton failed", it) }
        if (!stateObserved) {
            stateObserved = true
            runCatching { observeState() }
                .onFailure { Log.e(TAG, "observeState failed", it) }
        }
        // 按当前设置整体应用一次（尺寸/颜色/排版/朗读参数），再订阅变化实时生效；
        // 不重启服务、不丢模式/内容/位置。
        runCatching { applySettings(currentSettings) }
            .onFailure { Log.e(TAG, "applySettings failed", it) }
        AppState.overlayRunning.value = ballView != null
        // 默认记忆模式：仅启动时进入；已在记忆/背诵中不打断现有模式。
        if (currentSettings.defaultMemoryMode && !AppState.captureRevoked.value &&
            !AppState.memoryMode.value && !AppState.recitationMode.value) {
            runCatching { startMemory(silent = true) }
                .onFailure { Log.e(TAG, "startMemory failed", it) }
        }
        if (pendingExpandPanel || currentSettings.autoExpandPanel) {
            // 磁贴/重新授权后要求直接展开，或设置了启动自动展开（服务刚建好时兑现）。
            pendingExpandPanel = false
            mainHandler.post {
                runCatching {
                    if (!AppState.captureRevoked.value) expandPanel()
                }.onFailure { Log.e(TAG, "expandPanel failed", it) }
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            runCatching { OverlayTileService.requestUpdate(this) }
                .onFailure { Log.e(TAG, "tile update failed", it) }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_SUMMON_SHELL -> {
                // V8.1 双开根因：服务未运行时 summonShell 拉起服务，
                // onCreate 已按 pendingShellSummon 建了一个空壳，
                // 紧随的 onStartCommand 又建第二个。此处吞掉那一次。
                if (suppressNextShellSummon) {
                    suppressNextShellSummon = false
                } else {
                    createShellWindow()
                }
            }
            ACTION_START_FULL -> ensureFullOverlay()
            // 无 action（旧调用方）：空壳独立模式下视为正式启动升级；
            // 已完整时 ensureFullOverlay 幂等无操作。
            else -> if (!fullOverlayReady && shells.isEmpty()) ensureFullOverlay()
        }
        return START_NOT_STICKY
    }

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
        syncBranchButton()
        contentScroll?.maxHeightPx = (screenHeight() * 0.40f).toInt()
        saveBallPosition()
        savePanelPosition()
        if (isPanelVisible) publishPanelRect()
    }

    override fun onDestroy() {
        saveBallPosition()
        savePanelPosition()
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
            runCatching { OverlayTileService.requestUpdate(this) }
        }
        runCatching { stopRealtimeRecognize() }
        AppState.panelRectNorm = null
        skeletonAnimator?.cancel()
        equalizerAnimator?.cancel()
        ringAnimator?.cancel()
        runCatching { SpeechHub.managerOrNull?.stop() }
        // 原窗关闭（服务销毁）时空壳一并移除，不留无主窗口。
        if (::windowManager.isInitialized) removeAllShells() else shells.clear()
        branchView?.let {
            if (::windowManager.isInitialized) {
                runCatching { windowManager.removeView(it) }
            }
        }
        branchView = null
        branchParams = null
        ballView?.let {
            HighRefresh.clearSurfaceFrameRate(it)
            if (::windowManager.isInitialized) {
                runCatching { windowManager.removeView(it) }
            }
        }
        panelView?.let {
            HighRefresh.clearSurfaceFrameRate(it)
            if (::windowManager.isInitialized) {
                runCatching { windowManager.removeView(it) }
            }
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

    // ---- 球/面板位置持久化（重启恢复上次拖到的位置，恢复时钳回屏幕内） ----
    private fun positionPrefs() =
        getSharedPreferences(PREFS_OVERLAY_POSITION, Context.MODE_PRIVATE)

    private fun saveBallPosition() {
        val p = ballParams ?: return
        positionPrefs().edit().putInt(KEY_BALL_X, p.x).putInt(KEY_BALL_Y, p.y).apply()
    }

    private fun savePanelPosition() {
        val p = panelParams ?: return
        positionPrefs().edit().putInt(KEY_PANEL_X, p.x).putInt(KEY_PANEL_Y, p.y).apply()
    }

    /** 恢复球位置；无记录用默认右上，记录越界（换屏/旋转）钳回屏内。 */
    private fun restoreBallPosition(params: WindowManager.LayoutParams) {
        val prefs = positionPrefs()
        val rootDp = currentSettings.ballSizeDp + 12
        params.x = if (prefs.contains(KEY_BALL_X)) {
            prefs.getInt(KEY_BALL_X, 0).coerceIn(0, (screenWidth() - dp(rootDp)).coerceAtLeast(0))
        } else {
            screenWidth() - dp(rootDp + 12)
        }
        params.y = if (prefs.contains(KEY_BALL_Y)) {
            prefs.getInt(KEY_BALL_Y, 0).coerceIn(0, (screenHeight() - dp(rootDp)).coerceAtLeast(0))
        } else {
            dp(180)
        }
    }

    /** 恢复面板位置；无记录用默认下部，y 钳制保证标题栏可达。 */
    private fun restorePanelPosition(params: WindowManager.LayoutParams) {
        val prefs = positionPrefs()
        params.x = if (prefs.contains(KEY_PANEL_X)) {
            prefs.getInt(KEY_PANEL_X, 0)
                .coerceIn(0, (screenWidth() - params.width).coerceAtLeast(0))
        } else {
            dp(4)
        }
        params.y = if (prefs.contains(KEY_PANEL_Y)) {
            prefs.getInt(KEY_PANEL_Y, 0)
                .coerceIn(0, (screenHeight() - dp(160)).coerceAtLeast(0))
        } else {
            (screenHeight() * 0.70f).toInt()
                .coerceAtMost((screenHeight() - dp(240)).coerceAtLeast(0))
        }
    }

    private fun baseParams(
        width: Int, height: Int, highRefresh: Boolean = true
    ): WindowManager.LayoutParams =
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
            // V8.4 空壳不投高刷票：少一条窗口级原生路径。
            if (highRefresh) {
                HighRefresh.applyPreferredRefreshRate(this, this@OverlayService)
            }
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
        val size = dp(currentSettings.ballSizeDp)
        val view = TextView(this).apply {
            text = "A"
            textSize = 20f * currentSettings.ballSizeDp / 52f
            gravity = Gravity.CENTER
            setTextColor(token(R.color.text_1))
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(0xCC3A4A6E.toInt(), 0xB31A2238.toInt(), 0xE60B1020.toInt())
            ).apply {
                shape = GradientDrawable.OVAL
                setStroke(
                    dp(1).coerceAtLeast(1),
                    ThemeAccent.withAlpha(currentSettings.effectiveOverlayAccent, 0x8C)
                )
            }
            elevation = dp(10).toFloat()
        }
        val params = baseParams(size, size)
        restoreBallPosition(params)
        view.contentDescription = "英语悬浮助手，点按展开面板"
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
        ballLetter = view.findViewById(R.id.tvBallLetter)
        // 球体玻璃质感由 bg_ball 径向渐变 + GlassBallLayout 高光/扫光提供，与状态环共存。
        val params = baseParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT
        )
        restoreBallPosition(params)
        view.contentDescription = "英语悬浮助手，点按展开面板"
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
        capsuleBar2 = view.findViewById(R.id.capsuleBar2)
        capsuleRow = view.findViewById(R.id.capsuleRow)
        capsuleRow2 = view.findViewById(R.id.capsuleRow2)
        contentColumn = view.findViewById(R.id.contentColumn)
        englishBox = view.findViewById(R.id.englishBox)
        translationBox = view.findViewById(R.id.translationBox)
        statusChip = view.findViewById(R.id.statusChip)
        tvTitle = view.findViewById(R.id.tvTitle)
        btnRetry = view.findViewById(R.id.btnRetry)
        // 新面板是布局默认形态（单行/英上中下），排版标记复位待 applySettings 重排。
        appliedButtonLayout = -1
        appliedTextOrder = -1
        contentScroll?.maxHeightPx = (screenHeight() * 0.40f).toInt()
        view.elevation = dp(12).toFloat() // 玻璃面板柔和黑阴影（文字区 bg_glass_box ≥92% 不透明）

        btnPlay?.setOnClickListener { onPlayClicked() }
        btnReRecognize?.setOnClickListener { forceReRecognize() }
        btnMemory?.setOnClickListener { onMemoryClicked() }
        btnRecitation?.setOnClickListener { onRecitationClicked() }
        btnCollapse?.setOnClickListener { collapsePanel() }
        btnClose?.setOnClickListener { closeOverlay() }
        btnRetry?.setOnClickListener {
            dismissedError = AppState.lastError.value
            errorBar?.visibility = View.GONE
            forceReRecognize()
        }
        tvExpand?.setOnClickListener {
            englishExpanded = !englishExpanded
            tvEnglish?.maxLines = if (englishExpanded) Int.MAX_VALUE else 3
            tvExpand?.text = if (englishExpanded) "收起" else "展开"
            tvExpand?.contentDescription =
                if (englishExpanded) "收起英文原文" else "展开英文原文"
        }
        tvRawToggle?.setOnClickListener {
            showRawEnglish = !showRawEnglish
            refreshTexts()
        }
        btnReRecognize?.contentDescription = "重新识别当前屏幕"
        tvExpand?.contentDescription = "展开英文原文"
        tvRawToggle?.contentDescription = "查看 OCR 原文"
        // 关键状态变化供读屏播报（状态胶囊 + 错误条）。
        tvAiStatus?.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        tvError?.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        // 操作栏三段：按钮透明，纯色段底/滑块由 GlassCapsuleBar 绘制；
        // 触摸由其统一处理（真跟手滑动、松手即时触发），点击走 OnClickListener。
        // 记忆/背诵互斥置灰段的点按/长按/滑入松手只提示，不触发。
        // V7.2 完整玻璃下放：六按钮胶囊（三排版共用）双层裁切选中
        // 跟随滑块；触发语义不变——滑到哪松手立即触发该按钮，
        // 不等弹簧落定、不需停留，弹簧与触发并行，容差宽松。
        capsuleBar?.lensDualLayerFollow = true
        capsuleBar2?.lensDualLayerFollow = true
        capsuleBar?.onDisabledSegment = { index ->
            toast(
                if (index == 1) "先结束背诵辅助，再开始记忆"
                else "先结束记忆模式，再开启背诵辅助"
            )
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
            dimAmount = 0f
        }
        restorePanelPosition(params)
        // 整面板非按钮区可拖动（内容区长内容时纵向内滚、横向/不可滚时拖面板）。
        attachPanelDrag(view, params)
        // 面板高度随内容变化时同步 OCR 排除矩形（用实际尺寸）。
        view.addOnLayoutChangeListener { _: View, left: Int, top: Int, right: Int, bottom: Int, oldLeft: Int, oldTop: Int, oldRight: Int, oldBottom: Int ->
            val newH = bottom - top
            val oldH = oldBottom - oldTop
            val newW = right - left
            val oldW = oldRight - oldLeft
            if (isPanelVisible && (newH != oldH || newW != oldW)) {
                onPanelSizeChanged(oldW, oldH, newW, newH)
                publishPanelRect()
            }
        }
        view.visibility = View.GONE
        panelView = view
        panelParams = params
        windowManager.addView(view, params)
        // 新建面板立即按当前设置成形（点球重试创建时同样生效，不等下次改设置）。
        runCatching { applySettings(currentSettings) }
            .onFailure { Log.e(TAG, "applySettings on new panel failed", it) }
    }


    // ---------------- V7.8 空壳悬浮窗 ----------------
    //
    // 球右侧分支小按钮（+）→ 复制一个外观一模一样的悬浮窗空壳：
    // 同一面板布局/玻璃参数/六按钮胶囊/大小排版/主题色，可拖动、
    // 可收起成同款悬浮球、可关闭，可多次创建各自独立。
    // 不共享屏幕：不启动 MediaProjection、不 OCR、不识别、不朗读，
    // 原文/译文为占位文案，业务按钮只做外观反馈/提示。
    // 原窗关闭（服务销毁）时空壳一并移除，不留无主窗口。

    private fun createBranchButton() {
        if (branchView != null || ballView == null) return
        val size = dp(28)
        val view = TextView(this).apply {
            text = "+"
            textSize = 17f
            gravity = Gravity.CENTER
            includeFontPadding = false
            setTextColor(0xFFFFFFFF.toInt())
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(0xE63A4A6E.toInt(), 0xD91A2238.toInt(), 0xF20B1020.toInt())
            ).apply {
                shape = GradientDrawable.OVAL
                setStroke(
                    dp(1).coerceAtLeast(1),
                    ThemeAccent.withAlpha(accent(), 0xB3)
                )
            }
            elevation = dp(10).toFloat()
            contentDescription = "复制一个空壳悬浮窗（不共享屏幕）"
            setOnClickListener {
                runCatching {
                    if (currentSettings.hapticsEnabled) {
                        performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    }
                    createShellWindow()
                }.onFailure { Log.e(TAG, "branch shell summon failed", it) }
            }
        }
        val params = baseParams(size, size)
        branchView = view
        branchParams = params
        windowManager.addView(view, params)
        syncBranchButton()
    }

    /** 分支小按钮跟随球：贴球右侧中部（靠右边缘时翻到左侧防出屏），面板展开时隐藏。 */
    private fun syncBranchButton() {
        val view = branchView ?: return
        val params = branchParams ?: return
        val bp = ballParams ?: return
        val rootPx = dp(currentSettings.ballSizeDp + 12)
        val size = dp(28)
        var x = bp.x + rootPx - dp(12)
        if (x + size > screenWidth()) x = bp.x - size + dp(12)
        params.x = x.coerceIn(0, (screenWidth() - size).coerceAtLeast(0))
        params.y = (bp.y + rootPx / 2 - size / 2)
            .coerceIn(0, (screenHeight() - size).coerceAtLeast(0))
        (view.background as? GradientDrawable)?.setStroke(
            dp(1).coerceAtLeast(1), ThemeAccent.withAlpha(accent(), 0xB3)
        )
        view.visibility =
            if (isPanelVisible || ballView?.visibility != View.VISIBLE) View.GONE
            else View.VISIBLE
        safeUpdateLayout(view, params)
    }

    private fun createShellWindow() {
        // V8.1 去抖兜底：连体胶囊松手+点按双通道、召唤键与分支
        // 小按钮重复触发、onStartCommand 重复处理，800ms 内只开一个；
        // 间隔点击仍可多开（上限 8 个不变）。
        val nowMs = SystemClock.elapsedRealtime()
        if (nowMs - lastShellCreateAtMs < 800L) return
        lastShellCreateAtMs = nowMs
        if (shells.size >= 8) {
            toast("空壳悬浮窗最多 8 个，先关闭几个")
            return
        }
        runCatching {
            val index = ++shellCounter
            val view = overlayInflater().inflate(R.layout.layout_overlay_panel, null)
            // V8.4 空壳保守渲染：软件层绘制绕开 HWUI/RuntimeShader/
            // 阴影/clipToOutline 原生路径（触摸闪退 runCatching 拦不住，
            // 疑原生层）；无 elevation 阴影、不裁 outline。不崩优先。
            view.setLayerType(View.LAYER_TYPE_SOFTWARE, null)
            view.elevation = 0f
            view.clipToOutline = false
            // 占位文案与状态：明确不共享屏幕，不接任何真实业务。
            view.findViewById<TextView>(R.id.tvTitle)?.text = "英语助手"
            view.findViewById<TextView>(R.id.tvAiStatus)?.text = "空壳 · 未共享屏幕"
            view.findViewById<TextView>(R.id.tvEnglish)?.text =
                "空壳悬浮窗 · 未共享屏幕"
            view.findViewById<TextView>(R.id.tvTranslation)?.text =
                "不识别、不朗读，仅外观演示（空壳 $index）"
            listOf<Int>(
                R.id.vTopBar, R.id.errorBar, R.id.skeletonBox, R.id.tvExpand,
                R.id.tvRawToggle, R.id.tvRecitationMeta, R.id.vPlayProgress
            ).forEach { view.findViewById<View>(it)?.visibility = View.GONE }
            // V8.4 固定窗口高：先测量再 addView，避免 WRAP_CONTENT
            // 触摸/重绘时窗口 relayout→onSizeChanged→位图重建链。
            view.measure(
                View.MeasureSpec.makeMeasureSpec(panelWidth(), View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
            )
            val shellH = view.measuredHeight.takeIf { it > 0 } ?: dp(240)
            val params = baseParams(panelWidth(), shellH, highRefresh = false)
                .apply { dimAmount = 0f }
            // 级联错位，避免多个空壳完全重叠；基准取原面板/球位置。
            val offset = dp(24) * (shells.size % 5)
            val baseX = panelParams?.x ?: ballParams?.x ?: dp(4)
            val baseY = panelParams?.y ?: ballParams?.y ?: dp(180)
            params.x = (baseX + offset)
                .coerceIn(0, (screenWidth() - params.width).coerceAtLeast(0))
            params.y = (baseY + offset)
                .coerceIn(0, (screenHeight() - dp(240)).coerceAtLeast(0))
            val shell = ShellWindow(index, view, params)
            shells.add(shell)
            setupShellPanel(shell)
            windowManager.addView(view, params)
            applyShellAppearance(shell)
            toast("已创建空壳悬浮窗 $index（未共享屏幕）")
        }.onFailure { e ->
            // addView 等中途失败时清掉已登记的空壳，避免计数泄漏占满上限。
            shells.removeAll { it.panel.parent == null && it.ball == null }
            lastShellCreateAtMs = 0L
            Log.e(TAG, "createShellWindow failed", e)
            toast("空壳悬浮窗创建失败")
        }
    }

    private fun setupShellPanel(shell: ShellWindow) {
        val view = shell.panel
        (view as? GlassPanelLayout)?.onDrawError = {
            mainHandler.post { closeShell(shell) }
        }
        val compact = compactButtons
        val buttons = listOf<Pair<Int, String>>(
            R.id.btnPlay to (if (compact) "▶" else "▶ 朗读"),
            R.id.btnMemory to (if (compact) "记忆" else "开始记忆"),
            R.id.btnRecitation to (if (compact) "背诵" else "背诵辅助"),
            R.id.btnReRecognize to "↻",
            R.id.btnCollapse to (if (compact) "▾" else "收起"),
            R.id.btnClose to (if (compact) "✕" else "关闭")
        )
        val colors = listOf(
            0xFF4FD1A1.toInt(), 0xFF6FE3E0.toInt(), 0xFFFFD34D.toInt(),
            0xFFFFFFFF.toInt(), 0xFFFFFFFF.toInt(), 0xFFFF9EBB.toInt()
        )
        buttons.forEachIndexed { i, (id, label) ->
            view.findViewById<Button>(id)?.apply {
                text = label
                setTextColor(colors[i])
                background = null
                stateListAnimator = null
                elevation = 0f
                setCompoundDrawables(null, null, null, null)
                setOnClickListener {
                    // V8.1 空壳按钮全包裹：收起/关闭任一步异常只降级不闪退。
                    runCatching {
                        when (id) {
                            R.id.btnCollapse -> collapseShell(shell)
                            R.id.btnClose -> closeShell(shell)
                            else -> toast("空壳悬浮窗 · 未共享屏幕")
                        }
                    }.onFailure { Log.e(TAG, "shell button failed", it) }
                }
            }
        }
        // 排版与原窗一致：两行三列时后三钮移第二行；文字顺序互换。
        if (currentSettings.buttonLayout == 1) {
            val row2 = view.findViewById<LinearLayout>(R.id.capsuleRow2)
            listOf<Int>(R.id.btnReRecognize, R.id.btnCollapse, R.id.btnClose)
                .forEach { id ->
                    val btn = view.findViewById<Button>(id) ?: return@forEach
                    (btn.parent as? ViewGroup)?.removeView(btn)
                    btn.layoutParams = LinearLayout.LayoutParams(
                        0, LinearLayout.LayoutParams.MATCH_PARENT, 1f
                    )
                    row2?.addView(btn)
                }
            view.findViewById<View>(R.id.capsuleBar2)?.visibility = View.VISIBLE
        }
        if (currentSettings.textOrder == 1) {
            val column = view.findViewById<LinearLayout>(R.id.contentColumn)
            val english = view.findViewById<View>(R.id.englishBox)
            val translation = view.findViewById<View>(R.id.translationBox)
            if (column != null && english != null && translation != null) {
                column.removeView(english)
                column.removeView(translation)
                (translation.layoutParams as? LinearLayout.LayoutParams)?.topMargin = 0
                (english.layoutParams as? LinearLayout.LayoutParams)?.topMargin = dp(8)
                column.addView(translation, 1.coerceAtMost(column.childCount))
                column.addView(english, 2.coerceAtMost(column.childCount))
            }
        }
        listOf<Int>(R.id.capsuleBar, R.id.capsuleBar2).forEach { id ->
            view.findViewById<GlassCapsuleBar>(id)?.apply {
                // V8.4 空壳胶囊保守渲染：关双层裁切 saveLayer、
                // 强制 Canvas 兜底档（无 shader/背景位图采样）；
                // 异常自动移除空壳保主进程（post 避开分发/绘制中途）。
                lensDualLayerFollow = false
                forceFallbackTier = true
                onError = { mainHandler.post { closeShell(shell) } }
                hapticsEnabled = currentSettings.hapticsEnabled
                accentColor = accent()
                layoutParams = layoutParams.apply {
                    height = dp(currentSettings.capsuleHeightDp)
                }
            }
        }
        attachShellDrag(view, shell.panelParams, panel = true)
    }

    /** 空壳外观同步：玻璃档位/圆角/不透明度/主题色/字号与原窗一致。 */
    private fun applyShellAppearance(shell: ShellWindow) {
        val settings = currentSettings
        val panel = shell.panel
        // V8.4 空壳面板/球强制简化档（Canvas 深底+高光边），
        // 不走 RuntimeShader；用户关玻璃（3）仍尊重。
        val glassMode = effectiveGlassMode(settings).let { if (it == 1) 2 else it }
        (panel as? GlassPanelLayout)?.let { glass ->
            glass.cornerRadiusDp = settings.panelCornerDp.toFloat()
            glass.rimColor = accent()
            glass.glassModeEffective = glassMode
            glass.glassTintOpacity = settings.glassTintOpacity
            glass.glassRimStrength = settings.glassRimStrength
            glass.glassAlphaScale = if (glassMode == 3) 0f else settings.panelOpacity
        }
        (panel.background?.mutate() as? LayerDrawable)?.let { shellBg ->
            val shellAlpha = (settings.panelOpacity * 255f).toInt().coerceIn(0, 255)
            for (i in 0 until shellBg.numberOfLayers) {
                val layer = shellBg.getDrawable(i) as? GradientDrawable ?: continue
                val insetDp = if (i == 0) 0f else 1.2f
                layer.cornerRadius = (settings.panelCornerDp - insetDp)
                    .coerceAtLeast(0f) * resources.displayMetrics.density
                when (i) {
                    0 -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        layer.colors = intArrayOf(
                            0xD9FFFFFF.toInt(),
                            ThemeAccent.withAlpha(accent(), 0x8C),
                            0x4DFFFFFF
                        )
                    }
                    1 -> {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                            layer.colors = intArrayOf(
                                0xF20D1628.toInt(), 0xF2081020.toInt(), 0xFA040814.toInt()
                            )
                        }
                        layer.alpha = shellAlpha
                    }
                    else -> layer.alpha = if (glassMode == 3) 0 else shellAlpha
                }
            }
        }
        val scale = settings.panelFontScale
        panel.findViewById<TextView>(R.id.tvEnglish)
            ?.setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f * scale)
        panel.findViewById<TextView>(R.id.tvTranslation)
            ?.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f * scale)
        panel.findViewById<TextView>(R.id.tvTitle)
            ?.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f * scale)
        listOf<Int>(R.id.capsuleBar, R.id.capsuleBar2).forEach { id ->
            panel.findViewById<GlassCapsuleBar>(id)?.apply {
                accentColor = accent()
                hapticsEnabled = settings.hapticsEnabled
                // V8.7 空壳跟随胶囊高（旧版只在创建时设一次）。
                layoutParams = layoutParams.apply {
                    height = dp(settings.capsuleHeightDp)
                }
            }
        }
        // V8.7 空壳跟随字号/胶囊高/面板宽：重测面板并更新固定
        // 窗口宽高（旧版窗口尺寸创建后不变，改大字号/胶囊高/
        // 面板宽时内容被固定窗口裁切）。位置钳回屏内，拖动
        // 钳制读 params 宽高自动跟随新尺寸。
        runCatching {
            panel.measure(
                View.MeasureSpec.makeMeasureSpec(
                    panelWidth(), View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
            )
            val newH = panel.measuredHeight.takeIf { it > 0 }
            if (newH != null) {
                shell.panelParams.width = panelWidth()
                shell.panelParams.height = newH
                shell.panelParams.x = shell.panelParams.x
                    .coerceIn(0, (screenWidth() - shell.panelParams.width)
                        .coerceAtLeast(0))
                shell.panelParams.y = shell.panelParams.y
                    .coerceIn(0, (screenHeight() - newH).coerceAtLeast(0))
                if (panel.parent != null) {
                    safeUpdateLayout(panel, shell.panelParams)
                }
            }
        }.onFailure { Log.e(TAG, "shell remeasure failed", it) }
        shell.ball?.let { ball ->
            (ball.findViewById<View>(R.id.vBallCore) as? GlassBallLayout)?.let { core ->
                core.glassModeEffective = glassMode
                core.glassTintOpacity = settings.glassTintOpacity
                core.glassRimStrength = settings.glassRimStrength
                core.rimColor = accent()
                core.invalidate()
            }
        }
        panel.invalidate()
    }

    /** 空壳收起：面板隐藏，换同款玻璃悬浮球（点球重新展开空壳面板）。 */
    private fun collapseShell(shell: ShellWindow) {
        runCatching { collapseShellInternal(shell) }
            .onFailure { Log.e(TAG, "collapseShell failed", it) }
    }

    private fun collapseShellInternal(shell: ShellWindow) {
        shell.panel.visibility = View.GONE
        if (shell.ball == null) {
            val ball = overlayInflater().inflate(R.layout.layout_overlay_ball, null)
            ball.setLayerType(View.LAYER_TYPE_SOFTWARE, null)
            ball.elevation = 0f
            ball.clipToOutline = false
            val rootPx = dp(currentSettings.ballSizeDp + 12)
            ball.layoutParams = FrameLayout.LayoutParams(rootPx, rootPx)
            ball.findViewById<View>(R.id.vBallCore)?.layoutParams =
                FrameLayout.LayoutParams(
                    dp(currentSettings.ballSizeDp), dp(currentSettings.ballSizeDp),
                    Gravity.CENTER
                )
            ball.contentDescription = "空壳悬浮窗，点按展开"
            val params = baseParams(rootPx, rootPx, highRefresh = false)
            params.x = shell.panelParams.x
                .coerceIn(0, (screenWidth() - rootPx).coerceAtLeast(0))
            params.y = shell.panelParams.y
                .coerceIn(0, (screenHeight() - rootPx).coerceAtLeast(0))
            (ball.findViewById<View>(R.id.vBallCore) as? GlassBallLayout)
                ?.onDrawError = { mainHandler.post { closeShell(shell) } }
            shell.ball = ball
            shell.ballParams = params
            attachShellDrag(ball, params, panel = false) { expandShell(shell) }
            runCatching { windowManager.addView(ball, params) }
                .onFailure { Log.e(TAG, "add shell ball failed", it) }
            applyShellAppearance(shell)
        } else {
            shell.ballParams?.let { bp ->
                bp.x = shell.panelParams.x
                    .coerceIn(0, (screenWidth() - dp(currentSettings.ballSizeDp + 12)).coerceAtLeast(0))
                bp.y = shell.panelParams.y
                    .coerceIn(0, (screenHeight() - dp(currentSettings.ballSizeDp + 12)).coerceAtLeast(0))
                shell.ball?.let { safeUpdateLayout(it, bp) }
            }
            shell.ball?.visibility = View.VISIBLE
        }
    }

    private fun expandShell(shell: ShellWindow) {
        runCatching { expandShellInternal(shell) }
            .onFailure { Log.e(TAG, "expandShell failed", it) }
    }

    private fun expandShellInternal(shell: ShellWindow) {
        shell.ball?.visibility = View.GONE
        shell.ballParams?.let { bp ->
            shell.panelParams.x = bp.x
                .coerceIn(0, (screenWidth() - shell.panelParams.width).coerceAtLeast(0))
            shell.panelParams.y = bp.y
                .coerceIn(0, (screenHeight() - dp(240)).coerceAtLeast(0))
            safeUpdateLayout(shell.panel, shell.panelParams)
        }
        shell.panel.visibility = View.VISIBLE
        shell.panel.alpha = 0f
        shell.panel.scaleX = 0.82f
        shell.panel.scaleY = 0.82f
        shell.panel.animate().alpha(1f).scaleX(1f).scaleY(1f)
            .setDuration(if (reducedMotion()) 0 else 260)
            .setInterpolator(OvershootInterpolator(1.4f))
            .start()
    }

    private fun closeShell(shell: ShellWindow) {
        runCatching { closeShellInternal(shell) }
            .onFailure { Log.e(TAG, "closeShell failed", it) }
    }

    private fun closeShellInternal(shell: ShellWindow) {
        shells.remove(shell)
        runCatching { windowManager.removeView(shell.panel) }
        shell.ball?.let { runCatching { windowManager.removeView(it) } }
        toast("空壳悬浮窗 ${shell.index} 已关闭")
    }

    private fun removeAllShells() {
        shells.toList().forEach { shell ->
            runCatching { windowManager.removeView(shell.panel) }
            shell.ball?.let { runCatching { windowManager.removeView(it) } }
        }
        shells.clear()
    }

    /** 空壳拖动：整面板/球 1:1 跟手、边界钳制；球点按展开。 */
    private fun attachShellDrag(
        root: View,
        params: WindowManager.LayoutParams,
        panel: Boolean,
        onClick: (() -> Unit)? = null
    ) {
        var downRawX = 0f
        var downRawY = 0f
        var startX = 0
        var startY = 0
        var dragging = false
        val listener = View.OnTouchListener { view, event ->
            // V8.1 空壳触摸全包裹：手刚放上就闪退的兜底，任一步
            // 异常只吞掉本次触摸降级，绝不拖垮进程。
            runCatching {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX; downRawY = event.rawY
                    startX = params.x; startY = params.y
                    dragging = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    if (!dragging && abs(dx) + abs(dy) > dp(5)) dragging = true
                    if (dragging) {
                        // V8.4 拖动闪退根因：旧版监听逐子 View 挂载，
                        // MOVE 里 safeUpdateLayout(view=子View, params)
                        // 拿非窗口根 View 调 WindowManager.updateViewLayout
                        // （子 View 不在 WindowManager 注册表），且钳制高
                        // 用子 View 高度。单点/胶囊滑动不走此路故不崩，
                        // 一拖面板必走。现统一更新窗口根 root、钳制用
                        // root 尺寸（params 已固定宽高）。
                        val clampW = if (params.width > 0) params.width else root.width
                        val clampH = if (params.height > 0) params.height
                            else root.height.takeIf { it > 0 } ?: dp(240)
                        params.x = (startX + dx).toInt()
                            .coerceIn(0, (screenWidth() - clampW).coerceAtLeast(0))
                        params.y = (startY + dy).toInt()
                            .coerceIn(0, (screenHeight() - clampH).coerceAtLeast(0))
                        safeUpdateLayout(root, params)
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (!dragging && event.actionMasked == MotionEvent.ACTION_UP) {
                        onClick?.invoke()
                    }
                    true
                }
                else -> false
            }
            }.getOrElse { e ->
                Log.e(TAG, "shell touch failed", e)
                dragging = false
                // V8.4 崩溃自保：触摸异常自动移除该空壳保主进程。
                mainHandler.post {
                    shells.firstOrNull { it.panel === root || it.ball === root }
                        ?.let { closeShell(it) }
                }
                true
            }
        }
        // V8.4 只挂根 + 内容滚动区：旧版逐子 View 挂同一监听，
        // 与 ScrollView/可点子 View 分发交错；根监听靠事件冒泡
        // 覆盖空白区拖动，按钮/胶囊照常自己收触摸。
        root.setOnTouchListener(listener)
        if (panel) {
            root.findViewById<View>(R.id.contentScroll)
                ?.setOnTouchListener(listener)
        }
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
                    maybeAutoRead()
                }
            }
        }
        scope.launch {
            AppState.correctedText.collect { refreshTexts(); maybeAutoRead() }
        }
        scope.launch { AppState.translationText.collect { refreshTexts() } }
        scope.launch { AppState.pageChineseText.collect { refreshTexts() } }
        scope.launch {
            AppState.aiStatus.collect {
                refreshStatusChip(); refreshTexts(); refreshBallState(); refreshErrorBar()
                // AI 失败时自动朗读回退到 OCR 原文（见 maybeAutoRead）。
                maybeAutoRead()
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

    // ---------------- 自定义设置实时生效 ----------------
    //
    // 玻璃效果红线：动效/质感/跟手/透镜/扫光/弹簧/倾斜拉伸/144Hz 全部不动，
    // 这里只改颜色、尺寸、排版参数。设置变化不重启服务、不重建窗口，
    // 模式/内容/位置原地保留。
    //
    // 主题色映射（effectiveOverlayAccent 为主强调）：
    // - 面板描边、玻璃 rim 光晕、状态徽章描边、记忆顶边条、记忆按钮
    //   （文字/段底/段描边，激活用提亮 pressed）、朗读按钮文字、朗读进度线、
    //   原文「展开」、胶囊透镜描边/光晕/按压点按扩散、球记忆环/识别环/
    //   记忆点、状态点（记忆/待确认/未匹配）→ 主题色；
    // - 语义色保留可辨识：背诵黄按钮+ice 环/顶边条/匹配点、关闭粉、
    //   AI 启用 mint 点、失败 danger 点、错误条黄、译文 ice、刷新/收起白。

    private fun accent(): Int = currentSettings.effectiveOverlayAccent

    private fun accentPressed(): Int = ThemeAccent.paletteFor(accent()).pressed

    private fun dotDrawable(color: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(color)
        }

    private val compactButtons: Boolean
        get() = currentSettings.buttonLayout == 2

    /** 系统省电模式（自动玻璃档位降级判定用）。 */
    private fun powerSaveMode(): Boolean = runCatching {
        (getSystemService(Context.POWER_SERVICE) as? PowerManager)
            ?.isPowerSaveMode == true
    }.getOrDefault(false)

    /**
     * V7.2 玻璃档位折算（与应用内 LiquidGlassMath.glassTier 同口径）：
     * 关闭/省电→3 兜底纯色；简化→API31+ 为 2 否则 3；
     * 自动/完整→API33+ 为 1、31–32 为 2、<31 为 3。
     * shader 异常时各绘制层自行降简化/兜底，不崩。
     */
    private fun effectiveGlassMode(settings: SettingsData): Int =
        when {
            settings.glassMode == 3 || powerSaveMode() -> 3
            settings.glassMode == 2 ->
                if (Build.VERSION.SDK_INT >= 31) 2 else 3
            Build.VERSION.SDK_INT >= 33 -> 1
            Build.VERSION.SDK_INT >= 31 -> 2
            else -> 3
        }

    /**
     * 把一份设置应用到悬浮球/面板（启动时与每次设置变化时调用）。
     * 全部原地改参数：窗口不重建，拖动位置/展开状态/模式/内容保持。
     */
    private fun applySettings(settings: SettingsData) {
        val previous = currentSettings
        currentSettings = settings
        // 朗读语速/音调（后续句子生效，不打断当前句）。
        runCatching {
            SpeechHub.manager.setRate(settings.speechRate)
            SpeechHub.manager.setPitch(settings.speechPitch)
        }
        applyBallSize(settings)
        applyPanelWindow(settings)
        applyPanelAppearance(settings)
        capsuleBar?.hapticsEnabled = settings.hapticsEnabled
        capsuleBar2?.hapticsEnabled = settings.hapticsEnabled
        capsuleBar?.lensDualLayerFollow = true
        capsuleBar2?.lensDualLayerFollow = true
        applyBallGlass(settings)
        syncBranchButton()
        shells.forEach { applyShellAppearance(it) }
        // 识别周期变化且面板展开中：重启周期定时器，新周期立即生效。
        if (settings.ocrIntervalMs != previous.ocrIntervalMs && isPanelVisible) {
            startRealtimeRecognize()
        }
        // 自动朗读刚打开且面板展开：读当前句；关闭则清防重复标记，
        // 下次打开可再读当前句。
        if (settings.autoRead && !previous.autoRead) {
            lastAutoReadText = ""
            maybeAutoRead()
        } else if (!settings.autoRead) {
            lastAutoReadText = ""
        }
    }

    /** 球大小：根触摸区 = 球径+12dp，核心/状态环/A 字同步，位置钳回屏内。 */
    private fun applyBallSize(settings: SettingsData) {
        val ball = ballView ?: return
        val params = ballParams ?: return
        val ballDp = settings.ballSizeDp
        if (ballCore == null) {
            // 程序化兜底球：窗口尺寸即球径，描边跟随主题色。
            params.width = dp(ballDp)
            params.height = dp(ballDp)
            (ball as? TextView)?.let { tv ->
                tv.textSize = 20f * ballDp / 52f
                (tv.background as? GradientDrawable)?.mutate()?.let { bg ->
                    (bg as GradientDrawable).setStroke(
                        dp(1).coerceAtLeast(1),
                        ThemeAccent.withAlpha(accent(), 0x8C)
                    )
                }
            }
        } else {
            ball.layoutParams = ball.layoutParams.apply {
                width = dp(ballDp + 12)
                height = dp(ballDp + 12)
            }
            ballCore?.layoutParams = ballCore?.layoutParams?.apply {
                width = dp(ballDp)
                height = dp(ballDp)
            }
            ringOuter?.layoutParams = ringOuter?.layoutParams?.apply {
                width = dp(ballDp + 6)
                height = dp(ballDp + 6)
            }
            ballLetter?.setTextSize(
                TypedValue.COMPLEX_UNIT_SP, 23f * ballDp / 52f
            )
            ringInner?.background = dotDrawable(accent())
        }
        val rootPx = dp(ballDp + 12)
        params.x = params.x.coerceIn(0, (screenWidth() - rootPx).coerceAtLeast(0))
        params.y = params.y.coerceIn(0, (screenHeight() - rootPx).coerceAtLeast(0))
        applyBlurBehind(params, settings)
        safeUpdateLayout(ball, params)
        if (!isPanelVisible) publishBallNorm()
        refreshBallState()
    }

    /**
     * V7.2 悬浮球完整玻璃参数同步：档位/色调/高光边/主题色实时
     * 反映到 GlassBallLayout；关闭档球体换纯色底（无玻璃层），
     * 恢复时换回 bg_ball。折射/色散/带宽/模糊/放大/弹簧等其余
     * 10 条滑杆由球/面板绘制时直读 AppSettings.current。
     */
    private fun applyBallGlass(settings: SettingsData) {
        val core = ballCore as? GlassBallLayout ?: return
        val mode = effectiveGlassMode(settings)
        core.glassModeEffective = mode
        core.glassTintOpacity = settings.glassTintOpacity
        core.glassRimStrength = settings.glassRimStrength
        core.rimColor = accent()
        if (mode == 3) {
            if (core.background !is GradientDrawable) {
                core.background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(ContextCompat.getColor(
                        this@OverlayService, R.color.panel_solid))
                    setStroke(
                        dp(1).coerceAtLeast(1),
                        ContextCompat.getColor(
                            this@OverlayService, R.color.outline))
                }
            }
        } else if (core.background is GradientDrawable) {
            core.setBackgroundResource(R.drawable.bg_ball)
        }
        core.invalidate()
    }

    /** 面板窗口：宽度比例、位置钳制、展开常亮标志、OCR 排除矩形同步。 */
    private fun applyPanelWindow(settings: SettingsData) {
        val panel = panelView ?: return
        val params = panelParams ?: return
        val targetW = panelWidth()
        if (isPanelVisible && panel.width > 0 && targetW != panel.width &&
            !reducedMotion()
        ) {
            // V7.7 宽度变化走弹性尺寸弹簧，不跳变（高度目标保持当前）。
            startPanelSizeAnim(
                fromW = panel.width.toFloat(), fromH = panel.height.toFloat(),
                targetW = targetW.toFloat(),
                targetH = if (panelSizeAnimRunning) panelAnimTargetH
                else panel.height.toFloat()
            )
            params.width = panelAnimW.toInt().coerceAtLeast(1)
        } else {
            params.width = targetW
        }
        params.x = params.x.coerceIn(0, (screenWidth() - params.width).coerceAtLeast(0))
        params.y = params.y.coerceIn(0, (screenHeight() - dp(160)).coerceAtLeast(0))
        applyBlurBehind(params, settings)
        safeUpdateLayout(panel, params)
        refreshKeepScreenOn()
        if (isPanelVisible) publishPanelRect()
    }

    /**
     * V7.5 关闭 blur-behind：真机（vivo/OriginOS）上 FLAG_BLUR_BEHIND
     * 实际把整屏背景都模糊了，只有悬浮窗/悬浮球清晰，面板外不可读。
     * 故面板与悬浮球一律清除该标志、半径清零，面板外屏幕保持清晰
     * 可读可点；玻璃质感靠面板自身 shader/着色层成立，不靠系统模糊。
     * 不用截屏做背景。做不到直说：系统无只模糊窗口矩形的可靠口径，
     * 因此宁可不用，也不全屏糊。
     */
    private fun applyBlurBehind(
        params: WindowManager.LayoutParams, settings: SettingsData
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        params.flags = params.flags and
            WindowManager.LayoutParams.FLAG_BLUR_BEHIND.inv()
        params.flags = params.flags and
            WindowManager.LayoutParams.FLAG_DIM_BEHIND.inv()
        params.dimAmount = 0f
        params.blurBehindRadius = 0
    }

    /** keepScreenOn：仅面板展开时给面板窗口加常亮标志，收起/关闭设置即清。 */
    private fun refreshKeepScreenOn() {
        val panel = panelView ?: return
        val params = panelParams ?: return
        val want = currentSettings.keepScreenOn && isPanelVisible
        val has = params.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON != 0
        if (want == has) return
        params.flags = if (want) {
            params.flags or WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        } else {
            params.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON.inv()
        }
        safeUpdateLayout(panel, params)
    }

    /** 面板外观：字体缩放、胶囊高度、按钮排版、文字顺序、圆角、不透明度、主题色。 */
    private fun applyPanelAppearance(settings: SettingsData) {
        val panel = panelView ?: return
        val scale = settings.panelFontScale
        fun font(tv: TextView?, baseSp: Float) {
            tv?.setTextSize(TypedValue.COMPLEX_UNIT_SP, baseSp * scale)
        }
        font(tvTitle, 17f)
        font(tvAiStatus, 12f)
        font(tvError, 12f)
        font(btnRetry, 12f)
        font(tvEnglish, 19f)
        font(tvTranslation, 16f)
        font(tvExpand, 12f)
        font(tvRawToggle, 12f)
        font(tvRecitationMeta, 11f)
        // 按钮字号：紧凑单行小一号；刷新图标字形略大。
        val btnSp = if (compactButtons) 12f else 14f
        font(btnPlay, btnSp)
        font(btnMemory, btnSp)
        font(btnRecitation, btnSp)
        font(btnCollapse, btnSp)
        font(btnClose, btnSp)
        font(btnReRecognize, if (compactButtons) 15f else 17f)

        // 胶囊高度（两行时每行同高）。
        capsuleBar?.layoutParams = capsuleBar?.layoutParams?.apply {
            height = dp(settings.capsuleHeightDp)
        }
        capsuleBar2?.layoutParams = capsuleBar2?.layoutParams?.apply {
            height = dp(settings.capsuleHeightDp)
        }

        if (settings.buttonLayout != appliedButtonLayout) {
            applyButtonLayout(settings.buttonLayout)
            appliedButtonLayout = settings.buttonLayout
        }
        if (settings.textOrder != appliedTextOrder) {
            applyTextOrder(settings.textOrder)
            appliedTextOrder = settings.textOrder
        }

        // V7.0 面板外壳（bg_panel 三层：rim 高光边 / 填充 / 内发光反光）：
        // 逐层同步圆角（内层减 1.2dp rim 宽），rim 渐变中段换主题色
        // （GradientDrawable.colors 为 API29+，低版本保持 XML 白 rim），
        // 不透明度只作用外壳填充与反光层。玻璃关闭档位：填充改纯色
        // 不透明、反光层隐藏、玻璃绘制层 alpha 归零（纯色外壳兜底）。
        // 取舍：panelOpacity 不再降低文字区——原文/译文框 bg_glass_box
        // 保底 92% 不透明（见 drawable），外壳可透、文字不透。
        val glassMode = effectiveGlassMode(settings)
        val shellAlpha = (settings.panelOpacity * 255f).toInt().coerceIn(0, 255)
        // 关闭档位整换纯色 drawable（GradientDrawable.setColor 压不过
        // 已有渐变停靠点）；恢复玻璃时重新inflate 资源再逐层调整。
        if (glassMode == 3 && panel.background is LayerDrawable) {
            panel.background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = settings.panelCornerDp *
                    resources.displayMetrics.density
                setColor(ContextCompat.getColor(
                    this@OverlayService, R.color.panel_solid))
                setStroke(
                    dp(1).coerceAtLeast(1),
                    ContextCompat.getColor(this@OverlayService, R.color.outline)
                )
            }
        } else if (glassMode != 3 && panel.background !is LayerDrawable) {
            panel.setBackgroundResource(R.drawable.bg_panel)
        }
        (panel.background?.mutate() as? LayerDrawable)?.let { shell ->
            for (i in 0 until shell.numberOfLayers) {
                val layer = shell.getDrawable(i) as? GradientDrawable
                    ?: continue
                val insetDp = if (i == 0) 0f else 1.2f
                layer.cornerRadius = (settings.panelCornerDp - insetDp)
                    .coerceAtLeast(0f) * resources.displayMetrics.density
                when (i) {
                    0 -> { // rim 高光边
                        layer.alpha = if (glassMode == 3) 90 else 255
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                            layer.colors = intArrayOf(
                                0xD9FFFFFF.toInt(),
                                ThemeAccent.withAlpha(accent(), 0x8C),
                                0x4DFFFFFF
                            )
                        }
                    }
                    1 -> { // 填充（关闭档位已整换纯色，不走此处）
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                            // V7.6 深墨蓝压深：旧 #1A2238/#131A2C 在真机
                            // 叠反光后灰蓝发闷，与效果图差距明显。
                            layer.colors = intArrayOf(
                                0xF20D1628.toInt(),
                                0xF2081020.toInt(),
                                0xFA040814.toInt()
                            )
                        }
                        layer.alpha = shellAlpha
                    }
                    else -> layer.alpha = if (glassMode == 3) 0 else shellAlpha
                }
            }
        } ?: (panel.background?.mutate() as? GradientDrawable)?.let { bg ->
            // 纯色外壳（关闭档位）/兜底单层：只同步圆角，恒不透明。
            bg.cornerRadius = settings.panelCornerDp *
                resources.displayMetrics.density
            bg.alpha = 255
        }
        // 玻璃绘制层：裁剪/rim 圆角、rim 光晕主题色、色调/rim 强度/
        // 档位同步；关闭档位 alpha 归零，简化档位减半。
        (panel as? GlassPanelLayout)?.let { glass ->
            glass.cornerRadiusDp = settings.panelCornerDp.toFloat()
            glass.rimColor = accent()
            glass.glassModeEffective = glassMode
            glass.glassTintOpacity = settings.glassTintOpacity
            glass.glassRimStrength = settings.glassRimStrength
            // V7.6 简化档不再减半：用户真机在简化档，玻璃层 alpha
            // 减半后只剩 bg_panel 灰蓝底，改动肉眼看不见（根因）。
            glass.glassAlphaScale = when (glassMode) {
                3 -> 0f
                else -> settings.panelOpacity
            }
        }
        // 文字区保底：框背景 alpha 恒 255（drawable 内填充 ≥92%），
        // 不随 panelOpacity 降低；关闭档位同样成立。
        listOf(englishBox, translationBox, errorBar, skeletonBox)
            .forEach { box -> box?.background?.alpha = 255 }
        // 状态徽章 rim 主题色（bg_glass_chip layer 0，API29+ 换渐变；
        // 低版本保持 XML 白 rim，不再 setStroke 以免压掉渐变边）。
        (statusChip?.background?.mutate() as? LayerDrawable)?.let { chip ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                chip.numberOfLayers > 0
            ) {
                (chip.getDrawable(0) as? GradientDrawable)?.colors =
                    intArrayOf(
                        0xCCFFFFFF.toInt(),
                        ThemeAccent.withAlpha(accent(), 0x66),
                        0x40FFFFFF
                    )
            }
        }
        capsuleBar?.accentColor = accent()
        capsuleBar2?.accentColor = accent()
        // 10 条玻璃滑杆（折射/带宽/模糊/色散/放大/弹簧）在面板/球
        // 绘制与动效时直读 AppSettings，设置变化强制重绘实时反映。
        panel.invalidate()
        ballCore?.invalidate()
        vPlayProgress?.setBackgroundColor(0xFF4FD1A1.toInt())
        tvExpand?.setTextColor(accent())

        // 依赖主题色/紧凑文案的状态刷新（模式与内容不变，只重绘）。
        refreshTopBar()
        refreshStatusChip()
        refreshMemoryButton()
        refreshRecitationButton()
        refreshPlayButton()
        panel.requestLayout()
        if (isPanelVisible) publishPanelRect()
    }

    /**
     * 按钮排版：0 单行六个 / 1 两行三列 / 2 紧凑单行。
     * 两行 = 每行一颗独立 GlassCapsuleBar（第二行刷新/收起/关闭），
     * 透镜跟手/触发/点按区分在每行内原样保留，互不干扰；
     * 记忆/背诵段位始终在第一行 1/2，互斥置灰逻辑不变。
     * 紧凑 = 图标/短字文案（见各 refresh*Button）+ 小字号 + 窄内边距 + 等宽。
     */
    private fun applyButtonLayout(layout: Int) {
        val row1 = capsuleRow ?: return
        val row2 = capsuleRow2 ?: return
        val buttons = listOf(
            btnPlay, btnMemory, btnRecitation,
            btnReRecognize, btnCollapse, btnClose
        )
        if (buttons.any { it == null }) return
        val twoRows = layout == 1
        val compact = layout == 2
        // 原单行权重（朗读/记忆/背诵略宽、刷新窄）；两行时第二行放宽刷新。
        val weights = when {
            compact -> floatArrayOf(1f, 1f, 1f, 1f, 1f, 1f)
            twoRows -> floatArrayOf(1.15f, 1.35f, 1.35f, 0.7f, 1f, 1f)
            else -> floatArrayOf(1.15f, 1.35f, 1.35f, 0.55f, 0.8f, 0.8f)
        }
        buttons.forEachIndexed { index, btn ->
            val button = btn ?: return@forEachIndexed
            (button.parent as? ViewGroup)?.removeView(button)
            val target = if (twoRows && index >= 3) row2 else row1
            button.layoutParams = LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.MATCH_PARENT, weights[index]
            )
            val pad = if (compact) 0 else dp(2)
            button.setPaddingRelative(pad, 0, pad, 0)
            target.addView(button)
        }
        capsuleBar2?.visibility = if (twoRows) View.VISIBLE else View.GONE
        // 静态按钮文案（动态文案在 refresh*Button 里按紧凑与否切换）。
        btnCollapse?.text = if (compact) "▾" else "收起"
        btnCollapse?.contentDescription = "收起面板"
        btnClose?.text = if (compact) "✕" else "关闭"
        btnClose?.contentDescription = "关闭悬浮窗"
        refreshPlayButton()
        refreshMemoryButton()
        refreshRecitationButton()
    }

    /** 原文/译文顺序：0 英上中下 / 1 中上英下（骨架屏始终在最上）。 */
    private fun applyTextOrder(order: Int) {
        val column = contentColumn ?: return
        val english = englishBox ?: return
        val translation = translationBox ?: return
        column.removeView(english)
        column.removeView(translation)
        val first = if (order == 1) translation else english
        val second = if (order == 1) english else translation
        // 插入骨架屏之后；上框无上边距、下框 8dp，与原排版一致。
        (first.layoutParams as? LinearLayout.LayoutParams)?.topMargin = 0
        (second.layoutParams as? LinearLayout.LayoutParams)?.topMargin = dp(8)
        column.addView(first, 1.coerceAtMost(column.childCount))
        column.addView(second, 2.coerceAtMost(column.childCount))
    }

    /**
     * 自动朗读：识别到新英文且面板展开、非记忆/背诵模式时朗读。
     * AI 可用时等纠错文本（避免先读 OCR 原文、纠错回来再读一遍）；
     * AI 未启用/失败则读 OCR 原文。同一句只读一次（手动朗读也登记）；
     * 用户暂停中不打断，切到新句则打断上一句自动朗读跟上新句。
     */
    private fun maybeAutoRead() {
        if (!currentSettings.autoRead || !isPanelVisible) return
        if (AppState.memoryMode.value || AppState.recitationMode.value) return
        val corrected = AppState.correctedText.value.trim()
        val text = when {
            corrected.isNotEmpty() -> corrected
            !aiEnabled() || AppState.aiStatus.value == AiStatus.FAILED ->
                currentEnglishText()
            else -> return // 等 AI 纠错文本回来再读
        }
        if (text.isEmpty() || text == lastAutoReadText) return
        val speech = runCatching { SpeechHub.manager }.getOrNull() ?: return
        if (speech.isPaused.value) return
        lastAutoReadText = text
        speech.speak(text)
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

    /**
     * 状态胶囊：颜色只表状态。背诵 > 记忆 > AI > 本地词典。
     * 记忆/待确认/未匹配点用主题色；背诵匹配 ice、AI 正常 mint、
     * 失败 danger、未启用 gray 等语义色保留。
     */
    private fun refreshStatusChip() {
        val dot: Int
        val text: String
        when {
            AppState.recitationMode.value -> {
                val d = AppState.recitationDebug.value
                when {
                    d.pendingConfirm -> { dot = accent(); text = "等待确认" }
                    d.level == MatchLevel.HIGH ->
                        { dot = token(R.color.ice); text = "已匹配 ${(d.confidence * 100).toInt()}%" }
                    d.recognizedChinese.isNotBlank() ->
                        { dot = accent(); text = "未匹配" }
                    else -> { dot = token(R.color.ice); text = "背诵辅助·对准中文页" }
                }
            }
            AppState.memoryMode.value -> {
                dot = accent()
                text = "记忆中·已存${savedCountInSession}条"
            }
            aiEnabled() -> {
                val st = AppState.aiStatus.value
                dot = if (st == AiStatus.FAILED) token(R.color.danger) else token(R.color.mint)
                text = aiStatusText(st)
            }
            else -> { dot = token(R.color.dot_gray); text = "AI未启用" }
        }
        vStatusDot?.background = dotDrawable(dot)
        tvAiStatus?.text = text
    }

    private fun refreshTopBar() {
        val bar = vTopBar ?: return
        when {
            AppState.memoryMode.value -> {
                bar.setBackgroundColor(accent()); bar.visibility = View.VISIBLE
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
        // 面板不可见时不跑无限呼吸动画（收起后状态回调仍可能进来）。
        if (!show || !isPanelVisible) {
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
        AiStatus.DONE -> "翻译完成"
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
        tvRawToggle?.contentDescription =
            if (showRawEnglish) "查看 AI 修正后的英文" else "查看 OCR 原文"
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
            tvExpand?.contentDescription =
                if (englishExpanded) "收起英文原文" else "展开英文原文"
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
            lastAutoReadText = english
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
                else {
                    lastAutoReadText = text
                    speech.speak(text)
                }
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
        lastAutoReadText = text
        SpeechHub.manager.speak(text)

        if (savingText == text) {
            toast("这句正在保存中，请稍候")
            return
        }
        val now = SystemClock.elapsedRealtime()
        if (text == lastSavedText && now - lastSavedAtMs < SAVE_DEDUPE_MS) {
            toast("这句刚保存过，未重复保存")
            return
        }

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
     * 同会话同英文同中文不重复存；页面中文先存、另一种说法后到时异步补。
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
                "已保存到记忆（页面中文+另一种说法）"
            } else {
                "已保存到记忆"
            }
        )
        if (plan.fetchAliasLater) {
            // 页面中文已存好；另一种说法异步补，不阻塞后续保存/结束记忆，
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

    private fun startMemory(silent: Boolean = false) {
        // 两模式互斥：进入记忆模式先退出背诵辅助。
        AppState.recitationMode.value = false
        savedCountInSession = 0
        // 立即切换 UI（朗读按钮马上变「朗读并记忆」），session 异步创建。
        AppState.memoryMode.value = true
        enqueueMemoryOp {
            val id = MemoryRepository.startSession()
            AppState.currentSessionId.value = id
            // 默认记忆模式启动时静默进入，不弹提示打扰。
            if (!silent) toast("记忆模式已开始，点「朗读并记忆」保存")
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
        btnRecitation?.text = when {
            compactButtons && on -> "结束"
            compactButtons -> "背诵"
            on -> "结束背诵"
            else -> "背诵辅助"
        }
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
                AppState.lastError.value = "记忆操作失败，请重试"
                toast("记忆操作失败，请重试")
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
            runCatching { SpeechHub.managerOrNull?.stop() }
            ScreenCaptureService.stop(this@OverlayService, notifyRevoked = false)
            stopSelf()
        }
    }

    // ---------------- 按钮文案/图标 ----------------

    private fun refreshMemoryButton() {
        val on = AppState.memoryMode.value
        val blocked = AppState.recitationMode.value && !on
        btnMemory?.text = when {
            compactButtons && on -> "结束"
            compactButtons -> "记忆"
            on -> "结束记忆"
            else -> "开始记忆"
        }
        // V7.6 语义色：开始记忆青、激活提亮青 + 青段底/描边，
        // 不再用主题黄铜（与朗读/背诵撞色全黄）。
        btnMemory?.setTextColor(when {
            blocked -> 0xFF8A93A6.toInt(); on -> 0xFF9FF5F0.toInt(); else -> 0xFF6FE3E0.toInt()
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
        // V7.6 语义色优先于主题色：朗读绿（旧版 accent 黄铜与
        // 记忆/背诵同为黄色，六按钮单调）。点亮只放大加亮不改色。
        capsuleBar?.setSegmentStyle(0, fill = null, stroke = null)
        btn.setTextColor(0xFF4FD1A1.toInt())
        val compact = compactButtons
        when {
            AppState.recitationMode.value -> {
                val pending = AppState.recitationDebug.value.pendingConfirm
                btn.text = when {
                    pending && compact -> "确认"
                    pending -> "确认朗读"
                    compact -> "▶"
                    else -> "▶ 朗读"
                }
                setPlayIcon(btn, kind = if (speaking) 2 else 0)
            }
            AppState.memoryMode.value -> {
                btn.text = when {
                    savingText != null && savingWaitingAi ->
                        if (compact) "等待…" else "等待翻译…"
                    savingText != null -> if (compact) "保存…" else "保存中…"
                    compact -> "▶ 记"
                    else -> "▶ 朗读并记忆"
                }
                setPlayIcon(btn, kind = if (speaking) 2 else 0)
            }
            speaking -> { btn.text = if (compact) "❚❚" else "❚❚ 暂停"; setPlayIcon(btn, kind = 2) }
            paused -> { btn.text = if (compact) "▶" else "▶ 继续"; setPlayIcon(btn, kind = 1) }
            else -> { btn.text = if (compact) "▶" else "▶ 朗读"; setPlayIcon(btn, kind = 0) }
        }
        // 播放中：均衡器动画（kind=2）+ 原文下 accent 进度细线；
        // 无 TTS 进度分数可得，细线作状态指示（不伪造百分比）。
        vPlayProgress?.visibility = if (speaking) View.VISIBLE else View.GONE
        // 面板不可见时不跑无限均衡器动画（朗读本身照常，展开时恢复）。
        if (speaking && !reducedMotion() && isPanelVisible) {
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
            runCatching { SpeechHub.managerOrNull?.stop() }
            panelView?.let { panel ->
                HighRefresh.clearSurfaceFrameRate(panel)
                panel.animate().cancel()
                panel.alpha = 1f
                panel.scaleX = 1f
                panel.scaleY = 1f
                panel.visibility = View.GONE
            }
            isPanelVisible = false
            refreshKeepScreenOn()
            AppState.panelRectNorm = null
            refreshSkeleton(false)
            equalizerAnimator?.cancel(); equalizerAnimator = null
            ballView?.let { ball ->
                ball.animate().cancel()
                ball.visibility = View.VISIBLE
                ball.alpha = 1f
                ball.scaleX = 1f
                ball.scaleY = 1f
            }
            publishBallNorm()
            syncBranchButton()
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
                AppState.lastError.value = "悬浮面板创建失败"
                toast("悬浮面板创建失败，请重启应用再试")
            }
        }
        val panel = panelView ?: return
        val ball = ballView ?: return
        if (isPanelVisible) return
        panelGeneration++
        hiddenForCapture = false
        cancelPanelSizeAnim()
        panelSizeAnimSuppressUntilMs = SystemClock.elapsedRealtime() + 450L
        isPanelVisible = true
        syncBranchButton()
        refreshKeepScreenOn()
        // 球即将隐藏：停旋转环无限动画；面板骨架/均衡器按当前状态恢复。
        stopRingRotation()
        refreshTexts()
        refreshPlayButton()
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
        val ballCx = (ballParams?.x ?: 0) + (ballView?.width?.takeIf { it > 0 } ?: dp(currentSettings.ballSizeDp + 12)) / 2f
        val ballCy = (ballParams?.y ?: 0) + (ballView?.height?.takeIf { it > 0 } ?: dp(currentSettings.ballSizeDp + 12)) / 2f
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
            .withEndAction {
                // 收起已接管时不藏球（isPanelVisible 已被收起置 false）。
                if (isPanelVisible) ball.visibility = View.GONE
            }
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
     * 展开期间的静止画面复查，与捕获服务的识别间隔节流协调：
     * 屏幕内容变化（切句）本身会触发新帧，节流（同为 ocrIntervalMs，
     * 默认 1.4 秒）决定两次 OCR 的最小间隔；若接近一个间隔没有新 OCR
     * 结果（画面静止无新帧），以面板 1px 微移强制触发一帧复查。
     * 检查节拍取间隔的一半（钳制 250–1000ms），使调小间隔时复查
     * 及时跟上、调大时不空转；微移帧仍过节流，不会突破设定间隔。
     * 捕获服务默认可见截屏+矩形排除，仅无目标/手动时限频隐藏截帧，
     * 识别串行执行、不重叠、不闪烁。间隔改动时 applySettings 重启本定时器。
     */
    private fun startRealtimeRecognize() {
        stopRealtimeRecognize()
        val intervalMs = currentSettings.ocrIntervalMs.toLong()
        val idleThresholdMs = (intervalMs - 200L).coerceAtLeast(400L)
        val tickMs = (intervalMs / 2).coerceIn(250L, 1000L)
        val runnable = object : Runnable {
            override fun run() {
                if (!isPanelVisible || AppState.captureRevoked.value) return
                publishPanelRect()
                val idleMs = SystemClock.elapsedRealtime() - AppState.lastOcrAtMs
                if (idleMs > idleThresholdMs) nudgePanelForFrame()
                mainHandler.postDelayed(this, tickMs)
            }
        }
        realtimeRunnable = runnable
        mainHandler.postDelayed(runnable, tickMs)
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
        vStatusDot?.background = dotDrawable(accent())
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
        // 收起一开始就置不可见：收起动画期间点球能立即重新展开，
        // 不被「面板还算可见」吞掉点击；实时识别/排除矩形同步停。
        isPanelVisible = false
        syncBranchButton()
        cancelPanelSizeAnim()
        panelSizeAnimSuppressUntilMs = SystemClock.elapsedRealtime() + 450L
        refreshKeepScreenOn()
        AppState.panelRectNorm = null
        val generation = ++panelGeneration
        hiddenForCapture = false
        captureNudgeRunnable?.let { mainHandler.removeCallbacks(it) }
        captureNudgeRunnable = null
        stopRealtimeRecognize()
        // 面板不可见：停骨架/均衡器无限动画（朗读本身不停）。
        refreshSkeleton(false)
        equalizerAnimator?.cancel(); equalizerAnimator = null
        equalizerDrawable.phase = 0.35f
        isPanelDragging = false
        resetPanelDragFx()
        ScreenCaptureService.onPanelCollapsed()
        panel.animate().cancel()
        ball.animate().cancel()
        // 收回球位置 180ms ease-in；球同步长回。
        val panelH = panel.height.takeIf { it > 0 } ?: dp(240)
        val ballCx = (ballParams?.x ?: 0) + (ballView?.width?.takeIf { it > 0 } ?: dp(currentSettings.ballSizeDp + 12)) / 2f
        val ballCy = (ballParams?.y ?: 0) + (ballView?.height?.takeIf { it > 0 } ?: dp(currentSettings.ballSizeDp + 12)) / 2f
        panel.pivotX = (ballCx - (panelParams?.x ?: 0)).coerceIn(0f, panelWidth().toFloat())
        panel.pivotY = (ballCy - (panelParams?.y ?: 0)).coerceIn(0f, panelH.toFloat())
        (panel as? GlassPanelLayout)?.let { if (!reducedMotion()) it.startSheen() }
        panel.animate().alpha(0f).scaleX(0.82f).scaleY(0.82f)
            .setDuration(animMs(220))
            .setInterpolator(AccelerateInterpolator())
            .withEndAction {
                // 期间已被重新展开接管（代次变化）则不藏面板。
                if (generation == panelGeneration && !isPanelVisible) {
                    panel.visibility = View.GONE
                    HighRefresh.clearSurfaceFrameRate(panel)
                    AppState.panelRectNorm = null
                    publishBallNorm()
                }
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
        publishBallNorm()
        refreshBallState()
    }

    // ---------------- 悬浮球动画 ----------------

    /**
     * 悬浮球状态环（颜色只表状态）：记忆主题色实环+右上点；背诵 ice 实环；
     * 识别中（AI 分析/翻译）主题色细环缓慢旋转；AI 启用右下 mint 点；空闲无环。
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
                ring.background = ringDrawable(accent(), dp(2))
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
                    setStroke(dp(2), accent(), dp(10).toFloat(), dp(7).toFloat())
                }
                ring.alpha = 1f; ring.visibility = View.VISIBLE
                if (ballView?.visibility != View.VISIBLE) {
                    // 球已隐藏（面板展开中）：停旋转环，不空转无限动画。
                    stopRingRotation()
                } else if (!reducedMotion() &&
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

    /**
     * V7.2 球按压抬起：完整/简化档弹簧 scale→1.14（刚度/阻尼读
     * 玻璃设置，springPressTo 内非等比形变），松手弹簧回 1.0 过冲；
     * 关闭档/移除动画/省电由 springPressTo 降 120ms 线性。
     * 触点光与扫光同步（完整档），状态环保留不受影响。
     */
    private fun onBallPress(pressed: Boolean) {
        val core = ballCore ?: return
        val glass = core as? GlassBallLayout
        if (pressed) {
            ballView?.let { HighRefresh.requestSurfaceFrameRate(it, HighRefresh.targetFps(this)) }
            if (!reducedMotion()) glass?.startSheen()
            glass?.setTouchLight(true)
            core.animate().cancel()
            core.springPressTo(
                if (effectiveGlassMode(currentSettings) == 3) 0.97f
                else LiquidGlassTuning.PRESS_LIFT_SCALE
            )
        } else {
            glass?.setGlassShift(0f, 0f)
            glass?.setTouchLight(false)
            glass?.releaseDragStretch()
            core.animate().cancel()
            core.springPressTo(1f)
            if (ringAnimator?.isRunning != true) {
                ballView?.let { HighRefresh.clearSurfaceFrameRate(it) }
            }
        }
    }

    /**
     * V7.2 球拖动速度拉伸：横/纵速度形变体积近似守恒（上限约
     * 22% 与胶囊同口径，按帧位移换算），高光随拖动方向移动；
     * 形变画在 GlassBallLayout 内层，与按压抬起 scale 叠加不打架。
     */
    private fun onBallDragVelocity(vx: Float, vy: Float) {
        val core = ballCore as? GlassBallLayout ?: return
        if (reducedMotion() || effectiveGlassMode(currentSettings) == 3) {
            core.setDragStretch(1f, 1f)
            return
        }
        // V7.3：vx/vy 为 px/s（VelocityTracker），形变灵敏但封顶
        val stretchX = (abs(vx) / dp(900)).coerceAtMost(0.22f)
        val stretchY = (abs(vy) / dp(900)).coerceAtMost(0.22f)
        core.setDragStretch(
            1f + stretchX - stretchY * 0.5f,
            1f + stretchY - stretchX * 0.5f
        )
        core.setGlassShift(
            (vx * 0.004f).coerceIn(-dp(12).toFloat(), dp(12).toFloat()),
            (vy * 0.004f).coerceIn(-dp(12).toFloat(), dp(12).toFloat())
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
        var tracker: VelocityTracker? = null
        var flingVx = 0f
        var flingVy = 0f
        var flingActive = false
        var flingLastNanos = 0L
        lateinit var flingCallback: Choreographer.FrameCallback
        fun stopFling(view: View, release: Boolean) {
            if (!flingActive) return
            flingActive = false
            Choreographer.getInstance().removeFrameCallback(flingCallback)
            if (release) {
                saveBallPosition(); publishBallNorm()
                onPress?.invoke(false)
            }
        }
        flingCallback = Choreographer.FrameCallback { frameTime ->
            if (!flingActive) return@FrameCallback
            val dt = if (flingLastNanos == 0L) 0.016f else
                ((frameTime - flingLastNanos) / 1_000_000_000f).coerceIn(0.001f, 0.05f)
            flingLastNanos = frameTime
            val decay = kotlin.math.exp(-3.4f * dt)
            flingVx *= decay; flingVy *= decay
            val clampW = if (params.width > 0) params.width else handle.width
            val maxX = (screenWidth() - clampW).coerceAtLeast(0)
            val maxY = (screenHeight() - handle.height).coerceAtLeast(0)
            var nx = params.x + flingVx * dt
            var ny = params.y + flingVy * dt
            if (nx <= 0f || nx >= maxX) { nx = nx.coerceIn(0f, maxX.toFloat()); flingVx = 0f }
            if (ny <= 0f || ny >= maxY) { ny = ny.coerceIn(0f, maxY.toFloat()); flingVy = 0f }
            params.x = nx.toInt(); params.y = ny.toInt()
            safeUpdateLayout(handle, params); publishBallNorm(); syncBranchButton()
            onDragVelocity?.invoke(flingVx, flingVy)
            if (kotlin.math.hypot(flingVx, flingVy) < 70f) stopFling(handle, true)
            else Choreographer.getInstance().postFrameCallback(flingCallback)
        }
        handle.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    stopFling(view, false)
                    downRawX = event.rawX
                    downRawY = event.rawY
                    lastRawX = event.rawX
                    lastRawY = event.rawY
                    startX = params.x
                    startY = params.y
                    dragging = false
                    tracker?.recycle()
                    tracker = VelocityTracker.obtain().also { it.addMovement(event) }
                    onPress?.invoke(true)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    tracker?.addMovement(event)
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    // V7.3 阈值 8dp→4dp：起手即跟，不呆
                    if (!dragging && abs(dx) + abs(dy) > dp(4)) dragging = true
                    if (dragging) {
                        tracker?.computeCurrentVelocity(1000)
                        onDragVelocity?.invoke(tracker?.xVelocity ?: 0f, tracker?.yVelocity ?: 0f)
                        lastRawX = event.rawX
                        lastRawY = event.rawY
                        val clampW = if (params.width > 0) params.width else view.width
                        val clampH = if (onMoved != null) dp(160) else view.height
                        params.x = (startX + dx).toInt()
                            .coerceIn(0, (screenWidth() - clampW).coerceAtLeast(0))
                        params.y = (startY + dy).toInt()
                            .coerceIn(0, (screenHeight() - clampH).coerceAtLeast(0))
                        if (onMoved != null) onMoved() else { safeUpdateLayout(view, params); publishBallNorm(); syncBranchButton() }
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    tracker?.computeCurrentVelocity(1000)
                    val vx = (tracker?.xVelocity ?: 0f).coerceIn(-4200f, 4200f)
                    val vy = (tracker?.yVelocity ?: 0f).coerceIn(-4200f, 4200f)
                    tracker?.recycle(); tracker = null
                    // V7.3 松手惯性：甩出去滑行衰减落定，不再戛然而止
                    if (dragging && event.actionMasked == MotionEvent.ACTION_UP &&
                        onMoved == null && !reducedMotion() &&
                        kotlin.math.hypot(vx, vy) > 650f) {
                        flingVx = vx; flingVy = vy
                        flingActive = true; flingLastNanos = 0L
                        Choreographer.getInstance().postFrameCallback(flingCallback)
                    } else {
                        onPress?.invoke(false)
                        if (dragging) saveBallPosition()
                    }
                    if (!dragging && event.actionMasked == MotionEvent.ACTION_UP) {
                        if (currentSettings.hapticsEnabled) {
                            view.performHapticFeedback(
                                HapticFeedbackConstants.KEYBOARD_TAP
                            )
                        }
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
        // 球根 = 球径 + 12dp 触摸边距，中心/排除半径随球大小同步。
        val half = dp(currentSettings.ballSizeDp + 12) / 2
        AppState.ballNorm = floatArrayOf(
            (p.x + half).toFloat() / sw,
            (p.y + half).toFloat() / sh,
            half.toFloat() / sw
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
        fun touchLight(event: MotionEvent, active: Boolean) {
            (panelView as? GlassPanelLayout)?.setTouchLight(
                event.rawX - params.x, event.rawY - params.y, active)
        }
        fun moveDrag(event: MotionEvent) {
            tracker?.computeCurrentVelocity(1000)
            touchLight(event, true)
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
            (panelView as? GlassPanelLayout)?.setTouchLight(0f, 0f, false)
            tracker?.computeCurrentVelocity(1000)
            val vx = tracker?.xVelocity ?: 0f
            val vy = tracker?.yVelocity ?: 0f
            tracker?.recycle(); tracker = null
            if (dragging) {
                savePanelPosition()
                lastPanelDragEndAtMs = SystemClock.elapsedRealtime()
                ScreenCaptureService.onPanelExpandedOrMoved()
                endPanelDragFx(vx, vy)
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
            // V7.2 触点光：面板坐标 = 原始坐标 - 窗口位置
            (panelView as? GlassPanelLayout)?.setTouchLight(
                event.rawX - params.x, event.rawY - params.y, true)
        }
        val listener = View.OnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> { down(event); true }
                MotionEvent.ACTION_MOVE -> {
                    tracker?.addMovement(event)
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    if (!dragging && abs(dx) + abs(dy) > dp(5)) beginDrag() // V7.3 起手即跟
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
                        if (abs(dx) + abs(dy) > dp(8) &&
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
            if (view.id == R.id.capsuleBar || view.id == R.id.capsuleBar2) return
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
        panelFlingActive = false; panelFlingVx = 0f; panelFlingVy = 0f
        panelFxVelRotation = 0f; panelFxVelScaleX = 0f
        panelFxVelScaleY = 0f; panelFxVelElevation = 0f
        panelFxVelHighlight = 0f; panelFxVelRimGlow = 0f
        panelFxVelParallaxX = 0f; panelFxVelParallaxY = 0f
        // V7.3：拖动不再播斜向扫光（硬玻璃划痕来源）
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
        // V7.3 形变加大加灵敏：倾斜±5°、拉伸最高8%、高光/视差随速度
        panelFxTargetRotation = (vx * 0.0032f).coerceIn(-5f, 5f)
        val stretchX = (abs(vx) / 24000f).coerceAtMost(0.08f)
        val stretchY = (abs(vy) / 24000f).coerceAtMost(0.08f)
        panelFxTargetScaleX = 1.02f + stretchX - stretchY * 0.45f
        panelFxTargetScaleY = 1.02f + stretchY - stretchX * 0.45f
        panelFxTargetHighlight = (vx * 0.014f)
            .coerceIn(-dp(36).toFloat(), dp(36).toFloat())
        val speed = kotlin.math.hypot(vx, vy)
        panelFxTargetRimGlow = (0.3f + speed / 1600f).coerceAtMost(1f)
        panelFxTargetParallaxX = (-vx * 0.0022f)
            .coerceIn(-dp(8).toFloat(), dp(8).toFloat())
        panelFxTargetParallaxY = (-vy * 0.0022f)
            .coerceIn(-dp(8).toFloat(), dp(8).toFloat())
    }

    /** 松手：惯性滑行衰减 + 目标回静止弹簧过冲。V7.3 无扫光划痕。 */
    private fun endPanelDragFx(vx: Float = 0f, vy: Float = 0f) {
        panelDragActive = false
        if (!reducedMotion() && kotlin.math.hypot(vx, vy) > 650f) {
            panelFlingVx = vx.coerceIn(-4200f, 4200f)
            panelFlingVy = vy.coerceIn(-4200f, 4200f)
            panelFlingActive = true
        }
        panelFxTargetRotation = 0f
        panelFxTargetScaleX = 1f
        panelFxTargetScaleY = 1f
        panelFxTargetHighlight = 0f
        panelFxTargetRimGlow = 0f
        panelFxTargetParallaxX = 0f
        panelFxTargetParallaxY = 0f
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
        panelFlingActive = false; panelFlingVx = 0f; panelFlingVy = 0f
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
        // V7.3 惯性滑行：位置按速度衰减推进，形变目标随当前速度
        if (panelFlingActive && !panelDragActive) {
            val decay = kotlin.math.exp(-3.2f * dt)
            panelFlingVx *= decay; panelFlingVy *= decay
            panelParams?.let { pp ->
                val panelH = panel.height.takeIf { it > 0 } ?: dp(240)
                val maxX = (screenWidth() - pp.width).coerceAtLeast(0)
                val maxY = (screenHeight() - panelH).coerceAtLeast(0)
                var nx = pp.x + panelFlingVx * dt
                var ny = pp.y + panelFlingVy * dt
                if (nx <= 0f || nx >= maxX) { nx = nx.coerceIn(0f, maxX.toFloat()); panelFlingVx = 0f }
                if (ny <= 0f || ny >= maxY) { ny = ny.coerceIn(0f, maxY.toFloat()); panelFlingVy = 0f }
                pp.x = nx.toInt(); pp.y = ny.toInt()
                safeUpdateLayout(panel, pp); publishPanelRect()
            }
            updatePanelDragFxTargets(panelFlingVx, panelFlingVy)
            if (kotlin.math.hypot(panelFlingVx, panelFlingVy) < 70f) {
                panelFlingActive = false
                panelFxTargetRotation = 0f; panelFxTargetScaleX = 1f
                panelFxTargetScaleY = 1f; panelFxTargetHighlight = 0f
                panelFxTargetRimGlow = 0f; panelFxTargetParallaxX = 0f
                panelFxTargetParallaxY = 0f
                savePanelPosition()
                ScreenCaptureService.onPanelExpandedOrMoved()
            }
        }
        if (panelDragActive || panelFlingActive) {
            fun smooth(cur: Float, target: Float, k: Float): Float {
                val f = 1f - kotlin.math.exp(-k * dt)
                return cur + (target - cur) * f
            }
            panelFxRotation = smooth(panelFxRotation, panelFxTargetRotation, 30f)
            panelFxScaleX = smooth(panelFxScaleX, panelFxTargetScaleX, 30f)
            panelFxScaleY = smooth(panelFxScaleY, panelFxTargetScaleY, 30f)
            panelFxElevation = smooth(panelFxElevation, liftElevation, 20f)
            panelFxHighlight = smooth(panelFxHighlight, panelFxTargetHighlight, 30f)
            panelFxRimGlow = smooth(panelFxRimGlow, panelFxTargetRimGlow, 30f)
            panelFxParallaxX = smooth(panelFxParallaxX, panelFxTargetParallaxX, 30f)
            panelFxParallaxY = smooth(panelFxParallaxY, panelFxTargetParallaxY, 30f)
        } else {
            // 弹簧回弹带过冲：刚度/阻尼读玻璃设置（默认 380/0.72，
            // 与胶囊同参数）；倾斜/缩放/阴影/高光/边缘光/视差同物理
            val stiffness = currentSettings.glassSpringStiffness
            val damping = LiquidGlassMath.dampingCoefficient(
                stiffness, currentSettings.glassSpringDamping)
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
        val settled = !panelDragActive && !panelFlingActive &&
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

    // ---------------- V7.7 面板弹性尺寸动效 ----------------

    /**
     * 布局尺寸变化入口：内容长短/模式切换/排版变化触发。
     * 动画中再次变化时以实测期望高为新目标、保留速度接续打断。
     */
    private fun onPanelSizeChanged(oldW: Int, oldH: Int, newW: Int, newH: Int) {
        if (!isPanelVisible || reducedMotion()) return
        if (SystemClock.elapsedRealtime() < panelSizeAnimSuppressUntilMs) return
        val panel = panelView ?: return
        if (oldH <= 0 || newH <= 0) return
        if (panelSizeAnimRunning) {
            // 窗口高被动画钳制，实测期望高才是内容真实目标。
            val desiredH = measurePanelDesiredHeight()
            if (desiredH > 0 && abs(desiredH - panelAnimTargetH) > dp(2)) {
                panelAnimTargetH = desiredH.toFloat()
            }
            return
        }
        if (abs(newH - oldH) <= dp(2) && abs(newW - oldW) <= dp(2)) return
        startPanelSizeAnim(
            fromW = oldW.toFloat(), fromH = oldH.toFloat(),
            targetW = newW.toFloat(), targetH = newH.toFloat()
        )
        // 立刻把窗口拉回旧尺寸，下一帧起弹簧滑向新尺寸，消除跳变。
        panelParams?.let { pp ->
            pp.width = oldW.coerceAtLeast(1)
            pp.height = oldH.coerceAtLeast(1)
            safeUpdateLayout(panel, pp)
        }
    }

    private fun measurePanelDesiredHeight(): Int {
        val panel = panelView ?: return 0
        val w = panelParams?.width?.takeIf { it > 0 } ?: panelWidth()
        return runCatching {
            panel.measure(
                View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
            )
            panel.measuredHeight
        }.getOrDefault(0)
    }

    private fun startPanelSizeAnim(
        fromW: Float, fromH: Float, targetW: Float, targetH: Float
    ) {
        if (!panelSizeAnimRunning) {
            panelAnimW = fromW; panelAnimH = fromH
            panelAnimVelW = 0f; panelAnimVelH = 0f
            panelSizeAnimRunning = true
            panelSizeAnimLastNanos = 0L
            panelView?.let {
                HighRefresh.requestSurfaceFrameRate(it, HighRefresh.targetFps(this))
            }
            Choreographer.getInstance().postFrameCallback(panelSizeAnimCallback)
        }
        panelAnimTargetW = targetW
        panelAnimTargetH = targetH
    }

    private fun cancelPanelSizeAnim() {
        if (!panelSizeAnimRunning) return
        panelSizeAnimRunning = false
        Choreographer.getInstance().removeFrameCallback(panelSizeAnimCallback)
        panelParams?.let { pp ->
            pp.width = panelWidth()
            pp.height = WindowManager.LayoutParams.WRAP_CONTENT
            panelView?.let { safeUpdateLayout(it, pp) }
        }
        if (!panelDragFxRunning) {
            (panelView as? GlassPanelLayout)?.setGlassFx(0f, 0f)
        }
    }

    private fun onPanelSizeAnimFrame(frameTimeNanos: Long) {
        if (!panelSizeAnimRunning) return
        val panel = panelView
        val params = panelParams
        if (panel == null || params == null || !isPanelVisible) {
            panelSizeAnimRunning = false
            return
        }
        val dt = if (panelSizeAnimLastNanos == 0L) {
            1f / HighRefresh.targetFps(this).coerceAtLeast(30f)
        } else {
            ((frameTimeNanos - panelSizeAnimLastNanos) / 1_000_000_000f)
                .coerceIn(0.001f, 0.05f)
        }
        panelSizeAnimLastNanos = frameTimeNanos
        // 刚度/阻尼读玻璃设置；阻尼上限 0.85 保轻微过冲的液态感。
        val stiffness = currentSettings.glassSpringStiffness
        val damping = LiquidGlassMath.dampingCoefficient(
            stiffness, currentSettings.glassSpringDamping.coerceAtMost(0.85f))
        fun spring(cur: Float, target: Float, vel: Float): Pair<Float, Float> {
            val v = vel + (stiffness * (target - cur) - damping * vel) * dt
            return Pair(cur + v * dt, v)
        }
        spring(panelAnimW, panelAnimTargetW, panelAnimVelW)
            .let { panelAnimW = it.first; panelAnimVelW = it.second }
        spring(panelAnimH, panelAnimTargetH, panelAnimVelH)
            .let { panelAnimH = it.first; panelAnimVelH = it.second }
        val maxW = (screenWidth() - dp(8)).coerceAtLeast(dp(120)).toFloat()
        val maxH = (screenHeight() - dp(24)).coerceAtLeast(dp(120)).toFloat()
        panelAnimW = panelAnimW.coerceIn(dp(120).toFloat(), maxW)
        panelAnimH = panelAnimH.coerceIn(dp(80).toFloat(), maxH)
        params.width = panelAnimW.toInt().coerceAtLeast(1)
        params.height = panelAnimH.toInt().coerceAtLeast(1)
        params.x = params.x.coerceIn(
            0, (screenWidth() - params.width).coerceAtLeast(0))
        params.y = params.y.coerceIn(
            0, (screenHeight() - params.height).coerceAtLeast(0))
        safeUpdateLayout(panel, params)
        publishPanelRect()
        // 速度形变 + 高光边跟随：纵向速度拉伸、横向体积补偿，
        // 拖动动效运行时不抢 scale（拖动优先）。
        if (!panelDragFxRunning) {
            val stretchY = (panelAnimVelH / 14000f).coerceIn(-0.025f, 0.025f)
            val stretchX = (panelAnimVelW / 14000f).coerceIn(-0.025f, 0.025f)
            panel.pivotX = panel.width / 2f
            panel.pivotY = 0f
            panel.scaleY = 1f + stretchY - stretchX * 0.45f
            panel.scaleX = 1f + stretchX - stretchY * 0.45f
            val speed = kotlin.math.hypot(panelAnimVelW, panelAnimVelH)
            (panel as? GlassPanelLayout)?.setGlassFx(
                (panelAnimVelW * 0.01f).coerceIn(-dp(24).toFloat(), dp(24).toFloat()),
                (speed / 2200f).coerceIn(0f, 0.8f)
            )
        }
        val settled = abs(panelAnimW - panelAnimTargetW) < 0.6f &&
            abs(panelAnimH - panelAnimTargetH) < 0.6f &&
            abs(panelAnimVelW) < 8f && abs(panelAnimVelH) < 8f
        if (settled) {
            panelSizeAnimRunning = false
            params.width = panelAnimTargetW.toInt().coerceAtLeast(1)
            params.height = WindowManager.LayoutParams.WRAP_CONTENT
            safeUpdateLayout(panel, params)
            publishPanelRect()
            if (!panelDragFxRunning) {
                panel.scaleX = 1f; panel.scaleY = 1f
                (panel as? GlassPanelLayout)?.setGlassFx(0f, 0f)
                if (capsuleBar?.isTouchingOrAnimating != true) {
                    HighRefresh.clearSurfaceFrameRate(panel)
                }
            }
            return
        }
        Choreographer.getInstance().postFrameCallback(panelSizeAnimCallback)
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

    /**
     * 面板宽 = 屏宽 × panelWidthFraction（默认 0.82）；上限随比例放宽
     * （0.82 时 400dp，0.96 时约 468dp），下限 240dp、且不超出屏幕。
     */
    private fun panelWidth(): Int {
        val fraction = currentSettings.panelWidthFraction
        val cap = (dp(400) * fraction / 0.82f).toInt()
        val maxW = (screenWidth() - dp(8)).coerceAtLeast(dp(240))
        return min((screenWidth() * fraction).toInt(), cap).coerceIn(dp(240), maxW)
    }

    private fun screenWidth(): Int = resources.displayMetrics.widthPixels

    private fun screenHeight(): Int = resources.displayMetrics.heightPixels

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    private fun toast(message: String) {
        mainHandler.post {
            runCatching {
                Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
            }.onFailure { Log.e(TAG, "toast failed", it) }
        }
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
        private const val PREFS_OVERLAY_POSITION = "overlay_position"
        private const val KEY_BALL_X = "ball_x"
        private const val KEY_BALL_Y = "ball_y"
        private const val KEY_PANEL_X = "panel_x"
        private const val KEY_PANEL_Y = "panel_y"
        private const val SAVE_DEDUPE_MS = 2000L
        /** V4.3 等待 AI 翻译自动保存的上限。 */
        private const val SAVE_WAIT_AI_MS = 25_000L
        // 识别间隔由 AppSettings.ocrIntervalMs 驱动（默认 1400ms，节流在捕获服务）。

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

        const val ACTION_START_FULL =
            "com.example.englishoverlay.action.START_OVERLAY_FULL"
        const val ACTION_SUMMON_SHELL =
            "com.example.englishoverlay.action.SUMMON_SHELL"

        /** 服务未建时先记下空壳召唤，onCreate 只建空壳不建完整悬浮窗。 */
        @Volatile
        private var pendingShellSummon = false

        fun start(ctx: Context) {
            runCatching {
                ctx.startService(
                    Intent(ctx, OverlayService::class.java).setAction(ACTION_START_FULL)
                )
            }.onFailure { Log.e(TAG, "start OverlayService failed", it) }
        }

        /**
         * V7.9 召唤空壳悬浮窗：服务在跑直接建；未跑以空壳独立模式
         * 拉起服务（不共享屏幕、不需录屏授权，只需悬浮窗权限）。
         */
        fun summonShell(ctx: Context) {
            val svc = instance
            if (svc != null) {
                svc.mainHandler.post { svc.createShellWindow() }
                return
            }
            pendingShellSummon = true
            runCatching {
                ctx.startService(
                    Intent(ctx, OverlayService::class.java).setAction(ACTION_SUMMON_SHELL)
                )
            }.onFailure {
                pendingShellSummon = false
                Log.e(TAG, "summonShell start failed", it)
            }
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
        // V8.4 此前未包裹的测量路径。
        runCatching {
            val capped = MeasureSpec.makeMeasureSpec(
                minOf(MeasureSpec.getSize(heightMeasureSpec).takeIf { it > 0 } ?: maxHeightPx, maxHeightPx),
                MeasureSpec.AT_MOST
            )
            super.onMeasure(widthMeasureSpec, capped)
        }.onFailure {
            runCatching { super.onMeasure(widthMeasureSpec, heightMeasureSpec) }
        }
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
 * V7.2 完整玻璃悬浮面板容器：深色墨蓝玻璃外壳（与应用
 * #0B1020/#131A2C 体系一致，去 pale 灰青与硬斜光带）。
 * 完整档：同一 AGSL shader 对程序化深墨蓝背景做 SDF 边缘
 * 折射模拟 + 色散（红外蓝内 ≤约 1px）+ 中心放大 + 模糊近似，
 * 叠角度高光边/内柔光/底内阴影/顶部 35% 极柔反光/触点光；
 * 系统 blur-behind（API31+，OverlayService 参数化）提供真实
 * 背景模糊近似。诚实区分：悬浮窗拿不到别的 App 像素，
 * 折射是程序化背景模拟、非真折射，不用截屏当背景。
 * 简化档：深色程序化底 + 高光边/内柔光，无折射无色散无扫光。
 * 关闭档：不绘玻璃层，纯色外壳由 OverlayService 切换。
 * 10 条玻璃滑杆直读 AppSettings.current 真生效；文字区
 * bg_glass_box 深色 ≥92% 不透明，玻璃层在内容之下（onDraw）
 * 与边缘之上（dispatchDraw 只绘边/光，不盖文字）。
 * 无 ?attr 依赖；绘制零分配（Paint/Path/渐变/位图缓存）。
 */
class GlassPanelLayout @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null, defStyleAttr: Int = 0
) : LinearLayout(context, attrs, defStyleAttr) {

    private val density = resources.displayMetrics.density
    private fun dpF(v: Float): Float = v * density

    private var highlightShiftPx = 0f
    private var rimGlow = 0f

    var cornerRadiusDp: Float = 24f
        set(value) {
            if (field == value) return
            field = value
            rebuildClipPath()
            invalidate()
        }

    var rimColor: Int? = null
        set(value) {
            field = value
            rimPaint.color = value ?: ContextCompat.getColor(context, R.color.accent)
            invalidate()
        }

    var glassAlphaScale: Float = 1f
        set(value) {
            field = value.coerceIn(0f, 1f)
            invalidate()
        }

    /** 玻璃档位（已折算）：1 完整 / 2 简化 / 3 关闭。 */
    var glassModeEffective: Int = 1
        set(value) {
            if (field == value) return
            field = value
            if (value == 3) {
                sheenAnimator?.cancel()
                sheenProgress = -1f
                touchLightAnimator?.cancel()
                touchLightAlpha = 0f
            }
            invalidate()
        }

    var glassTintOpacity: Float = 0.07f
        set(value) {
            field = value.coerceIn(0f, 0.30f)
            invalidate()
        }

    var glassRimStrength: Float = 1.0f
        set(value) {
            field = value.coerceIn(0f, 2f)
            invalidate()
        }

    private val refraction = LiquidGlassRefraction(density)
    private var proceduralBitmap: Bitmap? = null

    /** V8.4 绘制/尺寸异常回调（空壳据此自移除保主进程）。 */
    var onDrawError: (() -> Unit)? = null
    private var sheenProgress = -1f
    private var sheenAnimator: ValueAnimator? = null
    private var touchLightX = 0f
    private var touchLightY = 0f
    private var touchLightAlpha = 0f
    private var touchLightAnimator: ValueAnimator? = null

    private val clipPath = Path()
    private val sheenPath = Path()
    private val rect = RectF()
    private var topGradient: LinearGradient? = null
    private var rimGradient: LinearGradient? = null
    private var bottomShadowGradient: LinearGradient? = null
    private var touchLightGradient: RadialGradient? = null
    private val topPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val sheenPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL; color = Color.WHITE
    }
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = dpF(1.2f)
        color = ContextCompat.getColor(context, R.color.accent)
    }

    private fun rebuildClipPath() {
        if (width == 0 || height == 0) return
        val r = RectF(0f, 0f, width.toFloat(), height.toFloat())
        clipPath.reset()
        clipPath.addRoundRect(r, dpF(cornerRadiusDp), dpF(cornerRadiusDp), Path.Direction.CW)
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

    /** 触点光：半径 56dp 白 18%，120ms 入 / 350ms 出，裁切在面板内。 */
    fun setTouchLight(x: Float, y: Float, active: Boolean) {
        if (glassModeEffective == 3) return
        touchLightX = x
        touchLightY = y
        val target = if (active) 1f else 0f
        if (abs(touchLightAlpha - target) < 0.01f) {
            if (active) invalidate()
            return
        }
        touchLightAnimator?.cancel()
        touchLightAnimator = ValueAnimator.ofFloat(touchLightAlpha, target).apply {
            duration = if (active) 120L else 350L
            addUpdateListener {
                touchLightAlpha = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    /** V7.3：取消斜向扫光——松手硬玻璃划痕来源，不再播。 */
    fun startSheen() {
        sheenAnimator?.cancel()
        sheenProgress = -1f
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        // V8.4 此前未包裹。
        runCatching { onSizeChangedInternal(w, h, oldw, oldh) }
            .onFailure { e ->
                Log.e("OverlayService", "GlassPanelLayout onSizeChanged failed", e)
                runCatching { onDrawError?.invoke() }
            }
    }

    private fun onSizeChangedInternal(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w == 0 || h == 0) return
        rebuildClipPath()
        // V8.4 不 recycle 旧位图：HWUI 显示列表/RuntimeShader 输入
        // 可能仍引用它，回收后下一帧原生崩溃（runCatching 拦不住）。
        // 只丢引用交 GC。球同理。
        proceduralBitmap = LiquidGlassRefraction.createProceduralBackdrop(w, h)
        topGradient = LinearGradient(
            0f, 0f, 0f, h * 0.35f,
            intArrayOf(
                ColorUtils.setAlphaComponent(Color.WHITE, 10),
                Color.TRANSPARENT
            ),
            floatArrayOf(0f, 1f), Shader.TileMode.CLAMP
        )
        rimGradient = LinearGradient(
            0f, 0f, w.toFloat(), h.toFloat(),
            intArrayOf(
                ColorUtils.setAlphaComponent(Color.WHITE, 225),
                ColorUtils.setAlphaComponent(Color.WHITE, 36),
                ColorUtils.setAlphaComponent(Color.WHITE, 130)
            ),
            floatArrayOf(0f, 0.5f, 1f), Shader.TileMode.CLAMP
        )
        bottomShadowGradient = LinearGradient(
            0f, h * 0.7f, 0f, h.toFloat(),
            intArrayOf(Color.TRANSPARENT, ColorUtils.setAlphaComponent(Color.BLACK, 31)),
            floatArrayOf(0f, 1f), Shader.TileMode.CLAMP
        )
        val radius = dpF(56f)
        touchLightGradient = RadialGradient(
            0f, 0f, radius,
            intArrayOf(
                ColorUtils.setAlphaComponent(Color.WHITE, 46),
                Color.TRANSPARENT
            ),
            floatArrayOf(0f, 1f), Shader.TileMode.CLAMP
        )
    }

    /** 内容之下：深墨蓝玻璃外壳（完整档 shader 折射模拟 / 简化档深底）。 */
    override fun onDraw(canvas: Canvas) {
        // V8.4 此前未包裹（shader/clipPath/位图绘制全在此）。
        val saved = canvas.saveCount
        runCatching { onDrawInternal(canvas) }.onFailure { e ->
            Log.e("OverlayService", "GlassPanelLayout onDraw failed", e)
            runCatching { canvas.restoreToCount(saved) }
            runCatching { onDrawError?.invoke() }
        }
    }

    private fun onDrawInternal(canvas: Canvas) {
        super.onDraw(canvas)
        if (width == 0 || height == 0) return
        if (glassModeEffective == 3 || glassAlphaScale <= 0.01f) return
        val settings = AppSettings.current
        val bitmap = proceduralBitmap
        rect.set(0f, 0f, width.toFloat(), height.toFloat())
        if (glassModeEffective == 1 && bitmap != null && refraction.isAvailable) {
            // 程序化深墨蓝背景喂同一 shader：边缘折射/色散模拟，
            // suppress 压深保底，拖动高光横移带动采样偏移。
            val drawn = refraction.drawGlass(
                canvas, rect, dpF(cornerRadiusDp),
                alpha = glassAlphaScale * 0.96f,
                params = GlassDrawParams(
                    refractionPx = dpF(settings.glassRefractionDp),
                    edgeBandPx = dpF(maxOf(settings.glassEdgeBandDp, 16f)),
                    blurPx = dpF(settings.glassBlurDp * 0.6f),
                    dispersionPx = dpF(settings.glassDispersionDp),
                    fillWhite = 0f, // V7.6 叠白洗灰，面板完整档不叠白
                    rimWidthPx = dpF(LiquidGlassTuning.RIM_WIDTH_DP),
                    rimStrength = glassRimStrength,
                    magnify = settings.glassMagnify,
                    saturation = 1.65f,
                    brightness = 0f,
                    suppress = 0.12f
                ),
                backdrop = bitmap,
                backdropOffsetPx = -highlightShiftPx * 0.5f,
                backdropOffsetYPx = 0f
            )
            if (drawn) return
            // shader 异常自动降简化（下方深底路径），不崩。
        }
        // 简化档 / shader 不可用：深墨蓝程序化底 + 色调叠层，无折射。
        canvas.save()
        canvas.clipPath(clipPath)
        if (bitmap != null) {
            fillPaint.shader = null
            fillPaint.alpha = (glassAlphaScale * 235f).toInt().coerceIn(0, 255)
            canvas.drawBitmap(bitmap, 0f, 0f, fillPaint)
            fillPaint.alpha = 255
        }
        if (glassTintOpacity > 0.001f) {
            // V7.6 色调叠冰蓝不叠主题黄铜（旧版整面板泛黄灰）。
            fillPaint.color = 0xFF9CC3FF.toInt()
            fillPaint.alpha =
                (glassTintOpacity * 255f * glassAlphaScale).toInt().coerceIn(0, 255)
            canvas.drawRect(rect, fillPaint)
        }
        canvas.restore()
    }

    override fun dispatchDraw(canvas: Canvas) {
        val saved = canvas.saveCount
        runCatching { dispatchDrawInternal(canvas) }.onFailure { e ->
            Log.e("OverlayService", "GlassPanelLayout dispatchDraw failed", e)
            runCatching { canvas.restoreToCount(saved) }
            runCatching { super.dispatchDraw(canvas) }
            runCatching { onDrawError?.invoke() }
        }
    }

    private fun dispatchDrawInternal(canvas: Canvas) {
        super.dispatchDraw(canvas)
        if (width == 0 || height == 0) return
        if (glassModeEffective == 3 || glassAlphaScale <= 0.01f) return
        val simplified = glassModeEffective == 2 || !refraction.isAvailable
        val settings = AppSettings.current
        canvas.save()
        canvas.clipPath(clipPath)
        // 顶部 35% 极柔反光（无硬斜光带、无椭圆高光斑）
        topPaint.shader = topGradient
        topPaint.alpha = (255f * glassAlphaScale).toInt().coerceIn(0, 255)
        canvas.drawRect(0f, 0f, width.toFloat(), height * 0.35f, topPaint)
        topPaint.shader = null
        // 底内阴影：底部 30% 渐暗托厚度
        topPaint.shader = bottomShadowGradient
        canvas.drawRect(0f, height * 0.7f, width.toFloat(), height.toFloat(), topPaint)
        topPaint.shader = null
        // 斜向扫光带（仅完整档拖动/展开时短暂扫过，非静态硬带）
        if (!simplified && sheenProgress in 0f..1f) {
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
            sheenPaint.alpha = (envelope * 36f * glassAlphaScale).toInt()
            canvas.drawPath(sheenPath, sheenPaint)
        }
        // 触点光
        if (touchLightAlpha > 0.01f && touchLightGradient != null) {
            val matrix = android.graphics.Matrix()
            matrix.setTranslate(touchLightX, touchLightY)
            touchLightGradient?.setLocalMatrix(matrix)
            fillPaint.shader = touchLightGradient
            fillPaint.alpha = (touchLightAlpha * glassAlphaScale * 255f)
                .toInt().coerceIn(0, 255)
            canvas.drawCircle(touchLightX, touchLightY, dpF(56f), fillPaint)
            fillPaint.shader = null
            fillPaint.alpha = 255
        }
        canvas.restore()
        // 角度高光边 + 内柔光 + 色散彩边（完整档；简化档无色散）
        val savedRimColor = rimPaint.color
        val savedRimWidth = rimPaint.strokeWidth
        val rimScale = glassAlphaScale * glassRimStrength
        rimPaint.shader = rimGradient
        rimPaint.strokeWidth = dpF(LiquidGlassTuning.RIM_WIDTH_DP)
        rimPaint.alpha = (255f * rimScale).toInt().coerceIn(0, 255)
        rect.set(dpF(0.6f), dpF(0.6f), width - dpF(0.6f), height - dpF(0.6f))
        canvas.drawRoundRect(rect, dpF(cornerRadiusDp), dpF(cornerRadiusDp), rimPaint)
        rimPaint.shader = null
        rimPaint.color = Color.WHITE
        rimPaint.strokeWidth = dpF(1.5f)
        for (i in 0..2) {
            val inset = dpF(2f + i * 2.5f)
            rimPaint.alpha = ((30 - i * 9) * rimScale).toInt().coerceIn(0, 255)
            rect.set(inset, inset, width - inset, height - inset)
            val r = dpF(cornerRadiusDp - (2f + i * 2.5f)).coerceAtLeast(0f)
            canvas.drawRoundRect(rect, r, r, rimPaint)
        }
        if (!simplified && settings.glassDispersionDp > 0.01f) {
            val dispPx = dpF(settings.glassDispersionDp).coerceAtMost(1.2f)
            rimPaint.strokeWidth = dispPx.coerceAtLeast(0.6f)
            rimPaint.color = 0xFFFF8A7A.toInt()
            rimPaint.alpha = (52f * rimScale).toInt().coerceIn(0, 255)
            rect.set(dpF(2.2f), dpF(2.2f), width - dpF(2.2f), height - dpF(2.2f))
            canvas.drawRoundRect(
                rect, dpF(cornerRadiusDp - 1.6f).coerceAtLeast(0f),
                dpF(cornerRadiusDp - 1.6f).coerceAtLeast(0f), rimPaint)
            rimPaint.color = 0xFF7AB8FF.toInt()
            rimPaint.alpha = (52f * rimScale).toInt().coerceIn(0, 255)
            val inset2 = dpF(2.2f) + dispPx * 1.6f
            rect.set(inset2, inset2, width - inset2, height - inset2)
            canvas.drawRoundRect(
                rect, dpF(cornerRadiusDp - 2.2f).coerceAtLeast(0f),
                dpF(cornerRadiusDp - 2.2f).coerceAtLeast(0f), rimPaint)
        }
        rimPaint.color = savedRimColor
        rimPaint.strokeWidth = savedRimWidth
        if (rimGlow > 0.01f) {
            rect.set(dpF(0.6f), dpF(0.6f), width - dpF(0.6f), height - dpF(0.6f))
            rimPaint.alpha = (rimGlow * 170f * glassAlphaScale).toInt()
            canvas.drawRoundRect(rect, dpF(cornerRadiusDp), dpF(cornerRadiusDp), rimPaint)
        }
    }

    override fun onDetachedFromWindow() {
        sheenAnimator?.cancel()
        sheenAnimator = null
        sheenProgress = -1f
        touchLightAnimator?.cancel()
        touchLightAnimator = null
        touchLightAlpha = 0f
        super.onDetachedFromWindow()
    }
}

/**
 * V7.2 完整玻璃悬浮球：深墨蓝玻璃球（完整档同一 shader 程序化
 * 背景折射/色散模拟 + 角度高光边 + 内柔光 + 底内阴影 +
 * 顶部极柔反光 + 触点光；简化档深底 + 高光边；关闭档纯色）。
 * 按压抬起弹簧/拖动速度拉伸由 OverlayService 驱动，状态环/
 * 状态点独立 View 保留。无椭圆卡通高光、无均匀白环。
 * 诚实区分：程序化背景模拟，非真折射（拿不到别的 App 像素）。
 */
class GlassBallLayout @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null, defStyleAttr: Int = 0
) : FrameLayout(context, attrs, defStyleAttr) {

    private val density = resources.displayMetrics.density
    private fun dpF(v: Float): Float = v * density

    private var shiftX = 0f
    private var shiftY = 0f
    private var dragStretchX = 1f
    private var dragStretchY = 1f
    private var sheenProgress = -1f
    private var sheenAnimator: ValueAnimator? = null
    private var stretchAnimator: ValueAnimator? = null
    private var touchLightAlpha = 0f
    private var touchLightAnimator: ValueAnimator? = null

    var glassModeEffective: Int = 1
        set(value) {
            if (field == value) return
            field = value
            if (value == 3) {
                sheenAnimator?.cancel()
                sheenProgress = -1f
                touchLightAnimator?.cancel()
                touchLightAlpha = 0f
                dragStretchX = 1f
                dragStretchY = 1f
            }
            invalidate()
        }

    var glassTintOpacity: Float = 0.07f
        set(value) {
            field = value.coerceIn(0f, 0.30f)
            invalidate()
        }

    var glassRimStrength: Float = 1.0f
        set(value) {
            field = value.coerceIn(0f, 2f)
            invalidate()
        }

    var rimColor: Int? = null
        set(value) {
            field = value
            invalidate()
        }

    private val refraction = LiquidGlassRefraction(density)
    private var proceduralBitmap: Bitmap? = null

    /** V8.4 绘制/尺寸异常回调（空壳球据此自移除保主进程）。 */
    var onDrawError: (() -> Unit)? = null
    private val clipPath = Path()
    private val sheenPath = Path()
    private val rect = RectF()
    private var topGradient: LinearGradient? = null
    private var rimGradient: LinearGradient? = null
    private var touchLightGradient: RadialGradient? = null
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val sheenPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL; color = Color.WHITE
    }
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = dpF(1.5f); color = Color.WHITE
    }

    /** 拖动时高光跟随方向偏移；松手传 (0,0) 回位。 */
    fun setGlassShift(x: Float, y: Float) {
        if (abs(shiftX - x) < 0.5f && abs(shiftY - y) < 0.5f) return
        shiftX = x; shiftY = y
        invalidate()
    }

    /** 拖动速度拉伸（内层形变，与按压抬起 view scale 叠加）。 */
    fun setDragStretch(scaleX: Float, scaleY: Float) {
        stretchAnimator?.cancel()
        if (abs(dragStretchX - scaleX) < 0.002f &&
            abs(dragStretchY - scaleY) < 0.002f) return
        dragStretchX = scaleX
        dragStretchY = scaleY
        invalidate()
    }

    /** 松手拉伸弹簧回 1.0 带过冲（刚度/阻尼读玻璃设置）。 */
    fun releaseDragStretch() {
        if (abs(dragStretchX - 1f) < 0.002f && abs(dragStretchY - 1f) < 0.002f) {
            dragStretchX = 1f
            dragStretchY = 1f
            return
        }
        stretchAnimator?.cancel()
        val fromX = dragStretchX
        val fromY = dragStretchY
        stretchAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 340
            interpolator = OvershootInterpolator(1.8f)
            addUpdateListener {
                val t = it.animatedValue as Float
                dragStretchX = fromX + (1f - fromX) * t
                dragStretchY = fromY + (1f - fromY) * t
                invalidate()
            }
            start()
        }
    }

    /** 按压触点光（球心径向，120ms 入 / 350ms 出）。 */
    fun setTouchLight(active: Boolean) {
        if (glassModeEffective == 3) return
        val target = if (active) 1f else 0f
        if (abs(touchLightAlpha - target) < 0.01f) return
        touchLightAnimator?.cancel()
        touchLightAnimator = ValueAnimator.ofFloat(touchLightAlpha, target).apply {
            duration = if (active) 120L else 350L
            addUpdateListener {
                touchLightAlpha = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    /** V7.3：取消斜向扫光——松手硬玻璃划痕来源，不再播。 */
    fun startSheen() {
        sheenAnimator?.cancel()
        sheenProgress = -1f
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        runCatching { onSizeChangedInternal(w, h, oldw, oldh) }
            .onFailure { e ->
                Log.e("OverlayService", "GlassBallLayout onSizeChanged failed", e)
                runCatching { onDrawError?.invoke() }
            }
    }

    private fun onSizeChangedInternal(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w == 0 || h == 0) return
        rect.set(0f, 0f, w.toFloat(), h.toFloat())
        clipPath.reset()
        clipPath.addOval(rect, Path.Direction.CW)
        proceduralBitmap = LiquidGlassRefraction.createProceduralBackdrop(w, h)
        topGradient = LinearGradient(
            0f, 0f, 0f, h * 0.35f,
            intArrayOf(ColorUtils.setAlphaComponent(Color.WHITE, 22), Color.TRANSPARENT),
            floatArrayOf(0f, 1f), Shader.TileMode.CLAMP
        )
        rimGradient = LinearGradient(
            0f, 0f, w.toFloat(), h.toFloat(),
            intArrayOf(
                ColorUtils.setAlphaComponent(Color.WHITE, 217),
                ColorUtils.setAlphaComponent(Color.WHITE, 20),
                ColorUtils.setAlphaComponent(Color.WHITE, 115)
            ),
            floatArrayOf(0f, 0.5f, 1f), Shader.TileMode.CLAMP
        )
        touchLightGradient = RadialGradient(
            w / 2f, h / 2f, w * 0.55f,
            intArrayOf(ColorUtils.setAlphaComponent(Color.WHITE, 46), Color.TRANSPARENT),
            floatArrayOf(0f, 1f), Shader.TileMode.CLAMP
        )
    }

    /** A 字之下：深墨蓝玻璃球体（完整档 shader / 简化档深底）。 */
    override fun onDraw(canvas: Canvas) {
        val saved = canvas.saveCount
        runCatching { onDrawInternal(canvas) }.onFailure { e ->
            Log.e("OverlayService", "GlassBallLayout onDraw failed", e)
            runCatching { canvas.restoreToCount(saved) }
            runCatching { onDrawError?.invoke() }
        }
    }

    private fun onDrawInternal(canvas: Canvas) {
        super.onDraw(canvas)
        if (width == 0 || height == 0 || glassModeEffective == 3) return
        val settings = AppSettings.current
        val bitmap = proceduralBitmap ?: return
        canvas.save()
        canvas.scale(dragStretchX, dragStretchY, width / 2f, height / 2f)
        rect.set(0f, 0f, width.toFloat(), height.toFloat())
        var drawn = false
        if (glassModeEffective == 1 && refraction.isAvailable) {
            drawn = refraction.drawGlass(
                canvas, rect, width / 2f,
                alpha = 0.96f,
                params = GlassDrawParams(
                    refractionPx = dpF(settings.glassRefractionDp * 1.5f),
                    edgeBandPx = dpF(maxOf(settings.glassEdgeBandDp, 20f))
                        .coerceAtMost(width / 2f),
                    blurPx = dpF((settings.glassBlurDp * 0.2f).coerceIn(0f, 2f)),
                    dispersionPx = dpF(settings.glassDispersionDp * 1.5f),
                    fillWhite = 0.10f,
                    rimWidthPx = dpF(LiquidGlassTuning.LENS_RIM_WIDTH_DP),
                    rimStrength = glassRimStrength * 1.25f,
                    magnify = settings.glassMagnify,
                    saturation = 1.25f,
                    brightness = 0f,
                    suppress = 0.35f
                ),
                backdrop = bitmap,
                backdropOffsetPx = -shiftX,
                backdropOffsetYPx = -shiftY
            )
        }
        if (!drawn) {
            canvas.save()
            canvas.clipPath(clipPath)
            fillPaint.shader = null
            fillPaint.alpha = 235
            canvas.drawBitmap(bitmap, 0f, 0f, fillPaint)
            fillPaint.alpha = 255
            if (glassTintOpacity > 0.001f) {
                fillPaint.color = rimColor
                    ?: ContextCompat.getColor(context, R.color.accent)
                fillPaint.alpha = (glassTintOpacity * 255f).toInt().coerceIn(0, 255)
                canvas.drawRect(rect, fillPaint)
                fillPaint.alpha = 255
            }
            canvas.restore()
        }
        canvas.restore()
    }

    override fun dispatchDraw(canvas: Canvas) {
        val saved = canvas.saveCount
        runCatching { dispatchDrawInternal(canvas) }.onFailure { e ->
            Log.e("OverlayService", "GlassBallLayout dispatchDraw failed", e)
            runCatching { canvas.restoreToCount(saved) }
            runCatching { super.dispatchDraw(canvas) }
            runCatching { onDrawError?.invoke() }
        }
    }

    private fun dispatchDrawInternal(canvas: Canvas) {
        canvas.save()
        canvas.scale(dragStretchX, dragStretchY, width / 2f, height / 2f)
        super.dispatchDraw(canvas)
        if (width == 0 || height == 0 || glassModeEffective == 3) {
            canvas.restore()
            return
        }
        val simplified = glassModeEffective == 2 || !refraction.isAvailable
        val settings = AppSettings.current
        canvas.save()
        canvas.clipPath(clipPath)
        // 顶部极柔反光（无椭圆高光斑/月牙）
        fillPaint.shader = topGradient
        fillPaint.alpha = 255
        canvas.drawRect(0f, 0f, width.toFloat(), height * 0.35f, fillPaint)
        fillPaint.shader = null
        // 扫光带（仅完整档短暂扫过）
        if (!simplified && sheenProgress in 0f..1f) {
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
            sheenPaint.alpha = (envelope * 56f).toInt()
            canvas.drawPath(sheenPath, sheenPaint)
        }
        // 触点光
        if (touchLightAlpha > 0.01f && touchLightGradient != null) {
            fillPaint.shader = touchLightGradient
            fillPaint.alpha = (touchLightAlpha * 255f).toInt().coerceIn(0, 255)
            canvas.drawCircle(width / 2f, height / 2f, width * 0.55f, fillPaint)
            fillPaint.shader = null
            fillPaint.alpha = 255
        }
        canvas.restore()
        // 角度高光边 + 内柔光 + 色散弧（红外蓝内，完整档）
        rimPaint.shader = rimGradient
        rimPaint.strokeWidth = dpF(LiquidGlassTuning.LENS_RIM_WIDTH_DP)
        rimPaint.alpha = (255f * glassRimStrength).toInt().coerceIn(0, 255)
        rect.set(dpF(0.75f), dpF(0.75f), width - dpF(0.75f), height - dpF(0.75f))
        canvas.drawOval(rect, rimPaint)
        rimPaint.shader = null
        rimPaint.color = Color.WHITE
        rimPaint.strokeWidth = dpF(1.5f)
        for (i in 0..1) {
            val inset = dpF(2.5f + i * 2.5f)
            rimPaint.alpha = ((34 - i * 12) * glassRimStrength).toInt().coerceIn(0, 255)
            rect.set(inset, inset, width - inset, height - inset)
            canvas.drawOval(rect, rimPaint)
        }
        if (!simplified && settings.glassDispersionDp > 0.01f) {
            val dispPx = dpF(settings.glassDispersionDp * 1.5f).coerceAtMost(1.2f)
            rimPaint.strokeWidth = dispPx.coerceAtLeast(0.6f)
            rimPaint.color = 0xFFFF8A7A.toInt()
            rimPaint.alpha = (64f * glassRimStrength).toInt().coerceIn(0, 255)
            rect.set(dpF(2.2f), dpF(2.2f), width - dpF(2.2f), height - dpF(2.2f))
            canvas.drawArc(rect, 120f, 150f, false, rimPaint)
            rimPaint.color = 0xFF7AB8FF.toInt()
            rimPaint.alpha = (64f * glassRimStrength).toInt().coerceIn(0, 255)
            val inset2 = dpF(2.2f) + dispPx * 1.6f
            rect.set(inset2, inset2, width - inset2, height - inset2)
            canvas.drawArc(rect, -30f, 150f, false, rimPaint)
        }
        // 底部焦散亮弧（主题色，状态感保留）
        rimPaint.color = rimColor ?: Color.WHITE
        rimPaint.strokeWidth = dpF(1.25f)
        rimPaint.alpha = (110f * glassRimStrength).toInt().coerceIn(0, 255)
        rect.set(dpF(3f), dpF(3f), width - dpF(3f), height - dpF(3f))
        canvas.drawArc(rect, 35f, 110f, false, rimPaint)
        rimPaint.color = Color.WHITE
        canvas.restore()
    }

    override fun onDetachedFromWindow() {
        sheenAnimator?.cancel()
        sheenAnimator = null
        sheenProgress = -1f
        stretchAnimator?.cancel()
        stretchAnimator = null
        touchLightAnimator?.cancel()
        touchLightAnimator = null
        touchLightAlpha = 0f
        super.onDetachedFromWindow()
    }
}

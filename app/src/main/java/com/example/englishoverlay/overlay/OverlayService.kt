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
import android.text.method.ScrollingMovementMethod
import android.util.Log
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.Button
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import com.example.englishoverlay.R
import com.example.englishoverlay.common.AiStatus
import com.example.englishoverlay.common.AppState
import com.example.englishoverlay.memory.MemoryRepository
import com.example.englishoverlay.ocr.ScreenCaptureService
import com.example.englishoverlay.speech.SpeechHub
import com.example.englishoverlay.translation.TranslationService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.min

/**
 * 悬浮球 + 展开面板。
 *
 * 记忆模式状态机（严格按 SPEC）：
 * - 普通：[开始记忆 / 朗读(暂停/继续) / 收起 / 关闭]
 * - 记忆中：[结束记忆 / 朗读并记忆 / 收起 / 关闭]
 * 进入记忆后朗读按钮立即变「朗读并记忆」；只有点它才保存到当前 session，
 * AI 未完成时先存 PENDING；结束记忆关闭 session。开始/结束记忆本身不保存任何内容。
 *
 * [isPanelVisible] 供 ScreenCaptureService 参考：面板展开时暂停 OCR，
 * 避免把面板上的英文识别回去；收起为无文字悬浮球后恢复识别。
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
    private var tvExplain: TextView? = null
    private var btnPlay: Button? = null
    private var btnMemory: Button? = null
    private var btnCollapse: Button? = null
    private var btnClose: Button? = null
    private var btnExplain: Button? = null

    // 悬浮球控件
    private var ballCore: View? = null
    private var ringInner: View? = null
    private var ringOuter: View? = null

    private var panelBorder: RgbBorderDrawable? = null
    private var rgbAnimator: ValueAnimator? = null
    private var scanAnimator: ValueAnimator? = null
    private var snapAnimator: ValueAnimator? = null
    private var successRestore: Runnable? = null

    /** 记忆 session 的串行操作链（开始/结束/保存排队执行，避免竞态）。 */
    private var memoryJob: Job? = null
    private var explainJob: Job? = null
    private var closing = false

    /** 防重复保存：同一文本 2 秒内只存一次（朗读照常）。 */
    private var lastSavedText: String? = null
    private var lastSavedAtMs = 0L

    /** 首次 segments 发射不闪绿（那是旧状态回放，不是新识别成功）。 */
    private var firstSegmentsEmission = true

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
                p.y = p.y.coerceIn(0, (screenHeight() - dp(200)).coerceAtLeast(0))
                safeUpdateLayout(view, p)
            }
        }
    }

    override fun onDestroy() {
        isPanelVisible = false
        explainJob?.cancel()
        scanAnimator?.cancel()
        rgbAnimator?.cancel()
        snapAnimator?.cancel()
        successRestore?.let { mainHandler.removeCallbacks(it) }
        runCatching { SpeechHub.manager.stop() }
        ballView?.let { runCatching { windowManager.removeView(it) } }
        panelView?.let { runCatching { windowManager.removeView(it) } }
        ballView = null
        panelView = null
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
        ballCore?.background = ballCoreDrawable(success = false)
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
        attachDrag(view, params, onClick = { expandPanel() }, snapToEdge = true)
        ballView = view
        ballParams = params
        windowManager.addView(view, params)
    }

    private fun createPanel() {
        val view = LayoutInflater.from(this).inflate(R.layout.layout_overlay_panel, null)
        tvEnglish = view.findViewById(R.id.tvEnglish)
        tvTranslation = view.findViewById(R.id.tvTranslation)
        tvAiStatus = view.findViewById(R.id.tvAiStatus)
        tvExplain = view.findViewById(R.id.tvExplain)
        btnPlay = view.findViewById(R.id.btnPlay)
        btnMemory = view.findViewById(R.id.btnMemory)
        btnCollapse = view.findViewById(R.id.btnCollapse)
        btnClose = view.findViewById(R.id.btnClose)
        btnExplain = view.findViewById(R.id.btnExplain)

        panelBorder = RgbBorderDrawable(cornerRadiusPx = dp(20).toFloat(), strokePx = dp(2).toFloat())
        view.background = panelBorder
        view.findViewById<TextView>(R.id.tvAiStatus).background =
            roundedDrawable(Color.parseColor("#26314A"), dp(12))

        listOf(tvEnglish, tvTranslation, tvExplain).forEach { tv ->
            tv?.movementMethod = ScrollingMovementMethod()
            tv?.isVerticalScrollBarEnabled = true
        }
        // 点英文文本触发讲解（与 btnExplain 相同行为）。
        tvEnglish?.setOnClickListener { explainCurrent() }

        btnPlay?.setOnClickListener { onPlayClicked() }
        btnMemory?.setOnClickListener { onMemoryClicked() }
        btnCollapse?.setOnClickListener { collapsePanel() }
        btnClose?.setOnClickListener { closeOverlay() }
        btnExplain?.setOnClickListener { explainCurrent() }
        listOf(btnPlay, btnMemory, btnCollapse, btnClose, btnExplain).forEach { btn ->
            btn?.let {
                it.background = roundedDrawable(buttonColor(it.id), dp(14))
                attachElastic(it)
            }
        }
        refreshPlayButton()
        refreshMemoryButton()

        val params = baseParams(panelWidth(), WindowManager.LayoutParams.WRAP_CONTENT).apply {
            x = ((screenWidth() - panelWidth()) / 2).coerceAtLeast(0)
            y = dp(110)
        }
        // 拖标题栏移动面板。
        attachDrag(view.findViewById(R.id.panelHeader), params, onClick = null, snapToEdge = false) {
            panelView?.let { safeUpdateLayout(it, params) }
        }
        view.visibility = View.GONE
        panelView = view
        panelParams = params
        windowManager.addView(view, params)
    }

    private fun buttonColor(id: Int): Int = when (id) {
        R.id.btnPlay -> Color.parseColor("#0EA5E9")
        R.id.btnExplain -> Color.parseColor("#7C3AED")
        R.id.btnMemory -> Color.parseColor("#164E63")
        R.id.btnClose -> Color.parseColor("#3B1D2A")
        else -> Color.parseColor("#26314A")
    }

    // ---------------- 状态观察 ----------------

    private fun observeState() {
        scope.launch {
            AppState.segments.distinctUntilChanged().collect { segments ->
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
            AppState.aiStatus.collect { status ->
                tvAiStatus?.text = aiStatusText(status)
            }
        }
        scope.launch {
            AppState.memoryMode.collect {
                refreshMemoryButton()
                refreshPlayButton()
            }
        }
        scope.launch {
            AppState.isScanning.distinctUntilChanged().collect { scanning ->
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
        val segments = AppState.segments.value
        val corrected = AppState.correctedText.value
        tvEnglish?.text = when {
            corrected.isNotBlank() -> corrected
            segments.isNotEmpty() -> segments.joinToString("\n")
            else -> "等待识别英文…"
        }
        val translation = AppState.translationText.value
        tvTranslation?.text = if (translation.isNotBlank()) translation else "暂无翻译"
    }

    /** 当前可朗读/可保存的英文：优先 AI 纠错文本，否则分段拼接。 */
    private fun currentEnglishText(): String {
        val corrected = AppState.correctedText.value.trim()
        if (corrected.isNotEmpty()) return corrected
        return AppState.segments.value.joinToString(" ").trim()
    }

    // ---------------- 按钮行为 ----------------

    private fun onPlayClicked() {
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

    /** 记忆模式下唯一的保存入口：朗读 + 保存到当前 session。 */
    private fun speakAndRemember() {
        val text = currentEnglishText()
        if (text.isEmpty()) {
            toast("暂无可记忆内容，先对准英文等待识别")
            return
        }
        // 先朗读（不被写库阻塞），再异步保存。
        SpeechHub.manager.speak(text)

        val now = SystemClock.elapsedRealtime()
        if (text == lastSavedText && now - lastSavedAtMs < SAVE_DEDUPE_MS) return
        lastSavedText = text
        lastSavedAtMs = now

        val original = AppState.segments.value.joinToString(" ").ifBlank { text }
        val corrected = AppState.correctedText.value
        val translation = AppState.translationText.value
        val aiDone = AppState.aiStatus.value == AiStatus.DONE
        enqueueMemoryOp {
            val sessionId = ensureSession()
            MemoryRepository.addItem(
                sessionId = sessionId,
                original = original,
                corrected = corrected,
                translation = translation,
                aiProcessed = aiDone,
                // AI 未完成先存 PENDING，之后可由记忆库补处理。
                status = if (aiDone) STATUS_DONE else STATUS_PENDING
            )
            toast("已保存到记忆")
        }
    }

    private fun onMemoryClicked() {
        if (AppState.memoryMode.value) endMemory() else startMemory()
    }

    private fun startMemory() {
        // 立即切换 UI（朗读按钮马上变「朗读并记忆」），session 异步创建。
        AppState.memoryMode.value = true
        enqueueMemoryOp {
            val id = MemoryRepository.startSession()
            AppState.currentSessionId.value = id
            toast("记忆模式已开始，点「朗读并记忆」保存")
        }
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

    private fun explainCurrent() {
        val sentence = currentSentence()
        if (sentence.isEmpty()) {
            toast("暂无可讲解内容，先对准英文等待识别")
            return
        }
        explainJob?.cancel()
        tvExplain?.visibility = View.VISIBLE
        tvExplain?.text = "正在讲解…"
        explainJob = scope.launch {
            try {
                val result = TranslationService.explainSentence(sentence)
                tvExplain?.text = result.ifBlank { "暂无讲解结果" }
                tvExplain?.scrollTo(0, 0)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "explainSentence failed", e)
                tvExplain?.text = "讲解失败：${e.message}"
            }
        }
    }

    /** 当前句：纠错/分段文本的第一句。 */
    private fun currentSentence(): String {
        val text = currentEnglishText()
        if (text.isEmpty()) return ""
        return text.split(Regex("(?<=[.!?])\\s+")).firstOrNull()?.trim().orEmpty()
            .ifEmpty { text }
    }

    /** 关闭：结束记忆（如在记忆中）、停止朗读与屏幕识别、移除悬浮窗。 */
    private fun closeOverlay() {
        if (closing) return
        closing = true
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
            runCatching { SpeechHub.manager.stop() }
            ScreenCaptureService.stop(this@OverlayService)
            stopSelf()
        }
    }

    // ---------------- 按钮文案/图标 ----------------

    private fun refreshMemoryButton() {
        val memory = AppState.memoryMode.value
        btnMemory?.text = if (memory) "结束记忆" else "开始记忆"
        btnMemory?.background = roundedDrawable(
            Color.parseColor(if (memory) "#B45309" else "#164E63"), dp(14)
        )
        btnMemory?.setTextColor(Color.parseColor(if (memory) "#FDE68A" else "#A5F3FC"))
    }

    private fun refreshPlayButton() {
        val btn = btnPlay ?: return
        val speech = runCatching { SpeechHub.manager }.getOrNull()
        val speaking = speech?.isSpeaking?.value == true
        val paused = speech?.isPaused?.value == true
        when {
            AppState.memoryMode.value -> {
                // 记忆中恒为「朗读并记忆」，点击即朗读+保存（状态机要求）。
                btn.text = "朗读并记忆"
                btn.background = roundedDrawable(Color.parseColor("#059669"), dp(14))
                setPlayIcon(btn, pause = false)
            }
            speaking -> {
                btn.text = "暂停"
                btn.background = roundedDrawable(Color.parseColor("#0EA5E9"), dp(14))
                setPlayIcon(btn, pause = true)
            }
            paused -> {
                btn.text = "继续"
                btn.background = roundedDrawable(Color.parseColor("#0EA5E9"), dp(14))
                setPlayIcon(btn, pause = false)
            }
            else -> {
                btn.text = "朗读"
                btn.background = roundedDrawable(Color.parseColor("#0EA5E9"), dp(14))
                setPlayIcon(btn, pause = false)
            }
        }
    }

    private fun setPlayIcon(btn: Button, pause: Boolean) {
        val icon = PlayPauseDrawable(dp(18), pause)
        btn.setCompoundDrawablesWithIntrinsicBounds(icon, null, null, null)
        btn.compoundDrawablePadding = dp(8)
    }

    // ---------------- 展开/收起动画 ----------------

    private fun expandPanel() {
        val panel = panelView ?: return
        val ball = ballView ?: return
        if (isPanelVisible) return
        isPanelVisible = true // 先标记，OCR 立即暂停，避免识别到面板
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
            .setInterpolator(OvershootInterpolator(1.1f))
            .start()
        ball.animate().alpha(0f).scaleX(0.6f).scaleY(0.6f)
            .setDuration(160)
            .withEndAction { ball.visibility = View.GONE }
            .start()
        startRgbAnimation()
    }

    private fun collapsePanel() {
        val panel = panelView ?: return
        val ball = ballView ?: return
        if (!isPanelVisible) return
        panel.animate().cancel()
        ball.animate().cancel()
        panel.animate().alpha(0f).scaleX(0.85f).scaleY(0.85f)
            .setDuration(200)
            .setInterpolator(DecelerateInterpolator())
            .withEndAction {
                panel.visibility = View.GONE
                // 动画结束面板真正消失后才恢复 OCR，避免最后一帧识别到面板。
                isPanelVisible = false
                stopRgbAnimation()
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
        core.background = ballCoreDrawable(success = true)
        core.animate().cancel()
        core.scaleX = 1f
        core.scaleY = 1f
        core.animate().scaleX(1.18f).scaleY(1.18f).setDuration(140)
            .withEndAction {
                core.animate().scaleX(1f).scaleY(1f).setDuration(220)
                    .setInterpolator(OvershootInterpolator(2f)).start()
            }
            .start()
        val restore = Runnable { core.background = ballCoreDrawable(success = false) }
        successRestore = restore
        mainHandler.postDelayed(restore, 700)
    }

    /** 面板 RGB 边框缓慢流动（仅面板可见时运行，省电）。 */
    private fun startRgbAnimation() {
        if (rgbAnimator?.isRunning == true) return
        rgbAnimator = ValueAnimator.ofFloat(0f, 360f).apply {
            duration = 6000
            repeatCount = ValueAnimator.INFINITE
            addUpdateListener { anim ->
                panelBorder?.phase = anim.animatedValue as Float
                panelView?.invalidate()
            }
            start()
        }
    }

    private fun stopRgbAnimation() {
        rgbAnimator?.cancel()
        rgbAnimator = null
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
        snapToEdge: Boolean,
        onMoved: (() -> Unit)? = null
    ) {
        var downRawX = 0f
        var downRawY = 0f
        var startX = 0
        var startY = 0
        var dragging = false
        handle.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    snapAnimator?.cancel()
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
                    if (!dragging && abs(dx) + abs(dy) > dp(8)) dragging = true
                    if (dragging) {
                        params.x = (startX + dx).toInt()
                            .coerceIn(0, (screenWidth() - dp(48)).coerceAtLeast(0))
                        params.y = (startY + dy).toInt()
                            .coerceIn(0, (screenHeight() - dp(48)).coerceAtLeast(0))
                        if (onMoved != null) onMoved() else safeUpdateLayout(view, params)
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (!dragging && event.actionMasked == MotionEvent.ACTION_UP) {
                        onClick?.invoke()
                    } else if (dragging && snapToEdge) {
                        snapBallToEdge(view, params)
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun snapBallToEdge(view: View, params: WindowManager.LayoutParams) {
        val targetX = if (params.x + view.width / 2 < screenWidth() / 2) {
            0
        } else {
            (screenWidth() - view.width).coerceAtLeast(0)
        }
        snapAnimator?.cancel()
        snapAnimator = ValueAnimator.ofInt(params.x, targetX).apply {
            duration = 220
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                params.x = anim.animatedValue as Int
                safeUpdateLayout(view, params)
            }
            start()
        }
    }

    /** 按钮按下缩小、松开弹性回弹（不消费事件，点击照常触发）。 */
    private fun attachElastic(button: Button) {
        button.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN ->
                    view.animate().scaleX(0.93f).scaleY(0.93f).setDuration(90).start()
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                    view.animate().scaleX(1f).scaleY(1f).setDuration(280)
                        .setInterpolator(OvershootInterpolator(3f)).start()
            }
            false
        }
    }

    // ---------------- drawable 工厂 ----------------

    private fun roundedDrawable(color: Int, radiusPx: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusPx.toFloat()
            setColor(color)
        }

    private fun ballCoreDrawable(success: Boolean): GradientDrawable =
        GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            if (success) {
                intArrayOf(Color.parseColor("#34D399"), Color.parseColor("#059669"))
            } else {
                intArrayOf(
                    Color.parseColor("#22D3EE"),
                    Color.parseColor("#0EA5E9"),
                    Color.parseColor("#8B5CF6")
                )
            }
        ).apply {
            shape = GradientDrawable.OVAL
            setStroke(dp(2), Color.argb(160, 255, 255, 255))
        }

    private fun ringDrawable(): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(Color.TRANSPARENT)
        setStroke(dp(2), Color.parseColor("#22D3EE"))
    }

    // ---------------- 工具 ----------------

    private fun safeUpdateLayout(view: View, params: WindowManager.LayoutParams) {
        runCatching { windowManager.updateViewLayout(view, params) }
            .onFailure { Log.w(TAG, "updateViewLayout failed", it) }
    }

    private fun panelWidth(): Int = min(dp(420), screenWidth() - dp(24)).coerceAtLeast(dp(280))

    private fun screenWidth(): Int = resources.displayMetrics.widthPixels

    private fun screenHeight(): Int = resources.displayMetrics.heightPixels

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    private fun toast(message: String) {
        mainHandler.post { Toast.makeText(this, message, Toast.LENGTH_SHORT).show() }
    }

    companion object {
        private const val TAG = "OverlayService"
        private const val SAVE_DEDUPE_MS = 2000L

        // MemoryItem.status 取值（见 SPEC memory 包），用字面量避免对实体类的耦合。
        private const val STATUS_PENDING = "PENDING"
        private const val STATUS_DONE = "DONE"

        /** 面板是否展开。ScreenCaptureService 据此暂停 OCR，避免识别到面板自身。 */
        @Volatile
        var isPanelVisible: Boolean = false
            private set

        fun start(ctx: Context) {
            runCatching { ctx.startService(Intent(ctx, OverlayService::class.java)) }
                .onFailure { Log.e(TAG, "start OverlayService failed", it) }
        }

        fun stop(ctx: Context) {
            ctx.stopService(Intent(ctx, OverlayService::class.java))
        }
    }
}

/** 深色填充 + RGB 渐变描边的圆角矩形背景，[phase] 为色相旋转角（度）。 */
private class RgbBorderDrawable(
    private val cornerRadiusPx: Float,
    private val strokePx: Float
) : Drawable() {

    var phase: Float = 0f

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#F2111826")
        style = Paint.Style.FILL
    }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = strokePx
    }

    override fun draw(canvas: Canvas) {
        val b = bounds
        val rect = RectF(
            b.left + strokePx / 2, b.top + strokePx / 2,
            b.right - strokePx / 2, b.bottom - strokePx / 2
        )
        canvas.drawRoundRect(rect, cornerRadiusPx, cornerRadiusPx, fillPaint)
        val colors = intArrayOf(
            hsv(190f + phase), hsv(260f + phase), hsv(320f + phase), hsv(190f + phase)
        )
        strokePaint.shader = LinearGradient(
            b.left.toFloat(), b.top.toFloat(), b.right.toFloat(), b.bottom.toFloat(),
            colors, null, Shader.TileMode.CLAMP
        )
        canvas.drawRoundRect(rect, cornerRadiusPx, cornerRadiusPx, strokePaint)
    }

    private fun hsv(hue: Float): Int =
        Color.HSVToColor(floatArrayOf(((hue % 360f) + 360f) % 360f, 0.75f, 0.95f))

    override fun setAlpha(alpha: Int) {
        fillPaint.alpha = alpha
        strokePaint.alpha = alpha
    }

    override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) {
        fillPaint.colorFilter = colorFilter
        strokePaint.colorFilter = colorFilter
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

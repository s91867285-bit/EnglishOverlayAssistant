package com.example.englishoverlay.app

import android.Manifest
import android.app.Activity
import android.app.StatusBarManager
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.PowerManager
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.widget.ScrollView
import android.widget.SeekBar
import androidx.recyclerview.widget.RecyclerView
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Typeface
import android.view.animation.LinearInterpolator
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.Icon
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.Editable
import android.util.Log
import android.text.SpannableString
import android.text.TextWatcher
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.ViewGroup
import android.view.animation.PathInterpolator
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import com.example.englishoverlay.R
import com.example.englishoverlay.ai.AIService
import com.example.englishoverlay.common.AppSettings
import com.example.englishoverlay.common.AppState
import com.example.englishoverlay.common.ThemeAccent
import com.example.englishoverlay.common.HighRefresh
import com.example.englishoverlay.common.applyPressFeedback
import com.example.englishoverlay.common.GlassCapsuleBar
import com.example.englishoverlay.memory.MemoryLibraryController
import com.example.englishoverlay.memory.MemoryRepository
import com.example.englishoverlay.ocr.ScreenCaptureService
import com.example.englishoverlay.overlay.OverlayService
import com.example.englishoverlay.overlay.OverlayTileService
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.snackbar.Snackbar
import java.util.Calendar
import java.util.function.Consumer
import com.example.englishoverlay.settings.AiSettingsController
import com.example.englishoverlay.settings.SettingsPageController
import com.example.englishoverlay.translation.TranslationService
import com.example.englishoverlay.speech.SpeechHub
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/**
 * V6.5 主控氛围插图可调常量（文件顶部，便于对比调整）。
 * 透明度越低越沉入背景；遮罩强度由 bg_main_art_fade/side_fade 渐变承担，
 * 此值同步缩放图片 alpha；高度为屏幕高度占比；动画默认关闭。
 */
private object HomeArtConfig {
    const val IMAGE_ALPHA = 0.70f          // 图片透明度（降亮约 30%）
    const val MASK_STRENGTH = 0.82f        // 遮罩强度参考值（渐变 drawable 同步调）
    const val HEIGHT_FRACTION = 0.27f      // 高度占屏幕 27%
    const val DUOTONE_ENABLED = true       // 深蓝/琥珀双色调
    const val BREATHING_ENABLED = false    // 呼吸缩放（默认关）
    const val PARALLAX_ENABLED = false     // 滚动视差（默认关）
    const val RUNNING_GLOW_ENABLED = true  // 运行后琥珀光晕
    val DAILY_PHRASES = arrayOf(
        "Small steps every day.",
        "Read it, say it, remember it.",
        "One sentence at a time.",
        "Practice makes progress.",
        "Words become yours by use.",
        "Listen first, then speak.",
        "Today's word is tomorrow's fluency."
    )
}

class MainActivity : AppCompatActivity() {

    private lateinit var tvMainStatus: TextView
    private var usageExpanded = true
    private var memorySessionCount: Int? = null
    private var memoryItemCount: Int? = null
    private var windowBottomInset = 0

    // ---- 底部玻璃胶囊导航：0主控 1记忆库 2工具 3AI设置 4说明 5设置 ----
    private var currentPage = PAGE_HOME
    private var memoryController: MemoryLibraryController? = null
    private var aiController: AiSettingsController? = null
    private var settingsController: SettingsPageController? = null

    // ---- V5.7 滑动实时切页：视图/颜色缓存，切页路径零 findViewById/零分配 ----
    private lateinit var navCapsule: GlassCapsuleBar
    private lateinit var pageViews: Array<View>
    private lateinit var navIcons: Array<ImageView>
    private lateinit var navLabels: Array<TextView>
    private lateinit var navItems: Array<View>
    private var navAccentColor = 0
    private var navIdleColor = 0
    private var navColoredIndex = -1

    /**
     * 滑动 scrub 开始前的页面（滑出松手回退目标）；-1 表示不在
     * 滑动/收尾中。松手确认/回退后保留到收尾完成才清零，
     * 期间页面由透镜弹簧 scrub 驱动，showPage 只确认不重复过渡。
     */
    private var dragStartPage = -1

    /** scrub 收尾目标段（松手确认/回退后）；-1 表示未在收尾。 */
    private var scrubSettleTarget = -1

    /** 收尾起始连续位置：收尾 scrub 钳制在起始与目标之间，弹簧过冲不闪到下一页。 */
    private var scrubSettleFromPos = 0f

    /** 上一帧 scrub 连续位置（方向判定/收尾起始用）。 */
    private var lastScrubPos = 0f

    /** 上一帧 scrub 涉及的页对（变化时才做页对切换/取消动画，帧内零分配）。 */
    private var lastScrubLow = -1
    private var lastScrubHigh = -1

    /** 页面过渡位移基准（px，setup 时缓存，scrub 帧不查资源）。 */
    private var pageShiftPx = 0f

    /**
     * V5.9 页面过渡代次：每次新切页/滑动预览/销毁都递增，旧动画的
     * endAction 凭代次判断是否已过期，过期回调绝不隐藏/改写新页面。
     * 快速乱序点按时最后一次为准立即生效，旧过渡被打断接管。
     */
    private var pageTransitionGeneration = 0
    private var creatingMemoryPage = false
    private var creatingAiPage = false

    // ---- V7.0 背景快照 / 自适应亮度 ----
    /** 0.5x 降采样背景位图（采样区一半，复用；尺寸变化重建）。 */
    private var backdropHalfBitmap: Bitmap? = null
    /** V8.7 全分辨率采样中间位图：先全尺寸绘页面再双线性缩到
     *  0.5x（面积平均），杜绝单步 0.5x 缩放绘制的稀疏抽样混叠
     *  把粗笔画文字锐利印进胶囊（印字回归）。 */
    private var backdropFullBitmap: Bitmap? = null
    private val backdropFullCanvas = Canvas()

    /** 最近一次采样区（胶囊坐标系，可含负余量）原点，亮度采样映射用。 */
    private var backdropCaptureLeft = 0f
    private var backdropCaptureTop = 0f
    private val backdropHalfCanvas = Canvas()
    private val backdropUpscalePaint = Paint(Paint.FILTER_BITMAP_FLAG)

    /** 背景内容版本：切页/滚动/主题/数据变化时递增，亮度采样据此判断是否需重算。 */
    private var backdropContentVersion = 0
    private var backdropSampledVersion = -1
    private var lastBackdropMarkMs = 0L

    /** 栏后平均亮度平滑值（0..1）与自适应白调因子（0..1，滞回开关）。 */
    private var backdropLuminance = 0f
    private var backdropTintFactor = 0f
    private var backdropTintEngaged = false
    private var backdropTintDrawable: GradientDrawable? = null
    private var backdropTintAlphaApplied = -1
    private var backdropSamplerRunning = false
    private val backdropSampler = object : Runnable {
        override fun run() {
            backdropSamplerRunning = false
            if (isDestroyed) return
            val settled = sampleBackdropBrightness()
            // 内容未变且平滑已落定则停表，静止零唤醒；下次 markBackdropDirty 再启动。
            if (!settled) {
                backdropSamplerRunning = true
                pageRefreshHandler.postDelayed(this, BACKDROP_SAMPLE_INTERVAL_MS)
            }
        }
    }

    /**
     * 页面数据刷新防抖：滑动预览只切可见性，记忆库 onResume/状态刷新
     * 等重活延后到停稳 500ms 或松手确认时一次执行，不阻塞滑动帧。
     */
    private val pageRefreshHandler = Handler(Looper.getMainLooper())
    private val pageRefreshRunnable = Runnable { refreshCurrentPageData() }
    private var quickSourceText = ""
    private var quickTranslation = ""
    private var quickAiUsed = false

    /** 工具页翻译代次：改字/新翻译都递增，旧结果回来凭代次丢弃不覆盖。 */
    private var quickTranslateGeneration = 0
    private var quickTranslating = false

    /** 主控卡提示关闭状态：已关闭的错误原文 / 录屏撤销提示是否已关闭。 */
    private var dismissedError: String? = null
    private var revokedNoteDismissed = false

    /** 点「重新授权」后授权成功直接展开面板（回到之前的前台应用继续用）。 */
    private var expandAfterReauth = false

    /** 用户已点启动、正在等某一步权限结果，拿到后继续走启动流程。 */
    private var pendingStart = false

    /** V7.9 空壳召唤等悬浮窗权限：授权回来后直接召唤空壳，不走录屏流程。 */
    private var pendingShellSummon = false


    private val overlayPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            if (Settings.canDrawOverlays(this)) {
                if (pendingShellSummon) {
                    pendingShellSummon = false
                    summonShell()
                } else if (pendingStart) continueStartFlow()
            } else {
                pendingStart = false
                pendingShellSummon = false
                expandAfterReauth = false
                toast("未授予悬浮窗权限，无法显示悬浮球。可在系统设置中为本应用开启「显示在其他应用上层」。")
            }
            refreshStatus()
        }

    private val notificationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (!granted) {
                toast("未授予通知权限：前台服务通知可能不显示，但识别仍可运行。")
            }
            if (pendingStart) continueStartFlow()
            refreshStatus()
        }

    private val mediaProjectionLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            pendingStart = false
            val data = result.data
            if (result.resultCode == Activity.RESULT_OK && data != null) {
                startServices(result.resultCode, data)
            } else {
                expandAfterReauth = false
                toast("未允许屏幕录制，识别未启动。悬浮窗需要识别服务配合才能读取屏幕英文。")
            }
            refreshStatus()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 144 帧优化：主界面窗口投高刷票（min(144, 设备最高刷新率)），
        // 按压动效在高刷屏上逐帧跟随；最终刷新率由系统决定。
        window.attributes = window.attributes.apply {
            HighRefresh.applyPreferredRefreshRate(this, this@MainActivity)
        }
        // 统一设置存储（EnglishApp 已初始化，此处幂等兜底）。
        AppSettings.init(this)
        setContentView(R.layout.activity_main)
        applyWindowInsets()

        tvMainStatus = findViewById(R.id.tvMainStatus)

        // V7.9 玻璃连体胶囊：左段启动/停止切换，右段（圈画区）空壳召唤。
        // GlassCapsuleBar 滑到哪松手立即 performClick 该段，不等弹簧落定。
        val startCapsule = findViewById<GlassCapsuleBar>(R.id.startCapsule)
        startCapsule.hapticsEnabled = AppSettings.current.hapticsEnabled
        startCapsule.accentColor = AppSettings.current.accentColor
        startCapsule.lensDualLayerFollow = true
        val btnStart = findViewById<Button>(R.id.btnStartOverlay)
        btnStart.setOnClickListener {
            if (AppState.isScanning.value || AppState.overlayRunning.value) {
                stopAll()
            } else if (pendingStart) {
                toast("正在启动，请完成授权…")
            } else {
                pendingStart = true
                continueStartFlow()
            }
        }
        findViewById<Button>(R.id.btnShellSummon).setOnClickListener {
            if (Settings.canDrawOverlays(this)) {
                summonShell()
            } else {
                pendingShellSummon = true
                requestOverlayPermission(fromStartFlow = false)
            }
        }
        // V5.6：记忆库/AI设置改为底部胶囊内嵌页；控制中心入口在说明页。
        findViewById<View>(R.id.btnAddTile).setOnClickListener { showTileBottomSheet() }
        setupNavCapsule()
        setupToolsPage()
        setupSettingsPage()

        // 权限格「去授权」：走原有授权入口，但不进入启动流程（pendingStart 保持 false）。
        findViewById<View>(R.id.btnOverlayPermAction).setOnClickListener {
            requestOverlayPermission(fromStartFlow = false)
        }
        findViewById<View>(R.id.btnNotificationPermAction).setOnClickListener {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }

        // 录屏授权被撤销时的「重新授权」入口（主控卡内，撤销时才出现）。
        findViewById<View>(R.id.btnReauth).setOnClickListener {
            expandAfterReauth = true
            pendingStart = true
            continueStartFlow()
        }
        findViewById<View>(R.id.btnDismissNote).setOnClickListener {
            dismissedError = AppState.lastError.value
            if (AppState.captureRevoked.value) revokedNoteDismissed = true
            refreshStatus()
        }
        // AI 状态格可点直达 AI设置 页。
        findViewById<View>(R.id.cellAi).apply {
            setOnClickListener { showPage(PAGE_AI) }
            applyPressFeedback()
        }
        setupGuideVersion()
        setupUsageSection()
        highlightQuotedButtons(
            R.id.tvStep1Desc, R.id.tvStep2Desc, R.id.tvStep3Desc,
            R.id.tvStep4Desc, R.id.tvStep5Desc, R.id.tvStep6Desc
        )

        // 深夜词典按下反馈：scale 0.98 + 提亮，120ms（替代原玻璃风按压）。
        // 连体胶囊自带按压/透镜动效，不再叠加旧长条按钮按压反馈。
        findViewById<View>(R.id.btnAddTile).applyPressFeedback()
        findViewById<View>(R.id.rowUsageHeader).applyPressFeedback()

        setupHomeArt()
        observeSettings()
        // 启动即应用已存主题色到全部已 inflate 页面（记忆库/AI设置懒加载后补换）。
        applyCurrentTheme()
        observeState()
        observeMemoryCounts()
        refreshStatus()
        handleTileStartIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleTileStartIntent(intent)
    }

    /** 控制中心磁贴拉起：缺授权时自动走悬浮窗→通知→录屏授权启动流程。 */
    private fun handleTileStartIntent(intent: Intent?) {
        if (intent?.getBooleanExtra(OverlayTileService.EXTRA_START_FROM_TILE, false) == true) {
            // 消费掉标记，避免旋转/重建时重复弹授权。
            intent.removeExtra(OverlayTileService.EXTRA_START_FROM_TILE)
            if (AppState.overlayRunning.value && AppState.isScanning.value) {
                toast("英语助手悬浮窗已在运行")
                return
            }
            pendingStart = true
            continueStartFlow()
        }
    }

    /**
     * 「添加到控制中心」点击先出 3 步指引 BottomSheet；
     * 点「通过系统弹窗添加」走原 requestAddTile 系统弹窗逻辑，不变。
     */
    private fun showTileBottomSheet() {
        val dialog = BottomSheetDialog(this)
        val sheet = layoutInflater.inflate(R.layout.layout_bottom_sheet_tile, null)
        dialog.setContentView(sheet)
        ThemeAccent.applyToTree(sheet, AppSettings.current.accentColor)
        highlightQuotedButtonsIn(sheet, R.id.tvTileStep1Desc, R.id.tvTileStep2Desc, R.id.tvTileStep3Desc)
        sheet.findViewById<Button>(R.id.btnTileSheetAdd).apply {
            applyPressFeedback(cornerRadiusDp = 14f)
            setOnClickListener {
                dialog.dismiss()
                requestAddTile()
            }
        }
        sheet.findViewById<Button>(R.id.btnTileSheetClose).apply {
            applyPressFeedback(cornerRadiusDp = 14f)
            setOnClickListener { dialog.dismiss() }
        }
        dialog.show()
    }

    /**
     * 「添加到控制中心」：Android 13+ 用 StatusBarManager.requestAddTileService
     * 弹系统确认框；低版本或 vivo 等机型不支持时提示手动添加路径。
     */
    private fun requestAddTile() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            showCapsuleSnackbar(TILE_MANUAL_HINT)
            return
        }
        val statusBar = getSystemService(StatusBarManager::class.java)
        if (statusBar == null) {
            showCapsuleSnackbar(TILE_MANUAL_HINT)
            return
        }
        runCatching {
            statusBar.requestAddTileService(
                ComponentName(this, OverlayTileService::class.java),
                OverlayTileService.TILE_LABEL,
                Icon.createWithResource(this, R.drawable.ic_tile_overlay),
                mainExecutor,
                Consumer<Int> { result ->
                    runOnUiThread {
                        when (result) {
                            StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED ->
                                toast("已添加到控制中心：下拉即可点「英语助手悬浮窗」开关")
                            StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED ->
                                toast("控制中心已有「英语助手悬浮窗」快捷开关")
                            else -> showCapsuleSnackbar(TILE_MANUAL_HINT)
                        }
                    }
                }
            )
        }.onFailure { showCapsuleSnackbar(TILE_MANUAL_HINT) }
    }

    override fun onResume() {
        super.onResume()
        refreshStatus()
        // 内嵌页回到前台时刷新（记忆库 AI 可用性、AI 设置状态）。
        if (currentPage == PAGE_MEMORY) memoryController?.onResume()
        if (currentPage == PAGE_AI) runCatching { aiController?.onResume() }
        if (currentPage == PAGE_SETTINGS) runCatching { settingsController?.onResume() }
        // 回到前台补换色：离开期间绑定的列表项/状态点可能还是默认黄铜。
        applyCurrentTheme()
        // 回到前台背景可能已变（状态/列表刷新）：采样刷新一帧。
        markBackdropDirty()
    }

    override fun onPause() {
        super.onPause()
        pageRefreshHandler.removeCallbacks(backdropSampler)
        backdropSamplerRunning = false
    }

    override fun onDestroy() {
        // 先让所有在飞过渡回调过期，再取消动画，防销毁后回调改写视图。
        pageTransitionGeneration++
        dragStartPage = -1
        scrubSettleTarget = -1
        pageRefreshHandler.removeCallbacks(pageRefreshRunnable)
        pageRefreshHandler.removeCallbacks(backdropSampler)
        backdropSamplerRunning = false
        backdropHalfBitmap?.recycle()
        backdropHalfBitmap = null
        backdropFullBitmap?.recycle()
        backdropFullBitmap = null
        if (::pageViews.isInitialized) {
            pageViews.forEach { it.animate().cancel() }
        }
        memoryController?.onDestroy()
        memoryController = null
        aiController?.onDestroy()
        aiController = null
        settingsController?.onDestroy()
        settingsController = null
        super.onDestroy()
    }

    /** 系统移除动画（动画时长缩放为 0）。 */
    private fun reducedMotion(): Boolean = runCatching {
        Settings.Global.getFloat(
            contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f
        ) == 0f
    }.getOrDefault(false)

    /** 系统省电模式（PowerManager.isPowerSaveMode，API21+）。 */
    private fun powerSaveMode(): Boolean = runCatching {
        (getSystemService(Context.POWER_SERVICE) as? PowerManager)
            ?.isPowerSaveMode == true
    }.getOrDefault(false)

    /**
     * V7.0 切页降级判定：省电模式或系统移除动画时，切页过渡降为
     * 120ms 线性 fade-through（旧 50ms 淡出 + 新延迟 30ms 70ms 淡入，
     * 无位移/缩放）。移除动画时系统动画时长缩放为 0，120ms 实际被
     * 系统压到近乎瞬时，尊重用户移除动画意图的同时保留统一代码路径。
     */
    private fun degradedPageTransition(): Boolean =
        powerSaveMode() || reducedMotion()

    /** 页面变换归位：不透明、无位移、无缩放、无抬升。 */
    private fun resetPageTransform(view: View) {
        view.alpha = 1f
        view.translationX = 0f
        view.scaleX = 1f
        view.scaleY = 1f
        view.translationZ = 0f
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        // 设置二级页按返回先回设置主页；内嵌页按返回先回主控，再按才退出。
        if (currentPage == PAGE_SETTINGS && settingsController?.handleBack() == true) {
            return
        }
        if (currentPage != PAGE_HOME) {
            showPage(PAGE_HOME)
        } else {
            @Suppress("DEPRECATION")
            super.onBackPressed()
        }
    }

    // ---- V5.6 底部玻璃胶囊导航 / V5.7 滑动实时切页 ----

    private fun setupNavCapsule() {
        navCapsule = findViewById(R.id.navCapsule)
        // 六页视图/导航图标文字/颜色全部缓存，切页路径零查找零分配。
        pageViews = arrayOf(
            findViewById(R.id.pageHome),
            findViewById(R.id.pageMemory),
            findViewById(R.id.pageTools),
            findViewById(R.id.pageAi),
            findViewById(R.id.pageGuide),
            findViewById(R.id.pageSettings)
        )
        navIcons = arrayOf(
            findViewById(R.id.ivNavHome),
            findViewById(R.id.ivNavMemory),
            findViewById(R.id.ivNavTools),
            findViewById(R.id.ivNavAi),
            findViewById(R.id.ivNavGuide),
            findViewById(R.id.ivNavSettings)
        )
        navLabels = arrayOf(
            findViewById(R.id.tvNavHome),
            findViewById(R.id.tvNavMemory),
            findViewById(R.id.tvNavTools),
            findViewById(R.id.tvNavAi),
            findViewById(R.id.tvNavGuide),
            findViewById(R.id.tvNavSettings)
        )
        navItems = arrayOf(
            findViewById(R.id.navHome),
            findViewById(R.id.navMemory),
            findViewById(R.id.navTools),
            findViewById(R.id.navAi),
            findViewById(R.id.navGuide),
            findViewById(R.id.navSettings)
        )
        navAccentColor = AppSettings.current.accentColor
        navIdleColor = ContextCompat.getColor(this, R.color.text_2)
        pageShiftPx = 28f * resources.displayMetrics.density
        navCapsule.persistentSelection = true
        // V6.0：滑动 scrub——手指连续位置同步驱动页面交叉过渡，
        // 滑到哪过渡到哪；松手后透镜弹簧继续 scrub 收尾到目标页；
        // 滑出松手/取消回退到拖动前页面；收尾被新按下打断时保留
        // 当前过渡画面由新触摸接管。点按不走 scrub，走 V5.9 过渡。
        navCapsule.onDragScrub = { position -> scrubPage(position) }
        navCapsule.onDragReverted = { revertDragPage() }
        navCapsule.onDragSettleFinished = { index -> onScrubSettleFinished(index) }
        navCapsule.onScrubInterrupted = { onScrubInterrupted() }
        // V6.9 真折射 + V7.0 背景快照优化：胶囊透镜采样其下方页面内容。
        // 契约限制：目标位图尺寸由 GlassCapsuleBar 决定（胶囊+折射
        // 余量），本侧只能改绘制内容——故页面先按 0.5x 绘入自有降
        // 采样位图（栅格像素减 75%，双线性放大本身兼作轻模糊），再
        // 放大回填目标 Canvas，坐标映射以原点平移+scale(2) 精确补偿。
        // 采样范围在栏给的 clip 基础上再扩 32dp（clip 可含负余量，
        // 不钳到胶囊 bounds），边缘折射不读上一帧残留像素。
        // 只画六页（不画胶囊自身防递归）；scrub/过渡中页面
        // alpha/translationX 手动复现，与屏幕一致。静止时栏侧复用
        // 上一帧位图不回调本采样，内容变化经 markBackdropDirty 失效。
        val bgBaseColor = ContextCompat.getColor(this, R.color.bg_base)
        navCapsule.backdropCapture = { canvas, clipLeft, clipTop, clipRight, clipBottom ->
            val expandPx = BACKDROP_EXPAND_DP * resources.displayMetrics.density
            val left = clipLeft - expandPx
            val top = clipTop - expandPx
            val right = clipRight + expandPx
            val bottom = clipBottom + expandPx
            if (right > left && bottom > top) {
                captureBackdropHalf(bgBaseColor, left, top, right, bottom)
                    ?.let { half ->
                        val saved = canvas.save()
                        canvas.clipRect(left, top, right, bottom)
                        canvas.translate(left, top)
                        canvas.scale(
                            1f / BACKDROP_DOWNSAMPLE, 1f / BACKDROP_DOWNSAMPLE
                        )
                        canvas.drawBitmap(half, 0f, 0f, backdropUpscalePaint)
                        canvas.restoreToCount(saved)
                    }
            }
        }
        // 自适应亮度白调层：前景圆角矩形（栏自身未用 foreground）。
        // 栏色调通道在 GlassCapsuleBar 侧，本侧只能以前景叠白近似
        // （含图标文字一并提亮，最大 18% 且仅亮背景触发，见采样函数）。
        backdropTintDrawable = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 32f * resources.displayMetrics.density
            setColor(Color.WHITE)
            alpha = 0
        }
        navCapsule.foreground = backdropTintDrawable
        backdropTintAlphaApplied = 0
        // 滚动即背景变化：四页静态 ScrollView 挂监听（记忆/AI 懒加载页
        // 在 ensure 时补挂）。节流合并在 markBackdropDirty 内。
        attachBackdropScrollWatchers(findViewById(R.id.rootFrame))
        // 滑杆：28dp 透镜拇指防裁切 padding + CLOCK_TICK 刻度震动。
        attachSeekBarGlassFx(findViewById(R.id.rootFrame))
        val navIds = intArrayOf(
            R.id.navHome, R.id.navMemory, R.id.navTools,
            R.id.navAi, R.id.navGuide, R.id.navSettings
        )
        navIds.forEachIndexed { index, id ->
            findViewById<View>(id).setOnClickListener { showPage(index) }
        }
        navCapsule.post { navCapsule.setSelectedIndex(PAGE_HOME, animate = false) }
        updateNavColors(PAGE_HOME)
        preloadEmbeddedPages()
    }

    /**
     * 把六页按 0.5x 绘入降采样位图（胶囊坐标系，[left]..[bottom] 为
     * 扩边后的采样区）。位图复用、尺寸变化才重建；失败返回 null，
     * 栏侧保留上一帧（不崩、不闪黑）。
     */
    private fun captureBackdropHalf(
        bgBaseColor: Int, left: Float, top: Float, right: Float, bottom: Float
    ): Bitmap? {
        backdropCaptureLeft = left
        backdropCaptureTop = top
        val halfW = (((right - left) * BACKDROP_DOWNSAMPLE).toInt() + 1)
            .coerceAtLeast(1)
        val halfH = (((bottom - top) * BACKDROP_DOWNSAMPLE).toInt() + 1)
            .coerceAtLeast(1)
        var half = backdropHalfBitmap
        if (half == null || half.width != halfW || half.height != halfH) {
            half?.recycle()
            half = runCatching {
                Bitmap.createBitmap(halfW, halfH, Bitmap.Config.ARGB_8888)
            }.getOrNull()
            backdropHalfBitmap = half
            if (half == null) return null
        }
        // V8.7 级联采样：页面先全分辨率绘入中间位图，再双线性
        // 缩到 0.5x。旧版直接 scale(0.5) 绘页面是稀疏抽样，
        // 粗笔画混叠成锐利残影透过玻璃（印字回归）。
        val fullW = (right - left).toInt().coerceAtLeast(1)
        val fullH = (bottom - top).toInt().coerceAtLeast(1)
        var full = backdropFullBitmap
        if (full == null || full.width != fullW || full.height != fullH) {
            full = runCatching {
                Bitmap.createBitmap(fullW, fullH, Bitmap.Config.ARGB_8888)
            }.getOrNull()
            backdropFullBitmap = full
        }
        if (full == null) return null
        backdropFullCanvas.setBitmap(full)
        val saved = backdropFullCanvas.save()
        runCatching {
            backdropFullCanvas.drawColor(bgBaseColor)
            backdropFullCanvas.translate(
                -navCapsule.left.toFloat() - left,
                -navCapsule.top.toFloat() - top
            )
            for (page in pageViews) {
                if (page.visibility != View.VISIBLE) continue
                val pageSaved = backdropFullCanvas.save()
                backdropFullCanvas.translate(page.translationX, page.translationY)
                if (page.alpha < 0.999f) {
                    backdropFullCanvas.saveLayerAlpha(
                        null, (page.alpha * 255f).toInt().coerceIn(0, 255)
                    )
                }
                page.draw(backdropFullCanvas)
                backdropFullCanvas.restoreToCount(pageSaved)
            }
        }
        backdropFullCanvas.restoreToCount(saved)
        backdropFullCanvas.setBitmap(null)
        backdropHalfCanvas.setBitmap(half)
        backdropHalfCanvas.drawBitmap(
            full,
            android.graphics.Rect(0, 0, fullW, fullH),
            android.graphics.RectF(0f, 0f, halfW.toFloat(), halfH.toFloat()),
            backdropUpscalePaint
        )
        backdropHalfCanvas.setBitmap(null)
        return half
    }

    /**
     * 背景内容已变化（切页/滚动/主题/数据刷新）：通知栏下一帧重采样，
     * 并唤醒亮度采样。滚动高频调用在此节流：120ms 内合并为一次失效
     * （栏动画帧期间本来就逐帧采样，节流不影响滑动跟随）。
     */
    /** 节流窗口内被合并的尾帧刷新是否已排期（V7.1 防印字残留）。 */
    private var backdropTrailingScheduled = false

    private fun markBackdropDirty(throttle: Boolean = false) {
        if (!::navCapsule.isInitialized || isDestroyed) return
        val now = System.currentTimeMillis()
        if (throttle && now - lastBackdropMarkMs < BACKDROP_SAMPLE_INTERVAL_MS) {
            // V7.1 尾帧补刷：旧版节流直接丢弃，滚动停在窗口内时
            // 快照停在旧位置，旧文字残留印在胶囊上。合并排期一次
            // 尾帧，窗口结束按最终滚动位置重采样。
            if (!backdropTrailingScheduled) {
                backdropTrailingScheduled = true
                val delay = BACKDROP_SAMPLE_INTERVAL_MS - (now - lastBackdropMarkMs)
                pageRefreshHandler.postDelayed({
                    backdropTrailingScheduled = false
                    markBackdropDirty()
                }, delay.coerceAtLeast(1L))
            }
            return
        }
        lastBackdropMarkMs = now
        backdropContentVersion++
        navCapsule.invalidateBackdrop()
        // 强制栏下一帧重绘触发采样，亮度采样读到的不是旧帧。
        navCapsule.invalidate()
        if (!backdropSamplerRunning) {
            backdropSamplerRunning = true
            pageRefreshHandler.postDelayed(
                backdropSampler, BACKDROP_SAMPLE_INTERVAL_MS
            )
        }
    }

    /**
     * 自适应亮度采样（每 ~120ms 一次，内容未变且平滑落定后停表）：
     * 在 0.5x 背景位图上取栏后区域 8x8 网格平均亮度，300ms 时间
     * 常数指数平滑，滞回（>0.62  engage、<0.50 release）防抖，
     * 亮背景时前景叠白至多 18%。玻璃关闭档位直接归零。
     * 返回 true 表示已落定可停表。
     * 通道限制：栏本体色调在 GlassCapsuleBar 侧无公开入口，本侧以
     * foreground 叠白近似，会连图标文字一起提亮（幅度小、仅亮背景）。
     */
    private fun sampleBackdropBrightness(): Boolean {
        val half = backdropHalfBitmap
        val glassOff = AppSettings.current.glassMode == 3
        if (half == null || glassOff) {
            backdropTintFactor = 0f
            backdropTintEngaged = false
            applyBackdropTint()
            return true
        }
        if (backdropContentVersion != backdropSampledVersion) {
            backdropSampledVersion = backdropContentVersion
            var sum = 0f
            var count = 0
            val grid = 8
            // 栏后区域 = 胶囊 bounds，映射到半图坐标（减采样区原点）。
            val originX = -backdropCaptureLeft * BACKDROP_DOWNSAMPLE
            val originY = -backdropCaptureTop * BACKDROP_DOWNSAMPLE
            val spanX = navCapsule.width * BACKDROP_DOWNSAMPLE
            val spanY = navCapsule.height * BACKDROP_DOWNSAMPLE
            for (gy in 0 until grid) {
                val y = (originY + (gy + 0.5f) / grid * spanY).toInt()
                    .coerceIn(0, half.height - 1)
                for (gx in 0 until grid) {
                    val x = (originX + (gx + 0.5f) / grid * spanX).toInt()
                        .coerceIn(0, half.width - 1)
                    val pixel = runCatching { half.getPixel(x, y) }
                        .getOrDefault(Color.BLACK)
                    sum += (0.2126f * Color.red(pixel) +
                        0.7152f * Color.green(pixel) +
                        0.0722f * Color.blue(pixel)) / 255f
                    count++
                }
            }
            val measured = if (count > 0) sum / count else 0f
            // 300ms 平滑：alpha = 1 - exp(-120/300) ≈ 0.33
            backdropLuminance += (measured - backdropLuminance) * 0.33f
        }
        if (!backdropTintEngaged && backdropLuminance > 0.62f) {
            backdropTintEngaged = true
        } else if (backdropTintEngaged && backdropLuminance < 0.50f) {
            backdropTintEngaged = false
        }
        val target = if (backdropTintEngaged) {
            ((backdropLuminance - 0.50f) / 0.25f).coerceIn(0f, 1f)
        } else {
            0f
        }
        backdropTintFactor += (target - backdropTintFactor) * 0.33f
        if (kotlin.math.abs(target - backdropTintFactor) < 0.01f) {
            backdropTintFactor = target
        }
        applyBackdropTint()
        return backdropContentVersion == backdropSampledVersion &&
            backdropTintFactor == target
    }

    /** 把自适应因子落到前景叠白 alpha（变化 <2 不重绘）。 */
    private fun applyBackdropTint() {
        val alpha = (backdropTintFactor * BACKDROP_TINT_MAX_ALPHA * 255f)
            .toInt().coerceIn(0, 255)
        if (alpha == backdropTintAlphaApplied) return
        backdropTintAlphaApplied = alpha
        backdropTintDrawable?.alpha = alpha
        if (::navCapsule.isInitialized) navCapsule.invalidate()
    }

    /** 给子树内 ScrollView/RecyclerView 挂背景失效监听（重复挂载靠 tag 防重）。 */
    private fun attachBackdropScrollWatchers(root: View) {
        if (root.getTag(R.id.navCapsule) == BACKDROP_WATCH_TAG) return
        when (root) {
            is ScrollView -> {
                root.setTag(R.id.navCapsule, BACKDROP_WATCH_TAG)
                // rootScroll 若开启视差，setupHomeArt 后挂的监听会覆盖
                // 本监听且其内同样包含 mark，不丢失效通知。
                root.setOnScrollChangeListener { _, _, _, _, _ ->
                    markBackdropDirty(throttle = true)
                }
            }
            is RecyclerView -> {
                root.setTag(R.id.navCapsule, BACKDROP_WATCH_TAG)
                root.addOnScrollListener(object : RecyclerView.OnScrollListener() {
                    override fun onScrolled(
                        recyclerView: RecyclerView, dx: Int, dy: Int
                    ) {
                        if (dx != 0 || dy != 0) markBackdropDirty(throttle = true)
                    }
                })
            }
        }
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                attachBackdropScrollWatchers(root.getChildAt(i))
            }
        }
    }

    /**
     * 滑杆玻璃反馈：28dp 透镜拇指需左右 padding ≥14dp 防极端位置裁切
     * （布局原 10dp，运行时补齐，不改布局文件）；拖动跨刻度桶时
     * CLOCK_TICK 轻震（尊重震动设置）。触摸监听返回 false，不替换
     * 控制器已挂的 OnSeekBarChangeListener；预览滑杆（不可拨）跳过。
     */
    private fun attachSeekBarGlassFx(root: View) {
        if (root is SeekBar && root.id != R.id.seekThemePreview &&
            root.getTag(R.id.navCapsule) != BACKDROP_WATCH_TAG
        ) {
            root.setTag(R.id.navCapsule, BACKDROP_WATCH_TAG)
            val minPad = (14f * resources.displayMetrics.density).toInt()
            if (root.paddingStart < minPad || root.paddingEnd < minPad) {
                root.setPaddingRelative(
                    maxOf(root.paddingStart, minPad), root.paddingTop,
                    maxOf(root.paddingEnd, minPad), root.paddingBottom
                )
            }
            var lastBucket = Int.MIN_VALUE
            root.setOnTouchListener { view, event ->
                val seek = view as SeekBar
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                        val range = (seek.width - seek.paddingLeft -
                            seek.paddingRight).coerceAtLeast(1)
                        val fraction = ((event.x - seek.paddingLeft) / range)
                            .coerceIn(0f, 1f)
                        val step = maxOf(1, seek.max / 24)
                        val bucket = (fraction * seek.max / step).toInt()
                        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                            lastBucket = bucket
                        } else if (bucket != lastBucket) {
                            lastBucket = bucket
                            if (AppSettings.current.hapticsEnabled) {
                                seek.performHapticFeedback(
                                    HapticFeedbackConstants.CLOCK_TICK
                                )
                            }
                        }
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                        lastBucket = Int.MIN_VALUE
                }
                false
            }
        }
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                attachSeekBarGlassFx(root.getChildAt(i))
            }
        }
    }

    /**
     * 六页预加载：主控/工具/说明/设置已随主布局 inflate；记忆库/AI设置
     * 在首帧后主线程空闲时预 inflate 并初始化控制器，不阻塞首屏，
     * 首次滑到只切可见性、无 inflate 卡顿。用户极快滑动时 showPage/
     * scrubPage 内的 ensure 兜底同步补建（只发生一次）。
     */
    private fun preloadEmbeddedPages() {
        navCapsule.post {
            Looper.myQueue().addIdleHandler {
                if (!isDestroyed) {
                    ensureMemoryPage()
                    ensureAiPage()
                }
                false
            }
        }
    }

    /**
     * V6.0 滑动 scrub 过渡（MOVE/收尾弹簧帧内同步调用）：
     * 连续位置 p（如 1.7）在相邻两页间按进度交叉过渡——左页
     * alpha=1-f 向左轻移，右页 alpha=f 自右轻入，微缩放同步，
     * 手指滑到哪过渡到哪，实时跟随零延迟；跨多段快速滑动页对
     * 逐对切换连续过渡不闪烁。只动 alpha/translation/scale 硬件
     * 加速属性，页对不变时帧内只写两页变换，零分配/零 IO；
     * 数据刷新防抖不进滑动帧。收尾阶段位置钳制在起始与目标
     * 之间，透镜弹簧过冲不把页面闪到下一页。
     */
    private fun scrubPage(position: Float) {
        if (!::pageViews.isInitialized) return
        if (dragStartPage < 0) dragStartPage = currentPage
        var p = position.coerceIn(0f, pageViews.lastIndex.toFloat())
        if (scrubSettleTarget >= 0) {
            val lo = minOf(scrubSettleFromPos, scrubSettleTarget.toFloat())
            val hi = maxOf(scrubSettleFromPos, scrubSettleTarget.toFloat())
            p = p.coerceIn(lo, hi)
        }
        val low = p.toInt().coerceIn(0, pageViews.lastIndex)
        val high = minOf(low + 1, pageViews.lastIndex)
        val f = if (high == low) 0f else p - low
        if (low != lastScrubLow || high != lastScrubHigh) {
            // 页对变化：过期在飞点按过渡、取消全部页面动画，
            // 只保留当前页对可见，其余隐藏归位；新页对按需补建。
            pageTransitionGeneration++
            if (low == PAGE_MEMORY || high == PAGE_MEMORY) ensureMemoryPage()
            if (low == PAGE_AI || high == PAGE_AI) {
                ensureAiPage()
                // 页面开始进入视野即算进入 AI设置：回填 Key，避免空框闪现；
                // 记忆库自动补全不在滑动预览触发，等停稳确认进入再跑。
                runCatching { aiController?.onResume() }
                runCatching { applyCurrentTheme() }
            }
            if (low == PAGE_SETTINGS || high == PAGE_SETTINGS) {
                runCatching { settingsController?.onResume() }
            }
            pageViews.forEachIndexed { i, view ->
                view.animate().cancel()
                if (i != low && i != high) {
                    view.visibility = View.GONE
                    resetPageTransform(view)
                }
            }
            lastScrubLow = low
            lastScrubHigh = high
        }
        val lowView = pageViews[low]
        if (f <= 0.001f || high == low) {
            // 精确落在段上：单页完整显示。
            lowView.visibility = View.VISIBLE
            resetPageTransform(lowView)
            if (high != low) {
                pageViews[high].visibility = View.GONE
                resetPageTransform(pageViews[high])
            }
        } else {
            val highView = pageViews[high]
            lowView.visibility = View.VISIBLE
            highView.visibility = View.VISIBLE
            lowView.alpha = 1f - f
            lowView.translationX = -f * pageShiftPx
            val lowScale = 1f - 0.004f * f
            lowView.scaleX = lowScale
            lowView.scaleY = lowScale
            highView.alpha = f
            highView.translationX = (1f - f) * pageShiftPx
            val highScale = 0.992f + 0.008f * f
            highView.scaleX = highScale
            highView.scaleY = highScale
            // 运动方向的前页抬升：右滑右页在上，左滑左页在上。
            val density = pageShiftPx / 28f
            if (p >= lastScrubPos) {
                highView.translationZ = 2f * density
                lowView.translationZ = 1f * density
            } else {
                lowView.translationZ = 2f * density
                highView.translationZ = 1f * density
            }
        }
        lastScrubPos = p
        val nearest = (p + 0.5f).toInt().coerceIn(0, pageViews.lastIndex)
        if (nearest != currentPage) {
            currentPage = nearest
            updateNavColors(nearest)
            schedulePageDataRefresh()
        }
    }

    /**
     * 滑出松手/滑动取消/置灰段松手：标记收尾目标为拖动前页面，
     * 页面由透镜弹簧 scrub 平滑回退（不瞬切），落定后
     * [onScrubSettleFinished] 精确落定。数据刷新取消，落定后再刷。
     */
    private fun revertDragPage() {
        if (dragStartPage < 0) return
        scrubSettleTarget = dragStartPage
        scrubSettleFromPos = lastScrubPos
        pageRefreshHandler.removeCallbacks(pageRefreshRunnable)
    }

    /** scrub 收尾落定：清状态并精确落定目标页（单页完整显示）。 */
    private fun onScrubSettleFinished(index: Int) {
        dragStartPage = -1
        scrubSettleTarget = -1
        lastScrubLow = -1
        lastScrubHigh = -1
        if (::pageViews.isInitialized && index in pageViews.indices) {
            applyExactPage(index)
            schedulePageDataRefresh(PAGE_TAP_REFRESH_DEBOUNCE_MS)
            markBackdropDirty()
        }
    }

    /**
     * scrub 收尾被新按下打断：清收尾状态，保留当前过渡画面；
     * 后续滑动 scrub 从当前进度接管，点按走 V5.9 过渡从当前
     * alpha/位移接管，均不跳变不残留半透明。
     */
    private fun onScrubInterrupted() {
        dragStartPage = -1
        scrubSettleTarget = -1
        lastScrubLow = -1
        lastScrubHigh = -1
    }

    /** 精确落定单页：取消全部动画，目标页完整显示，其余隐藏归位。 */
    private fun applyExactPage(index: Int) {
        if (index !in pageViews.indices) return
        if (index == PAGE_MEMORY) ensureMemoryPage()
        if (index == PAGE_AI) ensureAiPage()
        if (index == PAGE_SETTINGS) {
            if (settingsController == null) setupSettingsPage()
            runCatching { settingsController?.onResume() }
        }
        pageTransitionGeneration++
        currentPage = index
        lastScrubPos = index.toFloat()
        pageViews.forEachIndexed { i, view ->
            view.animate().cancel()
            if (i == index) {
                resetPageTransform(view)
                view.visibility = View.VISIBLE
            } else {
                view.visibility = View.GONE
                resetPageTransform(view)
            }
        }
        updateNavColors(index)
        markBackdropDirty()
    }

    /**
     * 切页请求合并：快速点按/滑动只保留最后一次的数据刷新，
     * 停稳后一次执行。页面本身立即切换，防抖只延后重活，
     * 不增加可感知延迟，也避免记忆库 rebuild/自动补全被狂点反复触发。
     */
    private fun schedulePageDataRefresh(delayMs: Long = PAGE_REFRESH_DEBOUNCE_MS) {
        pageRefreshHandler.removeCallbacks(pageRefreshRunnable)
        pageRefreshHandler.postDelayed(pageRefreshRunnable, delayMs)
    }

    /** 页面数据刷新（防抖到期时一次执行，不进滑动/点按帧）。 */
    private fun refreshCurrentPageData() {
        if (isDestroyed) return
        if (currentPage == PAGE_MEMORY) memoryController?.onResume()
        if (currentPage == PAGE_AI) runCatching { aiController?.onResume() }
        if (currentPage == PAGE_SETTINGS) runCatching { settingsController?.onResume() }
        refreshStatus()
        // 数据刷新后栏后内容可能已变：采样刷新一帧。
        markBackdropDirty()
    }

    /**
     * 点按/返回键/程序化切换（V7.0 fade-through 去重影）：
     * 旧页 90ms 淡出到 0 并 GONE，新页延迟 60ms 后 160ms 淡入 +
     * 方向位移 10dp（PathInterpolator(0.2,0,0,1)）。时序上新页开始
     * 淡入时旧页已淡出约 2/3（缓动前快后慢，实际 alpha <15%），
     * 任一时刻两页不会同时 >30% 不透明，文字不叠影。吸底操作栏
     * （AI 页 llBottomBar）是页面子视图，随页 alpha 一同淡出，其
     * 背后渐变遮罩见 [installBottomBarScrim]。
     * 拖动 scrub 不走本路径（scrubPage 实时跟随保留），松手落定走
     * applyExactPage 精确单页，同样不重影。
     * 快速连点/中断接管：代次递增使旧 endAction 过期，取消全部页面
     * 动画（含未开始的延迟淡入）后以当前 alpha 为起点重新编排；
     * 目标页若已 >30% 显示（点回当前页且仅剩残留淡出页）只清残留
     * 不重启淡入，避免无谓闪烁。最后一次为准，不残留半透明。
     * 省电/移除动画降级：120ms 线性（旧 50ms 出 + 新延迟 30ms
     * 70ms 入，无位移缩放），见 [degradedPageTransition]。
     * 数据刷新合并防抖 150ms，页面立即切换不增加可感知延迟。
     * 滑动松手确认/点按当前段：页面已到位只确认，不重复过渡。
     */
    private fun showPage(index: Int) {
        if (!::pageViews.isInitialized || index !in pageViews.indices) return
        if (dragStartPage >= 0 && index == navCapsule.selectedIndex) {
            // V6.0 滑动松手确认：页面正由透镜弹簧 scrub 收尾到目标页，
            // 这里只标记收尾目标/导航色/数据刷新，不重启过渡动画，
            // 与透镜吸附同进度自然补完剩余进度。
            scrubSettleTarget = index
            scrubSettleFromPos = lastScrubPos
            updateNavColors(index)
            schedulePageDataRefresh(PAGE_TAP_REFRESH_DEBOUNCE_MS)
            return
        }
        if (index == currentPage &&
            pageViews.none { it.visibility == View.VISIBLE && it !== pageViews[index] }
        ) {
            // 点按当前段且无残留过渡页：只确认，不重复过渡。
            navCapsule.setSelectedIndex(index)
            schedulePageDataRefresh(PAGE_TAP_REFRESH_DEBOUNCE_MS)
            return
        }
        // 程序化/返回键切换（非松手确认）：清 scrub 状态走点按过渡，
        // setSelectedIndex 同时取消胶囊 scrub 弹簧驱动不打架。
        dragStartPage = -1
        scrubSettleTarget = -1
        if (index == PAGE_MEMORY) ensureMemoryPage()
        if (index == PAGE_AI) {
            ensureAiPage()
            runCatching { aiController?.onResume() }
            runCatching { applyCurrentTheme() }
        }
        if (index == PAGE_SETTINGS) {
            if (settingsController == null) setupSettingsPage()
            runCatching { settingsController?.onResume() }
        }
        val fromIndex = currentPage
        val to = pageViews[index]
        val direction = if (index > fromIndex) 1f else -1f
        // 先递增代次再取消动画：被取消动画的 endAction 即使被系统
        // 回调也会因代次过期直接返回，不会隐藏刚切到的新页面。
        val generation = ++pageTransitionGeneration
        currentPage = index
        lastScrubLow = -1
        lastScrubHigh = -1
        pageViews.forEach { it.animate().cancel() }
        updateNavColors(index)
        navCapsule.setSelectedIndex(index)
        schedulePageDataRefresh(PAGE_TAP_REFRESH_DEBOUNCE_MS)
        markBackdropDirty()
        val density = resources.displayMetrics.density
        val degraded = degradedPageTransition()
        val outMs = if (degraded) 50L else 90L
        val inDelayMs = if (degraded) 30L else 60L
        val inMs = if (degraded) 70L else 160L
        val interpolator: android.view.animation.Interpolator =
            if (degraded) LinearInterpolator() else PathInterpolator(0.2f, 0f, 0f, 1f)
        // 目标页已基本显示（>30%）：只淡出残留页、目标页补满，
        // 不走延迟淡入，避免点回当前页时整页闪一下。
        val toAlreadyShown = to.visibility == View.VISIBLE && to.alpha > 0.3f
        // 其余可见页（正常点按只有旧页；中断接管时可能有两页半透明
        // 共存）全部在 outMs 内淡出到 0 并 GONE。
        pageViews.forEachIndexed { i, view ->
            if (i == index) return@forEachIndexed
            if (view.visibility != View.VISIBLE) {
                resetPageTransform(view)
                return@forEachIndexed
            }
            view.translationZ = 1f * density
            view.animate()
                .alpha(0f)
                .translationX(if (degraded) view.translationX else -direction * 8f * density)
                .scaleX(if (degraded) view.scaleX else 0.996f)
                .scaleY(if (degraded) view.scaleY else 0.996f)
                .setStartDelay(0L)
                .setDuration(outMs)
                .setInterpolator(interpolator)
                .withEndAction {
                    if (generation == pageTransitionGeneration && !isDestroyed) {
                        view.visibility = View.GONE
                        resetPageTransform(view)
                    }
                }
                .start()
        }
        to.visibility = View.VISIBLE
        to.translationZ = 2f * density
        if (toAlreadyShown) {
            to.animate()
                .alpha(1f)
                .translationX(0f)
                .scaleX(1f).scaleY(1f)
                .setStartDelay(0L)
                .setDuration(inMs)
                .setInterpolator(interpolator)
                .withEndAction {
                    if (generation == pageTransitionGeneration && !isDestroyed) {
                        resetPageTransform(to)
                        markBackdropDirty()
                    }
                }
                .start()
        } else {
            // fade-through：起点 alpha 钳到 ≤30%（中断接管时目标页
            // 可能正半透明，钳制保证与淡出中的旧页不同时 >30%），
            // 延迟期间保持起点，旧页先退场新页再入场。
            val startAlpha = if (to.alpha in 0f..0.3f && fromIndex != index) {
                to.alpha
            } else {
                0f
            }
            to.alpha = startAlpha
            to.translationX = if (degraded) 0f else direction * 10f * density
            to.scaleX = if (degraded) 1f else 0.992f
            to.scaleY = to.scaleX
            to.animate()
                .alpha(1f)
                .translationX(0f)
                .scaleX(1f).scaleY(1f)
                .setStartDelay(inDelayMs)
                .setDuration(inMs)
                .setInterpolator(interpolator)
                .withEndAction {
                    if (generation == pageTransitionGeneration && !isDestroyed) {
                        resetPageTransform(to)
                        markBackdropDirty()
                    }
                }
                .start()
        }
    }

    /** 导航色只更新新旧两段（缓存视图/颜色，滑动帧零分配）。 */
    private fun updateNavColors(selected: Int) {
        if (selected !in navIcons.indices || selected == navColoredIndex) return
        val previous = navColoredIndex
        navColoredIndex = selected
        if (previous in navIcons.indices) {
            navIcons[previous].setColorFilter(navIdleColor)
            navLabels[previous].setTextColor(navIdleColor)
        } else {
            // 首次：全部置闲色，下面再点亮选中段。
            for (i in navIcons.indices) {
                navIcons[i].setColorFilter(navIdleColor)
                navLabels[i].setTextColor(navIdleColor)
            }
        }
        navIcons[selected].setColorFilter(navAccentColor)
        navLabels[selected].setTextColor(navAccentColor)
        // 无障碍选中语义：contentDescription 带「已选中」+ isSelected 状态。
        if (::navItems.isInitialized) {
            for (i in navItems.indices) {
                navItems[i].isSelected = i == selected
                navItems[i].contentDescription =
                    if (i == selected) "${NAV_NAMES[i]}，已选中" else NAV_NAMES[i]
            }
        }
    }

    /**
     * 记忆库内嵌：inflate 原布局 + 控制器，返回键回主控。
     * V5.9 防重入/防半成品：创建中标志挡住预加载与狂点并发进入；
     * 创建失败清掉半成品子视图，下次进入干净重试，不叠加重复页面。
     */
    private fun ensureMemoryPage() {
        if (memoryController != null || creatingMemoryPage || isDestroyed) return
        creatingMemoryPage = true
        runCatching {
            val container = findViewById<FrameLayout>(R.id.pageMemory)
            container.removeAllViews()
            val root = layoutInflater.inflate(
                R.layout.activity_memory_library, container, false
            )
            container.addView(root)
            memoryController = MemoryLibraryController(this, root, showBackButton = false) { showPage(PAGE_HOME) }
            // 懒加载页 inflate 后立即按当前主题色换色。
            ThemeAccent.applyToTree(root, AppSettings.current.accentColor)
            attachBackdropScrollWatchers(root)
        }.onFailure {
            memoryController = null
            findViewById<FrameLayout>(R.id.pageMemory).removeAllViews()
            AppState.lastError.value = "记忆库页面创建失败，请重试"
        }
        creatingMemoryPage = false
    }

    /** AI 设置内嵌：同记忆库的防重入/防半成品策略。 */
    private fun ensureAiPage() {
        if (aiController != null || creatingAiPage || isDestroyed) return
        creatingAiPage = true
        runCatching {
            val container = findViewById<FrameLayout>(R.id.pageAi)
            container.removeAllViews()
            val root = layoutInflater.inflate(
                R.layout.activity_ai_settings, container, false
            )
            container.addView(root)
            // 预加载不回填 Key，进入 AI设置 页（showPage/滑动预览/onResume）再填。
            aiController = AiSettingsController(
                this, root, showBackButton = false, deferKeyFill = true
            ) { showPage(PAGE_HOME) }
            ThemeAccent.applyToTree(root, AppSettings.current.accentColor)
            attachBackdropScrollWatchers(root)
            attachSeekBarGlassFx(root)
            installBottomBarScrim(root)
        }.onFailure {
            aiController = null
            findViewById<FrameLayout>(R.id.pageAi).removeAllViews()
            AppState.lastError.value = "AI设置页面创建失败，请重试"
        }
        creatingAiPage = false
    }

    /**
     * V7.0 吸底操作栏渐变遮罩：AI 页 llBottomBar 在布局流内（滚动区
     * 不从其下穿过），故运行时把操作栏包进 FrameLayout，遮罩层位于
     * 操作栏之后、向上探出 40dp 覆盖滚动区底部，渐变透明→背景色
     * 85%（在操作栏顶边处达 85%），滚动内容接近操作栏时渐隐。
     * 操作栏与遮罩同为页面子视图，切页 fade-through 时随页 alpha
     * 一同淡出/淡入。不改布局文件与 View ID；控制器持有的
     * llBottomBar 引用与 insets 监听不受包装影响。失败静默跳过，
     * 操作栏保持原样可用。
     */
    private fun installBottomBarScrim(root: View) {
        runCatching {
            val bottomBar = root.findViewById<View>(R.id.llBottomBar) ?: return
            val parent = bottomBar.parent as? ViewGroup ?: return
            if (parent.getTag(R.id.navCapsule) == BACKDROP_WATCH_TAG) return
            val index = parent.indexOfChild(bottomBar)
            val density = resources.displayMetrics.density
            val scrimHeightPx = (40f * density).toInt()
            val bg = ContextCompat.getColor(this, R.color.bg_base)
            val bg85 = Color.argb(
                (0.85f * 255f).toInt(), Color.red(bg), Color.green(bg), Color.blue(bg)
            )
            val scrim = View(this).apply {
                isClickable = false
                isFocusable = false
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                background = GradientDrawable(
                    GradientDrawable.Orientation.TOP_BOTTOM,
                    intArrayOf(Color.TRANSPARENT, bg85, bg85)
                ).apply {
                    // 三停靠点位置：探出区顶 0 → 操作栏顶边 85% → 底保持。
                    // setColors(colors, positions) 为 API29+；低版本均匀
                    // 分布近似（中点达 85%，探出区内渐变更陡，可接受）。
                    if (android.os.Build.VERSION.SDK_INT >=
                        android.os.Build.VERSION_CODES.Q
                    ) {
                        // 位置在 onLayout 后按实际高度修正，见下方监听；
                        // 此处先给均匀分布占位。
                        setColors(
                            intArrayOf(Color.TRANSPARENT, bg85, bg85),
                            floatArrayOf(0f, 0.5f, 1f)
                        )
                    }
                }
            }
            val wrapper = FrameLayout(this).apply {
                clipChildren = false
                clipToPadding = false
                setTag(R.id.navCapsule, BACKDROP_WATCH_TAG)
            }
            val barParams = bottomBar.layoutParams
            parent.removeViewAt(index)
            // V7.1 修 AI页空白：scrim 高度不能 MATCH_PARENT。父级是
            // 纵向 LinearLayout，wrapper 高度 wrap_content 时
            // MATCH_PARENT 子视图按整页可用高度测量，wrapper 吃光
            // 全部高度、ScrollView(weight=1) 分到 0，表单整页空白、
            // 操作栏被顶到标题下方。改为显式高度：初始只占探出区
            // 40dp 且 topMargin=-40dp 对 wrapper 高度贡献为 0，
            // wrapper 高度由操作栏决定；layout 后再把 scrim 高度
            // 补到 wrapper 高度+40dp 覆盖操作栏全高（见下方监听，
            // 固定点：scrimH+topMargin=wrapperH，不振荡）。
            wrapper.addView(
                scrim,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    scrimHeightPx
                ).apply { topMargin = -scrimHeightPx }
            )
            wrapper.addView(
                bottomBar,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT
                )
            )
            parent.addView(wrapper, index, barParams)
            // 实际高度已知后：补齐 scrim 高度并修正渐变停靠点
            // （85% 恰落在操作栏顶边）。
            wrapper.addOnLayoutChangeListener { _, _, top, _, bottom, _, _, _, _ ->
                val barH = (bottom - top).coerceAtLeast(1)
                val wantScrimH = barH + scrimHeightPx
                val lp = scrim.layoutParams
                if (lp.height != wantScrimH) {
                    lp.height = wantScrimH
                    scrim.layoutParams = lp
                }
                if (android.os.Build.VERSION.SDK_INT >=
                    android.os.Build.VERSION_CODES.Q
                ) {
                    val fraction = scrimHeightPx.toFloat() /
                        (scrimHeightPx + barH).toFloat()
                    (scrim.background as? GradientDrawable)?.setColors(
                        intArrayOf(Color.TRANSPARENT, bg85, bg85),
                        floatArrayOf(0f, fraction, 1f)
                    )
                }
            }
        }
    }

    /** 设置页控制器（随主布局 inflate，六页预加载的一部分）。 */
    private fun setupSettingsPage() {
        // V8.8：设置页构造异常降级不拖垮启动，进页时再重试构造。
        runCatching {
            settingsController = SettingsPageController(
                this, findViewById(R.id.pageSettings)
            ) { accent -> applyCurrentTheme(accent) }
        }.onFailure {
            settingsController = null
            AppState.lastError.value = "设置页面创建失败，请重试"
        }
    }

    /**
     * 应用主题色到全部页面 + 底部胶囊选中段：设置页改色即时生效不重启，
     * 保留当前页与表单状态。重复调用只补换新 inflate/新绑定的默认黄铜元素。
     */
    private fun applyCurrentTheme(accent: Int = AppSettings.current.accentColor) {
        if (!::pageViews.isInitialized) return
        ThemeAccent.applyToTree(findViewById(R.id.rootFrame), accent)
        // 主题色变化后栏后像素已变（色相拖动高频，节流合并）。
        markBackdropDirty(throttle = true)
        navAccentColor = accent
        navColoredIndex = -1
        updateNavColors(currentPage)
    }

    /**
     * 设置变化即时同步到主界面：底部胶囊震动、应用内屏幕常亮。
     * 恢复全部默认也经此流同步，无需重启。主题色由设置页回调单独处理，
     * 语速/音调由 SpeechManager 朗读前同步，悬浮窗由其服务订阅。
     */
    private fun observeSettings() {
        var lastGlassMode = AppSettings.current.glassMode
        lifecycleScope.launch {
            AppSettings.settings.collect { settings ->
                if (::navCapsule.isInitialized) {
                    navCapsule.hapticsEnabled = settings.hapticsEnabled
                    // V8.7 透镜 180% 溢出留足屏底空间：栏高 64dp、
                    // 透镜高 (64-8)*size*press，溢出=(透镜高-64)/2，
                    // 底边距随滑块大小动态补足，不被屏底裁切。
                    val density = resources.displayMetrics.density
                    val lensH = 56f * settings.glassLensSize.coerceIn(0.70f, 1.80f) * 1.14f
                    val overflow = ((lensH - 64f) / 2f).coerceAtLeast(0f)
                    val lp = navCapsule.layoutParams as? android.widget.FrameLayout.LayoutParams
                    val wantBottom = ((14f + overflow) * density).toInt()
                    if (lp != null && lp.bottomMargin != wantBottom) {
                        lp.bottomMargin = wantBottom
                        navCapsule.layoutParams = lp
                        markBackdropDirty()
                    }
                }
                // 玻璃档位变化：背景采样与自适应亮度立即按新档位刷新
                // （关闭档位采样函数会把叠白归零）。
                if (settings.glassMode != lastGlassMode) {
                    lastGlassMode = settings.glassMode
                    markBackdropDirty()
                }
                if (settings.keepScreenOn) {
                    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                } else {
                    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                }
            }
        }
    }

    // ---- V5.6 工具页：快速朗读/翻译/存记忆 + AI 连接测试 ----

    private fun setupToolsPage() {
        val et = findViewById<EditText>(R.id.etQuickText)
        val tvResult = findViewById<TextView>(R.id.tvQuickResult)
        val btnSave = findViewById<Button>(R.id.btnQuickSave)
        val btnSpeak = findViewById<Button>(R.id.btnQuickSpeak)
        val btnTranslate = findViewById<Button>(R.id.btnQuickTranslate)
        // 空输入时朗读/翻译置灰不可点；输入变化实时刷新，改字后旧译文的存记忆入口隐藏防存错配对。
        fun refreshQuickActions() {
            val hasText = et.text?.toString()?.trim().orEmpty().isNotEmpty()
            btnSpeak.isEnabled = hasText
            btnSpeak.alpha = if (hasText) 1f else 0.35f
            // 翻译中禁用翻译按钮防重复触发，文案同步表明状态。
            val canTranslate = hasText && !quickTranslating
            btnTranslate.isEnabled = canTranslate
            btnTranslate.alpha = if (canTranslate) 1f else 0.35f
            btnTranslate.text = if (quickTranslating) "翻译中…" else "翻译"
            if (et.text?.toString()?.trim().orEmpty() != quickSourceText) {
                btnSave.visibility = View.GONE
            }
        }
        et.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                // 改字即作废在飞翻译：旧结果回来凭代次丢弃，不覆盖新输入；
                // 按钮立即恢复可点，用户可马上翻译新内容。
                if (quickTranslating) {
                    quickTranslateGeneration++
                    quickTranslating = false
                    tvResult.text = "内容已修改，点「翻译」重新翻译"
                }
                refreshQuickActions()
            }
        })
        refreshQuickActions()
        findViewById<Button>(R.id.btnQuickPaste).setOnClickListener {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            val text = clipboard?.primaryClip
                ?.takeIf { it.itemCount > 0 }
                ?.getItemAt(0)?.coerceToText(this)?.toString()?.trim().orEmpty()
            if (text.isEmpty()) {
                toast("剪贴板里没有文字")
            } else {
                val previous = et.text?.toString().orEmpty()
                val clipped = text.take(QUICK_TEXT_MAX_LENGTH)
                et.setText(clipped)
                et.setSelection(clipped.length)
                if (previous.isNotBlank() && previous != clipped) {
                    // 覆盖已有输入时给撤销机会，不静默丢掉用户原文。
                    showCapsuleSnackbar("已粘贴，覆盖了原输入", "撤销") {
                        et.setText(previous)
                        et.setSelection(previous.length)
                    }
                } else {
                    toast("已粘贴剪贴板内容")
                }
                if (text.length > QUICK_TEXT_MAX_LENGTH) {
                    toast("内容过长，已截取前 $QUICK_TEXT_MAX_LENGTH 字")
                }
            }
        }
        btnSpeak.setOnClickListener {
            val text = et.text?.toString()?.trim().orEmpty()
            if (text.isEmpty()) {
                toast("先输入或粘贴英文")
            } else {
                SpeechHub.init(this)
                SpeechHub.manager.speak(text)
            }
        }
        findViewById<Button>(R.id.btnQuickStop).setOnClickListener {
            runCatching { SpeechHub.manager.stop() }
        }
        btnTranslate.setOnClickListener {
            val text = et.text?.toString()?.trim().orEmpty()
            if (text.isEmpty()) {
                toast("先输入或粘贴英文")
                return@setOnClickListener
            }
            if (text.length > QUICK_TEXT_MAX_LENGTH) {
                toast("内容过长，请控制在 $QUICK_TEXT_MAX_LENGTH 字以内")
                return@setOnClickListener
            }
            val generation = ++quickTranslateGeneration
            quickTranslating = true
            refreshQuickActions()
            tvResult.visibility = View.VISIBLE
            tvResult.text = "翻译中…"
            btnSave.visibility = View.GONE
            lifecycleScope.launch {
                try {
                    val processed = try {
                        TranslationService.process(listOf(text))
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        null
                    }
                    // 代次已变（改字/新翻译）或输入已变：旧结果丢弃不覆盖。
                    if (generation != quickTranslateGeneration ||
                        et.text?.toString()?.trim().orEmpty() != text
                    ) {
                        return@launch
                    }
                    quickSourceText = text
                    quickTranslation = processed?.translation?.trim().orEmpty()
                    quickAiUsed = processed?.aiUsed == true
                    tvResult.text = when {
                        processed == null -> "翻译失败，请重试"
                        quickTranslation.isEmpty() ->
                            "本地词典没查到译文（配置 AI 后可整句翻译）"
                        else -> quickTranslation +
                            if (quickAiUsed) "\n\n· AI 翻译" else "\n\n· 本地词典粗译"
                    }
                    btnSave.visibility =
                        if (quickTranslation.isNotEmpty()) View.VISIBLE else View.GONE
                } finally {
                    // 只有最新一代翻译结束才清状态；被改字/新翻译取代的
                    // 旧请求结束时不碰按钮（新翻译可能还在飞）。
                    if (generation == quickTranslateGeneration) {
                        quickTranslating = false
                        refreshQuickActions()
                    }
                }
            }
        }
        btnSave.setOnClickListener {
            if (quickSourceText.isEmpty() || quickTranslation.isEmpty()) return@setOnClickListener
            btnSave.isEnabled = false
            lifecycleScope.launch {
                try {
                    val ok = try {
                        val sessionId = MemoryRepository.startSession()
                        MemoryRepository.addItem(
                            sessionId = sessionId,
                            original = quickSourceText,
                            corrected = quickSourceText,
                            translation = quickTranslation,
                            aiProcessed = quickAiUsed,
                            status = "DONE"
                        )
                        MemoryRepository.endSession(sessionId)
                        true
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        false
                    }
                    toast(if (ok) "已存入记忆库" else "存入失败，请重试")
                    if (ok) btnSave.visibility = View.GONE
                } finally {
                    btnSave.isEnabled = true
                }
            }
        }
        findViewById<Button>(R.id.btnAiTest).setOnClickListener {
            val status = findViewById<TextView>(R.id.tvAiTestStatus)
            val config = runCatching { AIService.config() }.getOrNull()
            when {
                config == null -> status.text = "AI 配置读取失败"
                !config.enabled -> {
                    status.text = "AI 未启用，点下方胶囊「AI设置」开启"
                }
                config.apiKey.isBlank() -> {
                    status.text = "未配置 API Key，点下方胶囊「AI设置」填写"
                }
                else -> {
                    status.text = "正在测试 ${config.provider.displayName}…"
                    lifecycleScope.launch {
                        val result = AIService.testConnection(config)
                        status.text = result.fold(
                            onSuccess = { "连接正常 · ${config.provider.displayName} / ${config.model}" },
                            onFailure = { "连接失败：${it.message ?: "未知错误"}" }
                        )
                    }
                }
            }
        }
        listOf(
            R.id.btnQuickPaste, R.id.btnQuickSpeak, R.id.btnQuickStop,
            R.id.btnQuickTranslate, R.id.btnQuickSave, R.id.btnAiTest
        ).forEach {
            findViewById<Button>(it).applyPressFeedback(cornerRadiusDp = 14f)
        }
    }

    /**
     * 启动顺序：悬浮窗权限 → 通知权限（Android 13+）→ MediaProjection 系统授权 → 启动两个服务。
     * Android 14+ 要求每次启动录屏都重新走系统授权弹窗，且授权结果只能用一次，
     * 因此 resultCode/data 直接交给 ScreenCaptureService，不缓存复用。
     */
    /** V7.9 召唤空壳：未启动原悬浮窗也能用，不依赖屏幕共享授权。 */
    private fun summonShell() {
        runCatching { OverlayService.summonShell(this) }
            .onFailure {
                Log.e("MainActivity", "summonShell failed", it)
                toast("空壳悬浮窗召唤失败，请重试")
            }
    }

    private fun continueStartFlow() {
        // V7.9 防重复启动：已在运行/已在授权途中再点不重复弹录屏授权，
        // 避免授权 Intent 复用与双服务竞态闪退。
        if (AppState.isScanning.value && AppState.overlayRunning.value) {
            pendingStart = false
            toast("悬浮窗与屏幕识别已在运行")
            refreshStatus()
            return
        }
        if (!Settings.canDrawOverlays(this)) {
            requestOverlayPermission(fromStartFlow = true)
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            return
        }
        val projectionManager =
            getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        runCatching { mediaProjectionLauncher.launch(projectionManager.createScreenCaptureIntent()) }
            .onFailure {
                pendingStart = false
                toast("无法打开屏幕录制授权，请重试")
            }
    }

    /** 原启动流程的悬浮窗权限入口，抽出供权限格「去授权」复用；逻辑与原内联代码一致。 */
    private fun requestOverlayPermission(fromStartFlow: Boolean) {
        if (fromStartFlow) toast("请先授予悬浮窗权限")
        val intent = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:$packageName")
        )
        runCatching { overlayPermissionLauncher.launch(intent) }
            .onFailure {
                pendingStart = false
                toast("无法打开悬浮窗权限设置页，请到系统设置中手动开启")
            }
    }

    private fun startServices(resultCode: Int, data: Intent) {
        // 先启动录屏前台服务（其内部用授权结果创建 MediaProjection 并 startForeground），
        // 再启动悬浮窗，避免悬浮面板先出现被识别进画面。
        runCatching { ScreenCaptureService.start(this, resultCode, data) }
            .onFailure {
                toast("屏幕识别服务启动失败，请重试")
                return
            }
        runCatching { OverlayService.start(this) }
            .onFailure {
                ScreenCaptureService.stop(this, notifyRevoked = false)
                toast("悬浮窗启动失败，请重试")
                return
            }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            OverlayTileService.requestUpdate(this)
        }
        if (expandAfterReauth) {
            expandAfterReauth = false
            OverlayService.requestExpandPanel()
            toast("已重新授权，面板已展开")
        } else {
            toast("已启动：切到其他 App，点悬浮球展开面板识别")
        }
        refreshStatus()
    }

    private fun stopAll() {
        runCatching { OverlayService.stop(this) }
        runCatching { ScreenCaptureService.stop(this, notifyRevoked = false) }
        runCatching { AIService.cancelAll() }
        runCatching { SpeechHub.manager.stop() }
        expandAfterReauth = false
        AppState.isScanning.value = false
        AppState.captureRevoked.value = false
        AppState.recitationMode.value = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            OverlayTileService.requestUpdate(this)
        }
        toast("已停止悬浮窗、屏幕识别与朗读")
        refreshStatus()
    }

    private fun observeState() {
        lifecycleScope.launch {
            AppState.isScanning.collect { refreshStatus() }
        }
        lifecycleScope.launch {
            AppState.overlayRunning.collect { refreshStatus() }
        }
        lifecycleScope.launch {
            AppState.captureRevoked.collect { refreshStatus() }
        }
        lifecycleScope.launch {
            AppState.aiStatus.collect { refreshStatus() }
        }
        lifecycleScope.launch {
            AppState.memoryMode.collect { refreshStatus() }
        }
        lifecycleScope.launch {
            AppState.recitationMode.collect { refreshStatus() }
        }
        lifecycleScope.launch {
            AppState.lastError.collect { error ->
                if (!error.isNullOrBlank()) refreshStatus()
            }
        }
    }

    /** 记忆库行副标题：轻量收集会话/记录数，读不到时保留 XML 默认文案。 */
    private fun observeMemoryCounts() {
        runCatching {
            lifecycleScope.launch {
                runCatching {
                    MemoryRepository.sessions().collect { sessions ->
                        memorySessionCount = sessions.size
                        refreshMemorySubtitle()
                    }
                }
            }
            lifecycleScope.launch {
                runCatching {
                    MemoryRepository.allItemsFlow().collect { items ->
                        memoryItemCount = items.size
                        refreshMemorySubtitle()
                        refreshStats(items)
                        refreshHomeArtCaption(items)
                    }
                }
            }
        }
    }

    private fun refreshMemorySubtitle() {
        // V5.6 功能行已整合进底部胶囊，副标题视图不存在时跳过。
        val sessions = memorySessionCount ?: return
        val items = memoryItemCount ?: return
        findViewById<TextView>(R.id.tvStatSessions)?.text = sessions.toString()
    }

    /** 工具页学习概览：总数/今日新增/会话数/待补全（真实数据）。 */
    private fun refreshStats(items: List<com.example.englishoverlay.memory.MemoryItem>) {
        val startOfToday = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
        findViewById<TextView>(R.id.tvStatTotal)?.text = items.size.toString()
        findViewById<TextView>(R.id.tvStatToday)?.text =
            items.count { it.createdAt >= startOfToday }.toString()
        findViewById<TextView>(R.id.tvStatPending)?.text =
            items.count { it.status == "PENDING" }.toString()
    }


    /** V6.5 主控氛围插图：采样解码、双色调融色、高度比例、可选动画。 */
    private fun setupHomeArt() {
        val container = findViewById<View>(R.id.homeArtContainer) ?: return
        val image = findViewById<ImageView>(R.id.homeArtImage) ?: return
        val dm = resources.displayMetrics
        val targetH = (dm.heightPixels * HomeArtConfig.HEIGHT_FRACTION).toInt()
            .coerceIn((200 * dm.density).toInt(), (330 * dm.density).toInt())
        container.layoutParams = container.layoutParams.apply { height = targetH }
        image.alpha = HomeArtConfig.IMAGE_ALPHA
        if (HomeArtConfig.DUOTONE_ENABLED) {
            // 降饱和 + 深蓝偏色 + 轻微琥珀高光偏移，让浅灰底沉入深海军蓝。
            val sat = ColorMatrix().apply { setSaturation(0.45f) }
            val tint = ColorMatrix(
                floatArrayOf(
                    0.74f, 0f, 0f, 0f, -16f,
                    0f, 0.80f, 0f, 0f, -8f,
                    0f, 0f, 0.98f, 0f, 14f,
                    0f, 0f, 0f, 1f, 0f
                )
            )
            tint.postConcat(sat)
            image.colorFilter = ColorMatrixColorFilter(tint)
        }
        // 采样解码（940px 原图降一半）避免大图卡顿；失败回退纯色渐变背景。
        val bmp = runCatching {
            val opts = BitmapFactory.Options().apply { inSampleSize = 2 }
            BitmapFactory.decodeResource(resources, R.drawable.main_art, opts)
        }.getOrNull()
        if (bmp != null) {
            image.setImageBitmap(bmp)
        } else {
            image.visibility = View.GONE
            container.setBackgroundResource(R.drawable.bg_main_art_fallback)
        }
        refreshHomeArtCaption(emptyList())
        if (HomeArtConfig.BREATHING_ENABLED) {
            ObjectAnimator.ofFloat(image, View.SCALE_X, 1f, 1.03f).apply {
                duration = 8000
                repeatCount = ValueAnimator.INFINITE
                repeatMode = ValueAnimator.REVERSE
                interpolator = LinearInterpolator()
                start()
            }
            ObjectAnimator.ofFloat(image, View.SCALE_Y, 1f, 1.03f).apply {
                duration = 8000
                repeatCount = ValueAnimator.INFINITE
                repeatMode = ValueAnimator.REVERSE
                interpolator = LinearInterpolator()
                start()
            }
        }
        if (HomeArtConfig.PARALLAX_ENABLED) {
            findViewById<View>(R.id.rootScroll)?.let { scroll ->
                scroll.setOnScrollChangeListener { _, _, scrollY, _, _ ->
                    image.translationY = (scrollY * 0.04f).coerceIn(-12f, 12f)
                    markBackdropDirty(throttle = true)
                }
            }
        }
    }

    /** 插图小字：记忆库有词优先用最近一条，否则按日期轮换内置短句。 */
    private fun refreshHomeArtCaption(
        items: List<com.example.englishoverlay.memory.MemoryItem>
    ) {
        val tv = findViewById<TextView>(R.id.tvHomeArtCaption) ?: return
        val latest = items.maxByOrNull { it.createdAt }
        val english = latest?.correctedText?.takeIf { it.isNotBlank() }
            ?: latest?.originalText?.takeIf { it.isNotBlank() }
        tv.text = if (english != null) {
            val zh = latest?.translation?.takeIf { it.isNotBlank() }
            if (zh != null) "$english · $zh" else english
        } else {
            val day = Calendar.getInstance().get(Calendar.DAY_OF_YEAR)
            HomeArtConfig.DAILY_PHRASES[day % HomeArtConfig.DAILY_PHRASES.size]
        }
    }

    /** 运行状态反馈：插图边缘极淡琥珀光晕淡入/淡出。 */
    private fun updateHomeArtGlow(running: Boolean) {
        if (!HomeArtConfig.RUNNING_GLOW_ENABLED) return
        val glow = findViewById<View>(R.id.homeArtGlow) ?: return
        val target = if (running) 0.55f else 0f
        if (kotlin.math.abs(glow.alpha - target) > 0.01f) {
            glow.animate().alpha(target).setDuration(600).start()
        }
    }

    private fun refreshStatus() {
        if (!::tvMainStatus.isInitialized) return
        val overlayGranted = Settings.canDrawOverlays(this)
        val notificationGranted =
            Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                ContextCompat.checkSelfPermission(
                    this, Manifest.permission.POST_NOTIFICATIONS
                ) == PackageManager.PERMISSION_GRANTED
        val aiConfig = runCatching { AIService.config() }.getOrNull()
        val aiReady = aiConfig != null && aiConfig.enabled && aiConfig.apiKey.isNotBlank()
        val running = AppState.isScanning.value || AppState.overlayRunning.value
        updateHomeArtGlow(running)

        // 顶栏副标题 + 主控卡大字 + 状态联动按钮显隐
        tvMainStatus.text = if (running) {
            "运行中 · ${if (aiReady) "AI" else "本地词典"}"
        } else {
            "未启动"
        }
        findViewById<TextView>(R.id.tvRunState).text = if (running) "运行中" else "未启动"
        findViewById<View>(R.id.dotRunState).setBackgroundResource(
            if (running) R.drawable.dot_mint else R.drawable.dot_gray
        )
        // V7.9 连体胶囊左段随状态切换启动/停止，右段空壳召唤常驻可用。
        findViewById<Button>(R.id.btnStartOverlay).apply {
            text = if (running) "停止全部" else "启动悬浮窗与屏幕识别"
            contentDescription = if (running) {
                "停止全部（悬浮窗、识别、朗读）"
            } else {
                "启动悬浮窗与屏幕识别"
            }
            setTextColor(
                if (running) ContextCompat.getColor(this@MainActivity, R.color.danger)
                else ContextCompat.getColor(this@MainActivity, R.color.text_1)
            )
        }
        findViewById<GlassCapsuleBar>(R.id.startCapsule).apply {
            accentColor = AppSettings.current.accentColor
            hapticsEnabled = AppSettings.current.hapticsEnabled
            setSegmentStyle(
                0,
                fill = ThemeAccent.withAlpha(
                    if (running) ContextCompat.getColor(this@MainActivity, R.color.danger)
                    else AppSettings.current.accentColor,
                    0x33
                ),
                stroke = null
            )
            setSegmentStyle(
                1,
                fill = ThemeAccent.withAlpha(0xFF6FE3E0.toInt(), 0x26),
                stroke = null
            )
        }

        // 录屏授权被停 / 最近错误（可关闭；错误不拼原始异常英文）
        if (!AppState.captureRevoked.value) revokedNoteDismissed = false
        val rawError = AppState.lastError.value?.takeIf { it.isNotBlank() }
        if (rawError == null) dismissedError = null
        val showRevokedNote = AppState.captureRevoked.value && !revokedNoteDismissed
        val showErrorNote = rawError != null && rawError != dismissedError
        val note = buildString {
            if (showRevokedNote) {
                append("录屏授权已被系统停止，点下方「重新授权」恢复识别")
            }
            if (showErrorNote) {
                if (isNotEmpty()) append('\n')
                append("最近错误：").append(friendlyError(rawError!!))
            }
        }
        findViewById<View>(R.id.rowRunNote).visibility =
            if (note.isEmpty()) View.GONE else View.VISIBLE
        findViewById<TextView>(R.id.tvRunNote).apply {
            text = note
            setTextColor(
                if (showErrorNote) {
                    ContextCompat.getColor(this@MainActivity, R.color.danger)
                } else {
                    AppSettings.current.accentColor
                }
            )
        }
        // 撤销时主控卡出现「重新授权」入口；未启动时一行步骤引导。
        findViewById<View>(R.id.btnReauth).visibility =
            if (AppState.captureRevoked.value) View.VISIBLE else View.GONE
        findViewById<View>(R.id.tvStartGuide).visibility =
            if (!running && !AppState.captureRevoked.value) View.VISIBLE else View.GONE

        // 状态网格
        bindPermissionCell(
            cellId = R.id.cellOverlayPerm,
            dotId = R.id.dotOverlayPerm,
            valueId = R.id.tvOverlayPermValue,
            actionId = R.id.btnOverlayPermAction,
            granted = overlayGranted
        )
        bindPermissionCell(
            cellId = R.id.cellNotificationPerm,
            dotId = R.id.dotNotificationPerm,
            valueId = R.id.tvNotificationPermValue,
            actionId = R.id.btnNotificationPermAction,
            granted = notificationGranted
        )
        bindStatusCell(
            dotId = R.id.dotScanning,
            valueId = R.id.tvScanningValue,
            dotRes = when {
                AppState.captureRevoked.value -> R.drawable.dot_danger
                AppState.isScanning.value -> R.drawable.dot_mint
                else -> R.drawable.dot_gray
            },
            value = when {
                AppState.captureRevoked.value -> "授权已停止"
                AppState.isScanning.value -> "运行中"
                else -> "未运行"
            }
        )
        bindStatusCell(
            dotId = R.id.dotMemoryMode,
            valueId = R.id.tvMemoryModeValue,
            dotRes = if (AppState.memoryMode.value) R.drawable.dot_mint else R.drawable.dot_gray,
            value = if (AppState.memoryMode.value) "进行中" else "未开启"
        )
        bindStatusCell(
            dotId = R.id.dotRecitationMode,
            valueId = R.id.tvRecitationModeValue,
            dotRes = if (AppState.recitationMode.value) R.drawable.dot_ice else R.drawable.dot_gray,
            value = if (AppState.recitationMode.value) "进行中" else "未开启"
        )

        // AI 跨两列格 + AI 设置行副标题（服务商 · 状态）
        val aiStatusText = aiStatusLabel(AppState.aiStatus.value.name)
        val aiValue = when {
            aiConfig == null -> "状态未知"
            !aiConfig.enabled -> "未启用 · 本地词典粗译"
            aiConfig.apiKey.isBlank() -> "已启用 · 未配置 API Key"
            else -> "${aiConfig.provider.displayName} / " +
                "${aiConfig.model.ifBlank { "未填模型" }} · $aiStatusText"
        }
        bindStatusCell(
            dotId = R.id.dotAi,
            valueId = R.id.tvAiValue,
            dotRes = when {
                aiConfig == null || !aiConfig.enabled -> R.drawable.dot_gray
                aiConfig.apiKey.isBlank() -> R.drawable.dot_accent
                AppState.aiStatus.value.name == "FAILED" -> R.drawable.dot_danger
                AppState.aiStatus.value.name in
                    setOf("ANALYZING", "TRANSLATING", "WAITING_NETWORK") -> R.drawable.dot_ice
                else -> R.drawable.dot_mint
            },
            value = aiValue
        )
        // 状态刷新会新设默认黄铜资源（状态点/权限格底），立即按主题色修正。
        applyCurrentTheme()
    }

    /**
     * 错误文案人话化：只保留中文前缀，原始异常英文（类名/堆栈式信息）
     * 不直接拼给用户看；纯英文错误统一成可行动提示。
     */
    private fun friendlyError(raw: String): String {
        val trimmed = raw.trim()
        val hasChinese = trimmed.any { it in '\u4e00'..'\u9fff' }
        if (!hasChinese) return "操作失败，请重试"
        // 「中文说明：English detail」只留中文说明部分。
        val colon = trimmed.indexOfFirst { it == '：' || it == ':' }
        if (colon > 0) {
            val head = trimmed.substring(0, colon).trim()
            val tail = trimmed.substring(colon + 1)
            val tailHasChinese = tail.any { it in '\u4e00'..'\u9fff' }
            if (head.any { it in '\u4e00'..'\u9fff' } && !tailHasChinese) {
                return head
            }
        }
        // 含长串英文/类名的混合文案截到英文串之前。
        val asciiRun = Regex("[A-Za-z][A-Za-z0-9_.]{12,}").find(trimmed)
        if (asciiRun != null && asciiRun.range.first > 0) {
            return trimmed.substring(0, asciiRun.range.first).trimEnd('：', ':', ' ')
                .ifBlank { "操作失败，请重试" }
        }
        return trimmed
    }

    /** 说明页底部版本号（读 PackageInfo，读不到则隐藏该行）。 */
    private fun setupGuideVersion() {
        val tv = findViewById<TextView>(R.id.tvAppVersion) ?: return
        val version = runCatching {
            @Suppress("DEPRECATION")
            packageManager.getPackageInfo(packageName, 0).versionName
        }.getOrNull()
        if (version.isNullOrBlank()) {
            tv.visibility = View.GONE
        } else {
            tv.text = "英语悬浮助手 · 版本 $version"
            tv.visibility = View.VISIBLE
        }
    }

    /** AiStatus 枚举 → 中文；未知值原样显示。 */
    private fun aiStatusLabel(name: String): String = when (name) {
        "DISABLED" -> "未启用"
        "IDLE" -> "空闲"
        "ANALYZING" -> "分析中"
        "TRANSLATING" -> "翻译中"
        "DONE" -> "翻译完成"
        "WAITING_NETWORK" -> "等待网络"
        "FAILED" -> "失败"
        else -> name
    }

    private fun bindStatusCell(dotId: Int, valueId: Int, dotRes: Int, value: String) {
        findViewById<View>(dotId).setBackgroundResource(dotRes)
        findViewById<TextView>(valueId).text = value
    }

    /** 权限格：未授予时 accent_soft 底 + 「去授权」，已授予恢复 surface_2。 */
    private fun bindPermissionCell(
        cellId: Int,
        dotId: Int,
        valueId: Int,
        actionId: Int,
        granted: Boolean
    ) {
        findViewById<View>(cellId).setBackgroundResource(
            if (granted) R.drawable.bg_surface2 else R.drawable.bg_accent_soft
        )
        bindStatusCell(
            dotId = dotId,
            valueId = valueId,
            dotRes = if (granted) R.drawable.dot_mint else R.drawable.dot_accent,
            value = if (granted) "已授予" else "未授予"
        )
        findViewById<View>(actionId).visibility = if (granted) View.GONE else View.VISIBLE
        // 一行布局：未授予时「去授权」已表明状态，隐藏状态值避免挤压标题单字断行
        findViewById<View>(valueId).visibility = if (granted) View.VISIBLE else View.GONE
    }

    // ---- 使用说明折叠（首次默认展开，之后记住选择；首次之后默认折叠） ----

    private fun setupUsageSection() {
        val prefs = getSharedPreferences(PREFS_MAIN_UI, MODE_PRIVATE)
        usageExpanded = if (prefs.contains(KEY_USAGE_EXPANDED)) {
            prefs.getBoolean(KEY_USAGE_EXPANDED, false)
        } else {
            // 首次展开展示，落盘为折叠：下次进入默认折叠，除非用户手动改过。
            prefs.edit().putBoolean(KEY_USAGE_EXPANDED, false).apply()
            true
        }
        applyUsageExpanded(animateChevron = false)
        findViewById<View>(R.id.rowUsageHeader).setOnClickListener {
            usageExpanded = !usageExpanded
            prefs.edit().putBoolean(KEY_USAGE_EXPANDED, usageExpanded).apply()
            applyUsageExpanded(animateChevron = true)
        }
    }

    private fun applyUsageExpanded(animateChevron: Boolean) {
        findViewById<View>(R.id.tvUsage).visibility =
            if (usageExpanded) View.VISIBLE else View.GONE
        val chevron = findViewById<ImageView>(R.id.ivUsageChevron)
        val target = if (usageExpanded) 180f else 0f
        if (animateChevron) {
            chevron.animate().rotation(target).setDuration(200).start()
        } else {
            chevron.rotation = target
        }
    }

    // ---- 视觉小工具 ----

    /**
     * 状态栏/手势条 inset：六页统一避开系统栏，内容不被遮挡。
     * V5.8：此前只有主控页 contentRoot 加了状态栏高度，记忆库/AI设置内嵌页
     * 仅有布局自带的 12dp 顶部 padding，标题大字与状态栏时间重合；
     * 工具/说明页同样未加。现在在根容器统一分发：三页内容根与记忆库/AI
     * 容器都加上动态获取的 systemBars.top（各自原有 padding 作基准，
     * 重复分发不累加）。记忆库/AI 容器在此加、其布局内部 12dp 保留，
     * 独立 Activity 打开时由各自薄壳对 content 容器加同一 inset，
     * 两条路径只走一条，不会出现双倍顶部空白。
     */
    private fun applyWindowInsets() {
        val content = findViewById<View>(R.id.contentRoot)
        val baseBottom = content.paddingBottom
        // 五页顶部目标与各自基准 padding（布局原值，捕获一次防累加）。
        val topTargets = listOf(
            content,
            findViewById<View>(R.id.toolsContentRoot),
            findViewById<View>(R.id.guideContentRoot),
            findViewById<View>(R.id.settingsContentRoot),
            findViewById<View>(R.id.pageMemory),
            findViewById<View>(R.id.pageAi)
        ).map { it to it.paddingTop }
        val pageMemory = findViewById<View>(R.id.pageMemory)
        val pageAi = findViewById<View>(R.id.pageAi)
        val capsule = findViewById<View>(R.id.navCapsule)
        val root = findViewById<View>(R.id.rootFrame)
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            windowBottomInset = bars.bottom
            topTargets.forEach { (view, baseTop) ->
                view.updatePadding(top = baseTop + bars.top)
            }
            content.updatePadding(bottom = baseBottom)
            // 胶囊悬浮于手势条之上；内嵌页底部留白避开胶囊。
            val density = resources.displayMetrics.density
            (capsule.layoutParams as? FrameLayout.LayoutParams)?.let { params ->
                params.bottomMargin = (14f * density).toInt() + bars.bottom
                capsule.layoutParams = params
            }
            val pageBottomPad = (92f * density).toInt() + bars.bottom
            pageMemory.updatePadding(bottom = pageBottomPad)
            pageAi.updatePadding(bottom = pageBottomPad)
            insets
        }
    }

    /** 页面切换 shared-axis：位移约 30dp + 淡入，250ms。 */
    private fun applySharedAxisTransition() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(
                OVERRIDE_TRANSITION_OPEN,
                R.anim.slide_in_right,
                R.anim.slide_out_left
            )
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(R.anim.slide_in_right, R.anim.slide_out_left)
        }
    }

    /** 步骤说明中「按钮名」accent 色 + 加粗。 */
    private fun highlightQuotedButtons(vararg ids: Int) =
        highlightQuotedButtonsIn(window.decorView, *ids)

    private fun highlightQuotedButtonsIn(root: View, vararg ids: Int) {
        val accent = AppSettings.current.accentColor
        for (id in ids) {
            val textView = root.findViewById<TextView>(id) ?: continue
            val raw = textView.text?.toString() ?: continue
            val spannable = SpannableString(raw)
            var from = 0
            while (true) {
                val open = raw.indexOf('「', from)
                if (open < 0) break
                val close = raw.indexOf('」', open)
                if (close < 0) break
                spannable.setSpan(
                    ForegroundColorSpan(accent), open, close + 1,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
                spannable.setSpan(
                    StyleSpan(Typeface.BOLD), open, close + 1,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
                from = close + 1
            }
            textView.text = spannable
        }
    }

    /** 底部胶囊 Snackbar：surface_2 底 + outline 描边，替代手动添加磁贴的长 Toast。 */
    private fun showCapsuleSnackbar(
        message: String,
        actionLabel: String? = null,
        action: (() -> Unit)? = null
    ) {
        val root = findViewById<View>(R.id.rootFrame)
        val snackbar = Snackbar.make(root, message, 6000)
        if (actionLabel != null && action != null) {
            snackbar.setAction(actionLabel) { action() }
            snackbar.setActionTextColor(AppSettings.current.accentColor)
        }
        val density = resources.displayMetrics.density
        val capsule = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 999f * density
            setColor(ContextCompat.getColor(this@MainActivity, R.color.surface_2))
            setStroke(
                (1f * density).toInt().coerceAtLeast(1),
                ContextCompat.getColor(this@MainActivity, R.color.outline)
            )
        }
        snackbar.view.background = capsule
        snackbar.setTextColor(ContextCompat.getColor(this, R.color.text_1))
        snackbar.view.findViewById<TextView>(
            com.google.android.material.R.id.snackbar_text
        )?.maxLines = 4
        (snackbar.view.layoutParams as? ViewGroup.MarginLayoutParams)?.let { params ->
            val margin = (16f * density).toInt()
            params.setMargins(margin, margin, margin, margin + windowBottomInset)
            if (params is FrameLayout.LayoutParams) params.gravity = Gravity.BOTTOM
            snackbar.view.layoutParams = params
        }
        snackbar.show()
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    companion object {
        private val NAV_NAMES = arrayOf("主控", "记忆库", "工具", "AI设置", "说明", "设置")
        private const val PAGE_HOME = 0
        private const val PAGE_MEMORY = 1
        private const val PAGE_TOOLS = 2
        private const val PAGE_AI = 3
        private const val PAGE_GUIDE = 4
        private const val PAGE_SETTINGS = 5

        /** 滑动预览后页面数据刷新防抖（停稳后执行，松手确认则立即）。 */
        private const val PAGE_REFRESH_DEBOUNCE_MS = 500L

        /** 点按切页数据刷新合并窗口：只延后重活，页面立即切换。 */
        private const val PAGE_TAP_REFRESH_DEBOUNCE_MS = 150L

        /** V7.0 背景采样扩边（dp，钳到胶囊 bounds 内）。 */
        private const val BACKDROP_EXPAND_DP = 32f

        /** V7.0 背景降采样倍率（0.5x）。 */
        private const val BACKDROP_DOWNSAMPLE = 0.5f

        /** V7.0 亮度采样间隔 / 背景失效节流窗口（ms）。 */
        // V7.1 120->48ms：滚动中快照跟随更紧，减少旧字残留印字（尾帧补刷兜底）。
        private const val BACKDROP_SAMPLE_INTERVAL_MS = 48L

        /** V7.0 亮背景自适应叠白上限（18%）。 */
        private const val BACKDROP_TINT_MAX_ALPHA = 0.18f

        /** 滚动/滑杆监听防重挂标记（tag 值）。 */
        private const val BACKDROP_WATCH_TAG = "backdrop_watch"
        /** 工具页快速翻译输入上限（字），防超长文本拖慢/超 AI 额度。 */
        private const val QUICK_TEXT_MAX_LENGTH = 1000
        private const val PREFS_MAIN_UI = "main_ui"
        private const val KEY_USAGE_EXPANDED = "usage_expanded"

        /** vivo OriginOS 手动添加磁贴路径（低版本/系统弹窗不支持时）。 */
        private const val TILE_MANUAL_HINT =
            "请手动添加：下拉控制中心 → 编辑/自定义 → 在应用快捷功能区找到" +
                "「英语助手悬浮窗」，长按拖入控制中心"
    }
}

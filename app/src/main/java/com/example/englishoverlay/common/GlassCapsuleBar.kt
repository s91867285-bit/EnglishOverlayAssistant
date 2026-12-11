package com.example.englishoverlay.common

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings as AndroidSettings
import android.util.AttributeSet
import android.util.Log
import android.view.Choreographer
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.Toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import com.example.englishoverlay.R
import kotlin.math.abs

/**
 * 玻璃胶囊栏（底部导航常驻选中 / 悬浮窗操作栏共用，真跟手滑动物理）。
 *
 * 深夜词典配色/段布局保留，段底颜色只表状态（朗读 accent 实心、
 * 记忆开 accent_soft+accent 描边、背诵开 ice_soft+ice 描边）。
 * 真跟手滑动/意图判定/松手即时触发/弹簧吸附/scrub 回调全部保留。
 * 互斥置灰段（setSegmentDisabled）点按/长按/滑入松手不触发、回调提示。
 *
 * 性能：Choreographer 帧循环只在触摸/弹簧/淡出/反馈收尾期间运行，
 * 静止零循环零重绘；HighRefresh + ADPF 保留；移除动画/省电时
 * 120ms 线性无形变。
 *
 * 常驻选中导航模式（[persistentSelection]，默认关）：开启后透镜常驻
 * 显示在 [selectedIndex] 段（lensAlpha=1 不淡出，落定后帧循环停止、
 * 静止零重绘）；点按/短滑/滑动松手触发即时、透镜弹簧滑到新选中段
 * 常驻，滑出/取消/互斥置灰段松手弹簧回当前选中段；按下待判定期间
 * 透镜保持在选中段，开始滑动后真跟手照旧。关闭时行为与原悬浮窗
 * 操作栏完全一致（透镜只在滑动/弹簧期间出现，落定后淡出）。
 *
 * V7.0 液态玻璃三档（参数全部读 [AppSettings] glass* 字段、订阅
 * 变化真生效）：完整档 API 33+ 栏与滑块同屏共用一份背景快照
 * （1 次采样、2 次 shader 绘制）做 SDF 边缘折射（三次方衰减）+
 * 约 1px 色散 + 模糊近似 + 饱和度×1.6/亮度+4% + 角度渐变高光边；
 * 简化档 API 31–32 降采样模糊 + 饱和度 + 高光边、无折射；
 * 兜底档 <31/关闭/省电 88% 纯色 + 渐变高光边、不采样。
 * shader 异常或连续掉帧自动降一档（提示一次）不崩。
 * 设置 [backdropCapture] 时采样胶囊下方真实页面（底部导航真折射，
 * 快照四周含折射余量）；未设置时对程序化渐变模拟（悬浮窗，
 * 诚实标注非真折射），参数同样生效。
 * 滑块 Lens 高=栏高-8dp、宽=单格+6dp，更清澈（模糊 0–2dp、
 * 折射×1.5、带宽约 20dp、中心放大 glassMagnify、填充白 10%）；
 * 常驻模式双层裁切：子 View 先以未选中白 72% 绘制，再裁切到
 * 滑块内以选中色放大重绘，选中色严格跟随滑块位置（点击不即时
 * 变色、经过哪个 tab 哪个点亮）。无竖分隔线、无椭圆高光、
 * 无深色圆盘、无均匀白环、无循环呼吸，静止零重绘。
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

    /**
     * V5.7 滑动实时预览回调（默认 null，悬浮窗不设置、行为完全不变）：
     * 拖动判定为滑动后，透镜中心（=手指 x）进入哪个分段，就在该
     * MOVE 事件内同步回调该段下标，调用方可立即切页不等松手；
     * 快速来回滑动逐段回调。松手在胶囊内仍走原触发语义
     * （performClick 确认当前段）；滑出胶囊松手、滑入置灰段松手或
     * 滑动被系统取消时回调 [onDragReverted]，调用方回退到拖动前状态。
     */
    var onDragSegmentChanged: ((Int) -> Unit)? = null

    /** 滑动预览被取消（滑出松手/置灰段松手/ACTION_CANCEL）时回调，见 [onDragSegmentChanged]。 */
    var onDragReverted: (() -> Unit)? = null

    /**
     * V6.0 滑动 scrub 过渡回调（默认 null，悬浮窗不设置、行为完全不变）：
     * 拖动中每个 MOVE、以及松手后透镜弹簧收尾的每一帧，同步回调透镜
     * 中心映射出的连续分段位置（如 1.7 = 第 1、2 段之间 70% 处），
     * 调用方按进度交叉过渡页面，手指滑到哪过渡到哪，零延迟跟随。
     * 回调须零分配/零 IO，以免拖慢滑动帧。
     */
    var onDragScrub: ((Float) -> Unit)? = null

    /**
     * V6.0 scrub 收尾完成回调：松手确认/回退/取消后透镜弹簧落定
     * （或移除动画直接定位）时，先以目标段整数位置回调 [onDragScrub]
     * 再回调本函数，参数为落定段下标，调用方据此精确落定页面。
     */
    var onDragSettleFinished: ((Int) -> Unit)? = null

    /**
     * V6.0 scrub 收尾被新按下打断回调：弹簧收尾途中用户再次按下，
     * 透镜停在当前位置由新触摸接管，调用方清除收尾状态、保留当前
     * 过渡画面，后续点按/滑动从此处平滑接管不跳变。
     */
    var onScrubInterrupted: (() -> Unit)? = null

    /**
     * 可选主题强调色（默认 null = 原样：透镜描边/按压/点按用 text_1、
     * 光晕用白色，底部导航不设置、完全不受影响）。悬浮窗设置后，
     * 透镜描边、边缘光晕、按压与点按扩散改用该色；透镜玻璃渐变填充、
     * 高光斑与全部动效参数不变，只换颜色。
     */
    var accentColor: Int? = null
        set(value) {
            if (field == value) return
            field = value
            pressPaint.color = ColorUtils.setAlphaComponent(value ?: colText1, 30)
            tapPaint.color = value ?: colText1
            invalidate()
        }

    /** 滑动判定/跨段震动反馈开关（默认开，与原行为一致；悬浮窗按设置关）。 */
    var hapticsEnabled: Boolean = true

    /**
     * V8.4 保守渲染（空壳悬浮窗专用）：强制兜底档 Canvas 玻璃，
     * 不走 RuntimeShader、不采样背景位图。真机空壳触摸闪退且
     * runCatching 拦不住（疑原生渲染层），空壳不崩优先于效果。
     */
    var forceFallbackTier: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            backdropDirty = true
            invalidate()
        }

    /** V8.4 触摸/绘制/帧循环异常回调（空壳据此自移除保主进程）。 */
    var onError: (() -> Unit)? = null

    /**
     * V7.2 悬浮窗双层裁切跟随（默认关，应用内常驻模式不依赖此开关）：
     * 开启后滑块可见期间（滑动/弹簧/淡出）子 View 底层以未选中
     * 白 72% 绘制、上层裁切到滑块内以各段原语义色放大重绘，
     * 选中点亮严格跟随滑块位置；滑块淡出后恢复原色原样。
     * 不改变触发语义：滑到哪松手立即触发该段（容差横 ±24dp/
     * 纵 ±28dp），不等弹簧落定、不需停留，弹簧与触发并行。
     */
    var lensDualLayerFollow: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }

    /**
     * 真折射背景采样回调（默认 null = 程序化渐变模拟，悬浮窗用）。
     * 应用内设置后，透镜绘制前把胶囊下方页面内容画进背景位图：
     * 参数为目标 Canvas（位图与胶囊同尺寸同坐标）与需采样区域
     * （胶囊坐标系，含折射余量）。回调须零分配意识、只画背景层，
     * 不得画胶囊自身（防递归）。采样只在动画帧/背景失效时发生，
     * 静止零采样零重绘。页面内容大改（切页落定等）后调用
     * [invalidateBackdrop] 刷新一帧。
     */
    var backdropCapture: ((Canvas, Float, Float, Float, Float) -> Unit)? = null
        set(value) {
            field = value
            backdropDirty = true
            invalidate()
        }

    /** 折射渲染器（API 33+ 可用；不可用时 drawGlass 返回 false 回退）。 */
    private val refraction = LiquidGlassRefraction(density)

    /** 背景位图（与胶囊同尺寸，复用；尺寸变化重建）。 */
    private var backdropBitmap: Bitmap? = null
    private val backdropCanvas = Canvas()

    /** 模拟用程序化渐变位图（无 backdropCapture 时，尺寸变化重建）。 */
    private var proceduralBitmap: Bitmap? = null

    /** 背景位图已失效，下次透镜绘制前重新采样一帧。 */
    private var backdropDirty = true

    /** 通知背景内容已变化（如切页落定），下帧透镜重新采样背景。 */
    fun invalidateBackdrop() {
        backdropDirty = true
        // V7.1 整栏失效：旧版只脏透镜区域，栏其余部分保留旧快照
        // 绘制结果，滚动后旧文字残留在胶囊上（印字）。
        invalidate()
    }

    /** 当前弹簧是否在驱动 scrub 过渡（仅滑动松手/回退/回选中段收尾）。 */
    private var scrubSpringActive = false
    private var longPressFired = false

    /** 省电模式（DOWN/attach 时刷新）：兜底档 + 120ms 线性无形变。 */
    private var powerSave = false

    /** 移除动画（DOWN/attach 时刷新）：120ms 线性无形变。 */
    private var reducedMotionCached = false

    /** 线性无形变模式：移除动画或省电。 */
    private val linearMotion: Boolean get() = reducedMotionCached || powerSave

    /** 连续掉帧自动降一档（提示一次后不再重复提示）。 */
    private var autoDowngraded = false
    private var consecutiveSlowFrames = 0

    companion object {
        /** 自动降档提示全进程只弹一次（多栏实例共用）。 */
        private var downgradeToastShown = false
    }

    /** 上次绘制所用设置快照，变化时背景快照失效重采。 */
    private var lastSettings: Settings? = null

    /** 设置订阅协程作用域（attach 建、detach 取消）。 */
    private var settingsScope: CoroutineScope? = null

    /** 触点光：半径 56dp 白 18%，120ms 入 / 350ms 出，裁切在胶囊内。 */
    private var touchLightAlpha = 0f
    private var touchLightX = 0f
    private var touchLightY = 0f

    /** 到位图标弹跳（1.08）状态。 */
    private var bounceIndex = -1
    private var bounceProgress = 1f

    /** 线性收尾（移除动画/省电）：120ms 线性插值代替弹簧。 */
    private var linearFromX = 0f
    private var linearStartMs = 0L

    /** 刷新省电/移除动画环境状态（不每帧查系统服务）。 */
    private fun refreshEnvironment() {
        reducedMotionCached = reducedMotion()
        powerSave = runCatching {
            (context.getSystemService(Context.POWER_SERVICE) as? PowerManager)
                ?.isPowerSaveMode == true
        }.getOrDefault(false)
    }

    /** 当前玻璃档位（设置 + API + 省电 + shader 失败 + 自动降档）。 */
    private fun effectiveTier(settings: Settings): GlassTier =
        if (forceFallbackTier) GlassTier.FALLBACK else LiquidGlassMath.glassTier(
            settings.glassMode, Build.VERSION.SDK_INT, powerSave,
            refraction.shaderFailed, autoDowngraded
        )

    private fun reducedMotion(): Boolean = runCatching {
        AndroidSettings.Global.getFloat(
            context.contentResolver, AndroidSettings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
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

    /** 按下抬起：滑动中弹簧趋向 1.14（k=500/ζ=0.6），松开回 1.0（k=350/ζ=0.55）。 */
    private var pressScale = 1f
    private var pressScaleVelocity = 0f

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
    // 被按段收缩（文字/图标强调）：V6.9 非等比弹簧形变 ζx=0.6/ζy=0.7
    private var pressSegScale = 1f
    private var pressSegScaleY = 1f
    private var pressSegVelocityX = 0f
    private var pressSegVelocityY = 0f
    private val springOut = FloatArray(2)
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
    /** 拖动时手指映射出的追赶目标；透镜只以弹簧连续趋向它，永不瞬移。 */
    private var dragTargetX = 0f
    /** 拖动追赶中的透镜实际速度 px/s（形变与松手初速度都以它为准）。 */
    private var lensVelocityX = 0f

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

    /**
     * V5.9 帧回调防重复投递：同一 FrameCallback 同时只允许一份在
     * Choreographer 队列中。快速点按打断/重启帧循环时，若旧回调
     * 尚未执行又投一份，会出现双帧步进（动画变速/抖动）；
     * postFrame() 统一入口凭此标志去重，回调入口先清标志。
     */
    private var frameCallbackPosted = false
    private var lastFrameTimeNanos = 0L
    private val frameCallback = Choreographer.FrameCallback { frameTimeNanos ->
        frameCallbackPosted = false
        // V8.1 帧循环全包裹：触摸后动画帧异常只停循环降级不闪退。
        runCatching { onAnimationFrame(frameTimeNanos) }.onFailure { e ->
            Log.e("GlassCapsuleBar", "animation frame failed", e)
            frameLoopRunning = false
            runCatching { endAnimationHints() }
            runCatching { onError?.invoke() }
        }
    }

    /** 帧循环统一投递入口：已有一份在队列中则不重复投。 */
    private fun postFrame() {
        if (!frameLoopRunning || frameCallbackPosted) return
        frameCallbackPosted = true
        Choreographer.getInstance().postFrameCallback(frameCallback)
    }

    /** 是否正在触摸滑动或播放滑块动画（面板展开动画结束清票判断用）。 */
    val isTouchingOrAnimating: Boolean
        get() = touching || frameLoopRunning || tapActive

    /**
     * 常驻选中导航模式（默认关）。开启后透镜常驻显示在 [selectedIndex]
     * 段不淡出；开启瞬间（已 layout 且未滑动跟手时）直接定位到选中段，
     * 未 layout 则记住、onLayout 后定位。关闭后透镜隐藏，恢复原行为。
     */
    var persistentSelection: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            if (value) {
                selectedIndex = clampedIndex(selectedIndex)
                when {
                    !hasLayout() -> pendingSelectionSnap = true
                    // 滑动跟手中不抢透镜：松手落定逻辑会常驻到选中段
                    sliding -> Unit
                    else -> snapLensTo(selectedIndex)
                }
            } else {
                pendingSelectionSnap = false
                if (!touching) {
                    springActive = false
                    fadeActive = false
                    lensAlpha = 0f
                    invalidateLens()
                }
            }
        }

    /** 当前选中段（常驻模式下透镜所在段；对外只读，默认 0）。 */
    var selectedIndex: Int = 0
        private set

    /** 未 layout 时记住的待定位标记：onLayout 后直接定位到选中段。 */
    private var pendingSelectionSnap = false

    /**
     * 程序化切换选中段：透镜弹簧滑到该段并常驻显示（不淡出）；
     * [animate]=false、移除动画或尚未 layout 时直接定位（未 layout
     * 先记住，onLayout 后定位）。仅常驻模式开启时移动透镜；关闭时
     * 只记录选中段，之后开启常驻模式会定位到该段。
     */
    fun setSelectedIndex(index: Int, animate: Boolean = true) {
        // 程序化/点按切换接管透镜：取消 scrub 收尾驱动，页面走点按过渡。
        scrubSpringActive = false
        val previous = selectedIndex
        selectedIndex = clampedIndex(index)
        if (!persistentSelection) return
        if (!hasLayout()) {
            pendingSelectionSnap = true
            return
        }
        if (!animate) {
            snapLensTo(selectedIndex)
            return
        }
        refreshEnvironment()
        if (lensAlpha <= 0.01f || lensWidth <= 0f) {
            // 透镜当前不可见：从旧选中段出发弹簧滑到新段，不从边缘飞入
            val from = clampedIndex(previous)
            lensCenterX = segmentCenter(from)
            lensWidth = segmentLensWidth(from)
            lensAlpha = 1f
        }
        startSpringTo(selectedIndex, 0f)
    }

    private fun startFrameLoop() {
        if (frameLoopRunning) {
            postFrame()
            return
        }
        frameLoopRunning = true
        lastFrameTimeNanos = 0L
        postFrame()
    }

    private fun stopFrameLoop() {
        if (!frameLoopRunning && !frameCallbackPosted) return
        frameLoopRunning = false
        frameCallbackPosted = false
        Choreographer.getInstance().removeFrameCallback(frameCallback)
    }

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL; color = colSurface2
    }
    // 渐变缓存（onSizeChanged 建，onDraw 零分配；Matrix 平移/缩放复用）
    private var barGradient: LinearGradient? = null
    private var rimGradient: LinearGradient? = null
    private var sheenGradient: LinearGradient? = null
    private var bottomShadowGradient: LinearGradient? = null
    private var touchLightGradient: RadialGradient? = null
    private val gradientMatrix = Matrix()
    /** 角度渐变高光边（简化/兜底档 Canvas 路径；完整档在 shader 内）。 */
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = dpF(1.2f)
    }
    /** 3dp 内柔光（简化/兜底档）：贴边内侧宽描边低 alpha。 */
    private val innerGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = dpF(3f); color = Color.WHITE
    }
    /** 顶部 35% 极柔反光（简化/兜底档）。 */
    private val sheenPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    /** 接触阴影（0/1/3 黑 25% 近似：偏移填充，避开 HW shadowLayer 兼容问题）。 */
    private val contactShadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL; color = Color.BLACK
    }
    /** 滑块投影：偏移扩散填充，按下抬起时变大变深。 */
    private val lensShadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL; color = Color.BLACK
    }
    /** 简化档背景绘制（降采样模糊 + 饱和度/亮度 ColorMatrix）。 */
    private val backdropPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        isFilterBitmap = true
    }
    private val saturationMatrix = ColorMatrix()
    private val segFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val segStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = dpF(1f)
    }
    private val pressPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL; color = ColorUtils.setAlphaComponent(colText1, 30)
    }
    private val tapPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL; color = colText1
    }
    private val touchLightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    /** 双层裁切图层画笔：底层强制未选中白 72%，上层选中色。 */
    private val baseTintPaint = Paint().apply {
        colorFilter = PorterDuffColorFilter(0xB8FFFFFF.toInt(), PorterDuff.Mode.SRC_IN)
    }
    private val selectedTintPaint = Paint()
    /** V8.5 双层裁切挖空画笔：透镜内先擦除底层副本，只留点亮层，杜绝重影。 */
    private val lensClearPaint = Paint().apply {
        xfermode = android.graphics.PorterDuffXfermode(PorterDuff.Mode.CLEAR)
    }
    private var selectedTintColor = 0
    private val capsuleRect = RectF()
    private val segRect = RectF()
    private val lensRect = RectF()
    private val shadowRect = RectF()
    private val clipPath = Path()
    private val lensClipPath = Path()
    private val pressRect = RectF()
    private val backdropSrcRect = Rect()
    private val backdropDstRect = RectF()
    /** 简化档降采样模糊位图（栏 1/4、滑块 1/2 分开复用防互相重建）。 */
    /** V7.1 级联降采样中间位图（1/2、1/4、1/8 逐级减半平均）。 */
    private val blurCascade = arrayOfNulls<Bitmap>(3)
    private val blurCanvas = Canvas()

    init {
        refreshEnvironment()
        setWillNotDraw(false)
        isClickable = true
        isFocusable = false
        // 两层阴影近似：环境阴影（约 0/10/28 黑 28%）走 elevation +
        // 圆角 outline + ambient/spot 阴影色，接触阴影（0/1/3 黑 25%）
        // 在 onDraw 用下偏移填充补一层。Canvas 阴影会被视图边界
        // 裁切、画不出栏外，故不假装纯 Canvas 两层。
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, view.height / 2f)
            }
        }
        clipToOutline = false
        // V8.3 大透镜溢出：本栏不裁切子内容/透镜
        clipChildren = false
        clipToPadding = false
        if (Build.VERSION.SDK_INT >= 28) {
            outlineAmbientShadowColor = 0x47000000 // 黑 28%
            outlineSpotShadowColor = 0x40000000 // 黑 25%
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w == 0 || h == 0) return
        capsuleRect.set(dpF(0.5f), dpF(0.5f), w - dpF(0.5f), h - dpF(0.5f))
        // 兜底档纯色底：88% 不透明墨蓝渐变（不采样）
        barGradient = LinearGradient(
            0f, 0f, 0f, h.toFloat(),
            intArrayOf(0xE02E3D57.toInt(), 0xE0141E30.toInt()),
            null, Shader.TileMode.CLAMP
        )
        // 角度渐变高光边近似（对角线性）：左上白 70% → 两侧 8% → 右下 35%
        rimGradient = LinearGradient(
            0f, 0f, w.toFloat(), h.toFloat(),
            intArrayOf(0xB3FFFFFF.toInt(), 0x14FFFFFF, 0x59FFFFFF),
            floatArrayOf(0f, 0.5f, 1f), Shader.TileMode.CLAMP
        )
        // 顶部 35% 极柔反光：纵向渐隐，无椭圆高光斑
        sheenGradient = LinearGradient(
            0f, 0f, 0f, h * 0.35f,
            intArrayOf(0x1AFFFFFF, 0x00FFFFFF),
            null, Shader.TileMode.CLAMP
        )
        // 底内阴影：单位高度渐变，绘制时 Matrix 缩放到目标矩形底部
        bottomShadowGradient = LinearGradient(
            0f, 0f, 0f, 1f,
            intArrayOf(0x00000000, 0x2E000000),
            null, Shader.TileMode.CLAMP
        )
        // 触点光：单位半径径向渐变，绘制时 Matrix 缩放到 56dp
        touchLightGradient = RadialGradient(
            0f, 0f, 1f,
            intArrayOf(0x2EFFFFFF, 0x00FFFFFF),
            null, Shader.TileMode.CLAMP
        )
        clipPath.reset()
        clipPath.addRoundRect(capsuleRect, h / 2f, h / 2f, Path.Direction.CW)
        // 尺寸变化：背景/程序化/模糊位图失效，下次绘制按新尺寸重建采样
        backdropDirty = true
        proceduralBitmap = null
        blurCascade.fill(null)
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        // V8.4 此前未包裹：段缓存刷新异常只降级不闪退。
        runCatching { onLayoutInternal(changed, left, top, right, bottom) }
            .onFailure { e ->
                Log.e("GlassCapsuleBar", "onLayout failed", e)
                runCatching { onError?.invoke() }
            }
    }

    private fun onLayoutInternal(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        val row = getChildAt(0) as? ViewGroup ?: return
        if (segmentViews.size != row.childCount) {
            segmentViews = Array(row.childCount) { row.getChildAt(it) }
        } else {
            for (i in segmentViews.indices) segmentViews[i] = row.getChildAt(i)
        }
        if (persistentSelection && segmentViews.isNotEmpty()) {
            selectedIndex = clampedIndex(selectedIndex)
            when {
                pendingSelectionSnap -> {
                    // 未 layout 时记住的选中段：layout 后直接定位常驻
                    pendingSelectionSnap = false
                    snapLensTo(selectedIndex)
                }
                sliding -> Unit // 真跟手中不抢透镜，松手落定常驻
                springActive -> {
                    // 尺寸变化中弹簧进行：目标跟随新段位坐标
                    springTargetX = segmentCenter(selectedIndex)
                    springTargetWidth = segmentLensWidth(selectedIndex)
                }
                // 静止/待判定/点按扩散：透镜定位在选中段常驻
                // （含 detach 后重新 layout 恢复显示、尺寸变化后对齐）
                else -> snapLensTo(selectedIndex)
            }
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

    /**
     * 透镜中心 x 映射为连续分段位置：相邻段中心之间线性插值，
     * 端段中心之外钳制到 0 / lastIndex。段宽不等时同样连续无跳变。
     */
    private fun fractionalSegmentPosition(centerX: Float): Float {
        val segs = segmentViews
        if (segs.isEmpty()) return 0f
        if (segs.size == 1) return 0f
        val firstCenter = segmentCenter(0)
        val lastCenter = segmentCenter(segs.lastIndex)
        if (centerX <= firstCenter) return 0f
        if (centerX >= lastCenter) return segs.lastIndex.toFloat()
        for (i in 0 until segs.lastIndex) {
            val c0 = segmentCenter(i)
            val c1 = segmentCenter(i + 1)
            if (centerX in c0..c1) {
                val t = if (c1 > c0) (centerX - c0) / (c1 - c0) else 0f
                return i + t
            }
        }
        return segmentIndexAt(centerX).coerceAtLeast(0).toFloat()
    }

    /** 滑块宽 = 单格宽 + 6dp（V7.0 Lens 比格子略宽，盖住相邻边缘）。 */
    private fun segmentLensWidth(index: Int): Float {
        val v = segmentViews.getOrNull(index) ?: return dpF(54f)
        return v.width + dpF(6f)
    }

    /**
     * 只脏滑块新旧位置并集（纵向整高，横向并集），避免整胶囊重绘；
     * 滑块消失后脏区回到上一帧位置，保证残影被擦除。
     */
    private fun invalidateLens() {
        // V8.3 大透镜溢出栏外：整栏+父级失效防残影
        if (AppSettings.current.glassLensSize > 1.02f) {
            invalidate()
            (parent as? View)?.invalidate()
            lastLensDirtyLeft = -1f
            lastLensDirtyRight = -1f
            return
        }
        if (width == 0 || height == 0) {
            invalidate()
            return
        }
        val pad = dpF(18f)
        val half = lensWidth * lensStretch *
            AppSettings.current.glassLensSize.coerceIn(0.70f, 1.80f) / 2f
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
    private fun applySegmentScale(index: Int, scale: Float) =
        applySegmentScale(index, scale, scale)

    /** 非等比缩放（V6.9 液态形变：横纵弹簧阻尼不同，节奏错开）。 */
    private fun applySegmentScale(index: Int, scaleX: Float, scaleY: Float) {
        val v = segmentViews.getOrNull(index) ?: return
        if (abs(v.scaleX - scaleX) > 0.0005f) v.scaleX = scaleX
        if (abs(v.scaleY - scaleY) > 0.0005f) v.scaleY = scaleY
    }

    /**
     * 被按段非等比弹簧一步：刚度/阻尼读设置（glassSpring*），
     * 纵向阻尼比横向大 0.08，横纵回弹节奏错开；趋向 [target]。
     * 线性模式（移除动画/省电）直接定位无形变。
     */
    private fun stepPressSegSpring(index: Int, target: Float, dtSec: Float) {
        if (linearMotion) {
            pressSegScale = target
            pressSegScaleY = target
            pressSegVelocityX = 0f
            pressSegVelocityY = 0f
            applySegmentScale(index, target, target)
            return
        }
        val settings = AppSettings.current
        LiquidGlassMath.springStep(
            pressSegScale, pressSegVelocityX, target,
            settings.glassSpringStiffness, settings.glassSpringDamping,
            dtSec, springOut
        )
        pressSegScale = springOut[0]
        pressSegVelocityX = springOut[1]
        LiquidGlassMath.springStep(
            pressSegScaleY, pressSegVelocityY, target,
            settings.glassSpringStiffness,
            (settings.glassSpringDamping + 0.08f).coerceAtMost(1f),
            dtSec, springOut
        )
        pressSegScaleY = springOut[0]
        pressSegVelocityY = springOut[1]
        applySegmentScale(index, pressSegScale, pressSegScaleY)
    }

    /**
     * 透镜按下抬起弹簧一步：抬起（target>1）k=500/ζ=0.6，
     * 松开回落 k=350/ζ=0.55；线性模式直接定位（无抬起形变，
     * target 已由调用方压回 1）。
     */
    private fun stepPressScaleSpring(target: Float, dtSec: Float) {
        if (linearMotion) {
            pressScale = target
            pressScaleVelocity = 0f
            return
        }
        val lifting = target > 1f
        LiquidGlassMath.springStep(
            pressScale, pressScaleVelocity, target,
            if (lifting) LiquidGlassTuning.PRESS_LIFT_STIFFNESS
            else LiquidGlassTuning.PRESS_RELEASE_STIFFNESS,
            if (lifting) LiquidGlassTuning.PRESS_LIFT_DAMPING
            else LiquidGlassTuning.PRESS_RELEASE_DAMPING,
            dtSec, springOut
        )
        pressScale = springOut[0]
        pressScaleVelocity = springOut[1]
    }

    private fun resetSegmentScales() {
        for (v in segmentViews) {
            if (v.scaleX != 1f || v.scaleY != 1f) {
                v.scaleX = 1f
                v.scaleY = 1f
            }
        }
        pressSegScale = 1f
        pressSegScaleY = 1f
        pressSegVelocityX = 0f
        pressSegVelocityY = 0f
    }

    // ---------------- 绘制（零分配） ----------------

    /** 背景快照四周余量 px：折射/色散能采到栏外像素（上限 24dp）。 */
    private fun backdropMarginPx(settings: Settings): Float =
        dpF(settings.glassRefractionDp * 1.5f + settings.glassDispersionDp + 2f)
            .coerceAtMost(dpF(24f))

    /**
     * 准备背景快照位图（栏与滑块共用一份，同屏只采样 1 次）：
     * 有 [backdropCapture] 时采样胶囊下方真实页面（真折射，只在
     * 动画帧或背景失效时采样，静止复用上一帧）；无回调时用程序化
     * 渐变（悬浮窗模拟）。位图比胶囊四周多一圈折射余量，
     * 视图坐标 (0,0) 对应位图 (margin, margin)；回调收到的
     * clip 区域为胶囊坐标系（含负余量）。尺寸/余量变化才重建。
     * 失败返回 null，调用方降档兜底。
     */
    private fun prepareBackdropBitmap(settings: Settings): Bitmap? {
        if (width == 0 || height == 0) return null
        val margin = backdropMarginPx(settings)
        val bmpW = width + (margin * 2).toInt()
        val bmpH = height + (margin * 2).toInt()
        val capture = backdropCapture
        if (capture == null) {
            var bitmap = proceduralBitmap
            if (bitmap == null || bitmap.width != bmpW || bitmap.height != bmpH) {
                bitmap = LiquidGlassRefraction.createProceduralBackdrop(bmpW, bmpH)
                proceduralBitmap = bitmap
            }
            return bitmap
        }
        var bitmap = backdropBitmap
        if (bitmap == null || bitmap.width != bmpW || bitmap.height != bmpH) {
            bitmap = runCatching {
                Bitmap.createBitmap(bmpW, bmpH, Bitmap.Config.ARGB_8888)
            }.getOrNull() ?: return null
            backdropBitmap = bitmap
            backdropDirty = true
        }
        if (frameLoopRunning || backdropDirty) {
            backdropCanvas.setBitmap(bitmap)
            val saved = backdropCanvas.save()
            // 预平移余量：回调按胶囊坐标系 clip/绘制，落到位图余量内
            backdropCanvas.translate(margin, margin)
            runCatching {
                capture(backdropCanvas, -margin, -margin, width + margin, height + margin)
            }
            backdropCanvas.restoreToCount(saved)
            backdropCanvas.setBitmap(null)
            backdropDirty = false
        }
        return bitmap
    }

    /**
     * 绘制一块液态玻璃（栏或滑块）并返回是否成功走采样路径。
     * 完整档 shader 折射；简化档降采样模糊 + 饱和度/亮度 +
     * Canvas 高光边（无折射）；兜底档 88% 纯色 + 渐变高光边
     * （不采样，[backdrop] 传 null 亦可）。
     * [isLens] 区分滑块参数：模糊 0–2dp、折射×1.5、带宽约 20dp、
     * 中心放大、填充白 10%、高光边 1.5dp 更亮；按下抬起时
     * 折射×1.3、模糊归 0。栏：模糊 glassBlurDp、饱和度×1.6、
     * 亮度+4%、叠白 glassTintOpacity、高光边 1.2dp。
     */
    private fun drawGlassSurface(
        canvas: Canvas, rect: RectF, corner: Float, alpha: Float,
        isLens: Boolean, settings: Settings, tier: GlassTier, backdrop: Bitmap?
    ) {
        val lift = if (isLens) (pressScale - 1f).coerceIn(0f, 0.14f) / 0.14f else 0f
        val refractionDp = settings.glassRefractionDp * (if (isLens) 1.5f else 1f) *
            (1f + 0.3f * lift)
        val edgeBandDp = if (isLens) maxOf(settings.glassEdgeBandDp, 20f)
            else settings.glassEdgeBandDp
        val blurDp = if (isLens) {
            // V7.1 滑块模糊下限 0.8dp：旧版可为 0，放大 1.08 后
            // 滑块下整字锐利印入；抬起时仍按规格归 0 变清澈。
            // V8.7 印字回归：透镜模糊下限抬到 1.6dp、抬起也不归零
            // （保留 0.8dp），挖空露底后采样文字不得锐利成字。
            maxOf((settings.glassBlurDp * 0.2f).coerceIn(0f, 2f), 1.6f) *
                (1f - 0.5f * lift)
        } else settings.glassBlurDp
        val rimWidthDp = if (isLens) LiquidGlassTuning.LENS_RIM_WIDTH_DP
            else LiquidGlassTuning.RIM_WIDTH_DP
        val rimStrength = settings.glassRimStrength * (if (isLens) 1.25f else 1f)
        if (tier == GlassTier.FULL && backdrop != null) {
            val drawn = refraction.drawGlass(
                canvas, rect, corner, alpha,
                GlassDrawParams(
                    refractionPx = dpF(refractionDp),
                    edgeBandPx = dpF(edgeBandDp),
                    blurPx = dpF(blurDp),
                    dispersionPx = dpF(settings.glassDispersionDp) *
                        (if (isLens) 1.5f else 1f),
                    fillWhite = if (isLens) 0.10f else settings.glassTintOpacity,
                    rimWidthPx = dpF(rimWidthDp),
                    rimStrength = rimStrength,
                    magnify = if (isLens) settings.glassMagnify else 1f,
                    saturation = if (isLens) 1.25f else 1.6f,
                    brightness = if (isLens) 0.02f else 0.04f,
                    // V7.1 防印字对比度压制：栏 0.45、滑块 0.28，
                    // 随色调设置微调（色调越大压制越强）。
                    // V8.7 压制加强：栏 0.62、透镜 0.45（V7.1 为
                    // 0.45/0.28，V8.5 挖空后透镜内采样全露须更强）。
                    suppress = (if (isLens) 0.45f else 0.62f) +
                        settings.glassTintOpacity * 0.5f
                ),
                backdrop, backdropMarginPx(settings)
            )
            if (drawn) return
            // shader 异常：shaderFailed 已置位，本帧起自动降简化档
        }
        if (tier != GlassTier.FALLBACK && backdrop != null) {
            drawSimplifiedGlass(canvas, rect, corner, alpha, isLens, settings, backdrop)
            return
        }
        drawFallbackGlass(canvas, rect, corner, alpha, isLens, settings, rimWidthDp, rimStrength)
    }

    /**
     * 简化档：背景快照降采样到 1/4 再放大绘制近似模糊（滑块
     * 降采样更轻、更清澈），ColorMatrix 饱和度×1.6/亮度+4%
     * （滑块 1.25/+2%），叠白与高光边同完整档语义，无折射无色散。
     */
    private fun drawSimplifiedGlass(
        canvas: Canvas, rect: RectF, corner: Float, alpha: Float,
        isLens: Boolean, settings: Settings, backdrop: Bitmap
    ) {
        val margin = backdropMarginPx(settings)
        val saved = canvas.save()
        val path = if (isLens) lensClipPath else clipPath
        if (isLens) {
            path.reset()
            path.addRoundRect(rect, corner, corner, Path.Direction.CW)
        }
        canvas.clipPath(path)
        // V7.1 降采样倍率随模糊设置：栏模糊越大降得越狠
        // （默认 10dp -> 1/8），滑块保持 1/2 更清澈。
        // V8.7 简化档透镜也级联到 1/4（旧 1/2 字形仍可辨）。
        val divisor = if (isLens) 4 else when {
            settings.glassBlurDp <= 2f -> 2
            settings.glassBlurDp <= 6f -> 4
            else -> 8
        }
        val smallW = (backdrop.width / divisor).coerceAtLeast(1)
        val smallH = (backdrop.height / divisor).coerceAtLeast(1)
        saturationMatrix.setSaturation(if (isLens) 1.25f else 1.6f)
        val bright = if (isLens) 5f else 10f // 约 +2% / +4%（0–255 偏移）
        saturationMatrix.postConcat(
            ColorMatrix(floatArrayOf(
                1f, 0f, 0f, 0f, bright,
                0f, 1f, 0f, 0f, bright,
                0f, 0f, 1f, 0f, bright,
                0f, 0f, 0f, 1f, 0f
            ))
        )
        backdropPaint.colorFilter = ColorMatrixColorFilter(saturationMatrix)
        backdropPaint.alpha = (alpha * 255f).toInt().coerceIn(0, 255)
        // V7.1 级联减半降采样：旧版单步 1/4 双线性只抽稀疏像素、
        // 不做面积平均，粗笔画文字混叠成锐利残影透过（印字主因）。
        // 逐级 1/2->1/4->1/8 每级平均，笔画真正抹开；饱和度矩阵
        // 只在第一级应用，避免逐级叠加过饱和。
        var level: Bitmap? = backdrop
        var levelDivisor = 1
        var cascadeOk = true
        while (levelDivisor < divisor) {
            val nextDivisor = levelDivisor * 2
            val idx = when (nextDivisor) { 2 -> 0; 4 -> 1; else -> 2 }
            val tw = (backdrop.width / nextDivisor).coerceAtLeast(1)
            val th = (backdrop.height / nextDivisor).coerceAtLeast(1)
            var target = blurCascade[idx]
            if (target == null || target.width != tw || target.height != th) {
                target = runCatching {
                    Bitmap.createBitmap(tw, th, Bitmap.Config.ARGB_8888)
                }.getOrNull()
                blurCascade[idx] = target
            }
            val src = level
            if (target == null || src == null) { cascadeOk = false; break }
            blurCanvas.setBitmap(target)
            backdropSrcRect.set(0, 0, src.width, src.height)
            backdropDstRect.set(0f, 0f, tw.toFloat(), th.toFloat())
            if (levelDivisor > 1) backdropPaint.colorFilter = null
            blurCanvas.drawBitmap(src, backdropSrcRect, backdropDstRect, backdropPaint)
            blurCanvas.setBitmap(null)
            level = target
            levelDivisor = nextDivisor
        }
        val small = if (cascadeOk) level else null
        if (small != null && small !== backdrop) {
            backdropSrcRect.set(0, 0, smallW, smallH)
            backdropDstRect.set(-margin, -margin, width + margin, height + margin)
            backdropPaint.colorFilter = null
            canvas.drawBitmap(small, backdropSrcRect, backdropDstRect, backdropPaint)
        } else {
            backdropSrcRect.set(0, 0, backdrop.width, backdrop.height)
            backdropDstRect.set(-margin, -margin, width + margin, height + margin)
            canvas.drawBitmap(backdrop, backdropSrcRect, backdropDstRect, backdropPaint)
            backdropPaint.colorFilter = null
        }
        // V7.1 深色压制层：旧版只有叠白 7%，白字对比度几乎不降、
        // 印字清晰；先压一层底色把背景文字对比打下来，再叠白提亮
        // 玻璃感（栏 0.40、滑块 0.24，随色调设置微调）。
        fillPaint.shader = null
        fillPaint.color = 0xFF0B1020.toInt()
        fillPaint.alpha = (alpha * ((if (isLens) 0.42f else 0.52f) +
            settings.glassTintOpacity * 0.5f) * 255f).toInt().coerceIn(0, 255)
        canvas.drawRect(rect, fillPaint)
        // 叠白（栏 glassTintOpacity / 滑块 10%）
        fillPaint.color = Color.WHITE
        fillPaint.alpha = (alpha * (if (isLens) 0.10f else settings.glassTintOpacity) * 255f)
            .toInt().coerceIn(0, 255)
        canvas.drawRect(rect, fillPaint)
        canvas.restoreToCount(saved)
        drawCanvasRim(canvas, rect, corner, alpha, settings, isLens)
    }

    /** 兜底档：88% 不透明纯色 + 渐变高光边 + 顶部柔反光，不采样。 */
    private fun drawFallbackGlass(
        canvas: Canvas, rect: RectF, corner: Float, alpha: Float,
        isLens: Boolean, settings: Settings, rimWidthDp: Float, rimStrength: Float
    ) {
        if (isLens) {
            fillPaint.shader = null
            fillPaint.color = Color.WHITE
            fillPaint.alpha = (alpha * 0.16f * 255f).toInt().coerceIn(0, 255)
        } else {
            fillPaint.shader = barGradient
            fillPaint.alpha = (alpha * 255f).toInt().coerceIn(0, 255)
        }
        canvas.drawRoundRect(rect, corner, corner, fillPaint)
        fillPaint.shader = null
        drawCanvasRim(canvas, rect, corner, alpha, settings, isLens, rimWidthDp, rimStrength)
    }

    /**
     * Canvas 高光边（简化/兜底档）：角度渐变描边（左上 70% /
     * 两侧 8% / 右下 35%，×glassRimStrength，滑块更亮）+ 3dp
     * 内柔光 + 顶部 35% 极柔反光 + 底内阴影。无均匀白环。
     */
    private fun drawCanvasRim(
        canvas: Canvas, rect: RectF, corner: Float, alpha: Float,
        settings: Settings, isLens: Boolean,
        rimWidthDp: Float = if (isLens) LiquidGlassTuning.LENS_RIM_WIDTH_DP
            else LiquidGlassTuning.RIM_WIDTH_DP,
        rimStrength: Float = settings.glassRimStrength * (if (isLens) 1.25f else 1f)
    ) {
        val saved = canvas.save()
        val path = if (isLens) lensClipPath else clipPath
        if (isLens) {
            path.reset()
            path.addRoundRect(rect, corner, corner, Path.Direction.CW)
        }
        canvas.clipPath(path)
        // 顶部 35% 极柔反光
        sheenPaint.shader = sheenGradient
        sheenPaint.alpha = (alpha * 255f).toInt().coerceIn(0, 255)
        canvas.drawRect(rect.left, rect.top, rect.right, rect.top + rect.height() * 0.35f, sheenPaint)
        sheenPaint.shader = null
        // 底内阴影：底部 30% 渐暗
        gradientMatrix.setScale(1f, rect.height() * 0.3f)
        gradientMatrix.postTranslate(0f, rect.bottom - rect.height() * 0.3f)
        bottomShadowGradient?.setLocalMatrix(gradientMatrix)
        sheenPaint.shader = bottomShadowGradient
        sheenPaint.alpha = (alpha * 255f).toInt().coerceIn(0, 255)
        canvas.drawRect(
            rect.left, rect.bottom - rect.height() * 0.3f, rect.right, rect.bottom, sheenPaint)
        sheenPaint.shader = null
        // 3dp 内柔光
        innerGlowPaint.alpha = (alpha * 26f * rimStrength).toInt().coerceIn(0, 255)
        shadowRect.set(
            rect.left + dpF(1.5f), rect.top + dpF(1.5f),
            rect.right - dpF(1.5f), rect.bottom - dpF(1.5f)
        )
        canvas.drawRoundRect(shadowRect, corner, corner, innerGlowPaint)
        canvas.restoreToCount(saved)
        // 角度渐变高光边描边
        rimPaint.shader = rimGradient
        rimPaint.strokeWidth = dpF(rimWidthDp)
        rimPaint.alpha = (alpha * 255f * rimStrength.coerceIn(0f, 1f)).toInt().coerceIn(0, 255)
        canvas.drawRoundRect(rect, corner, corner, rimPaint)
        rimPaint.shader = null
    }

    /** 当前滑块矩形（高=栏高-8dp，速度形变体积守恒，按下抬起放大）。 */
    private fun computeLensRect(): Boolean {
        if (lensAlpha <= 0.01f || lensWidth <= 0f || width == 0 || height == 0) return false
        val stretch = if (linearMotion) 1f else lensStretch
        // V8.3 滑块大小 70%–180%：宽高同步缩放，可超出功能格与栏高溢出。
        val sizeScale = AppSettings.current.glassLensSize.coerceIn(0.70f, 1.80f)
        val w = lensWidth * stretch * pressScale * sizeScale
        val lensH = (height - dpF(8f)).coerceAtLeast(dpF(24f)) *
            pressScale * LiquidGlassMath.volumeScaleY(stretch) * sizeScale
        val lensTop = (height - lensH) / 2f
        lensRect.set(
            lensCenterX - w / 2f, lensTop,
            lensCenterX + w / 2f, lensTop + lensH
        )
        return true
    }

    /** V8.5 当前透镜圆角半径（滑块圆弧度设置，默认 0.55 不再全圆）。 */
    private fun lensCornerRadius(): Float = LiquidGlassMath.lensCornerRadius(
        lensRect.width(), lensRect.height(), AppSettings.current.glassLensCorner
    )

    override fun onDraw(canvas: Canvas) {
        val savedCount = canvas.saveCount
        runCatching { onDrawInternal(canvas) }.onFailure { e ->
            Log.e("GlassCapsuleBar", "onDraw failed", e)
            runCatching { canvas.restoreToCount(savedCount) }
            runCatching { onError?.invoke() }
        }
    }

    private fun onDrawInternal(canvas: Canvas) {
        val frameStartNanos = if (animationHint.isActive) System.nanoTime() else 0L
        super.onDraw(canvas)
        if (width == 0 || height == 0) return
        val settings = AppSettings.current
        if (settings != lastSettings) {
            lastSettings = settings
            backdropDirty = true
        }
        val tier = effectiveTier(settings)
        val corner = height / 2f
        // 接触阴影 0/1/3 黑 25% 近似：下偏移 1dp 填充，栏体覆盖后
        // 只露出底部一线（环境阴影走 elevation+outline，见 init 说明）
        contactShadowPaint.alpha = 64
        shadowRect.set(
            capsuleRect.left, capsuleRect.top + dpF(1f),
            capsuleRect.right, capsuleRect.bottom + dpF(1f)
        )
        canvas.drawRoundRect(shadowRect, corner, corner, contactShadowPaint)
        // 背景快照：栏与滑块共用一份（同屏 1 次采样、2 次绘制）；
        // 兜底档不采样。静止复用上一帧，动画帧/失效时重采。
        val backdrop = if (tier == GlassTier.FALLBACK) null
            else prepareBackdropBitmap(settings)
        val tierToUse = if (tier != GlassTier.FALLBACK && backdrop == null) {
            GlassTier.FALLBACK
        } else tier
        // 底部栏玻璃（无竖分隔线）
        drawGlassSurface(
            canvas, capsuleRect, corner, 1f,
            isLens = false, settings, tierToUse, backdrop
        )
        canvas.save()
        canvas.clipPath(clipPath)
        val segs = segmentViews
        // 段纯色底/描边（悬浮窗状态色，内缩 3dp 胶囊圆角）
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
        // 待判定按压反馈：被触段微亮（触点光另行绘制）
        if (pressGlow > 0.01f && pressIndex in segs.indices) {
            val v = segs[pressIndex]
            val inset = dpF(3f)
            pressRect.set(v.left + inset, inset, v.right - inset, height - inset)
            pressPaint.alpha = (pressGlow * 56f).toInt()
            canvas.drawRoundRect(pressRect, pressRect.height() / 2f, pressRect.height() / 2f, pressPaint)
        }
        // 点按反馈：段内微亮包络（无扫光带、无扩散圆）
        if (tapActive && tapIndex in segs.indices) {
            val v = segs[tapIndex]
            val inset = dpF(3f)
            pressRect.set(v.left + inset, inset, v.right - inset, height - inset)
            val pr = tapProgress.coerceIn(0f, 1f)
            tapPaint.alpha = (kotlin.math.sin(pr * Math.PI).toFloat() * 64f).toInt()
            canvas.drawRoundRect(pressRect, pressRect.height() / 2f, pressRect.height() / 2f, tapPaint)
        }
        canvas.restore() // 段底/反馈裁切结束，透镜溢出不裁切（V8.3）
        // 滑块 Lens（可超出胶囊溢出绘制；投影先行，按下抬起投影变大）
        if (computeLensRect()) {
            val a = lensAlpha.coerceIn(0f, 1f)
            val lift = (pressScale - 1f).coerceIn(0f, 0.14f) / 0.14f
            // 投影两层偏移扩散填充（抬起时扩散/下移/加深）
            val spread = dpF(3f + 6f * lift)
            lensShadowPaint.alpha = (26 + 30 * lift).toInt()
            shadowRect.set(
                lensRect.left - spread, lensRect.top - spread + dpF(2f + 4f * lift),
                lensRect.right + spread, lensRect.bottom + spread + dpF(2f + 4f * lift)
            )
            val lensCorner = lensCornerRadius()
            canvas.drawRoundRect(
                shadowRect, lensCorner + spread, lensCorner + spread,
                lensShadowPaint)
            lensShadowPaint.alpha = (40 + 40 * lift).toInt()
            shadowRect.set(
                lensRect.left - spread / 2f,
                lensRect.top - spread / 2f + dpF(1f + 2f * lift),
                lensRect.right + spread / 2f,
                lensRect.bottom + spread / 2f + dpF(1f + 2f * lift)
            )
            canvas.drawRoundRect(
                shadowRect, lensCorner + spread / 2f, lensCorner + spread / 2f,
                lensShadowPaint)
            drawGlassSurface(
                canvas, lensRect, lensCorner, a,
                isLens = true, settings, tierToUse, backdrop
            )
        }
        // 触点光：半径 56dp 白 18% 径向渐变，裁切在胶囊内
        canvas.save()
        canvas.clipPath(clipPath)
        if (touchLightAlpha > 0.01f) {
            val radius = dpF(56f)
            gradientMatrix.setScale(radius, radius)
            gradientMatrix.postTranslate(touchLightX, touchLightY)
            touchLightGradient?.setLocalMatrix(gradientMatrix)
            touchLightPaint.shader = touchLightGradient
            touchLightPaint.alpha = (touchLightAlpha * 255f).toInt().coerceIn(0, 255)
            canvas.drawCircle(touchLightX, touchLightY, radius, touchLightPaint)
            touchLightPaint.shader = null
        }
        canvas.restore()
        if (frameStartNanos != 0L) animationHint.reportFrame(frameStartNanos)
    }

    /**
     * 双层裁切选中色（常驻模式）：子 View 先以未选中白 72% 绘制
     * （覆盖调用方即时设置的选中色，点击不变色），再裁切到滑块
     * 矩形内以选中色、按 glassMagnify×抬起放大重绘——滑块经过
     * 哪个 tab 哪个点亮放大，严格跟随滑块位置。非恒定模式
     * （悬浮窗操作栏）子 View 原样绘制，状态色不受影响。
     * 代价：常驻模式每帧子 View 绘制两遍（栏面积小，静止零重绘）。
     */
    override fun dispatchDraw(canvas: Canvas) {
        // V8.1 绘制全包裹：触摸后透镜长出走双层裁切绘制，异常降级普通绘制不闪退。
        val savedCount = canvas.saveCount
        runCatching { dispatchDrawInternal(canvas) }.onFailure { e ->
            Log.e("GlassCapsuleBar", "dispatchDraw failed", e)
            runCatching { canvas.restoreToCount(savedCount) }
            runCatching { super.dispatchDraw(canvas) }
            runCatching { onError?.invoke() }
        }
    }

    private fun dispatchDrawInternal(canvas: Canvas) {
        // V7.2：常驻模式恒双层；悬浮窗 lensDualLayerFollow 时滑块
        // 可见期间双层（上层保留各段语义色，不统一染 accent）。
        val dualLayer = segmentViews.isNotEmpty() &&
            (persistentSelection ||
                (lensDualLayerFollow && lensAlpha > 0.01f && computeLensRect()))
        if (!dualLayer) {
            super.dispatchDraw(canvas)
            return
        }
        val settings = AppSettings.current
        // V7.5：悬浮窗（非常驻）底层保留各段语义色不失色，
        // 只有常驻导航底层才强制未选中白 72%。
        baseTintPaint.colorFilter = if (persistentSelection) {
            PorterDuffColorFilter(0xB8FFFFFF.toInt(), PorterDuff.Mode.SRC_IN)
        } else null
        // V8.5 子内容先合成到独立图层：透镜内挖空底层副本再画点亮层。
        // 旧版底层整幅保留、点亮层放大叠加，同一图标文字出现两份
        // 错位重影（透镜越大越明显）；挖空后透镜内只有一份放大内容，
        // 与底层同位置同尺寸、仅中心放大提亮，边缘连续不跳动。
        val compositeLayer = canvas.saveLayer(null, null)
        val baseLayer = canvas.saveLayer(null, baseTintPaint)
        super.dispatchDraw(canvas)
        canvas.restoreToCount(baseLayer)
        if (!computeLensRect()) {
            canvas.restoreToCount(compositeLayer)
            return
        }
        if (persistentSelection) {
            val accent = accentColor ?: settings.accentColor
            if (accent != selectedTintColor) {
                selectedTintColor = accent
                selectedTintPaint.colorFilter =
                    PorterDuffColorFilter(accent, PorterDuff.Mode.SRC_IN)
            }
        } else {
            // 悬浮窗：上层原样语义色（朗读白/记忆青/背诵黄/关闭粉），
            // 只放大点亮，不改色。
            selectedTintPaint.colorFilter = null
            selectedTintColor = 0
        }
        selectedTintPaint.alpha =
            (lensAlpha.coerceIn(0f, 1f) * 255f).toInt().coerceIn(0, 255)
        val corner = lensCornerRadius()
        lensClipPath.reset()
        lensClipPath.addRoundRect(lensRect, corner, corner, Path.Direction.CW)
        val saved = canvas.save()
        canvas.clipPath(lensClipPath)
        // 挖空透镜内底层（alpha 随透镜淡入淡出平滑过渡，不留洞）
        lensClearPaint.alpha =
            (lensAlpha.coerceIn(0f, 1f) * 255f).toInt().coerceIn(0, 255)
        canvas.drawRect(lensRect, lensClearPaint)
        // V8.7 挖空后补深墨压制层：旧版挖空直露透镜玻璃采样，
        // 栏下文字在透镜内锐利印出（印字回归主因之一）。压制层
        // 随透镜 alpha 淡入，点亮层在其上，字形只剩氛围不成字。
        fillPaint.shader = null
        fillPaint.color = 0xFF0B1020.toInt()
        fillPaint.alpha = (lensAlpha.coerceIn(0f, 1f) * 0.34f * 255f)
            .toInt().coerceIn(0, 255)
        canvas.drawRect(lensRect, fillPaint)
        // 放大只取中心放大倍率：按下抬起已缩放透镜矩形本身，
        // 旧版再乘 pressScale 使内容二次放大、与底层错位更重。
        // 锚点=透镜中心，内容绕中心连续放大不漂移。
        val iconScale = settings.glassMagnify
        canvas.scale(iconScale, iconScale, lensRect.centerX(), lensRect.centerY())
        val selectedLayer = canvas.saveLayer(null, selectedTintPaint)
        super.dispatchDraw(canvas)
        canvas.restoreToCount(selectedLayer)
        canvas.restoreToCount(saved)
        canvas.restoreToCount(compositeLayer)
    }

    // ---------------- 动效状态机（V4.4 真跟手） ----------------

    /** 段视图已 layout（段位坐标可用）。 */
    private fun hasLayout(): Boolean = width > 0 && segmentViews.isNotEmpty()

    /** 选中段下标钳制：已知段数时钳到段范围内，未知时只钳下限。 */
    private fun clampedIndex(index: Int): Int =
        if (segmentViews.isNotEmpty()) index.coerceIn(0, segmentViews.lastIndex)
        else index.coerceAtLeast(0)

    /**
     * 透镜直接定位到某段并常驻显示（lensAlpha=1）：取消弹簧/淡出，
     * 拉伸/高光/按压缩放回中性。帧循环若在跑（点按扩散/按压高光
     * 衰减）由其自然收尾停止，静止后零重绘。
     */
    private fun snapLensTo(index: Int) {
        val target = clampedIndex(index)
        springActive = false
        fadeActive = false
        springVelocity = 0f
        lensVelocityX = 0f
        lensCenterX = segmentCenter(target)
        dragTargetX = lensCenterX
        lensWidth = segmentLensWidth(target)
        lensAlpha = 1f
        lensStretch = 1f
        pressScale = 1f
        pressScaleVelocity = 0f
        growFactor = 1f
        bounceProgress = 1f
        backdropDirty = true
        invalidateLens()
    }

    /** 弹簧滑到目标段（初速度按惯性设置缩放）；落定后常驻或淡出由帧循环按模式决定。 */
    private fun startSpringTo(index: Int, initialVelocity: Float, scrubDrive: Boolean = false) {
        springTargetX = segmentCenter(index)
        springTargetWidth = segmentLensWidth(index)
        // V5.9 快速连续点按打断弹簧时保留已有速度（取绝对值较大者），
        // 透镜不因每次点按速度清零而顿挫；方向由新目标弹簧力纠正。
        val kept = if (springActive) springVelocity else 0f
        val chosen = if (kotlin.math.abs(initialVelocity) >= kotlin.math.abs(kept)) {
            initialVelocity
        } else {
            kept
        }
        springVelocity = LiquidGlassMath.inertiaVelocity(
            chosen, AppSettings.current.glassInertia)
        lensVelocityX = springVelocity
        linearFromX = lensCenterX
        linearStartMs = SystemClock.elapsedRealtime()
        springActive = true
        // 只有滑动松手/回退/回选中段的收尾弹簧驱动页面 scrub；
        // 点按/程序化切换的透镜弹簧不驱动，页面走点按过渡动画。
        scrubSpringActive = scrubDrive && onDragScrub != null
        fadeActive = false
        beginAnimationHints()
        startFrameLoop()
    }

    /**
     * 常驻模式透镜弹簧回选中段（长按/点按置灰段/小范围滑出等不触发
     * 松手用）：打断动画后透镜可能不在选中段，弹簧平滑回去不跳变；
     * 已在选中段则无可见动作。移除动画直接定位。
     */
    private fun settleLensToSelected() {
        if (!persistentSelection) return
        if (!hasLayout()) {
            pendingSelectionSnap = true
            return
        }
        refreshEnvironment()
        if (lensAlpha <= 0.01f) {
            snapLensTo(selectedIndex)
            // 透镜不可见直接落定：同步 scrub 到精确段并通知完成，
            // 页面不残留半透明过渡（长按/置灰段松手等路径）。
            if (onDragScrub != null) {
                onDragScrub?.invoke(selectedIndex.toFloat())
                onDragSettleFinished?.invoke(selectedIndex)
            }
        } else {
            // 线性模式由 stepSpring 走 120ms 线性收尾，scrub 同步保留
            startSpringTo(selectedIndex, 0f, scrubDrive = true)
        }
    }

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

    /**
     * 拖动中心映射：端段中心之间 1:1 真跟手，越过两端橡皮筋
     * （越界部分只跟随 0.55），硬钳制在胶囊内 8dp 余量。
     */
    private fun clampLensCenter(x: Float): Float {
        if (segmentViews.isEmpty()) {
            return x.coerceIn(dpF(8f), (width - dpF(8f)).coerceAtLeast(dpF(8f)))
        }
        val rubber = LiquidGlassMath.rubberBand(
            x, segmentCenter(0), segmentCenter(segmentViews.lastIndex))
        return rubber.coerceIn(dpF(8f), (width - dpF(8f)).coerceAtLeast(dpF(8f)))
    }

    /** 各段中心数组（松手投影选段用，触摸路径低频分配可接受）。 */
    private fun segmentCenters(): FloatArray =
        FloatArray(segmentViews.size) { segmentCenter(it) }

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

    /**
     * 速度 -> 目标形变：scaleX = 1+clamp(|v|/vMax,0,0.22)，
     * vMax=1600dp/s；scaleY 体积守恒（见 computeLensRect）。
     * 线性模式无形变恒 1。
     */
    private fun stretchForVelocity(velocityX: Float): Float =
        if (linearMotion) 1f
        else LiquidGlassMath.velocityStretch(velocityX, dpF(1600f))

    /**
     * V7.4 拖动追赶一帧：透镜以弹簧从当前位置连续趋向手指目标，
     * 阻尼按相对速度计算（手指匀速移动时不产生固定滞后），因此
     * 从任意位置按下开始滑都不会瞬移，追赶快但全程连续。
     * 线性模式用指数平滑同样连续收敛，不做形变。
     */
    private fun stepDragChase(dtSec: Float) {
        if (linearMotion) {
            val previous = lensCenterX
            lensCenterX = smoothTowards(lensCenterX, dragTargetX, 28f, dtSec)
            lensVelocityX = if (dtSec > 0f) {
                (lensCenterX - previous) / dtSec
            } else 0f
            return
        }
        val settings = AppSettings.current
        val stiffness = maxOf(settings.glassSpringStiffness, 720f)
        val dampingRatio = maxOf(settings.glassSpringDamping, 0.90f)
        val damping = LiquidGlassMath.dampingCoefficient(stiffness, dampingRatio)
        val targetVelocity = fingerVelocityX.coerceIn(-3500f, 3500f)
        val subSteps = 2
        val subDt = dtSec / subSteps
        repeat(subSteps) {
            val accel = stiffness * (dragTargetX - lensCenterX) +
                damping * (targetVelocity - lensVelocityX)
            lensVelocityX = (lensVelocityX + accel * subDt)
                .coerceIn(-4200f, 4200f)
            lensCenterX += lensVelocityX * subDt
            val minX = dpF(8f)
            val maxX = (width - dpF(8f)).coerceAtLeast(minX)
            if (lensCenterX < minX) {
                lensCenterX = minX
                if (lensVelocityX < 0f) lensVelocityX = 0f
            } else if (lensCenterX > maxX) {
                lensCenterX = maxX
                if (lensVelocityX > 0f) lensVelocityX = 0f
            }
        }
    }

    /** 拖动中按透镜实际位置推进跨段高亮与页面 scrub（不按手指跳变）。 */
    private fun updateDragPositionCallbacks() {
        val index = LiquidGlassMath.hysteresisIndex(
            fractionalSegmentPosition(lensCenterX), hoverIndex,
            segmentViews.size
        )
        if (index >= 0 && index != hoverIndex) {
            hoverIndex = index
            if (hapticsEnabled) {
                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            }
            onDragSegmentChanged?.invoke(index)
        }
        onDragScrub?.invoke(fractionalSegmentPosition(lensCenterX))
    }

    /**
     * vsync 帧循环：触摸中平滑 alpha/收缩/长出/拉伸衰减（位置由
     * MOVE 直接决定，帧循环不改中心，无磁吸无跳变）；松手后弹簧
     * 物理积分吸附；落定后保持再淡出；全部结束停循环清投票。
     */
    private fun onAnimationFrame(frameTimeNanos: Long) {
        if (!frameLoopRunning) return
        if (!isAttachedToWindow) {
            // 已 detach（触发收起/关闭摘除）后残留回调：停循环不空转。
            frameLoopRunning = false
            return
        }
        val rawDtSec = if (lastFrameTimeNanos == 0L) {
            1f / targetFps.coerceAtLeast(30f)
        } else {
            (frameTimeNanos - lastFrameTimeNanos) / 1_000_000_000f
        }
        val dtSec = rawDtSec.coerceIn(0.001f, 0.05f)
        lastFrameTimeNanos = frameTimeNanos
        // 连续掉帧自动降档：帧时长 >25ms 连续 30 帧降一档并提示一次；
        // 超长间隔（切后台等）不计。降档后不再重复提示/降档。
        if (!autoDowngraded && rawDtSec in 0.001f..0.1f) {
            if (rawDtSec * 1000f > LiquidGlassTuning.SLOW_FRAME_MS) {
                consecutiveSlowFrames++
                if (LiquidGlassMath.shouldAutoDowngrade(consecutiveSlowFrames)) {
                    autoDowngraded = true
                    backdropDirty = true
                    if (!downgradeToastShown) {
                        downgradeToastShown = true
                        runCatching {
                            Toast.makeText(
                                context, "玻璃效果已自动降档以保持流畅",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                }
            } else {
                consecutiveSlowFrames = 0
            }
        }
        // 触点光包络：按下 120ms 入、松开 350ms 出
        val prevTouchLight = touchLightAlpha
        touchLightAlpha = if (touching) {
            (touchLightAlpha + dtSec / 0.12f).coerceAtMost(1f)
        } else {
            (touchLightAlpha - dtSec / 0.35f).coerceAtLeast(0f)
        }
        if (touchLightAlpha != prevTouchLight) invalidate()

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
            // 常驻模式例外：透镜保持在选中段可见不淡出（DOWN 已定位）。
            pressGlow = smooth(pressGlow, 1f, 20f)
            // 被按段非等比弹簧收缩（线性模式无形变）
            stepPressSegSpring(pressIndex, if (linearMotion) 1f else 0.94f, dtSec)
            if (!persistentSelection && lensAlpha > 0.01f) {
                lensAlpha = smooth(lensAlpha, 0f, 24f)
                invalidateLens()
            }
            invalidateSegment(pressIndex)
            // 手指按住不动且状态已收敛：停帧循环不空转，MOVE/UP 再唤醒。
            // 置灰段长按提示未触发前不收敛停帧（需等满 500ms 触发一次）。
            val longPressPending = isDisabled(pressIndex) && !longPressFired
            val segTarget = if (linearMotion) 1f else 0.94f
            if (!longPressPending &&
                pressGlow > 0.998f && touchLightAlpha > 0.998f &&
                abs(pressSegScale - segTarget) < 0.002f &&
                abs(pressSegScaleY - segTarget) < 0.002f &&
                abs(pressSegVelocityX) < 0.02f && abs(pressSegVelocityY) < 0.02f &&
                (persistentSelection || lensAlpha <= 0.01f)
            ) {
                pressGlow = 1f
                pressSegScale = segTarget
                pressSegScaleY = segTarget
                pressSegVelocityX = 0f
                pressSegVelocityY = 0f
                applySegmentScale(pressIndex, pressSegScale, pressSegScaleY)
                if (!persistentSelection) lensAlpha = 0f
                invalidateSegment(pressIndex)
                invalidateLens()
                stopFrameLoop()
                endAnimationHints()
                return
            }
            postFrame()
            return
        }

        if (touching) {
            // 滑动中：按压反馈退场，段缩放回 1，滑块真跟手 1:1
            pressGlow = smooth(pressGlow, 0f, 20f)
            stepPressSegSpring(pressIndex, 1f, dtSec)
            lensAlpha = smooth(lensAlpha, 1f, 22f)
            // 按下抬起 scale 1.14（k=500/ζ=0.6，折射×1.3/模糊归 0/投影变大
            // 在绘制侧按 pressScale 插值）；线性模式不抬起
            stepPressScaleSpring(
                if (linearMotion) 1f else LiquidGlassTuning.PRESS_LIFT_SCALE, dtSec)
            growFactor = smooth(growFactor, 1f, 16f)
            // V7.4：透镜从当前位置弹簧追赶手指目标，任意按下位置都不瞬移；
            // 页面 scrub 与跨段高亮都跟随透镜实际位置连续推进。
            stepDragChase(dtSec)
            updateDragPositionCallbacks()
            // 速度形变以透镜实际速度为准；手指停住时速度归零自然恢复
            lensStretch = smooth(lensStretch, stretchForVelocity(lensVelocityX), 14f)
            // 手指停住不再有 MOVE：目标速度逐帧衰减，追赶自然收敛不僵住
            fingerVelocityX *= kotlin.math.exp(-7f * dtSec)
            lensWidth = interpolatedLensWidth(lensCenterX) * growFactor
            invalidateLens()
            if (pressGlow > 0.01f) invalidateSegment(pressIndex)
            // 手指按住不动且透镜已追上目标、各状态收敛：停帧循环，
            // 下一个 MOVE 在 onTouchEvent 里唤醒并更新追赶目标。
            if (abs(dragTargetX - lensCenterX) < dpF(0.5f) &&
                abs(lensVelocityX) < dpF(30f) && abs(fingerVelocityX) < 1f &&
                pressGlow <= 0.002f && abs(pressSegScale - 1f) < 0.002f &&
                abs(pressSegScaleY - 1f) < 0.002f &&
                abs(pressSegVelocityX) < 0.02f && abs(pressSegVelocityY) < 0.02f &&
                lensAlpha > 0.998f && touchLightAlpha > 0.998f &&
                abs(pressScale - (if (linearMotion) 1f
                    else LiquidGlassTuning.PRESS_LIFT_SCALE)) < 0.002f &&
                abs(pressScaleVelocity) < 0.02f &&
                abs(growFactor - 1f) < 0.002f &&
                abs(lensStretch - 1f) < 0.002f
            ) {
                pressGlow = 0f
                pressSegScale = 1f
                pressSegScaleY = 1f
                pressSegVelocityX = 0f
                pressSegVelocityY = 0f
                applySegmentScale(pressIndex, pressSegScale, pressSegScaleY)
                lensAlpha = 1f
                pressScale = if (linearMotion) 1f else LiquidGlassTuning.PRESS_LIFT_SCALE
                pressScaleVelocity = 0f
                growFactor = 1f
                lensStretch = 1f
                fingerVelocityX = 0f
                lensCenterX = dragTargetX
                lensVelocityX = 0f
                lensWidth = interpolatedLensWidth(lensCenterX)
                invalidateLens()
                stopFrameLoop()
                endAnimationHints()
                return
            }
            postFrame()
            return
        }

        stepPressScaleSpring(1f, dtSec) // 松开回落 k=350/ζ=0.55
        growFactor = smooth(growFactor, 1f, 16f)
        // 到位图标弹跳 1.08（正弦包络 280ms；线性模式不弹）
        if (bounceProgress < 1f && bounceIndex >= 0) {
            bounceProgress = (bounceProgress + dtSec / 0.28f).coerceAtMost(1f)
            val bounceScale = 1f + 0.08f *
                kotlin.math.sin(bounceProgress * Math.PI).toFloat()
            applySegmentScale(bounceIndex, bounceScale)
            invalidateSegment(bounceIndex)
            if (bounceProgress >= 1f) applySegmentScale(bounceIndex, 1f)
        }
        // 松手后按压高光衰减（点按/长按/取消共用）
        if (pressGlow > 0.01f) {
            pressGlow = smooth(pressGlow, 0f, 18f)
            if (pressGlow <= 0.01f) pressGlow = 0f
            invalidateSegment(pressIndex)
        }

        if (tapActive) {
            stepTapAnimation(dtSec)
            // 常驻模式点按：扩散与透镜弹簧同帧并行（透镜从旧选中段滑到新段常驻）
            if (persistentSelection && springActive) stepSpring(dtSec)
            if (!tapActive && !springActive && !fadeActive && pressGlow <= 0.01f &&
                touchLightAlpha <= 0.01f && bounceProgress >= 1f &&
                abs(pressScale - 1f) <= 0.002f) {
                stopFrameLoop()
                endAnimationHints()
                return
            }
            postFrame()
            return
        }

        if (springActive) {
            stepSpring(dtSec)
            if (persistentSelection && !springActive && pressGlow <= 0.01f &&
                touchLightAlpha <= 0.01f && bounceProgress >= 1f &&
                abs(pressScale - 1f) <= 0.002f) {
                // 常驻落定：透镜 lensAlpha=1 保持显示，帧循环停止（静止零重绘）
                resetSegmentScales()
                stopFrameLoop()
                endAnimationHints()
                return
            }
            postFrame()
            return
        }

        if (fadeActive) {
            if (persistentSelection) {
                // 防御：常驻模式不淡出（正常路径落定不进淡出），直接常驻收尾
                fadeActive = false
                lensAlpha = 1f
                lensStretch = 1f
                pressScale = 1f
                invalidateLens()
                if (pressGlow <= 0.01f) {
                    resetSegmentScales()
                    stopFrameLoop()
                    endAnimationHints()
                    return
                }
                postFrame()
                return
            }
            if (SystemClock.elapsedRealtime() >= fadeHoldUntilMs) {
                lensAlpha = smooth(lensAlpha, 0f, 16f)
                lensStretch = smooth(lensStretch, 1f, 14f)
            }
            if (lensAlpha <= 0.01f) {
                lensAlpha = 0f
                lensStretch = 1f
                pressScale = 1f
                fadeActive = false
                invalidateLens()
                if (pressGlow <= 0.01f && !tapActive &&
                    touchLightAlpha <= 0.01f && bounceProgress >= 1f) {
                    stopFrameLoop()
                    endAnimationHints()
                    return
                }
                postFrame()
                return
            }
            invalidateLens()
            postFrame()
            return
        }

        // 无触摸无弹簧无淡出无点按：反馈/触点光/弹跳收尾完才停循环
        if (pressGlow > 0.01f || touchLightAlpha > 0.01f || bounceProgress < 1f ||
            abs(pressScale - 1f) > 0.002f
        ) {
            invalidateLens()
            postFrame()
            return
        }
        pressScale = 1f
        pressScaleVelocity = 0f
        resetSegmentScales()
        stopFrameLoop()
        endAnimationHints()
    }

    /**
     * 点按反馈一帧：图标弹跳 0.94 -> 1.08 -> 1.0（约 340ms）；
     * 线性模式（移除动画/省电）120ms 线性淡入淡出、无形变。
     */
    private fun stepTapAnimation(dtSec: Float) {
        tapProgress += dtSec / (if (linearMotion) 0.12f else 0.34f)
        val p = tapProgress.coerceIn(0f, 1f)
        if (linearMotion) {
            pressSegScale = 1f
            pressSegScaleY = 1f
        } else {
            pressSegScale = if (p < 0.4f) {
                val t = p / 0.4f
                0.94f + (1.08f - 0.94f) * (1f - (1f - t) * (1f - t))
            } else {
                val t = (p - 0.4f) / 0.6f
                1.08f + (1f - 1.08f) * t * t
            }
            pressSegScaleY = pressSegScale
        }
        pressSegVelocityX = 0f
        pressSegVelocityY = 0f
        applySegmentScale(tapIndex, pressSegScale, pressSegScaleY)
        invalidateSegment(tapIndex)
        // 上一轮滑块残留同步淡出，点按不带出滑块；
        // 常驻模式透镜正弹簧滑向新选中段，保持可见不淡出。
        if (!persistentSelection && lensAlpha > 0.01f) {
            lensAlpha = smoothTowards(lensAlpha, 0f, 24f, dtSec)
            if (lensAlpha <= 0.01f) lensAlpha = 0f
            invalidateLens()
        }
        if (tapProgress >= 1f) {
            tapActive = false
            tapProgress = 0f
            resetSegmentScales()
            invalidateSegment(tapIndex)
        }
    }

    /**
     * 吸附一帧：弹簧刚度/阻尼读设置（glassSpringStiffness/
     * glassSpringDamping，默认 380/0.72 过冲约 3.8%<6%），
     * 半隐式欧拉积分；线性模式（移除动画/省电）120ms 线性
     * 插值无形变。落定：常驻模式透镜常驻 + 图标弹跳 1.08；
     * 否则保持一小段时间再淡出。scrub 收尾每帧同步回调保留。
     */
    private fun stepSpring(dtSec: Float) {
        val settled: Boolean
        if (linearMotion) {
            val t = ((SystemClock.elapsedRealtime() - linearStartMs) / 120f)
                .coerceIn(0f, 1f)
            lensCenterX = linearFromX + (springTargetX - linearFromX) * t
            lensWidth = springTargetWidth
            lensAlpha = 1f
            lensStretch = 1f
            springVelocity = 0f
            settled = t >= 1f
        } else {
            val settings = AppSettings.current
            val stiffness = settings.glassSpringStiffness
            val damping = LiquidGlassMath.dampingCoefficient(
                stiffness,
                LiquidGlassMath.inertiaDampingRatio(
                    settings.glassSpringDamping, settings.glassInertia))
            val accel = stiffness * (springTargetX - lensCenterX) -
                damping * springVelocity
            springVelocity += accel * dtSec
            lensVelocityX = springVelocity
            lensCenterX += springVelocity * dtSec
            lensWidth = smoothTowards(lensWidth, springTargetWidth, 18f, dtSec)
            lensAlpha = smoothTowards(lensAlpha, 1f, 22f, dtSec)
            lensStretch = smoothTowards(
                lensStretch, stretchForVelocity(springVelocity), 14f, dtSec)
            settled = abs(springTargetX - lensCenterX) < dpF(0.5f) &&
                abs(springVelocity) < dpF(30f)
        }
        if (scrubSpringActive && !settled) {
            // 收尾弹簧每一帧同步驱动页面过渡，与透镜吸附同进度。
            onDragScrub?.invoke(fractionalSegmentPosition(lensCenterX))
        }
        if (settled) {
            springActive = false
            lensCenterX = springTargetX
            dragTargetX = lensCenterX
            lensWidth = springTargetWidth
            springVelocity = 0f
            lensVelocityX = 0f
            backdropDirty = true // 落定后背景采样刷新一帧（页面已切完）
            if (persistentSelection) {
                fadeActive = false
                lensAlpha = 1f
                lensStretch = 1f
                if (!linearMotion && !tapActive) {
                    // 到位图标弹跳 1.08（点按弹跳已在播时不叠加）
                    bounceIndex = selectedIndex
                    bounceProgress = 0f
                }
                if (scrubSpringActive) {
                    scrubSpringActive = false
                    onDragScrub?.invoke(selectedIndex.toFloat())
                    onDragSettleFinished?.invoke(selectedIndex)
                }
            } else {
                fadeActive = true
                fadeHoldUntilMs = SystemClock.elapsedRealtime() + 140L
            }
        }
        invalidateLens()
    }

    /** 指数平滑（与帧率无关）：k 越大跟随越快。 */
    private fun smoothTowards(current: Float, target: Float, k: Float, dtSec: Float): Float {
        val f = 1f - kotlin.math.exp(-k * dtSec)
        return current + (target - current) * f
    }

    /**
     * 松手吸附：以透镜实际速度为初速度并按惯性设置缩放（防甩过头）
     * 弹簧吸附到目标段中心，落定后淡出。triggerIndex>=0 时松手
     * 立即触发该按钮（不等落定）；-1 表示滑出/取消不触发。
     * 常驻模式：触发段成为新选中段、透镜落定常驻不淡出；不触发
     * （滑出/取消/互斥置灰段）透镜弹簧回当前选中段常驻。
     */
    private fun releaseWithSpring(
        targetIndex: Int, initialVelocity: Float, triggerIndex: Int,
        scrubDrive: Boolean = false
    ) {
        refreshEnvironment()
        // 线性模式（移除动画/省电）由 stepSpring 走 120ms 线性收尾，
        // 触发时机与 scrub 回调语义与弹簧路径一致。
        // 常驻模式先更新选中段，触发回调里读 selectedIndex 即为新段；
        // 透镜位置仍在原处，随后弹簧滑到新段（触发不等动画）。
        if (persistentSelection && triggerIndex >= 0) selectedIndex = triggerIndex
        // V5.5：松手瞬间先触发，弹簧动画随后并行播放，绝不等吸附落定。
        if (triggerIndex >= 0) {
            segmentViews.getOrNull(triggerIndex)?.performClick()
        }
        if (!isAttachedToWindow) return // 触发收起/关闭已摘除面板，不再启动画
        val effectiveTarget = if (persistentSelection) selectedIndex else targetIndex
        if (effectiveTarget >= 0) {
            startSpringTo(effectiveTarget, initialVelocity, scrubDrive = scrubDrive)
        } else {
            springTargetX = lensCenterX
            springTargetWidth = lensWidth
            springVelocity = LiquidGlassMath.inertiaVelocity(
                initialVelocity, AppSettings.current.glassInertia)
            lensVelocityX = springVelocity
            linearFromX = lensCenterX
            linearStartMs = SystemClock.elapsedRealtime()
            springActive = true
            fadeActive = false
            beginAnimationHints()
            startFrameLoop()
        }
    }

    // ---------------- 触摸 ----------------

    override fun onInterceptTouchEvent(event: MotionEvent): Boolean =
        // V8.4 此前未包裹的窗口级分发路径之一。
        runCatching { event.actionMasked == MotionEvent.ACTION_DOWN }
            .getOrElse { e ->
                Log.e("GlassCapsuleBar", "onInterceptTouchEvent failed", e)
                runCatching { onError?.invoke() }
                true
            }

    override fun onTouchEvent(event: MotionEvent): Boolean =
        // V8.1 触摸全包裹：空壳胶囊手刚放上闪退兜底，异常只吞本次触摸。
        runCatching { onTouchEventInternal(event) }.getOrElse { e ->
            Log.e("GlassCapsuleBar", "onTouchEvent failed", e)
            touching = false
            sliding = false
            runCatching { onError?.invoke() }
            true
        }

    private fun onTouchEventInternal(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                touching = true
                // V4.5 意图待判定：不默认滑动。只记按下段并做按压反馈，
                // 滑块不长出、不移动；移动超 10dp 才判定滑动。
                sliding = false
                // V5.7 点按动画期间再按下打断接管：记住是否有动画在飞，
                // 透镜保持当前位置不瞬移到选中段，后续点按/滑动从此处接管。
                val wasAnimating = springActive || tapActive
                // 打断弹簧时保留透镜实际速度，后续追赶从当前状态连续接管。
                lensVelocityX = if (springActive) springVelocity else 0f
                dragTargetX = lensCenterX
                if (scrubSpringActive) {
                    // scrub 收尾被新按下打断：透镜停在当前位置，
                    // 页面保留当前过渡画面由新触摸接管。
                    scrubSpringActive = false
                    onScrubInterrupted?.invoke()
                }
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
                // 滑块保持隐藏（上一轮残留由帧循环快速淡出），长出因子预置；
                // 常驻模式例外：透镜保持可见待判定期间不淡出。静止时定位
                // 选中段；点按/弹簧动画被打断时保持当前位置不跳变（V5.7）。
                // 常驻模式透镜已在场不重新长出；悬浮窗滑块自 0.72 长出
                growFactor = if (persistentSelection) 1f else 0.72f
                bounceProgress = 1f
                touchLightX = event.x
                touchLightY = event.y
                if (!wasAnimating) {
                    lensStretch = 1f
                }
                if (persistentSelection) {
                    when {
                        !hasLayout() -> pendingSelectionSnap = true
                        wasAnimating && lensAlpha > 0.01f -> lensAlpha = 1f
                        else -> snapLensTo(selectedIndex)
                    }
                }
                refreshEnvironment()
                beginAnimationHints()
                startFrameLoop()
                invalidateSegment(pressIndex)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (!touching) return true
                // 按住不动停帧后，MOVE 唤醒帧循环继续平滑状态。
                beginAnimationHints()
                startFrameLoop()
                velocityTracker?.addMovement(event)
                velocityTracker?.computeCurrentVelocity(1000)
                fingerVelocityX = (velocityTracker?.xVelocity ?: 0f)
                    .coerceIn(-3500f, 3500f)
                val dist = kotlin.math.hypot(event.x - downX, event.y - downY)
                if (dist > maxMoveDist) maxMoveDist = dist
                if (!sliding) {
                    // 待判定：未超 10dp 只保持按压反馈，不滑动、不长滑块
                    if (dist <= dpF(10f)) return true
                    // V7.4 判定为滑动：只更新追赶目标，透镜留在当前位置
                    // 以弹簧连续滑向手指，绝不瞬移到手指处。透镜此前
                    // 不可见且无有效位置时，从按下段出发长出并追赶。
                    sliding = true
                    if (lensAlpha <= 0.01f && lensWidth <= 0f) {
                        val from = clampedIndex(downIndex)
                        lensCenterX = segmentCenter(from)
                        lensVelocityX = 0f
                    }
                    dragTargetX = clampLensCenter(event.x)
                    growFactor = if (persistentSelection) 1f else 0.72f
                    lensWidth = interpolatedLensWidth(lensCenterX) * growFactor
                    hoverIndex = segmentIndexAt(lensCenterX)
                    if (hapticsEnabled) {
                        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    }
                    // scrub 从透镜实际位置连续推进，不按手指位置跳页。
                    onDragScrub?.invoke(fractionalSegmentPosition(lensCenterX))
                    invalidateLens()
                    return true
                }
                // V7.4：MOVE 只更新手指目标（两端橡皮筋）；透镜中心由
                // 帧循环弹簧追赶，跨段高亮/scrub 随透镜实际位置推进。
                touchLightX = event.x
                touchLightY = event.y
                dragTargetX = clampLensCenter(event.x)
                invalidateLens()
                return true
            }
            MotionEvent.ACTION_UP -> {
                if (!touching) return true
                touching = false
                velocityTracker?.addMovement(event)
                velocityTracker?.computeCurrentVelocity(1000)
                val velocityX = (velocityTracker?.xVelocity ?: 0f)
                    .coerceIn(-3500f, 3500f)
                velocityTracker?.recycle()
                velocityTracker = null
                fingerVelocityX = 0f
                // V5.5：松手判定只看手指当前所在区域，无停留/dwell/防抖。
                // 容差放宽（横 ±24dp、纵 ±28dp）：滑动中拇指自然漂移/快速
                // 滑动过冲端段仍算在胶囊内即时触发；明显滑出才取消。
                // V7.5 容差再放宽：快速滑动松手时拇指常越出胶囊边缘，
                // 只要还在胶囊附近就按手指所在段立即触发，不吞触发；
                // 明显滑远（横 >56dp / 纵 >44dp）才算取消。
                val inside = LiquidGlassMath.releaseInside(
                    event.x, event.y, width.toFloat(), height.toFloat(),
                    dpF(56f), dpF(44f))
                val releaseIndex = segmentIndexAt(event.x.coerceIn(0f, width.toFloat()))
                if (!sliding) {
                    // 点按判定：未超滑动阈值。长按静止（>500ms）不误触发，
                    // 按压反馈衰减即可；正常点按松手即时触发被点按钮，
                    // 并播放该段专属扩散/回弹动画（滑块不横穿胶囊）。
                    val index = downIndex
                    if (inside && releaseIndex >= 0 && releaseIndex != index) {
                        // V5.5：短距离滑动（未超 10dp 意图阈值）已滑入相邻
                        // 区域松手 = 滑动触发，立即触发松手所在区域，
                        // 不要求停留、也不受点按时长门拦截。
                        // 短滑松手同样不瞬移：透镜从当前位置弹簧吸附，
                        // 触发仍按手指所在区域立即发生。
                        dragTargetX = clampLensCenter(event.x)
                        if (lensAlpha <= 0.01f && lensWidth <= 0f) {
                            lensCenterX = segmentCenter(clampedIndex(downIndex))
                            lensVelocityX = 0f
                        }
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
                        settleLensToSelected()
                        startFrameLoop()
                    } else if (inside && index >= 0 &&
                        releaseIndex == index
                    ) {
                        // V7.5 去掉 500ms 时长门：按住再松手也立即触发，
                        // 不因停留久就吞掉（置灰段已在上分支只提示）。
                        tapIndex = index
                        tapX = event.x
                        tapY = event.y
                        tapProgress = 0f
                        tapActive = true // 线性模式 120ms 无形变（stepTapAnimation 内）
                        if (persistentSelection) {
                            // 常驻：选中段更新，透镜从旧选中段弹簧滑到新段
                            // 并常驻（与点按弹跳并行；线性模式 120ms 线性）。
                            // 触发仍即时，不等动画；选中色随滑块移动，
                            // 不在此即时变色（双层裁切绘制）。
                            val previous = selectedIndex
                            selectedIndex = index
                            if (lensAlpha <= 0.01f || lensWidth <= 0f) {
                                val from = clampedIndex(previous)
                                lensCenterX = segmentCenter(from)
                                lensWidth = segmentLensWidth(from)
                                lensAlpha = 1f
                            }
                            val initialVelocity =
                                ((segmentCenter(index) - lensCenterX) * 2.2f)
                                    .coerceIn(-1600f, 1600f)
                            startSpringTo(index, initialVelocity)
                        }
                        // V7.5 先触发后动画：松手立即响应，动画并行。
                        segmentViews.getOrNull(index)?.performClick()
                        if (!isAttachedToWindow) { performClick(); return true }
                        beginAnimationHints()
                        startFrameLoop()
                        invalidateSegment(index)
                    } else {
                        // 长按静止/滑出小范围松手：不触发不切页，按压高光
                        // 衰减，透镜弹簧回选中段（打断动画后也不僵住）。
                        settleLensToSelected()
                        startFrameLoop()
                    }
                    performClick()
                    return true
                }
                sliding = false
                // 松手不把 scrub/透镜跳到释放点；收尾弹簧从透镜实际
                // 位置连续接管。触发判定仍只看手指位置，立即反应。
                val fingerCenterX = clampLensCenter(event.x)
                dragTargetX = fingerCenterX
                if (!inside) {
                    // 滑出胶囊松手：不触发，弹簧回最近段中心后淡出（常驻模式回选中段常驻）。
                    // V5.7：先同步回退滑动预览（页面/选中段回拖动前），再弹簧。
                    onDragReverted?.invoke()
                    releaseWithSpring(
                        releaseIndex, lensVelocityX,
                        triggerIndex = -1, scrubDrive = true
                    )
                } else {
                    // 滑动：松手瞬间立即触发目标段按钮，不等弹簧吸附。
                    // 常驻导航按手指位置+惯性投影选段（投影时长随惯性
                    // 设置缩放，默认明显收敛）；悬浮窗操作栏仍按手指
                    // 所在段触发防误触。滑入互斥置灰段松手：不触发，
                    // 只提示，弹簧照常落定淡出（常驻模式回选中段）。
                    val index = if (persistentSelection) {
                        LiquidGlassMath.projectedIndex(
                            fingerCenterX, velocityX, segmentCenters(),
                            LiquidGlassMath.inertiaProjectionSec(
                                AppSettings.current.glassInertia)
                        ).coerceAtLeast(0)
                    } else releaseIndex
                    if (isDisabled(index)) {
                        // V5.7：置灰段不确认，滑动预览回退到拖动前。
                        onDragReverted?.invoke()
                        onDisabledSegment?.invoke(index)
                        releaseWithSpring(
                            index, lensVelocityX,
                            triggerIndex = -1, scrubDrive = true
                        )
                    } else {
                        releaseWithSpring(
                            index, lensVelocityX,
                            triggerIndex = index, scrubDrive = true
                        )
                    }
                }
                performClick()
                return true
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                // 第二根手指按下：取消当前手势不触发，防双指误触瞬移/误切页。
                // 之后第一根手指的 MOVE/UP 因 touching=false 被忽略，
                // 全部松开后下一次 DOWN 重新开始。
                if (touching) cancelGesture()
                return true
            }
            MotionEvent.ACTION_POINTER_UP -> return true
            MotionEvent.ACTION_CANCEL -> {
                cancelGesture()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    /** 取消当前触摸手势（系统取消/多指按下）：不触发，预览回退，透镜回位。 */
    private fun cancelGesture() {
        val wasSliding = sliding
        touching = false
        sliding = false
        velocityTracker?.recycle()
        velocityTracker = null
        fingerVelocityX = 0f
        if (wasSliding) {
            // 滑动取消不触发，弹簧回最近段后淡出（常驻模式回选中段常驻）。
            // 先同步回退滑动预览（页面回拖动前）。
            onDragReverted?.invoke()
            releaseWithSpring(
                segmentIndexAt(lensCenterX), lensVelocityX,
                triggerIndex = -1, scrubDrive = true
            )
        } else {
            // 待判定取消：不触发，按压反馈衰减，透镜回选中段
            settleLensToSelected()
            startFrameLoop()
        }
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    override fun onAttachedToWindow() {
        runCatching { onAttachedInternal() }.onFailure { e ->
            Log.e("GlassCapsuleBar", "onAttached failed", e)
            runCatching { onError?.invoke() }
        }
    }

    private fun onAttachedInternal() {
        super.onAttachedToWindow()
        // V8.7 裁剪只关直接父级：V8.3 连关四层祖先把主页
        // ScrollView/rootFrame 裁剪也关了，滚动内容溢出到栏下
        // 锐利透出（印字连带）且主页滚动裁剪失效。透镜溢出
        // 只需直接父级放行，其余祖先保持系统裁剪。
        (parent as? ViewGroup)?.let { direct ->
            direct.clipChildren = false
            direct.clipToPadding = false
        }
        refreshEnvironment()
        // 订阅设置变化：玻璃参数/主题色改动即时重绘真生效（静止也更新）
        settingsScope?.cancel()
        settingsScope = CoroutineScope(SupervisorJob() + Dispatchers.Main).also { scope ->
            scope.launch {
                AppSettings.settings.collect {
                    backdropDirty = true
                    invalidate()
                    (parent as? View)?.invalidate() // 溢出透镜残影清理
                }
            }
        }
        // 常驻模式重新挂载（detach 时透镜已隐藏）：定位回选中段常驻
        if (persistentSelection && hasLayout() && !sliding) {
            pendingSelectionSnap = false
            snapLensTo(selectedIndex)
        }
    }

    override fun onDetachedFromWindow() {
        runCatching { onDetachedInternal() }.onFailure { e ->
            Log.e("GlassCapsuleBar", "onDetached failed", e)
        }
    }

    private fun onDetachedInternal() {
        settingsScope?.cancel()
        settingsScope = null
        stopFrameLoop()
        velocityTracker?.recycle()
        velocityTracker = null
        springActive = false
        lensVelocityX = 0f
        scrubSpringActive = false
        fadeActive = false
        sliding = false
        tapActive = false
        pressGlow = 0f
        touchLightAlpha = 0f
        bounceProgress = 1f
        resetSegmentScales()
        animationHint.close()
        HighRefresh.clearSurfaceFrameRate(this)
        lensAlpha = 0f
        touching = false
        if (persistentSelection) pendingSelectionSnap = true
        super.onDetachedFromWindow()
    }
}

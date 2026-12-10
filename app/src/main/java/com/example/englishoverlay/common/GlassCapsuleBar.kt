package com.example.englishoverlay.common

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.os.SystemClock
import android.provider.Settings
import android.util.AttributeSet
import android.view.Choreographer
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import com.example.englishoverlay.R
import kotlin.math.abs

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
 *
 * 常驻选中导航模式（[persistentSelection]，默认关）：开启后透镜常驻
 * 显示在 [selectedIndex] 段（lensAlpha=1 不淡出，落定后帧循环停止、
 * 静止零重绘）；点按/短滑/滑动松手触发即时、透镜弹簧滑到新选中段
 * 常驻，滑出/取消/互斥置灰段松手弹簧回当前选中段；按下待判定期间
 * 透镜保持在选中段，开始滑动后真跟手照旧。关闭时行为与原悬浮窗
 * 操作栏完全一致（透镜只在滑动/弹簧期间出现，落定后淡出）。
 *
 * V6.9 液态玻璃 2.0：透镜填充升级为 RuntimeShader SDF 折射 +
 * RGB 色散 + 细白边（API 33+，见 [LiquidGlassRefraction]）。
 * 设置 [backdropCapture] 时采样胶囊下方真实页面内容做真折射
 * （应用内底部导航）；未设置时对程序化玻璃渐变做折射模拟
 * （悬浮窗拿不到其它 App 像素，不假装真折射）。API <33、
 * 低性能降级（lowFx）或 shader 失败回退原 Canvas 玻璃绘制。
 * 吸附弹簧按视频校准 k=300/ζ=0.5，按压形变非等比 ζx=0.6/ζy=0.7。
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
            lensRimPaint.color = value ?: colText1
            glowPaint.color = value ?: Color.WHITE
            pressPaint.color = ColorUtils.setAlphaComponent(value ?: colText1, 30)
            tapPaint.color = value ?: colText1
            invalidate()
        }

    /** 滑动判定/跨段震动反馈开关（默认开，与原行为一致；悬浮窗按设置关）。 */
    var hapticsEnabled: Boolean = true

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

    /** 折射渲染器（API 33+ 可用；不可用时 drawLens 返回 false 回退）。 */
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
        if (lensAlpha > 0.01f) invalidateLens()
    }

    /** 当前弹簧是否在驱动 scrub 过渡（仅滑动松手/回退/回选中段收尾）。 */
    private var scrubSpringActive = false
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

    /** 按下收缩反馈：滑动中弹簧趋向 0.94，松开过冲回弹 1.0（V6.9 k=300/ζ=0.5）。 */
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
        onAnimationFrame(frameTimeNanos)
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
        if (!animate || reducedMotion()) {
            snapLensTo(selectedIndex)
            return
        }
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
        // 静止状态胶囊缩放归位（触摸中不抢，由触摸分支平滑接管）
        if (!touching) resetBarPressScale()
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
    private val tapSheenRect = RectF()

    /** V5.7 点按胶囊整体轻微收缩：按下趋向 0.99，松手过冲回 1.0。 */
    private var barPressScale = 1f

    private fun applyBarPressScale(value: Float) {
        barPressScale = value
        if (abs(scaleX - value) > 0.0005f) {
            scaleX = value
            scaleY = value
        }
    }

    private fun resetBarPressScale() = applyBarPressScale(1f)

    init {
        // 低性能降级初始判定（60Hz 设备/移除动画）：透镜回退 Canvas
        // 玻璃、不跑折射 shader 与背景采样；DOWN 时再刷新一次。
        lowFx = reducedMotion() || targetFps <= 60f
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
        // 尺寸变化：背景/程序化位图失效，下次绘制按新尺寸重建采样
        backdropDirty = true
        proceduralBitmap = null
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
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
    private fun applySegmentScale(index: Int, scale: Float) =
        applySegmentScale(index, scale, scale)

    /** 非等比缩放（V6.9 液态形变：横纵弹簧阻尼不同，节奏错开）。 */
    private fun applySegmentScale(index: Int, scaleX: Float, scaleY: Float) {
        val v = segmentViews.getOrNull(index) ?: return
        if (abs(v.scaleX - scaleX) > 0.0005f) v.scaleX = scaleX
        if (abs(v.scaleY - scaleY) > 0.0005f) v.scaleY = scaleY
    }

    /**
     * 被按段非等比弹簧一步：scaleX ζ=0.6、scaleY ζ=0.7、k=300
     * （视频开关/滑块形变参数），趋向 [target] 并应用到段视图。
     */
    private fun stepPressSegSpring(index: Int, target: Float, dtSec: Float) {
        LiquidGlassMath.springStep(
            pressSegScale, pressSegVelocityX, target,
            LiquidGlassTuning.SPRING_STIFFNESS, LiquidGlassTuning.DEFORM_DAMPING_X,
            dtSec, springOut
        )
        pressSegScale = springOut[0]
        pressSegVelocityX = springOut[1]
        LiquidGlassMath.springStep(
            pressSegScaleY, pressSegVelocityY, target,
            LiquidGlassTuning.SPRING_STIFFNESS, LiquidGlassTuning.DEFORM_DAMPING_Y,
            dtSec, springOut
        )
        pressSegScaleY = springOut[0]
        pressSegVelocityY = springOut[1]
        applySegmentScale(index, pressSegScale, pressSegScaleY)
    }

    /** 透镜按压缩放弹簧一步：k=300、ζ=0.5（视频按钮按下参数）。 */
    private fun stepPressScaleSpring(target: Float, dtSec: Float) {
        LiquidGlassMath.springStep(
            pressScale, pressScaleVelocity, target,
            LiquidGlassTuning.SPRING_STIFFNESS, LiquidGlassTuning.SPRING_DAMPING_RATIO,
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

    /**
     * 准备折射采样位图：有 [backdropCapture] 时采样胶囊下方真实
     * 页面（真折射，只在动画帧或背景失效时采样，静止复用上一帧）；
     * 无回调时用程序化玻璃渐变（模拟）。位图与胶囊同尺寸复用，
     * 尺寸变化才重建。失败返回 null，调用方回退 Canvas 玻璃。
     */
    private fun prepareBackdropBitmap(): Bitmap? {
        if (width == 0 || height == 0) return null
        val capture = backdropCapture
        if (capture == null) {
            var bitmap = proceduralBitmap
            if (bitmap == null || bitmap.width != width || bitmap.height != height) {
                bitmap = LiquidGlassRefraction.createProceduralBackdrop(width, height)
                proceduralBitmap = bitmap
            }
            return bitmap
        }
        var bitmap = backdropBitmap
        if (bitmap == null || bitmap.width != width || bitmap.height != height) {
            bitmap = runCatching {
                Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            }.getOrNull() ?: return null
            backdropBitmap = bitmap
            backdropDirty = true
        }
        if (frameLoopRunning || backdropDirty) {
            // 只采样透镜区域 + 折射/色散余量，页面大层级靠 clip 快速剔除
            val margin = dpF(
                LiquidGlassTuning.REFRACTION_DP + LiquidGlassTuning.DISPERSION_DP + 2f)
            backdropCanvas.setBitmap(bitmap)
            val saved = backdropCanvas.save()
            runCatching {
                capture(
                    backdropCanvas,
                    (lensRect.left - margin).coerceAtLeast(0f),
                    (lensRect.top - margin).coerceAtLeast(0f),
                    (lensRect.right + margin).coerceAtMost(width.toFloat()),
                    (lensRect.bottom + margin).coerceAtMost(height.toFloat())
                )
            }
            backdropCanvas.restoreToCount(saved)
            backdropCanvas.setBitmap(null)
            backdropDirty = false
        }
        return bitmap
    }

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
        // 待判定按压反馈：被触段纯色微亮 + 玻璃光晕自按下点扩散
        if (pressGlow > 0.01f && pressIndex in segs.indices) {
            val v = segs[pressIndex]
            val inset = dpF(3f)
            pressRect.set(v.left + inset, inset, v.right - inset, height - inset)
            pressPaint.alpha = (pressGlow * 72f).toInt()
            canvas.drawRoundRect(pressRect, pressRect.height() / 2f, pressRect.height() / 2f, pressPaint)
            if (!lowFx) {
                tapClipPath.reset()
                tapClipPath.addRoundRect(
                    pressRect, pressRect.height() / 2f, pressRect.height() / 2f, Path.Direction.CW
                )
                canvas.save()
                canvas.clipPath(tapClipPath)
                val radius = (0.15f + 0.85f * pressGlow) * pressRect.width() * 0.72f
                tapPaint.alpha = (pressGlow * 90f).toInt()
                canvas.drawCircle(downX, downY, radius, tapPaint)
                canvas.restore()
            }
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
            // V5.7 点按扫光：玻璃亮带自左向右扫过目标段（正弦包络）
            if (!lowFx) {
                val band = pressRect.width() * 0.34f
                val bandLeft = pressRect.left - band +
                    pr * (pressRect.width() + band * 2f)
                tapSheenRect.set(bandLeft, pressRect.top, bandLeft + band, pressRect.bottom)
                tapPaint.alpha =
                    (kotlin.math.sin(pr * Math.PI).toFloat() * 64f).toInt()
                canvas.drawRoundRect(
                    tapSheenRect, tapSheenRect.height() / 2f,
                    tapSheenRect.height() / 2f, tapPaint
                )
            }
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
            // V6.9 折射透镜：SDF 折射+色散+细白边 shader 填充；
            // API<33/lowFx/shader 失败回退原渐变玻璃填充。
            var refractionDrawn = false
            if (!lowFx && refraction.isAvailable) {
                val backdrop = prepareBackdropBitmap()
                if (backdrop != null) {
                    refractionDrawn = refraction.drawLens(
                        canvas, lensRect, lensH / 2f, a, Color.WHITE, backdrop)
                }
            }
            if (!refractionDrawn) {
                lensGradient?.let { gradient ->
                    gradientMatrix.setScale(1f, lensH)
                    gradientMatrix.postTranslate(lensRect.left, lensTop)
                    gradient.setLocalMatrix(gradientMatrix)
                    lensPaint.shader = gradient
                }
                lensPaint.alpha = (a * 255f).toInt()
                canvas.drawRoundRect(lensRect, lensH / 2f, lensH / 2f, lensPaint)
                lensPaint.shader = null
            }
            // 高光斑：透镜上部椭圆亮斑，横移 = highlightShift（随速度大幅移动）；
            // shader 已含顶部高光，折射路径下斑光减半避免过曝。
            highlightPaint.alpha = if (lowFx) 0 else
                (a * if (refractionDrawn) 42f else 84f).toInt()
            val spotHalf = lensRect.width() * 0.30f
            val spotCx = (lensRect.centerX() + highlightShift)
                .coerceIn(lensRect.left + spotHalf, lensRect.right - spotHalf)
            segRect.set(
                spotCx - spotHalf, lensTop + dpF(3f),
                spotCx + spotHalf, lensTop + lensH * 0.42f
            )
            canvas.drawOval(segRect, highlightPaint)
            // 外圈细描边：shader 路径已有 1.5dp 白边，描边减淡只留主题色；
            // 回退路径保持原 235 强度。
            lensRimPaint.alpha = (a * if (refractionDrawn) 120f else 235f).toInt()
            canvas.drawRoundRect(lensRect, lensH / 2f, lensH / 2f, lensRimPaint)
            if (!lowFx) {
                // 边缘折射弧：顶部亮弧 + 底部焦散弧（随透镜形变）；
                // shader 路径下色散已在像素级完成，弧光减半作速度反馈。
                val arcInset = dpF(1.5f)
                segRect.set(lensRect.left + arcInset, lensRect.top + arcInset,
                    lensRect.right - arcInset, lensRect.bottom - arcInset)
                lensRimPaint.alpha = (a * if (refractionDrawn) 85f else 170f).toInt()
                canvas.drawArc(segRect, 195f, 150f, false, lensRimPaint)
                lensRimPaint.alpha = (a * if (refractionDrawn) 40f else 80f).toInt()
                canvas.drawArc(segRect, 25f, 130f, false, lensRimPaint)
            }
        }
        canvas.restore()
        canvas.drawRoundRect(capsuleRect, corner, corner, rimPaint)
        if (frameStartNanos != 0L) animationHint.reportFrame(frameStartNanos)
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
        lensCenterX = segmentCenter(target)
        lensWidth = segmentLensWidth(target)
        lensAlpha = 1f
        lensStretch = 1f
        highlightShift = 0f
        pressScale = 1f
        pressScaleVelocity = 0f
        growFactor = 1f
        backdropDirty = true
        invalidateLens()
    }

    /** 弹簧滑到目标段（初速度钳制 ±2600px/s）；落定后常驻或淡出由帧循环按模式决定。 */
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
        springVelocity = chosen.coerceIn(-2600f, 2600f)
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
        if (reducedMotion() || lensAlpha <= 0.01f) {
            snapLensTo(selectedIndex)
            // 移除动画/透镜不可见直接落定：同步 scrub 到精确段并通知完成，
            // 页面不残留半透明过渡（长按/置灰段松手等路径）。
            if (onDragScrub != null) {
                onDragScrub?.invoke(selectedIndex.toFloat())
                onDragSettleFinished?.invoke(selectedIndex)
            }
        } else {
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
        if (!isAttachedToWindow) {
            // 已 detach（触发收起/关闭摘除）后残留回调：停循环不空转。
            frameLoopRunning = false
            return
        }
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
            // 常驻模式例外：透镜保持在选中段可见不淡出（DOWN 已定位）。
            pressGlow = smooth(pressGlow, 1f, 20f)
            // V6.9 非等比弹簧形变：横 ζ=0.6 / 纵 ζ=0.7 趋向 0.94
            stepPressSegSpring(pressIndex, 0.94f, dtSec)
            // V5.7 点按/待判定：胶囊整体轻微收缩（触摸反馈）
            applyBarPressScale(smooth(barPressScale, 0.99f, 18f))
            if (!persistentSelection && lensAlpha > 0.01f) {
                lensAlpha = smooth(lensAlpha, 0f, 24f)
                invalidateLens()
            }
            invalidateSegment(pressIndex)
            // 手指按住不动且状态已收敛：停帧循环不空转，MOVE/UP 再唤醒。
            // 置灰段长按提示未触发前不收敛停帧（需等满 500ms 触发一次）。
            val longPressPending = isDisabled(pressIndex) && !longPressFired
            if (!longPressPending &&
                pressGlow > 0.998f &&
                abs(pressSegScale - 0.94f) < 0.002f &&
                abs(pressSegScaleY - 0.94f) < 0.002f &&
                abs(pressSegVelocityX) < 0.02f && abs(pressSegVelocityY) < 0.02f &&
                barPressScale < 0.9905f &&
                (persistentSelection || lensAlpha <= 0.01f)
            ) {
                pressGlow = 1f
                pressSegScale = 0.94f
                pressSegScaleY = 0.94f
                pressSegVelocityX = 0f
                pressSegVelocityY = 0f
                applySegmentScale(pressIndex, pressSegScale, pressSegScaleY)
                applyBarPressScale(0.99f)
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
            // 滑动中：按压反馈退场，段缩放回 1，滑块真跟手（V4.4）
            applyBarPressScale(smooth(barPressScale, 0.995f, 14f))
            pressGlow = smooth(pressGlow, 0f, 20f)
            stepPressSegSpring(pressIndex, 1f, dtSec)
            lensAlpha = smooth(lensAlpha, 1f, 22f)
            stepPressScaleSpring(0.94f, dtSec) // V6.9 按压弹簧 k=300/ζ=0.5
            growFactor = smooth(growFactor, 1f, 16f)
            // 拉伸/高光向当前手指速度目标平滑；手指停住时速度归零自然恢复
            lensStretch = smooth(lensStretch, stretchForVelocity(fingerVelocityX), 14f)
            highlightShift = smooth(highlightShift, shiftForVelocity(fingerVelocityX), 14f)
            // 手指停住不再有 MOVE：速度逐帧衰减，拉伸/高光自然回位不僵住
            fingerVelocityX *= kotlin.math.exp(-7f * dtSec)
            lensWidth = interpolatedLensWidth(lensCenterX) * growFactor
            invalidateLens()
            if (pressGlow > 0.01f) invalidateSegment(pressIndex)
            // 手指按住不动（速度衰减到零）且各状态收敛：停帧循环，
            // 下一个 MOVE 在 onTouchEvent 里唤醒，透镜位置本就由 MOVE 决定。
            if (abs(fingerVelocityX) < 1f &&
                pressGlow <= 0.002f && abs(pressSegScale - 1f) < 0.002f &&
                abs(pressSegScaleY - 1f) < 0.002f &&
                abs(pressSegVelocityX) < 0.02f && abs(pressSegVelocityY) < 0.02f &&
                lensAlpha > 0.998f && abs(pressScale - 0.94f) < 0.002f &&
                abs(pressScaleVelocity) < 0.02f &&
                abs(growFactor - 1f) < 0.002f &&
                abs(lensStretch - 1f) < 0.002f && abs(highlightShift) < 0.5f &&
                abs(barPressScale - 0.995f) < 0.001f
            ) {
                pressGlow = 0f
                pressSegScale = 1f
                pressSegScaleY = 1f
                pressSegVelocityX = 0f
                pressSegVelocityY = 0f
                applySegmentScale(pressIndex, pressSegScale, pressSegScaleY)
                lensAlpha = 1f
                pressScale = 0.94f
                pressScaleVelocity = 0f
                growFactor = 1f
                lensStretch = 1f
                highlightShift = 0f
                fingerVelocityX = 0f
                applyBarPressScale(0.995f)
                lensWidth = interpolatedLensWidth(lensCenterX)
                invalidateLens()
                stopFrameLoop()
                endAnimationHints()
                return
            }
            postFrame()
            return
        }

        stepPressScaleSpring(1f, dtSec) // 松手弹簧过冲回弹
        growFactor = smooth(growFactor, 1f, 16f)
        // 松手胶囊收缩回弹（点按过冲在 stepTapAnimation 内接管）
        if (!tapActive) applyBarPressScale(smooth(barPressScale, 1f, 16f))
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
            if (!tapActive && !springActive && !fadeActive && pressGlow <= 0.01f) {
                stopFrameLoop()
                endAnimationHints()
                return
            }
            postFrame()
            return
        }

        if (springActive) {
            stepSpring(dtSec)
            if (persistentSelection && !springActive && pressGlow <= 0.01f) {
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
                highlightShift = 0f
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
                postFrame()
                return
            }
            invalidateLens()
            postFrame()
            return
        }

        // 无触摸无弹簧无淡出无点按：按压高光衰减完才停循环（静止零重绘）
        if (pressGlow > 0.01f) {
            postFrame()
            return
        }
        resetSegmentScales()
        stopFrameLoop()
        endAnimationHints()
    }

    /** 点按扩散一帧（约 340ms；段缩放 0.94 -> 1.035 过冲 -> 1.0 回弹）。 */
    private fun stepTapAnimation(dtSec: Float) {
        tapProgress += dtSec / 0.34f
        val p = tapProgress.coerceIn(0f, 1f)
        // V6.9 非等比回弹：横向过冲 1.035、纵向过冲 1.02，节奏错开
        pressSegScale = if (p < 0.4f) {
            val t = p / 0.4f
            0.94f + (1.035f - 0.94f) * (1f - (1f - t) * (1f - t))
        } else {
            val t = (p - 0.4f) / 0.6f
            1.035f + (1f - 1.035f) * t * t
        }
        pressSegScaleY = if (p < 0.4f) {
            val t = p / 0.4f
            0.94f + (1.02f - 0.94f) * (1f - (1f - t) * (1f - t))
        } else {
            val t = (p - 0.4f) / 0.6f
            1.02f + (1f - 1.02f) * t * t
        }
        pressSegVelocityX = 0f
        pressSegVelocityY = 0f
        applySegmentScale(tapIndex, pressSegScale, pressSegScaleY)
        // V5.7 胶囊整体过冲回弹：0.99 收缩 -> 1.006 过冲 -> 1.0
        applyBarPressScale(
            if (p < 0.4f) {
                val t = p / 0.4f
                0.99f + (1.006f - 0.99f) * (1f - (1f - t) * (1f - t))
            } else {
                val t = (p - 0.4f) / 0.6f
                1.006f + (1f - 1.006f) * t * t
            }
        )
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
            resetBarPressScale()
            invalidateSegment(tapIndex)
        }
    }

    /**
     * 弹簧吸附一帧：a = k*(target-x) - c*v，半隐式欧拉积分。
     * V6.9 按视频校准 k=300（omega≈17.3rad/s）、阻尼比 ζ=0.5
     * -> c=2ζ√k≈17.3。较旧 k=484/ζ=0.72 落定略慢、过冲更明显，
     * 液态感更强；松手即时触发不受影响（触发先于弹簧）。
     * 落定：常驻模式透镜 lensAlpha=1 常驻显示不淡出；否则保持一小段时间再淡出。
     */
    private fun stepSpring(dtSec: Float) {
        val stiffness = LiquidGlassTuning.SPRING_STIFFNESS
        val damping = LiquidGlassMath.dampingCoefficient(
            stiffness, LiquidGlassTuning.SPRING_DAMPING_RATIO)
        val accel = stiffness * (springTargetX - lensCenterX) - damping * springVelocity
        springVelocity += accel * dtSec
        lensCenterX += springVelocity * dtSec
        lensWidth = smoothTowards(lensWidth, springTargetWidth, 18f, dtSec)
        lensAlpha = smoothTowards(lensAlpha, 1f, 22f, dtSec)
        lensStretch = smoothTowards(lensStretch, stretchForVelocity(springVelocity), 14f, dtSec)
        highlightShift = smoothTowards(highlightShift, shiftForVelocity(springVelocity), 14f, dtSec)
        val settled = abs(springTargetX - lensCenterX) < dpF(0.5f) &&
            abs(springVelocity) < dpF(30f)
        if (scrubSpringActive && !settled) {
            // 收尾弹簧每一帧同步驱动页面过渡，与透镜吸附同进度。
            onDragScrub?.invoke(fractionalSegmentPosition(lensCenterX))
        }
        if (settled) {
            springActive = false
            lensCenterX = springTargetX
            lensWidth = springTargetWidth
            springVelocity = 0f
            backdropDirty = true // 落定后背景采样刷新一帧（页面已切完）
            if (persistentSelection) {
                fadeActive = false
                lensAlpha = 1f
                lensStretch = 1f
                highlightShift = 0f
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
     * 松手吸附：以手指速度为初速度（钳制 ±2600px/s 防惯性失控）
     * 弹簧吸附到目标段中心，落定后淡出。triggerIndex>=0 时松手
     * 立即触发该按钮（不等落定）；-1 表示滑出/取消不触发。
     * 常驻模式：触发段成为新选中段、透镜落定常驻不淡出；不触发
     * （滑出/取消/互斥置灰段）透镜弹簧回当前选中段常驻。
     */
    private fun releaseWithSpring(
        targetIndex: Int, initialVelocity: Float, triggerIndex: Int,
        scrubDrive: Boolean = false
    ) {
        if (reducedMotion()) {
            // 移除动画：松手即时触发不变；常驻模式透镜直接定位常驻，
            // 否则滑块直接消失不播弹簧。
            if (persistentSelection) {
                if (triggerIndex >= 0) selectedIndex = triggerIndex
                if (hasLayout()) snapLensTo(selectedIndex) else {
                    pendingSelectionSnap = true
                    springActive = false; fadeActive = false
                }
                if (scrubDrive && onDragScrub != null) {
                    // 移除动画直接落定：先 scrub 到精确段并通知完成，
                    // 再触发确认，页面与选中段一致不残留半透明。
                    onDragScrub?.invoke(selectedIndex.toFloat())
                    onDragSettleFinished?.invoke(selectedIndex)
                }
            } else {
                lensAlpha = 0f; springActive = false; fadeActive = false
                invalidate()
            }
            if (triggerIndex >= 0) segmentViews.getOrNull(triggerIndex)?.performClick()
            endAnimationHints()
            return
        }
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
            springVelocity = initialVelocity.coerceIn(-2600f, 2600f)
            springActive = true
            fadeActive = false
            beginAnimationHints()
            startFrameLoop()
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
                // V5.7 点按动画期间再按下打断接管：记住是否有动画在飞，
                // 透镜保持当前位置不瞬移到选中段，后续点按/滑动从此处接管。
                val wasAnimating = springActive || tapActive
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
                growFactor = 0.72f
                if (!wasAnimating) {
                    lensStretch = 1f
                    highlightShift = 0f
                }
                if (persistentSelection) {
                    when {
                        !hasLayout() -> pendingSelectionSnap = true
                        wasAnimating && lensAlpha > 0.01f -> lensAlpha = 1f
                        else -> snapLensTo(selectedIndex)
                    }
                }
                lowFx = reducedMotion() || targetFps <= 60f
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
                    if (hapticsEnabled) performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    // V5.7：滑动判定成立瞬间同步预览当前段（手指可能已
                    // 不在按下段），页面立即跟随，不等松手。
                    if (hoverIndex >= 0) onDragSegmentChanged?.invoke(hoverIndex)
                    onDragScrub?.invoke(fractionalSegmentPosition(lensCenterX))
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
                    if (hapticsEnabled) performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    // V5.7：透镜中心进入新段的同一 MOVE 内同步预览回调，
                    // 调用方立即切页；回调须零分配/零 IO 以免拖慢滑动帧。
                    onDragSegmentChanged?.invoke(index)
                }
                // V6.0：每个 MOVE 同步 scrub 连续位置，页面过渡
                // 跟随手指进度（段内移动也有效），不等跨段/松手。
                onDragScrub?.invoke(fractionalSegmentPosition(lensCenterX))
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
                        settleLensToSelected()
                        startFrameLoop()
                    } else if (inside && index >= 0 && durationMs <= 500L &&
                        releaseIndex == index
                    ) {
                        tapIndex = index
                        tapX = event.x
                        tapY = event.y
                        tapProgress = 0f
                        tapActive = !reducedMotion() // 移除动画：只触发不播扩散
                        if (persistentSelection) {
                            // 常驻：选中段更新，透镜从旧选中段弹簧滑到新段
                            // 并常驻（与扩散并行）；移除动画直接定位常驻。
                            // 触发仍即时，不等动画。
                            val previous = selectedIndex
                            selectedIndex = index
                            if (reducedMotion()) {
                                snapLensTo(index)
                            } else {
                                if (lensAlpha <= 0.01f || lensWidth <= 0f) {
                                    val from = clampedIndex(previous)
                                    lensCenterX = segmentCenter(from)
                                    lensWidth = segmentLensWidth(from)
                                    lensAlpha = 1f
                                }
                                // V5.7：带朝向目标段的初速度，透镜液态拉伸+
                                // 高光移动+过冲回弹（点按当前段距离为零，
                                // 只播扩散/收缩反馈，不重复切页由调用方保证）。
                                val initialVelocity =
                                    ((segmentCenter(index) - lensCenterX) * 2.2f)
                                        .coerceIn(-1600f, 1600f)
                                startSpringTo(index, initialVelocity)
                            }
                        }
                        beginAnimationHints()
                        startFrameLoop()
                        invalidateSegment(index)
                        segmentViews.getOrNull(index)?.performClick()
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
                // 松手瞬间先同步 scrub 到释放点进度，收尾弹簧从此处连续接管。
                onDragScrub?.invoke(
                    fractionalSegmentPosition(clampLensCenter(event.x))
                )
                if (!inside) {
                    // 滑出胶囊松手：不触发，弹簧回最近段中心后淡出（常驻模式回选中段常驻）。
                    // V5.7：先同步回退滑动预览（页面/选中段回拖动前），再弹簧。
                    onDragReverted?.invoke()
                    val nearest = segmentIndexAt(lensCenterX)
                    releaseWithSpring(nearest, velocityX, triggerIndex = -1, scrubDrive = true)
                } else {
                    // 滑动：松手瞬间立即触发手指/滑块当前所在区域的按钮，
                    // 不等弹簧吸附、不需停留确认；弹簧带初速度回弹到同一段。
                    // 滑入互斥置灰段松手：不触发，只提示，弹簧照常落定淡出（常驻模式回选中段）。
                    val index = releaseIndex
                    if (isDisabled(index)) {
                        // V5.7：置灰段不确认，滑动预览回退到拖动前。
                        onDragReverted?.invoke()
                        onDisabledSegment?.invoke(index)
                        releaseWithSpring(index, velocityX, triggerIndex = -1, scrubDrive = true)
                    } else {
                        releaseWithSpring(index, velocityX, triggerIndex = index, scrubDrive = true)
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
                segmentIndexAt(lensCenterX), 0f, triggerIndex = -1, scrubDrive = true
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
        super.onAttachedToWindow()
        // 常驻模式重新挂载（detach 时透镜已隐藏）：定位回选中段常驻
        if (persistentSelection && hasLayout() && !sliding) {
            pendingSelectionSnap = false
            snapLensTo(selectedIndex)
        }
    }

    override fun onDetachedFromWindow() {
        stopFrameLoop()
        velocityTracker?.recycle()
        velocityTracker = null
        springActive = false
        scrubSpringActive = false
        fadeActive = false
        sliding = false
        tapActive = false
        pressGlow = 0f
        resetSegmentScales()
        resetBarPressScale()
        animationHint.close()
        HighRefresh.clearSurfaceFrameRate(this)
        lensAlpha = 0f
        touching = false
        if (persistentSelection) pendingSelectionSnap = true
        super.onDetachedFromWindow()
    }
}

package com.example.englishoverlay.common

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.os.SystemClock
import android.util.AttributeSet
import android.view.Choreographer
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.widget.ScrollView
import kotlin.math.abs

/**
 * 设置页右侧竖向玻璃胶囊滚动条（V7.1）：与底部胶囊同款 Lens 质感
 * （胶囊形、高光边、色调、按下抬起、速度形变、弹簧回弹），
 * 位置与滚动进度双向同步：
 * - 滚页面 -> 竖条跟随（viewTreeObserver 监听，不覆盖页面原有
 *   OnScrollChangeListener，背景快照失效通知不受影响）；
 * - 拖竖条 -> 页面 1:1 跟随（抓取偏移保留、两端橡皮筋、
 *   速度形变、松手弹簧收形变；页面位置即落点，不额外吸附，
 *   避免拖到任意位置被吸走）。
 * 静止淡出变细（alpha 0.35、宽 6dp），滚动/触摸时显现变宽
 * （alpha 1、宽 14dp，按下抬起 1.14）；只在本视图 28dp 触摸
 * 区内响应，不拦截页面正常滚动。玻璃关闭档为纯色兜底；
 * 完整/简化档用程序化背景 + 同一折射 shader 模拟（竖条下是
 * 页面内容但不采样，诚实标注为着色模拟，不做真折射采样，
 * 避免与底部栏争抢同屏采样预算）。
 */
class GlassScrollBarView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private val density = resources.displayMetrics.density
    private fun dp(v: Float): Float = v * density

    private var scrollView: ScrollView? = null
    private var lastScrollY = -1

    /** 滚动进度 0..1。 */
    private var fraction = 0f
    /** 显现因子 0 静止淡细 .. 1 滚动/触摸显现。 */
    private var reveal = 0f
    private var revealTarget = 0f
    private var dragging = false
    private var grabOffsetPx = 0f
    private var velocityPx = 0f
    private var lastY = 0f
    private var lastMs = 0L
    private var stretch = 1f
    private var stretchVelocity = 0f
    private var pressScale = 1f
    private var pressVelocity = 0f
    private var lastBucket = -1
    private var idleHideAtMs = 0L

    private var frameCallback: Choreographer.FrameCallback? = null
    private var lastFrameNanos = 0L
    private val springOut = FloatArray(2)

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val thumbRect = RectF()
    private val trackRect = RectF()
    private val refraction = LiquidGlassRefraction(density)
    private var proceduralBitmap: android.graphics.Bitmap? = null

    init {
        isClickable = true
        isFocusable = false
        contentDescription = "设置页滚动条，可上下拖动快速滚动"
        // 不抢页面滚动：只处理落在自身触摸区的事件（系统分发保证）。
    }

    /** 绑定设置页 ScrollView（重复绑定先解绑旧监听）。 */
    fun attachTo(target: ScrollView) {
        detach()
        scrollView = target
        lastScrollY = target.scrollY
        syncFromScroll()
        target.viewTreeObserver.addOnScrollChangedListener(scrollListener)
        target.addOnLayoutChangeListener(layoutListener)
    }

    fun detach() {
        scrollView?.let {
            if (it.viewTreeObserver.isAlive) {
                it.viewTreeObserver.removeOnScrollChangedListener(scrollListener)
            }
            it.removeOnLayoutChangeListener(layoutListener)
        }
        scrollView = null
    }

    private val scrollListener = android.view.ViewTreeObserver.OnScrollChangedListener {
        val sv = scrollView ?: return@OnScrollChangedListener
        if (sv.scrollY != lastScrollY) {
            lastScrollY = sv.scrollY
            if (!dragging) syncFromScroll()
            showTemporarily()
        }
    }

    private val layoutListener = OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
        syncFromScroll()
        invalidate()
    }

    override fun onDetachedFromWindow() {
        detach()
        stopFrameLoop()
        super.onDetachedFromWindow()
    }

    private fun maxScroll(): Int {
        val sv = scrollView ?: return 0
        val content = sv.getChildAt(0)?.height ?: 0
        val viewport = sv.height - sv.paddingTop - sv.paddingBottom
        return (content - viewport).coerceAtLeast(0)
    }

    private fun thumbHeightPx(): Float {
        val sv = scrollView ?: return dp(64f)
        val content = (sv.getChildAt(0)?.height ?: 1).coerceAtLeast(1)
        val viewport = (sv.height - sv.paddingTop - sv.paddingBottom)
            .coerceAtLeast(1)
        val ratio = (viewport.toFloat() / content).coerceIn(0.05f, 1f)
        return (height * ratio).coerceIn(dp(56f), dp(180f))
            .coerceAtMost(height.toFloat())
    }

    private fun syncFromScroll() {
        val sv = scrollView ?: return
        val max = maxScroll()
        fraction = if (max > 0) (sv.scrollY.toFloat() / max).coerceIn(0f, 1f)
        else 0f
        invalidate()
    }

    /** 外部设置变化后刷新（档位/参数）。 */
    fun refresh() = invalidate()

    private fun showTemporarily() {
        revealTarget = 1f
        idleHideAtMs = SystemClock.uptimeMillis() + 1200L
        startFrameLoop()
    }

    private fun thumbCenterY(): Float {
        val th = thumbHeightPx()
        val travel = (height - th).coerceAtLeast(0f)
        return th / 2f + fraction * travel
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val sv = scrollView ?: return false
        if (height == 0 || maxScroll() <= 0) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                dragging = true
                revealTarget = 1f
                val cy = thumbCenterY()
                grabOffsetPx = if (abs(event.y - cy) <= thumbHeightPx() / 2f) {
                    cy - event.y
                } else {
                    0f
                }
                velocityPx = 0f
                lastY = event.y
                lastMs = event.eventTime
                lastBucket = (fraction * 10).toInt()
                moveThumbTo(event.y + grabOffsetPx)
                if (AppSettings.current.hapticsEnabled) {
                    performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                }
                startFrameLoop()
            }
            MotionEvent.ACTION_MOVE -> {
                if (!dragging) return false
                val dt = ((event.eventTime - lastMs) / 1000f)
                    .coerceIn(0.001f, 0.1f)
                val v = (event.y - lastY) / dt
                velocityPx = velocityPx * 0.6f + v * 0.4f
                lastY = event.y
                lastMs = event.eventTime
                stretch = 1f + (abs(velocityPx) /
                    height.coerceAtLeast(1).toFloat()).coerceIn(0f, 0.22f)
                moveThumbTo(event.y + grabOffsetPx)
                val bucket = (fraction * 10).toInt()
                if (bucket != lastBucket) {
                    lastBucket = bucket
                    if (AppSettings.current.hapticsEnabled) {
                        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    }
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (!dragging) return false
                dragging = false
                parent?.requestDisallowInterceptTouchEvent(false)
                // 页面落点即当前位置；形变/抬起弹簧回弹，稍后淡出变细。
                idleHideAtMs = SystemClock.uptimeMillis() + 1200L
                startFrameLoop()
            }
            else -> return false
        }
        invalidate()
        return true
    }

    /** 拖动：中心 1:1 跟手（橡皮筋越界），页面同步滚动。 */
    private fun moveThumbTo(centerY: Float) {
        val sv = scrollView ?: return
        val th = thumbHeightPx()
        val minCy = th / 2f
        val maxCy = height - th / 2f
        val cy = LiquidGlassMath.rubberBand(centerY, minCy, maxCy)
        val travel = (maxCy - minCy).coerceAtLeast(1f)
        fraction = ((cy - minCy) / travel).coerceIn(0f, 1f)
        val targetScroll = (fraction * maxScroll()).toInt()
        if (sv.scrollY != targetScroll) {
            sv.scrollTo(0, targetScroll)
            lastScrollY = sv.scrollY
        }
    }

    private fun startFrameLoop() {
        if (frameCallback != null) return
        lastFrameNanos = 0L
        lateinit var callback: Choreographer.FrameCallback
        callback = Choreographer.FrameCallback { frameNanos ->
            frameCallback = null
            if (!isAttachedToWindow) return@FrameCallback
            val dt = if (lastFrameNanos == 0L) 1f / 60f else
                ((frameNanos - lastFrameNanos) / 1_000_000_000f)
                    .coerceIn(0.001f, 0.05f)
            lastFrameNanos = frameNanos
            if (!dragging && SystemClock.uptimeMillis() > idleHideAtMs) {
                revealTarget = 0f
            }
            val settings = AppSettings.current
            // 显现/淡出弹簧趋向目标；形变与抬起弹簧回中性。
            LiquidGlassMath.springStep(
                reveal, 0f, revealTarget,
                settings.glassSpringStiffness, 0.9f, dt, springOut
            )
            reveal = springOut[0].coerceIn(0f, 1f)
            if (!dragging) {
                LiquidGlassMath.springStep(
                    stretch, stretchVelocity, 1f,
                    settings.glassSpringStiffness,
                    settings.glassSpringDamping, dt, springOut
                )
                stretch = springOut[0]; stretchVelocity = springOut[1]
            }
            LiquidGlassMath.springStep(
                pressScale, pressVelocity,
                if (dragging) 1.14f else 1f,
                if (dragging) 500f else 350f,
                if (dragging) 0.6f else 0.55f, dt, springOut
            )
            pressScale = springOut[0]; pressVelocity = springOut[1]
            invalidate()
            val settled = abs(reveal - revealTarget) < 0.01f &&
                abs(stretch - 1f) < 0.002f &&
                abs(pressScale - if (dragging) 1.14f else 1f) < 0.002f &&
                !dragging
            if (!settled || revealTarget > 0f &&
                SystemClock.uptimeMillis() <= idleHideAtMs) {
                frameCallback = callback
                Choreographer.getInstance().postFrameCallback(callback)
            }
        }
        frameCallback = callback
        Choreographer.getInstance().postFrameCallback(callback)
    }

    private fun stopFrameLoop() {
        frameCallback?.let { Choreographer.getInstance().removeFrameCallback(it) }
        frameCallback = null
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width == 0 || height == 0 || maxScroll() <= 0) return
        val settings = AppSettings.current
        val alpha = 0.35f + 0.65f * reveal
        val barWidth = dp(6f) + dp(8f) * reveal
        val right = width - dp(4f)
        val left = right - barWidth
        // 轨道：细玻璃胶囊（静止只见细线，显现时加宽）
        trackRect.set(left, dp(2f), right, height - dp(2f))
        paint.style = Paint.Style.FILL
        paint.shader = null
        paint.color = Color.argb(
            (alpha * 0.28f * 255).toInt().coerceIn(0, 255), 255, 255, 255)
        canvas.drawRoundRect(
            trackRect, barWidth / 2f, barWidth / 2f, paint)
        // Lens 拇指：胶囊形，速度纵向拉伸、横向体积守恒、按下抬起
        val th = thumbHeightPx() * stretch * pressScale
        val tw = (barWidth + dp(2f) * reveal) * pressScale /
            stretch.coerceAtLeast(0.5f)
        val cy = thumbCenterY()
        thumbRect.set(right - tw, cy - th / 2f, right, cy + th / 2f)
        val corner = tw / 2f
        var drawn = false
        if (settings.glassMode != 3 && refraction.isAvailable) {
            val bw = thumbRect.width().toInt().coerceAtLeast(1)
            val bh = thumbRect.height().toInt().coerceAtLeast(1)
            var bmp = proceduralBitmap
            if (bmp == null || bmp.width != bw || bmp.height != bh) {
                bmp = LiquidGlassRefraction.createProceduralBackdrop(bw, bh)
                proceduralBitmap = bmp
            }
            if (bmp != null) {
                // 着色模拟：程序化背景喂同一折射 shader（非真采样）。
                // 位图与拇指同尺寸，offset 需把视图坐标映射到位图：
                // shader 以 coord+offset 采样，故 offset=-thumbRect 左上。
                drawn = refraction.drawGlass(
                    canvas, thumbRect, corner, alpha,
                    GlassDrawParams(
                        refractionPx = dp(settings.glassRefractionDp * 1.5f),
                        edgeBandPx = dp(maxOf(settings.glassEdgeBandDp, 20f)),
                        blurPx = dp(1f),
                        dispersionPx = dp(settings.glassDispersionDp * 1.5f),
                        fillWhite = 0.10f,
                        rimWidthPx = dp(1.5f),
                        rimStrength = settings.glassRimStrength * 1.25f,
                        magnify = settings.glassMagnify,
                        saturation = 1.25f,
                        brightness = 0.02f,
                        suppress = 0.28f
                    ),
                    bmp, -thumbRect.left, -thumbRect.top
                )
            }
        }
        if (!drawn) {
            // 兜底/简化着色玻璃：渐变填充 + 高光边 + 顶部反光
            paint.shader = LinearGradient(
                thumbRect.left, thumbRect.top, thumbRect.right, thumbRect.bottom,
                intArrayOf(
                    Color.argb((alpha * 0.42f * 255).toInt(), 255, 255, 255),
                    Color.argb((alpha * 0.16f * 255).toInt(), 255, 255, 255)
                ),
                null, Shader.TileMode.CLAMP
            )
            canvas.drawRoundRect(thumbRect, corner, corner, paint)
            paint.shader = null
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = dp(1.2f)
            paint.color = Color.argb(
                (alpha * settings.glassRimStrength.coerceIn(0f, 1f) *
                    0.75f * 255).toInt().coerceIn(0, 255), 255, 255, 255)
            canvas.drawRoundRect(thumbRect, corner, corner, paint)
            paint.style = Paint.Style.FILL
        }
        // 主题色中心点：静止细条时也可辨认位置
        paint.color = Color.argb(
            (alpha * 255).toInt().coerceIn(0, 255),
            Color.red(settings.accentColor),
            Color.green(settings.accentColor),
            Color.blue(settings.accentColor)
        )
        canvas.drawCircle(
            thumbRect.centerX(), cy, dp(2f) + dp(1f) * reveal, paint)
    }
}

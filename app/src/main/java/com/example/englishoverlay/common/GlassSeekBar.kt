package com.example.englishoverlay.common

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.provider.Settings
import android.util.AttributeSet
import android.view.Choreographer
import android.view.MotionEvent
import androidx.appcompat.widget.AppCompatSeekBar
import androidx.core.graphics.ColorUtils
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * V8.7 玻璃滑杆（重造）：全部参数滑杆与底部胶囊同族玻璃——
 * 深墨蓝玻璃胶囊轨道（内阴影凹槽 + 上下高光边 + 顶部反光）、
 * 主题色玻璃进度填充（纵向渐变 + 反光 + 末端光晕）、圆角透镜
 * 拇指（对角玻璃渐变 + 内柔光 + 双层高光边 + 镜面反光带 +
 * 中心环点）。按下透镜弹簧抬起放大、拖动速度形变（横拉伸/
 * 纵压缩体积守恒）、松手弹簧回落，跟手判定仍走原生 SeekBar。
 *
 * 按用户要求外观参数固定写死，不读 AppSettings 玻璃设置、
 * 调玻璃参数不与滑杆互通；仅填充/透镜色调跟随应用主题色。
 * [hueSpectrum] 时轨道内嵌彩虹色谱条（色相滑杆），透镜本体
 * 染当前色相色，位置与颜色一一对应不靠数值猜。
 */
class GlassSeekBar @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = androidx.appcompat.R.attr.seekBarStyle
) : AppCompatSeekBar(context, attrs, defStyleAttr) {

    private val density = resources.displayMetrics.density
    private fun dp(v: Float): Float = v * density

    /** RectF.inset 为 API26+，minSdk23 手动内缩防低版本 NoSuchMethod。 */
    private fun RectF.insetBy(dx: Float, dy: Float) {
        left += dx; top += dy; right -= dx; bottom -= dy
    }

    /** 色相模式：轨道内嵌彩虹色谱，透镜染当前色。设置页开启。 */
    var hueSpectrum: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val trackRect = RectF()
    private val innerRect = RectF()
    private val fillRect = RectF()
    private val lensRect = RectF()
    private val sheenRect = RectF()
    private val clipPath = Path()

    // ---- 弹簧状态（固定参数：抬起 k=500/ζ=0.6，落下 k=350/ζ=0.55）----
    private var pressScale = 1f
    private var pressVelocity = 0f
    private var pressTarget = 1f
    /** 拖动速度形变：横向拉伸量（弹簧衰减回 0）。 */
    private var stretch = 0f
    private var stretchVelocity = 0f
    private var lastTouchX = 0f
    private var lastTouchMs = 0L
    private var framePosted = false
    private var lastFrameNs = 0L
    private val springOut = FloatArray(2)

    private val frameCallback = Choreographer.FrameCallback { ns ->
        framePosted = false
        val dt = if (lastFrameNs == 0L) 1f / 60f
            else ((ns - lastFrameNs) / 1_000_000_000f).coerceIn(0.001f, 0.05f)
        lastFrameNs = ns
        val lifting = pressTarget > 1f
        LiquidGlassMath.springStep(
            pressScale, pressVelocity, pressTarget,
            if (lifting) 500f else 350f, if (lifting) 0.6f else 0.55f,
            dt, springOut
        )
        pressScale = springOut[0]; pressVelocity = springOut[1]
        LiquidGlassMath.springStep(stretch, stretchVelocity, 0f, 380f, 0.72f, dt, springOut)
        stretch = springOut[0]; stretchVelocity = springOut[1]
        invalidate()
        val settled = abs(pressScale - pressTarget) < 0.002f &&
            abs(pressVelocity) < 0.02f && abs(stretch) < 0.002f &&
            abs(stretchVelocity) < 0.02f
        if (settled) {
            pressScale = pressTarget; pressVelocity = 0f
            stretch = 0f; stretchVelocity = 0f
            lastFrameNs = 0L
            invalidate()
        } else {
            postFrame()
        }
    }

    private fun postFrame() {
        if (framePosted) return
        framePosted = true
        Choreographer.getInstance().postFrameCallback(frameCallback)
    }

    init {
        progressDrawable = TransparentDrawable(dp(48f).roundToInt(), dp(36f).roundToInt())
        thumb = TransparentDrawable(dp(48f).roundToInt(), dp(36f).roundToInt())
        splitTrack = false
        thumbOffset = 0
        val minPad = dp(27f).roundToInt()
        setPaddingRelative(
            maxOf(paddingStart, minPad), maxOf(paddingTop, dp(5f).roundToInt()),
            maxOf(paddingEnd, minPad), maxOf(paddingBottom, dp(5f).roundToInt())
        )
        minimumHeight = dp(46f).roundToInt()
    }

    private class TransparentDrawable(
        private val w: Int, private val h: Int
    ) : Drawable() {
        override fun draw(canvas: Canvas) = Unit
        override fun setAlpha(alpha: Int) = Unit
        override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) = Unit
        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSPARENT
        override fun getIntrinsicWidth(): Int = w
        override fun getIntrinsicHeight(): Int = h
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        val minH = dp(46f).roundToInt()
        if (measuredHeight < minH) setMeasuredDimension(measuredWidth, minH)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                pressTarget = if (reducedMotion()) 1f else 1.14f
                lastTouchX = event.x
                lastTouchMs = event.eventTime
                postFrame()
            }
            MotionEvent.ACTION_MOVE -> {
                val dtMs = (event.eventTime - lastTouchMs).coerceAtLeast(1L)
                val velocity = (event.x - lastTouchX) / dtMs * 1000f // px/s
                // 速度形变：快拖横拉伸上限 10%，弹簧衰减，不跳变
                stretchVelocity += (velocity / dp(900f)).coerceIn(-0.6f, 0.6f)
                lastTouchX = event.x
                lastTouchMs = event.eventTime
                postFrame()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                pressTarget = 1f
                postFrame()
            }
        }
        return super.onTouchEvent(event)
    }

    private fun reducedMotion(): Boolean = runCatching {
        Settings.Global.getFloat(
            context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f
        ) == 0f
    }.getOrDefault(false)

    override fun onDetachedFromWindow() {
        Choreographer.getInstance().removeFrameCallback(frameCallback)
        framePosted = false
        lastFrameNs = 0L
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        if (width <= 0 || height <= 0) return
        // V8.8 防闪退：两页首次可见时 24 条滑杆同帧首绘，任一
        // 绘制异常只降级本条滑杆，绝不拖垮进程。
        runCatching { drawGlass(canvas) }
    }

    private fun drawGlass(canvas: Canvas) {
        val accent = ThemeAccent.current.accent
        val accentPressed = ThemeAccent.current.pressed
        val left = paddingLeft.toFloat()
        val right = (width - paddingRight).toFloat()
        val range = (right - left).coerceAtLeast(1f)
        val centerY = height / 2f
        val fraction = if (max > 0) (progress.toFloat() / max).coerceIn(0f, 1f) else 0f
        val rtl = layoutDirection == LAYOUT_DIRECTION_RTL
        val lensCx = if (rtl) right - fraction * range else left + fraction * range
        val layerAlpha = if (isEnabled) 255 else 115
        val save = if (layerAlpha < 255) canvas.saveLayerAlpha(
            0f, 0f, width.toFloat(), height.toFloat(), layerAlpha
        ) else canvas.save()

        // ---------- 玻璃胶囊轨道 ----------
        val trackH = dp(30f)
        trackRect.set(left - dp(7f), centerY - trackH / 2f, right + dp(7f), centerY + trackH / 2f)
        val trackRadius = trackH / 2f
        // 轨道投影
        paint.style = Paint.Style.FILL
        paint.shader = null
        paint.color = 0x38000000
        innerRect.set(trackRect); innerRect.offset(0f, dp(1.5f))
        canvas.drawRoundRect(innerRect, trackRadius, trackRadius, paint)
        // 轨道本体：深墨蓝纵向玻璃渐变
        paint.shader = LinearGradient(
            0f, trackRect.top, 0f, trackRect.bottom,
            intArrayOf(0xF22E3D57.toInt(), 0xF21A2438.toInt(), 0xF20B1020.toInt()),
            floatArrayOf(0f, 0.5f, 1f), Shader.TileMode.CLAMP
        )
        canvas.drawRoundRect(trackRect, trackRadius, trackRadius, paint)
        paint.shader = null
        // 凹槽内阴影：顶部内侧暗带，显凹陷
        clipPath.reset()
        clipPath.addRoundRect(trackRect, trackRadius, trackRadius, Path.Direction.CW)
        val clipSave = canvas.save()
        canvas.clipPath(clipPath)
        paint.shader = LinearGradient(
            0f, trackRect.top, 0f, trackRect.top + trackH * 0.45f,
            0x59000000, 0x00000000, Shader.TileMode.CLAMP
        )
        canvas.drawRect(trackRect, paint)
        paint.shader = null

        if (hueSpectrum) {
            // 色谱条内嵌玻璃轨道：彩虹渐变 + 上下玻璃反光压层
            val barH = dp(16f)
            fillRect.set(
                trackRect.left + dp(5f), centerY - barH / 2f,
                trackRect.right - dp(5f), centerY + barH / 2f
            )
            paint.shader = LinearGradient(
                fillRect.left, 0f, fillRect.right, 0f,
                intArrayOf(
                    0xFFFF5A5A.toInt(), 0xFFFFB84D.toInt(), 0xFFFFE14D.toInt(),
                    0xFF6FE07A.toInt(), 0xFF4DC9E0.toInt(), 0xFF5A7BFF.toInt(),
                    0xFFB45AFF.toInt(), 0xFFFF5A8A.toInt(), 0xFFFF5A5A.toInt()
                ),
                null, Shader.TileMode.CLAMP
            )
            canvas.drawRoundRect(fillRect, barH / 2f, barH / 2f, paint)
            paint.shader = LinearGradient(
                0f, fillRect.top, 0f, fillRect.bottom,
                intArrayOf(0x4DFFFFFF, 0x00FFFFFF, 0x33000000),
                floatArrayOf(0f, 0.45f, 1f), Shader.TileMode.CLAMP
            )
            canvas.drawRoundRect(fillRect, barH / 2f, barH / 2f, paint)
            paint.shader = null
        } else {
            // ---------- 进度填充：主题色玻璃 ----------
            val fillH = dp(20f)
            val fillLeft = if (rtl) lensCx else trackRect.left + dp(5f)
            val fillRight = if (rtl) trackRect.right - dp(5f) else lensCx
            if (fillRight - fillLeft > dp(3f)) {
                fillRect.set(fillLeft, centerY - fillH / 2f, fillRight, centerY + fillH / 2f)
                paint.shader = LinearGradient(
                    0f, fillRect.top, 0f, fillRect.bottom,
                    intArrayOf(
                        ColorUtils.setAlphaComponent(
                            ColorUtils.blendARGB(accent, Color.WHITE, 0.35f), 0xE6),
                        ColorUtils.setAlphaComponent(accent, 0xD9),
                        ColorUtils.setAlphaComponent(accentPressed, 0xE6)
                    ),
                    floatArrayOf(0f, 0.5f, 1f), Shader.TileMode.CLAMP
                )
                canvas.drawRoundRect(fillRect, fillH / 2f, fillH / 2f, paint)
                paint.shader = null
                // 填充顶部镜面反光
                sheenRect.set(
                    fillRect.left + dp(5f), fillRect.top + dp(1.5f),
                    fillRect.right - dp(5f), fillRect.top + fillH * 0.40f
                )
                if (sheenRect.width() > dp(6f)) {
                    paint.shader = LinearGradient(
                        0f, sheenRect.top, 0f, sheenRect.bottom,
                        0x66FFFFFF, 0x00FFFFFF, Shader.TileMode.CLAMP
                    )
                    canvas.drawRoundRect(
                        sheenRect, sheenRect.height() / 2f, sheenRect.height() / 2f, paint)
                    paint.shader = null
                }
                // 填充末端光晕（透镜下透出）
                paint.color = ColorUtils.setAlphaComponent(accent, 0x40)
                canvas.drawCircle(lensCx, centerY, dp(15f), paint)
            }
        }
        canvas.restoreToCount(clipSave)
        // 轨道高光边：上亮下暗双线（玻璃厚度）
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = dp(1f)
        paint.color = 0x40FFFFFF
        canvas.drawRoundRect(trackRect, trackRadius, trackRadius, paint)
        innerRect.set(trackRect); innerRect.insetBy(dp(1.2f), dp(1.2f))
        paint.color = 0x1AFFFFFF
        canvas.drawRoundRect(innerRect, trackRadius - dp(1.2f), trackRadius - dp(1.2f), paint)
        // 轨道顶部反光带
        paint.style = Paint.Style.FILL
        sheenRect.set(
            trackRect.left + dp(12f), trackRect.top + dp(2f),
            trackRect.right - dp(12f), trackRect.top + trackH * 0.34f
        )
        paint.shader = LinearGradient(
            0f, sheenRect.top, 0f, sheenRect.bottom,
            0x2EFFFFFF, 0x00FFFFFF, Shader.TileMode.CLAMP
        )
        canvas.drawRoundRect(sheenRect, sheenRect.height() / 2f, sheenRect.height() / 2f, paint)
        paint.shader = null

        // ---------- 透镜拇指 ----------
        val stretchX = 1f + stretch.coerceIn(-0.10f, 0.10f)
        val lensW = dp(48f) * pressScale * stretchX
        val lensH = dp(36f) * pressScale / stretchX
        lensRect.set(
            lensCx - lensW / 2f, centerY - lensH / 2f,
            lensCx + lensW / 2f, centerY + lensH / 2f
        )
        val lensRadius = lensH / 2f * 0.62f
        val lensTint = if (hueSpectrum) {
            Color.HSVToColor(floatArrayOf(fraction * 360f, 0.60f, 0.97f))
        } else accent
        // 投影（抬起加深下移）
        val lift = ((pressScale - 1f) / 0.14f).coerceIn(0f, 1f)
        paint.style = Paint.Style.FILL
        paint.color = ColorUtils.setAlphaComponent(Color.BLACK, (64 + 40 * lift).toInt())
        innerRect.set(lensRect); innerRect.offset(0f, dp(2f + 2f * lift))
        canvas.drawRoundRect(innerRect, lensRadius, lensRadius, paint)
        // 本体：对角玻璃渐变（左上亮 → 色调 → 右下暗）
        paint.shader = LinearGradient(
            lensRect.left, lensRect.top, lensRect.right, lensRect.bottom,
            intArrayOf(
                0x73FFFFFF,
                ColorUtils.setAlphaComponent(lensTint, 0x66),
                0x40000000
            ),
            floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP
        )
        canvas.drawRoundRect(lensRect, lensRadius, lensRadius, paint)
        paint.shader = null
        // 内柔光：贴边宽描边低 alpha
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = dp(3f)
        paint.color = 0x26FFFFFF
        innerRect.set(lensRect); innerRect.insetBy(dp(1.8f), dp(1.8f))
        canvas.drawRoundRect(
            innerRect, (lensRadius - dp(1.8f)).coerceAtLeast(0f),
            (lensRadius - dp(1.8f)).coerceAtLeast(0f), paint)
        // 镜面反光带：顶部斜切亮带（裁在透镜内）
        val lensClipSave = canvas.save()
        clipPath.reset()
        clipPath.addRoundRect(lensRect, lensRadius, lensRadius, Path.Direction.CW)
        canvas.clipPath(clipPath)
        paint.style = Paint.Style.FILL
        sheenRect.set(
            lensRect.left + dp(6f), lensRect.top + dp(2f),
            lensRect.right - dp(6f), lensRect.top + lensH * 0.42f
        )
        paint.shader = LinearGradient(
            0f, sheenRect.top, 0f, sheenRect.bottom,
            0x80FFFFFF, 0x00FFFFFF, Shader.TileMode.CLAMP
        )
        canvas.drawRoundRect(sheenRect, sheenRect.height() / 2f, sheenRect.height() / 2f, paint)
        paint.shader = null
        // 底内阴影
        sheenRect.set(
            lensRect.left, lensRect.bottom - lensH * 0.32f,
            lensRect.right, lensRect.bottom
        )
        paint.shader = LinearGradient(
            0f, sheenRect.top, 0f, sheenRect.bottom,
            0x00000000, 0x2E000000, Shader.TileMode.CLAMP
        )
        canvas.drawRect(sheenRect, paint)
        paint.shader = null
        canvas.restoreToCount(lensClipSave)
        // 高光边：外白边 + 内色调边
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = dp(1.2f)
        paint.color = 0xB3FFFFFF.toInt()
        canvas.drawRoundRect(lensRect, lensRadius, lensRadius, paint)
        innerRect.set(lensRect); innerRect.insetBy(dp(1.6f), dp(1.6f))
        paint.strokeWidth = dp(1f)
        paint.color = ColorUtils.setAlphaComponent(lensTint, 0xB3)
        canvas.drawRoundRect(
            innerRect, (lensRadius - dp(1.6f)).coerceAtLeast(0f),
            (lensRadius - dp(1.6f)).coerceAtLeast(0f), paint)
        // 中心环点：外环 + 实心点，标示当前值
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = dp(1.4f)
        paint.color = 0xCCFFFFFF.toInt()
        canvas.drawCircle(lensCx, centerY, dp(5f) * pressScale, paint)
        paint.style = Paint.Style.FILL
        paint.color = ColorUtils.setAlphaComponent(
            if (hueSpectrum) lensTint else accentPressed, 0xF2)
        canvas.drawCircle(lensCx, centerY, dp(3f) * pressScale, paint)
        paint.color = Color.TRANSPARENT

        canvas.restoreToCount(save)
    }
}

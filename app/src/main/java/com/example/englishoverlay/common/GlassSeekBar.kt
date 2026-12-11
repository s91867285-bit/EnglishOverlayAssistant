package com.example.englishoverlay.common

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.provider.Settings
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.animation.OvershootInterpolator
import androidx.appcompat.widget.AppCompatSeekBar
import androidx.core.graphics.ColorUtils
import kotlin.math.roundToInt

/**
 * V8.6 玻璃滑杆：全部参数调整滑杆统一换成与底部胶囊相似的玻璃
 * 效果——玻璃胶囊轨道 + 圆角透镜拇指（高光边、顶部反光、按下
 * 抬起放大）。按用户要求外观参数固定写死（轨道高/透镜尺寸/圆弧
 * 度/高光强度都不读 AppSettings 玻璃设置，调玻璃参数不与滑杆
 * 互通），仅进度填充与透镜色调跟随应用主题色。
 *
 * 仍是真 SeekBar：数值/步进/监听/拖动判定全部走原生逻辑，
 * 本类只接管绘制（原生 progress/thumb 换透明占位）与按下缩放。
 */
class GlassSeekBar @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = androidx.appcompat.R.attr.seekBarStyle
) : AppCompatSeekBar(context, attrs, defStyleAttr) {

    private val density = resources.displayMetrics.density
    private fun dp(v: Float): Float = v * density

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val trackRect = RectF()
    private val fillRect = RectF()
    private val lensRect = RectF()
    private val sheenRect = RectF()

    /** 按下抬起缩放（1.0 常态 → 1.14 按下，弹簧过冲）。 */
    private var pressScale = 1f
    private var pressAnimator: ValueAnimator? = null

    init {
        // 原生绘制全部透明化，改由 onDraw 画玻璃轨道+透镜
        progressDrawable = TransparentDrawable(dp(46f).roundToInt(), dp(34f).roundToInt())
        thumb = TransparentDrawable(dp(46f).roundToInt(), dp(34f).roundToInt())
        splitTrack = false
        thumbOffset = 0
        // 透镜宽 46dp，左右 padding 至少 25dp 防极端位置裁切
        val minPad = dp(25f).roundToInt()
        setPaddingRelative(
            maxOf(paddingStart, minPad), maxOf(paddingTop, dp(4f).roundToInt()),
            maxOf(paddingEnd, minPad), maxOf(paddingBottom, dp(4f).roundToInt())
        )
        minimumHeight = dp(42f).roundToInt()
    }

    private class TransparentDrawable(
        private val w: Int,
        private val h: Int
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
        val minH = dp(42f).roundToInt()
        if (measuredHeight < minH) {
            setMeasuredDimension(measuredWidth, minH)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> animatePress(1.14f)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> animatePress(1f)
        }
        return super.onTouchEvent(event)
    }

    private fun animatePress(target: Float) {
        pressAnimator?.cancel()
        if (reducedMotion()) {
            pressScale = target
            invalidate()
            return
        }
        pressAnimator = ValueAnimator.ofFloat(pressScale, target).apply {
            duration = 200
            interpolator = OvershootInterpolator(1.6f)
            addUpdateListener {
                pressScale = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    private fun reducedMotion(): Boolean = runCatching {
        Settings.Global.getFloat(
            context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f
        ) == 0f
    }.getOrDefault(false)

    override fun onDetachedFromWindow() {
        pressAnimator?.cancel()
        pressAnimator = null
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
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
        val save = canvas.saveLayerAlpha(0f, 0f, width.toFloat(), height.toFloat(), layerAlpha)

        // ---- 玻璃胶囊轨道（固定参数：高 30dp，深墨蓝渐变+白高光边）----
        val trackH = dp(30f)
        trackRect.set(left - dp(6f), centerY - trackH / 2f, right + dp(6f), centerY + trackH / 2f)
        val trackRadius = trackH / 2f
        paint.style = Paint.Style.FILL
        paint.shader = LinearGradient(
            0f, trackRect.top, 0f, trackRect.bottom,
            intArrayOf(0xE62A3550.toInt(), 0xE6131A2C.toInt(), 0xE60B1020.toInt()),
            floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP
        )
        canvas.drawRoundRect(trackRect, trackRadius, trackRadius, paint)
        paint.shader = null
        // 轨道高光边
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = dp(1f)
        paint.color = 0x2EFFFFFF
        canvas.drawRoundRect(trackRect, trackRadius, trackRadius, paint)
        // 轨道顶部反光
        paint.style = Paint.Style.FILL
        sheenRect.set(
            trackRect.left + dp(10f), trackRect.top + dp(2f),
            trackRect.right - dp(10f), trackRect.top + trackH * 0.38f
        )
        paint.shader = LinearGradient(
            0f, sheenRect.top, 0f, sheenRect.bottom,
            0x24FFFFFF, 0x00FFFFFF, Shader.TileMode.CLAMP
        )
        canvas.drawRoundRect(sheenRect, sheenRect.height() / 2f, sheenRect.height() / 2f, paint)
        paint.shader = null

        // ---- 进度填充（主题色玻璃，裁在轨道胶囊内）----
        val fillH = dp(22f)
        val fillLeft = if (rtl) lensCx else trackRect.left + dp(4f)
        val fillRight = if (rtl) trackRect.right - dp(4f) else lensCx
        if (fillRight - fillLeft > dp(4f)) {
            fillRect.set(fillLeft, centerY - fillH / 2f, fillRight, centerY + fillH / 2f)
            val clipSave = canvas.save()
            val clipPath = android.graphics.Path().apply {
                addRoundRect(trackRect, trackRadius, trackRadius, android.graphics.Path.Direction.CW)
            }
            canvas.clipPath(clipPath)
            paint.style = Paint.Style.FILL
            paint.shader = LinearGradient(
                fillRect.left, 0f, fillRect.right, 0f,
                intArrayOf(
                    ColorUtils.setAlphaComponent(accentPressed, 0xD9),
                    ColorUtils.setAlphaComponent(accent, 0xC7)
                ),
                null, Shader.TileMode.CLAMP
            )
            canvas.drawRoundRect(fillRect, fillH / 2f, fillH / 2f, paint)
            paint.shader = null
            // 填充顶部反光
            sheenRect.set(
                fillRect.left + dp(6f), fillRect.top + dp(1.5f),
                fillRect.right - dp(6f), fillRect.top + fillH * 0.42f
            )
            if (sheenRect.width() > dp(8f)) {
                paint.shader = LinearGradient(
                    0f, sheenRect.top, 0f, sheenRect.bottom,
                    0x40FFFFFF, 0x00FFFFFF, Shader.TileMode.CLAMP
                )
                canvas.drawRoundRect(
                    sheenRect, sheenRect.height() / 2f, sheenRect.height() / 2f, paint
                )
                paint.shader = null
            }
            canvas.restoreToCount(clipSave)
        }

        // ---- 透镜拇指（固定参数：46×34dp，圆弧度 62%，按下放大）----
        val lensW = dp(46f) * pressScale
        val lensH = dp(34f) * pressScale
        lensRect.set(
            lensCx - lensW / 2f, centerY - lensH / 2f,
            lensCx + lensW / 2f, centerY + lensH / 2f
        )
        val lensRadius = lensH / 2f * 0.62f
        // 透镜投影
        paint.style = Paint.Style.FILL
        paint.color = 0x40000000
        val shadowRect = RectF(lensRect).apply { offset(0f, dp(2f)) }
        canvas.drawRoundRect(shadowRect, lensRadius, lensRadius, paint)
        // 透镜本体：白→主题色调→暗的玻璃渐变
        paint.shader = LinearGradient(
            0f, lensRect.top, 0f, lensRect.bottom,
            intArrayOf(
                0x61FFFFFF,
                ColorUtils.setAlphaComponent(accent, 0x59),
                0x2E000000
            ),
            floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP
        )
        canvas.drawRoundRect(lensRect, lensRadius, lensRadius, paint)
        paint.shader = null
        // 透镜顶部反光
        sheenRect.set(
            lensRect.left + dp(7f), lensRect.top + dp(2.5f),
            lensRect.right - dp(7f), lensRect.top + lensH * 0.4f
        )
        paint.shader = LinearGradient(
            0f, sheenRect.top, 0f, sheenRect.bottom,
            0x59FFFFFF, 0x00FFFFFF, Shader.TileMode.CLAMP
        )
        canvas.drawRoundRect(sheenRect, sheenRect.height() / 2f, sheenRect.height() / 2f, paint)
        paint.shader = null
        // 高光边：外白边 + 内主题色边
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = dp(1.2f)
        paint.color = 0x8CFFFFFF.toInt()
        canvas.drawRoundRect(lensRect, lensRadius, lensRadius, paint)
        val innerRect = RectF(lensRect).apply { inset(dp(1.6f), dp(1.6f)) }
        paint.strokeWidth = dp(1f)
        paint.color = ColorUtils.setAlphaComponent(accent, 0x99)
        canvas.drawRoundRect(
            innerRect, (lensRadius - dp(1.6f)).coerceAtLeast(0f),
            (lensRadius - dp(1.6f)).coerceAtLeast(0f), paint
        )
        // 中心小点（主题色，标示当前值位置）
        paint.style = Paint.Style.FILL
        paint.color = ColorUtils.setAlphaComponent(accentPressed, 0xE6)
        canvas.drawCircle(lensCx, centerY, dp(3f) * pressScale, paint)
        paint.color = Color.TRANSPARENT

        canvas.restoreToCount(save)
    }
}

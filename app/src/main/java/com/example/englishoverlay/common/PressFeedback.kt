package com.example.englishoverlay.common

import android.annotation.SuppressLint
import android.graphics.drawable.GradientDrawable
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View

/**
 * 深夜词典按下反馈：scale 0.98 + accent_soft 提亮层，120ms。
 * 触摸监听返回 false，不拦截点击/长按等原有逻辑。
 * [cornerRadiusDp] 为提亮层圆角，与目标背景圆角对齐。
 */
@SuppressLint("ClickableViewAccessibility")
fun View.applyPressFeedback(cornerRadiusDp: Float = 16f) {
    val highlight = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = cornerRadiusDp * resources.displayMetrics.density
        // 用当前主题 soft 而非资源黄铜：主题已切换后新建的反馈层也正确。
        setColor(ThemeAccent.current.soft)
        alpha = 0
    }
    foreground = highlight
    setOnTouchListener { view, event ->
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                view.hapticIfEnabled()
                view.animate().scaleX(0.98f).scaleY(0.98f).setDuration(120).start()
                highlight.alpha = 255
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                view.animate().scaleX(1f).scaleY(1f).setDuration(120).start()
                highlight.alpha = 0
            }
        }
        false
    }
}

/** 按设置「震动反馈」决定是否轻震；全应用点按震动统一走这里。 */
fun View.hapticIfEnabled() {
    if (AppSettings.current.hapticsEnabled) {
        performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
    }
}

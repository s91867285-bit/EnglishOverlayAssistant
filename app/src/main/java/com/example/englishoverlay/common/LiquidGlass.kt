package com.example.englishoverlay.common

import android.app.Activity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.animation.OvershootInterpolator
import android.widget.Button

/**
 * 按压反馈（V5.2 恢复 V4.6 玻璃手感数值）：
 * 按下收缩约 0.94，松手弹簧过冲回弹。纯 scale 属性动画，静止零动画
 * 零重绘，不消费触摸事件，点击照常触发。函数签名保留，调用点不变。
 * 悬浮窗玻璃绘制见 OverlayService 的 GlassPanelLayout/GlassBallLayout。
 */
fun View.attachLiquidPress(pressedScale: Float = 0.94f) {
    setOnTouchListener { view, event ->
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN ->
                view.animate().scaleX(pressedScale).scaleY(pressedScale)
                    .setDuration(90).start()
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                view.animate().scaleX(1f).scaleY(1f).setDuration(300)
                    .setInterpolator(OvershootInterpolator(2.2f)).start()
        }
        false
    }
}

/** 给当前界面里所有按钮统一挂上按压反馈。 */
fun Activity.applyLiquidGlassPress() {
    val root = findViewById<ViewGroup>(android.R.id.content) ?: return
    applyToButtons(root)
}

private fun applyToButtons(view: View) {
    if (view is Button) view.attachLiquidPress()
    if (view is ViewGroup) {
        for (i in 0 until view.childCount) applyToButtons(view.getChildAt(i))
    }
}

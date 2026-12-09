package com.example.englishoverlay.common

import android.app.Activity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.animation.OvershootInterpolator
import android.widget.Button

/**
 * 按压反馈（深夜词典版，旧 Liquid Glass 玻璃绘制已废弃）：
 * 按下轻微收缩，松手克制回弹。纯 scale 属性动画，静止零动画零重绘，
 * 不消费触摸事件，点击照常触发。函数签名保留，调用点不变。
 */
fun View.attachLiquidPress(pressedScale: Float = 0.97f) {
    setOnTouchListener { view, event ->
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN ->
                view.animate().scaleX(pressedScale).scaleY(pressedScale)
                    .setDuration(90).start()
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                view.animate().scaleX(1f).scaleY(1f).setDuration(240)
                    .setInterpolator(OvershootInterpolator(1.8f)).start()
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

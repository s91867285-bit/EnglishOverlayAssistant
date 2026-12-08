package com.example.englishoverlay.common

import android.app.Activity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.animation.OvershootInterpolator
import android.widget.Button

/**
 * Liquid Glass 按压反馈：按下时轻微收缩（液态挤压），松手弹簧回弹并带一点过冲。
 * 只用硬件加速的属性动画（scale），静止时零动画、零重绘，不影响流畅度。
 * 不消费触摸事件，点击照常触发。
 */
fun View.attachLiquidPress(pressedScale: Float = 0.96f) {
    setOnTouchListener { view, event ->
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN ->
                view.animate().scaleX(pressedScale).scaleY(pressedScale)
                    .setDuration(90).start()
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                view.animate().scaleX(1f).scaleY(1f).setDuration(320)
                    .setInterpolator(OvershootInterpolator(2.6f)).start()
        }
        false
    }
}

/** 给当前界面里所有按钮统一挂上 Liquid Glass 按压反馈。 */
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

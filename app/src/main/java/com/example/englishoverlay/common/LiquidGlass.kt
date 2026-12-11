package com.example.englishoverlay.common

import android.app.Activity
import android.content.Context
import android.os.PowerManager
import android.provider.Settings
import android.view.animation.LinearInterpolator
import android.view.Choreographer
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import java.util.WeakHashMap
import kotlin.math.abs

/**
 * 按压反馈（V7.0）：按下收缩、松手弹簧过冲回弹。刚度/阻尼读
 * 设置 glassSpringStiffness/glassSpringDamping（默认 380/0.72，
 * 过冲 <6%），非等比形变纵向阻尼比横向大 0.08，横纵回弹节奏
 * 不同步产生液态果冻感。纯 scale 变换，静止零动画零重绘，
 * 不消费触摸事件，点击照常触发。移除动画/省电时 120ms 线性
 * 无形变（只做等比缩放过渡）。玻璃栏见 [GlassCapsuleBar]。
 */
fun View.attachLiquidPress(pressedScale: Float = 0.94f) {
    setOnTouchListener { view, event ->
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> view.springPressTo(pressedScale)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> view.springPressTo(1f)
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

/** 单个 View 的按压弹簧状态（横纵独立速度，非等比形变）。 */
private class PressSpringState {
    var target = 1f
    var velocityX = 0f
    var velocityY = 0f
    var running = false
    var lastFrameNanos = 0L
    val out = FloatArray(2)
}

/**
 * 按压弹簧状态表：WeakHashMap 避免 View 泄漏；只在主线程触摸/
 * 帧回调里访问。同一 View 的 attachLiquidPress 与 applyPressFeedback
 * 共用同一弹簧，后挂的触摸监听覆盖先挂的（与原行为一致）。
 */
private val pressSprings = WeakHashMap<View, PressSpringState>()

/**
 * 把 View 的 scaleX/scaleY 以液态弹簧趋向 [target]（按下 <1 收缩、
 * 松手 1.0 过冲回弹）。帧循环只在弹簧未落定时运行，落定即停，
 * 静止零重绘；View detach 时停循环并复位，避免残留缩放。
 */
fun View.springPressTo(target: Float) {
    animate().cancel()
    val state = pressSprings.getOrPut(this) { PressSpringState() }
    state.target = target
    if (reducedMotionEnabled() || powerSaveEnabled()) {
        // 移除动画/省电：120ms 线性等比过渡，无弹簧形变
        state.running = false
        state.velocityX = 0f
        state.velocityY = 0f
        animate().scaleX(target).scaleY(target)
            .setDuration(120L).setInterpolator(LinearInterpolator()).start()
        return
    }
    if (state.running) return
    state.running = true
    state.lastFrameNanos = 0L
    Choreographer.getInstance().postFrameCallback { frameNanos ->
        stepPressSpring(this, state, frameNanos)
    }
}

private fun stepPressSpring(view: View, state: PressSpringState, frameNanos: Long) {
    if (!state.running) return
    if (!view.isAttachedToWindow) {
        state.running = false
        state.velocityX = 0f
        state.velocityY = 0f
        view.scaleX = 1f
        view.scaleY = 1f
        return
    }
    val dtSec = if (state.lastFrameNanos == 0L) {
        1f / 60f
    } else {
        ((frameNanos - state.lastFrameNanos) / 1_000_000_000f).coerceIn(0.001f, 0.05f)
    }
    state.lastFrameNanos = frameNanos
    val settings = AppSettings.current
    LiquidGlassMath.springStep(
        view.scaleX, state.velocityX, state.target,
        settings.glassSpringStiffness, settings.glassSpringDamping,
        dtSec, state.out
    )
    view.scaleX = state.out[0]
    state.velocityX = state.out[1]
    LiquidGlassMath.springStep(
        view.scaleY, state.velocityY, state.target,
        settings.glassSpringStiffness,
        (settings.glassSpringDamping + 0.08f).coerceAtMost(1f),
        dtSec, state.out
    )
    view.scaleY = state.out[0]
    state.velocityY = state.out[1]
    val settled = abs(view.scaleX - state.target) < 0.001f &&
        abs(view.scaleY - state.target) < 0.001f &&
        abs(state.velocityX) < 0.01f && abs(state.velocityY) < 0.01f
    if (settled) {
        state.running = false
        state.velocityX = 0f
        state.velocityY = 0f
        view.scaleX = state.target
        view.scaleY = state.target
        return
    }
    Choreographer.getInstance().postFrameCallback { nextNanos ->
        stepPressSpring(view, state, nextNanos)
    }
}

/** 省电模式判定（120ms 线性无形变用）。 */
private fun View.powerSaveEnabled(): Boolean = runCatching {
    (context.getSystemService(Context.POWER_SERVICE) as? PowerManager)
        ?.isPowerSaveMode == true
}.getOrDefault(false)

/** 系统移除动画（动画时长缩放为 0）时走 120ms 线性。 */
private fun View.reducedMotionEnabled(): Boolean = runCatching {
    Settings.Global.getFloat(
        context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
}.getOrDefault(false)

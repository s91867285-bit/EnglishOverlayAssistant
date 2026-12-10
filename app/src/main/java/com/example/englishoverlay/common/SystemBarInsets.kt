package com.example.englishoverlay.common

import android.view.View
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding

/**
 * 给视图顶部加上动态获取的状态栏高度（systemBars.top），避免标题与
 * 状态栏时间等系统信息重合（targetSdk 35 起边到边显示，内容默认延伸
 * 到状态栏下方）。
 *
 * 基准 padding 只在调用时捕获一次，inset 重复分发时始终以
 * 「基准 + 状态栏高度」赋值，不累加、不会出现双倍空白。
 * 只动顶部 padding，其余方向保持不变。
 *
 * 记忆库/AI设置独立 Activity 打开时对 android.R.id.content 调用；
 * 内嵌到主界面时由 MainActivity 统一给页面容器加同一 inset，
 * 两条路径只走一条。
 */
fun View.applyStatusBarTopInset() {
    val baseTop = paddingTop
    ViewCompat.setOnApplyWindowInsetsListener(this) { view, insets ->
        val top = insets.getInsets(WindowInsetsCompat.Type.systemBars()).top
        view.updatePadding(top = baseTop + top)
        insets
    }
    ViewCompat.requestApplyInsets(this)
}

/** 按设置「屏幕常亮」给窗口加/清常亮标志（独立 Activity 在 onResume 调用）。 */
fun android.app.Activity.applyKeepScreenOnSetting() {
    if (AppSettings.current.keepScreenOn) {
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    } else {
        window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }
}

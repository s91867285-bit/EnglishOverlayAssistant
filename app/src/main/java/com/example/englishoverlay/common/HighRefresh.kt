package com.example.englishoverlay.common

import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.PerformanceHintManager
import android.os.Process
import android.view.Display
import android.view.Surface
import android.view.SurfaceControl
import android.view.View
import android.view.WindowManager
import kotlin.math.min

/**
 * 144 帧流畅优化（V4.3 追加）：用 Android 正规机制向系统申请高刷新率
 * 与 CPU 资源，在玻璃质感与流畅之间少做取舍。
 *
 * 能力边界（诚实标注）：应用不能直接控制 CPU 频率、不能写 governor、
 * 不能强制屏幕刷新率。能做的是：
 * 1. 窗口 [WindowManager.LayoutParams.preferredRefreshRate] 投票
 *    （字段自 API 21 起存在，minSdk 23 可直接设置）；
 * 2. 动画期间对窗口 Surface 调用 setFrameRate 投票
 *    （三参版 API 31+，两参版 API 30，低版本跳过）；
 * 3. ADPF PerformanceHintManager（API 31+）上报动画帧实际耗时，
 *    系统据此决定升频/选核。不支持的设备静默跳过。
 * 最终刷新率与频率由系统调度、机型温控与用户刷新率设置决定；
 * 设备最高刷新率低于 144 时按设备最高值申请（120/90/60 自适应）。
 */
object HighRefresh {

    /** 期望帧率上限；实际申请值 = min(144, 设备最高刷新率)。 */
    const val TARGET_FPS = 144f

    /**
     * 设备最高刷新率与 144 取小。Display.Mode / supportedModes 自
     * API 23 起可用（= minSdk），无需版本守卫；取不到时回退 144
     * （setFrameRate/preferredRefreshRate 只是投票，超出设备能力
     * 系统会自动钳制，不会异常）。
     */
    fun targetFps(context: Context): Float {
        val maxRate = runCatching {
            val dm = context.getSystemService(DisplayManager::class.java)
            val display = dm?.getDisplay(Display.DEFAULT_DISPLAY)
            display?.supportedModes?.maxOfOrNull { it.refreshRate } ?: 0f
        }.getOrDefault(0f)
        return if (maxRate > 0f) min(TARGET_FPS, maxRate) else TARGET_FPS
    }

    /** 给窗口参数投高刷票（悬浮球/面板/主界面窗口）。 */
    fun applyPreferredRefreshRate(
        params: WindowManager.LayoutParams,
        context: Context
    ) {
        params.preferredRefreshRate = targetFps(context)
    }

    /**
     * 动画期间对 [view] 所在窗口的 Surface 投帧率票。
     * API 31+ 用三参版（FIXED_SOURCE + CHANGE_FRAME_RATE_ALWAYS，
     * 允许非无缝切换也要跟上）；API 30 用两参版；更低版本跳过。
     * 窗口未 attach 时 rootSurfaceControl 为 null，post 到 attach 后再投。
     */
    fun requestSurfaceFrameRate(view: View, fps: Float) {
        setSurfaceFrameRate(view, fps)
    }

    /** 恢复默认帧率投票（收起/静止时调用，避免常驻高刷耗电）。 */
    fun clearSurfaceFrameRate(view: View) {
        setSurfaceFrameRate(view, 0f)
    }

    private fun setSurfaceFrameRate(view: View, fps: Float) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return // API 30 以下无此 API
        val apply = Runnable {
            runCatching {
                val sc: SurfaceControl = view.rootSurfaceControl ?: return@runCatching
                val tx = SurfaceControl.Transaction()
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    tx.setFrameRate(
                        sc, fps,
                        Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE,
                        Surface.CHANGE_FRAME_RATE_ALWAYS
                    )
                } else {
                    // API 30：只有两参版（无 changeFrameRateStrategy）。
                    tx.setFrameRate(
                        sc, fps,
                        Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE
                    )
                }
                tx.apply()
            }
        }
        if (view.isAttachedToWindow) apply.run() else view.post(apply)
    }
}

/**
 * ADPF 动画性能提示会话（API 31+）：胶囊滑动等玻璃动画期间创建，
 * 每帧上报实际绘制耗时，系统据此给主线程升频/选大核；动画结束关闭。
 * 不支持的设备 createHintSession 返回 null，静默跳过。不用 sustained
 * performance mode（那是降频保稳），不用 WakeLock 常驻。
 *
 * session 以 Any 持有、仅在 API 31+ 分支内强转，避免低版本设备
 * 加载本类时解析 PerformanceHintManager.Session 类型。
 */
class AnimationHint(private val context: Context, fps: Float) {

    /** 目标帧时长：144fps ≈ 6.94ms；低刷设备按其最高帧率放宽。 */
    private val targetWorkDurationNanos: Long =
        (1_000_000_000.0 / fps.coerceAtLeast(30f)).toLong()

    private var session: Any? = null

    val isActive: Boolean get() = session != null

    /** 动画开始时调用（主线程）；重复调用无副作用。 */
    fun start() {
        if (session != null) return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return // API 31 以下无 ADPF
        session = runCatching {
            val manager = context.getSystemService(PerformanceHintManager::class.java)
            manager?.createHintSession(
                intArrayOf(Process.myTid()),
                targetWorkDurationNanos
            )
        }.getOrNull()
    }

    /** 每帧绘制结束后上报实际耗时（纳秒，必须为正）。 */
    fun reportFrame(frameStartNanos: Long) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        val s = session as? PerformanceHintManager.Session ?: return
        val duration = System.nanoTime() - frameStartNanos
        if (duration <= 0L) return
        runCatching { s.reportActualWorkDuration(duration) }
    }

    /** 动画结束/视图 detach 时关闭会话，释放升频提示。 */
    fun close() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            session = null
            return
        }
        val s = session as? PerformanceHintManager.Session
        session = null
        if (s != null) runCatching { s.close() }
    }
}

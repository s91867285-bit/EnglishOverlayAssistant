package com.example.englishoverlay.common

import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.PerformanceHintManager
import android.os.Process
import android.view.Display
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
 * 2. 动画期间对 View 调用 setRequestedFrameRate 投票（API 35+；
 *    低版本无此 API，靠窗口 preferredRefreshRate 投票）；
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
     * 动画期间对 [view] 投帧率票。
     * API 35+ 用 View.setRequestedFrameRate（系统据此选刷新率）；
     * 低版本无此 API，靠窗口 preferredRefreshRate 投票（见
     * [applyPreferredRefreshRate]），此处跳过不崩。
     * 注：View.rootSurfaceControl 返回 AttachedSurfaceControl，
     * 公开 API 拿不到 SurfaceControl，不能用 Transaction.setFrameRate。
     */
    fun requestSurfaceFrameRate(view: View, fps: Float) {
        setSurfaceFrameRate(view, fps)
    }

    /** 恢复默认帧率投票（收起/静止时调用，避免常驻高刷耗电）。 */
    fun clearSurfaceFrameRate(view: View) {
        // 0f = REQUESTED_FRAME_RATE_CATEGORY_NO_PREFERENCE
        setSurfaceFrameRate(view, 0f)
    }

    private fun setSurfaceFrameRate(view: View, fps: Float) {
        if (Build.VERSION.SDK_INT < 35) return // API 35 以下无 setRequestedFrameRate
        runCatching { view.setRequestedFrameRate(fps) }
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

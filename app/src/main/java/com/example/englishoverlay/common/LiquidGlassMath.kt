package com.example.englishoverlay.common

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * 液态玻璃参数默认值（V7.0）。运行时以 [AppSettings] 的 glass* 字段
 * 为准（用户可调、真生效），这里仅作兜底/测试基准，数值与
 * Settings 默认值一致。像素类参数均为 dp，使用时乘屏幕 density；
 * 弹簧参数为物理量（刚度 k、阻尼比 ζ），与密度无关。
 */
object LiquidGlassTuning {
    /** 折射位移上限 dp（底部栏基准，滑块 ×1.5）。 */
    const val REFRACTION_DP = 12f

    /** 色散量 dp（约 1px 上限，不彩虹）。 */
    const val DISPERSION_DP = 0.35f

    /** 折射边缘带宽 dp（底部栏基准，滑块约 20）。 */
    const val EDGE_BAND_DP = 16f

    /** 底部栏高光边宽度 dp（滑块 1.5）。 */
    const val RIM_WIDTH_DP = 1.2f

    /** 滑块高光边宽度 dp（比栏更亮更宽）。 */
    const val LENS_RIM_WIDTH_DP = 1.5f

    /** 底部栏背景模糊强度 dp（滑块 0–2，更清澈）。 */
    const val BLUR_DP = 10f

    /** 玻璃色调不透明度（深色叠白比例）。 */
    const val TINT_AMOUNT = 0.07f

    /** 滑块中心放大倍率。 */
    const val MAGNIFY = 1.08f

    /** 滑块吸附弹簧刚度 k。 */
    const val SPRING_STIFFNESS = 380f

    /** 滑块吸附弹簧阻尼比 ζ（0.72 过冲约 3.8%，<6%）。 */
    const val SPRING_DAMPING_RATIO = 0.72f

    /** 按下抬起弹簧：刚度 500、阻尼比 0.6，目标 scale 1.14。 */
    const val PRESS_LIFT_STIFFNESS = 500f
    const val PRESS_LIFT_DAMPING = 0.6f
    const val PRESS_LIFT_SCALE = 1.14f

    /** 松开回落弹簧：刚度 350、阻尼比 0.55。 */
    const val PRESS_RELEASE_STIFFNESS = 350f
    const val PRESS_RELEASE_DAMPING = 0.55f

    /** 速度形变上限：scaleX 最高 1.22。 */
    const val MAX_VELOCITY_STRETCH = 0.22f

    /** 两端橡皮筋系数：越界部分只跟随 55%。 */
    const val RUBBER_BAND_FACTOR = 0.55f

    /** 跨段滞回：越过段界 ±10% 才切换高亮段。 */
    const val HYSTERESIS_FRACTION = 0.10f

    /** 松手投影时长 s（惯性=1 时）：位置 + 速度×此值选段。 */
    const val RELEASE_PROJECTION_SEC = 0.14f

    /** 默认松手惯性倍率：明显小于旧版满惯性，避免甩过头。 */
    const val DEFAULT_INERTIA = 0.45f

    /** 连续掉帧自动降档阈值（连续慢帧数）。 */
    const val SLOW_FRAME_LIMIT = 30

    /** 慢帧判定帧时长 ms。 */
    const val SLOW_FRAME_MS = 25f
}

/** 玻璃渲染档位（V7.0 三档）。 */
enum class GlassTier {
    /** API 33+：SDF 折射 + 色散 + 放大 + 模糊近似。 */
    FULL,

    /** API 31–32（或自动降档）：模糊 + 饱和度 + 高光边，无折射。 */
    SIMPLIFIED,

    /** API <31 / 关闭 / 省电：88% 不透明纯色 + 渐变高光边，不采样。 */
    FALLBACK
}

/**
 * SDF/弹簧/手势纯数学（无 Android 依赖，可单元测试）。AGSL shader 内的
 * sdRoundBox 与 bendFactor 与这里同公式，改一处须同步另一处。
 */
object LiquidGlassMath {

    /**
     * 圆角矩形有符号距离场：p 为相对中心坐标，half 为半宽高，
     * r 为圆角半径。内部为负、边缘为 0、外部为正。
     */
    fun sdRoundBox(px: Float, py: Float, halfW: Float, halfH: Float, r: Float): Float {
        val qx = abs(px) - halfW + r
        val qy = abs(py) - halfH + r
        val ax = max(qx, 0f)
        val ay = max(qy, 0f)
        return sqrt(ax * ax + ay * ay) + min(max(qx, qy), 0f) - r
    }

    /**
     * 折射弯曲因子 0..1：边缘（d=0）为 1，深入内部超过边缘带宽
     * （d <= -band）为 0，中间三次方衰减——中心不偏移、边缘弯折
     * 集中在带宽外侧，凸透镜感。shader 内同公式 t³。
     */
    fun bendFactor(distance: Float, edgeBand: Float): Float {
        if (edgeBand <= 0f) return 0f
        val t = (1f + distance / edgeBand).coerceIn(0f, 1f)
        return t * t * t
    }

    /** 阻尼系数 c = 2ζ√k（质量取 1）。 */
    fun dampingCoefficient(stiffness: Float, dampingRatio: Float): Float =
        2f * dampingRatio * sqrt(stiffness)

    /**
     * 弹簧半隐式欧拉积分一步：a = k(target-x) - c·v。
     * 返回 [新位置, 新速度] 写入 out（长度 >=2，零分配复用）。
     * dt 钳制到 50ms 防卡顿帧把弹簧弹飞。
     */
    fun springStep(
        x: Float, velocity: Float, target: Float,
        stiffness: Float, dampingRatio: Float, dtSec: Float,
        out: FloatArray
    ) {
        val dt = dtSec.coerceIn(0f, 0.05f)
        val c = dampingCoefficient(stiffness, dampingRatio)
        val accel = stiffness * (target - x) - c * velocity
        val v = velocity + accel * dt
        out[0] = x + v * dt
        out[1] = v
    }

    /**
     * 速度形变：scaleX = 1 + clamp(|v|/vMax, 0, 0.22)。
     * [velocity] 与 [vMax] 同单位（px/s）。
     */
    fun velocityStretch(velocity: Float, vMax: Float): Float {
        if (vMax <= 0f) return 1f
        return 1f + (abs(velocity) / vMax)
            .coerceIn(0f, LiquidGlassTuning.MAX_VELOCITY_STRETCH)
    }

    /** 体积（面积）守恒的纵向形变：scaleY = 1/scaleX。 */
    fun volumeScaleY(scaleX: Float): Float =
        if (scaleX <= 0f) 1f else 1f / scaleX

    /**
     * 两端橡皮筋：[x] 在 [minX, maxX] 内 1:1 跟手，越界部分
     * 只跟随 [factor]（默认 0.55）。
     */
    fun rubberBand(
        x: Float, minX: Float, maxX: Float,
        factor: Float = LiquidGlassTuning.RUBBER_BAND_FACTOR
    ): Float = when {
        x < minX -> minX + (x - minX) * factor
        x > maxX -> maxX + (x - maxX) * factor
        else -> x
    }

    /**
     * 跨段滞回选段：连续位置 [fractionalPos]（段中心为整数）相对
     * 当前高亮段 [currentIndex]，越过段界（±0.5）再多
     * [hysteresis]（段宽比例，默认 10%）才切换，边界附近来回
     * 抖动不反复切段/震动。快速跨多段逐段推进。
     */
    fun hysteresisIndex(
        fractionalPos: Float, currentIndex: Int, count: Int,
        hysteresis: Float = LiquidGlassTuning.HYSTERESIS_FRACTION
    ): Int {
        if (count <= 0) return -1
        var index = currentIndex.coerceIn(0, count - 1)
        while (index < count - 1 && fractionalPos > index + 0.5f + hysteresis) index++
        while (index > 0 && fractionalPos < index - 0.5f - hysteresis) index--
        return index
    }


    /** 惯性倍率钳制到设置范围 0–1.5。 */
    fun clampedInertia(inertia: Float): Float = inertia.coerceIn(0f, 1.5f)

    /** 松手投影时长随惯性缩放；默认 0.45 时约 0.063s。 */
    fun inertiaProjectionSec(inertia: Float): Float =
        LiquidGlassTuning.RELEASE_PROJECTION_SEC * clampedInertia(inertia)

    /** 松手弹簧初速度随惯性缩放并钳制；惯性为 0 时不带入速度。 */
    fun inertiaVelocity(velocity: Float, inertia: Float): Float {
        val scale = clampedInertia(inertia)
        val cap = 2600f * scale
        return (velocity * scale).coerceIn(-cap, cap)
    }

    /**
     * 有效阻尼比：惯性越小越接近临界阻尼、过冲越小；惯性超过 1
     * 时略降阻尼保留弹性。仍钳制在设置阻尼的合法范围内。
     */
    fun inertiaDampingRatio(dampingRatio: Float, inertia: Float): Float {
        val base = dampingRatio.coerceIn(0.35f, 1f)
        val scale = clampedInertia(inertia)
        val adjusted = if (scale <= 1f) {
            base + (1f - base) * (1f - scale) * 0.65f
        } else {
            base - (scale - 1f) * 0.20f
        }
        return adjusted.coerceIn(0.35f, 1f)
    }

    /**
     * 松手投影选段：投影位置 = 当前中心 + 速度×投影时长，
     * 取距投影位置最近的段中心。快速甩动落到甩向的段，
     * 慢速松手等价于位置选段。[centers] 为各段中心 x（升序）。
     */
    /**
     * V7.5 松手触发容差：手指在胶囊附近（横向外扩 [tolX]、纵向
     * 外扩 [tolY]）松手即算滑到该段立即触发；明显滑远才取消。
     * 纯函数供单测逐段验证六按钮松手判定。
     */
    fun releaseInside(
        x: Float, y: Float, width: Float, height: Float,
        tolX: Float, tolY: Float
    ): Boolean = x >= -tolX && x <= width + tolX &&
        y >= -tolY && y <= height + tolY

    /** 松手所在段：按段边界 [edges]（size=段数+1）判定，越界钳到端段。 */
    fun releaseSegmentIndex(x: Float, edges: FloatArray): Int {
        if (edges.size < 2) return -1
        for (i in 0 until edges.size - 1) {
            if (x >= edges[i] && x < edges[i + 1]) return i
        }
        return if (x < edges[0]) 0 else edges.size - 2
    }

    fun projectedIndex(
        centerX: Float, velocityX: Float, centers: FloatArray,
        projectionSec: Float = LiquidGlassTuning.RELEASE_PROJECTION_SEC
    ): Int {
        if (centers.isEmpty()) return -1
        val projected = centerX + velocityX * projectionSec
        var best = 0
        var bestDist = abs(projected - centers[0])
        for (i in 1 until centers.size) {
            val dist = abs(projected - centers[i])
            if (dist < bestDist) {
                bestDist = dist
                best = i
            }
        }
        return best
    }

    /**
     * 玻璃档位判定（纯函数）：
     * - glassMode 3 关闭或省电 → 兜底；
     * - glassMode 2 简化 → API>=31 简化，否则兜底；
     * - glassMode 0 自动 / 1 完整 → API>=33 且 shader 未失败为完整，
     *   shader 失败或自动降档后降一档（完整→简化→兜底），
     *   API 31–32 简化，<31 兜底。
     */
    fun glassTier(
        glassMode: Int, sdkInt: Int, powerSave: Boolean,
        shaderFailed: Boolean, autoDowngraded: Boolean
    ): GlassTier {
        if (glassMode == 3 || powerSave) return GlassTier.FALLBACK
        val base = when {
            glassMode == 2 -> if (sdkInt >= 31) GlassTier.SIMPLIFIED else GlassTier.FALLBACK
            sdkInt >= 33 && !shaderFailed -> GlassTier.FULL
            sdkInt >= 31 -> GlassTier.SIMPLIFIED
            else -> GlassTier.FALLBACK
        }
        if (!autoDowngraded) return base
        return when (base) {
            GlassTier.FULL -> GlassTier.SIMPLIFIED
            GlassTier.SIMPLIFIED -> GlassTier.FALLBACK
            GlassTier.FALLBACK -> GlassTier.FALLBACK
        }
    }

    /**
     * V8.5 滑块圆弧度：透镜圆角半径 = 短边一半 × 圆弧度
     * （0.10 小圆角 … 1.0 全圆/胶囊端）。旧版恒取高/2，
     * 透镜放大溢出时变成大圆球；默认 0.55 收敛为圆角矩形，
     * 与 LiquidTab 适中圆弧观感一致。纯函数供单测。
     */
    fun lensCornerRadius(width: Float, height: Float, arcFraction: Float): Float {
        if (width <= 0f || height <= 0f) return 0f
        return min(width, height) / 2f * arcFraction.coerceIn(0.10f, 1.0f)
    }

    /** 连续慢帧达到阈值应自动降档（调用方负责计数与提示一次）。 */
    fun shouldAutoDowngrade(consecutiveSlowFrames: Int): Boolean =
        consecutiveSlowFrames >= LiquidGlassTuning.SLOW_FRAME_LIMIT
}

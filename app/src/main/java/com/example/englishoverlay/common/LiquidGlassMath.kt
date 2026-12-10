package com.example.englishoverlay.common

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * 液态玻璃 2.0 可调参数（V6.9，移植自画心人抖音「液态玻璃2.0
 * 真折射」WebGL Shader 方案）。像素类参数均为 dp，使用时乘屏幕
 * density（视频所说 DPR 倍率）；弹簧参数为物理量（刚度 k、阻尼比 ζ），
 * 与密度无关。改这里即可全局调折射/色散/白边/弹簧，不散落硬编码。
 */
object LiquidGlassTuning {
    /** 折射位移上限 dp：边缘采样向内弯的最大距离，中间为 0。 */
    const val REFRACTION_DP = 14f

    /** 色散量 dp：红/蓝通道相对绿通道的径向采样偏移（红外蓝内）。 */
    const val DISPERSION_DP = 1.6f

    /** 折射边缘带宽 dp：距边缘此距离内折射由满渐变到 0（凸透镜感）。 */
    const val EDGE_BAND_DP = 26f

    /** 外圈细白边宽度 dp（视频 1~2px × DPR，取 1.5）。 */
    const val RIM_WIDTH_DP = 1.5f

    /** 内部轻微模糊采样半径 dp（视频：模糊要轻，只混少量邻域采样）。 */
    const val INNER_BLUR_DP = 1.2f

    /** 玻璃染色混合量 0..1：折射采样与白色玻璃底色的混合比例。 */
    const val TINT_AMOUNT = 0.16f

    /** 按压/吸附弹簧刚度 k（视频按钮按下 k=300）。 */
    const val SPRING_STIFFNESS = 300f

    /** 按压/吸附弹簧阻尼比 ζ（视频按钮按下 ζ=0.5，带明显过冲）。 */
    const val SPRING_DAMPING_RATIO = 0.5f

    /** 非等比形变横向阻尼比 ζx（视频开关/滑块 scaleX ζ=0.6）。 */
    const val DEFORM_DAMPING_X = 0.6f

    /** 非等比形变纵向阻尼比 ζy（视频开关/滑块 scaleY ζ=0.7）。 */
    const val DEFORM_DAMPING_Y = 0.7f
}

/**
 * SDF/弹簧纯数学（无 Android 依赖，可单元测试）。AGSL shader 内的
 * sdRoundBox 与这里同公式，改一处须同步另一处。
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
     * （d <= -band）为 0，中间 smoothstep 过渡——边缘弯、中间直。
     */
    fun bendFactor(distance: Float, edgeBand: Float): Float {
        if (edgeBand <= 0f) return 0f
        val t = (1f + distance / edgeBand).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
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
}

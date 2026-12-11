package com.example.englishoverlay.common

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.sqrt

/** V7.0/V7.4 液态玻璃：SDF/弯曲/弹簧/形变/橡皮筋/滞回/投影/惯性/档位验证。 */
class LiquidGlassMathTest {

    @Test
    fun sdRoundBox_centerIsNegative_edgeIsZero_outsidePositive() {
        // 半宽 50、半高 25、圆角 25（胶囊）：中心距离 = -25
        assertEquals(-25f, LiquidGlassMath.sdRoundBox(0f, 0f, 50f, 25f, 25f), 0.001f)
        // 右边缘中点在边界上
        assertEquals(0f, LiquidGlassMath.sdRoundBox(50f, 0f, 50f, 25f, 25f), 0.001f)
        // 顶部边缘中点在边界上
        assertEquals(0f, LiquidGlassMath.sdRoundBox(0f, -25f, 50f, 25f, 25f), 0.001f)
        // 外部为正
        assertTrue(LiquidGlassMath.sdRoundBox(60f, 0f, 50f, 25f, 25f) > 0f)
        // 圆角外对角为正、内对角为负
        assertTrue(LiquidGlassMath.sdRoundBox(49f, 24f, 50f, 25f, 25f) > 0f)
        assertTrue(LiquidGlassMath.sdRoundBox(30f, 10f, 50f, 25f, 25f) < 0f)
    }

    @Test
    fun bendFactor_cubicDecay_edgeFull_centerZero() {
        val band = 16f
        assertEquals(1f, LiquidGlassMath.bendFactor(0f, band), 0.001f)
        assertEquals(0f, LiquidGlassMath.bendFactor(-band, band), 0.001f)
        assertEquals(0f, LiquidGlassMath.bendFactor(-band * 2, band), 0.001f)
        // 三次方衰减：带宽一半处 t=0.5 -> 0.125（中心不偏移、弯折集中边缘）
        assertEquals(0.125f, LiquidGlassMath.bendFactor(-band / 2, band), 0.001f)
        var previous = 0f
        var d = -band
        while (d <= 0f) {
            val bend = LiquidGlassMath.bendFactor(d, band)
            assertTrue(bend >= previous)
            previous = bend
            d += 2f
        }
    }

    @Test
    fun dampingCoefficient_matchesSettingsDefaults() {
        // k=380、ζ=0.72 -> c=2*0.72*sqrt(380)
        assertEquals(
            2f * 0.72f * sqrt(380f),
            LiquidGlassMath.dampingCoefficient(
                LiquidGlassTuning.SPRING_STIFFNESS,
                LiquidGlassTuning.SPRING_DAMPING_RATIO
            ),
            0.001f
        )
    }

    @Test
    fun spring_clickOvershootUnder6Percent_andSettles() {
        // 点击切换：0 -> 1 步阶，ζ=0.72 过冲应 <6% 且落定
        val out = FloatArray(2)
        var x = 0f
        var v = 0f
        var maxX = 0f
        repeat(240) { // 4 秒 @60fps
            LiquidGlassMath.springStep(
                x, v, 1f,
                LiquidGlassTuning.SPRING_STIFFNESS,
                LiquidGlassTuning.SPRING_DAMPING_RATIO,
                1f / 60f, out
            )
            x = out[0]
            v = out[1]
            if (x > maxX) maxX = x
        }
        assertTrue("轻过冲: maxX=$maxX", maxX > 1f)
        assertTrue("过冲<6%: maxX=$maxX", maxX < 1.06f)
        assertTrue("应落定: x=$x v=$v", abs(x - 1f) < 0.001f && abs(v) < 0.01f)
    }

    @Test
    fun spring_pressLiftAndRelease_settle() {
        fun simulate(target: Float, k: Float, zeta: Float, from: Float): Float {
            val out = FloatArray(2)
            var x = from
            var v = 0f
            repeat(240) {
                LiquidGlassMath.springStep(x, v, target, k, zeta, 1f / 60f, out)
                x = out[0]
                v = out[1]
            }
            return x
        }
        // 按下抬起 1 -> 1.14（k=500/ζ=0.6）
        assertEquals(
            1.14f,
            simulate(
                LiquidGlassTuning.PRESS_LIFT_SCALE,
                LiquidGlassTuning.PRESS_LIFT_STIFFNESS,
                LiquidGlassTuning.PRESS_LIFT_DAMPING, 1f
            ),
            0.001f
        )
        // 松开回落 1.14 -> 1（k=350/ζ=0.55）
        assertEquals(
            1f,
            simulate(
                1f,
                LiquidGlassTuning.PRESS_RELEASE_STIFFNESS,
                LiquidGlassTuning.PRESS_RELEASE_DAMPING, 1.14f
            ),
            0.001f
        )
    }

    @Test
    fun velocityStretch_clampedAndVolumeConserved() {
        val vMax = 1600f
        assertEquals(1f, LiquidGlassMath.velocityStretch(0f, vMax), 0.001f)
        assertEquals(1.11f, LiquidGlassMath.velocityStretch(vMax * 0.11f, vMax), 0.001f)
        // 规格公式 clamp(|v|/vMax,0,0.22)：半速已饱和到 1.22
        assertEquals(1.22f, LiquidGlassMath.velocityStretch(vMax / 2, vMax), 0.001f)
        assertEquals(1.22f, LiquidGlassMath.velocityStretch(vMax, vMax), 0.001f)
        // 超速钳制 0.22，负速度取绝对值
        assertEquals(1.22f, LiquidGlassMath.velocityStretch(-vMax * 3, vMax), 0.001f)
        // 体积守恒：scaleX * scaleY = 1
        val sx = LiquidGlassMath.velocityStretch(vMax, vMax)
        assertEquals(1f, sx * LiquidGlassMath.volumeScaleY(sx), 0.001f)
    }

    @Test
    fun rubberBand_insideOneToOne_outside055() {
        assertEquals(50f, LiquidGlassMath.rubberBand(50f, 0f, 100f), 0.001f)
        assertEquals(0f, LiquidGlassMath.rubberBand(0f, 0f, 100f), 0.001f)
        // 越界 20 只跟随 11
        assertEquals(111f, LiquidGlassMath.rubberBand(120f, 0f, 100f), 0.001f)
        assertEquals(-11f, LiquidGlassMath.rubberBand(-20f, 0f, 100f), 0.001f)
    }

    @Test
    fun hysteresis_switchesOnlyBeyondBoundaryPlus10Percent() {
        // 当前段 1：位置 1.55（越界 5%）不切，1.61（越界 11%）切到 2
        assertEquals(1, LiquidGlassMath.hysteresisIndex(1.55f, 1, 6))
        assertEquals(2, LiquidGlassMath.hysteresisIndex(1.61f, 1, 6))
        // 回退同理：0.45 不切，0.39 切到 0
        assertEquals(1, LiquidGlassMath.hysteresisIndex(0.45f, 1, 6))
        assertEquals(0, LiquidGlassMath.hysteresisIndex(0.39f, 1, 6))
        // 快速跨多段逐段推进，两端钳制
        assertEquals(5, LiquidGlassMath.hysteresisIndex(5f, 0, 6))
        assertEquals(0, LiquidGlassMath.hysteresisIndex(0f, 5, 6))
        assertEquals(-1, LiquidGlassMath.hysteresisIndex(0f, 0, 0))
    }

    @Test
    fun projectedIndex_positionPlusVelocity() {
        val centers = floatArrayOf(0f, 100f, 200f, 300f)
        // 静止松手：位置选段
        assertEquals(1, LiquidGlassMath.projectedIndex(110f, 0f, centers))
        // 快速右甩：110 + 1000*0.14=250 -> 第 2/3 段之间取近者（等距取先到）
        assertEquals(2, LiquidGlassMath.projectedIndex(110f, 1000f, centers))
        // 快速左甩回第 0 段
        assertEquals(0, LiquidGlassMath.projectedIndex(110f, -1000f, centers))
        // 投影越界钳到端段
        assertEquals(3, LiquidGlassMath.projectedIndex(290f, 5000f, centers))
        assertEquals(-1, LiquidGlassMath.projectedIndex(0f, 0f, FloatArray(0)))
    }

    @Test
    fun glassTier_threeTiersAndDowngrade() {
        // 自动/完整：33+ 完整，31-32 简化，<31 兜底
        assertEquals(GlassTier.FULL, LiquidGlassMath.glassTier(0, 35, false, false, false))
        assertEquals(GlassTier.FULL, LiquidGlassMath.glassTier(1, 33, false, false, false))
        assertEquals(GlassTier.SIMPLIFIED, LiquidGlassMath.glassTier(0, 32, false, false, false))
        assertEquals(GlassTier.SIMPLIFIED, LiquidGlassMath.glassTier(1, 31, false, false, false))
        assertEquals(GlassTier.FALLBACK, LiquidGlassMath.glassTier(0, 30, false, false, false))
        // 简化档强制简化（API 足够时），<31 兜底
        assertEquals(GlassTier.SIMPLIFIED, LiquidGlassMath.glassTier(2, 35, false, false, false))
        assertEquals(GlassTier.FALLBACK, LiquidGlassMath.glassTier(2, 30, false, false, false))
        // 关闭/省电恒兜底
        assertEquals(GlassTier.FALLBACK, LiquidGlassMath.glassTier(3, 35, false, false, false))
        assertEquals(GlassTier.FALLBACK, LiquidGlassMath.glassTier(0, 35, true, false, false))
        // shader 失败降简化；连续掉帧自动降一档
        assertEquals(GlassTier.SIMPLIFIED, LiquidGlassMath.glassTier(0, 35, false, true, false))
        assertEquals(GlassTier.SIMPLIFIED, LiquidGlassMath.glassTier(0, 35, false, false, true))
        assertEquals(GlassTier.FALLBACK, LiquidGlassMath.glassTier(2, 35, false, false, true))
        assertTrue(LiquidGlassMath.shouldAutoDowngrade(LiquidGlassTuning.SLOW_FRAME_LIMIT))
        assertTrue(!LiquidGlassMath.shouldAutoDowngrade(LiquidGlassTuning.SLOW_FRAME_LIMIT - 1))
    }

    @Test
    fun inertia_defaultConvergesProjectionVelocityAndOvershoot() {
        val centers = floatArrayOf(0f, 100f, 200f, 300f)
        // 默认 45%：投影时长 0.063s，同样甩速不再多跳一段
        assertEquals(0.063f, LiquidGlassMath.inertiaProjectionSec(0.45f), 0.0001f)
        assertEquals(
            1,
            LiquidGlassMath.projectedIndex(
                60f, 1000f, centers,
                LiquidGlassMath.inertiaProjectionSec(0.45f)
            )
        )
        // 初速度同比例缩放并钳制；0% 完全不带入，150% 上限 3900
        assertEquals(450f, LiquidGlassMath.inertiaVelocity(1000f, 0.45f), 0.001f)
        assertEquals(1170f, LiquidGlassMath.inertiaVelocity(5000f, 0.45f), 0.001f)
        assertEquals(0f, LiquidGlassMath.inertiaVelocity(5000f, 0f), 0.001f)
        assertEquals(3900f, LiquidGlassMath.inertiaVelocity(5000f, 1.5f), 0.001f)
        // 小惯性提高有效阻尼（过冲收敛），大惯性略降阻尼
        assertTrue(
            LiquidGlassMath.inertiaDampingRatio(0.72f, 0.45f) > 0.72f
        )
        assertEquals(
            0.72f,
            LiquidGlassMath.inertiaDampingRatio(0.72f, 1f),
            0.001f
        )
        assertTrue(
            LiquidGlassMath.inertiaDampingRatio(0.72f, 1.5f) < 0.72f
        )
        // 越界输入钳制
        assertEquals(0f, LiquidGlassMath.inertiaProjectionSec(-1f), 0.001f)
        assertEquals(
            LiquidGlassMath.inertiaVelocity(1000f, 1.5f),
            LiquidGlassMath.inertiaVelocity(1000f, 9f),
            0.001f
        )
    }

    @Test
    fun release_sixSegments_triggerByFingerPosition() {
        // 六按钮等宽 100px：逐段中心松手必命中该段
        val edges = floatArrayOf(0f, 100f, 200f, 300f, 400f, 500f, 600f)
        for (i in 0 until 6) {
            assertEquals(i, LiquidGlassMath.releaseSegmentIndex(i * 100f + 50f, edges))
            // 段内靠边松手仍命中
            assertEquals(i, LiquidGlassMath.releaseSegmentIndex(i * 100f + 2f, edges))
            assertEquals(i, LiquidGlassMath.releaseSegmentIndex(i * 100f + 98f, edges))
        }
        // 容差内越界松手仍触发端段，明显滑远才取消
        assertTrue(LiquidGlassMath.releaseInside(-50f, 30f, 600f, 60f, 56f, 44f))
        assertTrue(LiquidGlassMath.releaseInside(650f, -40f, 600f, 60f, 56f, 44f))
        assertTrue(!LiquidGlassMath.releaseInside(-80f, 30f, 600f, 60f, 56f, 44f))
        assertTrue(!LiquidGlassMath.releaseInside(300f, 140f, 600f, 60f, 56f, 44f))
    }

    @Test
    fun lensCornerRadius_arcFraction() {
        // 默认 55%：短边一半的 55%，不再全圆
        assertEquals(27.5f, LiquidGlassMath.lensCornerRadius(200f, 100f, 0.55f), 0.001f)
        // 100% 全圆、10% 小圆角、越界钳制、零尺寸为 0
        assertEquals(50f, LiquidGlassMath.lensCornerRadius(200f, 100f, 1f), 0.001f)
        assertEquals(5f, LiquidGlassMath.lensCornerRadius(200f, 100f, 0.10f), 0.001f)
        assertEquals(50f, LiquidGlassMath.lensCornerRadius(200f, 100f, 9f), 0.001f)
        assertEquals(0f, LiquidGlassMath.lensCornerRadius(0f, 100f, 0.55f), 0.001f)
        // 窄透镜以宽为短边
        assertEquals(22f, LiquidGlassMath.lensCornerRadius(80f, 200f, 0.55f), 0.001f)
    }
}

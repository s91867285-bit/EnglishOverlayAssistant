package com.example.englishoverlay.common

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.sqrt

/** V6.9 液态玻璃 2.0：SDF/弯曲因子/弹簧纯数学验证。 */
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
    fun bendFactor_edgeFull_deepInsideZero_monotonic() {
        val band = 26f
        assertEquals(1f, LiquidGlassMath.bendFactor(0f, band), 0.001f)
        assertEquals(0f, LiquidGlassMath.bendFactor(-band, band), 0.001f)
        assertEquals(0f, LiquidGlassMath.bendFactor(-band * 2, band), 0.001f)
        assertEquals(0.5f, LiquidGlassMath.bendFactor(-band / 2, band), 0.001f)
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
    fun dampingCoefficient_matchesVideoParams() {
        // k=300、ζ=0.5 -> c=2*0.5*sqrt(300)
        assertEquals(
            sqrt(300f),
            LiquidGlassMath.dampingCoefficient(
                LiquidGlassTuning.SPRING_STIFFNESS,
                LiquidGlassTuning.SPRING_DAMPING_RATIO
            ),
            0.001f
        )
    }

    @Test
    fun spring_overshootsAndSettles_atVideoParams() {
        // 按下 1.0 -> 0.94，ζ=0.5 应过冲到 0.94 以下再回稳
        val out = FloatArray(2)
        var x = 1f
        var v = 0f
        var minX = 1f
        repeat(240) { // 4 秒 @60fps
            LiquidGlassMath.springStep(
                x, v, 0.94f,
                LiquidGlassTuning.SPRING_STIFFNESS,
                LiquidGlassTuning.SPRING_DAMPING_RATIO,
                1f / 60f, out
            )
            x = out[0]
            v = out[1]
            if (x < minX) minX = x
        }
        assertTrue("应过冲: minX=$minX", minX < 0.94f)
        assertTrue("应落定: x=$x v=$v", abs(x - 0.94f) < 0.001f && abs(v) < 0.01f)
    }

    @Test
    fun spring_nonUniformDamping_xSettlesBeforeY() {
        // ζx=0.6 比 ζy=0.7 衰减慢（过冲更大），两者最终都落定
        fun simulate(zeta: Float): Float {
            val out = FloatArray(2)
            var x = 1f
            var v = 0f
            var minX = 1f
            repeat(240) {
                LiquidGlassMath.springStep(
                    x, v, 0.94f, LiquidGlassTuning.SPRING_STIFFNESS, zeta, 1f / 60f, out)
                x = out[0]
                v = out[1]
                if (x < minX) minX = x
            }
            assertTrue(abs(x - 0.94f) < 0.001f)
            return minX
        }
        val minX = simulate(LiquidGlassTuning.DEFORM_DAMPING_X)
        val minY = simulate(LiquidGlassTuning.DEFORM_DAMPING_Y)
        assertTrue("横向过冲应大于纵向: $minX vs $minY", minX < minY)
    }
}

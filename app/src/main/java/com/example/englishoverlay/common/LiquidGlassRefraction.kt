package com.example.englishoverlay.common

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.os.Build
import androidx.annotation.RequiresApi

/**
 * 液态玻璃 2.0 真折射渲染器（V6.9）：RuntimeShader (AGSL, API 33+)
 * 实现视频的 SDF 圆角矩形折射 + RGB 分通道色散 + 细白边。
 *
 * 采样源二选一，诚实区分：
 * - 真折射：调用方提供背景位图（应用内胶囊采样其下方页面内容），
 *   shader 按像素离边缘距离把采样点向内弯，边缘扭曲、中间直。
 * - 模拟：无背景像素时（悬浮窗盖在别的 App 上，拿不到其像素），
 *   调用方喂程序化玻璃渐变位图，同一 shader 对渐变做折射位移与
 *   色散，产生边缘彩边/弯曲感，但不折射真实背景内容。
 *
 * API <33、shader 编译失败或绘制异常时 [drawLens] 返回 false，
 * 调用方回退原有 Canvas 玻璃绘制，零崩溃。实例非线程安全，
 * 只在 UI 线程绘制路径使用；uniform 每帧更新，零分配。
 */
class LiquidGlassRefraction(private val density: Float) {

    /** 本机是否可用真 shader 路径（API 33+ 且编译成功）。 */
    val isAvailable: Boolean = Build.VERSION.SDK_INT >= 33 && shaderOrNull() != null

    private var shader: RuntimeShader? = null
    private var shaderFailed = false
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var boundBitmap: Bitmap? = null

    private fun shaderOrNull(): RuntimeShader? {
        if (Build.VERSION.SDK_INT < 33 || shaderFailed) return null
        shader?.let { return it }
        return try {
            createShader().also { shader = it }
        } catch (t: Throwable) {
            // AGSL 编译失败（厂商驱动差异等）：永久回退 Canvas 玻璃。
            shaderFailed = true
            null
        }
    }

    @RequiresApi(33)
    private fun createShader(): RuntimeShader = RuntimeShader(AGSL)

    /**
     * 在 [rect]（调用方视图坐标系，背景位图与视图同尺寸同坐标）内
     * 绘制折射透镜。[tintColor] 为玻璃染色（通常白色），[alpha]
     * 0..1 整体透明度。成功返回 true；不可用/异常返回 false，
     * 调用方须回退原绘制（本函数失败时不留下半成品像素：
     * 异常只可能发生在 draw 前的 uniform 绑定阶段）。
     */
    fun drawLens(
        canvas: Canvas,
        rect: RectF,
        cornerRadius: Float,
        alpha: Float,
        tintColor: Int,
        backdrop: Bitmap
    ): Boolean {
        if (Build.VERSION.SDK_INT < 33) return false
        val runtimeShader = shaderOrNull() ?: return false
        if (backdrop.isRecycled || backdrop.width == 0 || backdrop.height == 0) return false
        return try {
            bindAndDraw(runtimeShader, canvas, rect, cornerRadius, alpha, tintColor, backdrop)
            true
        } catch (t: Throwable) {
            shaderFailed = true
            false
        }
    }

    @RequiresApi(33)
    private fun bindAndDraw(
        runtimeShader: RuntimeShader,
        canvas: Canvas,
        rect: RectF,
        cornerRadius: Float,
        alpha: Float,
        tintColor: Int,
        backdrop: Bitmap
    ) {
        if (boundBitmap !== backdrop) {
            // BitmapShader CLAMP：采样点弯出位图边缘时钳到边像素不露黑。
            runtimeShader.setInputBuffer(
                "backdrop",
                BitmapShader(backdrop, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
            )
            boundBitmap = backdrop
        }
        runtimeShader.setFloatUniform("lensCenter", rect.centerX(), rect.centerY())
        runtimeShader.setFloatUniform("lensHalf", rect.width() / 2f, rect.height() / 2f)
        runtimeShader.setFloatUniform("cornerRadius", cornerRadius)
        runtimeShader.setFloatUniform(
            "refractionPx", LiquidGlassTuning.REFRACTION_DP * density)
        runtimeShader.setFloatUniform(
            "dispersionPx", LiquidGlassTuning.DISPERSION_DP * density)
        runtimeShader.setFloatUniform(
            "edgeBandPx", LiquidGlassTuning.EDGE_BAND_DP * density)
        runtimeShader.setFloatUniform(
            "rimWidthPx", LiquidGlassTuning.RIM_WIDTH_DP * density)
        runtimeShader.setFloatUniform(
            "blurPx", LiquidGlassTuning.INNER_BLUR_DP * density)
        runtimeShader.setFloatUniform("tintAmount", LiquidGlassTuning.TINT_AMOUNT)
        runtimeShader.setFloatUniform(
            "tint",
            Color.red(tintColor) / 255f,
            Color.green(tintColor) / 255f,
            Color.blue(tintColor) / 255f,
            1f
        )
        runtimeShader.setFloatUniform("alphaScale", alpha.coerceIn(0f, 1f))
        runtimeShader.setFloatUniform(
            "backdropSize", backdrop.width.toFloat(), backdrop.height.toFloat())
        paint.shader = runtimeShader
        canvas.drawRoundRect(rect, cornerRadius, cornerRadius, paint)
        paint.shader = null
    }

    companion object {
        /**
         * AGSL：SDF 折射 + 色散 + 细白边 + 轻模糊 + 顶部高光。
         * sdRoundBox 与 LiquidGlassMath.sdRoundBox 同公式。
         * 采样方向：边缘像素向内（-法线方向）取样，呈凸透镜放大感；
         * 红通道采样点相对外移、蓝通道相对内移（红外蓝内彩边）。
         * 输出预乘 alpha，避免半透明时边缘发灰/光晕。
         */
        private const val AGSL = """
            uniform shader backdrop;
            uniform float2 lensCenter;
            uniform float2 lensHalf;
            uniform float cornerRadius;
            uniform float refractionPx;
            uniform float dispersionPx;
            uniform float edgeBandPx;
            uniform float rimWidthPx;
            uniform float blurPx;
            uniform float tintAmount;
            uniform float4 tint;
            uniform float alphaScale;
            uniform float2 backdropSize;

            float sdRoundBox(float2 p, float2 b, float r) {
                float2 q = abs(p) - b + r;
                return length(max(q, 0.0)) + min(max(q.x, q.y), 0.0) - r;
            }

            half4 sampleBackdrop(float2 coord) {
                float2 c = clamp(coord, float2(0.5), backdropSize - 0.5);
                return backdrop.eval(c);
            }

            half4 main(float2 coord) {
                float2 p = coord - lensCenter;
                float d = sdRoundBox(p, lensHalf, cornerRadius);
                if (d > 0.0) {
                    return half4(0.0);
                }
                // SDF 数值梯度 = 边缘外法线方向
                float e = 1.0;
                float gx = sdRoundBox(p + float2(e, 0.0), lensHalf, cornerRadius)
                    - sdRoundBox(p - float2(e, 0.0), lensHalf, cornerRadius);
                float gy = sdRoundBox(p + float2(0.0, e), lensHalf, cornerRadius)
                    - sdRoundBox(p - float2(0.0, e), lensHalf, cornerRadius);
                float2 n = normalize(float2(gx, gy) + float2(1e-5));
                // 弯曲因子：边缘 1、深入边缘带宽后 0，smoothstep 过渡
                float t = clamp(1.0 + d / edgeBandPx, 0.0, 1.0);
                float bend = t * t * (3.0 - 2.0 * t);
                float2 offset = -n * refractionPx * bend;
                float2 disp = n * dispersionPx * bend;
                // RGB 分通道采样：红往外、蓝往里
                half r = sampleBackdrop(coord + offset + disp).r;
                half4 center = sampleBackdrop(coord + offset);
                half b = sampleBackdrop(coord + offset - disp).b;
                // 内部轻微模糊：四邻域少量混合（模糊要轻）
                half4 blurred = (
                    sampleBackdrop(coord + offset + float2(blurPx, 0.0)) +
                    sampleBackdrop(coord + offset - float2(blurPx, 0.0)) +
                    sampleBackdrop(coord + offset + float2(0.0, blurPx)) +
                    sampleBackdrop(coord + offset - float2(0.0, blurPx))
                ) * 0.25;
                half3 rgb = half3(r, center.g, b);
                rgb = mix(rgb, blurred.rgb, half(0.30));
                // 玻璃染色：与白色玻璃底色轻混，保留折射内容可见
                rgb = mix(rgb, half3(tint.rgb), half(tintAmount));
                // 顶部高光：上亮下暗的玻璃面反光
                float topLight = clamp(0.5 - p.y / max(lensHalf.y * 2.0, 1.0), 0.0, 1.0);
                rgb += half3(topLight * topLight * 0.10);
                // 外圈细白边：距边缘 rimWidthPx 内渐亮到白（不加阴影）
                float rim = smoothstep(-rimWidthPx, 0.0, d);
                rgb = mix(rgb, half3(1.0), half(rim * 0.85));
                float a = alphaScale;
                return half4(rgb * half(a), half(a));
            }
        """

        /**
         * 模拟用程序化背景：与胶囊操作栏同色系的墨蓝纵向渐变 +
         * 顶部高光线。悬浮窗无真实背景像素时喂给同一 shader，
         * 折射/色散作用在渐变上产生边缘弯曲与彩边（模拟，非真折射）。
         * 尺寸变化时由调用方重建，静止不重绘。
         */
        fun createProceduralBackdrop(width: Int, height: Int): Bitmap? {
            if (width <= 0 || height <= 0) return null
            return try {
                val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(bitmap)
                val paint = Paint()
                paint.shader = LinearGradient(
                    0f, 0f, 0f, height.toFloat(),
                    intArrayOf(0xFF5A6E8C.toInt(), 0xFF2E3D57.toInt(), 0xFF141E30.toInt()),
                    floatArrayOf(0f, 0.5f, 1f), Shader.TileMode.CLAMP
                )
                canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), paint)
                paint.shader = null
                paint.color = Color.WHITE
                paint.alpha = 60
                canvas.drawRect(0f, 0f, width.toFloat(), maxOf(1f, height * 0.04f), paint)
                bitmap
            } catch (t: Throwable) {
                null
            }
        }
    }
}

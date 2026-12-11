package com.example.englishoverlay.common

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.os.Build
import androidx.annotation.RequiresApi

/**
 * 一次玻璃绘制的参数（V7.0，全部由 AppSettings.glass* 换算，px 单位）。
 * 底部栏与滑块 Lens 共用同一 shader，靠参数区分：
 * 栏 = 模糊强、折射基准、填充白 glassTintOpacity；
 * 滑块 = 模糊 0–2dp、折射 ×1.5、带宽约 20dp、中心放大、填充白 10%。
 */
data class GlassDrawParams(
    /** 折射位移上限 px（0 = 无折射，简化档 shader 内亦可关）。 */
    val refractionPx: Float,
    /** 折射边缘带宽 px。 */
    val edgeBandPx: Float,
    /** 背景模糊半径 px（多 tap 近似）。 */
    val blurPx: Float,
    /** 色散 px（调用方钳制 ≤ 约 1px）。 */
    val dispersionPx: Float,
    /** 填充叠白比例 0..1。 */
    val fillWhite: Float,
    /** 高光边宽度 px。 */
    val rimWidthPx: Float,
    /** 高光边强度倍率。 */
    val rimStrength: Float,
    /** 中心放大倍率（1 = 不放大，栏用 1，滑块用 glassMagnify）。 */
    val magnify: Float,
    /** 饱和度倍率（栏 1.6，滑块更清澈取 1.25）。 */
    val saturation: Float = 1.6f,
    /** 亮度增益（栏 +4%）。 */
    val brightness: Float = 0.04f,
    /** 背景对比度压制 0..1（V7.1 防印字：向深色底色混合，栏强、滑块弱）。 */
    val suppress: Float = 0f
)

/**
 * 液态玻璃渲染器（V7.0）：RuntimeShader (AGSL, API 33+) 实现
 * SDF 圆角矩形边缘折射（三次方衰减、中心不偏移）+ 约 1px 色散 +
 * 中心放大 + 多 tap 模糊近似 + 饱和度/亮度 + 角度渐变高光边
 * （左上 70% / 右下 35% / 两侧 8%，×rimStrength）+ 3dp 内柔光 +
 * 底内阴影 + 顶部 35% 极柔反光。无椭圆高光、无均匀白环、
 * 无深色圆盘、无彩虹色散。
 *
 * 采样源二选一，诚实区分：
 * - 真折射：调用方提供背景快照位图（应用内采样胶囊下方页面），
 *   位图可比视图四周多一圈余量（[backdropOffsetPx]），边缘折射
 *   能采到栏外像素；
 * - 模拟：无背景像素时（悬浮窗盖在别的 App 上，拿不到其像素），
 *   调用方喂程序化渐变位图，同一 shader 对渐变做折射/色散，
 *   产生边缘弯曲感，但不折射真实背景内容。
 *
 * API <33、shader 编译失败或绘制异常时 [drawGlass] 返回 false 且
 * [shaderFailed] 置位，调用方自动降档回退 Canvas 玻璃，零崩溃。
 * 实例非线程安全，只在 UI 线程绘制路径使用；uniform 每帧更新，
 * 零分配（[GlassDrawParams] 由调用方复用构造，值类型开销可忽略）。
 */
class LiquidGlassRefraction(private val density: Float) {

    /** 本机是否可用 shader 路径（API 33+ 且编译成功）。 */
    val isAvailable: Boolean = Build.VERSION.SDK_INT >= 33 && shaderOrNull() != null

    /** shader 编译/绘制曾失败（调用方据此降档）。 */
    var shaderFailed: Boolean = false
        private set

    private var shader: RuntimeShader? = null
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var boundBitmap: Bitmap? = null

    private fun shaderOrNull(): RuntimeShader? {
        if (Build.VERSION.SDK_INT < 33 || shaderFailed) return null
        shader?.let { return it }
        return try {
            createShader().also { shader = it }
        } catch (t: Throwable) {
            // AGSL 编译失败（厂商驱动差异等）：置位后调用方降档。
            shaderFailed = true
            null
        }
    }

    @RequiresApi(33)
    private fun createShader(): RuntimeShader = RuntimeShader(AGSL)

    /**
     * 在 [rect]（调用方视图坐标系）内绘制一块液态玻璃（栏或滑块）。
     * [backdrop] 为背景快照，视图坐标 (0,0) 对应位图
     * ([backdropOffsetPx], [backdropOffsetPx])；[alpha] 0..1 整体
     * 透明度。成功返回 true；不可用/异常返回 false，调用方须降档
     * 回退（异常只可能发生在 draw 前的 uniform 绑定阶段，
     * 不留下半成品像素）。
     */
    fun drawGlass(
        canvas: Canvas,
        rect: RectF,
        cornerRadius: Float,
        alpha: Float,
        params: GlassDrawParams,
        backdrop: Bitmap,
        backdropOffsetPx: Float,
        backdropOffsetYPx: Float = backdropOffsetPx
    ): Boolean {
        if (Build.VERSION.SDK_INT < 33) return false
        val runtimeShader = shaderOrNull() ?: return false
        if (backdrop.isRecycled || backdrop.width == 0 || backdrop.height == 0) return false
        return try {
            bindAndDraw(runtimeShader, canvas, rect, cornerRadius, alpha, params, backdrop, backdropOffsetPx, backdropOffsetYPx)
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
        params: GlassDrawParams,
        backdrop: Bitmap,
        backdropOffsetPx: Float,
        backdropOffsetYPx: Float
    ) {
        if (boundBitmap !== backdrop) {
            // BitmapShader CLAMP：采样点弯出位图边缘时钳到边像素不露黑。
            runtimeShader.setInputBuffer(
                "backdrop",
                BitmapShader(backdrop, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
            )
            boundBitmap = backdrop
        }
        runtimeShader.setFloatUniform("glassCenter", rect.centerX(), rect.centerY())
        runtimeShader.setFloatUniform("glassHalf", rect.width() / 2f, rect.height() / 2f)
        runtimeShader.setFloatUniform("cornerRadius", cornerRadius)
        runtimeShader.setFloatUniform("refractionPx", params.refractionPx)
        // 色散钳制约 1px 上限，防彩虹边。
        runtimeShader.setFloatUniform("dispersionPx", params.dispersionPx.coerceIn(0f, 1.2f))
        runtimeShader.setFloatUniform("edgeBandPx", params.edgeBandPx.coerceAtLeast(1f))
        runtimeShader.setFloatUniform("rimWidthPx", params.rimWidthPx)
        runtimeShader.setFloatUniform("rimStrength", params.rimStrength)
        runtimeShader.setFloatUniform("blurPx", params.blurPx)
        runtimeShader.setFloatUniform("fillWhite", params.fillWhite.coerceIn(0f, 1f))
        runtimeShader.setFloatUniform("magnify", params.magnify.coerceAtLeast(1f))
        runtimeShader.setFloatUniform("saturation", params.saturation)
        runtimeShader.setFloatUniform("brightness", params.brightness)
        runtimeShader.setFloatUniform("suppress", params.suppress.coerceIn(0f, 1f))
        runtimeShader.setFloatUniform("softGlowPx", 3f * density)
        runtimeShader.setFloatUniform("alphaScale", alpha.coerceIn(0f, 1f))
        runtimeShader.setFloatUniform("backdropOffset", backdropOffsetPx, backdropOffsetYPx)
        runtimeShader.setFloatUniform(
            "backdropSize", backdrop.width.toFloat(), backdrop.height.toFloat())
        paint.shader = runtimeShader
        canvas.drawRoundRect(rect, cornerRadius, cornerRadius, paint)
        paint.shader = null
    }

    companion object {
        /**
         * AGSL：SDF 边缘折射 + 色散 + 中心放大 + 模糊近似 + 角度高光边。
         * sdRoundBox/bend 与 LiquidGlassMath 同公式（三次方衰减）。
         * 采样方向：边缘像素向内（-法线）取样呈凸透镜感；中心按
         * magnify 拉近采样点放大内容；红通道采样点相对外移、
         * 蓝通道相对内移（红外蓝内，≤约 1px）。
         * 输出预乘 alpha，避免半透明时边缘发灰/光晕。
         */
        private const val AGSL = """
            uniform shader backdrop;
            uniform float2 glassCenter;
            uniform float2 glassHalf;
            uniform float cornerRadius;
            uniform float refractionPx;
            uniform float dispersionPx;
            uniform float edgeBandPx;
            uniform float rimWidthPx;
            uniform float rimStrength;
            uniform float blurPx;
            uniform float fillWhite;
            uniform float magnify;
            uniform float saturation;
            uniform float brightness;
            uniform float suppress;
            uniform float softGlowPx;
            uniform float alphaScale;
            uniform float2 backdropOffset;
            uniform float2 backdropSize;

            float sdRoundBox(float2 p, float2 b, float r) {
                float2 q = abs(p) - b + r;
                return length(max(q, 0.0)) + min(max(q.x, q.y), 0.0) - r;
            }

            half4 sampleBackdrop(float2 coord) {
                float2 c = clamp(coord + backdropOffset, float2(0.5), backdropSize - 0.5);
                return backdrop.eval(c);
            }

            half3 blurSample(float2 coord) {
                if (blurPx < 0.5) {
                    return sampleBackdrop(coord).rgb;
                }
                // V7.1 三圈 24 tap 近似高斯（权重和=1）：旧版 17 tap
                // 中心权重 0.28 且圈间稀疏，粗笔画文字混叠透过印字；
                // 降中心权重、补 0.75r 圈与外圈对角，笔画被真正抹开。
                half3 sum = sampleBackdrop(coord).rgb * half(0.16);
                float r1 = blurPx * 0.5;
                float rm = blurPx * 0.75;
                float r2 = blurPx;
                float d1 = r1 * 0.7071;
                float d2 = r2 * 0.7071;
                sum += sampleBackdrop(coord + float2(r1, 0.0)).rgb * half(0.07);
                sum += sampleBackdrop(coord - float2(r1, 0.0)).rgb * half(0.07);
                sum += sampleBackdrop(coord + float2(0.0, r1)).rgb * half(0.07);
                sum += sampleBackdrop(coord - float2(0.0, r1)).rgb * half(0.07);
                sum += sampleBackdrop(coord + float2(d1, d1)).rgb * half(0.035);
                sum += sampleBackdrop(coord - float2(d1, d1)).rgb * half(0.035);
                sum += sampleBackdrop(coord + float2(d1, -d1)).rgb * half(0.035);
                sum += sampleBackdrop(coord - float2(d1, -d1)).rgb * half(0.035);
                sum += sampleBackdrop(coord + float2(rm, 0.0)).rgb * half(0.05);
                sum += sampleBackdrop(coord - float2(rm, 0.0)).rgb * half(0.05);
                sum += sampleBackdrop(coord + float2(0.0, rm)).rgb * half(0.05);
                sum += sampleBackdrop(coord - float2(0.0, rm)).rgb * half(0.05);
                sum += sampleBackdrop(coord + float2(r2, 0.0)).rgb * half(0.03);
                sum += sampleBackdrop(coord - float2(r2, 0.0)).rgb * half(0.03);
                sum += sampleBackdrop(coord + float2(0.0, r2)).rgb * half(0.03);
                sum += sampleBackdrop(coord - float2(0.0, r2)).rgb * half(0.03);
                sum += sampleBackdrop(coord + float2(d2, d2)).rgb * half(0.025);
                sum += sampleBackdrop(coord - float2(d2, d2)).rgb * half(0.025);
                sum += sampleBackdrop(coord + float2(d2, -d2)).rgb * half(0.025);
                sum += sampleBackdrop(coord - float2(d2, -d2)).rgb * half(0.025);
                return sum;
            }

            half4 main(float2 coord) {
                float2 p = coord - glassCenter;
                float d = sdRoundBox(p, glassHalf, cornerRadius);
                if (d > 0.0) {
                    return half4(0.0);
                }
                // SDF 数值梯度 = 边缘外法线方向
                float e = 1.0;
                float gx = sdRoundBox(p + float2(e, 0.0), glassHalf, cornerRadius)
                    - sdRoundBox(p - float2(e, 0.0), glassHalf, cornerRadius);
                float gy = sdRoundBox(p + float2(0.0, e), glassHalf, cornerRadius)
                    - sdRoundBox(p - float2(0.0, e), glassHalf, cornerRadius);
                float2 n = normalize(float2(gx, gy) + float2(1e-5));
                // 弯曲因子：边缘 1、深入边缘带宽后 0，三次方衰减，中心不偏移
                float t = clamp(1.0 + d / edgeBandPx, 0.0, 1.0);
                float bend = t * t * t;
                // 中心放大：采样点向中心拉近，边缘处由折射接管（bend->1 时不放大）
                float2 magnified = glassCenter + p / magnify;
                float2 base = mix(magnified, coord, bend);
                float2 offset = -n * refractionPx * bend;
                float2 sampleCoord = base + offset;
                float2 disp = n * dispersionPx * bend;
                // RGB 分通道采样：红往外、蓝往里（色散只在边缘带内）
                half3 rgb = blurSample(sampleCoord);
                if (dispersionPx > 0.01 && bend > 0.001) {
                    // V7.1 色散通道也走模糊采样：旧版采未模糊原图，
                    // 红/蓝通道把锐利字边原样印进边缘带。
                    rgb.r = blurSample(sampleCoord + disp).r;
                    rgb.b = blurSample(sampleCoord - disp).b;
                }
                // 饱和度 + 亮度（玻璃后的内容更鲜活）
                half luma = dot(rgb, half3(0.2126, 0.7152, 0.0722));
                rgb = mix(half3(luma), rgb, half(saturation));
                rgb *= half(1.0 + brightness);
                // V7.1 对比度压制：向深夜词典底色混合，背景文字
                // 只剩色块氛围、不成字形（栏 suppress 大、滑块小）。
                rgb = mix(rgb, half3(0.043, 0.063, 0.125), half(suppress));
                // 填充叠白（栏 glassTintOpacity / 滑块 10%）
                rgb = mix(rgb, half3(1.0), half(fillWhite));
                // 顶部 35% 极柔反光：纵向渐变，无椭圆高光斑
                float topFrac = clamp((p.y + glassHalf.y) / max(glassHalf.y * 2.0, 1.0), 0.0, 1.0);
                float sheen = 1.0 - smoothstep(0.0, 0.35, topFrac);
                rgb += half3(sheen * sheen * 0.05);
                // 3dp 内柔光：贴边指数衰减的内发光
                float innerGlow = exp(d / max(softGlowPx, 1.0));
                rgb += half3(innerGlow * 0.10 * rimStrength);
                // 底内阴影：底部内侧渐暗，托住玻璃厚度感
                float bottomFrac = smoothstep(0.55, 1.0, topFrac);
                float nearEdge = smoothstep(-softGlowPx * 2.5, 0.0, d);
                rgb *= half(1.0 - bottomFrac * nearEdge * 0.12);
                // 角度渐变高光边：左上 70% / 右下 35% / 两侧 8%，乘强度
                float toTL = max(dot(n, normalize(float2(-1.0, -1.0))), 0.0);
                float toBR = max(dot(n, normalize(float2(1.0, 1.0))), 0.0);
                float rimAlpha = (0.08 + 0.62 * toTL * toTL + 0.27 * toBR * toBR)
                    * rimStrength;
                float rim = smoothstep(-rimWidthPx, 0.0, d);
                rgb = mix(rgb, half3(1.0), half(clamp(rim * rimAlpha, 0.0, 1.0)));
                float a = alphaScale;
                return half4(clamp(rgb, half3(0.0), half3(1.0)) * half(a), half(a));
            }
        """

        /**
         * 模拟用程序化背景：深色墨蓝对角渐变（#1B2742→#131A2C→#0B1020，与深夜词典一致）+ 顶部极微光。悬浮窗无真实
         * 背景像素时喂给同一 shader，折射/色散作用在渐变上产生
         * 边缘弯曲与彩边（模拟，非真折射）。尺寸变化时由调用方重建，
         * 静止不重绘。
         */
        fun createProceduralBackdrop(width: Int, height: Int): Bitmap? {
            if (width <= 0 || height <= 0) return null
            return try {
                val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(bitmap)
                val paint = Paint()
                paint.shader = LinearGradient(
                    0f, 0f, width.toFloat(), height.toFloat(),
                    intArrayOf(0xFF101D38.toInt(), 0xFF0A1326.toInt(), 0xFF040814.toInt()),
                    floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP
                )
                canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), paint)
                paint.shader = null
                // V7.5 效果图方向：深墨蓝底 + 左上冰蓝/右下黄铜极淡光晕，
                // 边缘折射时有色彩流动、通透不发灰；中心仍深，文字可读。
                paint.shader = android.graphics.RadialGradient(
                    width * 0.12f, height * 0.05f, maxOf(width, height) * 0.75f,
                    intArrayOf(0x4D3D6FB8, 0x00000000), null, Shader.TileMode.CLAMP)
                canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), paint)
                paint.shader = android.graphics.RadialGradient(
                    width * 0.92f, height * 1.0f, maxOf(width, height) * 0.70f,
                    intArrayOf(0x38F5B94C, 0x00000000), null, Shader.TileMode.CLAMP)
                canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), paint)
                paint.shader = null
                paint.color = 0xFFFFFFFF.toInt()
                paint.alpha = 5
                canvas.drawRect(0f, 0f, width.toFloat(), maxOf(1f, height * 0.30f), paint)
                bitmap
            } catch (t: Throwable) {
                null
            }
        }
    }
}

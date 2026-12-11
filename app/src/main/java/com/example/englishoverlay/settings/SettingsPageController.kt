package com.example.englishoverlay.settings

import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.SystemClock
import android.view.Choreographer
import android.view.Gravity
import android.view.MotionEvent
import android.view.animation.PathInterpolator
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.ScrollView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.example.englishoverlay.R
import com.example.englishoverlay.common.AppSettings
import com.example.englishoverlay.common.AppState
import com.example.englishoverlay.common.Settings
import com.example.englishoverlay.common.GlassScrollBarView
import com.example.englishoverlay.common.LiquidGlassMath
import com.example.englishoverlay.common.ThemeAccent
import com.example.englishoverlay.common.applyPressFeedback
import com.example.englishoverlay.ocr.OcrDebugActivity
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * 设置页控制器（底部胶囊内嵌页）：效果预览 / 玻璃效果 / 颜色 / 外观 / 排版 /
 * 朗读与识别 / 其他 / 操作，结构照「系统键盘美化」设置页（分组小标题、数值滑杆行、
 * 开关行、色值输入框、恢复默认行），保留深夜词典深色。
 *
 * 全部控件真存取 [AppSettings]：改动即持久化并发流，本页订阅流回填 UI，
 * 外部改动（恢复默认等）也会同步过来。应用主题色改动通过 [onAccentChanged]
 * 通知宿主即时全应用换色（不重启、保留当前页）。
 *
 * 悬浮窗外观与朗读识别项已接线：OverlayService 订阅 AppSettings 流
 * 实时应用（不重启悬浮窗），语速/音调/识别周期/自动朗读同步生效；
 * OCR 调试开关与 AI设置页共用同一数据源
 * （[AppState.ocrDebugEnabled] + SharedPreferences「debug」），两页同步。
 */
class SettingsPageController(
    private val activity: AppCompatActivity,
    private val root: View,
    private val onAccentChanged: (Int) -> Unit
) {

    private var destroyed = false
    private var refreshing = false
    private var collectJob: Job? = null

    /** 滑杆绑定：refresh 时按设置回填进度与数值标签。 */
    private class SliderBinding(
        val seek: SeekBar,
        val valueLabel: TextView,
        val toProgress: (Settings) -> Int,
        val format: (Settings) -> String
    )

    private class SwitchBinding(
        val switch: SwitchCompat,
        val get: (Settings) -> Boolean
    )

    private class ChipBinding(
        val chips: List<TextView>,
        val get: (Settings) -> Int
    )

    /** 预设色圆点：外圈描边表选中，内圈为预设色本身（自管颜色，跳过主题遍历）。 */
    private class PresetDot(
        val container: FrameLayout,
        val ring: View,
        val presetColor: Int,
        val presetName: String
    )

    private val sliderBindings = mutableListOf<SliderBinding>()
    private val switchBindings = mutableListOf<SwitchBinding>()
    private val chipBindings = mutableListOf<ChipBinding>()
    private var accentDots: List<PresetDot> = emptyList()
    private var overlayDots: List<PresetDot> = emptyList()

    /** 配色方案行：整行可点一键应用，描边表当前方案。 */
    private class SchemeRow(
        val container: LinearLayout,
        val scheme: com.example.englishoverlay.common.ColorScheme
    )
    private var schemeRows: List<SchemeRow> = emptyList()

    private val seekAccentHue: SeekBar = root.findViewById(R.id.seekAccentHue)
    private val tvAccentHex: TextView = root.findViewById(R.id.tvAccentHex)
    private val llOverlayPresets: LinearLayout = root.findViewById(R.id.llOverlayPresets)
    private val switchOcrDebug: SwitchCompat =
        root.findViewById(R.id.switchSettingsOcrDebug)
    private val etAccentHex: EditText = root.findViewById(R.id.etAccentHex)
    private val etOverlayHex: EditText = root.findViewById(R.id.etOverlayHex)
    private val btnApplyOverlayHex: Button = root.findViewById(R.id.btnApplyOverlayHex)
    private val previewPanel: View = root.findViewById(R.id.previewPanel)
    private val tvPreviewBall: TextView = root.findViewById(R.id.tvPreviewBall)
    private val tvPreviewFirst: TextView = root.findViewById(R.id.tvPreviewFirst)
    private val tvPreviewSecond: TextView = root.findViewById(R.id.tvPreviewSecond)
    private val tvPreviewCapsule: TextView = root.findViewById(R.id.tvPreviewCapsule)
    private val tvPreviewMeta: TextView = root.findViewById(R.id.tvPreviewMeta)
    private val glassPreviewCanvas: View = root.findViewById(R.id.glassPreviewCanvas)
    private val tvGlassPreviewMode: TextView = root.findViewById(R.id.tvGlassPreviewMode)
    private val tvGlassPreviewMeta: TextView = root.findViewById(R.id.tvGlassPreviewMeta)
    private val tvGlassModeValue: TextView = root.findViewById(R.id.tvGlassModeValue)
    private val tvGlassModeDesc: TextView = root.findViewById(R.id.tvGlassModeDesc)
    private val glassPreview = GlassPreviewDrawable(activity.resources.displayMetrics.density)
    private var springPreviewCallback: Choreographer.FrameCallback? = null

    /** 右侧竖向玻璃胶囊滚动条（V7.1）。 */
    private val glassScrollBar: GlassScrollBarView? =
        root.findViewById(R.id.settingsGlassScrollBar)

    // ---- V8.2 二级页（应用外观 / 悬浮窗与玻璃，常驻预览+下方滚动调整） ----
    private var homeScroll: ScrollView? = null
    private var pageAppearance: View? = null
    private var pageOverlayGlass: View? = null
    private var currentSubPage: View? = null
    /** V8.6 进出动画代次：快速连点/连返时旧动画收尾不误藏新页。 */
    private var subPageAnimGen = 0
    private val entryAccentViews = mutableListOf<TextView>()

    init {
        setupSubPages()
        // 竖条与设置页滚动双向同步（监听走 viewTreeObserver，
        // 不覆盖宿主的背景快照滚动监听）。
        val settingsScroll = root.findViewById<ScrollView>(R.id.settingsScroll)
        if (settingsScroll != null) glassScrollBar?.attachTo(settingsScroll)
        setupGlassPreview()
        setupAccentPresets()
        setupColorSchemes()
        setupHueSlider()
        setupOverlayPresets()
        setupHexInputs()
        setupSliders()
        setupSwitches()
        setupChips()
        setupButtons()
        setupVersion()
        refresh(AppSettings.current)
        syncOcrDebugSwitch()
        collectJob = activity.lifecycleScope.launch {
            AppSettings.settings.collect { settings ->
                if (!destroyed) refresh(settings)
            }
        }
    }


    // ------------------------------------------------------------------
    // V8.2 二级页重构：设置主页只留入口+朗读识别/其他/操作；
    // 「应用外观」= 应用主题色/配色方案/色相/色值，顶部常驻应用控件预览；
    // 「悬浮窗与玻璃」= 玻璃效果/悬浮窗颜色/外观/排版，顶部常驻
    // 面板+悬浮球+可拖玻璃胶囊预览。下方滚动调整，预览不随滚动消失，
    // 调任一参数经 AppSettings 流实时刷新预览。控件对象与持久化键不变。
    // ------------------------------------------------------------------

    private fun dpPx(v: Float): Int =
        (v * activity.resources.displayMetrics.density).roundToInt()

    private fun subText(text: String, sizeSp: Float, colorRes: Int, bold: Boolean = false): TextView =
        TextView(activity).apply {
            this.text = text
            textSize = sizeSp
            setTextColor(ContextCompat.getColor(activity, colorRes))
            if (bold) typeface = android.graphics.Typeface.create(
                "sans-serif-medium", android.graphics.Typeface.NORMAL
            )
        }

    private fun sectionLabel(text: String): TextView = subText(text, 13f, R.color.text_3).apply {
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dpPx(22f); marginStart = dpPx(4f) }
    }

    private fun previewCardOf(children: List<View>): LinearLayout =
        LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_card_large)
            setPadding(dpPx(14f), dpPx(10f), dpPx(14f), dpPx(10f))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dpPx(20f); marginEnd = dpPx(20f); topMargin = dpPx(8f) }
            children.forEach { child ->
                (child.parent as? android.view.ViewGroup)?.removeView(child)
                addView(child)
            }
        }

    private fun buildSubPage(
        title: String,
        subtitle: String,
        preview: View,
        sections: List<View>
    ): Pair<LinearLayout, ScrollView> {
        val page = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ContextCompat.getColor(activity, R.color.bg_base))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
            )
            visibility = View.GONE
        }
        // 头部：返回 + 标题（常驻）
        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dpPx(12f), dpPx(10f), dpPx(20f), 0)
        }
        val back = subText("‹ 返回", 16f, R.color.accent, bold = true).apply {
            setPadding(dpPx(8f), dpPx(8f), dpPx(12f), dpPx(8f))
            isClickable = true
            contentDescription = "返回设置"
            setOnClickListener { showSubPage(null) }
        }
        entryAccentViews += back
        header.addView(back)
        val titleCol = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        titleCol.addView(subText(title, 20f, R.color.text_1, bold = true))
        titleCol.addView(subText(subtitle, 12f, R.color.text_2))
        header.addView(titleCol)
        page.addView(header)
        // 常驻预览（不随下方滚动消失）
        val previewLabel = sectionLabel("常驻预览").apply {
            (layoutParams as LinearLayout.LayoutParams).apply {
                marginStart = dpPx(24f); topMargin = dpPx(8f)
            }
        }
        page.addView(previewLabel)
        // V8.3：预览:设置区 = 35:65（3:7~4:6 之间），预览不再占大半屏
        preview.layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 35f
        ).apply { marginStart = dpPx(20f); marginEnd = dpPx(20f); topMargin = dpPx(6f) }
        page.addView(preview)
        // 下方滚动调整区
        val scroll = ScrollView(activity).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 65f
            )
            isVerticalScrollBarEnabled = false
            clipToPadding = false
        }
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dpPx(20f), 0, dpPx(20f), dpPx(120f))
        }
        sections.forEach { section ->
            (section.parent as? android.view.ViewGroup)?.removeView(section)
            content.addView(section)
        }
        scroll.addView(content)
        page.addView(scroll)
        return page to scroll
    }

    /** V8.3：预览等比缩小+去掉数值说明，内容在 35% 高度内完整可见。 */
    private fun compactPreviews(
        appearancePreview: LinearLayout,
        overlayPreview: LinearLayout,
        children: List<View>
    ) {
        // 去掉数值说明文字（悬浮球/面板/色值串、玻璃参数串）
        tvPreviewMeta.visibility = View.GONE
        tvGlassPreviewMeta.visibility = View.GONE
        // 悬浮球行：只留小球靠右
        (children[0] as? LinearLayout)?.gravity = Gravity.END or Gravity.CENTER_VERTICAL
        tvPreviewBall.textSize = 13f
        // 面板缩小：内边距/间距/字号压缩，原文译文单行
        (previewPanel as? LinearLayout)?.setPadding(dpPx(10f), dpPx(7f), dpPx(10f), dpPx(7f))
        (previewPanel.layoutParams as? LinearLayout.LayoutParams)?.topMargin = dpPx(6f)
        tvPreviewFirst.maxLines = 1
        tvPreviewSecond.maxLines = 1
        (tvPreviewFirst.layoutParams as? LinearLayout.LayoutParams)?.topMargin = dpPx(3f)
        (tvPreviewSecond.layoutParams as? LinearLayout.LayoutParams)?.topMargin = dpPx(1f)
        (tvPreviewCapsule.layoutParams as? LinearLayout.LayoutParams)?.topMargin = dpPx(6f)
        tvPreviewCapsule.textSize = 11f
        // 玻璃胶囊画布吸收剩余高度（可拖区不被裁切），下限 36dp
        glassPreviewCanvas.minimumHeight = dpPx(36f)
        glassPreviewCanvas.layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
        ).apply { topMargin = dpPx(4f) }
        // 应用外观预览内容垂直居中，避免 35% 区域内贴顶留大片空白
        appearancePreview.gravity = Gravity.CENTER_VERTICAL
        (children[6].layoutParams as? LinearLayout.LayoutParams)?.topMargin = dpPx(6f)
        overlayPreview.clipChildren = true
    }

    private fun entryCard(title: String, desc: String, onClick: () -> Unit): LinearLayout =
        LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundResource(R.drawable.bg_card_large)
            setPadding(dpPx(18f), dpPx(16f), dpPx(18f), dpPx(16f))
            isClickable = true
            contentDescription = title
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dpPx(12f) }
            val col = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            col.addView(subText(title, 17f, R.color.text_1, bold = true))
            col.addView(subText(desc, 13f, R.color.text_2).apply {
                (layoutParams as? LinearLayout.LayoutParams)?.topMargin = dpPx(4f)
            })
            addView(col)
            val chevron = subText("›", 24f, R.color.accent, bold = true)
            entryAccentViews += chevron
            addView(chevron)
            applyPressFeedback(cornerRadiusDp = 16f)
            setOnClickListener { onClick() }
        }

    private fun setupSubPages() {
        val frame = root as? FrameLayout ?: return
        val scroll = root.findViewById<ScrollView>(R.id.settingsScroll) ?: return
        val contentRoot = root.findViewById<LinearLayout>(R.id.settingsContentRoot) ?: return
        if (contentRoot.childCount < 18) return
        homeScroll = scroll
        val sections = (0 until contentRoot.childCount).map { contentRoot.getChildAt(it) }
        // sections: 0标题 1副标题 2预览标签 3预览卡 4玻璃标签 5玻璃卡 6颜色标签 7颜色卡
        //           8外观标签 9外观卡 10排版标签 11排版卡 12朗读标签 13朗读卡
        //           14其他标签 15其他卡 16操作标签 17操作卡
        val previewCard = sections[3] as? LinearLayout ?: return
        val previewChildren = (0 until previewCard.childCount).map { previewCard.getChildAt(it) }
        if (previewChildren.size < 7) return
        // 预览拆分：应用页=主按钮/开关/滑杆/强调色文字；悬浮窗页=球行+面板+玻璃胶囊
        val appearancePreview = previewCardOf(listOf(previewChildren[5], previewChildren[6]))
        (previewChildren[5].layoutParams as? LinearLayout.LayoutParams)?.topMargin = 0
        val overlayPreview = previewCardOf(
            listOf(
                previewChildren[0], previewChildren[1], previewChildren[2],
                previewChildren[3], previewChildren[4]
            )
        )
        (previewChildren[2].layoutParams as? LinearLayout.LayoutParams)?.topMargin = dpPx(6f)
        compactPreviews(appearancePreview, overlayPreview, previewChildren)
        // 颜色卡拆分：前段应用色留应用页，后段悬浮窗色（跟随/独立色/色值）去悬浮窗页
        val colorCard = sections[7] as? LinearLayout ?: return
        val overlayColorChildren =
            (12 until colorCard.childCount).map { colorCard.getChildAt(it) }
        val overlayColorCard = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_card_large)
            setPadding(dpPx(18f), dpPx(18f), dpPx(18f), dpPx(18f))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dpPx(8f) }
            overlayColorChildren.forEach { child ->
                colorCard.removeView(child)
                addView(child)
            }
        }
        (overlayColorChildren.firstOrNull()?.layoutParams as? LinearLayout.LayoutParams)
            ?.topMargin = 0

        val (appearancePage, appearanceScroll) = buildSubPage(
            "应用外观", "应用主题色与配色方案",
            appearancePreview,
            listOf(sections[6], sections[7])
        )
        val (overlayPage, overlayScroll) = buildSubPage(
            "悬浮窗与玻璃", "玻璃效果、悬浮窗颜色、外观与排版",
            overlayPreview,
            listOf(
                sections[4], sections[5],
                sectionLabel("悬浮窗颜色"), overlayColorCard,
                sections[8], sections[9], sections[10], sections[11]
            )
        )
        pageAppearance = appearancePage
        pageOverlayGlass = overlayPage
        // 插入到玻璃滚动条之前，保证滚动条在最上层
        val barIndex = glassScrollBar?.let { frame.indexOfChild(it) } ?: frame.childCount
        frame.addView(appearancePage, barIndex)
        frame.addView(overlayPage, barIndex + 1)
        appearancePage.tag = appearanceScroll
        overlayPage.tag = overlayScroll

        // 主页：移除旧预览标签/卡，副标题下插入两个入口
        contentRoot.removeView(sections[2])
        contentRoot.removeView(sections[3])
        val entryOverlay = entryCard(
            "悬浮窗与玻璃", "玻璃档位与滑杆、悬浮窗颜色、大小排版 · 常驻预览"
        ) { showSubPage(pageOverlayGlass) }
        val entryAppearance = entryCard(
            "应用外观", "应用主题色、配色方案、色相与色值 · 常驻预览"
        ) { showSubPage(pageAppearance) }
        contentRoot.addView(entryAppearance, 2)
        contentRoot.addView(entryOverlay, 3)
    }

    /**
     * 显示二级页（null=回设置主页）；玻璃滚动条跟随当前滚动区。
     * V8.6 进出动画：进入时二级页自右滑入+淡入+微缩放（0.985→1），
     * 主页同步左移淡出；返回时反向（二级页右滑淡出、主页自左回位），
     * 方向感一致不再生硬跳切。缓动用强调减速曲线，动画期开硬件层，
     * 快速连点以代次守卫收尾，减动效时直接切换。
     */
    private fun showSubPage(page: View?) {
        val from = currentSubPage
        if (from === page) return
        currentSubPage = page
        val gen = ++subPageAnimGen
        val entering = page != null
        val incoming: View? = page ?: homeScroll
        val outgoing: View? = if (entering) homeScroll else from
        // 非参与动画的另一二级页直接隐藏并复位
        listOf(pageAppearance, pageOverlayGlass).forEach { p ->
            if (p != null && p !== incoming && p !== outgoing) {
                p.animate().cancel()
                p.visibility = View.GONE
                p.alpha = 1f; p.translationX = 0f; p.scaleX = 1f; p.scaleY = 1f
            }
        }
        val targetScroll = (page?.tag as? ScrollView) ?: homeScroll
        if (targetScroll != null) glassScrollBar?.attachTo(targetScroll)
        refresh(AppSettings.current)

        val reduced = runCatching {
            android.provider.Settings.Global.getFloat(
                activity.contentResolver,
                android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 1f
            ) == 0f
        }.getOrDefault(false)
        if (reduced || incoming == null) {
            outgoing?.apply {
                animate().cancel(); visibility = View.GONE
                alpha = 1f; translationX = 0f; scaleX = 1f; scaleY = 1f
            }
            incoming?.apply {
                animate().cancel(); visibility = View.VISIBLE
                alpha = 1f; translationX = 0f; scaleX = 1f; scaleY = 1f
            }
            return
        }

        val ease = PathInterpolator(0.2f, 0f, 0f, 1f)
        val inShift = dpPx(if (entering) 56f else -28f).toFloat()
        val outShift = dpPx(if (entering) -28f else 56f).toFloat()

        outgoing?.apply {
            animate().cancel()
            visibility = View.VISIBLE
            animate().alpha(0f).translationX(outShift)
                .scaleX(0.985f).scaleY(0.985f)
                .setDuration(240).setInterpolator(ease).withLayer()
                .withEndAction {
                    if (gen == subPageAnimGen) {
                        visibility = View.GONE
                        alpha = 1f; translationX = 0f; scaleX = 1f; scaleY = 1f
                    }
                }
                .start()
        }
        incoming.apply {
            animate().cancel()
            visibility = View.VISIBLE
            alpha = 0f
            translationX = inShift
            scaleX = 0.985f; scaleY = 0.985f
            animate().alpha(1f).translationX(0f)
                .scaleX(1f).scaleY(1f)
                .setDuration(320).setInterpolator(ease).withLayer()
                .withEndAction {
                    if (gen == subPageAnimGen) {
                        alpha = 1f; translationX = 0f; scaleX = 1f; scaleY = 1f
                    }
                }
                .start()
        }
    }

    /** 系统返回：二级页先回设置主页。返回 true 表示已处理。 */
    fun handleBack(): Boolean {
        if (currentSubPage == null) return false
        showSubPage(null)
        return true
    }

    /** 进入设置页时调用：同步 OCR 调试开关（可能在 AI设置页改过）并回填最新设置。 */
    fun onResume() {
        if (destroyed) return
        // V8.8 防闪退：进页刷新异常降级，页面保持可进。
        runCatching {
            refresh(AppSettings.current)
            syncOcrDebugSwitch()
        }
    }

    fun onDestroy() {
        destroyed = true
        springPreviewCallback?.let { Choreographer.getInstance().removeFrameCallback(it) }
        springPreviewCallback = null
        cancelPreviewSpring()
        glassScrollBar?.detach()
        collectJob?.cancel()
        collectJob = null
    }

    // ------------------------------------------------------------------
    // 应用主题色
    // ------------------------------------------------------------------

    private fun setupAccentPresets() {
        val container = root.findViewById<LinearLayout>(R.id.llAccentPresets)
        accentDots = buildPresetDots(container) { preset ->
            haptic(container)
            applyAccent(preset.color)
        }
    }

    private fun setupOverlayPresets() {
        overlayDots = buildPresetDots(llOverlayPresets) { preset ->
            if (AppSettings.current.overlayFollowApp) return@buildPresetDots
            haptic(llOverlayPresets)
            AppSettings.update { it.copy(overlayAccentColor = preset.color) }
        }
    }

    /** V7.7 配色方案：一键主色→应用主题、辅色→悬浮窗强调（关跟随）。 */
    private fun setupColorSchemes() {
        val container = root.findViewById<LinearLayout>(R.id.llColorSchemes) ?: return
        val density = activity.resources.displayMetrics.density
        fun dp(v: Float) = (v * density).toInt()
        schemeRows = ThemeAccent.COLOR_SCHEMES.map { scheme ->
            val row = LinearLayout(activity).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(8f) }
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(14f), dp(12f), dp(14f), dp(12f))
                tag = ThemeAccent.TAG_SKIP
                isClickable = true
                isFocusable = true
                contentDescription = "配色方案 ${scheme.name}"
                setOnClickListener {
                    haptic(this)
                    val old = AppSettings.current.accentColor
                    AppSettings.update {
                        it.copy(
                            accentColor = scheme.appAccent,
                            overlayAccentColor = scheme.overlayAccent,
                            overlayFollowApp = false
                        )
                    }
                    if (old != scheme.appAccent) onAccentChanged(scheme.appAccent)
                    toast("已应用配色方案：${scheme.name}")
                }
            }
            val texts = LinearLayout(activity).apply {
                layoutParams = LinearLayout.LayoutParams(0,
                    LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                orientation = LinearLayout.VERTICAL
            }
            texts.addView(TextView(activity).apply {
                text = scheme.name
                textSize = 15f
                setTextColor(ContextCompat.getColor(activity, R.color.text_1))
            })
            texts.addView(TextView(activity).apply {
                text = scheme.description
                textSize = 12f
                setTextColor(ContextCompat.getColor(activity, R.color.text_2))
            })
            row.addView(texts)
            // 色带：方案全部色小圆点横排
            val strip = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            for (color in scheme.colors) {
                strip.addView(View(activity).apply {
                    layoutParams = LinearLayout.LayoutParams(dp(20f), dp(20f))
                        .apply { marginStart = dp(4f) }
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(color)
                        setStroke(dp(1f).coerceAtLeast(1),
                            ContextCompat.getColor(activity, R.color.outline_strong))
                    }
                })
            }
            row.addView(strip)
            container.addView(row)
            SchemeRow(row, scheme)
        }
        refreshSchemeRows(AppSettings.current)
    }

    private fun refreshSchemeRows(settings: Settings) {
        val density = activity.resources.displayMetrics.density
        for (row in schemeRows) {
            val selected = !settings.overlayFollowApp &&
                settings.accentColor == row.scheme.appAccent &&
                settings.overlayAccentColor == row.scheme.overlayAccent
            row.container.background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 14f * density
                setColor(ContextCompat.getColor(activity, R.color.surface_2))
                setStroke(
                    ((if (selected) 2f else 1f) * density).toInt().coerceAtLeast(1),
                    if (selected) row.scheme.appAccent
                    else ContextCompat.getColor(activity, R.color.outline)
                )
            }
            row.container.isSelected = selected
            row.container.contentDescription =
                if (selected) "配色方案 ${row.scheme.name}，已应用"
                else "配色方案 ${row.scheme.name}"
        }
    }

    private fun buildPresetDots(
        container: LinearLayout,
        onPick: (com.example.englishoverlay.common.AccentPreset) -> Unit
    ): List<PresetDot> {
        val density = activity.resources.displayMetrics.density
        // V7.7 预设扩充到 28 色：容器改纵向，每行 7 个换行排布。
        container.orientation = LinearLayout.VERTICAL
        var row: LinearLayout? = null
        return ThemeAccent.PRESETS.mapIndexed { index, preset ->
            if (index % 7 == 0) {
                row = LinearLayout(activity).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    )
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                container.addView(row)
            }
            val currentRow = row!!
            val cell = FrameLayout(activity).apply {
                layoutParams = LinearLayout.LayoutParams(
                    0, (44f * density).toInt(), 1f
                )
                tag = ThemeAccent.TAG_SKIP
                isClickable = true
                isFocusable = true
                contentDescription = preset.name
                setOnClickListener { onPick(preset) }
            }
            val ring = View(activity).apply {
                layoutParams = FrameLayout.LayoutParams(
                    (34f * density).toInt(), (34f * density).toInt(), Gravity.CENTER
                )
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.TRANSPARENT)
                    setStroke(
                        (2f * density).toInt().coerceAtLeast(1),
                        ContextCompat.getColor(activity, R.color.outline_strong)
                    )
                }
            }
            val inner = View(activity).apply {
                layoutParams = FrameLayout.LayoutParams(
                    (26f * density).toInt(), (26f * density).toInt(), Gravity.CENTER
                )
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(preset.color)
                }
            }
            cell.addView(ring)
            cell.addView(inner)
            currentRow.addView(cell)
            PresetDot(cell, ring, preset.color, preset.name)
        }
    }

    /** 色相滑杆：彩虹轨道 + 当前色圆点 thumb，自管颜色跳过主题遍历。 */
    private fun setupHueSlider() {
        seekAccentHue.tag = ThemeAccent.TAG_SKIP
        // V8.7 色相滑杆玻璃内嵌色谱轨道（GlassSeekBar 自绘，
        // 旧 progressDrawable 彩虹会被自绘吞掉）。
        (seekAccentHue as? com.example.englishoverlay.common.GlassSeekBar)
            ?.hueSpectrum = true
        val density = activity.resources.displayMetrics.density
        seekAccentHue.progressDrawable = GradientDrawable(
            GradientDrawable.Orientation.LEFT_RIGHT,
            intArrayOf(
                0xFFFF5A5A.toInt(), 0xFFFFB84D.toInt(), 0xFFFFE14D.toInt(),
                0xFF6FE07A.toInt(), 0xFF4DC9E0.toInt(), 0xFF5A7BFF.toInt(),
                0xFFB45AFF.toInt(), 0xFFFF5A8A.toInt(), 0xFFFF5A5A.toInt()
            )
        ).apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 999f * density
            setSize(0, (6f * density).toInt())
        }
        seekAccentHue.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser || refreshing || destroyed) return
                // 饱和/明度固定适中，保证自定义色在深底上可读、按钮字对比足够。
                val color = Color.HSVToColor(floatArrayOf(progress.toFloat(), 0.60f, 0.97f))
                applyAccent(color)
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })
    }

    private fun updateHueThumb(accent: Int) {
        val density = activity.resources.displayMetrics.density
        seekAccentHue.thumb = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(accent)
            setStroke(
                (2f * density).toInt().coerceAtLeast(1),
                ContextCompat.getColor(activity, R.color.text_1)
            )
            setSize((22f * density).toInt(), (22f * density).toInt())
        }
    }

    /** 改应用主题色：先存设置，再通知宿主全应用即时换色。 */
    private fun applyAccent(color: Int) {
        if (AppSettings.current.accentColor == color) return
        AppSettings.update { it.copy(accentColor = color) }
        onAccentChanged(color)
    }

    // ------------------------------------------------------------------
    // 色值十六进制输入（#RRGGBB）
    // ------------------------------------------------------------------

    private fun setupHexInputs() {
        root.findViewById<Button>(R.id.btnApplyAccentHex).apply {
            applyPressFeedback(cornerRadiusDp = 14f)
            setOnClickListener { applyHexInput(etAccentHex) { applyAccent(it) } }
        }
        btnApplyOverlayHex.apply {
            applyPressFeedback(cornerRadiusDp = 14f)
            setOnClickListener {
                if (AppSettings.current.overlayFollowApp) {
                    toast("跟随应用主题时不可用，先关闭跟随")
                    return@setOnClickListener
                }
                applyHexInput(etOverlayHex) { color ->
                    AppSettings.update { it.copy(overlayAccentColor = color) }
                }
            }
        }
        etAccentHex.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                applyHexInput(etAccentHex) { applyAccent(it) }
                true
            } else false
        }
        etOverlayHex.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                if (AppSettings.current.overlayFollowApp) {
                    toast("跟随应用主题时不可用，先关闭跟随")
                } else {
                    applyHexInput(etOverlayHex) { color ->
                        AppSettings.update { it.copy(overlayAccentColor = color) }
                    }
                }
                true
            } else false
        }
    }

    /** 解析 #RRGGBB（# 可省略）：合法则应用并回填规范写法，非法提示不崩。 */
    private fun applyHexInput(input: EditText, apply: (Int) -> Unit) {
        val raw = input.text?.toString()?.trim().orEmpty()
        val hex = raw.removePrefix("#")
        val color = if (hex.length == 6 && hex.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) {
            runCatching { Color.parseColor("#$hex") }.getOrNull()
        } else null
        if (color == null) {
            input.error = "请输入 #RRGGBB，如 #F5B94C"
            toast("色值格式不对，请输入 #RRGGBB")
            return
        }
        input.error = null
        haptic(input)
        apply(color or 0xFF000000.toInt())
        input.setText(String.format(Locale.US, "#%06X", color and 0x00FFFFFF))
        input.setSelection(input.text.length)
        toast("已应用色值")
    }

    private fun hexText(color: Int): String =
        String.format(Locale.US, "#%06X", color and 0x00FFFFFF)

    // ------------------------------------------------------------------
    // 效果预览（仅预览，随设置实时变，不可拨动）
    // ------------------------------------------------------------------

    private fun refreshPreview(settings: Settings) {
        val density = activity.resources.displayMetrics.density
        val overlayAccent = settings.effectiveOverlayAccent
        // 面板示意：圆角/不透明度/描边色随悬浮窗设置；宽度按比例占预览卡。
        previewPanel.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = settings.panelCornerDp * density
            val base = ContextCompat.getColor(activity, R.color.panel_solid)
            setColor(
                Color.argb(
                    (settings.panelOpacity * 255).roundToInt(),
                    Color.red(base), Color.green(base), Color.blue(base)
                )
            )
            setStroke((1.5f * density).toInt().coerceAtLeast(1), overlayAccent)
        }
        val parent = previewPanel.parent as? View
        parent?.post {
            if (destroyed) return@post
            val available = parent.width - parent.paddingLeft - parent.paddingRight
            if (available > 0) {
                val target = (available * settings.panelWidthFraction).roundToInt()
                if (previewPanel.layoutParams.width != target) {
                    previewPanel.layoutParams = previewPanel.layoutParams.apply {
                        width = target
                    }
                }
            }
        }
        // 原文译文顺序与字号缩放。
        val enFirst = settings.textOrder == 0
        tvPreviewFirst.text = if (enFirst) "Knowledge is power." else "知识就是力量。"
        tvPreviewSecond.text = if (enFirst) "知识就是力量。" else "Knowledge is power."
        tvPreviewFirst.textSize = 13f * settings.panelFontScale
        tvPreviewSecond.textSize = 12f * settings.panelFontScale
        // 胶囊示意：高度随胶囊高（预览按 0.75 缩放），文案随按钮排版。
        tvPreviewCapsule.layoutParams = tvPreviewCapsule.layoutParams.apply {
            height = (settings.capsuleHeightDp * 0.55f * density).roundToInt()
        }
        tvPreviewCapsule.text = when (settings.buttonLayout) {
            1 -> "朗读 · 开始记忆 · 背诵辅助\n刷新 · 收起 · 关闭"
            2 -> "朗读 · 记忆 · 背诵 · 刷新 · 收起 · 关闭"
            else -> "朗读 · 开始记忆 · 背诵辅助 · 刷新 · 收起 · 关闭"
        }
        tvPreviewCapsule.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 999f * density
            setColor(Color.argb(36, Color.red(overlayAccent), Color.green(overlayAccent), Color.blue(overlayAccent)))
            setStroke((1f * density).toInt().coerceAtLeast(1), overlayAccent)
        }
        // 悬浮球示意：直径随球大小（预览按 0.8 缩放），状态环用悬浮窗强调色。
        val ballPx = (settings.ballSizeDp * 0.55f * density).roundToInt()
        tvPreviewBall.layoutParams = tvPreviewBall.layoutParams.apply {
            width = ballPx
            height = ballPx
        }
        tvPreviewBall.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(ContextCompat.getColor(activity, R.color.surface_2))
            setStroke((2f * density).toInt().coerceAtLeast(1), overlayAccent)
        }
        tvPreviewMeta.text = "" // V8.3 数值说明已去掉
        entryAccentViews.forEach { it.setTextColor(settings.accentColor) }
        refreshGlassPreview(settings)
        glassScrollBar?.refresh()
    }

    // ------------------------------------------------------------------
    // 玻璃效果预览（顶部预览卡内，仅预览不可拨动，参数实时跟随）
    // ------------------------------------------------------------------

    // ---- 玻璃预览拖动状态（V7.1：Lens 可拖，1:1 跟手+弹簧吸附） ----
    private var previewDragging = false
    private var previewGrabOffsetPx = 0f
    private var previewVelocityPx = 0f
    private var previewLastX = 0f
    private var previewLastMs = 0L
    private var previewSpringCallback: Choreographer.FrameCallback? = null
    private var previewChaseCallback: Choreographer.FrameCallback? = null
    private var previewTargetCx = 0f
    private var previewLensVelocityPx = 0f
    private val previewSpringOut = FloatArray(2)

    private fun setupGlassPreview() {
        glassPreviewCanvas.tag = ThemeAccent.TAG_SKIP
        glassPreviewCanvas.background = glassPreview
        glassPreviewCanvas.isClickable = true
        glassPreviewCanvas.isFocusable = true
        glassPreviewCanvas.contentDescription = "玻璃效果预览，可左右拖动透镜"
        glassPreviewCanvas.setOnTouchListener { view, event ->
            handlePreviewTouch(view, event)
        }
    }

    /**
     * 预览 Lens 拖动（V7.4）：按下只更新追赶目标，透镜从当前位置
     * 弹簧连续滑向手指（抓取偏移保留、两端橡皮筋），不瞬移；
     * 速度形变以透镜实际速度为准，松手按手指位置+惯性投影吸附。
     * 父级 ScrollView 不拦截横向拖动。
     */
    private fun handlePreviewTouch(view: View, event: MotionEvent): Boolean {
        if (destroyed) return false
        val w = view.width.toFloat()
        if (w <= 0f) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                cancelPreviewSpring()
                springPreviewCallback?.let {
                    Choreographer.getInstance().removeFrameCallback(it)
                }
                springPreviewCallback = null
                glassPreview.springOffsetDp = 0f
                previewDragging = true
                view.parent?.requestDisallowInterceptTouchEvent(true)
                val cx = glassPreview.lensCenterPx(w)
                // 抓在 Lens 上保留偏移；点轨道空白处只设目标，透镜弹簧追赶。
                previewGrabOffsetPx = if (kotlin.math.abs(event.x - cx) <=
                    glassPreview.lensWidthPx(w) / 2f) cx - event.x else 0f
                previewVelocityPx = 0f
                previewLensVelocityPx = 0f
                previewLastX = event.x
                previewLastMs = event.eventTime
                previewTargetCx = previewRubberCenter(
                    event.x + previewGrabOffsetPx, w)
                startPreviewChase(w)
                if (AppSettings.current.hapticsEnabled) {
                    view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (!previewDragging) return false
                val dt = ((event.eventTime - previewLastMs) / 1000f)
                    .coerceIn(0.001f, 0.1f)
                val v = ((event.x - previewLastX) / dt)
                    .coerceIn(-3500f, 3500f)
                previewVelocityPx = previewVelocityPx * 0.6f + v * 0.4f
                previewLastX = event.x
                previewLastMs = event.eventTime
                // MOVE 只更新目标；追赶帧连续移动透镜并更新速度形变。
                previewTargetCx = previewRubberCenter(
                    event.x + previewGrabOffsetPx, w)
                startPreviewChase(w)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (!previewDragging) return false
                previewDragging = false
                view.parent?.requestDisallowInterceptTouchEvent(false)
                cancelPreviewChase()
                startPreviewSpring(w)
            }
            else -> return false
        }
        view.invalidate()
        return true
    }

    private fun previewRubberCenter(centerPx: Float, w: Float): Float =
        LiquidGlassMath.rubberBand(
            centerPx, glassPreview.minCenterPx(w), glassPreview.maxCenterPx(w))

    /** 预览追赶帧：与底部栏同为相对速度阻尼弹簧，连续趋向手指目标。 */
    private fun startPreviewChase(w: Float) {
        if (previewChaseCallback != null) return
        var lastNanos = 0L
        lateinit var callback: Choreographer.FrameCallback
        callback = Choreographer.FrameCallback { frameNanos ->
            if (destroyed || !previewDragging) {
                previewChaseCallback = null
                return@FrameCallback
            }
            val dt = if (lastNanos == 0L) 1f / 60f else
                ((frameNanos - lastNanos) / 1_000_000_000f)
                    .coerceIn(0.001f, 0.05f)
            lastNanos = frameNanos
            val settings = AppSettings.current
            val stiffness = maxOf(settings.glassSpringStiffness, 720f)
            val damping = LiquidGlassMath.dampingCoefficient(
                stiffness, maxOf(settings.glassSpringDamping, 0.90f))
            var x = glassPreview.lensCenterPx(w)
            val subDt = dt / 2f
            repeat(2) {
                val accel = stiffness * (previewTargetCx - x) +
                    damping * (previewVelocityPx - previewLensVelocityPx)
                previewLensVelocityPx = (previewLensVelocityPx + accel * subDt)
                    .coerceIn(-4200f, 4200f)
                x += previewLensVelocityPx * subDt
            }
            val minCx = glassPreview.minCenterPx(w)
            val maxCx = glassPreview.maxCenterPx(w)
            val clamped = x.coerceIn(minCx - w * 0.08f, maxCx + w * 0.08f)
            if (clamped != x &&
                ((clamped < x && previewLensVelocityPx > 0f) ||
                    (clamped > x && previewLensVelocityPx < 0f))) {
                previewLensVelocityPx = 0f
            }
            x = clamped
            glassPreview.lensFraction = glassPreview.centerToFraction(x, w)
            glassPreview.stretch = 1f +
                (kotlin.math.abs(previewLensVelocityPx) /
                    w.coerceAtLeast(1f)).coerceIn(0f, 0.22f)
            glassPreview.pressScale += (1.14f - glassPreview.pressScale) *
                (1f - kotlin.math.exp(-18f * dt))
            previewVelocityPx *= kotlin.math.exp(-7f * dt)
            glassPreviewCanvas.invalidate()
            Choreographer.getInstance().postFrameCallback(callback)
        }
        previewChaseCallback = callback
        Choreographer.getInstance().postFrameCallback(callback)
    }

    private fun cancelPreviewChase() {
        previewChaseCallback?.let {
            Choreographer.getInstance().removeFrameCallback(it)
        }
        previewChaseCallback = null
    }

    /** 松手弹簧吸附：目标=位置+速度投影最近的六段中心，参数读设置。 */
    private fun startPreviewSpring(w: Float) {
        cancelPreviewSpring()
        val settings = AppSettings.current
        val minCx = glassPreview.minCenterPx(w)
        val maxCx = glassPreview.maxCenterPx(w)
        val span = (maxCx - minCx).coerceAtLeast(1f)
        val projected = previewTargetCx + previewVelocityPx *
            LiquidGlassMath.inertiaProjectionSec(settings.glassInertia)
        val segFloat = ((projected - minCx) / span * 5f).coerceIn(0f, 5f)
        val targetCx = minCx + (segFloat.roundToInt() / 5f) * span
        var x = glassPreview.lensCenterPx(w)
        var velocity = LiquidGlassMath.inertiaVelocity(
            previewLensVelocityPx, settings.glassInertia)
        var stretch = glassPreview.stretch
        var stretchVelocity = 0f
        var press = glassPreview.pressScale
        var pressVelocity = 0f
        var lastNanos = 0L
        lateinit var callback: Choreographer.FrameCallback
        callback = Choreographer.FrameCallback { frameNanos ->
            if (destroyed) return@FrameCallback
            val dt = if (lastNanos == 0L) 1f / 60f else
                ((frameNanos - lastNanos) / 1_000_000_000f).coerceIn(0.001f, 0.05f)
            lastNanos = frameNanos
            LiquidGlassMath.springStep(
                x, velocity, targetCx,
                settings.glassSpringStiffness,
                LiquidGlassMath.inertiaDampingRatio(
                    settings.glassSpringDamping, settings.glassInertia),
                dt, previewSpringOut
            )
            x = previewSpringOut[0]; velocity = previewSpringOut[1]
            LiquidGlassMath.springStep(
                stretch, stretchVelocity, 1f,
                settings.glassSpringStiffness,
                LiquidGlassMath.inertiaDampingRatio(
                    settings.glassSpringDamping, settings.glassInertia),
                dt, previewSpringOut
            )
            stretch = previewSpringOut[0]; stretchVelocity = previewSpringOut[1]
            LiquidGlassMath.springStep(
                press, pressVelocity, 1f, 350f, 0.55f, dt, previewSpringOut
            )
            press = previewSpringOut[0]; pressVelocity = previewSpringOut[1]
            glassPreview.lensFraction = glassPreview.centerToFraction(
                x.coerceIn(minCx - span * 0.1f, maxCx + span * 0.1f), w)
            glassPreview.stretch = stretch
            glassPreview.pressScale = press
            glassPreviewCanvas.invalidate()
            val settled = kotlin.math.abs(x - targetCx) < 0.5f &&
                kotlin.math.abs(velocity) < 8f &&
                kotlin.math.abs(stretch - 1f) < 0.002f &&
                kotlin.math.abs(press - 1f) < 0.002f
            if (settled) {
                glassPreview.lensFraction =
                    glassPreview.centerToFraction(targetCx, w)
                glassPreview.stretch = 1f
                glassPreview.pressScale = 1f
                glassPreviewCanvas.invalidate()
                previewSpringCallback = null
            } else {
                Choreographer.getInstance().postFrameCallback(callback)
            }
        }
        previewSpringCallback = callback
        Choreographer.getInstance().postFrameCallback(callback)
    }

    private fun cancelPreviewSpring() {
        cancelPreviewChase()
        previewSpringCallback?.let {
            Choreographer.getInstance().removeFrameCallback(it)
        }
        previewSpringCallback = null
    }

    /** 本机实际生效档位：完整需 API 33+ 真折射，低版本自动/完整都降简化。 */
    private fun effectiveGlassMode(settings: Settings): Int = when (settings.glassMode) {
        3 -> 3
        2 -> 2
        else -> if (Build.VERSION.SDK_INT >= 33) 1 else 2
    }

    private fun glassModeName(mode: Int): String = when (mode) {
        1 -> "完整"
        2 -> "简化"
        3 -> "关闭"
        else -> "自动"
    }

    private fun refreshGlassPreview(settings: Settings) {
        val effective = effectiveGlassMode(settings)
        glassPreview.update(settings, settings.accentColor, effective)
        glassPreviewCanvas.invalidate()
        val androidVer = Build.VERSION.RELEASE ?: Build.VERSION.SDK_INT.toString()
        tvGlassPreviewMode.text = if (settings.glassMode == effective) {
            glassModeName(effective)
        } else {
            "${glassModeName(settings.glassMode)}→${glassModeName(effective)}"
        }
        tvGlassModeValue.text = tvGlassPreviewMode.text
        tvGlassModeDesc.text = when (settings.glassMode) {
            1 -> if (effective == 1) {
                "真折射＋色散＋高光边（本机 Android $androidVer，支持）"
            } else {
                "真折射需 Android 13（API 33）+，本机 Android $androidVer 实际降为简化"
            }
            2 -> "半透明＋高光边，无折射，省电"
            3 -> "88% 不透明纯色兜底，无玻璃效果"
            else -> if (effective == 1) {
                "按系统自动选：本机 Android $androidVer 用完整"
            } else {
                "按系统自动选：本机 Android $androidVer 低于 13，用简化"
            }
        }
        tvGlassPreviewMeta.text = "" // V8.3 参数说明已去掉，档位保留在标题行
    }

    /**
     * 拖弹簧刚度/阻尼时让预览透镜做一次阻尼振荡示意（解析解，时间放慢
     * 便于看清；仅预览动画，不拨动真滑块）。新拖动打断旧动画。
     */
    private fun playSpringPreview() {
        springPreviewCallback?.let { Choreographer.getInstance().removeFrameCallback(it) }
        val settings = AppSettings.current
        val omega = kotlin.math.sqrt(settings.glassSpringStiffness.toDouble())
        val zeta = settings.glassSpringDamping.toDouble()
        val startMs = SystemClock.uptimeMillis()
        lateinit var callback: Choreographer.FrameCallback
        callback = Choreographer.FrameCallback {
            if (destroyed) return@FrameCallback
            // 时间放慢 2.5 倍示意；振幅 14dp。
            val t = (SystemClock.uptimeMillis() - startMs) / 1000.0 / 2.5
            val decay = kotlin.math.exp(-zeta * omega * t)
            glassPreview.springOffsetDp = if (decay < 0.01) {
                0f
            } else {
                (14.0 * decay * kotlin.math.cos(
                    omega * kotlin.math.sqrt(1.0 - zeta * zeta) * t
                )).toFloat()
            }
            glassPreviewCanvas.invalidate()
            if (decay >= 0.01) {
                Choreographer.getInstance().postFrameCallback(callback)
            } else {
                springPreviewCallback = null
            }
        }
        springPreviewCallback = callback
        Choreographer.getInstance().postFrameCallback(callback)
    }

    // ------------------------------------------------------------------
    // 滑杆 / 开关 / 分段选择
    // ------------------------------------------------------------------

    private fun bindSlider(
        seekId: Int,
        valueId: Int,
        toProgress: (Settings) -> Int,
        format: (Settings) -> String,
        apply: (Int) -> Unit
    ) {
        val seek = root.findViewById<SeekBar>(seekId)
        val label = root.findViewById<TextView>(valueId)
        sliderBindings += SliderBinding(seek, label, toProgress, format)
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser || refreshing || destroyed) return
                apply(progress)
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })
    }

    private fun setupSliders() {
        // 玻璃效果（步进与 XML max 对应，拖动即写 AppSettings 并发流回填）
        bindSlider(
            R.id.seekGlassRefraction, R.id.tvGlassRefractionValue,
            toProgress = { (it.glassRefractionDp * 2).roundToInt() },
            format = { String.format(Locale.US, "%.1fdp", it.glassRefractionDp) }
        ) { p -> AppSettings.update { it.copy(glassRefractionDp = p / 2f) } }
        bindSlider(
            R.id.seekGlassEdgeBand, R.id.tvGlassEdgeBandValue,
            toProgress = { it.glassEdgeBandDp.roundToInt() - 6 },
            format = { "${it.glassEdgeBandDp.roundToInt()}dp" }
        ) { p -> AppSettings.update { it.copy(glassEdgeBandDp = (p + 6).toFloat()) } }
        bindSlider(
            R.id.seekGlassBlur, R.id.tvGlassBlurValue,
            toProgress = { (it.glassBlurDp * 2).roundToInt() },
            format = { String.format(Locale.US, "%.1fdp", it.glassBlurDp) }
        ) { p -> AppSettings.update { it.copy(glassBlurDp = p / 2f) } }
        bindSlider(
            R.id.seekGlassDispersion, R.id.tvGlassDispersionValue,
            toProgress = { (it.glassDispersionDp / 0.05f).roundToInt() },
            format = { String.format(Locale.US, "%.2fdp", it.glassDispersionDp) }
        ) { p -> AppSettings.update { it.copy(glassDispersionDp = p * 0.05f) } }
        bindSlider(
            R.id.seekGlassTint, R.id.tvGlassTintValue,
            toProgress = { (it.glassTintOpacity * 100).roundToInt() },
            format = { "${(it.glassTintOpacity * 100).roundToInt()}%" }
        ) { p -> AppSettings.update { it.copy(glassTintOpacity = p / 100f) } }
        bindSlider(
            R.id.seekGlassRim, R.id.tvGlassRimValue,
            toProgress = { (it.glassRimStrength * 10).roundToInt() },
            format = { String.format(Locale.US, "%.1f×", it.glassRimStrength) }
        ) { p -> AppSettings.update { it.copy(glassRimStrength = p / 10f) } }
        bindSlider(
            R.id.seekGlassMagnify, R.id.tvGlassMagnifyValue,
            toProgress = { ((it.glassMagnify - 1f) * 100).roundToInt() },
            format = { String.format(Locale.US, "%.2f×", it.glassMagnify) }
        ) { p -> AppSettings.update { it.copy(glassMagnify = 1f + p / 100f) } }
        bindSlider(
            R.id.seekGlassStiffness, R.id.tvGlassStiffnessValue,
            toProgress = { ((it.glassSpringStiffness - 120f) / 10f).roundToInt() },
            format = { "${it.glassSpringStiffness.roundToInt()}" }
        ) { p ->
            AppSettings.update { it.copy(glassSpringStiffness = 120f + p * 10f) }
            playSpringPreview()
        }
        bindSlider(
            R.id.seekGlassDamping, R.id.tvGlassDampingValue,
            toProgress = { ((it.glassSpringDamping - 0.35f) * 100).roundToInt() },
            format = { String.format(Locale.US, "%.2f", it.glassSpringDamping) }
        ) { p ->
            AppSettings.update { it.copy(glassSpringDamping = 0.35f + p / 100f) }
            playSpringPreview()
        }
        bindSlider(
            R.id.seekGlassInertia, R.id.tvGlassInertiaValue,
            toProgress = { (it.glassInertia * 100).roundToInt() },
            format = { "${(it.glassInertia * 100).roundToInt()}%" }
        ) { p -> AppSettings.update { it.copy(glassInertia = p / 100f) } }
        bindSlider(
            R.id.seekGlassLensSize, R.id.tvGlassLensSizeValue,
            toProgress = { ((it.glassLensSize - 0.70f) * 100).roundToInt() },
            format = { "${(it.glassLensSize * 100).roundToInt()}%" }
        ) { p -> AppSettings.update { it.copy(glassLensSize = 0.70f + p / 100f) } }
        bindSlider(
            R.id.seekGlassLensCorner, R.id.tvGlassLensCornerValue,
            toProgress = { ((it.glassLensCorner - 0.10f) * 100).roundToInt() },
            format = { "${(it.glassLensCorner * 100).roundToInt()}%" }
        ) { p -> AppSettings.update { it.copy(glassLensCorner = 0.10f + p / 100f) } }
        // 悬浮窗外观
        bindSlider(
            R.id.seekBallSize, R.id.tvBallSizeValue,
            toProgress = { it.ballSizeDp - 40 },
            format = { "${it.ballSizeDp}dp" }
        ) { p -> AppSettings.update { it.copy(ballSizeDp = p + 40) } }
        bindSlider(
            R.id.seekPanelWidth, R.id.tvPanelWidthValue,
            toProgress = { (it.panelWidthFraction * 100).roundToInt() - 65 },
            format = { "${(it.panelWidthFraction * 100).roundToInt()}%" }
        ) { p -> AppSettings.update { it.copy(panelWidthFraction = (p + 65) / 100f) } }
        bindSlider(
            R.id.seekPanelFont, R.id.tvPanelFontValue,
            toProgress = { (it.panelFontScale * 100).roundToInt() - 85 },
            format = { "${(it.panelFontScale * 100).roundToInt()}%" }
        ) { p -> AppSettings.update { it.copy(panelFontScale = (p + 85) / 100f) } }
        bindSlider(
            R.id.seekCapsuleHeight, R.id.tvCapsuleHeightValue,
            toProgress = { it.capsuleHeightDp - 44 },
            format = { "${it.capsuleHeightDp}dp" }
        ) { p -> AppSettings.update { it.copy(capsuleHeightDp = p + 44) } }
        bindSlider(
            R.id.seekPanelCorner, R.id.tvPanelCornerValue,
            toProgress = { it.panelCornerDp - 8 },
            format = { "${it.panelCornerDp}dp" }
        ) { p -> AppSettings.update { it.copy(panelCornerDp = p + 8) } }
        bindSlider(
            R.id.seekPanelOpacity, R.id.tvPanelOpacityValue,
            toProgress = { (it.panelOpacity * 100).roundToInt() - 60 },
            format = { "${(it.panelOpacity * 100).roundToInt()}%" }
        ) { p -> AppSettings.update { it.copy(panelOpacity = (p + 60) / 100f) } }
        // 朗读与识别
        bindSlider(
            R.id.seekSpeechRate, R.id.tvSpeechRateValue,
            toProgress = { ((it.speechRate - 0.5f) / 0.05f).roundToInt() },
            format = { String.format(Locale.US, "%.2f×", it.speechRate) }
        ) { p -> AppSettings.update { it.copy(speechRate = 0.5f + p * 0.05f) } }
        bindSlider(
            R.id.seekSpeechPitch, R.id.tvSpeechPitchValue,
            toProgress = { ((it.speechPitch - 0.5f) / 0.05f).roundToInt() },
            format = { String.format(Locale.US, "%.2f×", it.speechPitch) }
        ) { p -> AppSettings.update { it.copy(speechPitch = 0.5f + p * 0.05f) } }
        bindSlider(
            R.id.seekOcrInterval, R.id.tvOcrIntervalValue,
            toProgress = { (it.ocrIntervalMs - 800) / 100 },
            format = { String.format(Locale.US, "%.1f 秒", it.ocrIntervalMs / 1000f) }
        ) { p -> AppSettings.update { it.copy(ocrIntervalMs = 800 + p * 100) } }
    }

    private fun bindSwitch(
        switchId: Int,
        get: (Settings) -> Boolean,
        set: (Boolean) -> Unit
    ) {
        val switch = root.findViewById<SwitchCompat>(switchId)
        switchBindings += SwitchBinding(switch, get)
        switch.setOnCheckedChangeListener { view, checked ->
            if (refreshing || destroyed) return@setOnCheckedChangeListener
            // 先落设置再震：震动开关开的那一下震、关的那一下不震。
            set(checked)
            haptic(view)
        }
    }

    private fun setupSwitches() {
        bindSwitch(R.id.switchOverlayFollow, { it.overlayFollowApp }) { checked ->
            AppSettings.update { it.copy(overlayFollowApp = checked) }
        }
        bindSwitch(R.id.switchAutoRead, { it.autoRead }) { checked ->
            AppSettings.update { it.copy(autoRead = checked) }
        }
        bindSwitch(R.id.switchHaptics, { it.hapticsEnabled }) { checked ->
            AppSettings.update { it.copy(hapticsEnabled = checked) }
        }
        bindSwitch(R.id.switchAutoExpand, { it.autoExpandPanel }) { checked ->
            AppSettings.update { it.copy(autoExpandPanel = checked) }
        }
        bindSwitch(R.id.switchDefaultMemory, { it.defaultMemoryMode }) { checked ->
            AppSettings.update { it.copy(defaultMemoryMode = checked) }
        }
        bindSwitch(R.id.switchKeepScreenOn, { it.keepScreenOn }) { checked ->
            AppSettings.update { it.copy(keepScreenOn = checked) }
        }
        // OCR 调试：与 AI设置页同一数据源，不进 AppSettings。
        switchOcrDebug.setOnCheckedChangeListener { view, checked ->
            if (refreshing || destroyed) return@setOnCheckedChangeListener
            haptic(view)
            setOcrDebug(checked)
        }
    }

    private fun setOcrDebug(checked: Boolean) {
        AppState.ocrDebugEnabled.value = checked
        activity.getSharedPreferences("debug", Context.MODE_PRIVATE).edit()
            .putBoolean("ocr_debug", checked).apply()
        if (!checked) {
            AppState.ocrDebugBitmap?.recycle()
            AppState.ocrDebugBitmap = null
        }
    }

    private fun syncOcrDebugSwitch() {
        refreshing = true
        switchOcrDebug.isChecked = AppState.ocrDebugEnabled.value
        refreshing = false
    }

    private fun bindChips(
        chipIds: List<Int>,
        get: (Settings) -> Int,
        set: (Int) -> Unit
    ) {
        val chips = chipIds.map { root.findViewById<TextView>(it) }
        chipBindings += ChipBinding(chips, get)
        chips.forEachIndexed { index, chip ->
            chip.setOnClickListener { view ->
                if (destroyed) return@setOnClickListener
                haptic(view)
                set(index)
            }
        }
    }

    private fun setupChips() {
        bindChips(
            listOf(
                R.id.chipGlassModeAuto, R.id.chipGlassModeFull,
                R.id.chipGlassModeSimple, R.id.chipGlassModeOff
            ),
            get = { it.glassMode }
        ) { index -> AppSettings.update { it.copy(glassMode = index) } }
        bindChips(
            listOf(R.id.chipLayoutSingle, R.id.chipLayoutTwoRows, R.id.chipLayoutCompact),
            get = { it.buttonLayout }
        ) { index -> AppSettings.update { it.copy(buttonLayout = index) } }
        bindChips(
            listOf(R.id.chipOrderEnFirst, R.id.chipOrderZhFirst),
            get = { it.textOrder }
        ) { index -> AppSettings.update { it.copy(textOrder = index) } }
    }

    // ------------------------------------------------------------------
    // 按钮 / 关于
    // ------------------------------------------------------------------

    private fun setupButtons() {
        root.findViewById<Button>(R.id.btnResetAccent).apply {
            applyPressFeedback(cornerRadiusDp = 14f)
            setOnClickListener {
                haptic(it)
                applyAccent(Settings.DEFAULT_ACCENT)
                toast("已恢复默认黄铜")
            }
        }
        root.findViewById<Button>(R.id.btnResetGlass).apply {
            applyPressFeedback(cornerRadiusDp = 14f)
            setOnClickListener {
                haptic(it)
                AppSettings.resetGlass()
                // 已是默认时 update 不发流，显式回填保证本分区控件刷新。
                refresh(AppSettings.current)
                toast("玻璃效果已恢复默认")
            }
        }
        root.findViewById<Button>(R.id.btnResetOverlay).apply {
            applyPressFeedback(cornerRadiusDp = 14f)
            setOnClickListener {
                haptic(it)
                AppSettings.resetOverlay()
                toast("悬浮窗外观已恢复默认")
            }
        }
        root.findViewById<Button>(R.id.btnSettingsOcrDebug).apply {
            applyPressFeedback(cornerRadiusDp = 14f)
            setOnClickListener {
                activity.startActivity(Intent(activity, OcrDebugActivity::class.java))
            }
        }
        root.findViewById<Button>(R.id.btnResetAll).apply {
            applyPressFeedback(cornerRadiusDp = 14f)
            setOnClickListener { confirmResetAll() }
        }
        // 预览控件仅预览：不可拨动、不存设置（吞触摸保原色，不用 disabled
        // 以免系统置灰掩盖主题色效果），无障碍亦标注仅预览。
        listOf(R.id.btnThemePreview, R.id.switchThemePreview, R.id.seekThemePreview)
            .forEach { id ->
                root.findViewById<View>(id).apply {
                    isClickable = false
                    isFocusable = false
                    contentDescription = "仅预览"
                    setOnTouchListener { _, _ -> true }
                }
            }
    }

    private fun confirmResetAll() {
        val dialog = AlertDialog.Builder(activity)
            .setTitle("恢复全部默认")
            .setMessage("主题色、玻璃效果、悬浮窗外观、朗读与识别设置都会恢复默认，记忆库与 AI 配置不受影响。确定恢复？")
            .setNegativeButton("取消", null)
            .setPositiveButton("恢复") { _, _ ->
                AppSettings.resetAll()
                setOcrDebug(false)
                syncOcrDebugSwitch()
                onAccentChanged(Settings.DEFAULT_ACCENT)
                toast("已恢复全部默认")
            }
            .show()
        dialog.window?.decorView?.let {
            ThemeAccent.applyToTree(it, AppSettings.current.accentColor)
        }
        dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            ?.setTextColor(ContextCompat.getColor(activity, R.color.danger))
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE)
            ?.setTextColor(ContextCompat.getColor(activity, R.color.text_2))
    }

    private fun setupVersion() {
        val tv = root.findViewById<TextView>(R.id.tvSettingsVersion)
        val version = runCatching {
            @Suppress("DEPRECATION")
            activity.packageManager.getPackageInfo(activity.packageName, 0).versionName
        }.getOrNull()
        tv.text = version?.takeIf { it.isNotBlank() } ?: "—"
    }

    // ------------------------------------------------------------------
    // 回填 UI
    // ------------------------------------------------------------------

    private fun refresh(settings: Settings) {
        refreshing = true
        try {
            for (binding in sliderBindings) {
                val progress = binding.toProgress(settings)
                    .coerceIn(0, binding.seek.max)
                if (binding.seek.progress != progress) binding.seek.progress = progress
                binding.valueLabel.text = binding.format(settings)
            }
            for (binding in switchBindings) {
                val checked = binding.get(settings)
                if (binding.switch.isChecked != checked) binding.switch.isChecked = checked
            }
            for (binding in chipBindings) {
                refreshChips(binding.chips, binding.get(settings))
            }
            refreshDots(accentDots, settings.accentColor, enabled = true)
            refreshDots(
                overlayDots,
                settings.overlayAccentColor,
                enabled = !settings.overlayFollowApp
            )
            llOverlayPresets.alpha = if (settings.overlayFollowApp) 0.35f else 1f
            refreshSchemeRows(settings)
            // 色值输入框回填当前色（正在编辑时不打扰）；跟随时悬浮窗色值禁用。
            if (!etAccentHex.hasFocus()) {
                val text = hexText(settings.accentColor)
                if (etAccentHex.text.toString() != text) etAccentHex.setText(text)
            }
            if (!etOverlayHex.hasFocus()) {
                val text = hexText(settings.overlayAccentColor)
                if (etOverlayHex.text.toString() != text) etOverlayHex.setText(text)
            }
            etOverlayHex.isEnabled = !settings.overlayFollowApp
            etOverlayHex.alpha = if (settings.overlayFollowApp) 0.35f else 1f
            btnApplyOverlayHex.isEnabled = !settings.overlayFollowApp
            btnApplyOverlayHex.alpha = if (settings.overlayFollowApp) 0.35f else 1f
            refreshPreview(settings)
            // 色相滑杆与十六进制标签跟随当前强调色（含预设色）。
            val hsv = FloatArray(3)
            Color.colorToHSV(settings.accentColor, hsv)
            val hue = hsv[0].toInt().coerceIn(0, 360)
            if (seekAccentHue.progress != hue) seekAccentHue.progress = hue
            updateHueThumb(settings.accentColor)
            tvAccentHex.text = String.format(
                Locale.US, "#%06X", settings.accentColor and 0x00FFFFFF
            )
        } finally {
            refreshing = false
        }
    }

    private fun refreshDots(dots: List<PresetDot>, selectedColor: Int, enabled: Boolean) {
        val density = activity.resources.displayMetrics.density
        for (dot in dots) {
            val selected = dot.presetColor == selectedColor
            (dot.ring.background as? GradientDrawable)?.setStroke(
                (2f * density).toInt().coerceAtLeast(1),
                if (selected) selectedColor
                else ContextCompat.getColor(activity, R.color.outline_strong)
            )
            dot.container.isSelected = selected
            dot.container.isEnabled = enabled
            dot.container.contentDescription =
                if (selected) "${dot.presetName}，已选中" else dot.presetName
        }
    }

    private fun refreshChips(chips: List<TextView>, selectedIndex: Int) {
        chips.forEachIndexed { index, chip ->
            val selected = index == selectedIndex
            chip.setBackgroundResource(
                if (selected) R.drawable.bg_accent_soft else R.drawable.bg_chip
            )
            if (selected) {
                // 新换上的资源底是默认黄铜，立即按当前主题色修正。
                ThemeAccent.applyToTree(chip, AppSettings.current.accentColor)
            }
            chip.setTextColor(
                if (selected) ThemeAccent.current.accent
                else ContextCompat.getColor(activity, R.color.text_2)
            )
            chip.isSelected = selected
        }
    }

    private fun haptic(view: View) {
        if (AppSettings.current.hapticsEnabled) {
            view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
        }
    }

    private fun toast(message: String) {
        Toast.makeText(activity, message, Toast.LENGTH_SHORT).show()
    }

    /**
     * 顶部玻璃胶囊预览绘制（参数示意，非真实背景折射）：彩色条纹底上
     * 一条胶囊轨道 + 透镜滑块。完整档条纹在边缘带内按折射量错位、
     * 中心按放大倍率缩放、红蓝边按色散错开、模糊用多重低透明叠绘
     * 示意；简化档条纹不弯折；关闭档 88% 不透明纯色盖住条纹。
     */
    private class GlassPreviewDrawable(private val density: Float) : Drawable() {

        private var settings: Settings = Settings.DEFAULT
        private var accent: Int = Settings.DEFAULT_ACCENT
        private var effectiveMode: Int = 1
        var springOffsetDp: Float = 0f
        /** V7.1 Lens 中心位置 0..1（轨道可用行程内），可拖动。 */
        var lensFraction: Float = 0.34f
        /** 速度形变横向拉伸（纵向体积守恒）。 */
        var stretch: Float = 1f
        /** 按下抬起放大。 */
        var pressScale: Float = 1f

        fun lensWidthPx(w: Float): Float =
            (w - dp(24f)) * 0.42f * settings.glassLensSize.coerceIn(0.70f, 1.80f)
        fun minCenterPx(w: Float): Float = dp(12f) + lensWidthPx(w) / 2f
        fun maxCenterPx(w: Float): Float = w - dp(12f) - lensWidthPx(w) / 2f
        fun lensCenterPx(w: Float): Float =
            minCenterPx(w) + lensFraction.coerceIn(0f, 1f) *
                (maxCenterPx(w) - minCenterPx(w))
        fun centerToFraction(cx: Float, w: Float): Float {
            val span = (maxCenterPx(w) - minCenterPx(w)).coerceAtLeast(1f)
            return ((cx - minCenterPx(w)) / span).coerceIn(-0.1f, 1.1f)
        }

        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val path = Path()
        private val rect = RectF()
        private val lens = RectF()

        fun update(settings: Settings, accent: Int, effectiveMode: Int) {
            this.settings = settings
            this.accent = accent
            this.effectiveMode = effectiveMode
        }

        private fun dp(v: Float): Float = v * density

        override fun draw(canvas: Canvas) {
            val b = bounds
            if (b.width() <= 0 || b.height() <= 0) return
            val w = b.width().toFloat()
            val h = b.height().toFloat()
            // 底：墨蓝渐变 + 条纹（条纹是看折射错位的参照）
            paint.shader = LinearGradient(
                0f, 0f, 0f, h,
                intArrayOf(0xFF1A2238.toInt(), 0xFF0B1020.toInt()),
                null, Shader.TileMode.CLAMP
            )
            rect.set(0f, 0f, w, h)
            canvas.drawRoundRect(rect, dp(16f), dp(16f), paint)
            paint.shader = null
            canvas.save()
            path.reset()
            path.addRoundRect(rect, dp(16f), dp(16f), Path.Direction.CW)
            canvas.clipPath(path)
            drawStripes(canvas, w, h, offsetX = 0f, alphaScale = 1f, scaleAboutX = -1f)

            // 胶囊轨道 + 透镜几何
            val trackH = minOf(dp(46f), h * 0.72f)
            val trackTop = (h - trackH) / 2f
            rect.set(dp(12f), trackTop, w - dp(12f), trackTop + trackH)
            val sizeScale = settings.glassLensSize.coerceIn(0.70f, 1.80f)
            val lensW = rect.width() * 0.42f * stretch * pressScale * sizeScale
            // V8.3 预览透镜可超出轨道高（上限为画布高，溢出可见）
            val lensH = (dp(40f) * settings.glassMagnify *
                pressScale / stretch.coerceAtLeast(0.5f) * sizeScale).coerceAtMost(h * 0.98f)
            val lensCx = lensCenterPx(w) + dp(springOffsetDp)
            lens.set(
                lensCx - lensW / 2f, h / 2f - lensH / 2f,
                lensCx + lensW / 2f, h / 2f + lensH / 2f
            )
            val trackRadius = trackH / 2f
            val lensRadius = com.example.englishoverlay.common.LiquidGlassMath
                .lensCornerRadius(lensW, lensH, settings.glassLensCorner)

            when (effectiveMode) {
                3 -> {
                    // 关闭：88% 不透明纯色，条纹基本被盖住，无高光边
                    paint.style = Paint.Style.FILL
                    paint.color = Color.argb(224, 0x15, 0x1C, 0x30)
                    canvas.drawRoundRect(rect, trackRadius, trackRadius, paint)
                    paint.color = Color.argb(224, 0x1A, 0x22, 0x38)
                    canvas.drawRoundRect(lens, lensRadius, lensRadius, paint)
                    paint.style = Paint.Style.STROKE
                    paint.strokeWidth = dp(1f)
                    paint.color = 0xFF3A4668.toInt()
                    canvas.drawRoundRect(rect, trackRadius, trackRadius, paint)
                    canvas.drawRoundRect(lens, lensRadius, lensRadius, paint)
                }
                2 -> {
                    // 简化：半透明色调 + 高光边，条纹原样透出、不弯折
                    paint.style = Paint.Style.FILL
                    paint.color = Color.argb(
                        ((0.16f + settings.glassTintOpacity) * 255).roundToInt()
                            .coerceIn(0, 255),
                        255, 255, 255
                    )
                    canvas.drawRoundRect(rect, trackRadius, trackRadius, paint)
                    paint.color = Color.argb(
                        ((0.22f + settings.glassTintOpacity) * 255).roundToInt()
                            .coerceIn(0, 255),
                        255, 255, 255
                    )
                    canvas.drawRoundRect(lens, lensRadius, lensRadius, paint)
                    drawRim(canvas, rect, trackRadius, 0.55f)
                    drawRim(canvas, lens, lensRadius, 1f)
                    drawTopHighlight(canvas, lens, lensRadius)
                }
                else -> {
                    // 完整：轨道轻色调；透镜内条纹中心放大、边缘带错位折射
                    paint.style = Paint.Style.FILL
                    paint.color = Color.argb(
                        ((0.10f + settings.glassTintOpacity) * 255).roundToInt()
                            .coerceIn(0, 255),
                        255, 255, 255
                    )
                    canvas.drawRoundRect(rect, trackRadius, trackRadius, paint)
                    canvas.save()
                    path.reset()
                    path.addRoundRect(lens, lensRadius, lensRadius, Path.Direction.CW)
                    canvas.clipPath(path)
                    // 模糊示意：条纹多重错位低透明叠绘，量随模糊强度
                    val blurPx = dp(settings.glassBlurDp) * 0.35f
                    if (blurPx > 0.5f) {
                        drawStripes(canvas, w, h, -blurPx, 0.35f, lensCx)
                        drawStripes(canvas, w, h, blurPx, 0.35f, lensCx)
                    }
                    drawStripes(canvas, w, h, 0f, 0.9f, lensCx)
                    // 边缘带折射：左右带内条纹向内错位，量随折射强度
                    val band = dp(settings.glassEdgeBandDp)
                        .coerceAtMost(lens.width() / 2f)
                    val shift = dp(settings.glassRefractionDp) * 0.7f
                    if (shift > 0.5f && band > 1f) {
                        canvas.save()
                        canvas.clipRect(lens.left, lens.top, lens.left + band, lens.bottom)
                        drawStripes(canvas, w, h, shift, 1f, -1f)
                        canvas.restore()
                        canvas.save()
                        canvas.clipRect(lens.right - band, lens.top, lens.right, lens.bottom)
                        drawStripes(canvas, w, h, -shift, 1f, -1f)
                        canvas.restore()
                    }
                    // 色调叠白
                    paint.style = Paint.Style.FILL
                    paint.color = Color.argb(
                        (settings.glassTintOpacity * 255).roundToInt().coerceIn(0, 255),
                        255, 255, 255
                    )
                    canvas.drawRect(lens, paint)
                    canvas.restore()
                    // 色散：红蓝边按色散量左右错开（放大示意倍率便于看清）
                    val disp = dp(settings.glassDispersionDp) * 4f
                    if (disp > 0.3f) {
                        paint.style = Paint.Style.STROKE
                        paint.strokeWidth = dp(1.2f)
                        paint.color = Color.argb(160, 255, 90, 90)
                        rect.set(lens.left - disp, lens.top, lens.right - disp, lens.bottom)
                        canvas.drawRoundRect(rect, lensRadius, lensRadius, paint)
                        paint.color = Color.argb(160, 90, 140, 255)
                        rect.set(lens.left + disp, lens.top, lens.right + disp, lens.bottom)
                        canvas.drawRoundRect(rect, lensRadius, lensRadius, paint)
                    }
                    drawRim(canvas, lens, lensRadius, 1f)
                    drawTopHighlight(canvas, lens, lensRadius)
                }
            }
            canvas.restore()
            paint.style = Paint.Style.FILL
            paint.alpha = 255
        }

        /** 参照条纹；scaleAboutX>=0 时绕该 x 按中心放大倍率横向缩放。 */
        private fun drawStripes(
            canvas: Canvas, w: Float, h: Float,
            offsetX: Float, alphaScale: Float, scaleAboutX: Float
        ) {
            canvas.save()
            if (scaleAboutX >= 0f && settings.glassMagnify > 1f) {
                canvas.scale(settings.glassMagnify, 1f, scaleAboutX, h / 2f)
            }
            paint.style = Paint.Style.FILL
            val step = dp(20f)
            val barW = dp(7f)
            var x = -step + offsetX % step
            var i = 0
            while (x < w + step) {
                val base = when (i % 3) {
                    0 -> accent
                    1 -> 0xFF4FD1A1.toInt()
                    else -> 0xFFEEF1F8.toInt()
                }
                val a = ((if (i % 3 == 2) 70 else 130) * alphaScale).roundToInt()
                    .coerceIn(0, 255)
                paint.color = Color.argb(a, Color.red(base), Color.green(base), Color.blue(base))
                canvas.drawRect(x, 0f, x + barW, h, paint)
                x += step
                i++
            }
            canvas.restore()
        }

        private fun drawRim(canvas: Canvas, r: RectF, radius: Float, scale: Float) {
            val strength = settings.glassRimStrength * scale
            if (strength <= 0.01f) return
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = dp(1f + strength * 0.8f)
            paint.color = Color.argb(
                (strength * 150f).roundToInt().coerceIn(0, 255), 255, 255, 255
            )
            canvas.drawRoundRect(r, radius, radius, paint)
        }

        private fun drawTopHighlight(canvas: Canvas, r: RectF, radius: Float) {
            val strength = settings.glassRimStrength
            if (strength <= 0.01f) return
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = dp(1.5f)
            paint.color = Color.argb(
                (strength * 110f).roundToInt().coerceIn(0, 255), 255, 255, 255
            )
            rect.set(r.left + dp(10f), r.top + dp(2f), r.right - dp(10f), r.top + dp(2f))
            canvas.drawLine(rect.left, rect.top, rect.right, rect.top, paint)
        }

        override fun setAlpha(alpha: Int) {
            paint.alpha = alpha
        }

        override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) {
            paint.colorFilter = colorFilter
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }
}

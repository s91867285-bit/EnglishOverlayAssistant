package com.example.englishoverlay.common

import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.ClipDrawable
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.DrawableContainer
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.RotateDrawable
import android.graphics.drawable.ScaleDrawable
import android.os.Build
import android.text.Spannable
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.View
import android.view.ViewGroup
import android.widget.AbsSeekBar
import android.widget.CompoundButton
import android.widget.EditText
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.widget.SwitchCompat
import com.example.englishoverlay.R
import com.google.android.material.button.MaterialButton
import java.lang.reflect.Field
import java.util.Collections
import java.util.IdentityHashMap
import java.util.WeakHashMap
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/** 一个强调色及其派生色（pressed 提亮 / soft 14% 透明 / onAccent 高对比前景）。 */
data class AccentPalette(
    val accent: Int,
    val pressed: Int,
    val soft: Int,
    val onAccent: Int
)

/** 预设主题色。 */
data class AccentPreset(val name: String, val color: Int)

/**
 * 一键配色方案（V7.7）：[colors] 为方案全部色（设置页色带展示），
 * 一键应用时应用主题取 [appAccent]、悬浮窗独立强调取 [overlayAccent]
 * （主色 + 辅色），并关闭悬浮窗跟随以便两色同时生效。
 * 深色界面上过暗/过浅的原色只作色带与单色预设，方案落点选可读色。
 */
data class ColorScheme(
    val name: String,
    val description: String,
    val colors: List<Int>,
    val appAccent: Int,
    val overlayAccent: Int
)

/**
 * 应用主题色引擎：运行时遍历视图树，把旧强调色（含派生色）全面换成新强调色，
 * 不重启、不重建 Activity，当前页与表单状态保留。
 *
 * 换色原理是「颜色值匹配」：资源里写的是默认黄铜，inflate 出来的视图颜色
 * 只可能是默认黄铜色板、上次应用的色板、或最近几次用过的色板（迟到绑定的
 * 列表项等），三者都作为匹配源。由此带来的同值歧义——薄荷 #4FD1A1 与
 * 成功色 mint、珊瑚红 #FF7A7A 与危险色 danger 完全同值——用注册表化解：
 * 只有真正被换过色的「视图+属性」才登记；匹配源颜色属于语义色集合时，
 * 未登记的属性一律不碰，成功/危险/信息色不会被误伤。
 *
 * drawable 一律先 mutate() 再改色，绝不污染共享 ConstantState，
 * 因此悬浮窗（独立窗口、不在本树内）与未遍历到的页面不受影响。
 *
 * 已知未覆盖（见交付报告）：VectorDrawable 内部路径色（空状态插画已拆
 * 底图+强调 tint 层覆盖）、RecyclerView 尚未绑定的离屏列表项（绑定时
 * 适配器即按当前色补换）、主题属性色（光标/选择手柄尽力 tint，取不到则保持
 * 系统主题色）、状态栏/导航栏颜色（深夜词典固定墨蓝，不随强调色变）。
 *
 * 全部方法只能在主线程调用。
 */
object ThemeAccent {

    /** 打了此 tag 的视图整棵子树跳过换色（预设色圆点、色相滑杆等自管颜色的控件）。 */
    const val TAG_SKIP = "theme_accent_skip"

    /** 默认黄铜色板，与 colors.xml 逐值一致，保证资源色能被精确匹配。 */
    val DEFAULT_PALETTE = AccentPalette(
        accent = 0xFFF5B94C.toInt(),
        pressed = 0xFFFFC766.toInt(),
        soft = 0x24F5B94C,
        onAccent = 0xFF1A1204.toInt()
    )

    val PRESETS: List<AccentPreset> = listOf(
        AccentPreset("黄铜", 0xFFF5B94C.toInt()),
        AccentPreset("冰蓝", 0xFF6FB7FF.toInt()),
        AccentPreset("薄荷", 0xFF4FD1A1.toInt()),
        AccentPreset("樱粉", 0xFFFF8FB5.toInt()),
        AccentPreset("紫罗兰", 0xFFA78BFA.toInt()),
        AccentPreset("琥珀橙", 0xFFFF9F43.toInt()),
        AccentPreset("青绿", 0xFF2DD4BF.toInt()),
        AccentPreset("珊瑚红", 0xFFFF7A7A.toInt()),
        // V7.7 新增指定色
        AccentPreset("蒂芙尼蓝", 0xFF81D8D0.toInt()),
        AccentPreset("克莱因蓝", 0xFF002FA7.toInt()),
        AccentPreset("经典蓝", 0xFF0F4C81.toInt()),
        AccentPreset("活珊瑚", 0xFFFF6F61.toInt()),
        AccentPreset("洋红", 0xFFBB2649.toInt()),
        AccentPreset("蜜桃粉", 0xFFFFBE98.toInt()),
        // V7.7 配色组合单色
        AccentPreset("Nord深灰", 0xFF2E3440.toInt()),
        AccentPreset("Nord冰蓝", 0xFF88C0D0.toInt()),
        AccentPreset("Nord雾蓝", 0xFF81A1C1.toInt()),
        AccentPreset("Nord苔绿", 0xFFA3BE8C.toInt()),
        AccentPreset("Nord暖黄", 0xFFEBCB8B.toInt()),
        AccentPreset("莫兰迪灰褐", 0xFFB8A99A.toInt()),
        AccentPreset("莫兰迪奶咖", 0xFFC9B6A9.toInt()),
        AccentPreset("莫兰迪灰绿", 0xFF9CAF9F.toInt()),
        AccentPreset("莫兰迪灰蓝", 0xFF8F9BA8.toInt()),
        AccentPreset("莫兰迪米白", 0xFFE3D9CF.toInt()),
        AccentPreset("近白", 0xFFF5F5F5.toInt()),
        AccentPreset("炭黑", 0xFF1A1A1A.toInt()),
        AccentPreset("雾白", 0xFFF7F7F7.toInt()),
        AccentPreset("浅灰", 0xFFE5E5E5.toInt())
    )

    /** V7.7 一键配色方案：主色落应用主题、辅色落悬浮窗强调。 */
    val COLOR_SCHEMES: List<ColorScheme> = listOf(
        ColorScheme(
            "Nord 冷静风", "应用 Nord冰蓝 · 悬浮窗 Nord苔绿",
            listOf(0xFF2E3440.toInt(), 0xFF88C0D0.toInt(), 0xFF81A1C1.toInt(),
                0xFFA3BE8C.toInt(), 0xFFEBCB8B.toInt()),
            appAccent = 0xFF88C0D0.toInt(), overlayAccent = 0xFFA3BE8C.toInt()
        ),
        ColorScheme(
            "莫兰迪低饱和", "应用 莫兰迪奶咖 · 悬浮窗 莫兰迪灰绿",
            listOf(0xFFB8A99A.toInt(), 0xFFC9B6A9.toInt(), 0xFF9CAF9F.toInt(),
                0xFF8F9BA8.toInt(), 0xFFE3D9CF.toInt()),
            appAccent = 0xFFC9B6A9.toInt(), overlayAccent = 0xFF9CAF9F.toInt()
        ),
        ColorScheme(
            "蓝配橙", "应用 活珊瑚 · 悬浮窗 经典蓝",
            listOf(0xFF0F4C81.toInt(), 0xFFFF6F61.toInt(), 0xFFF5F5F5.toInt()),
            appAccent = 0xFFFF6F61.toInt(), overlayAccent = 0xFF0F4C81.toInt()
        ),
        ColorScheme(
            "黑白灰加亮色", "应用 活珊瑚 · 悬浮窗 雾白",
            listOf(0xFF1A1A1A.toInt(), 0xFFF7F7F7.toInt(), 0xFFE5E5E5.toInt(),
                0xFFFF6F61.toInt()),
            appAccent = 0xFFFF6F61.toInt(), overlayAccent = 0xFFF7F7F7.toInt()
        )
    )

    /**
     * 非强调语义色（与 colors.xml 一致）：匹配源命中这些值时，
     * 未登记的属性不换色，防薄荷/珊瑚等同值预设误伤成功/危险色。
     */
    private val SEMANTIC_COLORS: Set<Int> = setOf(
        0xFF0B1020.toInt(), // bg_base
        0xFF131A2C.toInt(), // surface_1
        0xFF1A2238.toInt(), // surface_2
        0xFF202A44.toInt(), // surface_2_pressed
        0xF5151C30.toInt(), // panel
        0xFF151C30.toInt(), // panel_solid
        0xFF2A3452.toInt(), // outline
        0xFF3A4668.toInt(), // outline_strong
        0xFFEEF1F8.toInt(), // text_1
        0xFFA3ADC4.toInt(), // text_2
        0xFF8792AC.toInt(), // text_3
        0xFF9CC3FF.toInt(), // ice
        0x249CC3FF,         // ice_soft
        0xFF4FD1A1.toInt(), // mint
        0xFFFF7A7A.toInt(), // danger
        0x24FF7A7A,         // danger_soft
        0xFF5A657F.toInt(), // dot_gray
        Color.WHITE,
        Color.BLACK
    )

    /** 上次实际应用到视图树的色板（重复换色的匹配源）。 */
    private var lastApplied: AccentPalette = DEFAULT_PALETTE

    /** 最近用过的旧色板（迟到绑定/未遍历视图的补换匹配源，最多留 3 个）。 */
    private val recentPalettes = ArrayDeque<AccentPalette>()

    /** 当前应用色板（以 AppSettings 为准，供代码里直接取色）。 */
    val current: AccentPalette
        get() = paletteFor(AppSettings.current.accentColor)

    /** 悬浮窗生效色板（跟随/独立已折算；OverlayService 实时应用）。 */
    val overlayCurrent: AccentPalette
        get() = paletteFor(AppSettings.current.effectiveOverlayAccent)

    /** 进程启动时以已存强调色初始化匹配源（EnglishApp 调用，幂等可重复）。 */
    fun init(accentColor: Int) {
        lastApplied = paletteFor(accentColor)
    }

    /** 由强调色推导完整色板；默认黄铜返回与资源逐值一致的色板。 */
    fun paletteFor(accentColor: Int): AccentPalette {
        val accent = accentColor or 0xFF000000.toInt()
        if (accent == DEFAULT_PALETTE.accent) return DEFAULT_PALETTE
        return AccentPalette(
            accent = accent,
            pressed = lighten(accent),
            soft = withAlpha(accent, 0x24),
            onAccent = onAccentFor(accent)
        )
    }

    /** pressed：HSV 提亮（明度拉满、饱和略降），与黄铜→#FFC766 的关系一致。 */
    private fun lighten(color: Int): Int {
        val hsv = FloatArray(3)
        Color.colorToHSV(color, hsv)
        hsv[1] = (hsv[1] * 0.85f).coerceIn(0f, 1f)
        hsv[2] = min(1f, hsv[2] * 1.06f + 0.02f)
        return Color.HSVToColor(hsv)
    }

    /** onAccent：按 WCAG 对比度在近黑与白之间选高者。 */
    private fun onAccentFor(accent: Int): Int {
        val dark = 0xFF171208.toInt()
        val light = Color.WHITE
        return if (contrastRatio(accent, dark) >= contrastRatio(accent, light)) dark else light
    }

    private fun contrastRatio(a: Int, b: Int): Double {
        val la = relativeLuminance(a)
        val lb = relativeLuminance(b)
        val hi = max(la, lb)
        val lo = min(la, lb)
        return (hi + 0.05) / (lo + 0.05)
    }

    private fun relativeLuminance(color: Int): Double {
        fun channel(v: Int): Double {
            val s = v / 255.0
            return if (s <= 0.03928) s / 12.92 else ((s + 0.055) / 1.055).pow(2.4)
        }
        return 0.2126 * channel(Color.red(color)) +
            0.7152 * channel(Color.green(color)) +
            0.0722 * channel(Color.blue(color))
    }

    fun withAlpha(color: Int, alpha: Int): Int =
        (alpha.coerceIn(0, 255) shl 24) or (color and 0x00FFFFFF)

    // ------------------------------------------------------------------
    // 换色主入口
    // ------------------------------------------------------------------

    /**
     * 把 [root] 整棵视图树从上次应用色换到 [newAccent]。
     * 可重复调用：同色重复调用只补换新 inflate/新绑定的默认黄铜视图。
     */
    fun applyToTree(root: View, newAccent: Int) {
        applyToTree(root, lastApplied.accent, newAccent)
    }

    /** 同上，显式给出旧强调色（匹配源 = 旧色板 + 最近色板 + 默认色板）。 */
    fun applyToTree(root: View, oldAccent: Int, newAccent: Int) {
        val target = paletteFor(newAccent)
        val old = paletteFor(oldAccent)
        if (target == DEFAULT_PALETTE && old == DEFAULT_PALETTE &&
            lastApplied == DEFAULT_PALETTE && recentPalettes.isEmpty()
        ) {
            return // 从未换过色且目标是默认黄铜：资源色即正确色，无事可做
        }
        val sources = buildList {
            add(old)
            addAll(recentPalettes)
            if (DEFAULT_PALETTE !in this) add(DEFAULT_PALETTE)
        }.distinct()
        val ctx = RecolorContext(
            sources = sources,
            target = target,
            density = root.resources.displayMetrics.density,
            knownResIds = buildKnownResIdMap(root)
        )
        traverse(root, ctx)
        if (old != target && old !in recentPalettes) {
            recentPalettes.addFirst(old)
            while (recentPalettes.size > 3) recentPalettes.removeLast()
        }
        lastApplied = target
    }

    private fun traverse(root: View, ctx: RecolorContext) {
        val stack = ArrayDeque<View>()
        stack.addLast(root)
        while (stack.isNotEmpty()) {
            val view = stack.removeLast()
            if (view.tag == TAG_SKIP) continue
            runCatching { recolorView(view, ctx) }
            if (view is ViewGroup) {
                for (i in view.childCount - 1 downTo 0) {
                    stack.addLast(view.getChildAt(i))
                }
            }
        }
    }

    // ------------------------------------------------------------------
    // 单个视图的全部颜色属性
    // ------------------------------------------------------------------

    private enum class Role {
        TEXT, HINT, LINK, HIGHLIGHT, COMPOUND_TINT, IMAGE_TINT,
        BACKGROUND, FOREGROUND, BG_TINT, PROGRESS_TINT, PROGRESS_BG_TINT,
        INDETERMINATE_TINT, SEEK_THUMB_TINT, SWITCH_TRACK_TINT,
        SWITCH_THUMB_TINT, BUTTON_TINT, MATERIAL_STROKE, MATERIAL_ICON_TINT,
        MATERIAL_RIPPLE
    }

    /** 已登记的「视图 → 被换过色的属性」，语义色同值防误伤用。 */
    private val registry = WeakHashMap<View, MutableSet<Role>>()

    private fun isRegistered(view: View, role: Role): Boolean =
        registry[view]?.contains(role) == true

    private fun register(view: View, role: Role) {
        registry.getOrPut(view) { mutableSetOf() }.add(role)
    }

    private class RecolorContext(
        val sources: List<AccentPalette>,
        val target: AccentPalette,
        val density: Float,
        val knownResIds: Map<Drawable.ConstantState, Int>
    ) {
        /** 本轮已处理 drawable（防容器子项重复/环）。 */
        val visited: MutableSet<Drawable> =
            Collections.newSetFromMap(IdentityHashMap())
    }

    private fun recolorView(view: View, ctx: RecolorContext) {
        // 通用：背景 / 前景（按下反馈提亮层）/ 背景 tint
        view.background?.let { recolorDrawableTree(it, view, Role.BACKGROUND, ctx) }
        view.foreground?.let { recolorDrawableTree(it, view, Role.FOREGROUND, ctx) }
        mapTintList(view.backgroundTintList, view, Role.BG_TINT, ctx)?.let {
            view.backgroundTintList = it
        }

        if (view is TextView) {
            mapTintList(view.textColors, view, Role.TEXT, ctx)?.let { view.setTextColor(it) }
            mapTintList(view.hintTextColors, view, Role.HINT, ctx)?.let {
                view.setHintTextColor(it)
            }
            mapTintList(view.linkTextColors, view, Role.LINK, ctx)?.let {
                view.setLinkTextColor(it)
            }
            mapColor(view.highlightColor, view, Role.HIGHLIGHT, ctx)?.let {
                view.highlightColor = it
            }
            mapTintList(view.compoundDrawableTintList, view, Role.COMPOUND_TINT, ctx)?.let {
                view.compoundDrawableTintList = it
            }
            view.compoundDrawables.forEach { drawable ->
                drawable?.let { recolorDrawableTree(it, view, Role.BACKGROUND, ctx) }
            }
            recolorSpans(view, ctx)
            if (view is EditText && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                // 光标/选择手柄尽力跟随：取得到 drawable 才 tint，取不到保持主题色。
                runCatching {
                    view.textCursorDrawable?.let {
                        it.mutate()
                        it.setTint(ctx.target.accent)
                        view.textCursorDrawable = it
                    }
                }
            }
        }

        if (view is ImageView) {
            mapTintList(view.imageTintList, view, Role.IMAGE_TINT, ctx)?.let {
                view.imageTintList = it
            }
            view.drawable?.let { recolorDrawableTree(it, view, Role.BACKGROUND, ctx) }
        }

        if (view is ProgressBar) {
            mapTintList(view.progressTintList, view, Role.PROGRESS_TINT, ctx)?.let {
                view.progressTintList = it
            }
            mapTintList(view.progressBackgroundTintList, view, Role.PROGRESS_BG_TINT, ctx)
                ?.let { view.progressBackgroundTintList = it }
            mapTintList(view.indeterminateTintList, view, Role.INDETERMINATE_TINT, ctx)?.let {
                view.indeterminateTintList = it
            }
            view.progressDrawable?.let {
                recolorDrawableTree(it, view, Role.BACKGROUND, ctx)
            }
            view.indeterminateDrawable?.let {
                recolorDrawableTree(it, view, Role.BACKGROUND, ctx)
            }
        }

        if (view is AbsSeekBar) {
            // thumb tint 列表 API 级别各厂商文档不一，24+ 才碰；thumb drawable 本身照常换色。
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                mapTintList(view.thumbTintList, view, Role.SEEK_THUMB_TINT, ctx)?.let {
                    view.thumbTintList = it
                }
            }
            view.thumb?.let { recolorDrawableTree(it, view, Role.BACKGROUND, ctx) }
            // V8.6 玻璃滑杆自绘取 ThemeAccent.current，换色时只需重绘
            if (view is GlassSeekBar) view.invalidate()
        }

        if (view is SwitchCompat) {
            mapTintList(view.trackTintList, view, Role.SWITCH_TRACK_TINT, ctx)?.let {
                view.trackTintList = it
            }
            mapTintList(view.thumbTintList, view, Role.SWITCH_THUMB_TINT, ctx)?.let {
                view.thumbTintList = it
            }
            view.trackDrawable?.let { recolorDrawableTree(it, view, Role.BACKGROUND, ctx) }
            view.thumbDrawable?.let { recolorDrawableTree(it, view, Role.BACKGROUND, ctx) }
        } else if (view is CompoundButton) {
            mapTintList(view.buttonTintList, view, Role.BUTTON_TINT, ctx)?.let {
                view.buttonTintList = it
            }
            view.buttonDrawable?.let { recolorDrawableTree(it, view, Role.BACKGROUND, ctx) }
        }

        if (view is MaterialButton) {
            mapTintList(view.strokeColor, view, Role.MATERIAL_STROKE, ctx)?.let {
                view.strokeColor = it
            }
            mapTintList(view.iconTint, view, Role.MATERIAL_ICON_TINT, ctx)?.let {
                view.iconTint = it
            }
            mapTintList(view.rippleColor, view, Role.MATERIAL_RIPPLE, ctx)?.let {
                view.rippleColor = it
            }
        }
    }

    /** 步骤说明等「accent 色 span」跟随换色（保留区间与 flags）。 */
    private fun recolorSpans(view: TextView, ctx: RecolorContext) {
        val text = view.text as? Spanned ?: return
        val spans = text.getSpans(0, text.length, ForegroundColorSpan::class.java)
        if (spans.isEmpty()) return
        val spannable = text as? Spannable ?: return
        var changed = false
        for (span in spans) {
            val mapped = mapColor(span.foregroundColor, view, Role.TEXT, ctx) ?: continue
            if (mapped == span.foregroundColor) continue
            val start = spannable.getSpanStart(span)
            val end = spannable.getSpanEnd(span)
            val flags = spannable.getSpanFlags(span)
            if (start < 0 || end < start) continue
            spannable.removeSpan(span)
            spannable.setSpan(ForegroundColorSpan(mapped), start, end, flags)
            changed = true
        }
        if (changed) view.invalidate()
    }

    // ------------------------------------------------------------------
    // 颜色匹配核心
    // ------------------------------------------------------------------

    /**
     * 把单个颜色按匹配源映射到目标色板；不该换返回 null。
     * 命中即登记该属性（语义色同值时未登记者不命中，见类注释）。
     */
    private fun mapColor(color: Int, view: View, role: Role, ctx: RecolorContext): Int? {
        if (Color.alpha(color) == 0) return null
        for (source in ctx.sources) {
            val mapped = matchInPalette(color, source, ctx.target) ?: continue
            if (color in SEMANTIC_COLORS && source != DEFAULT_PALETTE &&
                !isRegistered(view, role)
            ) {
                continue // 同值语义色且从未被换过：不是强调色，不碰
            }
            register(view, role)
            return mapped
        }
        // 已是目标色（如代码直接按当前色设置）：登记以便日后从语义色切走时能跟上，
        // 但目标色本身是语义色时不登记预先存在的同色元素（成功/危险色）。
        val t = ctx.target
        if (color !in SEMANTIC_COLORS &&
            (color == t.accent || color == t.pressed || color == t.soft || color == t.onAccent)
        ) {
            register(view, role)
        }
        return null
    }

    private fun matchInPalette(color: Int, source: AccentPalette, target: AccentPalette): Int? {
        when (color) {
            source.accent -> return target.accent
            source.pressed -> return target.pressed
            source.soft -> return target.soft
            source.onAccent -> return target.onAccent
        }
        // 同 RGB 不同 alpha 的变体（光晕 #14/#59、提亮层等）保留 alpha 换 RGB。
        val rgb = color and 0x00FFFFFF
        val alpha = Color.alpha(color)
        return when (rgb) {
            source.accent and 0x00FFFFFF -> withAlpha(target.accent, alpha)
            source.pressed and 0x00FFFFFF -> withAlpha(target.pressed, alpha)
            source.onAccent and 0x00FFFFFF -> withAlpha(target.onAccent, alpha)
            else -> null
        }
    }

    /** ColorStateList 映射：保留常用状态规格逐个映射，无变化返回 null。 */
    private fun mapTintList(
        list: ColorStateList?,
        view: View,
        role: Role,
        ctx: RecolorContext
    ): ColorStateList? {
        if (list == null) return null
        if (!list.isStateful) {
            val mapped = mapColor(list.defaultColor, view, role, ctx) ?: return null
            return if (mapped == list.defaultColor) null else ColorStateList.valueOf(mapped)
        }
        val specs = arrayOf(
            intArrayOf(android.R.attr.state_pressed, android.R.attr.state_enabled),
            intArrayOf(android.R.attr.state_checked, android.R.attr.state_enabled),
            intArrayOf(android.R.attr.state_selected, android.R.attr.state_enabled),
            intArrayOf(android.R.attr.state_focused, android.R.attr.state_enabled),
            intArrayOf(android.R.attr.state_activated, android.R.attr.state_enabled),
            intArrayOf(-android.R.attr.state_enabled),
            intArrayOf(android.R.attr.state_enabled),
            intArrayOf()
        )
        val colors = IntArray(specs.size)
        var changed = false
        for (i in specs.indices) {
            val original = list.getColorForState(specs[i], list.defaultColor)
            val mapped = mapColor(original, view, role, ctx)
            colors[i] = mapped ?: original
            if (mapped != null && mapped != original) changed = true
        }
        return if (changed) ColorStateList(specs, colors) else null
    }

    // ------------------------------------------------------------------
    // drawable 换色（先识别已知资源，再 mutate，最后递归改色）
    // ------------------------------------------------------------------

    /** 已被识别过资源 id 的 drawable（mutate 后 ConstantState 变化，靠此记忆）。 */
    private val drawableResIds = WeakHashMap<Drawable, Int>()

    /**
     * 已知带强调色描边的 shape 资源 → 描边 alpha。
     * GradientDrawable 无公开描边 getter，反射取不到时靠此表精确补描边；
     * 表内 drawable 的描边按设计就是强调色，直接设为目标色。
     */
    private val knownStrokeAlpha: Map<Int, Int> = mapOf(
        R.drawable.bg_accent_soft to 0xFF,
        R.drawable.bg_input_focused to 0xFF,
        R.drawable.bg_main_art_glow to 0x59
    )

    private val knownDrawableRes: List<Int> = listOf(
        R.drawable.bg_btn_primary,
        R.drawable.bg_btn_primary_selector,
        R.drawable.bg_btn_primary_normal,
        R.drawable.bg_btn_primary_pressed,
        R.drawable.bg_btn_primary_disabled,
        R.drawable.bg_btn_secondary,
        R.drawable.bg_btn_secondary_selector,
        R.drawable.bg_btn_secondary_normal,
        R.drawable.bg_btn_secondary_pressed,
        R.drawable.bg_accent_soft,
        R.drawable.bg_input_selector,
        R.drawable.bg_input_focused,
        R.drawable.bg_input,
        R.drawable.dot_accent,
        R.drawable.seekbar_progress,
        R.drawable.seekbar_thumb,
        R.drawable.switch_track,
        R.drawable.switch_thumb,
        R.drawable.bg_main_art_glow
    )

    private var cachedKnownMap: Pair<android.content.res.Resources, Map<Drawable.ConstantState, Int>>? =
        null

    /** ConstantState 身份 → 资源 id（同一 Resources 内共享，识别未 mutate 的 drawable）。 */
    private fun buildKnownResIdMap(root: View): Map<Drawable.ConstantState, Int> {
        val resources = root.resources
        cachedKnownMap?.let { (cachedResources, map) ->
            if (cachedResources === resources) return map
        }
        val map = IdentityHashMap<Drawable.ConstantState, Int>()
        val context = root.context
        for (resId in knownDrawableRes) {
            runCatching {
                val drawable = androidx.core.content.ContextCompat.getDrawable(context, resId)
                drawable?.constantState?.let { map[it] = resId }
            }
        }
        cachedKnownMap = resources to map
        return map
    }

    private fun identifyDeep(drawable: Drawable, ctx: RecolorContext) {
        val state = drawable.constantState
        if (state != null) {
            ctx.knownResIds[state]?.let { drawableResIds[drawable] = it }
        }
        forEachChildDrawable(drawable) { identifyDeep(it, ctx) }
    }

    private fun recolorDrawableTree(
        drawable: Drawable,
        view: View,
        role: Role,
        ctx: RecolorContext
    ) {
        if (!ctx.visited.add(drawable)) return
        identifyDeep(drawable, ctx)
        runCatching { drawable.mutate() }
        recolorDrawable(drawable, view, role, ctx)
        view.invalidate()
    }

    private fun recolorDrawable(
        drawable: Drawable,
        view: View,
        role: Role,
        ctx: RecolorContext
    ) {
        when (drawable) {
            is GradientDrawable -> recolorGradient(drawable, view, role, ctx)
            is ColorDrawable -> {
                mapColor(drawable.color, view, role, ctx)?.let { drawable.color = it }
            }
            is RippleDrawable -> {
                // RippleDrawable 只有 setColor 没有 getColor，现值靠反射读
                // RippleState.mColor；取不到（被系统拦截）则保持原色不碰。
                rippleColor(drawable)?.let { current ->
                    mapTintList(current, view, role, ctx)?.let { drawable.setColor(it) }
                }
                forEachChildDrawable(drawable) { recolorDrawable(it, view, role, ctx) }
            }
            else -> forEachChildDrawable(drawable) { recolorDrawable(it, view, role, ctx) }
        }
        drawable.invalidateSelf()
    }

    private fun forEachChildDrawable(drawable: Drawable, action: (Drawable) -> Unit) {
        when (drawable) {
            is LayerDrawable -> {
                for (i in 0 until drawable.numberOfLayers) {
                    drawable.getDrawable(i)?.let(action)
                }
            }
            is DrawableContainer -> {
                val state = drawable.constantState as? DrawableContainer.DrawableContainerState
                state?.children?.forEach { child -> child?.let(action) }
            }
            is ClipDrawable -> drawable.drawable?.let(action)
            is InsetDrawable -> drawable.drawable?.let(action)
            is ScaleDrawable -> drawable.drawable?.let(action)
            is RotateDrawable -> drawable.drawable?.let(action)
            else -> Unit // VectorDrawable/BitmapDrawable 等内部色不处理（见类注释）
        }
    }

    private fun recolorGradient(
        drawable: GradientDrawable,
        view: View,
        role: Role,
        ctx: RecolorContext
    ) {
        // 填充色
        val fillList = gradientFillColors(drawable)
        if (fillList != null) {
            val mapped = mapTintList(fillList, view, role, ctx)
            if (mapped != null) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    drawable.color = mapped
                } else {
                    drawable.setColor(mapped.defaultColor)
                }
            }
        }
        // 渐变色（玻璃类 drawable 不在应用树内；此处覆盖普通渐变 shape）
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            runCatching {
                val colors = drawable.colors
                if (colors != null && colors.isNotEmpty()) {
                    var changed = false
                    val mapped = IntArray(colors.size) { i ->
                        val m = mapColor(colors[i], view, role, ctx)
                        if (m != null && m != colors[i]) changed = true
                        m ?: colors[i]
                    }
                    if (changed) drawable.colors = mapped
                }
            }
        }
        // 描边：已知资源按设计直接设目标色；其余靠反射读现值匹配。
        val resId = drawableResIds[drawable]
        val strokeAlpha = resId?.let { knownStrokeAlpha[it] }
        if (strokeAlpha != null) {
            val widthPx = ctx.density.toInt().coerceAtLeast(1)
            drawable.setStroke(widthPx, withAlpha(ctx.target.accent, strokeAlpha))
            register(view, role)
        } else {
            val stroke = gradientStroke(drawable)
            if (stroke != null) {
                val (widthPx, strokeColor) = stroke
                mapColor(strokeColor, view, role, ctx)?.let { mapped ->
                    if (mapped != strokeColor && widthPx > 0) {
                        drawable.setStroke(widthPx, mapped)
                    }
                }
            }
        }
    }

    private fun gradientFillColors(drawable: GradientDrawable): ColorStateList? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            return runCatching { drawable.color }.getOrNull()
        }
        val state = gradientState(drawable) ?: return null
        return runCatching {
            solidColorsField?.get(state) as? ColorStateList
        }.getOrNull()
    }

    /** 反射读描边（宽 px + 默认色）；被系统拦截时返回 null，走已知资源表兜底。 */
    private fun gradientStroke(drawable: GradientDrawable): Pair<Int, Int>? {
        val state = gradientState(drawable) ?: return null
        return runCatching {
            val width = strokeWidthField?.getInt(state) ?: return null
            val colors = strokeColorsField?.get(state) as? ColorStateList ?: return null
            width to colors.defaultColor
        }.getOrNull()
    }

    /** 反射读 RippleDrawable 现行波纹色；被系统拦截时返回 null。 */
    private fun rippleColor(drawable: RippleDrawable): ColorStateList? {
        if (!rippleProbed) {
            rippleProbed = true
            runCatching {
                rippleStateField = RippleDrawable::class.java
                    .getDeclaredField("mState").apply { isAccessible = true }
                rippleColorField = rippleStateField!!.type
                    .getDeclaredField("mColor").apply { isAccessible = true }
            }
        }
        val stateField = rippleStateField ?: return null
        val colorField = rippleColorField ?: return null
        return runCatching {
            colorField.get(stateField.get(drawable)) as? ColorStateList
        }.getOrNull()
    }

    private var rippleProbed = false
    private var rippleStateField: Field? = null
    private var rippleColorField: Field? = null

    private var reflectionProbed = false
    private var gradientStateField: Field? = null
    private var solidColorsField: Field? = null
    private var strokeColorsField: Field? = null
    private var strokeWidthField: Field? = null

    private fun gradientState(drawable: GradientDrawable): Any? {
        if (!reflectionProbed) {
            reflectionProbed = true
            runCatching {
                gradientStateField = GradientDrawable::class.java
                    .getDeclaredField("mGradientState").apply { isAccessible = true }
                val stateClass = gradientStateField!!.type
                solidColorsField = runCatching {
                    stateClass.getDeclaredField("mSolidColors").apply { isAccessible = true }
                }.getOrNull()
                strokeColorsField = runCatching {
                    stateClass.getDeclaredField("mStrokeColors").apply { isAccessible = true }
                }.getOrNull()
                strokeWidthField = runCatching {
                    stateClass.getDeclaredField("mStrokeWidth").apply { isAccessible = true }
                }.getOrNull()
            }
        }
        val field = gradientStateField ?: return null
        return runCatching { field.get(drawable) }.getOrNull()
    }
}

package com.example.englishoverlay.common

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 全应用统一设置（不可变快照）。
 *
 * 颜色均为 ARGB Int；比例类字段为 Float（0.82 表示 82%）。
 * 所有字段在写入与读出时都会按 [sanitized] 钳制到合法范围，
 * 存储里出现越界/损坏值时也不会把非法值带进 UI。
 */
/** NaN/Infinity 兜底：coerceIn 不清除 NaN，roundToInt 会抛异常。 */
private fun Float.finiteOr(default: Float): Float =
    if (isFinite()) this else default

data class Settings(
    /** 应用主题强调色，默认黄铜 #F5B94C。 */
    val accentColor: Int = DEFAULT_ACCENT,
    /** 悬浮窗是否跟随应用主题色。 */
    val overlayFollowApp: Boolean = true,
    /** 悬浮窗独立强调色（不跟随时使用）。 */
    val overlayAccentColor: Int = DEFAULT_ACCENT,
    /** 悬浮球直径 dp（40–72）。 */
    val ballSizeDp: Int = 52,
    /** 悬浮面板宽度占屏宽比例（0.65–0.96）。 */
    val panelWidthFraction: Float = 0.82f,
    /** 悬浮面板字号缩放（0.85–1.30）。 */
    val panelFontScale: Float = 1.0f,
    /** 悬浮面板按钮胶囊高度 dp（44–64）。 */
    val capsuleHeightDp: Int = 52,
    /** 面板按钮排版：0 单行六个 / 1 两行三列 / 2 紧凑单行。 */
    val buttonLayout: Int = 0,
    /** 原文译文顺序：0 英上中下 / 1 中上英下。 */
    val textOrder: Int = 0,
    /** 悬浮面板圆角 dp（8–36）。 */
    val panelCornerDp: Int = 24,
    /** 悬浮面板不透明度（0.60–1.00）。 */
    val panelOpacity: Float = 1.0f,
    /** 朗读语速倍率（0.50–2.00）。 */
    val speechRate: Float = 1.0f,
    /** 朗读音调倍率（0.50–2.00）。 */
    val speechPitch: Float = 1.0f,
    /** 识别到新内容后自动朗读。 */
    val autoRead: Boolean = false,
    /** 识别间隔 ms（800–4000，默认 1400 与 V6.6 前写死的 OCR 节流一致）。 */
    val ocrIntervalMs: Int = 1400,
    /** 触摸震动反馈。 */
    val hapticsEnabled: Boolean = true,
    /** 启动悬浮窗后自动展开面板。 */
    val autoExpandPanel: Boolean = false,
    /** 启动时默认进入记忆模式。 */
    val defaultMemoryMode: Boolean = false,
    /** 屏幕常亮：应用内窗口与悬浮窗面板展开时保持不熄。 */
    val keepScreenOn: Boolean = false,
    /** 玻璃效果档位：0 自动 / 1 完整 / 2 简化 / 3 关闭（兜底）。 */
    val glassMode: Int = 0,
    /** 折射强度 dp（0–24，底部栏基准，滑块 ×1.5）。 */
    val glassRefractionDp: Float = 12f,
    /** 折射边缘带宽 dp（6–32，底部栏基准，滑块约 20）。 */
    val glassEdgeBandDp: Float = 16f,
    /** 底部栏背景模糊强度 dp（0–20，滑块近乎不糊）。 */
    val glassBlurDp: Float = 10f,
    /** 色散量 dp（0–0.8，约 1px 上限，不彩虹）。 */
    val glassDispersionDp: Float = 0.35f,
    /** 玻璃色调不透明度（0–0.30，深色叠白比例）。 */
    val glassTintOpacity: Float = 0.07f,
    /** 高光边强度倍率（0–2）。 */
    val glassRimStrength: Float = 1.0f,
    /** 滑块中心放大倍率（1.0–1.16）。 */
    val glassMagnify: Float = 1.08f,
    /** 滑块弹簧刚度（120–700）。 */
    val glassSpringStiffness: Float = 380f,
    /** 滑块弹簧阻尼比（0.35–1.0）。 */
    val glassSpringDamping: Float = 0.72f,
    /** 滑块松手惯性倍率（0–1.5，默认 0.45；影响投影选段、初速度与过冲）。 */
    val glassInertia: Float = 0.45f,
    /** V8.1 滑块（透镜）大小倍率（0.70–1.80，默认 1.0；宽高同步缩放）。 */
    val glassLensSize: Float = 1.0f,
    /** V8.5 滑块圆弧度（0.10–1.00，默认 0.55；1.0=全圆，越小越方）。 */
    val glassLensCorner: Float = 0.55f
) {
    /** 钳制全部字段到合法范围；颜色强制不透明。 */
    fun sanitized(): Settings = copy(
        accentColor = accentColor or OPAQUE,
        overlayAccentColor = overlayAccentColor or OPAQUE,
        ballSizeDp = ballSizeDp.coerceIn(40, 72),
        panelWidthFraction = panelWidthFraction.finiteOr(0.82f).coerceIn(0.65f, 0.96f),
        panelFontScale = panelFontScale.finiteOr(1.0f).coerceIn(0.85f, 1.30f),
        capsuleHeightDp = capsuleHeightDp.coerceIn(44, 64),
        buttonLayout = buttonLayout.coerceIn(0, 2),
        textOrder = textOrder.coerceIn(0, 1),
        panelCornerDp = panelCornerDp.coerceIn(8, 36),
        panelOpacity = panelOpacity.finiteOr(1.0f).coerceIn(0.60f, 1.0f),
        speechRate = speechRate.finiteOr(1.0f).coerceIn(0.5f, 2.0f),
        speechPitch = speechPitch.finiteOr(1.0f).coerceIn(0.5f, 2.0f),
        ocrIntervalMs = ocrIntervalMs.coerceIn(800, 4000),
        glassMode = glassMode.coerceIn(0, 3),
        glassRefractionDp = glassRefractionDp.finiteOr(12f).coerceIn(0f, 24f),
        glassEdgeBandDp = glassEdgeBandDp.finiteOr(16f).coerceIn(6f, 32f),
        glassBlurDp = glassBlurDp.finiteOr(10f).coerceIn(0f, 20f),
        glassDispersionDp = glassDispersionDp.finiteOr(0.35f).coerceIn(0f, 0.8f),
        glassTintOpacity = glassTintOpacity.finiteOr(0.07f).coerceIn(0f, 0.30f),
        glassRimStrength = glassRimStrength.finiteOr(1.0f).coerceIn(0f, 2f),
        glassMagnify = glassMagnify.finiteOr(1.08f).coerceIn(1.0f, 1.16f),
        glassSpringStiffness = glassSpringStiffness.finiteOr(380f).coerceIn(120f, 700f),
        glassSpringDamping = glassSpringDamping.finiteOr(0.72f).coerceIn(0.35f, 1.0f),
        glassInertia = glassInertia.finiteOr(0.45f).coerceIn(0f, 1.5f),
        glassLensSize = glassLensSize.finiteOr(1.0f).coerceIn(0.70f, 1.80f),
        glassLensCorner = glassLensCorner.finiteOr(0.55f).coerceIn(0.10f, 1.0f)
    )

    /** 悬浮窗实际生效的强调色：跟随时取应用色，否则取独立色。 */
    val effectiveOverlayAccent: Int
        get() = if (overlayFollowApp) accentColor else overlayAccentColor

    companion object {
        const val DEFAULT_ACCENT: Int = 0xFFF5B94C.toInt()
        private const val OPAQUE: Int = 0xFF000000.toInt()
        val DEFAULT = Settings()
    }
}

/**
 * 统一设置存储：SharedPreferences「app_settings」+ [StateFlow]。
 *
 * - [init] 幂等，可在 Application 与 Activity 重复调用；
 * - [update] 在锁内完成「变换 → 钳制 → 持久化 → 发流」，并发调用不丢更新；
 * - 未 init 时 [current] 返回默认值，[update] 只更新内存流不落盘
 *   （正常路径 EnglishApp 启动即 init，不会走到这里）。
 *
 * OCR 调试开关不在此处：它已有单一数据源
 * （SharedPreferences「debug」/「ocr_debug」+ [AppState.ocrDebugEnabled]），
 * 设置页与 AI设置页共用那一份，避免双写不一致。
 */
object AppSettings {

    private const val PREFS_NAME = "app_settings"

    private val lock = Any()
    private var prefs: SharedPreferences? = null

    private val _settings = MutableStateFlow(Settings.DEFAULT)
    val settings: StateFlow<Settings> = _settings.asStateFlow()

    /** 当前设置快照（等价于 settings.value）。 */
    val current: Settings get() = _settings.value

    /** 幂等初始化：首次调用读盘，后续调用直接返回。 */
    fun init(context: Context) {
        synchronized(lock) {
            if (prefs != null) return
            val p = context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            prefs = p
            _settings.value = readFrom(p).sanitized()
        }
    }

    /**
     * 原子更新：[transform] 拿到当前快照返回新快照，
     * 钳制后持久化并发出新值；与当前值相同时不写盘不发流。
     */
    fun update(transform: (Settings) -> Settings) {
        synchronized(lock) {
            val next = transform(_settings.value).sanitized()
            if (next == _settings.value) return
            prefs?.let { writeTo(it, next) }
            _settings.value = next
        }
    }

    /** 恢复全部默认（含应用主题色）。 */
    fun resetAll() = update { Settings.DEFAULT }

    /** 只恢复悬浮窗外观相关字段，应用主题/朗读识别设置保留。 */
    fun resetOverlay() = update { current ->
        val d = Settings.DEFAULT
        current.copy(
            overlayFollowApp = d.overlayFollowApp,
            overlayAccentColor = d.overlayAccentColor,
            ballSizeDp = d.ballSizeDp,
            panelWidthFraction = d.panelWidthFraction,
            panelFontScale = d.panelFontScale,
            capsuleHeightDp = d.capsuleHeightDp,
            buttonLayout = d.buttonLayout,
            textOrder = d.textOrder,
            panelCornerDp = d.panelCornerDp,
            panelOpacity = d.panelOpacity
        )
    }

    /** 只恢复玻璃效果相关字段，其余设置保留。 */
    fun resetGlass() = update { current ->
        val d = Settings.DEFAULT
        current.copy(
            glassMode = d.glassMode,
            glassRefractionDp = d.glassRefractionDp,
            glassEdgeBandDp = d.glassEdgeBandDp,
            glassBlurDp = d.glassBlurDp,
            glassDispersionDp = d.glassDispersionDp,
            glassTintOpacity = d.glassTintOpacity,
            glassRimStrength = d.glassRimStrength,
            glassMagnify = d.glassMagnify,
            glassSpringStiffness = d.glassSpringStiffness,
            glassSpringDamping = d.glassSpringDamping,
            glassInertia = d.glassInertia,
            glassLensSize = d.glassLensSize,
            glassLensCorner = d.glassLensCorner
        )
    }

    private fun readFrom(p: SharedPreferences): Settings {
        val d = Settings.DEFAULT
        return Settings(
            accentColor = p.getInt(KEY_ACCENT, d.accentColor),
            overlayFollowApp = p.getBoolean(KEY_OVERLAY_FOLLOW, d.overlayFollowApp),
            overlayAccentColor = p.getInt(KEY_OVERLAY_ACCENT, d.overlayAccentColor),
            ballSizeDp = p.getInt(KEY_BALL_SIZE, d.ballSizeDp),
            panelWidthFraction = p.getFloat(KEY_PANEL_WIDTH, d.panelWidthFraction),
            panelFontScale = p.getFloat(KEY_PANEL_FONT, d.panelFontScale),
            capsuleHeightDp = p.getInt(KEY_CAPSULE_HEIGHT, d.capsuleHeightDp),
            buttonLayout = p.getInt(KEY_BUTTON_LAYOUT, d.buttonLayout),
            textOrder = p.getInt(KEY_TEXT_ORDER, d.textOrder),
            panelCornerDp = p.getInt(KEY_PANEL_CORNER, d.panelCornerDp),
            panelOpacity = p.getFloat(KEY_PANEL_OPACITY, d.panelOpacity),
            speechRate = p.getFloat(KEY_SPEECH_RATE, d.speechRate),
            speechPitch = p.getFloat(KEY_SPEECH_PITCH, d.speechPitch),
            autoRead = p.getBoolean(KEY_AUTO_READ, d.autoRead),
            ocrIntervalMs = p.getInt(KEY_OCR_INTERVAL, d.ocrIntervalMs),
            hapticsEnabled = p.getBoolean(KEY_HAPTICS, d.hapticsEnabled),
            autoExpandPanel = p.getBoolean(KEY_AUTO_EXPAND, d.autoExpandPanel),
            defaultMemoryMode = p.getBoolean(KEY_DEFAULT_MEMORY, d.defaultMemoryMode),
            keepScreenOn = p.getBoolean(KEY_KEEP_SCREEN_ON, d.keepScreenOn),
            glassMode = p.getInt(KEY_GLASS_MODE, d.glassMode),
            glassRefractionDp = p.getFloat(KEY_GLASS_REFRACTION, d.glassRefractionDp),
            glassEdgeBandDp = p.getFloat(KEY_GLASS_EDGE_BAND, d.glassEdgeBandDp),
            glassBlurDp = p.getFloat(KEY_GLASS_BLUR, d.glassBlurDp),
            glassDispersionDp = p.getFloat(KEY_GLASS_DISPERSION, d.glassDispersionDp),
            glassTintOpacity = p.getFloat(KEY_GLASS_TINT, d.glassTintOpacity),
            glassRimStrength = p.getFloat(KEY_GLASS_RIM, d.glassRimStrength),
            glassMagnify = p.getFloat(KEY_GLASS_MAGNIFY, d.glassMagnify),
            glassSpringStiffness = p.getFloat(KEY_GLASS_STIFFNESS, d.glassSpringStiffness),
            glassSpringDamping = p.getFloat(KEY_GLASS_DAMPING, d.glassSpringDamping),
            glassInertia = p.getFloat(KEY_GLASS_INERTIA, d.glassInertia),
            glassLensSize = p.getFloat(KEY_GLASS_LENS_SIZE, d.glassLensSize),
            glassLensCorner = p.getFloat(KEY_GLASS_LENS_CORNER, d.glassLensCorner)
        )
    }

    private fun writeTo(p: SharedPreferences, s: Settings) {
        p.edit()
            .putInt(KEY_ACCENT, s.accentColor)
            .putBoolean(KEY_OVERLAY_FOLLOW, s.overlayFollowApp)
            .putInt(KEY_OVERLAY_ACCENT, s.overlayAccentColor)
            .putInt(KEY_BALL_SIZE, s.ballSizeDp)
            .putFloat(KEY_PANEL_WIDTH, s.panelWidthFraction)
            .putFloat(KEY_PANEL_FONT, s.panelFontScale)
            .putInt(KEY_CAPSULE_HEIGHT, s.capsuleHeightDp)
            .putInt(KEY_BUTTON_LAYOUT, s.buttonLayout)
            .putInt(KEY_TEXT_ORDER, s.textOrder)
            .putInt(KEY_PANEL_CORNER, s.panelCornerDp)
            .putFloat(KEY_PANEL_OPACITY, s.panelOpacity)
            .putFloat(KEY_SPEECH_RATE, s.speechRate)
            .putFloat(KEY_SPEECH_PITCH, s.speechPitch)
            .putBoolean(KEY_AUTO_READ, s.autoRead)
            .putInt(KEY_OCR_INTERVAL, s.ocrIntervalMs)
            .putBoolean(KEY_HAPTICS, s.hapticsEnabled)
            .putBoolean(KEY_AUTO_EXPAND, s.autoExpandPanel)
            .putBoolean(KEY_DEFAULT_MEMORY, s.defaultMemoryMode)
            .putBoolean(KEY_KEEP_SCREEN_ON, s.keepScreenOn)
            .putInt(KEY_GLASS_MODE, s.glassMode)
            .putFloat(KEY_GLASS_REFRACTION, s.glassRefractionDp)
            .putFloat(KEY_GLASS_EDGE_BAND, s.glassEdgeBandDp)
            .putFloat(KEY_GLASS_BLUR, s.glassBlurDp)
            .putFloat(KEY_GLASS_DISPERSION, s.glassDispersionDp)
            .putFloat(KEY_GLASS_TINT, s.glassTintOpacity)
            .putFloat(KEY_GLASS_RIM, s.glassRimStrength)
            .putFloat(KEY_GLASS_MAGNIFY, s.glassMagnify)
            .putFloat(KEY_GLASS_STIFFNESS, s.glassSpringStiffness)
            .putFloat(KEY_GLASS_DAMPING, s.glassSpringDamping)
            .putFloat(KEY_GLASS_INERTIA, s.glassInertia)
            .putFloat(KEY_GLASS_LENS_SIZE, s.glassLensSize)
            .putFloat(KEY_GLASS_LENS_CORNER, s.glassLensCorner)
            .apply()
    }

    private const val KEY_ACCENT = "accent_color"
    private const val KEY_OVERLAY_FOLLOW = "overlay_follow_app"
    private const val KEY_OVERLAY_ACCENT = "overlay_accent_color"
    private const val KEY_BALL_SIZE = "ball_size_dp"
    private const val KEY_PANEL_WIDTH = "panel_width_fraction"
    private const val KEY_PANEL_FONT = "panel_font_scale"
    private const val KEY_CAPSULE_HEIGHT = "capsule_height_dp"
    private const val KEY_BUTTON_LAYOUT = "button_layout"
    private const val KEY_TEXT_ORDER = "text_order"
    private const val KEY_PANEL_CORNER = "panel_corner_dp"
    private const val KEY_PANEL_OPACITY = "panel_opacity"
    private const val KEY_SPEECH_RATE = "speech_rate"
    private const val KEY_SPEECH_PITCH = "speech_pitch"
    private const val KEY_AUTO_READ = "auto_read"
    private const val KEY_OCR_INTERVAL = "ocr_interval_ms"
    private const val KEY_HAPTICS = "haptics_enabled"
    private const val KEY_AUTO_EXPAND = "auto_expand_panel"
    private const val KEY_DEFAULT_MEMORY = "default_memory_mode"
    private const val KEY_KEEP_SCREEN_ON = "keep_screen_on"
    private const val KEY_GLASS_MODE = "glass_mode"
    private const val KEY_GLASS_REFRACTION = "glass_refraction_dp"
    private const val KEY_GLASS_EDGE_BAND = "glass_edge_band_dp"
    private const val KEY_GLASS_BLUR = "glass_blur_dp"
    private const val KEY_GLASS_DISPERSION = "glass_dispersion_dp"
    private const val KEY_GLASS_TINT = "glass_tint_opacity"
    private const val KEY_GLASS_RIM = "glass_rim_strength"
    private const val KEY_GLASS_MAGNIFY = "glass_magnify"
    private const val KEY_GLASS_STIFFNESS = "glass_spring_stiffness"
    private const val KEY_GLASS_DAMPING = "glass_spring_damping"
    private const val KEY_GLASS_INERTIA = "glass_inertia"
    private const val KEY_GLASS_LENS_SIZE = "glass_lens_size"
    private const val KEY_GLASS_LENS_CORNER = "glass_lens_corner"
}

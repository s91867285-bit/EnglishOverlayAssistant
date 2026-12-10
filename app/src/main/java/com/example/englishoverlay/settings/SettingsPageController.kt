package com.example.englishoverlay.settings

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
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
import com.example.englishoverlay.common.ThemeAccent
import com.example.englishoverlay.common.applyPressFeedback
import com.example.englishoverlay.ocr.OcrDebugActivity
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * 设置页控制器（底部胶囊内嵌页）：应用主题色 / 悬浮窗外观 / 朗读与识别 / 关于。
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

    private val seekAccentHue: SeekBar = root.findViewById(R.id.seekAccentHue)
    private val tvAccentHex: TextView = root.findViewById(R.id.tvAccentHex)
    private val llOverlayPresets: LinearLayout = root.findViewById(R.id.llOverlayPresets)
    private val switchOcrDebug: SwitchCompat =
        root.findViewById(R.id.switchSettingsOcrDebug)

    init {
        setupAccentPresets()
        setupHueSlider()
        setupOverlayPresets()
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

    /** 进入设置页时调用：同步 OCR 调试开关（可能在 AI设置页改过）并回填最新设置。 */
    fun onResume() {
        if (destroyed) return
        refresh(AppSettings.current)
        syncOcrDebugSwitch()
    }

    fun onDestroy() {
        destroyed = true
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

    private fun buildPresetDots(
        container: LinearLayout,
        onPick: (com.example.englishoverlay.common.AccentPreset) -> Unit
    ): List<PresetDot> {
        val density = activity.resources.displayMetrics.density
        return ThemeAccent.PRESETS.map { preset ->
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
            container.addView(cell)
            PresetDot(cell, ring, preset.color, preset.name)
        }
    }

    /** 色相滑杆：彩虹轨道 + 当前色圆点 thumb，自管颜色跳过主题遍历。 */
    private fun setupHueSlider() {
        seekAccentHue.tag = ThemeAccent.TAG_SKIP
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
            .setMessage("主题色、悬浮窗外观、朗读与识别设置都会恢复默认，记忆库与 AI 配置不受影响。确定恢复？")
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
}

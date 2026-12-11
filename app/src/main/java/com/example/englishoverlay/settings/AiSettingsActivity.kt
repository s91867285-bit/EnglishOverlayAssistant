package com.example.englishoverlay.settings

import android.content.Intent
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.appcompat.widget.SwitchCompat
import androidx.lifecycle.lifecycleScope
import com.example.englishoverlay.R
import com.example.englishoverlay.ai.AIConfig
import com.example.englishoverlay.ai.AIConfigStore
import com.example.englishoverlay.ai.validateBaseUrl
import com.example.englishoverlay.ai.AIProviderType
import com.example.englishoverlay.ai.AIService
import com.example.englishoverlay.ai.AIQuotaService
import com.example.englishoverlay.ai.AIUsageStore
import com.example.englishoverlay.ai.QuotaResult
import com.example.englishoverlay.common.AppSettings
import com.example.englishoverlay.common.applyKeepScreenOnSetting
import com.example.englishoverlay.common.AppState
import com.example.englishoverlay.common.ThemeAccent
import com.example.englishoverlay.common.applyStatusBarTopInset
import com.example.englishoverlay.common.hapticIfEnabled
import com.example.englishoverlay.ocr.OcrDebugActivity
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/**
 * 薄壳：独立打开时 setContentView 原布局并创建 [AiSettingsController]，
 * 行为与改造前一致；主界面内嵌时直接 inflate 同一布局创建控制器即可。
 */
class AiSettingsActivity : AppCompatActivity() {

    private var controller: AiSettingsController? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_ai_settings)
        // 独立打开时标题避开状态栏；内嵌时由主界面给容器加同一 inset，不叠加。
        findViewById<View>(android.R.id.content).applyStatusBarTopInset()
        controller = AiSettingsController(
            this,
            findViewById(android.R.id.content),
            showBackButton = true
        ) { finish() }
        AppSettings.init(this)
        ThemeAccent.applyToTree(
            findViewById(android.R.id.content), AppSettings.current.accentColor
        )
    }

    override fun onResume() {
        super.onResume()
        applyKeepScreenOnSetting()
        controller?.onResume()
        AppSettings.init(this)
        ThemeAccent.applyToTree(
            findViewById(android.R.id.content), AppSettings.current.accentColor
        )
    }

    override fun onDestroy() {
        controller?.onDestroy()
        controller = null
        super.onDestroy()
    }
}

/**
 * AI 设置控制器（可内嵌）：构造时完成原 AiSettingsActivity.onCreate 的全部初始化。
 * 原 Activity 无 onResume/onDestroy 逻辑，故此处为空实现，仅为与记忆库对称、
 * 方便宿主无条件转发；表单状态随 root 视图存活，宿主保留 root 即可保留未保存输入。
 * @param activity 宿主 Activity（上下文 / lifecycleScope 来源）
 * @param root 已 inflate 的 activity_ai_settings 根视图（或其祖先容器）
 * @param showBackButton 是否显示返回箭头：内嵌同级 Tab 时 false（大标题与主控/工具/说明同级，
 * 系统返回键由主界面处理回主控）；独立 Activity 打开时 true（二级页）。
 * @param onBack 返回动作（独立打开时为 finish()，内嵌时由主界面切回）
 */
class AiSettingsController(
    private val activity: AppCompatActivity,
    private val root: View,
    private val showBackButton: Boolean = false,
    /**
     * 主界面预加载本页时为 true：构造时不把 API Key 回填进输入框
     * （预加载页不在用户眼前，Key 不必常驻视图层级/截图面），
     * 用户真正进入本页（onResume）时再填。独立打开为 false，立即填。
     */
    private val deferKeyFill: Boolean = false,
    private val onBack: () -> Unit
) {

    /** V5.9 销毁标志：快速切页/退出后异步回调凭此放弃改写表单。 */
    private var destroyed = false

    /** Key 是否已回填进输入框（延迟回填只做一次，不覆盖用户未保存的修改）。 */
    private var keyFilled = false

    /** 已保存配置的表单快照（脏标记基准）；与当前表单不一致即有未保存修改。 */
    private var savedSnapshot: String? = null

    /**
     * 进入本页时调用（内嵌切页/滑动预览到本页、独立打开 onResume）：
     * 延迟回填的 Key 在此填入。幂等，重复调用不覆盖未保存修改。
     */
    fun onResume() {
        if (destroyed) return
        // V8.8 防闪退：进页回填/额度刷新异常降级，页面保持可进。
        runCatching { onResumeInternal() }
    }

    private fun onResumeInternal() {
        // OCR 调试开关与设置页共用同一数据源，进页即同步（设置页可能改过）。
        root.findViewById<SwitchCompat>(R.id.switchOcrDebug)?.let { switch ->
            if (switch.isChecked != AppState.ocrDebugEnabled.value) {
                // 直接赋值会触发监听并回写同一值，无副作用；震动只在用户拨动时由监听处理，
                // 此处同步赋值同样会走监听震动一次，故先摘监听再恢复。
                switch.setOnCheckedChangeListener(null)
                switch.isChecked = AppState.ocrDebugEnabled.value
                switch.setOnCheckedChangeListener { view, checked ->
                    view.hapticIfEnabled()
                    AppState.ocrDebugEnabled.value = checked
                    activity.getSharedPreferences("debug", android.content.Context.MODE_PRIVATE)
                        .edit().putBoolean("ocr_debug", checked).apply()
                    if (!checked) {
                        AppState.ocrDebugBitmap?.recycle()
                        AppState.ocrDebugBitmap = null
                    }
                }
            }
        }
        if (keyFilled) {
            refreshQuota(manual = false)
            return
        }
        keyFilled = true
        val stored = AIConfigStore(activity).load()
        initializing = true
        etApiKey.setText(stored.apiKey)
        initializing = false
        // 回填的是已保存值，不算未保存修改：同步更新脏标记基准中的 Key。
        savedSnapshot = snapshotOf(stored)
        updateStatusBadge()
        updateClearKeyState()
        updateDirtyHint()
        refreshQuota(manual = false)
    }

    /** 原 Activity 无 onDestroy 逻辑（无 TTS/订阅需释放）；幂等置标志。 */
    fun onDestroy() {
        destroyed = true
    }

    private lateinit var spinnerProvider: Spinner
    private lateinit var etBaseUrl: EditText
    private lateinit var etApiKey: EditText
    private lateinit var etModel: EditText
    private lateinit var etTimeout: EditText
    private lateinit var etMaxTokens: EditText
    private lateinit var seekTemperature: SeekBar
    private lateinit var tvTemperature: TextView
    private lateinit var switchAiEnabled: SwitchCompat
    private lateinit var btnTestConnection: Button
    private lateinit var btnClearKey: Button
    private lateinit var tvAiTestResult: TextView
    private lateinit var tvCurrentModel: TextView
    private lateinit var tvAiStatus: TextView
    private lateinit var ivAiStatusDot: ImageView
    private lateinit var llAiTestResult: View
    private lateinit var ivAiTestDot: ImageView
    private lateinit var tvUnsavedHint: TextView
    private lateinit var tvQuotaProvider: TextView
    private lateinit var tvQuotaBalance: TextView
    private lateinit var tvQuotaDetail: TextView
    private lateinit var tvQuotaUsage: TextView
    private lateinit var tvQuotaUpdated: TextView
    private lateinit var btnRefreshQuota: Button
    private lateinit var btnQuotaLink: Button
    private var quotaLinkUrl: String? = null
    private var quotaLoading = false
    private var lastQuotaFetchAt = 0L
    private var lastQuotaProvider: AIProviderType? = null
    private var keyVisible = false

    private val providers = AIProviderType.values().toList()

    /** 首次填充表单时不触发“切换服务商自动填充”，避免覆盖已保存的自定义 URL/模型。 */
    private var initializing = true
    private var lastProvider: AIProviderType? = null

    init {
        spinnerProvider = root.findViewById(R.id.spinnerProvider)
        etBaseUrl = root.findViewById(R.id.etBaseUrl)
        etApiKey = root.findViewById(R.id.etApiKey)
        etModel = root.findViewById(R.id.etModel)
        etTimeout = root.findViewById(R.id.etTimeout)
        etMaxTokens = root.findViewById(R.id.etMaxTokens)
        seekTemperature = root.findViewById(R.id.seekTemperature)
        tvTemperature = root.findViewById(R.id.tvTemperature)
        switchAiEnabled = root.findViewById(R.id.switchAiEnabled)
        btnTestConnection = root.findViewById(R.id.btnTestConnection)
        btnClearKey = root.findViewById(R.id.btnClearKey)
        tvAiTestResult = root.findViewById(R.id.tvAiTestResult)
        tvCurrentModel = root.findViewById(R.id.tvCurrentModel)
        tvAiStatus = root.findViewById(R.id.tvAiStatus)
        ivAiStatusDot = root.findViewById(R.id.ivAiStatusDot)
        llAiTestResult = root.findViewById(R.id.llAiTestResult)
        ivAiTestDot = root.findViewById(R.id.ivAiTestDot)
        tvUnsavedHint = root.findViewById(R.id.tvUnsavedHint)
        tvQuotaProvider = root.findViewById(R.id.tvQuotaProvider)
        tvQuotaBalance = root.findViewById(R.id.tvQuotaBalance)
        tvQuotaDetail = root.findViewById(R.id.tvQuotaDetail)
        tvQuotaUsage = root.findViewById(R.id.tvQuotaUsage)
        tvQuotaUpdated = root.findViewById(R.id.tvQuotaUpdated)
        btnRefreshQuota = root.findViewById(R.id.btnRefreshQuota)
        btnQuotaLink = root.findViewById(R.id.btnQuotaLink)
        btnRefreshQuota.setOnClickListener { refreshQuota(manual = true) }
        btnQuotaLink.setOnClickListener {
            quotaLinkUrl?.let { url ->
                runCatching {
                    activity.startActivity(
                        Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url))
                    )
                }.onFailure {
                    Toast.makeText(activity, "无法打开浏览器", Toast.LENGTH_SHORT).show()
                }
            }
        }
        // Key 输入框不进 savedState、不参与自动填充：旋转/进程重建后
        // 不把明文 Key 写进系统保存的视图状态。XML 同步声明，此处兜底。
        etApiKey.isSaveEnabled = false
        etApiKey.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        setupChrome()

        spinnerProvider.adapter = ArrayAdapter(
            activity,
            R.layout.item_spinner,
            providers.map { it.displayName }
        ).apply { setDropDownViewResource(R.layout.item_spinner_dropdown) }
        spinnerProvider.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(
                parent: AdapterView<*>?, view: View?, position: Int, id: Long
            ) {
                val provider = providers.getOrNull(position) ?: return
                if (initializing || provider == lastProvider) {
                    lastProvider = provider
                    return
                }
                lastProvider = provider
                applyProviderDefaults(provider)
                updateDirtyHint()
                refreshQuota(manual = false)
            }

            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }

        seekTemperature.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                updateTemperatureLabel()
                if (!initializing) updateDirtyHint()
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })

        val switchOcrDebug = root.findViewById<SwitchCompat>(R.id.switchOcrDebug)
        switchOcrDebug.isChecked = AppState.ocrDebugEnabled.value
        switchOcrDebug.setOnCheckedChangeListener { view, checked ->
            view.hapticIfEnabled()
            AppState.ocrDebugEnabled.value = checked
            activity.getSharedPreferences("debug", android.content.Context.MODE_PRIVATE).edit()
                .putBoolean("ocr_debug", checked).apply()
            if (!checked) {
                AppState.ocrDebugBitmap?.recycle()
                AppState.ocrDebugBitmap = null
            }
        }
        root.findViewById<Button>(R.id.btnOcrDebug).setOnClickListener {
            activity.startActivity(Intent(activity, OcrDebugActivity::class.java))
        }
        btnTestConnection.setOnClickListener { testConnection() }
        root.findViewById<Button>(R.id.btnSaveAi).setOnClickListener { save() }
        btnClearKey.setOnClickListener { confirmClearKey() }

        loadIntoForm(AIConfigStore(activity).load())
    }

    private fun loadIntoForm(config: AIConfig) {
        initializing = true
        val index = providers.indexOf(config.provider).coerceAtLeast(0)
        lastProvider = providers[index]
        spinnerProvider.setSelection(index)
        switchAiEnabled.isChecked = config.enabled
        etBaseUrl.setText(config.baseUrl)
        // 预加载时不回填 Key（进入本页 onResume 再填）；其余字段照常。
        if (deferKeyFill) {
            keyFilled = false
            etApiKey.setText("")
        } else {
            keyFilled = true
            etApiKey.setText(config.apiKey)
        }
        etModel.setText(config.model)
        etTimeout.setText(config.timeoutSec.toString())
        etMaxTokens.setText(config.maxTokens.toString())
        seekTemperature.progress = (config.temperature * 10).toInt().coerceIn(0, 20)
        updateTemperatureLabel()
        updateCurrentModel(config)
        initializing = false
        savedSnapshot = snapshotOf(config)
        updateStatusBadge()
        updateClearKeyState()
        updateDirtyHint()
    }

    /** 表单快照：字段拼接比对即可，不做结构化比较。 */
    private fun snapshotOf(config: AIConfig): String = listOf(
        config.provider.name, config.enabled.toString(), config.baseUrl.trim().trimEnd('/'),
        config.apiKey.trim(), config.model.trim(), config.timeoutSec.toString(),
        config.maxTokens.toString(),
        ((config.temperature * 10).toInt().coerceIn(0, 20)).toString()
    ).joinToString("|")

    private fun formSnapshot(): String = listOf(
        providers.getOrNull(spinnerProvider.selectedItemPosition)?.name.orEmpty(),
        switchAiEnabled.isChecked.toString(),
        etBaseUrl.text.toString().trim().trimEnd('/'),
        etApiKey.text.toString().trim(),
        etModel.text.toString().trim(),
        etTimeout.text.toString().trim(),
        etMaxTokens.text.toString().trim(),
        seekTemperature.progress.toString()
    ).joinToString("|")

    /** 有未保存修改时在底部栏上方常驻提示（简单脏标记，不拦截切页）。 */
    private fun updateDirtyHint() {
        if (!::tvUnsavedHint.isInitialized) return
        val dirty = savedSnapshot != null && formSnapshot() != savedSnapshot
        tvUnsavedHint.visibility = if (dirty) View.VISIBLE else View.GONE
    }

    private fun isDirty(): Boolean =
        savedSnapshot != null && formSnapshot() != savedSnapshot

    /** 无 API Key 时「清除密钥」置灰不可点，避免空状态下弹无意义确认框。 */
    private fun updateClearKeyState() {
        if (!::btnClearKey.isInitialized || !::etApiKey.isInitialized) return
        val hasKey = if (keyFilled) {
            etApiKey.text.toString().isNotBlank()
        } else {
            AIConfigStore(activity).load().apiKey.isNotBlank()
        }
        btnClearKey.isEnabled = hasKey
        btnClearKey.alpha = if (hasKey) 1f else 0.35f
    }

    /** 切换服务商时自动填充默认 URL/模型；自定义保留当前填写内容供编辑。 */
    private fun applyProviderDefaults(provider: AIProviderType) {
        if (provider == AIProviderType.CUSTOM) {
            setTestResult("已切换为自定义：请填写 Base URL 与模型（OpenAI 兼容协议）。")
            return
        }
        etBaseUrl.setText(provider.defaultBaseUrl)
        etModel.setText(provider.defaultModel)
        setTestResult(
            if (provider == AIProviderType.DOUBAO) {
                "已填充豆包默认地址；模型处请填火山引擎推理接入点 ID（形如 ep-xxxx）。"
            } else {
                "已填充 ${provider.displayName} 的默认地址与模型，可按需修改。"
            }
        )
    }

    private fun updateTemperatureLabel() {
        tvTemperature.text =
            String.format(Locale.US, "%.1f", seekTemperature.progress / 10.0)
    }

    private fun updateCurrentModel(config: AIConfig) {
        tvCurrentModel.text =
            config.provider.displayName + " / " + config.model.ifBlank { "未填写" }
    }

    /** 状态徽章按当前表单状态显示：未配置 Key 优先，其次启用/未启用。 */
    private fun updateStatusBadge() {
        // Key 尚未回填（预加载）时按已保存配置判断，不误报「未配置」。
        val keyBlank = if (keyFilled) {
            etApiKey.text.toString().isBlank()
        } else {
            AIConfigStore(activity).load().apiKey.isBlank()
        }
        // 未配置态用当前主题色（不用资源黄铜，换主题后刷新徽章不露黄铜）。
        val (label, dot, color) = when {
            keyBlank ->
                Triple("未配置 Key", R.drawable.dot_accent, ThemeAccent.current.accent)
            switchAiEnabled.isChecked ->
                Triple("已启用", R.drawable.dot_mint,
                    ContextCompat.getColor(activity, R.color.mint))
            else -> Triple("未启用", R.drawable.dot_gray,
                ContextCompat.getColor(activity, R.color.text_2))
        }
        tvAiStatus.text = label
        tvAiStatus.setTextColor(color)
        ivAiStatusDot.setImageResource(dot)
        if (keyBlank) {
            ThemeAccent.applyToTree(ivAiStatusDot, AppSettings.current.accentColor)
        }
    }

    private enum class ResultState { INFO, SUCCESS, ERROR }

    private fun setTestResult(message: String, state: ResultState = ResultState.INFO) {
        tvAiTestResult.text = message
        llAiTestResult.visibility = if (message.isBlank()) View.GONE else View.VISIBLE
        ivAiTestDot.setImageResource(
            when (state) {
                ResultState.INFO -> R.drawable.dot_ice
                ResultState.SUCCESS -> R.drawable.dot_mint
                ResultState.ERROR -> R.drawable.dot_danger
            }
        )
        tvAiTestResult.setTextColor(
            ContextCompat.getColor(
                activity,
                if (state == ResultState.ERROR) R.color.danger else R.color.text_2
            )
        )
    }

    private fun confirmClearKey() {
        val dialog = AlertDialog.Builder(activity)
            .setTitle("清除密钥")
            .setMessage("将清除本机保存的 API Key，其他设置保留。确定清除？")
            .setNegativeButton("取消", null)
            .setPositiveButton("清除") { _, _ -> clearKey() }
            .show()
        dialog.window?.decorView?.let {
            ThemeAccent.applyToTree(it, AppSettings.current.accentColor)
        }
        dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            ?.setTextColor(ContextCompat.getColor(activity, R.color.danger))
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE)
            ?.setTextColor(ContextCompat.getColor(activity, R.color.text_2))
    }

    /** 纯视觉接线：返回、整行开关、Key 显隐、折叠区、风险说明、底部栏 inset、按压反馈。 */
    private fun setupChrome() {
        root.findViewById<ImageButton>(R.id.btnBackAi).apply {
            visibility = if (showBackButton) View.VISIBLE else View.GONE
            setOnClickListener { onBack() }
        }
        // 内嵌时标题贴齐左边缘与其它 Tab 大标题同位置；独立打开时与返回箭头留 2dp 间距。
        root.findViewById<View>(R.id.llAiTitle).let { title ->
            (title.layoutParams as? ViewGroup.MarginLayoutParams)?.let { lp ->
                lp.marginStart =
                    if (showBackButton) (2 * activity.resources.displayMetrics.density).toInt() else 0
                title.layoutParams = lp
            }
        }

        switchAiEnabled.setOnCheckedChangeListener { view, _ ->
            if (!initializing) {
                view.hapticIfEnabled()
                updateDirtyHint()
            }
            updateStatusBadge()
        }
        root.findViewById<View>(R.id.llAiEnabledRow).setOnClickListener {
            switchAiEnabled.isChecked = !switchAiEnabled.isChecked
        }
        root.findViewById<View>(R.id.llOcrDebugRow).setOnClickListener {
            val switch = root.findViewById<SwitchCompat>(R.id.switchOcrDebug)
            switch.isChecked = !switch.isChecked
        }

        etApiKey.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                updateStatusBadge()
                updateClearKeyState()
                if (!initializing) updateDirtyHint()
            }
        })
        // 其余文本字段改动同样点亮未保存提示。
        val dirtyWatcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                if (!initializing) updateDirtyHint()
            }
        }
        listOf(etBaseUrl, etModel, etTimeout, etMaxTokens)
            .forEach { it.addTextChangedListener(dirtyWatcher) }

        val btnEye = root.findViewById<ImageButton>(R.id.btnToggleKeyVisibility)
        btnEye.setOnClickListener {
            keyVisible = !keyVisible
            val selection = etApiKey.selectionStart.coerceAtLeast(0)
            etApiKey.inputType = if (keyVisible) {
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            } else {
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            }
            etApiKey.setSelection(selection.coerceAtMost(etApiKey.text.length))
            btnEye.setImageResource(if (keyVisible) R.drawable.ic_eye_off else R.drawable.ic_eye)
            btnEye.contentDescription = if (keyVisible) "隐藏 API Key" else "显示 API Key"
        }

        val advancedContent = root.findViewById<View>(R.id.llAdvancedContent)
        val chevron = root.findViewById<ImageView>(R.id.ivAdvancedChevron)
        root.findViewById<View>(R.id.llAdvancedHeader).setOnClickListener {
            val expand = advancedContent.visibility != View.VISIBLE
            advancedContent.visibility = if (expand) View.VISIBLE else View.GONE
            chevron.animate().rotation(if (expand) 180f else 0f).setDuration(180).start()
        }

        val tvRisk = root.findViewById<TextView>(R.id.tvAiRisk)
        val btnRisk = root.findViewById<Button>(R.id.btnToggleRisk)
        btnRisk.setOnClickListener {
            val expand = tvRisk.visibility != View.VISIBLE
            tvRisk.visibility = if (expand) View.VISIBLE else View.GONE
            btnRisk.text = if (expand) "收起完整说明" else "查看完整说明"
        }

        // 底部固定栏避开手势条：把系统栏 bottom inset 加到内边距上。
        val bottomBar = root.findViewById<View>(R.id.llBottomBar)
        val basePadding = bottomBar.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(bottomBar) { view, insets ->
            val bottom = insets.getInsets(WindowInsetsCompat.Type.systemBars()).bottom
            view.setPadding(
                view.paddingLeft, view.paddingTop, view.paddingRight, basePadding + bottom
            )
            insets
        }

        attachPressFeedback(root)
    }

    /** 按下轻缩 0.98、松手回弹；不消费触摸，点击照常触发。 */
    private fun attachPressFeedback(view: View) {
        if (view is Button || view is ImageButton ||
            view.id == R.id.llAiEnabledRow || view.id == R.id.llOcrDebugRow ||
            view.id == R.id.llAdvancedHeader
        ) {
            view.setOnTouchListener { v, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN ->
                        v.animate().scaleX(0.98f).scaleY(0.98f).setDuration(90).start()
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                        v.animate().scaleX(1f).scaleY(1f).setDuration(160).start()
                }
                false
            }
        }
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) attachPressFeedback(view.getChildAt(i))
        }
    }

    /** 从表单构建配置；校验失败时返回 null 并把原因写到结果区。 */
    private fun readForm(): AIConfig? {
        val provider = providers[spinnerProvider.selectedItemPosition.coerceIn(0, providers.lastIndex)]
        val baseUrl = etBaseUrl.text.toString().trim().trimEnd('/')
        val apiKey = etApiKey.text.toString().trim()
        val model = etModel.text.toString().trim()
        val timeout = etTimeout.text.toString().trim().toLongOrNull()
        val maxTokens = etMaxTokens.text.toString().trim().toIntOrNull()

        val problem = when {
            validateBaseUrl(baseUrl) != null -> validateBaseUrl(baseUrl)
            model.isBlank() -> "模型不能为空（豆包请填推理接入点 ID）"
            timeout == null || timeout !in 5..300 -> "超时需为 5–300 秒之间的整数"
            maxTokens == null || maxTokens !in 64..32768 -> "maxTokens 需为 64–32768 之间的整数"
            else -> null
        }
        if (problem != null) {
            setTestResult("无法保存：$problem", ResultState.ERROR)
            return null
        }
        return AIConfig(
            enabled = switchAiEnabled.isChecked,
            provider = provider,
            baseUrl = baseUrl,
            apiKey = apiKey,
            model = model,
            timeoutSec = timeout!!,
            maxTokens = maxTokens!!,
            temperature = seekTemperature.progress / 10.0
        )
    }

    private fun save() {
        val config = readForm() ?: return
        AIConfigStore(activity).save(config)
        // 让 AIService 立即读到新配置，无需重启 App。
        runCatching { AIService.init(activity) }
        updateCurrentModel(config)
        setTestResult(
            when {
                !config.enabled -> "已保存。AI 总开关未打开，将使用本地词典粗译。"
                config.apiKey.isBlank() -> "已保存，但尚未填写 API Key，AI 调用会失败。"
                else -> "已保存：${config.provider.displayName} / ${config.model}"
            },
            if (config.enabled && config.apiKey.isNotBlank()) {
                ResultState.SUCCESS
            } else {
                ResultState.INFO
            }
        )
        savedSnapshot = snapshotOf(config)
        updateDirtyHint()
        updateStatusBadge()
        Toast.makeText(activity, "AI设置已保存", Toast.LENGTH_SHORT).show()
        refreshQuota(manual = true)
    }

    private fun clearKey() {
        etApiKey.setText("")
        val stored = AIConfigStore(activity).load()
        val cleared = stored.copy(apiKey = "")
        AIConfigStore(activity).save(cleared)
        runCatching { AIService.init(activity) }
        updateCurrentModel(cleared)
        savedSnapshot = snapshotOf(cleared)
        updateDirtyHint()
        setTestResult("已清除本机保存的 API Key（其他设置保留）。如 Key 可能已泄露，请到服务商后台吊销。")
        updateStatusBadge()
        updateClearKeyState()
        Toast.makeText(activity, "密钥已清除", Toast.LENGTH_SHORT).show()
    }


    /** 当前表单配置（Key 未回填时用已保存 Key），供额度查询用。 */
    private fun quotaConfig(): AIConfig {
        val provider = providers.getOrNull(spinnerProvider.selectedItemPosition)
            ?: AIProviderType.DEEPSEEK
        val stored = AIConfigStore(activity).load()
        return stored.copy(
            provider = provider,
            baseUrl = etBaseUrl.text.toString().trim().trimEnd('/'),
            apiKey = if (keyFilled) etApiKey.text.toString().trim() else stored.apiKey
        )
    }

    private fun updateQuotaUsage(config: AIConfig) {
        val stats = AIUsageStore.stats(activity, config.provider)
        tvQuotaUsage.text =
            "本机用量（${config.provider.displayName}，V8.0 起记录）：今日 ${stats.todayCalls} 次" +
                "（成功 ${stats.todaySuccess} / 失败 ${stats.todayFailure}），估算 ${stats.todayEstTokens} token；" +
                "本月 ${stats.monthCalls} 次（成功 ${stats.monthSuccess} / 失败 ${stats.monthFailure}），" +
                "估算 ${stats.monthEstTokens} token"
    }

    /**
     * 刷新 API 额度：DeepSeek 走官方余额接口真实查询；其余服务商如实显示
     * 无余额接口 + 本地用量。自动刷新 60 秒内不重复（防频繁），手动不限。
     */
    private fun refreshQuota(manual: Boolean) {
        if (destroyed || !::tvQuotaBalance.isInitialized) return
        val config = quotaConfig()
        tvQuotaProvider.text = config.provider.displayName
        updateQuotaUsage(config)
        if (!AIQuotaService.supportsBalance(config)) {
            val unsupported = AIQuotaService.unsupportedFor(config)
            tvQuotaBalance.text = "无余额接口"
            tvQuotaDetail.text = unsupported.reason
            tvQuotaUpdated.text = ""
            quotaLinkUrl = unsupported.linkUrl
            btnQuotaLink.visibility = if (unsupported.linkUrl != null) View.VISIBLE else View.GONE
            unsupported.linkLabel?.let { btnQuotaLink.text = it }
            return
        }
        btnQuotaLink.visibility = View.GONE
        quotaLinkUrl = null
        if (config.apiKey.isBlank()) {
            tvQuotaBalance.text = "未配置 Key"
            tvQuotaDetail.text = "填写并保存 DeepSeek API Key 后可实时查询官方余额。"
            tvQuotaUpdated.text = ""
            return
        }
        val now = System.currentTimeMillis()
        if (quotaLoading) return
        if (!manual && lastQuotaProvider == config.provider && now - lastQuotaFetchAt < 60_000) return
        quotaLoading = true
        lastQuotaFetchAt = now
        lastQuotaProvider = config.provider
        btnRefreshQuota.isEnabled = false
        tvQuotaDetail.text = "正在查询 DeepSeek 官方余额…"
        activity.lifecycleScope.launch {
            val result = try {
                AIQuotaService.fetchQuota(config)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                QuotaResult.Failure("查询失败")
            }
            quotaLoading = false
            if (destroyed || activity.isDestroyed) return@launch
            btnRefreshQuota.isEnabled = true
            // 查询期间用户已切服务商：不把旧结果写到新服务商卡上。
            if (quotaConfig().provider != config.provider) {
                refreshQuota(manual = false)
                return@launch
            }
            updateQuotaUsage(config)
            when (result) {
                is QuotaResult.Balance -> {
                    val first = result.infos.firstOrNull()
                    tvQuotaBalance.text = if (first != null) {
                        "${first.currency} ${first.totalBalance}"
                    } else {
                        "—"
                    }
                    tvQuotaDetail.text = result.infos.joinToString("\n") { info ->
                        "${info.currency}：总余额 ${info.totalBalance}" +
                            "（赠送 ${info.grantedBalance} / 充值 ${info.toppedUpBalance}）"
                    } + if (result.isAvailable) "\n余额充足，可正常调用" else "\n余额不足，调用可能失败"
                    tvQuotaUpdated.text = "更新于 " + java.text.SimpleDateFormat(
                        "HH:mm:ss", Locale.US
                    ).format(java.util.Date(result.fetchedAtMs)) + "（DeepSeek 官方接口）"
                }
                is QuotaResult.Unsupported -> {
                    tvQuotaBalance.text = "无余额接口"
                    tvQuotaDetail.text = result.reason
                    tvQuotaUpdated.text = ""
                }
                is QuotaResult.Failure -> {
                    tvQuotaBalance.text = "查询失败"
                    tvQuotaDetail.text = result.message
                    tvQuotaUpdated.text = "更新于 " + java.text.SimpleDateFormat(
                        "HH:mm:ss", Locale.US
                    ).format(java.util.Date()) + "，点「刷新额度」重试"
                }
            }
        }
    }

    private fun testConnection() {
        val form = readForm() ?: return
        if (form.apiKey.isBlank()) {
            setTestResult("请先填写 API Key 再测试连接。", ResultState.ERROR)
            return
        }
        // 测试时临时视为启用，允许在打开总开关前先验证配置。
        val config = form.copy(enabled = true)
        btnTestConnection.isEnabled = false
        setTestResult("正在测试连接 ${config.provider.displayName} / ${config.model} …")
        val dirtyAtTest = isDirty()
        activity.lifecycleScope.launch {
            val result = try {
                AIService.testConnection(config)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Result.failure(e)
            }
            if (destroyed || activity.isDestroyed) return@launch
            btnTestConnection.isEnabled = true
            result.fold(
                onSuccess = {
                    setTestResult(
                        if (dirtyAtTest) {
                            "连接成功：$it。当前测的是未保存的配置，点「保存」后生效。"
                        } else {
                            "连接成功：$it（已保存的配置）。"
                        },
                        ResultState.SUCCESS
                    )
                },
                onFailure = {
                    setTestResult(
                        "连接失败：${it.message ?: it.javaClass.simpleName}",
                        ResultState.ERROR
                    )
                }
            )
        }
    }
}

package com.example.englishoverlay.settings

import com.example.englishoverlay.common.applyLiquidGlassPress

import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.lifecycle.lifecycleScope
import com.example.englishoverlay.R
import com.example.englishoverlay.ai.AIConfig
import com.example.englishoverlay.ai.AIConfigStore
import com.example.englishoverlay.ai.AIProviderType
import com.example.englishoverlay.ai.AIService
import com.example.englishoverlay.common.AppState
import com.example.englishoverlay.ocr.OcrDebugActivity
import java.util.Locale
import kotlinx.coroutines.launch

class AiSettingsActivity : AppCompatActivity() {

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
    private lateinit var tvAiTestResult: TextView
    private lateinit var tvCurrentModel: TextView

    private val providers = AIProviderType.values().toList()

    /** 首次填充表单时不触发“切换服务商自动填充”，避免覆盖已保存的自定义 URL/模型。 */
    private var initializing = true
    private var lastProvider: AIProviderType? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_ai_settings)
        applyLiquidGlassPress()

        spinnerProvider = findViewById(R.id.spinnerProvider)
        etBaseUrl = findViewById(R.id.etBaseUrl)
        etApiKey = findViewById(R.id.etApiKey)
        etModel = findViewById(R.id.etModel)
        etTimeout = findViewById(R.id.etTimeout)
        etMaxTokens = findViewById(R.id.etMaxTokens)
        seekTemperature = findViewById(R.id.seekTemperature)
        tvTemperature = findViewById(R.id.tvTemperature)
        switchAiEnabled = findViewById(R.id.switchAiEnabled)
        btnTestConnection = findViewById(R.id.btnTestConnection)
        tvAiTestResult = findViewById(R.id.tvAiTestResult)
        tvCurrentModel = findViewById(R.id.tvCurrentModel)

        spinnerProvider.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            providers.map { it.displayName }
        )
        spinnerProvider.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(
                parent: AdapterView<*>?, view: View?, position: Int, id: Long
            ) {
                val provider = providers[position]
                if (initializing || provider == lastProvider) {
                    lastProvider = provider
                    return
                }
                lastProvider = provider
                applyProviderDefaults(provider)
            }

            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }

        seekTemperature.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                updateTemperatureLabel()
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })

        val switchOcrDebug = findViewById<SwitchCompat>(R.id.switchOcrDebug)
        switchOcrDebug.isChecked = AppState.ocrDebugEnabled.value
        switchOcrDebug.setOnCheckedChangeListener { _, checked ->
            AppState.ocrDebugEnabled.value = checked
            getSharedPreferences("debug", MODE_PRIVATE).edit()
                .putBoolean("ocr_debug", checked).apply()
            if (!checked) {
                AppState.ocrDebugBitmap?.recycle()
                AppState.ocrDebugBitmap = null
            }
        }
        findViewById<Button>(R.id.btnOcrDebug).setOnClickListener {
            startActivity(Intent(this, OcrDebugActivity::class.java))
        }
        btnTestConnection.setOnClickListener { testConnection() }
        findViewById<Button>(R.id.btnSaveAi).setOnClickListener { save() }
        findViewById<Button>(R.id.btnClearKey).setOnClickListener { clearKey() }

        loadIntoForm(AIConfigStore(this).load())
    }

    private fun loadIntoForm(config: AIConfig) {
        initializing = true
        val index = providers.indexOf(config.provider).coerceAtLeast(0)
        lastProvider = providers[index]
        spinnerProvider.setSelection(index)
        switchAiEnabled.isChecked = config.enabled
        etBaseUrl.setText(config.baseUrl)
        etApiKey.setText(config.apiKey)
        etModel.setText(config.model)
        etTimeout.setText(config.timeoutSec.toString())
        etMaxTokens.setText(config.maxTokens.toString())
        seekTemperature.progress = (config.temperature * 10).toInt().coerceIn(0, 20)
        updateTemperatureLabel()
        updateCurrentModel(config)
        initializing = false
    }

    /** 切换服务商时自动填充默认 URL/模型；自定义保留当前填写内容供编辑。 */
    private fun applyProviderDefaults(provider: AIProviderType) {
        if (provider == AIProviderType.CUSTOM) {
            tvAiTestResult.text = "已切换为自定义：请填写 Base URL 与模型（OpenAI 兼容协议）。"
            return
        }
        etBaseUrl.setText(provider.defaultBaseUrl)
        etModel.setText(provider.defaultModel)
        tvAiTestResult.text = if (provider == AIProviderType.DOUBAO) {
            "已填充豆包默认地址；模型处请填火山引擎推理接入点 ID（形如 ep-xxxx）。"
        } else {
            "已填充 ${provider.displayName} 的默认地址与模型，可按需修改。"
        }
    }

    private fun updateTemperatureLabel() {
        tvTemperature.text =
            String.format(Locale.US, "温度：%.1f", seekTemperature.progress / 10.0)
    }

    private fun updateCurrentModel(config: AIConfig) {
        tvCurrentModel.text = buildString {
            append("当前模型：")
            append(config.provider.displayName)
            append(" / ")
            append(config.model.ifBlank { "未填写" })
            append(if (config.enabled) "（AI 已启用）" else "（AI 未启用）")
            append(if (config.apiKey.isBlank()) "，未配置 Key" else "，Key 已配置")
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
            baseUrl.isBlank() -> "Base URL 不能为空"
            !baseUrl.startsWith("https://") && !baseUrl.startsWith("http://") ->
                "Base URL 需以 https:// 开头"
            model.isBlank() -> "模型不能为空（豆包请填推理接入点 ID）"
            timeout == null || timeout !in 5..300 -> "超时需为 5–300 秒之间的整数"
            maxTokens == null || maxTokens !in 64..32768 -> "maxTokens 需为 64–32768 之间的整数"
            else -> null
        }
        if (problem != null) {
            tvAiTestResult.text = "无法保存：$problem"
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
        AIConfigStore(this).save(config)
        // 让 AIService 立即读到新配置，无需重启 App。
        runCatching { AIService.init(this) }
        updateCurrentModel(config)
        tvAiTestResult.text = when {
            !config.enabled -> "已保存。AI 总开关未打开，将使用本地词典粗译。"
            config.apiKey.isBlank() -> "已保存，但尚未填写 API Key，AI 调用会失败。"
            else -> "已保存：${config.provider.displayName} / ${config.model}"
        }
        Toast.makeText(this, "AI 设置已保存", Toast.LENGTH_SHORT).show()
    }

    private fun clearKey() {
        etApiKey.setText("")
        val stored = AIConfigStore(this).load()
        val cleared = stored.copy(apiKey = "")
        AIConfigStore(this).save(cleared)
        runCatching { AIService.init(this) }
        updateCurrentModel(cleared)
        tvAiTestResult.text = "已清除本机保存的 API Key（其他设置保留）。如 Key 可能已泄露，请到服务商后台吊销。"
        Toast.makeText(this, "密钥已清除", Toast.LENGTH_SHORT).show()
    }

    private fun testConnection() {
        val form = readForm() ?: return
        if (form.apiKey.isBlank()) {
            tvAiTestResult.text = "请先填写 API Key 再测试连接。"
            return
        }
        // 测试时临时视为启用，允许在打开总开关前先验证配置。
        val config = form.copy(enabled = true)
        btnTestConnection.isEnabled = false
        tvAiTestResult.text = "正在测试连接 ${config.provider.displayName} / ${config.model} …"
        lifecycleScope.launch {
            val result = runCatching { AIService.testConnection(config) }
                .getOrElse { Result.failure(it) }
            btnTestConnection.isEnabled = true
            tvAiTestResult.text = result.fold(
                onSuccess = { "连接成功：$it" },
                onFailure = { "连接失败：${it.message ?: it.javaClass.simpleName}" }
            )
        }
    }
}

package com.example.englishoverlay.ai

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.MessageDigest
import java.util.Collections
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException

enum class AIProviderType(val displayName: String, val defaultBaseUrl: String, val defaultModel: String) {
    OPENAI_COMPATIBLE("OpenAI 兼容", "https://api.openai.com/v1", "gpt-4o-mini"),
    DEEPSEEK("DeepSeek", "https://api.deepseek.com/v1", "deepseek-chat"),
    DOUBAO("豆包/火山引擎", "https://ark.cn-beijing.volces.com/api/v3", ""),
    GEMINI("Gemini", "https://generativelanguage.googleapis.com/v1beta", "gemini-3.5-flash-lite"),
    CLAUDE("Claude", "https://api.anthropic.com/v1", "claude-3-5-haiku-latest"),
    CUSTOM("自定义", "", "")
}

data class AIConfig(
    val enabled: Boolean = false,
    val provider: AIProviderType = AIProviderType.DEEPSEEK,
    val baseUrl: String = AIProviderType.DEEPSEEK.defaultBaseUrl,
    val apiKey: String = "",
    val model: String = AIProviderType.DEEPSEEK.defaultModel,
    val timeoutSec: Long = 30,
    val maxTokens: Int = 1024,
    val temperature: Double = 0.3
) {
    /** 数值字段钳制到设置页允许范围，防损坏/旧版本数据导致请求异常。 */
    fun sanitized(): AIConfig = copy(
        timeoutSec = timeoutSec.coerceIn(MIN_TIMEOUT_SEC, MAX_TIMEOUT_SEC),
        maxTokens = maxTokens.coerceIn(MIN_MAX_TOKENS, MAX_MAX_TOKENS),
        temperature = if (temperature.isNaN() || temperature.isInfinite()) 0.3
        else temperature.coerceIn(0.0, 2.0)
    )

    companion object {
        const val MIN_TIMEOUT_SEC = 5L
        const val MAX_TIMEOUT_SEC = 300L
        const val MIN_MAX_TOKENS = 64
        const val MAX_MAX_TOKENS = 32768
    }
}

/**
 * AI 配置存储：优先 EncryptedSharedPreferences，失败回退普通 prefs。
 *
 * 进程内缓存 prefs 实例与配置快照：不再每次 load 都新建 MasterKey 并解密；
 * save/clear 时同步更新/失效缓存。load 全面防御：类型异常/未知枚举回退默认值，
 * 数值钳制范围，绝不因损坏数据崩溃。
 */
class AIConfigStore(context: Context) {

    private val appContext: Context = context.applicationContext

    fun load(): AIConfig {
        cachedConfig?.let { return it }
        synchronized(lock) {
            cachedConfig?.let { return it }
            val prefs = prefsLocked()
            val provider = runCatching {
                AIProviderType.valueOf(prefs.getString(KEY_PROVIDER, null) ?: "")
            }.getOrDefault(AIProviderType.DEEPSEEK)
            val config = AIConfig(
                enabled = runCatching { prefs.getBoolean(KEY_ENABLED, false) }.getOrDefault(false),
                provider = provider,
                baseUrl = runCatching { prefs.getString(KEY_BASE, null) }.getOrNull()
                    ?: provider.defaultBaseUrl,
                apiKey = runCatching { prefs.getString(KEY_KEY, null) }.getOrNull() ?: "",
                model = runCatching { prefs.getString(KEY_MODEL, null) }.getOrNull()
                    ?: provider.defaultModel,
                timeoutSec = runCatching { prefs.getLong(KEY_TIMEOUT, 30L) }.getOrDefault(30L),
                maxTokens = runCatching { prefs.getInt(KEY_TOKENS, 1024) }.getOrDefault(1024),
                temperature = runCatching { prefs.getFloat(KEY_TEMP, 0.3f) }
                    .getOrDefault(0.3f).toDouble()
            ).sanitized()
            cachedConfig = config
            return config
        }
    }

    fun save(config: AIConfig) {
        val sanitized = config.sanitized()
        synchronized(lock) {
            prefsLocked().edit()
                .putBoolean(KEY_ENABLED, sanitized.enabled)
                .putString(KEY_PROVIDER, sanitized.provider.name)
                .putString(KEY_BASE, sanitized.baseUrl)
                .putString(KEY_KEY, sanitized.apiKey)
                .putString(KEY_MODEL, sanitized.model)
                .putLong(KEY_TIMEOUT, sanitized.timeoutSec)
                .putInt(KEY_TOKENS, sanitized.maxTokens)
                .putFloat(KEY_TEMP, sanitized.temperature.toFloat())
                .apply()
            cachedConfig = sanitized
        }
    }

    /**
     * 清除配置：加密与 fallback 两份都清并 commit 落盘（防进程被杀后 Key 复活），
     * 同时失效进程内快照。
     */
    fun clear() {
        synchronized(lock) {
            cachedConfig = null
            // 当前在用的那份（加密或 fallback）。
            runCatching { prefsLocked().edit().clear().commit() }
            // 另一份也清：fallback 明文份直接开；加密份在当前用 fallback 时
            // 尽力再建一次（当时失败可能只是暂时性），清掉可能残留的旧 Key。
            runCatching {
                appContext.getSharedPreferences(FALLBACK_PREFS, Context.MODE_PRIVATE)
                    .edit().clear().commit()
            }
            if (!usingEncrypted) {
                runCatching { createEncryptedPrefs(appContext).edit().clear().commit() }
                    .onFailure { Log.w(TAG, "clear encrypted prefs failed", it) }
            }
            cachedConfig = null
        }
    }

    /** 调用方须持有 [lock]。首次调用创建并缓存 prefs 实例，之后直接复用。 */
    private fun prefsLocked(): SharedPreferences {
        cachedPrefs?.let { return it }
        val prefs = try {
            createEncryptedPrefs(appContext).also { usingEncrypted = true }
        } catch (e: Exception) {
            Log.e(TAG, "Encrypted preferences unavailable; fallback is less secure", e)
            usingEncrypted = false
            appContext.getSharedPreferences(FALLBACK_PREFS, Context.MODE_PRIVATE)
        }
        cachedPrefs = prefs
        return prefs
    }

    private fun createEncryptedPrefs(context: Context): SharedPreferences {
        val key = MasterKey.Builder(context)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        return EncryptedSharedPreferences.create(
            context, SECURE_PREFS, key,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    }

    companion object {
        private const val TAG = "AIConfigStore"
        private const val SECURE_PREFS = "ai_secure"
        private const val FALLBACK_PREFS = "ai_config_fallback"
        private const val KEY_ENABLED = "enabled"
        private const val KEY_PROVIDER = "provider"
        private const val KEY_BASE = "base"
        private const val KEY_KEY = "key"
        private const val KEY_MODEL = "model"
        private const val KEY_TIMEOUT = "timeout"
        private const val KEY_TOKENS = "tokens"
        private const val KEY_TEMP = "temp"

        private val lock = Any()

        @Volatile
        private var cachedPrefs: SharedPreferences? = null

        @Volatile
        private var cachedConfig: AIConfig? = null

        @Volatile
        private var usingEncrypted = false
    }
}

data class AIRequest(val systemPrompt: String, val userPrompt: String, val jsonMode: Boolean = true)
data class AIResponse(val text: String, val model: String)

/**
 * AI 错误分类。message 只含状态码/分类说明，绝不带响应体原文
 * （响应体可能含服务商返回的敏感信息，且会直接进 UI）。
 */
sealed class AIError(message: String) : Exception(message) {
    class Disabled : AIError("AI 未启用")
    class NoKey : AIError("未配置 API Key")
    class InvalidConfig(msg: String) : AIError(msg)
    class Network(msg: String) : AIError(msg)
    class Timeout : AIError("请求超时")
    class Http(val code: Int, msg: String) : AIError("HTTP $code: $msg")
    class Parse(msg: String) : AIError(msg)
    class RateLimited : AIError("请求过于频繁")
}

interface AIProvider {
    suspend fun chat(config: AIConfig, request: AIRequest): AIResponse
}

/**
 * Base URL 校验：只允许 https（与设置页文案一致），拒绝 userinfo/query/fragment。
 * 返回 null 表示合法，否则返回中文错误说明。设置页可直接复用本函数。
 */
fun validateBaseUrl(baseUrl: String): String? {
    val trimmed = baseUrl.trim()
    if (trimmed.isEmpty()) return "Base URL 不能为空"
    val url = trimmed.toHttpUrlOrNull() ?: return "Base URL 格式不正确"
    return validateHttpUrl(url)
}

private fun validateHttpUrl(url: HttpUrl): String? = when {
    url.scheme != "https" -> "Base URL 需以 https:// 开头"
    url.username.isNotEmpty() || url.password.isNotEmpty() ->
        "Base URL 不能包含用户名/密码"
    url.query != null -> "Base URL 不能包含查询参数"
    url.fragment != null -> "Base URL 不能包含片段（#）"
    else -> null
}

/** 模型名作为单个路径段编码，防自定义模型名里的 / ? # 等破坏 URL 结构。 */
private fun encodePathSegment(segment: String): String {
    val sb = StringBuilder()
    for (ch in segment) {
        when {
            ch.isLetterOrDigit() || ch in "-._~" -> sb.append(ch)
            else -> ch.toString().toByteArray(Charsets.UTF_8)
                .forEach { sb.append("%%%02X".format(it)) }
        }
    }
    return sb.toString()
}

private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

/** 响应体读取上限，防异常/恶意端点返回超大内容撑爆内存。 */
private const val MAX_RESPONSE_BYTES = 1024L * 1024L

private fun post(client: OkHttpClient, url: String, headers: Map<String, String>, body: JSONObject): String {
    val httpUrl = url.toHttpUrlOrNull()
        ?: throw AIError.InvalidConfig("Base URL 格式不正确")
    validateHttpUrl(httpUrl)?.let { throw AIError.InvalidConfig(it) }
    val builder = Request.Builder().url(httpUrl).post(body.toString().toRequestBody(JSON_MEDIA))
    headers.forEach { (k, v) -> builder.addHeader(k, v) }
    client.newCall(builder.build()).execute().use { response ->
        if (!response.isSuccessful) {
            // 不读、不回传响应体原文，只给状态码与分类。
            throw AIError.Http(response.code, httpErrorCategory(response.code))
        }
        val responseBody = response.body ?: throw AIError.Parse("响应为空")
        val source = responseBody.source()
        // 先请求上限+1 字节，超限直接判失败，不把整包读进内存。
        source.request(MAX_RESPONSE_BYTES + 1)
        if (source.buffer.size > MAX_RESPONSE_BYTES) {
            throw AIError.Parse("响应内容过大")
        }
        return source.buffer.readUtf8()
    }
}

private fun httpErrorCategory(code: Int): String = when (code) {
    400 -> "请求参数不正确（检查模型名/Base URL）"
    401, 403 -> "鉴权失败（检查 API Key）"
    404 -> "接口或模型不存在（检查 Base URL/模型名）"
    408 -> "请求超时"
    429 -> "请求过于频繁"
    in 500..599 -> "服务商暂时不可用"
    else -> "请求被拒绝"
}

private fun clientFor(config: AIConfig): OkHttpClient =
    OkHttpClient.Builder()
        .callTimeout(config.sanitized().timeoutSec, TimeUnit.SECONDS)
        .build()

/** 解析响应 JSON；失败只报分类，不把原文带进异常 message。 */
private fun parseResponse(raw: String, extract: (JSONObject) -> AIResponse): AIResponse =
    try {
        extract(JSONObject(raw))
    } catch (e: AIError) {
        throw e
    } catch (e: Exception) {
        throw AIError.Parse("响应解析失败（服务商返回格式异常）")
    }

class OpenAICompatibleProvider : AIProvider {
    override suspend fun chat(config: AIConfig, request: AIRequest): AIResponse {
        val body = JSONObject()
            .put("model", config.model)
            .put("temperature", config.temperature)
            .put("max_tokens", config.maxTokens)
            .put(
                "messages", JSONArray()
                    .put(JSONObject().put("role", "system").put("content", request.systemPrompt))
                    .put(JSONObject().put("role", "user").put("content", request.userPrompt))
            )
        val raw = post(
            clientFor(config),
            config.baseUrl.trim().trimEnd('/') + "/chat/completions",
            mapOf("Authorization" to "Bearer ${config.apiKey}"),
            body
        )
        return parseResponse(raw) { j ->
            AIResponse(
                j.getJSONArray("choices").getJSONObject(0)
                    .getJSONObject("message").getString("content"),
                j.optString("model", config.model)
            )
        }
    }
}

class GeminiProvider : AIProvider {
    override suspend fun chat(config: AIConfig, request: AIRequest): AIResponse {
        val prompt = request.systemPrompt + "\n" + request.userPrompt
        val body = JSONObject()
            .put(
                "contents", JSONArray().put(
                    JSONObject().put(
                        "parts", JSONArray().put(JSONObject().put("text", prompt))
                    )
                )
            )
            .put(
                "generationConfig", JSONObject()
                    .put("temperature", config.temperature)
                    .put("maxOutputTokens", config.maxTokens)
                    .put("responseMimeType", if (request.jsonMode) "application/json" else "text/plain")
            )
        val raw = post(
            clientFor(config),
            config.baseUrl.trim().trimEnd('/') +
                "/models/${encodePathSegment(config.model)}:generateContent",
            mapOf("x-goog-api-key" to config.apiKey),
            body
        )
        return parseResponse(raw) { j ->
            val text = j.getJSONArray("candidates").getJSONObject(0)
                .getJSONObject("content").getJSONArray("parts")
                .getJSONObject(0).getString("text")
            AIResponse(text, config.model)
        }
    }
}

class ClaudeProvider : AIProvider {
    override suspend fun chat(config: AIConfig, request: AIRequest): AIResponse {
        val body = JSONObject()
            .put("model", config.model)
            .put("max_tokens", config.maxTokens)
            .put("temperature", config.temperature)
            .put("system", request.systemPrompt)
            .put(
                "messages", JSONArray().put(
                    JSONObject().put("role", "user").put("content", request.userPrompt)
                )
            )
        val raw = post(
            clientFor(config),
            config.baseUrl.trim().trimEnd('/') + "/messages",
            mapOf("x-api-key" to config.apiKey, "anthropic-version" to "2023-06-01"),
            body
        )
        return parseResponse(raw) { j ->
            AIResponse(
                j.getJSONArray("content").getJSONObject(0).getString("text"),
                j.optString("model", config.model)
            )
        }
    }
}

data class ProcessedText(
    val original: String,
    val corrected: String,
    val translation: String,
    val uncertainParts: List<String> = emptyList(),
    val aiUsed: Boolean = false
)

object AIResultParser {
    fun extractJson(text: String): JSONObject? {
        val clean = text.trim().removePrefix("```json").removePrefix("```")
            .removeSuffix("```").trim()
        val a = clean.indexOf('{')
        val b = clean.lastIndexOf('}')
        if (a < 0 || b <= a) return null
        return runCatching { JSONObject(clean.substring(a, b + 1)) }.getOrNull()
    }
}

object AIPrompts {
    fun correctionTranslation(lines: List<String>) = AIRequest(
        "你只做 OCR 纠错与翻译，不做讲解。输入是已本地筛选的英语候选文本。只允许：修正明显 OCR 字符错误、合并被拆开的句子、去重、翻译成自然简洁的中文。禁止补造未识别到的英语，禁止改变原意，禁止输出讲解或拓展内容。不确定的部分保留原文并列入 uncertainParts。只输出 JSON。格式 {\"corrected\":\"英文\",\"translation\":\"中文\",\"uncertainParts\":[]}",
        lines.joinToString("\n"),
        true
    )

    fun organize(items: List<String>) = AIRequest(
        "你是英语学习助教。整理学习记录，归纳主题、重点词汇和句型，不得编造。",
        "记录：\n" + items.joinToString("\n"),
        false
    )
}

object AIService {
    @Volatile
    private var app: Context? = null

    private val mutex = Mutex()

    /** 有界 LRU 结果缓存（最多 64 条），防长时间运行无界增长。 */
    private val cache: MutableMap<String, AIResponse> = Collections.synchronizedMap(
        object : LinkedHashMap<String, AIResponse>(64, 0.75f, true) {
            override fun removeEldestEntry(
                eldest: MutableMap.MutableEntry<String, AIResponse>
            ): Boolean = size > MAX_CACHE_ENTRIES
        }
    )

    private var lastCall = 0L

    fun init(context: Context) {
        app = context.applicationContext
    }

    fun config(): AIConfig =
        AIConfigStore(app ?: throw IllegalStateException("AIService 未初始化")).load()

    private fun provider(c: AIConfig): AIProvider = when (c.provider) {
        AIProviderType.GEMINI -> GeminiProvider()
        AIProviderType.CLAUDE -> ClaudeProvider()
        else -> OpenAICompatibleProvider()
    }

    /**
     * 缓存键含 provider+baseUrl+model+temperature+maxTokens+jsonMode+提示词：
     * 改配置后旧结果不会串用。
     */
    private fun cacheKey(c: AIConfig, request: AIRequest): String {
        val material = listOf(
            c.provider.name, c.baseUrl.trim(), c.model,
            c.temperature.toString(), c.maxTokens.toString(),
            request.jsonMode.toString(), request.systemPrompt, request.userPrompt
        ).joinToString("\u0001")
        return MessageDigest.getInstance("SHA-256")
            .digest(material.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }

    suspend fun chat(request: AIRequest): Result<AIResponse> {
        // 不用 runCatching 包整段：外部取消（CancellationException）必须重抛，
        // 否则 aiJob.cancel() 会被吞掉、过期请求继续跑。
        var attemptedConfig: AIConfig? = null
        return try {
            val c = config()
            if (!c.enabled) throw AIError.Disabled()
            if (c.apiKey.isBlank()) throw AIError.NoKey()
            validateBaseUrl(c.baseUrl)?.let { throw AIError.InvalidConfig(it) }
            val key = cacheKey(c, request)
            // 缓存命中未发请求，不计本地用量。
            cache[key]?.let { return Result.success(it) }
            attemptedConfig = c
            mutex.withLock {
                val wait = 1000 - (System.currentTimeMillis() - lastCall)
                if (wait > 0) delay(wait)
                lastCall = System.currentTimeMillis()
            }
            var attempt = 0
            while (true) {
                try {
                    val result = withTimeout(c.sanitized().timeoutSec * 1000) {
                        withContext(Dispatchers.IO) { provider(c).chat(c, request) }
                    }
                    cache[key] = result
                    recordUsage(c, true, request, result.text.length)
                    return Result.success(result)
                } catch (e: TimeoutCancellationException) {
                    throw AIError.Timeout()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: AIError.Http) {
                    if (e.code == 429) throw AIError.RateLimited()
                    if (e.code >= 500 && attempt < 2) {
                        attempt++
                        delay(500L * attempt)
                    } else throw e
                } catch (e: AIError) {
                    throw e
                } catch (e: IOException) {
                    if (attempt < 2) {
                        attempt++
                        delay(500L * attempt)
                    } else throw AIError.Network(networkCategory(e))
                } catch (e: Exception) {
                    throw AIError.Network("网络请求失败")
                }
            }
            @Suppress("UNREACHABLE_CODE")
            throw AIError.Network("网络请求失败")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // 真发过请求才记失败（未启用/无 Key/配置错误不算调用）。
            attemptedConfig?.let { recordUsage(it, false, request, 0) }
            Result.failure(e)
        }
    }

    /** 本地用量计数（次数/成败/估算 token，不记内容）；未初始化时静默跳过。 */
    private fun recordUsage(c: AIConfig, success: Boolean, request: AIRequest, responseChars: Int) {
        val ctx = app ?: return
        AIUsageStore.record(
            ctx, c.provider, success,
            request.systemPrompt.length + request.userPrompt.length, responseChars
        )
    }

    suspend fun testConnection(config: AIConfig): Result<String> {
        return try {
            if (config.apiKey.isBlank()) throw AIError.NoKey()
            validateBaseUrl(config.baseUrl)?.let { throw AIError.InvalidConfig(it) }
            val sanitized = config.sanitized()
            val r = withTimeout(sanitized.timeoutSec * 1000) {
                withContext(Dispatchers.IO) {
                    provider(sanitized).chat(sanitized, AIRequest("只回复 OK", "连接测试", false))
                }
            }
            recordUsage(sanitized, true, AIRequest("只回复 OK", "连接测试", false), r.text.length)
            Result.success(r.text.take(120))
        } catch (e: TimeoutCancellationException) {
            recordUsage(config, false, AIRequest("只回复 OK", "连接测试", false), 0)
            Result.failure(AIError.Timeout())
        } catch (e: CancellationException) {
            throw e
        } catch (e: AIError) {
            Result.failure(e)
        } catch (e: IOException) {
            Result.failure(AIError.Network(networkCategory(e)))
        } catch (e: Exception) {
            Result.failure(AIError.Network("网络请求失败"))
        }
    }

    /** 网络异常只报分类，不把异常原文（可能含 URL 等）带进 UI。 */
    private fun networkCategory(e: IOException): String = when (e) {
        is UnknownHostException -> "网络不可用（域名解析失败）"
        is SocketTimeoutException -> "请求超时"
        is SSLException -> "TLS 连接失败"
        else -> "网络请求失败"
    }

    fun cancelAll() {
        cache.clear()
    }

    private const val MAX_CACHE_ENTRIES = 64
}

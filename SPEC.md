# EnglishOverlayAssistant 内部接口约定（所有模块必须遵守）

包名 com.example.englishoverlay，Kotlin，Views（不用 Compose），协程。
源码根：app/src/main/java/com/example/englishoverlay/

## 全局状态 common/AppState.kt
object AppState {
  val rawOcrText = MutableStateFlow("")
  val segments = MutableStateFlow<List<String>>(emptyList())   // 清洗分段后的英文
  val correctedText = MutableStateFlow("")                      // AI 修正（可空）
  val translationText = MutableStateFlow("")
  val aiStatus = MutableStateFlow(AiStatus.IDLE)
  val isScanning = MutableStateFlow(false)
  val memoryMode = MutableStateFlow(false)
  val currentSessionId = MutableStateFlow<Long?>(null)
  val lastError = MutableStateFlow<String?>(null)
}
enum class AiStatus { IDLE, ANALYZING, TRANSLATING, DONE, WAITING_NETWORK, FAILED, DISABLED }
（AiStatus 放 common 包）

## common/TextCleaner.kt
object TextCleaner {
  fun extractEnglishLines(raw: String): List<String>  // 去中文/音标/纯符号行，保留含英文的行
  fun dedupe(lines: List<String>): List<String>
  fun segment(lines: List<String>): List<String>      // 合并被拆开的句子：行尾无句号且下一行小写开头则合并
  fun clean(raw: String): List<String>                 // extract+dedupe+segment
  fun isMostlyEnglish(s: String): Boolean
}

## ai 包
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
)
class AIConfigStore(context: Context) { fun load(): AIConfig; fun save(c: AIConfig); fun clear() }
  // EncryptedSharedPreferences，失败时回退普通 SharedPreferences 并记录；绝不硬编码 Key

data class AIRequest(val systemPrompt: String, val userPrompt: String, val jsonMode: Boolean = true)
data class AIResponse(val text: String, val model: String)
sealed class AIError(message: String) : Exception(message) {
  class Disabled : AIError("AI 未启用")
  class NoKey : AIError("未配置 API Key")
  class Network(msg: String) : AIError(msg)
  class Timeout : AIError("请求超时")
  class Http(val code: Int, msg: String) : AIError("HTTP $code: $msg")
  class Parse(msg: String) : AIError(msg)
  class RateLimited : AIError("请求过于频繁")
}
interface AIProvider { suspend fun chat(config: AIConfig, request: AIRequest): AIResponse }
class OpenAICompatibleProvider : AIProvider   // POST {baseUrl}/chat/completions, Bearer
class GeminiProvider : AIProvider             // POST {baseUrl}/models/{model}:generateContent, x-goog-api-key
class ClaudeProvider : AIProvider             // POST {baseUrl}/messages, x-api-key + anthropic-version

object AIService {
  fun init(context: Context)
  fun config(): AIConfig
  suspend fun chat(request: AIRequest): Result<AIResponse>  // 含缓存/限流/重试(最多2次,仅网络/5xx)/超时/取消
  suspend fun testConnection(config: AIConfig): Result<String>
  fun cancelAll()
}
object AIResultParser { fun extractJson(text: String): JSONObject? }  // 容错：去 markdown 围栏、截取首尾大括号
object AIPrompts { 纠错+翻译、单词讲解、句子讲解、记忆整理、复习出题 的 system/user 提示词构造函数 }

结构化结果（ai 包）：
data class ProcessedText(val original: String, val corrected: String, val translation: String,
  val uncertainParts: List<String>, val keyWords: List<WordNote>)
data class WordNote(val word: String, val meaning: String, val partOfSpeech: String = "")

## translation 包
object TranslationService {
  suspend fun process(segments: List<String>): ProcessedText
  // AI 可用→纠错+翻译 JSON；不可用→本地词典粗译+原文，translation 可能为空串
  suspend fun explainWord(word: String, context: String): String
  suspend fun explainSentence(sentence: String): String
  suspend fun organize(items: List<String>): String   // 记忆整理摘要
}

## speech 包
class SpeechManager(context: Context) {
  fun speak(text: String, repeat: Int = 1)
  fun speakWord(word: String)
  fun pause(); fun resume(); fun stop()
  val isSpeaking: StateFlow<Boolean>; val isPaused: StateFlow<Boolean>
  fun setRate(rate: Float); fun shutdown()
  // 美式 Locale.US，QUEUE_FLUSH，utterance 回调更新状态；pause=stop 并记录句索引，resume 从该句继续
}
object SpeechHub { lateinit var manager: SpeechManager; fun init(ctx: Context) }

## memory 包（Room）
@Entity data class MemorySession(
  @PrimaryKey(autoGenerate = true) val id: Long = 0,
  val startTime: Long, var endTime: Long? = null,
  var aiSummary: String? = null, var itemCount: Int = 0)
@Entity data class MemoryItem(
  @PrimaryKey(autoGenerate = true) val id: Long = 0,
  val sessionId: Long,
  val originalText: String, val correctedText: String = "",
  val translation: String = "", val createdAt: Long,
  val aiProcessed: Boolean = false,
  val status: String = STATUS_PENDING)  // PENDING / DONE / FAILED
  companion: STATUS_PENDING="PENDING" 等
@Entity data class ReviewRecord(
  @PrimaryKey(autoGenerate = true) val id: Long = 0,
  val itemId: Long, val question: String, val userAnswer: String,
  val correct: Boolean, val explanation: String = "", val createdAt: Long)
DAOs: MemoryDao（sessions/items/review 的增删查 Flow + suspend）
@Database AppDatabase : RoomDatabase()，单例 get(context)
object MemoryRepository {
  fun init(context: Context)
  suspend fun startSession(): Long
  suspend fun endSession(id: Long)
  suspend fun addItem(sessionId: Long, original: String, corrected: String, translation: String, aiProcessed: Boolean, status: String): Long
  fun sessions(): Flow<List<MemorySession>>
  fun itemsOf(sessionId: Long): Flow<List<MemoryItem>>
  suspend fun deleteItem(id: Long); suspend fun deleteSession(id: Long); suspend fun clearAll()
  suspend fun updateSessionSummary(id: Long, summary: String)
  suspend fun updateItemAi(id: Long, corrected: String, translation: String, status: String)
  suspend fun addReview(r: ReviewRecord)
  suspend fun reviewStats(): Triple<Int,Int,Int>  // 总数,正确,错题
  suspend fun allItems(): List<MemoryItem>
  suspend fun pendingItems(): List<MemoryItem>
}

## ocr 包
class ScreenCaptureService : Service()  // 前台服务 mediaProjection 类型
  companion: const val ACTION_START, EXTRA_RESULT_CODE, EXTRA_DATA；fun start(ctx, resultCode, data: Intent); fun stop(ctx)
  // MediaProjection 回调、VirtualDisplay、ImageReader 节流(≥1200ms)、降采样、ML Kit 识别
  // 结果写 AppState.rawOcrText/segments；识别到英文触发 TranslationService.process 更新 corrected/translation/aiStatus
  // 避免识别悬浮窗：OverlayService 提供 isPanelVisible 标记，识别时跳过面板区域无法做到则靠 TextCleaner 过滤中文UI词
class OcrEngine { suspend fun recognize(bitmap: Bitmap): String }  // ML Kit latin

## overlay 包
class OverlayService : Service()
  companion: fun start(ctx); fun stop(ctx); var isPanelVisible: Boolean
  // 悬浮球：ImageView 圆形 drawable，可拖动，点击展开面板；扫描时音波动画(缩放/透明度循环)，成功绿色闪烁
  // 面板：layout_overlay_panel.xml，深色科技风；按钮 id: btnPlay, btnMemory, btnCollapse, btnClose, btnExplain
  // 文本 id: tvEnglish, tvTranslation, tvAiStatus
  // 记忆模式状态机严格按需求：普通[开始记忆/朗读/收起/关闭] 记忆中[结束记忆/朗读并记忆/收起/关闭]
  // 点朗读并记忆才保存到当前 session；AI 未完成则先存 PENDING

## app 包
class EnglishApp : Application()  // init AIService/SpeechHub/MemoryRepository
class MainActivity : AppCompatActivity()  // 权限引导、启动悬浮窗+录屏、入口按钮(记忆库/复习/AI设置)
  layout: activity_main.xml，按钮 id: btnStartOverlay, btnStopAll, btnMemoryLibrary, btnReview, btnAiSettings；状态 tvMainStatus

## settings 包
class AiSettingsActivity : AppCompatActivity()  // layout activity_ai_settings.xml
  控件 id: spinnerProvider, etBaseUrl, etApiKey, etModel, etTimeout, etMaxTokens, seekTemperature, tvTemperature,
          switchAiEnabled, btnTestConnection, btnSaveAi, btnClearKey, tvAiTestResult, tvCurrentModel
  含直连风险提示文案

## memory UI / review UI
class MemoryLibraryActivity : AppCompatActivity()  // layout activity_memory_library.xml, RecyclerView rvSessions, btnClearAll, tvEmpty
class ReviewActivity : AppCompatActivity()  // layout activity_review.xml
  控件 id: tvQuestion, etAnswer, btnSubmitAnswer, btnNextQuestion, tvReviewFeedback, tvReviewStats, spinnerReviewType

## Manifest
权限: SYSTEM_ALERT_WINDOW, FOREGROUND_SERVICE, FOREGROUND_SERVICE_MEDIA_PROJECTION, POST_NOTIFICATIONS, INTERNET, ACCESS_NETWORK_STATE
Activity: .app.MainActivity(launcher), .settings.AiSettingsActivity, .memory.MemoryLibraryActivity, .review.ReviewActivity
Service: .overlay.OverlayService, .ocr.ScreenCaptureService(foregroundServiceType=mediaProjection)
Application: .app.EnglishApp, theme @style/Theme.EnglishOverlay, usesCleartextTraffic=false

## Gradle
settings.gradle.kts / build.gradle.kts(根, AGP8.7.3/Kotlin2.0.21/KSP) / app/build.gradle.kts
compileSdk35 minSdk23 targetSdk35, Java17, viewBinding=true
依赖: core-ktx1.15.0 appcompat1.7.0 material1.12.0 activity-ktx1.9.3 lifecycle-runtime-ktx2.8.7
 coroutines-android1.9.0 room2.6.1(runtime+ktx+ksp compiler) mlkit text-recognition16.0.1
 okhttp4.12.0 security-crypto1.1.0-alpha06 recyclerview1.3.2 cardview1.0.0

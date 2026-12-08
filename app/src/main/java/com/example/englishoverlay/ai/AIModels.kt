package com.example.englishoverlay.ai
import android.content.Context
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import org.json.JSONObject
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException

enum class AIProviderType(val displayName:String,val defaultBaseUrl:String,val defaultModel:String) {
 OPENAI_COMPATIBLE("OpenAI 兼容","https://api.openai.com/v1","gpt-4o-mini"),
 DEEPSEEK("DeepSeek","https://api.deepseek.com/v1","deepseek-chat"),
 DOUBAO("豆包/火山引擎","https://ark.cn-beijing.volces.com/api/v3",""),
 GEMINI("Gemini","https://generativelanguage.googleapis.com/v1beta","gemini-3.5-flash-lite"),
 CLAUDE("Claude","https://api.anthropic.com/v1","claude-3-5-haiku-latest"),
 CUSTOM("自定义","","")
}
data class AIConfig(val enabled:Boolean=false,val provider:AIProviderType=AIProviderType.DEEPSEEK,val baseUrl:String=AIProviderType.DEEPSEEK.defaultBaseUrl,val apiKey:String="",val model:String=AIProviderType.DEEPSEEK.defaultModel,val timeoutSec:Long=30,val maxTokens:Int=1024,val temperature:Double=0.3)
class AIConfigStore(context:Context) {
 private val prefs=try { val key=MasterKey.Builder(context).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build(); EncryptedSharedPreferences.create(context,"ai_secure",key,EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM) } catch(e:Exception) { Log.e("AIConfigStore","Encrypted preferences unavailable; fallback is less secure",e); context.getSharedPreferences("ai_config_fallback",Context.MODE_PRIVATE) }
 fun load():AIConfig { val p=runCatching{AIProviderType.valueOf(prefs.getString("provider","DEEPSEEK")!!)}.getOrDefault(AIProviderType.DEEPSEEK); return AIConfig(prefs.getBoolean("enabled",false),p,prefs.getString("base",p.defaultBaseUrl)?:p.defaultBaseUrl,prefs.getString("key","")?: "",prefs.getString("model",p.defaultModel)?:p.defaultModel,prefs.getLong("timeout",30),prefs.getInt("tokens",1024),prefs.getFloat("temp",0.3f).toDouble()) }
 fun save(c:AIConfig) { prefs.edit().putBoolean("enabled",c.enabled).putString("provider",c.provider.name).putString("base",c.baseUrl).putString("key",c.apiKey).putString("model",c.model).putLong("timeout",c.timeoutSec).putInt("tokens",c.maxTokens).putFloat("temp",c.temperature.toFloat()).apply() }
 fun clear(){prefs.edit().clear().apply()}
}
data class AIRequest(val systemPrompt:String,val userPrompt:String,val jsonMode:Boolean=true)
data class AIResponse(val text:String,val model:String)
sealed class AIError(message:String):Exception(message) { class Disabled:AIError("AI 未启用"); class NoKey:AIError("未配置 API Key"); class Network(msg:String):AIError(msg); class Timeout:AIError("请求超时"); class Http(val code:Int,msg:String):AIError("HTTP $code: $msg"); class Parse(msg:String):AIError(msg); class RateLimited:AIError("请求过于频繁") }
interface AIProvider { suspend fun chat(config:AIConfig,request:AIRequest):AIResponse }
private val JSON="application/json; charset=utf-8".toMediaType()
private fun post(client:OkHttpClient,url:String,headers:Map<String,String>,body:JSONObject):String {
 val b=Request.Builder().url(url).post(body.toString().toRequestBody(JSON)); headers.forEach{(k,v)->b.addHeader(k,v)}
 client.newCall(b.build()).execute().use { r -> val text=r.body?.string().orEmpty(); if(!r.isSuccessful) throw AIError.Http(r.code,text.take(500)); return text }
}
class OpenAICompatibleProvider:AIProvider {
 override suspend fun chat(config:AIConfig,request:AIRequest):AIResponse {
  val client=OkHttpClient.Builder().callTimeout(config.timeoutSec,java.util.concurrent.TimeUnit.SECONDS).build()
  val body=JSONObject().put("model",config.model).put("temperature",config.temperature).put("max_tokens",config.maxTokens).put("messages",org.json.JSONArray().put(JSONObject().put("role","system").put("content",request.systemPrompt)).put(JSONObject().put("role","user").put("content",request.userPrompt)))
  val raw=post(client,config.baseUrl.trimEnd('/')+"/chat/completions",mapOf("Authorization" to "Bearer ${config.apiKey}"),body)
  val j=JSONObject(raw); return AIResponse(j.getJSONArray("choices").getJSONObject(0).getJSONObject("message").getString("content"),j.optString("model",config.model))
 }
}
class GeminiProvider:AIProvider {
 override suspend fun chat(config:AIConfig,request:AIRequest):AIResponse {
  val client=OkHttpClient.Builder().callTimeout(config.timeoutSec,java.util.concurrent.TimeUnit.SECONDS).build()
  val prompt=request.systemPrompt+"\n"+request.userPrompt
  val body=JSONObject().put("contents",org.json.JSONArray().put(JSONObject().put("parts",org.json.JSONArray().put(JSONObject().put("text",prompt))))).put("generationConfig",JSONObject().put("temperature",config.temperature).put("maxOutputTokens",config.maxTokens).put("responseMimeType",if(request.jsonMode)"application/json" else "text/plain"))
  val raw=post(client,config.baseUrl.trimEnd('/')+"/models/${config.model}:generateContent",mapOf("x-goog-api-key" to config.apiKey),body)
  val j=JSONObject(raw); val text=j.getJSONArray("candidates").getJSONObject(0).getJSONObject("content").getJSONArray("parts").getJSONObject(0).getString("text")
  return AIResponse(text,config.model)
 }
}
class ClaudeProvider:AIProvider {
 override suspend fun chat(config:AIConfig,request:AIRequest):AIResponse {
  val client=OkHttpClient.Builder().callTimeout(config.timeoutSec,java.util.concurrent.TimeUnit.SECONDS).build()
  val body=JSONObject().put("model",config.model).put("max_tokens",config.maxTokens).put("temperature",config.temperature).put("system",request.systemPrompt).put("messages",org.json.JSONArray().put(JSONObject().put("role","user").put("content",request.userPrompt)))
  val raw=post(client,config.baseUrl.trimEnd('/')+"/messages",mapOf("x-api-key" to config.apiKey,"anthropic-version" to "2023-06-01"),body)
  val j=JSONObject(raw); return AIResponse(j.getJSONArray("content").getJSONObject(0).getString("text"),j.optString("model",config.model))
 }
}
data class ProcessedText(val original:String,val corrected:String,val translation:String,val uncertainParts:List<String> = emptyList(),val keyWords:List<WordNote> = emptyList())
data class WordNote(val word:String,val meaning:String,val partOfSpeech:String="")
object AIResultParser { fun extractJson(text:String):JSONObject? { val clean=text.trim().removePrefix("```json").removePrefix("```").removeSuffix("```").trim(); val a=clean.indexOf('{'); val b=clean.lastIndexOf('}'); if(a<0||b<=a)return null; return runCatching{JSONObject(clean.substring(a,b+1))}.getOrNull() } }
object AIPrompts {
 fun correctionTranslation(lines:List<String>)=AIRequest("你是英语教师。纠正明显 OCR 错误，保留原意；逐句给出自然中文翻译。只输出 JSON。格式 {\"corrected\":\"英文\",\"translation\":\"中文\",\"uncertainParts\":[],\"keyWords\":[]}",lines.joinToString("\n"),true)
 fun wordExplanation(word:String,context:String)=AIRequest("你是英语教师，用简明中文解释单词，包含词性、语境义和例句。", "单词：$word\n语境：$context",false)
 fun sentenceExplanation(sentence:String)=AIRequest("你是英语教师，用中文讲解句意、结构和重点词汇。","句子：$sentence",false)
 fun organize(items:List<String>)=AIRequest("你是英语学习助教。整理学习记录，归纳主题、重点词汇和句型，不得编造。","记录：\n"+items.joinToString("\n"),false)
 fun reviewQuestion(content:String)=AIRequest("你是英语教师，只输出 JSON 复习题。","素材：$content",true)
}
object AIService {
 @Volatile private var app:Context?=null
 private val mutex=Mutex(); private val cache=ConcurrentHashMap<String,AIResponse>(); private var lastCall=0L
 fun init(context:Context){app=context.applicationContext}
 fun config():AIConfig=AIConfigStore(app?:throw IllegalStateException("AIService 未初始化")).load()
 private fun provider(c:AIConfig):AIProvider=when(c.provider){AIProviderType.GEMINI->GeminiProvider();AIProviderType.CLAUDE->ClaudeProvider();else->OpenAICompatibleProvider()}
 suspend fun chat(request:AIRequest):Result<AIResponse> = runCatching<AIResponse> {
  val c=config(); if(!c.enabled)throw AIError.Disabled(); if(c.apiKey.isBlank())throw AIError.NoKey()
  val key=java.security.MessageDigest.getInstance("SHA-256").digest((c.provider.name+c.model+request.systemPrompt+request.userPrompt).toByteArray()).joinToString(""){"%02x".format(it)}
  cache[key]?.let{return@runCatching it}
  mutex.withLock { val wait=1000-(System.currentTimeMillis()-lastCall); if(wait>0)delay(wait); lastCall=System.currentTimeMillis() }
  var attempt=0
  while(true) {
   try { val result=withTimeout(c.timeoutSec*1000){withContext(Dispatchers.IO){provider(c).chat(c,request)}}; cache[key]=result; return@runCatching result }
   catch(e:CancellationException){if(e is kotlinx.coroutines.TimeoutCancellationException) throw AIError.Timeout() else throw e}
   catch(e:AIError.Http){ if(e.code==429)throw AIError.RateLimited(); if(e.code>=500&&attempt<2){attempt++;delay(500L*attempt)}else throw e}
   catch(e:Exception){if(attempt<2 && (e is IOException)){attempt++;delay(500L*attempt)}else throw AIError.Network(e.message?: "网络请求失败")}
  }
  @Suppress("UNREACHABLE_CODE") throw AIError.Network("网络请求失败")
 }
 suspend fun testConnection(config:AIConfig):Result<String> = runCatching { if(config.apiKey.isBlank())throw AIError.NoKey(); val r=withTimeout(config.timeoutSec*1000){withContext(Dispatchers.IO){provider(config).chat(config,AIRequest("只回复 OK","连接测试",false))}}; r.text.take(120) }
 fun cancelAll(){cache.clear()}
}

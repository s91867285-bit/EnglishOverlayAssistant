package com.example.englishoverlay.translation

import com.example.englishoverlay.ai.AIPrompts
import com.example.englishoverlay.ai.AIResultParser
import com.example.englishoverlay.ai.AIService
import com.example.englishoverlay.ai.ProcessedText
import kotlinx.coroutines.CancellationException

object TranslationService {
    private val dictionary = mapOf(
        "hello" to "你好", "world" to "世界", "good" to "好的", "morning" to "早晨",
        "afternoon" to "下午", "evening" to "晚上", "thank" to "感谢", "you" to "你",
        "we" to "我们", "they" to "他们", "he" to "他", "she" to "她", "it" to "它",
        "this" to "这", "that" to "那", "is" to "是", "are" to "是", "was" to "是",
        "were" to "是", "am" to "是", "have" to "有", "has" to "有", "the" to "这/那",
        "a" to "一个", "an" to "一个", "i" to "我", "my" to "我的", "your" to "你的",
        "name" to "名字", "what" to "什么", "where" to "哪里", "when" to "何时",
        "why" to "为什么", "how" to "怎样", "love" to "爱", "like" to "喜欢",
        "learn" to "学习", "study" to "学习", "english" to "英语", "school" to "学校",
        "student" to "学生", "teacher" to "老师", "book" to "书", "read" to "阅读",
        "write" to "写", "play" to "玩", "go" to "去", "come" to "来", "can" to "能够",
        "will" to "将会", "not" to "不", "and" to "和", "but" to "但是",
        "because" to "因为", "for" to "为了", "with" to "和/用", "in" to "在……里面",
        "on" to "在……上", "at" to "在", "to" to "到", "from" to "从", "of" to "……的",
        "beautiful" to "美丽的", "important" to "重要的", "time" to "时间",
        "people" to "人们", "today" to "今天", "yesterday" to "昨天",
        "tomorrow" to "明天", "happy" to "快乐的", "goodbye" to "再见"
    )

    private val SENTENCE_SPLIT_REGEX = Regex("(?<=[.!?])\\s+|\\n")
    private val TOKEN_REGEX = Regex("[A-Za-z']+|[^A-Za-z']+")

    suspend fun process(segments: List<String>): ProcessedText {
        val original = segments.joinToString("\n")
        if (segments.isEmpty() || original.isBlank()) {
            return ProcessedText(original, original, "")
        }
        // 配置只读一次（进程内缓存）；读取异常走本地兜底，
        // 但协程取消必须重抛，不能被吞。
        val aiReady = try {
            val config = AIService.config()
            config.enabled && config.apiKey.isNotBlank()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            false
        }
        if (aiReady) {
            val result = AIService.chat(AIPrompts.correctionTranslation(segments)).getOrNull()
            val json = result?.let { AIResultParser.extractJson(it.text) }
            if (json != null) {
                val uncertain = mutableListOf<String>()
                val ua = json.optJSONArray("uncertainParts")
                if (ua != null) {
                    for (i in 0 until ua.length()) uncertain += ua.optString(i)
                }
                return ProcessedText(
                    original,
                    json.optString("corrected", original),
                    json.optString("translation"),
                    uncertain,
                    aiUsed = true
                )
            }
        }
        return ProcessedText(original, original, roughTranslate(original))
    }

    private fun roughTranslate(text: String): String =
        text.split(SENTENCE_SPLIT_REGEX).joinToString("\n") { sentence ->
            val tokens = TOKEN_REGEX.findAll(sentence).map { m ->
                if (m.value.firstOrNull()?.isLetter() == true) {
                    dictionary[m.value.lowercase()] ?: m.value
                } else {
                    m.value
                }
            }.joinToString("")
            if (tokens == sentence) "" else tokens
        }.trim()

    suspend fun organize(items: List<String>): String =
        AIService.chat(AIPrompts.organize(items)).getOrNull()?.text
            ?: "本地整理：共 ${items.size} 条记录。\n" + items.distinct().joinToString("\n")
}

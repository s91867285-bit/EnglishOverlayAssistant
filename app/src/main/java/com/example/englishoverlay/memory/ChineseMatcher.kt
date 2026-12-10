package com.example.englishoverlay.memory

import kotlin.math.max
import kotlin.math.min

/**
 * V4 中文检索英文：本地分级匹配（纯 Kotlin，可单元测试，不依赖网络/Gemini）。
 *
 * 一级完全匹配 → 二级标准化匹配（去标点/空格/全半角）→ 三级模糊匹配
 * （编辑距离相似度 + 字符二元组 Dice + 最长公共子序列，取加权值）。
 * 置信度分级：HIGH 自动朗读，MEDIUM 显示候选等用户确认，NONE 不朗读。
 * 多条相似且分差太小无法确定时降为 MEDIUM，绝不误读。
 */

/**
 * 记忆库一条中英文对应（english 为朗读原文，优先 AI 修正文本）。
 * V4.3：chinese 为首选中文（班级小管家页面中文优先），
 * chineseAlias 为 AI 翻译别名；背诵匹配两通道都查、取置信度最高者，
 * 解决 AI 自译与小管家翻译措辞不一致对不上的问题。
 */
data class MemoryPair(
    val id: Long,
    val english: String,
    val chinese: String,
    val sessionId: Long,
    val createdAt: Long,
    val chineseAlias: String = ""
)

enum class MatchLevel { HIGH, MEDIUM, NONE }

data class ChineseMatchResult(
    val level: MatchLevel,
    /** 最佳候选；NONE 时也可能带最接近的一条供调试，但不得朗读。 */
    val best: MemoryPair?,
    /** 0..1 置信度。 */
    val confidence: Float,
    /** 第二候选置信度（歧义判断/调试用）。 */
    val secondConfidence: Float,
    /** 匹配方式：完全/标准化/模糊/未匹配。 */
    val method: String,
    val reason: String,
    /** 清理后的识别中文。 */
    val cleanedChinese: String,
    /** 命中的中文文本（页面中文或 AI 别名原文，调试展示）。 */
    val matchedChineseText: String = "",
    /** 命中来源：页面中文 / AI别名 / 中文 / 未匹配。 */
    val matchedSource: String = ""
)

/** 背诵辅助调试信息（面板状态行/调试页展示）。 */
data class RecitationDebug(
    val recognizedChinese: String = "",
    val matchedChinese: String = "",
    val selectedEnglish: String = "",
    val confidence: Float = 0f,
    val level: MatchLevel = MatchLevel.NONE,
    val method: String = "",
    val reason: String = "等待识别中文",
    val spoken: Boolean = false,
    val elapsedMs: Long = 0L,
    val pendingConfirm: Boolean = false,
    val matchedItemId: Long = -1L,
    /** 命中来源：页面中文 / AI别名（V4.3 debug）。 */
    val matchedSource: String = ""
)

object ChineseMatcher {

    /** 高置信阈值：达到且与第二名分差足够才自动朗读。 */
    const val HIGH_THRESHOLD = 0.86f

    /** 中等置信阈值：达到只显示候选等确认。 */
    const val MEDIUM_THRESHOLD = 0.68f

    /** 第一、二名分差小于此值视为歧义，不自动朗读。 */
    const val AMBIGUITY_MARGIN = 0.05f

    /**
     * OCR 常见形近字归一。只作用于 OCR 查询侧、绝不作用于候选记录侧，
     * 避免「干杯/千杯」这类仅差形近字的两条记录被塌陷成同一文本误配。
     * 查询侧同时保留未归一的原始标准化文本双通道打分取高者：
     * 正确识别的「干杯」走原始通道精确命中干杯记录，不会被归一成
     * 「千杯」抢走；形近字通道分数封顶 [CONFUSION_SCORE_CAP]，
     * 低于标准化匹配，永远压不过原始通道的精确/标准化命中。
     */
    private val ocrConfusions = mapOf(
        '末' to '未', '曰' to '日', '己' to '已', '巳' to '已',
        '人' to '入', '大' to '太', '天' to '夭', '干' to '千',
        '午' to '牛', '土' to '士', '贝' to '见', '今' to '令'
    )

    /** 形近字归一通道的分数上限（低于标准化匹配 0.99）。 */
    private const val CONFUSION_SCORE_CAP = 0.97f

    private val WHITESPACE_REGEX = Regex("\\s+")

    /** 中文数字字面值（两=2）。 */
    private val chineseDigits = mapOf(
        '零' to 0, '一' to 1, '二' to 2, '两' to 2, '三' to 3, '四' to 4,
        '五' to 5, '六' to 6, '七' to 7, '八' to 8, '九' to 9
    )

    /** 中文数字单位。 */
    private val chineseUnits = mapOf('十' to 10, '百' to 100, '千' to 1000, '万' to 10000)

    /**
     * 清理识别中文：去多余空格、全角转半角、统一引号。
     * 保留标点供完全匹配比较；标准化比较另走 [normalize]。
     */
    fun clean(raw: String): String {
        val sb = StringBuilder()
        for (ch in raw.trim()) {
            sb.append(
                when (ch) {
                    in '！'..'～' -> (ch.code - 0xFEE0).toChar()
                    '“', '”', '‘', '’' -> '"'
                    '　' -> ' '
                    else -> ch
                }
            )
        }
        return sb.toString().replace(WHITESPACE_REGEX, " ").trim()
    }

    /**
     * 标准化：只保留汉字/字母/数字，忽略标点空格格式差异；
     * 中文数字与阿拉伯数字等价归一（七点=7点、十二=12、一百=100），
     * 两侧（查询/候选）用同一规则，不会造成塌陷误配。
     * 注意：这里不做形近字归一——候选记录侧永不归一，查询侧的
     * 形近字通道见 [normalizeQueryConfused]。
     */
    fun normalize(text: String): String {
        val cleaned = clean(text)
        val sb = StringBuilder()
        var i = 0
        while (i < cleaned.length) {
            val ch = cleaned[i]
            if (ch in chineseDigits || ch in chineseUnits) {
                // 连续中文数字串整体换算成阿拉伯数字。
                var j = i
                while (j < cleaned.length &&
                    (cleaned[j] in chineseDigits || cleaned[j] in chineseUnits)
                ) j++
                sb.append(parseChineseNumber(cleaned.substring(i, j)))
                i = j
            } else {
                when {
                    ch in '一'..'鿿' -> sb.append(ch)
                    ch.isLetterOrDigit() -> sb.append(ch.lowercaseChar())
                    else -> Unit // 标点/空格/符号全部忽略
                }
                i++
            }
        }
        return sb.toString()
    }

    /**
     * 换算中文数字串：无单位时逐字拼数字（一二三→123），
     * 有单位时按位值计算（十二→12、二十→20、一百零五→105、十→10）。
     */
    private fun parseChineseNumber(run: String): String {
        if (run.none { it in chineseUnits }) {
            return run.map { chineseDigits[it] ?: 0 }.joinToString("")
        }
        var total = 0
        var pending = -1 // 待乘单位的数字，-1 表示无（如「十」开头隐含一）
        for (ch in run) {
            val digit = chineseDigits[ch]
            val unit = chineseUnits[ch]
            when {
                digit != null -> pending = digit
                unit != null -> {
                    total += (if (pending < 0) 1 else pending) * unit
                    pending = -1
                }
            }
        }
        if (pending > 0) total += pending
        return total.toString()
    }

    /**
     * OCR 查询侧形近字归一（候选侧不用）：先映射形近字再走同一套标准化，
     * 保证映射出的「千」等字与候选侧一样参与数字等价归一（千杯=1000杯两侧一致）。
     */
    private fun normalizeQueryConfused(cleanedQuery: String): String =
        normalize(cleanedQuery.map { ocrConfusions[it] ?: it }.joinToString(""))

    /**
     * 在 [pairs] 中为识别中文 [recognized] 找最匹配记录。
     * pairs 中文或英文为空的记录不参与（防错误配对/噪声入库残留）。
     */
    fun match(recognized: String, pairs: List<MemoryPair>): ChineseMatchResult {
        val cleaned = clean(recognized)
        val queryNorm = normalize(cleaned)
        if (queryNorm.isEmpty()) {
            return ChineseMatchResult(
                MatchLevel.NONE, null, 0f, 0f, "未匹配",
                "未识别到中文", cleaned
            )
        }
        val usable = pairs.filter {
            (it.chinese.isNotBlank() || it.chineseAlias.isNotBlank()) && it.english.isNotBlank()
        }
        if (usable.isEmpty()) {
            return ChineseMatchResult(
                MatchLevel.NONE, null, 0f, 0f, "未匹配",
                "记忆库为空或无有效中英文对应", cleaned
            )
        }

        data class Scored(
            val pair: MemoryPair, val score: Float, val method: String,
            val matchedText: String, val source: String
        )

        // 查询侧形近字归一文本（候选侧不归一，防干杯/千杯塌陷）。
        val queryConfused = normalizeQueryConfused(cleaned)

        fun scoreOne(pair: MemoryPair, text: String, source: String): Scored {
            val candNorm = normalize(text)
            return when {
                cleaned == clean(text) -> Scored(pair, 1f, "完全匹配", text, source)
                queryNorm == candNorm -> Scored(pair, 0.99f, "标准化匹配", text, source)
                else -> {
                    // 双通道取高：原始标准化相似度 vs 形近字归一后相似度（封顶，
                    // 压不过任何原始通道的标准化/完全命中）。
                    val plain = similarity(queryNorm, candNorm)
                    val confused = if (queryConfused != queryNorm) {
                        similarity(queryConfused, candNorm)
                            .coerceAtMost(CONFUSION_SCORE_CAP)
                    } else {
                        0f
                    }
                    val score = max(plain, confused)
                    val method = if (confused > plain && score >= MEDIUM_THRESHOLD) {
                        "形近字归一匹配"
                    } else {
                        "模糊匹配"
                    }
                    Scored(pair, score, method, text, source)
                }
            }
        }

        // 每条记录在首选中文与 AI 别名两通道各打分，取高者代表该记录；
        // 第二名仍是另一条记录，保证歧义判断不被同一条的别名干扰。
        val scored = usable.mapNotNull { pair ->
            val channels = mutableListOf<Scored>()
            if (pair.chinese.isNotBlank()) {
                channels += scoreOne(
                    pair, pair.chinese,
                    if (pair.chineseAlias.isNotBlank()) "页面中文" else "中文"
                )
            }
            if (pair.chineseAlias.isNotBlank() &&
                normalize(pair.chineseAlias) != normalize(pair.chinese)
            ) {
                channels += scoreOne(pair, pair.chineseAlias, "AI别名")
            }
            channels.maxByOrNull { it.score }
        }.sortedByDescending { it.score }
        if (scored.isEmpty()) {
            return ChineseMatchResult(
                MatchLevel.NONE, null, 0f, 0f, "未匹配",
                "记忆库为空或无有效中英文对应", cleaned
            )
        }

        val best = scored[0]
        val secondScore = scored.getOrNull(1)?.score ?: 0f
        val margin = best.score - secondScore
        // 短句容错更严：4 字以内错一字占比大，要求更高才自动读。
        val highBar = if (queryNorm.length <= 4) 0.92f else HIGH_THRESHOLD

        // 完全精确匹配（置信度 1.0）豁免歧义降级：近邻记录再像也不降 MEDIUM；
        // 仅当另一条记录也完全精确命中（中文完全相同、无法区分）时才保留歧义保护。
        val exactExempt = best.score >= 1f && best.method == "完全匹配" && secondScore < 1f

        return when {
            exactExempt ||
                (best.score >= highBar &&
                    (margin >= AMBIGUITY_MARGIN || secondScore < MEDIUM_THRESHOLD)) ->
                ChineseMatchResult(
                    MatchLevel.HIGH, best.pair, best.score, secondScore, best.method,
                    "${best.method}（${best.source}），置信度 ${(best.score * 100).toInt()}%，自动朗读",
                    cleaned, best.matchedText, best.source
                )
            best.score >= highBar ->
                ChineseMatchResult(
                    MatchLevel.MEDIUM, best.pair, best.score, secondScore, best.method,
                    "多条相似记录分差太小（${(margin * 100).toInt()}%），等待确认",
                    cleaned, best.matchedText, best.source
                )
            best.score >= MEDIUM_THRESHOLD ->
                ChineseMatchResult(
                    MatchLevel.MEDIUM, best.pair, best.score, secondScore, best.method,
                    "置信度 ${(best.score * 100).toInt()}% 中等（${best.source}），等待确认",
                    cleaned, best.matchedText, best.source
                )
            else ->
                ChineseMatchResult(
                    MatchLevel.NONE, best.pair, best.score, secondScore, "未匹配",
                    "最接近记录置信度仅 ${(best.score * 100).toInt()}%，低于阈值，不朗读",
                    cleaned, best.matchedText, best.source
                )
        }
    }

    /**
     * 文本相似度 0..1：编辑距离比 0.5 + 二元组 Dice 0.3 + LCS 比 0.2。
     * 对少量错字/漏字/多字敏感，对不相关文本给出低分。
     */
    fun similarity(a: String, b: String): Float {
        if (a.isEmpty() || b.isEmpty()) return 0f
        if (a == b) return 1f
        val maxLen = max(a.length, b.length).toFloat()
        val editRatio = 1f - levenshtein(a, b) / maxLen
        val dice = bigramDice(a, b)
        val lcsRatio = lcs(a, b).toFloat() / maxLen
        // 长度差过大直接压低，避免短句蹭长句高分。
        val lenPenalty = min(a.length, b.length).toFloat() / maxLen
        val base = editRatio * 0.5f + dice * 0.3f + lcsRatio * 0.2f
        return (base * (0.55f + 0.45f * lenPenalty)).coerceIn(0f, 1f)
    }

    private fun levenshtein(a: String, b: String): Int {
        var prev = IntArray(b.length + 1) { it }
        var curr = IntArray(b.length + 1)
        for (i in 1..a.length) {
            curr[0] = i
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                curr[j] = minOf(prev[j] + 1, curr[j - 1] + 1, prev[j - 1] + cost)
            }
            val tmp = prev; prev = curr; curr = tmp
        }
        return prev[b.length]
    }

    private fun bigramDice(a: String, b: String): Float {
        if (a.length < 2 || b.length < 2) return if (a == b) 1f else 0f
        val gramsA = (0 until a.length - 1).map { a.substring(it, it + 2) }.toSet()
        val gramsB = (0 until b.length - 1).map { b.substring(it, it + 2) }.toSet()
        val common = gramsA.intersect(gramsB).size
        return 2f * common / (gramsA.size + gramsB.size)
    }

    private fun lcs(a: String, b: String): Int {
        var prev = IntArray(b.length + 1)
        var curr = IntArray(b.length + 1)
        for (i in 1..a.length) {
            for (j in 1..b.length) {
                curr[j] = if (a[i - 1] == b[j - 1]) prev[j - 1] + 1
                else max(prev[j], curr[j - 1])
            }
            val tmp = prev; prev = curr; curr = tmp
            curr.fill(0)
        }
        return prev[b.length]
    }
}

/**
 * 防重复朗读闸门：同一中文（标准化后）+同一记录只自动读一次；
 * 切换到新中文才再读；页面离开（连续无中文）后 reset，再出现可重读。
 * 用户手动确认/重读走 [markSpoken] 登记，避免随后自动重复。
 */
class RecitationGate {
    private var lastSpokenKey: String? = null

    fun shouldSpeak(recognizedChinese: String, itemId: Long): Boolean {
        val key = keyOf(recognizedChinese, itemId)
        return key.isNotEmpty() && key != lastSpokenKey
    }

    fun markSpoken(recognizedChinese: String, itemId: Long) {
        lastSpokenKey = keyOf(recognizedChinese, itemId)
    }

    /** 当前中文变化为未匹配/无中文时调用，允许之后同句再读。 */
    fun reset() {
        lastSpokenKey = null
    }

    private fun keyOf(chinese: String, itemId: Long): String {
        val norm = ChineseMatcher.normalize(chinese)
        return if (norm.isEmpty()) "" else "$itemId:$norm"
    }
}

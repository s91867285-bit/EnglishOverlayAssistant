package com.example.englishoverlay.ocr

import kotlin.math.abs
import kotlin.math.hypot

/**
 * OCR 多阶段流水线（V2 专项整改，纯 Kotlin、无 Android 依赖，可单元测试）。
 *
 * 流程：区域筛选 → 文字块分类 → 质量评分 → 英语候选过滤 → 句子组合。
 * Gemini 只处理本流水线输出的候选（见 TranslationService），
 * 原始 OCR 结果保留在 [OcrPipelineResult.rawText] 与每个文字块中，不被覆盖。
 *
 * 针对班级小管家英语学习页（单词页 / 多行句子页）调优：
 * - 状态栏（时间、网速、5G、电量）与顶部系统提示（如“屏幕共享中”）整行排除；
 * - 音标行（/brɪŋ ə'baʊt/）排除；中文释义、按钮、菜单文字排除；
 * - 页面中央大字号英语单词/短语/句子优先，低分宁可不输出。
 */

/** 一个 OCR 文字行（ML Kit Line 级别），坐标为 OCR 输入图坐标系。 */
data class OcrTextBlock(
    val text: String,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
    /** ML Kit 元素置信度均值 0..1，未知为 -1。 */
    val confidence: Float = -1f
) {
    val width: Int get() = (right - left).coerceAtLeast(0)
    val height: Int get() = (bottom - top).coerceAtLeast(0)
    val centerX: Float get() = (left + right) / 2f
    val centerY: Float get() = (top + bottom) / 2f
}

enum class OcrCategory(val label: String) {
    WORD("英语单词"),
    PHRASE("英语短语"),
    SENTENCE("英语句子"),
    MIXED("中英文混合"),
    SYSTEM("系统状态信息"),
    UI("页面按钮/菜单"),
    PHONETIC("音标"),
    OTHER("无关文字")
}

/** 单个文字块的分类与评分结果，调试页直接展示。 */
data class ScoredBlock(
    val block: OcrTextBlock,
    val category: OcrCategory,
    /** 0..100 质量评分。 */
    val score: Int,
    val accepted: Boolean,
    /** 接受/过滤原因（中文，调试页展示）。 */
    val reason: String,
    /** 实际进入候选的文本（混合内容时为提取出的英文部分）。 */
    val extractedText: String
)

data class OcrPipelineResult(
    /** 最终英语学习内容（已组合句子、去重），供翻译/朗读/记忆使用。 */
    val segments: List<String>,
    /** 全部文字块的分类评分（含被过滤项及原因）。 */
    val scored: List<ScoredBlock>,
    /** ML Kit 原始识别文本（未过滤），与 AI 修正结果分开保存。 */
    val rawText: String,
    /** 识别区域说明（调试页展示）。 */
    val regionDescription: String,
    val imageWidth: Int,
    val imageHeight: Int,
    /** OCR + 流水线耗时（毫秒），由调用方填充。 */
    var elapsedMs: Long = 0L,
    /** Gemini 修正前文本（候选拼接），调试对比用。 */
    var beforeAiText: String = "",
    /** Gemini 修正后文本，调试对比用。 */
    var afterAiText: String = ""
)

object OcrPipeline {

    /** 可配置识别区域：顶部排除比例（状态栏+系统提示），竖屏/横屏分别设置。 */
    var topExcludeRatioPortrait = 0.055f
    var topExcludeRatioLandscape = 0.09f

    /** 底部排除比例（导航栏/底部按钮区）。 */
    var bottomExcludeRatioPortrait = 0.035f
    var bottomExcludeRatioLandscape = 0.06f

    /** 候选接受阈值：低于此分不作为正式学习内容。 */
    var acceptThreshold = 55

    private val speedRegex = Regex("""\d+(\.\d+)?\s*(KB|MB|GB|B)/s""", RegexOption.IGNORE_CASE)
    private val timeRegex = Regex("""^\d{1,2}:\d{2}(:\d{2})?$""")
    private val batteryRegex = Regex("""^\d{1,3}\s*%$""")
    private val dateRegex = Regex("""^\d{4}[-/]\d{1,2}[-/]\d{1,2}$|^\d{1,2}[-/]\d{1,2}$""")
    private val whitespaceRegex = Regex("\\s+")
    private val percentNumberRegex = Regex("""\d+(\.\d+)?%?""")
    private val wordRegex = Regex("[A-Za-z]+(?:['-][A-Za-z]+)?")
    private val englishRunRegex = Regex("[A-Za-z][A-Za-z0-9 ,.'’!?;:()\\-]*[A-Za-z.!?]")
    private val networkTokens = setOf("4g", "5g", "3g", "2g", "wi-fi", "wifi", "lte", "volte", "hd")
    private val phoneticChars = setOf('ɪ', 'ʊ', 'ə', 'ʃ', 'ʒ', 'θ', 'ð', 'ŋ', 'æ', 'ɑ', 'ɔ', 'ʌ', 'ɜ', 'ɒ', 'ˈ', 'ˌ')

    /** 本应用自身悬浮窗文字，永不作为学习内容。 */
    private val ownUiTexts = listOf(
        "英语助手", "开始记忆", "结束记忆", "朗读并记忆", "等待识别", "暂无翻译",
        "正在分析", "正在翻译", "处理失败", "AI 未启用", "等待识别英文", "重新识别",
        "背诵辅助", "结束背诵", "未找到匹配", "等待确认", "已自动朗读"
    )

    /** 页面按钮/菜单常见英文（仅在短文本且靠边/小字号时才判定，避免误删单词学习内容）。 */
    private val uiWords = setOf(
        "settings", "search", "submit", "next", "back", "home", "menu", "ok",
        "cancel", "confirm", "done", "close", "more", "share", "login", "sign",
        "download", "upload", "refresh", "loading", "please", "wait"
    )

    /**
     * @param ballNorm 悬浮球归一化位置 [cx, cy, radius/屏宽]，无悬浮球传 null。
     */
    fun process(
        blocks: List<OcrTextBlock>,
        imageWidth: Int,
        imageHeight: Int,
        ballNorm: FloatArray? = null,
        panelRectNorm: FloatArray? = null
    ): OcrPipelineResult {
        val w = imageWidth.coerceAtLeast(1)
        val h = imageHeight.coerceAtLeast(1)
        val landscape = w > h
        val topRatio = if (landscape) topExcludeRatioLandscape else topExcludeRatioPortrait
        val bottomRatio = if (landscape) bottomExcludeRatioLandscape else bottomExcludeRatioPortrait
        val regionDesc = "顶部排除 ${(topRatio * 100).toInt()}%（状态栏/系统提示），" +
            "底部排除 ${(bottomRatio * 100).toInt()}%（导航区），" +
            (if (ballNorm != null) "悬浮球区域排除" else "无悬浮球区域") +
            if (panelRectNorm != null) "，展开面板区域排除（实时识别）" else ""

        val scored = blocks
            .filter { it.text.isNotBlank() }
            .map { scoreBlock(it, w, h, topRatio, bottomRatio, ballNorm, panelRectNorm) }
            .sortedWith(compareBy({ it.block.top }, { it.block.left }))

        val accepted = scored.filter { it.accepted }
        val segments = combineSegments(accepted, w)
        return OcrPipelineResult(
            segments = segments,
            scored = scored,
            rawText = blocks.joinToString("\n") { it.text },
            regionDescription = regionDesc,
            imageWidth = w,
            imageHeight = h,
            beforeAiText = segments.joinToString("\n")
        )
    }

    private fun scoreBlock(
        block: OcrTextBlock,
        w: Int,
        h: Int,
        topRatio: Float,
        bottomRatio: Float,
        ballNorm: FloatArray?,
        panelRectNorm: FloatArray? = null
    ): ScoredBlock {
        val text = normalizeBlockText(block.text)
        val centerYRatio = block.centerY / h
        val heightRatio = block.height.toFloat() / h

        fun reject(category: OcrCategory, score: Int, reason: String) =
            ScoredBlock(block, category, score.coerceIn(0, 100), false, reason, text)

        // ---- 几何校验：零高/零宽/反转矩形/完全屏外块直接拒绝 ----
        if (block.right <= block.left || block.bottom <= block.top) {
            return reject(OcrCategory.OTHER, 0, "文字块几何无效（零宽高/坐标反转）")
        }
        if (block.right <= 0 || block.bottom <= 0 || block.left >= w || block.top >= h) {
            return reject(OcrCategory.OTHER, 0, "文字块完全位于屏幕外")
        }
        if (text.isEmpty()) {
            return reject(OcrCategory.OTHER, 0, "清理后无有效文本")
        }

        // ---- 第一阶段：区域筛选 ----
        if (centerYRatio < topRatio) {
            return reject(OcrCategory.SYSTEM, 0, "位于顶部状态栏/系统提示区域")
        }
        if (centerYRatio > 1f - bottomRatio) {
            return reject(OcrCategory.UI, 0, "位于底部导航区域")
        }
        if (ballNorm != null && ballNorm.size >= 3) {
            val dx = ballNorm[0] * w - block.centerX
            val dy = ballNorm[1] * h - block.centerY
            val radiusPx = ballNorm[2] * w
            if (hypot(dx, dy) < radiusPx * 1.35f) {
                return reject(OcrCategory.UI, 0, "位于悬浮球自身区域")
            }
        }
        if (panelRectNorm != null && panelRectNorm.size >= 4) {
            val marginX = w * 0.01f
            val marginY = h * 0.01f
            if (block.centerX >= panelRectNorm[0] * w - marginX &&
                block.centerX <= panelRectNorm[2] * w + marginX &&
                block.centerY >= panelRectNorm[1] * h - marginY &&
                block.centerY <= panelRectNorm[3] * h + marginY
            ) {
                return reject(OcrCategory.UI, 0, "位于展开面板自身区域（实时识别排除）")
            }
        }
        if (ownUiTexts.any { text.contains(it) }) {
            return reject(OcrCategory.UI, 0, "本应用悬浮窗文字")
        }

        // ---- 第二阶段：系统状态信息（格式+位置+上下文综合判断） ----
        val lower = text.lowercase()
        val isSystem = speedRegex.containsMatchIn(text) ||
            timeRegex.matches(text) ||
            batteryRegex.matches(text) ||
            dateRegex.matches(text) ||
            lower in networkTokens ||
            (lower.split(" ").all { it in networkTokens || it.matches(percentNumberRegex) } &&
                text.any { it.isDigit() })
        if (isSystem) {
            return reject(OcrCategory.SYSTEM, 5, "系统状态信息（网速/时间/电量/网络标识）")
        }

        // ---- 音标行 ----
        // 斜杠包裹但词数多的更像正常句子（如 /.../.../ 引用），不判音标行。
        val phoneticCount = text.count { it in phoneticChars }
        val slashWrapped = text.startsWith("/") && text.endsWith("/") && text.length > 2
        if ((slashWrapped && extractWords(text).size <= 3) || phoneticCount >= 2) {
            return reject(OcrCategory.PHONETIC, 10, "音标行，非学习目标文本")
        }

        // ---- 第三阶段：内容分类 ----
        val englishLetters = text.count { it in 'a'..'z' || it in 'A'..'Z' }
        val chineseChars = text.count { it in '一'..'鿿' }
        val digits = text.count { it.isDigit() }
        if (englishLetters == 0) {
            return reject(OcrCategory.OTHER, 0, "无英文字符")
        }

        var extracted = text
        var category: OcrCategory
        val words = extractWords(text)
        if (chineseChars > 0) {
            // 中英文混合：只提取真正的英文部分（如“例句：The new policy ...”）。
            val englishPart = extractEnglishRun(text)
            if (englishPart == null || extractWords(englishPart).size < 2) {
                return reject(OcrCategory.MIXED, 15, "中英文混合且英文部分过短")
            }
            extracted = englishPart
            category = classifyByWords(extractWords(englishPart), englishPart)
        } else {
            category = classifyByWords(words, text)
        }
        val extractedWords = extractWords(extracted)

        // 页面按钮/菜单：短英文 + 靠边或小字号才判定，中央大字号单词不受影响。
        val nearEdge = centerYRatio < 0.12f || centerYRatio > 0.88f ||
            block.left < w * 0.04f || block.right > w * 0.96f
        if (extractedWords.size <= 2 &&
            extractedWords.all { it.lowercase() in uiWords } &&
            (nearEdge || heightRatio < 0.014f)
        ) {
            return reject(OcrCategory.UI, 20, "页面按钮/菜单文字")
        }

        // ---- 第四阶段：质量评分 ----
        var score = 0
        val letterTotal = (englishLetters + chineseChars).coerceAtLeast(1)
        score += (englishLetters.toFloat() / letterTotal * 35).toInt()
        score += when {
            extractedWords.size >= 5 -> 18
            extractedWords.size in 2..4 -> 14
            extractedWords.size == 1 && extractedWords[0].length >= 3 -> 8
            else -> 0
        }
        score += when {
            heightRatio >= 0.03f -> 15
            heightRatio >= 0.018f -> 10
            heightRatio >= 0.01f -> 5
            heightRatio < 0.008f -> -10
            else -> 0
        }
        score += when {
            centerYRatio in 0.10f..0.88f -> 12
            centerYRatio < 0.08f || centerYRatio > 0.93f -> -25
            else -> 0
        }
        if (block.confidence >= 0f) score += (block.confidence * 10).toInt()
        // 单词结构合理性：多数单词含元音。
        if (extractedWords.isNotEmpty()) {
            val withVowel = extractedWords.count { word ->
                word.lowercase().any { it in "aeiouy" }
            }
            if (withVowel.toFloat() / extractedWords.size >= 0.7f) score += 8
        }
        // 数字占比高且词数少，多半是系统/统计信息；含数字的完整句子不受此罚。
        if (digits > 0 && extractedWords.size < 4 && digits.toFloat() / text.length > 0.3f) {
            score -= 20
        }
        if (chineseChars > 0) score -= 5
        score = score.coerceIn(0, 100)

        val accepted = score >= acceptThreshold
        val reason = if (accepted) {
            "${category.label}，评分 $score 达标"
        } else {
            "评分 $score 低于阈值 $acceptThreshold，暂不作为学习内容"
        }
        if (chineseChars > 0 && accepted) category = OcrCategory.MIXED
        return ScoredBlock(block, category, score, accepted, reason, extracted)
    }

    private fun classifyByWords(words: List<String>, text: String): OcrCategory = when {
        words.size >= 5 -> OcrCategory.SENTENCE
        words.size in 2..4 -> OcrCategory.PHRASE
        words.size == 1 -> OcrCategory.WORD
        else -> OcrCategory.OTHER
    }

    private fun extractWords(text: String): List<String> =
        wordRegex.findAll(text).map { it.value }.toList()

    /** 从中英文混合文本中提取最长的连续英文片段（允许内部空格与句末标点）。 */
    private fun extractEnglishRun(text: String): String? {
        val match = englishRunRegex
            .findAll(text)
            .maxByOrNull { it.value.length }
            ?: return null
        return match.value.trim().trim(',', ';', ':')
    }

    /**
     * 文字块文本归一：全角英文/数字/标点转半角，剥离 emoji 与控制字符，
     * 弯引号统一为直引号，空白折叠。原始 OCR 仍保留在 block.text/rawText。
     */
    private fun normalizeBlockText(raw: String): String {
        val sb = StringBuilder(raw.length)
        for (ch in raw) {
            when {
                ch in '！'..'～' -> sb.append((ch.code - 0xFEE0).toChar())
                ch == '　' -> sb.append(' ')
                ch == '‘' || ch == '’' -> sb.append('\'')
                ch == '“' || ch == '”' -> sb.append('"')
                // 控制字符（保留空白类，稍后折叠）、删除符、零宽连接符、变体选择符。
                ch.isISOControl() && !ch.isWhitespace() -> Unit
                ch == '\u200D' || ch == '\uFE0F' -> Unit
                // emoji 多为代理对；杂项符号/装饰符号区（★☀✂➿等）一并剥离，
                // 避免污染 segment 与朗读文本。
                ch.isHighSurrogate() || ch.isLowSurrogate() -> Unit
                ch.code in 0x2600..0x27BF -> Unit
                else -> sb.append(ch)
            }
        }
        return sb.toString().replace(whitespaceRegex, " ").trim()
    }

    /**
     * 句子组合：相邻候选行在垂直距离近、字号相近、水平对齐时合并，
     * 解决多行句子被 OCR 拆行的问题；不同字号/大间距的单词与例句保持分开。
     */
    private fun combineSegments(accepted: List<ScoredBlock>, imageWidth: Int): List<String> {
        if (accepted.isEmpty()) return emptyList()
        val out = mutableListOf<String>()
        var current = accepted[0].extractedText
        var prev = accepted[0]
        for (i in 1 until accepted.size) {
            val next = accepted[i]
            // 相邻重复行（OCR 重影/动画残留）直接跳过，不拼成「apple apple」。
            if (segmentKey(next.extractedText) == segmentKey(prev.extractedText)) {
                prev = next
                continue
            }
            val gap = next.block.top - prev.block.bottom
            val avgHeight = ((prev.block.height + next.block.height) / 2f).coerceAtLeast(1f)
            val heightRatio = prev.block.height.toFloat() / next.block.height.coerceAtLeast(1)
            val leftAligned = abs(prev.block.left - next.block.left) < imageWidth * 0.18f
            val xOverlap = next.block.left < prev.block.right && prev.block.left < next.block.right
            val prevEndsSentence = current.trimEnd().lastOrNull() in listOf('.', '!', '?', '…')
            val nextStartsLower = next.extractedText.firstOrNull()?.isLowerCase() == true
            val shouldJoin = gap < avgHeight * 1.4f && gap > -avgHeight &&
                heightRatio in 0.55f..1.8f && (leftAligned || xOverlap) &&
                (!prevEndsSentence || nextStartsLower)
            if (shouldJoin) {
                current = if (current.endsWith("-")) {
                    current.dropLast(1) + next.extractedText
                } else {
                    "$current ${next.extractedText}"
                }
            } else {
                out += current
                current = next.extractedText
            }
            prev = next
        }
        out += current
        // 去重（忽略大小写与首尾标点差异）。
        val seen = LinkedHashSet<String>()
        return out.filter { seen.add(segmentKey(it)) }
    }

    private fun segmentKey(text: String): String =
        text.lowercase().trim('.', ' ', ',', '!', '?')
}

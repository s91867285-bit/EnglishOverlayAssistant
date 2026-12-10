package com.example.englishoverlay.ocr

import kotlin.math.abs
import kotlin.math.hypot

/**
 * V4 背诵辅助中文提取（纯 Kotlin，可单元测试）。
 *
 * 从同一帧 OCR 文字块中提取中文候选：排除状态栏/底部导航/悬浮球/展开面板/
 * 本应用自身文字/系统信息/页面按钮，保留以中文为主的文字行，
 * 相邻行（字号相近、垂直相近）合并为完整中文句，
 * 按字号、位置、中文占比评分排序。英文流水线不受影响。
 */
object ChineseOcrExtractor {

    /** 本应用自身文字（含背诵/记忆模式面板文案），永不作为页面中文。 */
    private val ownUiTexts = listOf(
        "英语助手", "开始记忆", "结束记忆", "朗读并记忆", "背诵辅助", "结束背诵",
        "等待识别", "暂无翻译", "正在分析", "正在翻译", "处理失败", "AI未启用",
        "重新识别", "实时识别中", "未找到匹配", "未找到对应英文", "未匹配",
        "等待确认", "已自动朗读", "识别中文", "匹配英文", "置信度",
        "等待翻译", "保存中", "中文未就绪", "已保存到记忆", "确认朗读"
    )

    /**
     * 班级小管家 UI 强短语（V4.3）：整行包含即排除。真机截图里
     * 「背诵评测」标签曾被误选为背诵中文、「背诵已隐藏原文」是占位框，
     * 都不是题目中文。短语足够具体，不会误伤正常句子。
     */
    private val strongUiPhrases = listOf(
        "背诵评测", "跟读评测", "朗读评测", "背诵已隐藏原文", "已隐藏原文",
        "隐藏原文", "点击录音", "提交遇到问题", "屏幕共享中", "开始答题",
        "重新录音", "录音中", "请录音", "答题卡", "交卷"
    )

    /** 班级小管家等页面按钮/菜单短语（整行等于才排除，避免误伤含这些词的句子）。 */
    private val uiPhrases = listOf(
        "答题", "跟读题", "背诵题", "背诵", "朗读", "录音", "跟读",
        "下一题", "上一题", "提交", "完成", "返回", "设置",
        "播放", "暂停", "继续", "跳过", "上一句", "下一句", "重听", "原音"
    )

    /** 题号进度：第3题 / 共12题 / 第十二题（整行以此为主时排除，混排时先剥离）。 */
    private val questionIndexRegex =
        Regex("""第[0-9一二三四五六七八九十百]+题|共[0-9一二三四五六七八九十百]+题""")

    private val speedRegex = Regex("""\d+(\.\d+)?\s*(KB|MB|GB|B)/s""", RegexOption.IGNORE_CASE)

    private val whitespaceRegex = Regex("\\s+")

    data class ChineseCandidate(val text: String, val score: Int)

    /**
     * @return 中文候选（已合并多行、去重），按评分降序；无中文返回空。
     */
    fun extract(
        blocks: List<OcrTextBlock>,
        imageWidth: Int,
        imageHeight: Int,
        ballNorm: FloatArray? = null,
        panelRectNorm: FloatArray? = null
    ): List<ChineseCandidate> {
        val w = imageWidth.coerceAtLeast(1)
        val h = imageHeight.coerceAtLeast(1)
        val landscape = w > h
        val topRatio = if (landscape) 0.09f else 0.055f
        val bottomRatio = if (landscape) 0.06f else 0.035f

        data class Line(val block: OcrTextBlock, val text: String, val score: Int)

        val lines = blocks.mapNotNull { block ->
            // 几何校验：零宽高/坐标反转/完全屏外块不参与提取。
            if (block.right <= block.left || block.bottom <= block.top) return@mapNotNull null
            if (block.right <= 0 || block.bottom <= 0 ||
                block.left >= w || block.top >= h
            ) return@mapNotNull null
            // 先剥离混排的题号进度（如「第3题你猜怎么着？」），再判 UI。
            // 全角数字/标点转半角、剥离控制字符，与匹配侧归一保持一致。
            val text = normalizeBlockText(block.text)
                .replace(questionIndexRegex, "")
            if (text.isEmpty()) return@mapNotNull null
            val centerYRatio = block.centerY / h
            if (centerYRatio < topRatio || centerYRatio > 1f - bottomRatio) return@mapNotNull null
            if (ballNorm != null && ballNorm.size >= 3) {
                val dx = ballNorm[0] * w - block.centerX
                val dy = ballNorm[1] * h - block.centerY
                if (hypot(dx, dy) < ballNorm[2] * w * 1.35f) return@mapNotNull null
            }
            if (panelRectNorm != null && panelRectNorm.size >= 4) {
                val marginX = w * 0.01f
                val marginY = h * 0.01f
                if (block.centerX >= panelRectNorm[0] * w - marginX &&
                    block.centerX <= panelRectNorm[2] * w + marginX &&
                    block.centerY >= panelRectNorm[1] * h - marginY &&
                    block.centerY <= panelRectNorm[3] * h + marginY
                ) return@mapNotNull null
            }
            if (ownUiTexts.any { text.contains(it) }) return@mapNotNull null
            if (speedRegex.containsMatchIn(text)) return@mapNotNull null
            if (strongUiPhrases.any { text.contains(it) }) return@mapNotNull null
            if (uiPhrases.any { text == it }) return@mapNotNull null

            val chinese = text.count { it in '一'..'鿿' }
            if (chinese < 2) return@mapNotNull null
            val ratio = chinese.toFloat() / text.length
            if (ratio < 0.5f) return@mapNotNull null

            var score = (ratio * 40).toInt()
            val heightRatio = block.height.toFloat() / h
            score += when {
                heightRatio >= 0.03f -> 25
                heightRatio >= 0.018f -> 16
                heightRatio >= 0.01f -> 8
                else -> 0
            }
            // 位置：题目中文多在上中部；顶部标题/标签区（答题/背诵评测一带）
            // 降权，底部录音按钮区同样降权。
            score += when {
                centerYRatio < 0.14f -> -25
                centerYRatio in 0.14f..0.62f -> 18
                centerYRatio <= 0.85f -> 6
                else -> -10
            }
            // 水平居中更像题目句；带句末标点（？。！）加分。
            val centerXRatio = block.centerX / w
            if (centerXRatio in 0.32f..0.68f) score += 10
            if (text.lastOrNull() in listOf('？', '。', '！', '?', '.', '!')) score += 18
            score += minOf(chinese, 20)
            if (block.confidence >= 0f) score += (block.confidence * 10).toInt()
            Line(block, text, score)
        }.sortedWith(compareBy({ it.block.top }, { it.block.left }))

        if (lines.isEmpty()) return emptyList()

        // 相邻行合并：垂直间距小、字号相近、水平重叠/对齐 → 同一句多行显示。
        val merged = mutableListOf<ChineseCandidate>()
        var currentText = lines[0].text
        var currentScore = lines[0].score
        var prev = lines[0]
        for (i in 1 until lines.size) {
            val next = lines[i]
            // 相邻重复行（OCR 重影）跳过，不拼成重复中文。
            if (next.text == prev.text) {
                prev = next
                continue
            }
            val gap = next.block.top - prev.block.bottom
            val avgHeight = ((prev.block.height + next.block.height) / 2f).coerceAtLeast(1f)
            val heightRatio = prev.block.height.toFloat() / next.block.height.coerceAtLeast(1)
            val xOverlap = next.block.left < prev.block.right && prev.block.left < next.block.right
            val leftAligned = abs(prev.block.left - next.block.left) < w * 0.18f
            val prevEnds = currentText.lastOrNull() in listOf('。', '！', '？', '…')
            val shouldJoin = gap < avgHeight * 1.3f && gap > -avgHeight &&
                heightRatio in 0.55f..1.8f && (xOverlap || leftAligned) && !prevEnds
            if (shouldJoin) {
                currentText += next.text
                currentScore = maxOf(currentScore, next.score)
            } else {
                merged += ChineseCandidate(currentText, currentScore)
                currentText = next.text
                currentScore = next.score
            }
            prev = next
        }
        merged += ChineseCandidate(currentText, currentScore)

        val seen = LinkedHashSet<String>()
        return merged
            .filter { seen.add(it.text) }
            .sortedByDescending { it.score }
    }

    /**
     * 全角字母/数字转半角（保留中文标点原文，页面中文要原样存入记忆库）、
     * 剥离控制字符/emoji 代理对、去空白（中文句内不留空格）。
     */
    private fun normalizeBlockText(raw: String): String {
        val sb = StringBuilder(raw.length)
        for (ch in raw) {
            when {
                ch in '０'..'９' || ch in 'Ａ'..'Ｚ' || ch in 'ａ'..'ｚ' ->
                    sb.append((ch.code - 0xFEE0).toChar())
                ch.isISOControl() -> Unit
                ch.isHighSurrogate() || ch.isLowSurrogate() -> Unit
                else -> sb.append(ch)
            }
        }
        return sb.toString().trim().replace(whitespaceRegex, "")
    }
}

package com.example.englishoverlay.ocr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * V2 OCR 流水线逻辑测试：以用户提供的两张班级小管家真实页面
 * （图一单词页 bring about、图二多行句子页）构造文字块坐标数据，
 * 覆盖整改指令的十个测试场景。注意：这是本地逻辑测试，
 * 不等同于真实设备截图测试（真机验证状态见整改说明）。
 * 画布按 1080x2400 竖屏构造。
 */
class OcrPipelineTest {

    private fun block(text: String, left: Int, top: Int, right: Int, bottom: Int) =
        OcrTextBlock(text, left, top, right, bottom, 0.95f)

    /** 图一单词页 + 状态栏（时间/网速/5G/电量）+ 屏幕共享提示 + 音标 + 中文释义。 */
    private fun wordPageBlocks() = listOf(
        block("23:43", 60, 30, 200, 80),
        block("147 KB/s", 760, 25, 900, 70),
        block("5G", 910, 25, 970, 70),
        block("45", 990, 25, 1050, 70),
        block("屏幕共享中", 430, 20, 760, 90),
        block("答题", 470, 160, 610, 230),
        block("第1题", 110, 340, 230, 390),
        block("共31题", 850, 340, 990, 390),
        block("跟读题", 470, 420, 610, 470),
        block("bring about", 290, 520, 790, 640),
        block("/brɪŋ ə'baʊt/", 380, 660, 700, 720),
        block("带来 引起", 430, 1030, 650, 1100),
        block("v.短语 带来；引起", 330, 1180, 750, 1240),
        block("例句：The new policy will bring about", 140, 1330, 900, 1390),
        block("significant changes in the education system.", 140, 1410, 940, 1470),
        block("新政策将会给教育系统带来重大变化。", 140, 1490, 800, 1540),
        block("点击录音", 430, 2050, 650, 2110)
    )

    /** 图二多行句子页。 */
    private fun sentencePageBlocks() = listOf(
        block("23:44", 60, 30, 200, 80),
        block("55.1 KB/s", 740, 25, 900, 70),
        block("5G", 910, 25, 970, 70),
        block("答题", 470, 160, 610, 230),
        block("These technologies", 150, 520, 930, 640),
        block("can then be used to", 140, 660, 900, 780),
        block("help build stations on", 130, 800, 970, 920),
        block("Mars and other", 230, 940, 850, 1060),
        block("planets.", 330, 1080, 750, 1200),
        block("然后，这些技术可以用于帮助在火星和其他行星上建造空间站。", 90, 1240, 990, 1330),
        block("点击播放", 430, 1980, 650, 2040)
    )

    @Test
    fun scenario1_wordPage_keepsPhraseAndExample() {
        val result = OcrPipeline.process(wordPageBlocks(), 1080, 2400)
        assertTrue(result.segments.any { it == "bring about" })
        assertTrue(result.segments.any { it.contains("The new policy will bring about") })
    }

    @Test
    fun scenario2_sentencePage_joinsLinesIntoOneSentence() {
        val result = OcrPipeline.process(sentencePageBlocks(), 1080, 2400)
        assertEquals(1, result.segments.size)
        assertEquals(
            "These technologies can then be used to help build stations on Mars and other planets.",
            result.segments[0]
        )
    }

    @Test
    fun scenario3_mixedChineseEnglish_extractsEnglishOnly() {
        val result = OcrPipeline.process(wordPageBlocks(), 1080, 2400)
        assertFalse(result.segments.any { it.contains("例句") })
        assertFalse(result.segments.any { it.contains("带来") })
    }

    @Test
    fun scenario4_statusBarSpeed_filtered() {
        val result = OcrPipeline.process(wordPageBlocks(), 1080, 2400)
        assertFalse(result.segments.any { it.contains("KB/s") || it.contains("5G") })
        val speed = result.scored.first { it.block.text.contains("KB/s") }
        assertFalse(speed.accepted)
    }

    @Test
    fun scenario5_buttonsAndMenus_filtered() {
        val blocks = wordPageBlocks() + listOf(
            block("Settings", 880, 300, 1040, 345),
            block("Submit", 60, 2260, 240, 2310)
        )
        val result = OcrPipeline.process(blocks, 1080, 2400)
        assertFalse(result.segments.any { it.equals("Settings", true) })
        assertFalse(result.segments.any { it.equals("Submit", true) })
    }

    @Test
    fun scenario6_topSystemNotice_filtered() {
        val result = OcrPipeline.process(wordPageBlocks(), 1080, 2400)
        assertFalse(result.segments.any { it.contains("屏幕共享") })
        assertFalse(result.segments.any { it.contains("23:43") })
    }

    @Test
    fun scenario7_landscape_stillWorks() {
        val blocks = listOf(
            block("12:30", 60, 20, 200, 65),
            block("3.5 MB/s", 1900, 20, 2100, 65),
            block("Knowledge is power.", 700, 450, 1700, 580)
        )
        val result = OcrPipeline.process(blocks, 2400, 1080)
        assertEquals(listOf("Knowledge is power."), result.segments)
    }

    @Test
    fun scenario8_portrait_singleWord() {
        val blocks = listOf(block("apple", 400, 900, 680, 1020))
        val result = OcrPipeline.process(blocks, 1080, 2400)
        assertEquals(listOf("apple"), result.segments)
    }

    @Test
    fun scenario9_overlayBallRegion_excluded() {
        val blocks = sentencePageBlocks() + block("English assistant", 860, 700, 1070, 760)
        val ball = floatArrayOf(0.90f, 0.30f, 0.06f)
        val result = OcrPipeline.process(blocks, 1080, 2400, ball)
        assertFalse(result.segments.any { it.contains("assistant") })
    }

    @Test
    fun scenario9b_expandedPanelRegion_excludedForRealtime() {
        // 面板展开实时识别：面板内的旧英文不得被识别回去，面板外新句正常识别。
        val blocks = listOf(
            block("Could you be our guide?", 120, 700, 960, 790),
            block("Sure, follow me please.", 120, 1500, 960, 1590)
        )
        val panel = floatArrayOf(0.05f, 0.55f, 0.95f, 0.85f)
        val result = OcrPipeline.process(blocks, 1080, 2400, null, panel)
        assertEquals(listOf("Could you be our guide?"), result.segments)
    }

    @Test
    fun scenario10_offline_pipelineNeedsNoNetwork() {
        // 流水线为纯本地逻辑：断网时分类/过滤/组合照常工作，
        // AI 不可用时上层走本地翻译兜底（TranslationService）。
        val result = OcrPipeline.process(sentencePageBlocks(), 1080, 2400)
        assertTrue(result.segments.isNotEmpty())
        assertTrue(result.scored.all { it.reason.isNotBlank() })
    }

    @Test
    fun englishWithNumbers_notDeleted() {
        val blocks = listOf(
            block("There are 31 students in our class.", 120, 900, 960, 990)
        )
        val result = OcrPipeline.process(blocks, 1080, 2400)
        assertEquals(1, result.segments.size)
    }

    @Test
    fun phoneticLine_filtered() {
        val result = OcrPipeline.process(wordPageBlocks(), 1080, 2400)
        val phonetic = result.scored.first { it.block.text.startsWith("/") }
        assertFalse(phonetic.accepted)
        assertEquals(OcrCategory.PHONETIC, phonetic.category)
    }
}

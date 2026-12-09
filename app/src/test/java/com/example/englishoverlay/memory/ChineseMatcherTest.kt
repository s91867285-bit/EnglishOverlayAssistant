package com.example.englishoverlay.memory

import com.example.englishoverlay.ocr.ChineseOcrExtractor
import com.example.englishoverlay.ocr.OcrTextBlock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * V4 记忆系统测试：覆盖用户列出的 9 个场景（本地逻辑层）。
 * 持久化场景 9 以「数据重读后仍可匹配」模拟 Room 重开后 pairs() 返回同一数据；
 * 真机 Room 持久化与 TTS 发声需实测，见整改说明未完成项。
 */
class ChineseMatcherTest {

    private val pairs = listOf(
        MemoryPair(1, "I get up at seven every morning.", "我每天早上七点起床。", 1, 1000),
        MemoryPair(2, "Could you be our guide?", "你能做我们的导游吗？", 1, 2000),
        MemoryPair(3, "We need to improve our knowledge of Earth.", "我们需要增进对地球的认识。", 1, 3000),
        MemoryPair(4, "Sure!", "好啊！", 1, 4000)
    )

    // 场景1：完全一致
    @Test
    fun scenario1_exactMatch_autoSpeak() {
        val r = ChineseMatcher.match("我每天早上七点起床。", pairs)
        assertEquals(MatchLevel.HIGH, r.level)
        assertEquals("I get up at seven every morning.", r.best?.english)
        assertEquals("完全匹配", r.method)
    }

    // 场景2：标点/空格不同
    @Test
    fun scenario2_punctuationDifference_normalizedMatch() {
        val r = ChineseMatcher.match("我每天早上七点起床", pairs)
        assertEquals(MatchLevel.HIGH, r.level)
        assertEquals(1L, r.best?.id)
        val r2 = ChineseMatcher.match("你能做我们的导游吗", pairs)
        assertEquals(MatchLevel.HIGH, r2.level)
        assertEquals(2L, r2.best?.id)
    }

    // 场景3：少量 OCR 错字（起床→起未/漏字）
    @Test
    fun scenario3_minorOcrErrors_fuzzyMatch() {
        val r = ChineseMatcher.match("我每天早上七点起未。", pairs)
        assertTrue(r.level == MatchLevel.HIGH || r.level == MatchLevel.MEDIUM)
        assertEquals(1L, r.best?.id)
        val r2 = ChineseMatcher.match("我们需要增进对地球认识。", pairs)
        assertEquals(3L, r2.best?.id)
        assertTrue(r2.confidence >= ChineseMatcher.MEDIUM_THRESHOLD)
    }

    // 场景4：不相关中文不误配
    @Test
    fun scenario4_unrelatedChinese_noFalseMatch() {
        val r = ChineseMatcher.match("今天食堂的红烧肉很好吃。", pairs)
        assertEquals(MatchLevel.NONE, r.level)
    }

    // 场景5：同一句不重复朗读
    @Test
    fun scenario5_sameSentence_notRepeated() {
        val gate = RecitationGate()
        assertTrue(gate.shouldSpeak("我每天早上七点起床。", 1))
        gate.markSpoken("我每天早上七点起床。", 1)
        assertFalse(gate.shouldSpeak("我每天早上七点起床", 1))
        assertFalse(gate.shouldSpeak("我每天早上七点起床。", 1))
    }

    // 场景6：切换下一句自动读新英文
    @Test
    fun scenario6_switchSentence_speaksNew() {
        val gate = RecitationGate()
        gate.markSpoken("我每天早上七点起床。", 1)
        val r = ChineseMatcher.match("你能做我们的导游吗？", pairs)
        assertEquals(MatchLevel.HIGH, r.level)
        assertTrue(gate.shouldSpeak("你能做我们的导游吗？", r.best!!.id))
        // 切回上一句（中间隔了别的句子）可再读
        gate.markSpoken("你能做我们的导游吗？", 2)
        assertTrue(gate.shouldSpeak("我每天早上七点起床。", 1))
    }

    // 场景7：数据库没有的中文正确提示不朗读
    @Test
    fun scenario7_notInLibrary_noneWithReason() {
        val r = ChineseMatcher.match("量子计算机的原理非常复杂难懂。", pairs)
        assertEquals(MatchLevel.NONE, r.level)
        assertTrue(r.reason.contains("不朗读") || r.reason.contains("低于阈值"))
        val empty = ChineseMatcher.match("我每天早上七点起床。", emptyList())
        assertEquals(MatchLevel.NONE, empty.level)
    }

    // 场景8：修改英文后读修改后的内容
    @Test
    fun scenario8_editedEnglish_isUsed() {
        val edited = pairs.map {
            if (it.id == 1L) it.copy(english = "I wake up at 7 every morning.") else it
        }
        val r = ChineseMatcher.match("我每天早上七点起床。", edited)
        assertEquals("I wake up at 7 every morning.", r.best?.english)
    }

    // 场景9：关闭重开后仍能匹配（重读持久化数据模拟）
    @Test
    fun scenario9_afterReopen_stillMatches() {
        val reloaded = pairs.map { it.copy() }
        val r = ChineseMatcher.match("我们需要增进对地球的认识。", reloaded)
        assertEquals(MatchLevel.HIGH, r.level)
        assertEquals(3L, r.best?.id)
    }

    // 多条相似无法确定 → 中等置信等确认，不自动读
    @Test
    fun ambiguousSimilar_mediumNotAuto() {
        val similar = listOf(
            MemoryPair(10, "I get up at seven.", "我七点起床。", 1, 1),
            MemoryPair(11, "I get up at eight.", "我八点起床。", 1, 2)
        )
        val r = ChineseMatcher.match("我九点起床。", similar)
        assertTrue(r.level != MatchLevel.HIGH)
    }

    // 中文提取：排除状态栏/按钮/面板，保留背诵中文句
    @Test
    fun chineseExtractor_filtersUiKeepsSentence() {
        fun block(text: String, l: Int, t: Int, r: Int, b: Int) =
            OcrTextBlock(text, l, t, r, b, 0.95f)
        val blocks = listOf(
            block("19:51", 60, 30, 200, 80),
            block("屏幕共享中", 430, 20, 760, 90),
            block("答题", 470, 160, 610, 230),
            block("我每天早上七点起床。", 200, 700, 880, 790),
            block("点击录音", 430, 2050, 650, 2110),
            block("英语助手", 80, 1300, 300, 1360)
        )
        // 面板矩形覆盖左下（英语助手在面板内）
        val panel = floatArrayOf(0f, 0.52f, 0.62f, 0.75f)
        val candidates = ChineseOcrExtractor.extract(blocks, 1080, 2400, null, panel)
        assertTrue(candidates.isNotEmpty())
        assertEquals("我每天早上七点起床。", candidates.first().text)
        assertTrue(candidates.none { it.text.contains("录音") || it.text.contains("英语助手") })
    }

    // 中文多行合并
    @Test
    fun chineseExtractor_mergesMultiLine() {
        fun block(text: String, l: Int, t: Int, r: Int, b: Int) =
            OcrTextBlock(text, l, t, r, b, 0.95f)
        val blocks = listOf(
            block("我们需要增进对地球", 180, 700, 900, 780),
            block("以及宇宙的认识。", 180, 800, 760, 880)
        )
        val candidates = ChineseOcrExtractor.extract(blocks, 1080, 2400)
        assertEquals(1, candidates.size)
        assertEquals("我们需要增进对地球以及宇宙的认识。", candidates.first().text)
    }

    // V4.3 真机截图布局（2026-12-09 背诵页）：必须选题目中文「你猜怎么着？」，
    // 不能选「背诵评测」标签/「背诵已隐藏原文」占位/题号/录音按钮。
    @Test
    fun chineseExtractor_screenshotLayout_picksQuestionChinese() {
        fun block(text: String, l: Int, top: Int, r: Int, b: Int) =
            OcrTextBlock(text, l, top, r, b, 0.95f)
        val blocks = listOf(
            block("21:11:50", 60, 30, 230, 85),
            block("屏幕共享中", 560, 25, 820, 90),
            block("答题", 500, 170, 590, 225),
            block("第3题", 110, 350, 210, 395),
            block("共12题", 880, 350, 1010, 395),
            block("背诵评测", 460, 420, 620, 465),
            block("背诵已隐藏原文", 380, 790, 700, 855),
            block("你猜怎么着？", 410, 985, 675, 1045),
            block("点击录音", 465, 1855, 620, 1905),
            block("提交遇到问题", 440, 1990, 645, 2035)
        )
        val candidates = ChineseOcrExtractor.extract(blocks, 1080, 2400)
        assertTrue(candidates.isNotEmpty())
        assertEquals("你猜怎么着？", candidates.first().text)
        assertTrue(
            candidates.none {
                it.text.contains("背诵评测") || it.text.contains("隐藏原文") ||
                    it.text.contains("录音") || it.text.contains("答题")
            }
        )
    }

    // V4.3 别名匹配：页面中文与 AI 别名任一命中，debug 显示来源
    @Test
    fun aliasMatch_pageAndAiChannels() {
        val aliased = listOf(
            MemoryPair(20, "Guess what?", "你猜怎么着？", 1, 1, chineseAlias = "猜猜看？"),
            MemoryPair(21, "Hi, Li Rui.", "你好，李锐。", 1, 2, chineseAlias = "嗨，李睿。")
        )
        val byPage = ChineseMatcher.match("你猜怎么着？", aliased)
        assertEquals(MatchLevel.HIGH, byPage.level)
        assertEquals("Guess what?", byPage.best?.english)
        assertEquals("页面中文", byPage.matchedSource)

        val byAlias = ChineseMatcher.match("猜猜看？", aliased)
        assertEquals(MatchLevel.HIGH, byAlias.level)
        assertEquals("Guess what?", byAlias.best?.english)
        assertEquals("AI别名", byAlias.matchedSource)
        assertEquals("猜猜看？", byAlias.matchedChineseText)

        // 有别名也不误配无关中文
        val unrelated = ChineseMatcher.match("今天食堂的红烧肉很好吃。", aliased)
        assertEquals(MatchLevel.NONE, unrelated.level)
    }

    // V4.3 保存决策：页面优先+AI别名 / 等待 / 拒绝空中文
    @Test
    fun savePairing_decisions() {
        val both = SavePairing.plan("你猜怎么着？", "猜猜看？", aiAvailable = true)
        assertEquals(SavePairing.Decision.SAVE_NOW, both.decision)
        assertEquals("你猜怎么着？", both.chinese)
        assertEquals("猜猜看？", both.chineseAlias)

        val same = SavePairing.plan("你猜怎么着？", "你猜怎么着", aiAvailable = true)
        assertEquals("", same.chineseAlias)

        val pageOnly = SavePairing.plan("你猜怎么着？", "", aiAvailable = true)
        assertEquals(SavePairing.Decision.SAVE_NOW, pageOnly.decision)
        assertTrue(pageOnly.fetchAliasLater)

        val aiOnly = SavePairing.plan("", "猜猜看？", aiAvailable = true)
        assertEquals(SavePairing.Decision.SAVE_NOW, aiOnly.decision)
        assertEquals("猜猜看？", aiOnly.chinese)

        // AI 没翻译完就点保存：等待，不存空中文
        val wait = SavePairing.plan("", "", aiAvailable = true)
        assertEquals(SavePairing.Decision.WAIT_FOR_AI, wait.decision)
        assertEquals(
            SavePairing.Decision.SAVE_NOW,
            SavePairing.afterWait("猜猜看？").decision
        )
        assertEquals(
            SavePairing.Decision.FAIL_NO_CHINESE,
            SavePairing.afterWait("").decision
        )

        // AI 未启用且无页面中文：明确不保存
        val fail = SavePairing.plan("", "", aiAvailable = false)
        assertEquals(SavePairing.Decision.FAIL_NO_CHINESE, fail.decision)
    }
}

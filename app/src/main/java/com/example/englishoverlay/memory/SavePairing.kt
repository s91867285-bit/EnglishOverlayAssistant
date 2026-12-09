package com.example.englishoverlay.memory

/**
 * V4.3 记忆保存配对决策（纯 Kotlin，可单元测试）。
 *
 * 解决真机问题：AI 还没翻译完就点「朗读并记忆」，旧版把空中文存进
 * 记忆库（PENDING），背诵时无有效配对。新规则：
 * - 页面中文（班级小管家同屏中文）优先作首选中文，AI 翻译作别名；
 * - 无页面中文时 AI 翻译作首选中文；
 * - 两者都没有时绝不存空中文：AI 可用则进入等待、翻译回来自动保存，
 *   AI 未启用/等待超时则明确不保存，不产生垃圾记录。
 */
object SavePairing {

    enum class Decision {
        /** 中文已就绪，立即保存（chinese/alias 已定）。 */
        SAVE_NOW,

        /** 中文未就绪但 AI 可用：等待翻译回来后自动保存。 */
        WAIT_FOR_AI,

        /** 中文未就绪且 AI 不可用：不保存，提示用户。 */
        FAIL_NO_CHINESE
    }

    data class Plan(
        val decision: Decision,
        /** 首选中文（页面中文优先，其次 AI 翻译）；等待/失败时为空。 */
        val chinese: String = "",
        /** AI 别名（与首选不同才保留，避免重复通道）。 */
        val chineseAlias: String = "",
        /**
         * 保存后是否还值得异步补 AI 别名：已有页面中文但 AI 翻译
         * 尚未回来时为 true（先存页面中文，AI 回来再补别名）。
         */
        val fetchAliasLater: Boolean = false,
        val reason: String = ""
    )

    /**
     * @param pageChinese 同屏提取的班级小管家页面中文（可空）
     * @param aiTranslation 已完成的 AI 翻译（未完成/未启用传空）
     * @param aiAvailable AI 已启用且配置了 Key，可发起/等待翻译
     */
    fun plan(pageChinese: String, aiTranslation: String, aiAvailable: Boolean): Plan {
        val page = pageChinese.trim()
        val ai = aiTranslation.trim()
        return when {
            page.isNotEmpty() && ai.isNotEmpty() -> Plan(
                Decision.SAVE_NOW,
                chinese = page,
                chineseAlias = if (sameChinese(page, ai)) "" else ai,
                reason = "页面中文优先，AI 翻译作别名"
            )
            page.isNotEmpty() -> Plan(
                Decision.SAVE_NOW,
                chinese = page,
                fetchAliasLater = aiAvailable,
                reason = "页面中文已就绪先保存，AI 别名后补"
            )
            ai.isNotEmpty() -> Plan(
                Decision.SAVE_NOW,
                chinese = ai,
                reason = "无页面中文，用 AI 翻译作中文"
            )
            aiAvailable -> Plan(
                Decision.WAIT_FOR_AI,
                reason = "中文未就绪，等待 AI 翻译后自动保存"
            )
            else -> Plan(
                Decision.FAIL_NO_CHINESE,
                reason = "中文未就绪且 AI 未启用，未保存"
            )
        }
    }

    /** 等待 AI 翻译回来后的收尾：有译文才保存，超时/失败不存空中文。 */
    fun afterWait(aiTranslation: String): Plan {
        val ai = aiTranslation.trim()
        return if (ai.isNotEmpty()) {
            Plan(Decision.SAVE_NOW, chinese = ai, reason = "等待的 AI 翻译已回来，自动保存")
        } else {
            Plan(Decision.FAIL_NO_CHINESE, reason = "等待翻译超时或失败，中文未就绪，未保存")
        }
    }

    /** 两中文标准化后是否同一句（忽略标点空格），同句不重复存别名。 */
    fun sameChinese(a: String, b: String): Boolean =
        ChineseMatcher.normalize(a) == ChineseMatcher.normalize(b)
}

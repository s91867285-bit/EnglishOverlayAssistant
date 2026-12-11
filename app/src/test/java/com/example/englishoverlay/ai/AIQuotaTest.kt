package com.example.englishoverlay.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AIQuotaTest {

    @Test
    fun deepSeekProviderSupportsBalance() {
        assertTrue(AIQuotaService.supportsBalance(AIConfig(provider = AIProviderType.DEEPSEEK)))
        assertTrue(
            AIQuotaService.supportsBalance(
                AIConfig(
                    provider = AIProviderType.CUSTOM,
                    baseUrl = "https://api.deepseek.com/v1"
                )
            )
        )
        assertFalse(
            AIQuotaService.supportsBalance(
                AIConfig(
                    provider = AIProviderType.CUSTOM,
                    baseUrl = "https://api.deepseek.com.evil.example/v1"
                )
            )
        )
        assertFalse(AIQuotaService.supportsBalance(AIConfig(provider = AIProviderType.GEMINI)))
        assertFalse(AIQuotaService.supportsBalance(AIConfig(provider = AIProviderType.DOUBAO)))
    }

    @Test
    fun unsupportedReasonsAreHonest() {
        val gemini = AIQuotaService.unsupportedFor(AIConfig(provider = AIProviderType.GEMINI))
        assertTrue(gemini.reason.contains("无余额查询接口"))
        assertNotNull(gemini.linkUrl)
        val doubao = AIQuotaService.unsupportedFor(AIConfig(provider = AIProviderType.DOUBAO))
        assertTrue(doubao.reason.contains("AK/SK"))
    }

    @Test
    fun estimateTokensRoundsUp() {
        assertEquals(0L, AIUsageStore.estimateTokens(0))
        assertEquals(1L, AIUsageStore.estimateTokens(1))
        assertEquals(50L, AIUsageStore.estimateTokens(100))
        assertEquals(51L, AIUsageStore.estimateTokens(101))
    }

    @Test
    fun usageKeysArePerProviderAndPeriod() {
        // 2026-12-11 12:00 UTC
        val now = 1796980800000L
        assertTrue(AIUsageStore.dayKey(AIProviderType.DEEPSEEK, now).endsWith("_DEEPSEEK"))
        assertTrue(AIUsageStore.monthKey(AIProviderType.GEMINI, now).endsWith("_GEMINI"))
        assertFalse(
            AIUsageStore.dayKey(AIProviderType.DEEPSEEK, now) ==
                AIUsageStore.monthKey(AIProviderType.DEEPSEEK, now)
        )
    }
}

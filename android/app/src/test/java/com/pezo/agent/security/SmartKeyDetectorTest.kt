package com.pezo.agent.security

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class SmartKeyDetectorTest {

    @Test
    fun detectsAllFamousKeyPrefixesAndCleansEnvOrBearerWrappers() {
        val openRouter = SmartKeyDetector.detect("Authorization: Bearer sk-or-v1-1234567890abcdef")
        assertNotNull(openRouter)
        assertEquals("OPENROUTER_API_KEY", openRouter!!.spec.envKey)
        assertEquals("sk-or-v1-1234567890abcdef", openRouter.cleanedKey)

        val anthropic = SmartKeyDetector.detect("export ANTHROPIC_API_KEY=\"sk-ant-api03-abcdef1234567890\"")
        assertNotNull(anthropic)
        assertEquals("ANTHROPIC_API_KEY", anthropic!!.spec.envKey)
        assertEquals("sk-ant-api03-abcdef1234567890", anthropic.cleanedKey)

        val openai = SmartKeyDetector.detect("sk-proj-1234567890abcdef1234")
        assertNotNull(openai)
        assertEquals("OPENAI_API_KEY", openai!!.spec.envKey)

        val gemini = SmartKeyDetector.detect("AIzaSyD1234567890abcdefghijk")
        assertNotNull(gemini)
        assertEquals("GEMINI_API_KEY", gemini!!.spec.envKey)

        val nvidia = SmartKeyDetector.detect("nvapi-1234567890abcdef1234")
        assertNotNull(nvidia)
        assertEquals("NVIDIA_API_KEY", nvidia!!.spec.envKey)

        val groq = SmartKeyDetector.detect("gsk_1234567890abcdefghij")
        assertNotNull(groq)
        assertEquals("GROQ_API_KEY", groq!!.spec.envKey)

        val xai = SmartKeyDetector.detect("xai-1234567890abcdefghij")
        assertNotNull(xai)
        assertEquals("XAI_API_KEY", xai!!.spec.envKey)

        val github = SmartKeyDetector.detect("ghp_1234567890abcdefghij")
        assertNotNull(github)
        assertEquals("GITHUB_TOKEN", github!!.spec.envKey)

        val telegram = SmartKeyDetector.detect("123456789:AAH_abcdefghijklmnopqrstuvwxyz123")
        assertNotNull(telegram)
        assertEquals("TELEGRAM_BOT_TOKEN", telegram!!.spec.envKey)

        assertNull(SmartKeyDetector.detect("random-short"))
    }
}

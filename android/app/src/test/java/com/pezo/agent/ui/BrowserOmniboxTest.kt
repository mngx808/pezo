package com.pezo.agent.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BrowserOmniboxTest {

    @Test
    fun arabicAndSpacedQueriesRouteToGoogleSearchWithoutPunycode() {
        val arabic = BrowserActivity.resolveOmniboxInput("أخبار الذكاء الاصطناعي اليوم")
        assertTrue("Expected Google Search URL, got: $arabic", arabic.startsWith("https://www.google.com/search?q="))
        assertFalse("Must never produce punycode xn--", arabic.contains("xn--"))

        val singleArabic = BrowserActivity.resolveOmniboxInput("بيزو")
        assertTrue(singleArabic.startsWith("https://www.google.com/search?q="))
        assertFalse(singleArabic.contains("xn--"))

        val englishQuery = BrowserActivity.resolveOmniboxInput("rust tokio tutorial")
        assertTrue(englishQuery.startsWith("https://www.google.com/search?q="))
        assertTrue(englishQuery.contains("rust+tokio+tutorial") || englishQuery.contains("rust%20tokio%20tutorial"))
    }

    @Test
    fun validDomainsAndHttpsUrlsOpenDirectlyAndDangerousSchemesAreBlocked() {
        assertEquals("https://github.com", BrowserActivity.resolveOmniboxInput("github.com"))
        assertEquals("https://docs.rs/tokio", BrowserActivity.resolveOmniboxInput("docs.rs/tokio"))
        assertEquals("https://example.com/a?b=1", BrowserActivity.resolveOmniboxInput("https://example.com/a?b=1"))
        assertEquals(BrowserActivity.HOME_URL, BrowserActivity.resolveOmniboxInput("   "))

        assertEquals("", BrowserActivity.resolveOmniboxInput("file:///etc/passwd"))
        assertEquals("", BrowserActivity.resolveOmniboxInput("javascript:alert(1)"))
        assertTrue(BrowserActivity.isBlockedUrl("http://127.0.0.1:7420/health"))
        assertTrue(BrowserActivity.isBlockedUrl("http://localhost:7420/config/keys"))
        assertTrue(BrowserActivity.isBlockedUrl("file:///etc/passwd"))
        assertFalse(BrowserActivity.isBlockedUrl("https://www.google.com/search?q=test"))
    }
}

package com.pezo.agent.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceAndSpeechTest {

    @Test
    fun speechLanguageTagAndFallbackWorkForArabicAndEnglish() {
        assertEquals("ar-EG", speechLanguageTag("ar_EG"))
        assertEquals("en-US", speechLanguageTag(" en-US "))
        assertEquals("", speechLanguageTag(""))

        assertEquals("ar", AndroidSpeechTranscriber.nextFallbackLanguage("ar-EG"))
        assertEquals("", AndroidSpeechTranscriber.nextFallbackLanguage("ar"))
        assertNull(AndroidSpeechTranscriber.nextFallbackLanguage(""))
    }

    @Test
    fun speechRetriesCapsAtThreeAndResetsForWakePhrase() {
        val retries = SpeechRetries(wakePhrase = false)
        assertEquals(250L, retries.nextDelay(busy = false, elapsedMs = 100))
        assertEquals(500L, retries.nextDelay(busy = false, elapsedMs = 100))
        assertEquals(2400L, retries.nextDelay(busy = true, elapsedMs = 100))
        assertNull(retries.nextDelay(busy = false, elapsedMs = 100))
        retries.reset()
        assertNotNull(retries.nextDelay(busy = false, elapsedMs = 100))

        val wake = SpeechRetries(wakePhrase = true)
        assertNotNull(wake.nextDelay(busy = false, elapsedMs = 100))
        assertNotNull(wake.nextDelay(busy = false, elapsedMs = 100))
        // After long listening interval, failure counter resets cleanly
        assertEquals(250L, wake.nextDelay(busy = false, elapsedMs = 3_000))
    }

    @Test
    fun speechSegmentsPreventsDuplicateTailTextOnFinalResult() {
        val segs = SpeechSegments(minimumMs = 30_000)
        segs.begin()
        assertEquals("أهلاً", segs.segment("أهلاً", ""))
        assertTrue(segs.delivered)
        assertEquals("", segs.fullResult("أهلاً", ""))
        assertEquals("يا بيزو", segs.fullResult("أهلاً يا بيزو", "يا بيزو"))

        val singleShot = SpeechSegments(minimumMs = 0)
        singleShot.begin()
        assertEquals("", singleShot.segment("ignored", "ignored"))
        assertEquals("مرحبا", singleShot.fullResult("مرحبا", "مر"))
        assertFalse(singleShot.fallBack())
    }

    @Test
    fun cleanForSpeechStripsToolTagsCodeAndMarkdown() {
        val raw = """
            # أهلاً بك
            <pezo_tool>{"tool":"self_inspect"}</pezo_tool>
            جرّب **الكود** ده:
            ```rust
            fn main() { println!("hi"); }
            ```
            راجع [الموقع](https://example.com) أو https://pezo.dev للمزيد.
        """.trimIndent()
        val cleaned = VoiceController.cleanForSpeech(raw)
        assertFalse(cleaned.contains("pezo_tool"))
        assertFalse(cleaned.contains("fn main"))
        assertFalse(cleaned.contains("https://"))
        assertFalse(cleaned.contains("**"))
        assertTrue(cleaned.contains("أهلاً بك"))
        assertTrue(cleaned.contains("الموقع"))
    }

    @Test
    fun splitForOfflineTtsSplitsLongTextCleanly() {
        val sentence = "هذه جملة عربية تجريبية لاختبار تقسيم النص الطويل للنطق الصوتي. "
        val longText = sentence.repeat(12)
        val chunks = VoiceController.splitForOfflineTts(longText, maxChars = 180)
        assertTrue(chunks.size >= 3)
        assertTrue(chunks.all { it.length <= 180 })
        assertTrue(chunks.joinToString(" ").contains("تقسيم النص الطويل"))
    }

    @Test
    fun phase1SupportsSixVoicesAndStripsRawPathsAndMarkdown() {
        val ids = PezoVoiceCatalog.VOICES.map { it.id }
        assertEquals(
            listOf(
                "ar-EG-SalmaNeural",
                "ar-EG-ShakerNeural",
                "ar-SA-ZariyahNeural",
                "ar-SA-HamedNeural",
                "en-US-AriaNeural",
                "en-US-GuyNeural",
            ),
            ids,
        )
        assertTrue(PezoVoiceCatalog.labelFor("ar-EG-SalmaNeural", arabic = true).contains("سلمى"))

        val dirty = """
            ### العنوان
            تم تحديث `/home/antigravity/mngx808/pezo/crates/pezo-core/src/agent.rs` و crates/pezo-core/src/voice.rs
            ---
            النص **المهم** [تقرير](crates/pezo-core/src/lib.rs) و `VoiceController.kt`
        """.trimIndent()
        val cleaned = VoiceController.cleanForSpeech(dirty)
        assertFalse("Should strip ###", cleaned.contains("###"))
        assertFalse("Should strip **", cleaned.contains("**"))
        assertFalse("Should strip ---", cleaned.contains("---"))
        assertFalse("Should strip /home path", cleaned.contains("/home/"))
        assertFalse("Should strip crates path", cleaned.contains("crates/"))
        assertFalse("Should strip .kt filename", cleaned.contains("VoiceController.kt"))
        assertTrue("Should keep Arabic content", cleaned.contains("العنوان") && cleaned.contains("المهم"))
        assertEquals("1:05", VoiceController.formatDuration(65_000))
    }
}

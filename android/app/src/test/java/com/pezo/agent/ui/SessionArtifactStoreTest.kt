package com.pezo.agent.ui

import com.pezo.agent.api.SelfFileDiffItem
import com.pezo.agent.api.WebSearchItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionArtifactStoreTest {

    @Test
    fun accumulatesAllFourCategoriesAcrossMessagesWithDeduplicationAndClear() {
        val store = SessionArtifactStore()

        val longReport = buildString {
            append("## قسم 1\n")
            append("تفاصيل التحليل الفني والنتائج المعمارية لمشروع بيزو. ".repeat(18))
            append("\n\n## قسم 2\n")
            append("خطة التنفيذ ومراجعة الجودة والتأكد من عدم وجود تراجعات. ".repeat(14))
            append("\nالمصدر: [Pezo Repo](https://github.com/mngx808/pezo)")
        }
        assertTrue("Report fixture must exceed Doc Card threshold", longReport.length >= 900)

        val msg1 = ChatMessageItem(
            id = "m1",
            sender = "Pezo",
            text = longReport,
            isAgent = true,
        )
        val added1 = store.collectFromMessage(msg1)
        assertEquals(2, added1)
        assertEquals(1, store.count(ArtifactCategory.DOC))
        assertEquals(1, store.count(ArtifactCategory.LINK))

        val msg2 = ChatMessageItem(
            id = "m2",
            sender = "Pezo",
            text = "إليك مخطط SVG:\n```svg\n<svg width=\"40\" height=\"40\"><circle cx=\"20\" cy=\"20\" r=\"10\"/></svg>\n```",
            isAgent = true,
            generatedImageB64 = "iVBORw0KGgo=",
            webSources = listOf(
                WebSearchItem("Pezo Repo Duplicate", "https://github.com/mngx808/pezo", "dup", "web"),
                WebSearchItem("Markwon Docs", "https://noties.io/Markwon/", "Android Markdown", "web"),
            ),
        )
        val added2 = store.collectFromMessage(msg2)
        assertEquals(3, added2)
        assertEquals(2, store.count(ArtifactCategory.IMAGE_SVG))
        assertEquals(2, store.count(ArtifactCategory.LINK))

        val msg3 = ChatMessageItem(
            id = "m3",
            sender = "Pezo",
            text = "تم تعديل ملفين.",
            isAgent = true,
            codeDiffs = listOf(
                SelfFileDiffItem("crates/pezo-core/src/agent.rs", "modified", 12, 3, "+ok\n-old"),
                SelfFileDiffItem("crates/pezo-core/src/app_control.rs", "modified", 20, 4, "+paper\n-midnight"),
            ),
        )
        val added3 = store.collectFromMessage(msg3)
        assertEquals(2, added3)
        assertEquals(2, store.count(ArtifactCategory.CODE_DIFF))

        // User messages must never add artifacts
        assertEquals(0, store.collectFromMessage(ChatMessageItem("u1", "You", "https://example.com", isAgent = false)))

        assertEquals(7, store.totalCount)
        assertEquals(1, store.count(ArtifactCategory.DOC))
        assertEquals(2, store.count(ArtifactCategory.IMAGE_SVG))
        assertEquals(2, store.count(ArtifactCategory.LINK))
        assertEquals(2, store.count(ArtifactCategory.CODE_DIFF))

        store.clear()
        assertEquals(0, store.totalCount)
        assertTrue(store.all().isEmpty())
    }
}

package com.pezo.agent.ui

import android.content.Context
import android.text.Spanned
import android.text.style.ClickableSpan
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.pezo.agent.api.UiConfigItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MarkdownBiDiRendererTest {

    @Test
    fun splitSegmentsSeparatesRustCodeBlockAndSkipsSvg() {
        val md = """
            ### مقدمة
            شرح قصير بالعربية.

            ```rust
            fn main() {
                println!("hi");
            }
            ```

            ```svg
            <svg width="20" height="20"></svg>
            ```

            خاتمة.
        """.trimIndent()

        val segs = MarkdownBiDiRenderer.splitSegments(md)
        assertEquals(3, segs.size)
        assertTrue(segs[0] is MarkdownBiDiRenderer.MarkdownSegment.RichText)
        val codeSeg = segs[1] as MarkdownBiDiRenderer.MarkdownSegment.CodeBlock
        assertEquals("rust", codeSeg.language)
        assertTrue(codeSeg.code.contains("println!"))
        assertTrue(segs[2] is MarkdownBiDiRenderer.MarkdownSegment.RichText)
        assertFalse(segs.any { it is MarkdownBiDiRenderer.MarkdownSegment.CodeBlock && it.language.equals("svg", true) })
    }

    @Test
    fun preprocessBiDiWrapsInlineCodeAndBareTokensWhilePreservingLinks() {
        val input = "راجع `ChatAdapter.kt` والمستودع mngx808/pezo والملف agent.rs عبر [Pezo](https://github.com/mngx808/pezo)."
        val out = MarkdownBiDiRenderer.preprocessBiDi(input)
        val lri = MarkdownBiDiRenderer.LRI
        val pdi = MarkdownBiDiRenderer.PDI

        assertTrue("Inline code must be LTR-isolated: $out", out.contains("`${lri}ChatAdapter.kt$pdi`"))
        assertTrue("Bare repo must be LTR-isolated: $out", out.contains("`${lri}mngx808/pezo$pdi`"))
        assertTrue("Bare filename must be LTR-isolated: $out", out.contains("`${lri}agent.rs$pdi`"))
        assertTrue("Markdown link must stay intact: $out", out.contains("[Pezo](https://github.com/mngx808/pezo)"))
    }

    @Test
    fun renderIntoRendersMarkwonElementsBiDiRtlCodeCardAndInternalLink() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val tv = TextView(ctx)
        val extra = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        val colors = PezoThemeEngine.resolve(UiConfigItem(themePreset = "paper"), isSystemNight = false)
        val clickedLinks = ArrayList<String>()

        val md = """
            ### عنوان التقرير
            هذا **نص مهم** مع ملف `PezoThemeEngine.kt` ورابط [Pezo](https://github.com/mngx808/pezo).

            ---

            | العنصر | الحالة |
            | --- | --- |
            | البحث | يعمل |

            ```kotlin
            val ok = true
            ```
        """.trimIndent()

        MarkdownBiDiRenderer.renderInto(
            primaryTextView = tv,
            extraContainer = extra,
            markdown = md,
            colors = colors,
            onLinkClick = { url -> clickedLinks.add(url) },
        )

        assertEquals(View.VISIBLE, tv.visibility)
        assertTrue("TextView must be selectable", tv.isTextSelectable)
        assertEquals("Arabic paragraph must use RTL", View.TEXT_DIRECTION_RTL, tv.textDirection)
        assertTrue("Extra container must hold LTR code block card", extra.childCount >= 1)

        val codeCard = extra.getChildAt(0) as ViewGroup
        assertEquals("Code card must force LTR layout", View.LAYOUT_DIRECTION_LTR, codeCard.layoutDirection)
        assertTrue("Code card must contain Copy button (نسخ)", hasTextViewWithText(codeCard, "نسخ"))

        val spanned = tv.text as Spanned
        val links = spanned.getSpans(0, spanned.length, ClickableSpan::class.java)
        assertTrue("Rendered Markdown must contain clickable link span", links.isNotEmpty())
        links[0].onClick(tv)
        assertTrue(
            "Link resolver must route to internal Browser callback, got: $clickedLinks",
            clickedLinks.contains("https://github.com/mngx808/pezo"),
        )
    }

    private fun hasTextViewWithText(group: ViewGroup, target: String): Boolean {
        for (i in 0 until group.childCount) {
            val child = group.getChildAt(i)
            if (child is TextView && child.text.toString() == target) return true
            if (child is ViewGroup && hasTextViewWithText(child, target)) return true
        }
        return false
    }
}

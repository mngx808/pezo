package com.pezo.agent.ui

import com.pezo.agent.api.SelfFileDiffItem
import java.util.UUID

enum class ArtifactCategory {
    DOC,
    IMAGE_SVG,
    LINK,
    CODE_DIFF,
}

data class DocArtifactInfo(
    val title: String,
    val snippet: String,
    val fullMarkdown: String,
    val fileName: String? = null,
)

data class SessionArtifact(
    val id: String,
    val category: ArtifactCategory,
    val title: String,
    val subtitle: String,
    val url: String? = null,
    val markdownContent: String? = null,
    val imageB64: String? = null,
    val svgXml: String? = null,
    val diffItem: SelfFileDiffItem? = null,
)

/**
 * Cumulative session-wide Artifact Store (`📚 N`):
 * Unlike event-scoped trays, retains every Doc, Image/SVG, Link, and Code Diff produced
 * across the entire conversation session until the user starts a new chat.
 */
class SessionArtifactStore {

    companion object {
        private val HEADING_REGEX = Regex("(?m)^#{1,3}\\s+(.+)$")
        private val MD_LINK_REGEX = Regex("\\[([^\\]]+)]\\((https?://[^)\\s]+)\\)")
        private val BARE_URL_REGEX = Regex("https?://[^\\s)<>\"']+")

        fun detectDocArtifact(text: String, explicitFileName: String? = null): DocArtifactInfo? {
            val trimmed = text.trim()
            val headings = HEADING_REGEX.findAll(trimmed).map { it.groupValues[1].trim() }.toList()
            val isLongStructured = trimmed.length >= 900 && headings.size >= 2
            val hasExplicit = !explicitFileName.isNullOrBlank()
            if (!isLongStructured && !hasExplicit) return null

            val title = explicitFileName?.takeIf { it.isNotBlank() }
                ?: headings.firstOrNull()?.take(70)
                ?: "تقرير مفصّل"
            val plain = trimmed
                .replace(Regex("```[\\s\\S]*?```"), " ")
                .replace(Regex("(?m)^#{1,6}\\s+"), "")
                .replace("**", "")
                .replace("---", "")
                .replace(Regex("\\s+"), " ")
                .trim()
            val snippet = plain.take(150) + if (plain.length > 150) "…" else ""
            return DocArtifactInfo(
                title = title,
                snippet = snippet,
                fullMarkdown = trimmed,
                fileName = explicitFileName,
            )
        }

        fun extractLinks(text: String): List<Pair<String, String>> {
            val out = LinkedHashMap<String, String>()
            for (m in MD_LINK_REGEX.findAll(text)) {
                val label = m.groupValues[1].trim()
                val url = m.groupValues[2].trim()
                out.putIfAbsent(url, label.ifBlank { url })
            }
            for (m in BARE_URL_REGEX.findAll(text)) {
                val url = m.value.trimEnd('.', ',', ';', ')', ']')
                if (url.length > 10) {
                    out.putIfAbsent(url, url)
                }
            }
            return out.entries.map { it.value to it.key }
        }
    }

    private val items = ArrayList<SessionArtifact>()
    private val seenKeys = HashSet<String>()

    val totalCount: Int get() = items.size

    fun all(): List<SessionArtifact> = items.toList()

    fun byCategory(category: ArtifactCategory): List<SessionArtifact> =
        items.filter { it.category == category }

    fun count(category: ArtifactCategory): Int =
        items.count { it.category == category }

    fun clear() {
        items.clear()
        seenKeys.clear()
    }

    fun collectFromMessage(msg: ChatMessageItem): Int {
        var added = 0
        if (!msg.isAgent) return 0

        // 1) Doc Card / structured report
        val doc = msg.docArtifact ?: detectDocArtifact(msg.text)
        if (doc != null) {
            val key = "doc:${doc.title.lowercase()}:${doc.fullMarkdown.length / 32}"
            if (seenKeys.add(key)) {
                items.add(
                    SessionArtifact(
                        id = UUID.randomUUID().toString(),
                        category = ArtifactCategory.DOC,
                        title = doc.title,
                        subtitle = doc.snippet,
                        markdownContent = doc.fullMarkdown,
                    ),
                )
                added++
            }
        }

        // 2) Raster image
        if (!msg.generatedImageB64.isNullOrBlank()) {
            val key = "img:${msg.id}"
            if (seenKeys.add(key)) {
                items.add(
                    SessionArtifact(
                        id = UUID.randomUUID().toString(),
                        category = ArtifactCategory.IMAGE_SVG,
                        title = "صورة مُولّدة",
                        subtitle = msg.modelMeta ?: "صورة PNG",
                        imageB64 = msg.generatedImageB64,
                    ),
                )
                added++
            }
        }

        // 3) Inline SVG
        val svg = ChatAdapter.extractInlineSvg(msg.text)
        if (!svg.isNullOrBlank()) {
            val key = "svg:${msg.id}"
            if (seenKeys.add(key)) {
                items.add(
                    SessionArtifact(
                        id = UUID.randomUUID().toString(),
                        category = ArtifactCategory.IMAGE_SVG,
                        title = "رسم تخطيطي SVG",
                        subtitle = "معاينة تفاعلية دون إنترنت",
                        svgXml = svg,
                    ),
                )
                added++
            }
        }

        // 4) Web sources (structured) + Markdown/bare URLs
        for (ws in msg.webSources) {
            val key = "url:${ws.url.trim().lowercase()}"
            if (ws.url.isNotBlank() && seenKeys.add(key)) {
                items.add(
                    SessionArtifact(
                        id = UUID.randomUUID().toString(),
                        category = ArtifactCategory.LINK,
                        title = ws.title.ifBlank { ws.url },
                        subtitle = ws.snippet.ifBlank { ws.url },
                        url = ws.url,
                    ),
                )
                added++
            }
        }
        for ((label, url) in extractLinks(msg.text)) {
            val key = "url:${url.trim().lowercase()}"
            if (seenKeys.add(key)) {
                items.add(
                    SessionArtifact(
                        id = UUID.randomUUID().toString(),
                        category = ArtifactCategory.LINK,
                        title = label,
                        subtitle = url,
                        url = url,
                    ),
                )
                added++
            }
        }

        // 5) Code Diffs
        for (diff in msg.codeDiffs) {
            val key = "diff:${diff.path.lowercase()}:${diff.addedLines}:${diff.removedLines}"
            if (seenKeys.add(key)) {
                items.add(
                    SessionArtifact(
                        id = UUID.randomUUID().toString(),
                        category = ArtifactCategory.CODE_DIFF,
                        title = diff.path.ifBlank { "تعديل كود" },
                        subtitle = "+${diff.addedLines} / -${diff.removedLines} • ${diff.status}",
                        diffItem = diff,
                    ),
                )
                added++
            }
        }
        return added
    }
}

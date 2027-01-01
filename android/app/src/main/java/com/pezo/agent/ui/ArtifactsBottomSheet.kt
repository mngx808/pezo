package com.pezo.agent.ui

import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.util.Base64
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import coil.ImageLoader
import coil.decode.SvgDecoder
import coil.request.ImageRequest
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.pezo.agent.databinding.SheetArtifactsBinding
import java.io.File

/**
 * 4-tab session-wide Artifact Bottom Sheet (`📚 N`):
 * 1) ملفات وتقارير (Docs)
 * 2) صور ورسومات SVG (Images / SVGs)
 * 3) روابط ومصادر (Links)
 * 4) تعديلات الكود (Code Diffs)
 */
class ArtifactsBottomSheet(
    private val store: SessionArtifactStore,
    private val colors: PezoThemeColors,
    private val onOpenLink: (String) -> Unit,
    private val onRollbackFile: (String?) -> Unit,
) : BottomSheetDialogFragment() {

    private var _binding: SheetArtifactsBinding? = null
    private val binding get() = _binding!!
    private var activeTab: ArtifactCategory = ArtifactCategory.DOC

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        _binding = SheetArtifactsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        binding.rootArtifactsSheet.setBackgroundColor(colors.surface)
        binding.tvArtifactsTitle.setTextColor(colors.textPrimary)
        binding.tvArtifactsTitle.text = "مخرجات الجلسة التراكمية (${store.totalCount})"

        binding.tabArtDocs.setOnClickListener { selectTab(ArtifactCategory.DOC) }
        binding.tabArtImages.setOnClickListener { selectTab(ArtifactCategory.IMAGE_SVG) }
        binding.tabArtLinks.setOnClickListener { selectTab(ArtifactCategory.LINK) }
        binding.tabArtDiffs.setOnClickListener { selectTab(ArtifactCategory.CODE_DIFF) }

        val firstNonEmpty = ArtifactCategory.entries.firstOrNull { store.count(it) > 0 } ?: ArtifactCategory.DOC
        selectTab(firstNonEmpty)
    }

    private fun selectTab(category: ArtifactCategory) {
        activeTab = category
        val dp = resources.displayMetrics.density
        val tabs = listOf(
            Triple(binding.tabArtDocs, ArtifactCategory.DOC, "📄 ملفات وتقارير (${store.count(ArtifactCategory.DOC)})"),
            Triple(binding.tabArtImages, ArtifactCategory.IMAGE_SVG, "🖼️ صور وSVG (${store.count(ArtifactCategory.IMAGE_SVG)})"),
            Triple(binding.tabArtLinks, ArtifactCategory.LINK, "🔗 روابط ومصادر (${store.count(ArtifactCategory.LINK)})"),
            Triple(binding.tabArtDiffs, ArtifactCategory.CODE_DIFF, "💻 تعديلات الكود (${store.count(ArtifactCategory.CODE_DIFF)})"),
        )
        for ((tv, cat, label) in tabs) {
            val active = cat == category
            tv.text = label
            tv.background = PezoThemeEngine.createRoundedBox(
                fill = if (active) colors.primary else colors.bg,
                stroke = if (active) colors.primary else colors.stroke,
                radiusDp = 14f,
                density = dp,
                strokeDp = 1f,
            )
            tv.setTextColor(if (active) Color.WHITE else colors.textSecondary)
        }
        renderList(category)
    }

    private fun renderList(category: ArtifactCategory) {
        val ctx = requireContext()
        val dp = resources.displayMetrics.density
        val box = binding.llArtifactsList
        box.removeAllViews()

        val items = store.byCategory(category)
        if (items.isEmpty()) {
            box.addView(
                TextView(ctx).apply {
                    text = when (category) {
                        ArtifactCategory.DOC -> "لا توجد تقارير أو مستندات في هذه الجلسة بعد."
                        ArtifactCategory.IMAGE_SVG -> "لا توجد صور أو رسومات SVG في هذه الجلسة بعد."
                        ArtifactCategory.LINK -> "لا توجد روابط أو مصادر ويب في هذه الجلسة بعد."
                        ArtifactCategory.CODE_DIFF -> "لا توجد تعديلات كود في هذه الجلسة بعد."
                    }
                    setTextColor(colors.textMuted)
                    textSize = 13f
                    setPadding((8 * dp).toInt(), (18 * dp).toInt(), (8 * dp).toInt(), (18 * dp).toInt())
                },
            )
            return
        }

        for (art in items) {
            val card = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                background = PezoThemeEngine.createRoundedBox(colors.surfaceElevated, colors.stroke, 12f, dp, 1f)
                setPadding((12 * dp).toInt(), (10 * dp).toInt(), (12 * dp).toInt(), (10 * dp).toInt())
                isClickable = true
                isFocusable = true
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = (8 * dp).toInt() }
            }
            val titleTv = TextView(ctx).apply {
                text = art.title
                setTextColor(colors.textPrimary)
                textSize = 13.5f
                setTypeface(null, Typeface.BOLD)
            }
            val subTv = TextView(ctx).apply {
                text = art.subtitle
                setTextColor(colors.textSecondary)
                textSize = 11.5f
                maxLines = 2
            }
            card.addView(titleTv)
            card.addView(subTv)

            if (art.category != ArtifactCategory.LINK) {
                val actionsRow = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    setPadding(0, (6 * dp).toInt(), 0, 0)
                }
                val payload = resolveArtifactExport(art)
                if (payload != null) {
                    val (ext, bytes, mime) = payload
                    val saveBtn = TextView(ctx).apply {
                        text = "💾 حفظ في Downloads/Pezo"
                        setTextColor(colors.accent)
                        textSize = 11f
                        setTypeface(null, Typeface.BOLD)
                        setPadding((8 * dp).toInt(), (4 * dp).toInt(), (10 * dp).toInt(), (4 * dp).toInt())
                        background = PezoThemeEngine.createRoundedBox(colors.pillBg, colors.accent, 8f, dp, 0.8f)
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                        ).apply { marginEnd = (6 * dp).toInt() }
                        setOnClickListener {
                            val out = ArtifactExporter.exportToDownloads(ctx, art.title, ext, bytes, mime)
                            android.widget.Toast.makeText(
                                ctx,
                                if (out.ok) "تم الحفظ في: ${out.displayPath}" else "فشل الحفظ: ${out.error}",
                                android.widget.Toast.LENGTH_LONG,
                            ).show()
                        }
                    }
                    val shareBtn = TextView(ctx).apply {
                        text = "📤 مشاركة"
                        setTextColor(colors.primary)
                        textSize = 11f
                        setTypeface(null, Typeface.BOLD)
                        setPadding((8 * dp).toInt(), (4 * dp).toInt(), (10 * dp).toInt(), (4 * dp).toInt())
                        background = PezoThemeEngine.createRoundedBox(colors.iconCircleBg, colors.stroke, 8f, dp, 0.8f)
                        setOnClickListener {
                            runCatching {
                                ctx.startActivity(ArtifactExporter.buildShareIntent(ctx, art.title, ext, bytes, mime))
                            }
                        }
                    }
                    actionsRow.addView(saveBtn)
                    actionsRow.addView(shareBtn)
                    card.addView(actionsRow)
                }
            }

            card.setOnClickListener {
                when (art.category) {
                    ArtifactCategory.DOC -> {
                        ArtifactViewerDialogs.showDocViewer(
                            context = ctx,
                            title = art.title,
                            markdown = art.markdownContent.orEmpty(),
                            colors = colors,
                            onOpenLink = onOpenLink,
                        )
                    }
                    ArtifactCategory.IMAGE_SVG -> {
                        previewVisualArtifact(art)
                    }
                    ArtifactCategory.LINK -> {
                        art.url?.let {
                            onOpenLink(it)
                            dismiss()
                        }
                    }
                    ArtifactCategory.CODE_DIFF -> {
                        art.diffItem?.let { d ->
                            ArtifactViewerDialogs.showDiffViewer(
                                context = ctx,
                                diffs = listOf(d),
                                colors = colors,
                                onRollback = { path ->
                                    onRollbackFile(path)
                                    dismiss()
                                },
                            )
                        }
                    }
                }
            }
            box.addView(card)
        }
    }

    private fun resolveArtifactExport(art: SessionArtifact): Triple<String, ByteArray, String>? {
        return when (art.category) {
            ArtifactCategory.DOC -> {
                val md = art.markdownContent ?: return null
                Triple("md", md.toByteArray(Charsets.UTF_8), "text/markdown")
            }
            ArtifactCategory.IMAGE_SVG -> {
                if (!art.imageB64.isNullOrBlank()) {
                    val bytes = runCatching { Base64.decode(art.imageB64, Base64.DEFAULT) }.getOrNull() ?: return null
                    Triple("png", bytes, "image/png")
                } else if (!art.svgXml.isNullOrBlank()) {
                    Triple("svg", art.svgXml.toByteArray(Charsets.UTF_8), "image/svg+xml")
                } else {
                    null
                }
            }
            ArtifactCategory.CODE_DIFF -> {
                val diff = art.diffItem?.diff ?: return null
                Triple("diff", diff.toByteArray(Charsets.UTF_8), "text/plain")
            }
            ArtifactCategory.LINK -> null
        }
    }

    private fun previewVisualArtifact(art: SessionArtifact) {
        val ctx = requireContext()
        val iv = ImageView(ctx).apply {
            adjustViewBounds = true
            scaleType = ImageView.ScaleType.FIT_CENTER
            setPadding(24, 24, 24, 24)
            minimumHeight = 420
        }
        val b64 = art.imageB64
        val svg = art.svgXml
        if (!b64.isNullOrBlank()) {
            val bytes = runCatching { Base64.decode(b64, Base64.DEFAULT) }.getOrNull()
            val bmp = bytes?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }
            if (bmp != null) iv.setImageBitmap(bmp)
        } else if (!svg.isNullOrBlank()) {
            val f = File(ctx.cacheDir, "art_${art.id.hashCode()}.svg")
            runCatching {
                f.writeText(svg, Charsets.UTF_8)
                val loader = ImageLoader.Builder(ctx.applicationContext)
                    .components { add(SvgDecoder.Factory()) }
                    .build()
                loader.enqueue(ImageRequest.Builder(ctx).data(f).target(iv).build())
            }
        }
        val builder = MaterialAlertDialogBuilder(ctx)
            .setTitle(art.title)
            .setView(iv)
            .setNegativeButton("إغلاق", null)
        resolveArtifactExport(art)?.let { (ext, bytes, mime) ->
            builder.setPositiveButton("حفظ في Downloads/Pezo") { _, _ ->
                val out = ArtifactExporter.exportToDownloads(ctx, art.title, ext, bytes, mime)
                android.widget.Toast.makeText(
                    ctx,
                    if (out.ok) "تم الحفظ في: ${out.displayPath}" else "فشل الحفظ: ${out.error}",
                    android.widget.Toast.LENGTH_LONG,
                ).show()
            }
            builder.setNeutralButton("مشاركة") { _, _ ->
                runCatching {
                    ctx.startActivity(ArtifactExporter.buildShareIntent(ctx, art.title, ext, bytes, mime))
                }
            }
        }
        builder.show()
    }

    override fun onDestroyView() {
        _binding = null
        super.onDestroyView()
    }
}

package com.pezo.agent.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.switchmaterial.SwitchMaterial
import com.pezo.agent.PezoApp
import com.pezo.agent.R
import com.pezo.agent.api.MemoryNodeItem
import com.pezo.agent.api.NeuralGraphSnapshot
import com.pezo.agent.api.SelfDevStatus
import com.pezo.agent.api.SelfFileDiffItem
import com.pezo.agent.api.SelfLearningRuleItem
import com.pezo.agent.api.SkillItem
import com.pezo.agent.api.StmSnapshot
import com.pezo.agent.databinding.ActivityNeuralBrainBinding
import kotlinx.coroutines.launch

/**
 * Pezo v0.7 Agent Hub:
 * 1) Interactive Neural Brain Graph (LTM — `pezo_brain.db` nodes + glowing weighted synapses)
 * 2) Short-Term Memory (STM -> LTM auto & manual consolidation + Undo)
 * 3) Self-Learning Rules (automatic & error-driven preference/lesson rules)
 * 4) Skills Hub (built-in + custom Markdown Agent Skills)
 * 5) 10-Step Continuous Autonomous Loop, Deliverables (`outputs/`) & Brain Backup
 * 6) Open Self-Evolution & Code Lab (index status, autonomy toggle, diff viewer, rollback, GitHub PR)
 */
class NeuralBrainActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_INITIAL_TAB = "initial_tab"
        const val TAB_GRAPH = 0
        const val TAB_LEARNING = 1
        const val TAB_SKILLS = 2
        const val TAB_SETTINGS = 3
        const val TAB_SELF_DEV = 4
        const val TAB_STM = 5
    }

    internal lateinit var binding: ActivityNeuralBrainBinding
    private val app get() = application as PezoApp
    private var activeTab: Int = TAB_GRAPH
    private var updatingAutonomySwitch = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityNeuralBrainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        applySafeSystemBarInsets(binding.brainAppBarContainer, binding.brainScrollBody)

        // Keep FAB safely above Android navigation bar
        val baseFabBottom = (22 * resources.displayMetrics.density).toInt()
        ViewCompat.setOnApplyWindowInsetsListener(binding.fabBrainAdd) { v, insets ->
            val nav = insets.getInsets(WindowInsetsCompat.Type.systemBars()).bottom
            val lp = v.layoutParams as androidx.coordinatorlayout.widget.CoordinatorLayout.LayoutParams
            lp.bottomMargin = baseFabBottom + nav
            v.layoutParams = lp
            insets
        }

        binding.toolbarBrain.setNavigationOnClickListener { finish() }

        binding.tabNeuralGraph.setOnClickListener { selectTab(TAB_GRAPH) }
        binding.tabStm.setOnClickListener { selectTab(TAB_STM) }
        binding.tabSelfLearning.setOnClickListener { selectTab(TAB_LEARNING) }
        binding.tabSkills.setOnClickListener { selectTab(TAB_SKILLS) }
        binding.tabSettings.setOnClickListener { selectTab(TAB_SETTINGS) }
        binding.tabSelfDev.setOnClickListener { selectTab(TAB_SELF_DEV) }

        binding.neuralGraphView.setOnNodeSelectedListener { node ->
            showSelectedNode(node)
        }

        binding.fabBrainAdd.setOnClickListener {
            when (activeTab) {
                TAB_GRAPH -> showAddMemoryDialog()
                TAB_STM -> showAddStmDialog()
                TAB_LEARNING -> showAddLearningRuleDialog()
                TAB_SKILLS -> showAddSkillDialog()
                else -> {}
            }
        }

        setupLoopAndSettingsPanel()
        setupSelfDevPanel()
        setupStmPanel()

        val initialTab = intent.getIntExtra(EXTRA_INITIAL_TAB, TAB_GRAPH)
        selectTab(initialTab)
        refreshAllData()
    }

    internal fun selectTab(tab: Int) {
        activeTab = tab
        val tabs = listOf(
            binding.tabNeuralGraph to TAB_GRAPH,
            binding.tabStm to TAB_STM,
            binding.tabSelfLearning to TAB_LEARNING,
            binding.tabSkills to TAB_SKILLS,
            binding.tabSettings to TAB_SETTINGS,
            binding.tabSelfDev to TAB_SELF_DEV,
        )
        for ((tv, idx) in tabs) {
            val active = idx == tab
            if (active) {
                tv.setBackgroundResource(
                    if (idx == TAB_LEARNING || idx == TAB_STM) R.drawable.bg_pill_gold else R.drawable.bg_pill_teal,
                )
                tv.setTextColor(
                    if (idx == TAB_LEARNING || idx == TAB_STM) 0xFFF5B841.toInt() else 0xFF2DD4BF.toInt(),
                )
            } else {
                tv.setBackgroundResource(R.drawable.bg_status_muted)
                tv.setTextColor(0xFF9CA3B8.toInt())
            }
        }

        binding.panelNeuralGraph.visibility = if (tab == TAB_GRAPH) View.VISIBLE else View.GONE
        binding.panelStm.visibility = if (tab == TAB_STM) View.VISIBLE else View.GONE
        binding.panelSelfLearning.visibility = if (tab == TAB_LEARNING) View.VISIBLE else View.GONE
        binding.panelSkills.visibility = if (tab == TAB_SKILLS) View.VISIBLE else View.GONE
        binding.panelSettings.visibility = if (tab == TAB_SETTINGS) View.VISIBLE else View.GONE
        binding.panelSelfDev.visibility = if (tab == TAB_SELF_DEV) View.VISIBLE else View.GONE
        binding.fabBrainAdd.visibility =
            if (tab == TAB_SETTINGS || tab == TAB_SELF_DEV) View.GONE else View.VISIBLE
    }

    private fun setupLoopAndSettingsPanel() {
        binding.btnRunLoopTask.setOnClickListener { showRunLoopTaskDialog() }
        val isAr = LocaleHelper.isArabic(this)
        binding.btnBrainLangAr.alpha = if (isAr) 1f else 0.6f
        binding.btnBrainLangEn.alpha = if (!isAr) 1f else 0.6f
        binding.btnBrainLangAr.setOnClickListener { switchBrainLanguage(LocaleHelper.LANG_AR) }
        binding.btnBrainLangEn.setOnClickListener { switchBrainLanguage(LocaleHelper.LANG_EN) }
        binding.btnOpenAppearanceStudio.setOnClickListener {
            startActivity(Intent(this, AppearanceStudioActivity::class.java))
        }
        binding.btnExportBrainBackup.setOnClickListener {
            lifecycleScope.launch {
                runCatching { app.api.exportSyncBundle() }
                    .onSuccess { bundle ->
                        Toast.makeText(
                            this@NeuralBrainActivity,
                            "تم التحقق من pezo_brain.db (${bundle.brainBytes / 1024} KB • SHA ${bundle.brainSha256.take(10)})",
                            Toast.LENGTH_LONG,
                        ).show()
                    }
                    .onFailure { err ->
                        Toast.makeText(
                            this@NeuralBrainActivity,
                            "فشل فحص النسخة الاحتياطية: ${err.message}",
                            Toast.LENGTH_LONG,
                        ).show()
                    }
            }
        }
    }

    private fun switchBrainLanguage(lang: String) {
        LocaleHelper.applyAndPersist(this, lang)
        lifecycleScope.launch {
            runCatching { app.api.updateUiConfig(language = lang) }
        }
        recreate()
    }

    private fun setupSelfDevPanel() {
        binding.switchSelfDevAutonomy.setOnCheckedChangeListener { _, checked ->
            if (updatingAutonomySwitch) return@setOnCheckedChangeListener
            lifecycleScope.launch {
                runCatching { app.api.updateSelfDevConfig(autonomyEnabled = checked) }
                    .onSuccess {
                        Toast.makeText(
                            this@NeuralBrainActivity,
                            if (checked) "Autonomous self-evolution enabled" else "Autonomous self-edits set to review",
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                    .onFailure { err ->
                        Toast.makeText(
                            this@NeuralBrainActivity,
                            "Failed to update setting: ${err.message}",
                            Toast.LENGTH_LONG,
                        ).show()
                        updatingAutonomySwitch = true
                        binding.switchSelfDevAutonomy.isChecked = !checked
                        updatingAutonomySwitch = false
                    }
            }
        }

        binding.btnAskPezoSelfUpgrade.setOnClickListener {
            val intent = Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                putExtra(
                    MainActivity.EXTRA_PREFILL_PROMPT,
                    "افحص كود برنامج Pezo بنفسك وقولي أهم 3 تحسينات ممكن تعملها دلوقتي.",
                )
            }
            startActivity(intent)
        }

        binding.btnPublishSelfUpgrade.setOnClickListener { showPublishSelfUpgradeDialog() }

        binding.btnRollbackAllSelfDev.setOnClickListener {
            MaterialAlertDialogBuilder(this)
                .setTitle("Rollback All Self-Edits?")
                .setMessage("This restores every modified file back to its clean baseline backup.")
                .setPositiveButton("Rollback All") { _, _ ->
                    lifecycleScope.launch {
                        runCatching { app.api.rollbackSelfDev(null) }
                            .onSuccess { res ->
                                Toast.makeText(
                                    this@NeuralBrainActivity,
                                    "Restored ${res.restoredCount} file(s) to baseline.",
                                    Toast.LENGTH_LONG,
                                ).show()
                                refreshAllData()
                            }
                            .onFailure { err ->
                                Toast.makeText(
                                    this@NeuralBrainActivity,
                                    "Rollback failed: ${err.message}",
                                    Toast.LENGTH_LONG,
                                ).show()
                            }
                    }
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
    }

    private fun showPublishSelfUpgradeDialog() {
        val etBranch = styledInput("Branch slug (e.g. voice-and-ui-upgrade)").apply {
            setText("self-upgrade")
        }
        val etCommit = styledInput("Commit message").apply {
            setText("feat(self): autonomous Pezo self-upgrade")
        }
        val cbApk = CheckBox(this).apply {
            text = "Trigger GitHub Actions ARM64 APK build (android-release.yml)"
            setTextColor(0xFFF8FAFC.toInt())
            isChecked = true
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("Push Self-Upgrade to GitHub")
            .setView(styledDialogContainer(etBranch, etCommit, cbApk))
            .setPositiveButton("Push PR") { _, _ ->
                val slug = etBranch.text.toString().trim().ifEmpty { "self-upgrade" }
                val msg = etCommit.text.toString().trim().ifEmpty { "feat(self): autonomous Pezo self-upgrade" }
                binding.btnPublishSelfUpgrade.isEnabled = false
                lifecycleScope.launch {
                    runCatching {
                        app.api.publishSelfDevToGithub(slug, msg, cbApk.isChecked)
                    }
                        .onSuccess { res ->
                            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                            if (res.prUrl.isNotBlank()) {
                                cm?.setPrimaryClip(ClipData.newPlainText("Pezo PR URL", res.prUrl))
                            }
                            val wfLine = if (res.workflowTriggered) {
                                "\nAPK workflow: triggered"
                            } else {
                                "\nAPK workflow: ${res.workflowNote}"
                            }
                            MaterialAlertDialogBuilder(this@NeuralBrainActivity)
                                .setTitle("PR Opened on GitHub")
                                .setMessage("Branch: ${res.branch}\nFiles: ${res.modifiedFiles.size}\n${res.prUrl}$wfLine\n(PR link copied to clipboard)")
                                .setPositiveButton("Open PR") { _, _ ->
                                    if (res.prUrl.isNotBlank()) {
                                        runCatching {
                                            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(res.prUrl)))
                                        }
                                    }
                                }
                                .setNegativeButton("Close", null)
                                .show()
                            refreshAllData()
                        }
                        .onFailure { err ->
                            Toast.makeText(
                                this@NeuralBrainActivity,
                                "Publish failed: ${err.message}",
                                Toast.LENGTH_LONG,
                            ).show()
                        }
                    binding.btnPublishSelfUpgrade.isEnabled = true
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun setupStmPanel() {
        binding.btnConsolidateNow.setOnClickListener {
            binding.btnConsolidateNow.isEnabled = false
            lifecycleScope.launch {
                runCatching { app.api.consolidateStm("manual") }
                    .onSuccess { rep ->
                        Toast.makeText(
                            this@NeuralBrainActivity,
                            "✦ تمت الفلترة: ${rep.promotedLtm} للـ LTM • ${rep.linkedSynapses} روابط • ${rep.discardedNoise} مستبعد",
                            Toast.LENGTH_LONG,
                        ).show()
                        refreshAllData()
                    }
                    .onFailure { err ->
                        Toast.makeText(
                            this@NeuralBrainActivity,
                            "فشل الفلترة: ${err.message}",
                            Toast.LENGTH_LONG,
                        ).show()
                    }
                binding.btnConsolidateNow.isEnabled = true
            }
        }
    }

    private fun showAddStmDialog() {
        val etContent = styledInput("Short-term observation / note")
        val etKind = styledInput("Kind (e.g. observation, workflow, bug)").apply { setText("observation") }
        MaterialAlertDialogBuilder(this)
            .setTitle("Add Short-Term Memory (STM)")
            .setView(styledDialogContainer(etContent, etKind))
            .setPositiveButton("Save") { _, _ ->
                val content = etContent.text.toString().trim()
                if (content.isEmpty()) return@setPositiveButton
                val kind = etKind.text.toString().trim().ifEmpty { "observation" }
                lifecycleScope.launch {
                    runCatching { app.api.addStmItem(content = content, mode = "learn", kind = kind) }
                        .onSuccess { refreshAllData() }
                        .onFailure { err ->
                            Toast.makeText(this@NeuralBrainActivity, "Save failed: ${err.message}", Toast.LENGTH_LONG).show()
                        }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun stmHintView(msg: String): TextView = TextView(this).apply {
        text = msg
        setTextColor(0xFF9CA3B8.toInt())
        textSize = 12.5f
    }

    private fun renderStm(snapshot: StmSnapshot?) {
        val pending = snapshot?.pendingCount ?: 0
        val cap = snapshot?.capacityThreshold ?: 12
        binding.tabStm.text = "STM ($pending)"
        binding.tvStmStatus.text =
            "Pending: $pending / $cap • Auto-consolidates at $cap items or 5m idle"

        val itemsBox = binding.llStmItems
        itemsBox.removeAllViews()
        val items = snapshot?.items.orEmpty()
        if (items.isEmpty()) {
            itemsBox.addView(stmHintView("لا توجد ملاحظات معلقة في الذاكرة قصيرة المدى حالياً."))
        } else {
            val dp = resources.displayMetrics.density
            for (item in items) {
                val card = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setBackgroundResource(R.drawable.bg_card)
                    setPadding((12 * dp).toInt(), (10 * dp).toInt(), (12 * dp).toInt(), (10 * dp).toInt())
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { bottomMargin = (8 * dp).toInt() }
                }
                val textCol = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }
                textCol.addView(TextView(this).apply {
                    text = item.content
                    setTextColor(0xFFF8FAFC.toInt())
                    textSize = 13f
                })
                textCol.addView(TextView(this).apply {
                    text = "${item.mode}/${item.kind} • importance ${"%.2f".format(item.importance)}"
                    setTextColor(0xFF9CA3B8.toInt())
                    textSize = 11f
                })
                val delBtn = TextView(this).apply {
                    text = "✕"
                    setTextColor(0xFFF87171.toInt())
                    textSize = 14f
                    setPadding((10 * dp).toInt(), (4 * dp).toInt(), (4 * dp).toInt(), (4 * dp).toInt())
                    setOnClickListener {
                        lifecycleScope.launch {
                            runCatching { app.api.deleteStmItem(item.id) }
                                .onSuccess { refreshAllData() }
                        }
                    }
                }
                card.addView(textCol)
                card.addView(delBtn)
                itemsBox.addView(card)
            }
        }

        val batchesBox = binding.llConsolidationBatches
        batchesBox.removeAllViews()
        val batches = snapshot?.batches.orEmpty()
        if (batches.isEmpty()) {
            batchesBox.addView(stmHintView("لا توجد عمليات فلترة سابقة بعد."))
        } else {
            val dp = resources.displayMetrics.density
            for (batch in batches) {
                val card = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setBackgroundResource(R.drawable.bg_card)
                    setPadding((12 * dp).toInt(), (10 * dp).toInt(), (12 * dp).toInt(), (10 * dp).toInt())
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { bottomMargin = (8 * dp).toInt() }
                }
                val info = TextView(this).apply {
                    text = "✦ ${batch.summary}\n(${batch.triggerKind} • ${if (batch.undone) "UNDONE" else "Active"})"
                    setTextColor(0xFFCBD5E1.toInt())
                    textSize = 12f
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }
                card.addView(info)
                if (!batch.undone) {
                    val undoBtn = TextView(this).apply {
                        text = "تراجع"
                        setTextColor(0xFFF5B841.toInt())
                        textSize = 12f
                        setTypeface(null, Typeface.BOLD)
                        setBackgroundResource(R.drawable.bg_pill_gold)
                        setPadding((10 * dp).toInt(), (6 * dp).toInt(), (10 * dp).toInt(), (6 * dp).toInt())
                        setOnClickListener {
                            lifecycleScope.launch {
                                runCatching { app.api.undoConsolidation(batch.batchId) }
                                    .onSuccess { restored ->
                                        Toast.makeText(
                                            this@NeuralBrainActivity,
                                            "↩️ استرجاع $restored عناصر للـ STM",
                                            Toast.LENGTH_SHORT,
                                        ).show()
                                        refreshAllData()
                                    }
                            }
                        }
                    }
                    card.addView(undoBtn)
                }
                batchesBox.addView(card)
            }
        }
    }

    private fun refreshAllData() {
        lifecycleScope.launch {
            val graph = runCatching { app.api.getMemoryGraph() }.getOrNull()
            val stm = runCatching { app.api.listStm("pending") }.getOrNull()
            val rules = runCatching { app.api.listLearningRules() }.getOrDefault(emptyList())
            val skills = runCatching { app.api.listSkills() }.getOrDefault(emptyList())
            val loop = runCatching { app.api.getLoopStatus() }.getOrNull()
            val selfStatus = runCatching { app.api.getSelfDevStatus() }.getOrNull()
            val selfDiffs = runCatching { app.api.getSelfDevDiff() }.getOrDefault(emptyList())

            if (graph != null) {
                renderNeuralGraph(graph)
            } else {
                binding.tvBrainStats.text = "Core offline — showing local hub"
            }
            renderStm(stm)
            renderLearningRules(rules)
            renderSkills(skills)
            renderSelfDev(selfStatus, selfDiffs)

            if (loop != null) {
                val delivText = if (loop.deliverables.isEmpty()) {
                    "Deliverables: No task files saved yet — run a 10-step loop task below."
                } else {
                    "Saved Deliverables (${loop.deliverables.size}): " + loop.deliverables.take(4).joinToString(", ")
                }
                binding.tvDeliverablesList.text = delivText
            }

            if (graph != null) {
                binding.tvBrainStats.text =
                    "${graph.totalNodes} nodes • ${graph.totalSynapses} synapses • ${rules.size} learned rules • ${skills.count { it.enabled }}/${skills.size} skills"
            }
        }
    }

    internal fun renderSelfDev(status: SelfDevStatus?, diffs: List<SelfFileDiffItem>) {
        if (status != null) {
            updatingAutonomySwitch = true
            binding.switchSelfDevAutonomy.isChecked = status.config.autonomyEnabled
            updatingAutonomySwitch = false

            val sourceLabel = if (status.sourceAvailable) {
                "Open (${status.indexedFiles} indexed files)"
            } else {
                "Pending unpack"
            }
            val ghLabel = if (status.githubTokenConfigured) "Connected" else "Add GITHUB_TOKEN in 🔑"
            binding.tvSelfDevSummary.text = buildString {
                append("• Source: $sourceLabel\n")
                append("• Path: ${status.selfSourceDir}\n")
                append("• Modified files: ${status.modifiedFiles.size} • Recent edits: ${status.recentEdits.size}\n")
                append("• GitHub PR Sync: $ghLabel (${status.config.githubRepo})")
            }
        } else {
            binding.tvSelfDevSummary.text = "Core offline — self-source status unavailable right now."
        }

        val container = binding.llSelfDevModified
        container.removeAllViews()
        val dp = resources.displayMetrics.density

        if (diffs.isEmpty()) {
            val empty = TextView(this).apply {
                text = "Clean baseline — no modified source files yet. Ask Pezo to inspect and upgrade itself above."
                setTextColor(0xFF9CA3B8.toInt())
                textSize = 12.5f
                setPadding(0, (6 * dp).toInt(), 0, (6 * dp).toInt())
            }
            container.addView(empty)
            return
        }

        for (item in diffs) {
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundResource(R.drawable.bg_card)
                setPadding((12 * dp).toInt(), (10 * dp).toInt(), (12 * dp).toInt(), (10 * dp).toInt())
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = (8 * dp).toInt() }
                setOnClickListener { showDiffDialog(item) }
            }

            val col = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val pathTv = TextView(this).apply {
                text = item.path
                setTextColor(0xFFF8FAFC.toInt())
                textSize = 12.5f
                setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            }
            val metaTv = TextView(this).apply {
                text = "${item.status.uppercase()}  +${item.addedLines} / -${item.removedLines}"
                setTextColor(0xFF2DD4BF.toInt())
                textSize = 11f
                setPadding(0, (2 * dp).toInt(), 0, 0)
            }
            col.addView(pathTv)
            col.addView(metaTv)

            val tapHint = TextView(this).apply {
                text = "Diff ▸"
                setTextColor(0xFFF5B841.toInt())
                textSize = 11.5f
                setTypeface(null, Typeface.BOLD)
            }
            card.addView(col)
            card.addView(tapHint)
            container.addView(card)
        }
    }

    private fun showDiffDialog(item: SelfFileDiffItem) {
        val dp = resources.displayMetrics.density
        val scroll = ScrollView(this).apply {
            setPadding((14 * dp).toInt(), (10 * dp).toInt(), (14 * dp).toInt(), (10 * dp).toInt())
        }
        val tv = TextView(this).apply {
            text = item.diff.ifBlank { "(No line diff preview available)" }
            setTextColor(0xFFE2E8F0.toInt())
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
        }
        scroll.addView(tv)

        MaterialAlertDialogBuilder(this)
            .setTitle("${item.path} (+${item.addedLines}/-${item.removedLines})")
            .setView(scroll)
            .setPositiveButton("Close", null)
            .setNegativeButton("Rollback File") { _, _ ->
                lifecycleScope.launch {
                    runCatching { app.api.rollbackSelfDev(item.path) }
                        .onSuccess {
                            Toast.makeText(
                                this@NeuralBrainActivity,
                                "Rolled back ${item.path}",
                                Toast.LENGTH_SHORT,
                            ).show()
                            refreshAllData()
                        }
                        .onFailure { err ->
                            Toast.makeText(
                                this@NeuralBrainActivity,
                                "Rollback failed: ${err.message}",
                                Toast.LENGTH_LONG,
                            ).show()
                        }
                }
            }
            .show()
    }

    internal fun renderNeuralGraph(snapshot: NeuralGraphSnapshot) {
        binding.neuralGraphView.setGraph(snapshot.nodes, snapshot.synapses)
        snapshot.nodes.firstOrNull()?.let { showSelectedNode(it) }

        val container = binding.llMemoryNodes
        container.removeAllViews()
        val dp = resources.displayMetrics.density

        if (snapshot.nodes.isEmpty()) {
            val empty = TextView(this).apply {
                text = "No memories stored yet. Tap + to teach Pezo a permanent memory!"
                setTextColor(0xFF9CA3B8.toInt())
                textSize = 13f
                setPadding(0, (8 * dp).toInt(), 0, (8 * dp).toInt())
            }
            container.addView(empty)
            return
        }

        for (node in snapshot.nodes) {
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundResource(R.drawable.bg_card)
                setPadding((12 * dp).toInt(), (10 * dp).toInt(), (12 * dp).toInt(), (10 * dp).toInt())
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = (8 * dp).toInt() }
                setOnClickListener {
                    binding.neuralGraphView.selectNode(node.id)
                    showSelectedNode(node)
                }
            }

            val topRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val titleTv = TextView(this).apply {
                text = node.title
                setTextColor(0xFFF8FAFC.toInt())
                textSize = 13.5f
                setTypeface(null, Typeface.BOLD)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val kindTv = TextView(this).apply {
                text = node.kind.uppercase()
                setTextColor(NeuralGraphView.colorForKind(node.kind))
                textSize = 10f
                setTypeface(null, Typeface.BOLD)
                setPadding((8 * dp).toInt(), (2 * dp).toInt(), (8 * dp).toInt(), (2 * dp).toInt())
            }
            val delBtn = TextView(this).apply {
                text = "✕"
                setTextColor(0xFFF87171.toInt())
                textSize = 13f
                setPadding((8 * dp).toInt(), (2 * dp).toInt(), (4 * dp).toInt(), (2 * dp).toInt())
                setOnClickListener {
                    lifecycleScope.launch {
                        runCatching { app.api.deleteMemoryNode(node.id) }
                            .onSuccess { refreshAllData() }
                    }
                }
            }
            topRow.addView(titleTv)
            topRow.addView(kindTv)
            topRow.addView(delBtn)

            val contentTv = TextView(this).apply {
                text = node.content
                setTextColor(0xFF9CA3B8.toInt())
                textSize = 12.5f
                maxLines = 3
                setPadding(0, (4 * dp).toInt(), 0, 0)
            }
            card.addView(topRow)
            card.addView(contentTv)
            container.addView(card)
        }
    }

    private fun showSelectedNode(node: MemoryNodeItem) {
        binding.cardSelectedNode.visibility = View.VISIBLE
        binding.tvSelectedNodeTitle.text = node.title
        binding.tvSelectedNodeKind.text = "${node.kind.uppercase()} • ${String.format("%.1f", node.importance)}"
        binding.tvSelectedNodeContent.text = node.content
    }

    internal fun renderLearningRules(rules: List<SelfLearningRuleItem>) {
        val container = binding.llLearningRules
        container.removeAllViews()
        val dp = resources.displayMetrics.density

        if (rules.isEmpty()) {
            val empty = TextView(this).apply {
                text = "No self-learned rules yet. Tell Pezo \"دايما رد بالمصري\" or tap + to add a rule."
                setTextColor(0xFF9CA3B8.toInt())
                textSize = 13f
                setPadding(0, (8 * dp).toInt(), 0, (8 * dp).toInt())
            }
            container.addView(empty)
            return
        }

        for (rule in rules) {
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundResource(R.drawable.bg_card)
                setPadding((12 * dp).toInt(), (10 * dp).toInt(), (12 * dp).toInt(), (10 * dp).toInt())
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = (8 * dp).toInt() }
            }
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val titleCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val title = TextView(this).apply {
                text = "✦ ${rule.title}"
                setTextColor(0xFFF5B841.toInt())
                textSize = 13.5f
                setTypeface(null, Typeface.BOLD)
            }
            val body = TextView(this).apply {
                text = rule.ruleText
                setTextColor(0xFFF8FAFC.toInt())
                textSize = 12.5f
                setPadding(0, (3 * dp).toInt(), 0, 0)
            }
            val meta = TextView(this).apply {
                text = "Source: ${rule.source} • Confidence ${(rule.confidence * 100).toInt()}%"
                setTextColor(0xFF666E85.toInt())
                textSize = 10.5f
                setPadding(0, (3 * dp).toInt(), 0, 0)
            }
            titleCol.addView(title)
            titleCol.addView(body)
            titleCol.addView(meta)

            val toggle = SwitchMaterial(this).apply {
                isChecked = rule.enabled
                thumbTintList = ColorStateList.valueOf(0xFFF5B841.toInt())
                setOnCheckedChangeListener { _, checked ->
                    lifecycleScope.launch {
                        runCatching { app.api.toggleLearningRule(rule.id, checked) }
                    }
                }
            }
            val del = TextView(this).apply {
                text = "✕"
                setTextColor(0xFFF87171.toInt())
                textSize = 13f
                setPadding((8 * dp).toInt(), (4 * dp).toInt(), (4 * dp).toInt(), (4 * dp).toInt())
                setOnClickListener {
                    lifecycleScope.launch {
                        runCatching { app.api.deleteLearningRule(rule.id) }
                            .onSuccess { refreshAllData() }
                    }
                }
            }

            row.addView(titleCol)
            row.addView(toggle)
            row.addView(del)
            card.addView(row)
            container.addView(card)
        }
    }

    internal fun renderSkills(skills: List<SkillItem>) {
        val container = binding.llSkillsList
        container.removeAllViews()
        val dp = resources.displayMetrics.density

        for (skill in skills) {
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundResource(R.drawable.bg_card)
                setPadding((12 * dp).toInt(), (10 * dp).toInt(), (12 * dp).toInt(), (10 * dp).toInt())
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = (8 * dp).toInt() }
            }
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val col = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val nameTv = TextView(this).apply {
                text = skill.name
                setTextColor(0xFFF8FAFC.toInt())
                textSize = 14f
                setTypeface(null, Typeface.BOLD)
            }
            val descTv = TextView(this).apply {
                text = skill.description
                setTextColor(0xFF9CA3B8.toInt())
                textSize = 12f
                setPadding(0, (3 * dp).toInt(), 0, 0)
            }
            val tagTv = TextView(this).apply {
                text = "${skill.category.uppercase()} • ${if (skill.builtin) "Built-in" else "Custom"}"
                setTextColor(0xFF2DD4BF.toInt())
                textSize = 10.5f
                setPadding(0, (3 * dp).toInt(), 0, 0)
            }
            col.addView(nameTv)
            col.addView(descTv)
            col.addView(tagTv)

            val toggle = SwitchMaterial(this).apply {
                isChecked = skill.enabled
                setOnCheckedChangeListener { _, checked ->
                    lifecycleScope.launch {
                        runCatching { app.api.toggleSkill(skill.id, checked) }
                    }
                }
            }
            row.addView(col)
            row.addView(toggle)
            if (!skill.builtin) {
                val del = TextView(this).apply {
                    text = "✕"
                    setTextColor(0xFFF87171.toInt())
                    textSize = 13f
                    setPadding((8 * dp).toInt(), (4 * dp).toInt(), (4 * dp).toInt(), (4 * dp).toInt())
                    setOnClickListener {
                        lifecycleScope.launch {
                            runCatching { app.api.deleteSkill(skill.id) }
                                .onSuccess { refreshAllData() }
                        }
                    }
                }
                row.addView(del)
            }
            card.addView(row)
            container.addView(card)
        }
    }

    private fun styledInput(hintText: String): EditText {
        val dp = resources.displayMetrics.density
        return EditText(this).apply {
            hint = hintText
            setTextColor(0xFFF8FAFC.toInt())
            setHintTextColor(0xFF666E85.toInt())
            setBackgroundResource(R.drawable.bg_key_input)
            textSize = 13.5f
            setPadding((12 * dp).toInt(), (10 * dp).toInt(), (12 * dp).toInt(), (10 * dp).toInt())
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = (10 * dp).toInt() }
        }
    }

    private fun styledDialogContainer(vararg views: View): LinearLayout {
        val dp = resources.displayMetrics.density
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((20 * dp).toInt(), (12 * dp).toInt(), (20 * dp).toInt(), (4 * dp).toInt())
            for (v in views) addView(v)
        }
    }

    private fun showRunLoopTaskDialog() {
        val etGoal = styledInput("اكتب هدف المهمة المستقلة (مثال: خطة مذاكرة أسبوعية)")
        MaterialAlertDialogBuilder(this)
            .setTitle("▶ Run 10-Step Autonomous Loop")
            .setView(styledDialogContainer(etGoal))
            .setPositiveButton("Run Loop") { _, _ ->
                val goal = etGoal.text.toString().trim()
                if (goal.isNotEmpty()) {
                    binding.btnRunLoopTask.isEnabled = false
                    binding.tvDeliverablesList.text = "Running 10-step autonomous loop…"
                    lifecycleScope.launch {
                        runCatching { app.api.runTask(goal) }
                            .onSuccess { res ->
                                Toast.makeText(
                                    this@NeuralBrainActivity,
                                    "✓ Loop ${res.stagesCount}/10 done • Saved ${res.deliverablePath ?: "summary"}",
                                    Toast.LENGTH_LONG,
                                ).show()
                                refreshAllData()
                            }
                            .onFailure { err ->
                                Toast.makeText(
                                    this@NeuralBrainActivity,
                                    "Loop error: ${err.message}",
                                    Toast.LENGTH_LONG,
                                ).show()
                            }
                        binding.btnRunLoopTask.isEnabled = true
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showAddMemoryDialog() {
        val etTitle = styledInput("Memory Title (e.g. My Project Stack)")
        val etContent = styledInput("Memory details Pezo should remember…")
        MaterialAlertDialogBuilder(this)
            .setTitle("Add Neural Memory Node")
            .setView(styledDialogContainer(etTitle, etContent))
            .setPositiveButton("Save") { _, _ ->
                val t = etTitle.text.toString().trim()
                val c = etContent.text.toString().trim()
                if (t.isNotEmpty() && c.isNotEmpty()) {
                    lifecycleScope.launch {
                        runCatching { app.api.addMemoryNode("fact", t, c, 1.8) }
                            .onSuccess { refreshAllData() }
                            .onFailure { Toast.makeText(this@NeuralBrainActivity, it.message, Toast.LENGTH_SHORT).show() }
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showAddLearningRuleDialog() {
        val etTitle = styledInput("Rule Title (e.g. Concise Egyptian Arabic)")
        val etRule = styledInput("Always reply concisely in Egyptian Arabic with clean bullet points.")
        MaterialAlertDialogBuilder(this)
            .setTitle("Add Self-Learning Rule")
            .setView(styledDialogContainer(etTitle, etRule))
            .setPositiveButton("Save Rule") { _, _ ->
                val t = etTitle.text.toString().trim()
                val r = etRule.text.toString().trim()
                if (t.isNotEmpty() && r.isNotEmpty()) {
                    lifecycleScope.launch {
                        runCatching { app.api.addLearningRule(t, r) }
                            .onSuccess { refreshAllData() }
                            .onFailure { Toast.makeText(this@NeuralBrainActivity, it.message, Toast.LENGTH_SHORT).show() }
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showAddSkillDialog() {
        val etName = styledInput("Skill Name (e.g. Flutter Debugger)")
        val etDesc = styledInput("Short description")
        val etInstr = styledInput("Instructions injected into Pezo's prompt")
        MaterialAlertDialogBuilder(this)
            .setTitle("Create Custom Agent Skill")
            .setView(styledDialogContainer(etName, etDesc, etInstr))
            .setPositiveButton("Save Skill") { _, _ ->
                val n = etName.text.toString().trim()
                val d = etDesc.text.toString().trim()
                val i = etInstr.text.toString().trim()
                if (n.isNotEmpty() && i.isNotEmpty()) {
                    lifecycleScope.launch {
                        runCatching { app.api.upsertSkill(n, d.ifEmpty { n }, i, "custom") }
                            .onSuccess { refreshAllData() }
                            .onFailure { Toast.makeText(this@NeuralBrainActivity, it.message, Toast.LENGTH_SHORT).show() }
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }
}

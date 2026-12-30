package com.pezo.agent.ui

import android.content.Intent
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.switchmaterial.SwitchMaterial
import com.pezo.agent.PezoApp
import com.pezo.agent.R
import com.pezo.agent.api.MemoryNodeItem
import com.pezo.agent.api.NeuralGraphSnapshot
import com.pezo.agent.api.SelfLearningRuleItem
import com.pezo.agent.api.SkillItem
import com.pezo.agent.databinding.ActivityNeuralBrainBinding
import kotlinx.coroutines.launch

/**
 * Pezo v0.5 Agent Hub:
 * 1) Interactive Neural Brain Graph (`pezo_brain.db` nodes + glowing weighted synapses)
 * 2) Self-Learning Rules (automatic & user-curated preference/correction rules)
 * 3) Skills Hub (built-in + custom Markdown Agent Skills)
 * 4) Settings (Open-Source MCP Registry URL, Voice/Safety overview, Brain DB backup)
 */
class NeuralBrainActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_INITIAL_TAB = "initial_tab"
        const val TAB_GRAPH = 0
        const val TAB_LEARNING = 1
        const val TAB_SKILLS = 2
        const val TAB_SETTINGS = 3
        const val PUBLIC_MCP_DIRECTORY_URL = "https://mngx808.github.io/pezo/"
    }

    internal lateinit var binding: ActivityNeuralBrainBinding
    private val app get() = application as PezoApp
    private var activeTab: Int = TAB_GRAPH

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
        binding.tabSelfLearning.setOnClickListener { selectTab(TAB_LEARNING) }
        binding.tabSkills.setOnClickListener { selectTab(TAB_SKILLS) }
        binding.tabSettings.setOnClickListener { selectTab(TAB_SETTINGS) }

        binding.neuralGraphView.setOnNodeSelectedListener { node ->
            showSelectedNode(node)
        }

        binding.fabBrainAdd.setOnClickListener {
            when (activeTab) {
                TAB_GRAPH -> showAddMemoryDialog()
                TAB_LEARNING -> showAddLearningRuleDialog()
                TAB_SKILLS -> showAddSkillDialog()
                else -> {}
            }
        }

        setupSettingsPanel()

        val initialTab = intent.getIntExtra(EXTRA_INITIAL_TAB, TAB_GRAPH)
        selectTab(initialTab)
        refreshAllData()
    }

    internal fun selectTab(tab: Int) {
        activeTab = tab
        val tabs = listOf(
            binding.tabNeuralGraph to TAB_GRAPH,
            binding.tabSelfLearning to TAB_LEARNING,
            binding.tabSkills to TAB_SKILLS,
            binding.tabSettings to TAB_SETTINGS,
        )
        for ((tv, idx) in tabs) {
            val active = idx == tab
            if (active) {
                tv.setBackgroundResource(
                    if (idx == TAB_LEARNING) R.drawable.bg_pill_gold else R.drawable.bg_pill_teal,
                )
                tv.setTextColor(
                    if (idx == TAB_LEARNING) 0xFFF5B841.toInt() else 0xFF2DD4BF.toInt(),
                )
            } else {
                tv.setBackgroundResource(R.drawable.bg_status_muted)
                tv.setTextColor(0xFF9CA3B8.toInt())
            }
        }

        binding.panelNeuralGraph.visibility = if (tab == TAB_GRAPH) View.VISIBLE else View.GONE
        binding.panelSelfLearning.visibility = if (tab == TAB_LEARNING) View.VISIBLE else View.GONE
        binding.panelSkills.visibility = if (tab == TAB_SKILLS) View.VISIBLE else View.GONE
        binding.panelSettings.visibility = if (tab == TAB_SETTINGS) View.VISIBLE else View.GONE
        binding.fabBrainAdd.visibility = if (tab == TAB_SETTINGS) View.GONE else View.VISIBLE
    }

    private fun setupSettingsPanel() {
        binding.etSettingsRegistryUrl.setText(app.keyStore.getMcpRegistryUrl())
        binding.btnSaveRegistryUrl.setOnClickListener {
            val url = binding.etSettingsRegistryUrl.text.toString().trim()
            app.keyStore.setMcpRegistryUrl(url)
            Toast.makeText(this, "Saved MCP Registry URL", Toast.LENGTH_SHORT).show()
        }
        binding.btnOpenPublicMcpWeb.setOnClickListener {
            runCatching {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(PUBLIC_MCP_DIRECTORY_URL)))
            }.onFailure {
                Toast.makeText(this, PUBLIC_MCP_DIRECTORY_URL, Toast.LENGTH_LONG).show()
            }
        }
        binding.btnExportBrainBackup.setOnClickListener {
            lifecycleScope.launch {
                runCatching { app.api.exportSyncBundle() }
                    .onSuccess { bundle ->
                        Toast.makeText(
                            this@NeuralBrainActivity,
                            "pezo_brain.db verified (${bundle.brainBytes / 1024} KB • SHA ${bundle.brainSha256.take(10)})",
                            Toast.LENGTH_LONG,
                        ).show()
                    }
                    .onFailure { err ->
                        Toast.makeText(
                            this@NeuralBrainActivity,
                            "Backup check failed: ${err.message}",
                            Toast.LENGTH_LONG,
                        ).show()
                    }
            }
        }
    }

    private fun refreshAllData() {
        lifecycleScope.launch {
            val graph = runCatching { app.api.getMemoryGraph() }.getOrNull()
            val rules = runCatching { app.api.listLearningRules() }.getOrDefault(emptyList())
            val skills = runCatching { app.api.listSkills() }.getOrDefault(emptyList())

            if (graph != null) {
                renderNeuralGraph(graph)
            } else {
                binding.tvBrainStats.text = "Core offline — showing local hub"
            }
            renderLearningRules(rules)
            renderSkills(skills)

            if (graph != null) {
                binding.tvBrainStats.text =
                    "${graph.totalNodes} nodes • ${graph.totalSynapses} synapses • ${rules.size} learned rules • ${skills.count { it.enabled }}/${skills.size} skills"
            }
        }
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
                setTypeface(null, android.graphics.Typeface.BOLD)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val kindTv = TextView(this).apply {
                text = node.kind.uppercase()
                setTextColor(NeuralGraphView.colorForKind(node.kind))
                textSize = 10f
                setTypeface(null, android.graphics.Typeface.BOLD)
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
                setTypeface(null, android.graphics.Typeface.BOLD)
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
                setTypeface(null, android.graphics.Typeface.BOLD)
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

    private fun showAddMemoryDialog() {
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (18 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad / 2, pad, 0)
        }
        val etTitle = EditText(this).apply { hint = "Memory Title (e.g. My University Major)" }
        val etContent = EditText(this).apply { hint = "Memory details Pezo should remember…" }
        layout.addView(etTitle)
        layout.addView(etContent)

        AlertDialog.Builder(this)
            .setTitle("Add Neural Memory Node")
            .setView(layout)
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
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (18 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad / 2, pad, 0)
        }
        val etTitle = EditText(this).apply { hint = "Rule Title (e.g. Concise Egyptian Arabic)" }
        val etRule = EditText(this).apply { hint = "Always reply concisely in Egyptian Arabic with clean bullet points." }
        layout.addView(etTitle)
        layout.addView(etRule)

        AlertDialog.Builder(this)
            .setTitle("Add Self-Learning Rule")
            .setView(layout)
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
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (18 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad / 2, pad, 0)
        }
        val etName = EditText(this).apply { hint = "Skill Name (e.g. Flutter Debugger)" }
        val etDesc = EditText(this).apply { hint = "Short description" }
        val etInstr = EditText(this).apply { hint = "Instructions injected into Pezo's prompt" }
        layout.addView(etName)
        layout.addView(etDesc)
        layout.addView(etInstr)

        AlertDialog.Builder(this)
            .setTitle("Create Custom Agent Skill")
            .setView(layout)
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

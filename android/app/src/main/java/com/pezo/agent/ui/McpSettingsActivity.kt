package com.pezo.agent.ui

import android.content.res.ColorStateList
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.chip.Chip
import com.pezo.agent.PezoApp
import com.pezo.agent.databinding.ActivityMcpSettingsBinding
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Curated 100-MCP Store screen with category filter chips, distinct colored icons,
 * compatibility & auth badges, public GitHub registry sync, and per-MCP sandbox toggles.
 */
class McpSettingsActivity : AppCompatActivity() {

    internal lateinit var binding: ActivityMcpSettingsBinding
    internal lateinit var adapter: McpCatalogAdapter
    private var searchJob: Job? = null
    private var selectedCategory: String = "all"
    private var enabledOnly: Boolean = false

    private val app get() = application as PezoApp

    private val defaultCategories = listOf(
        "all" to "All",
        "enabled" to "Enabled",
        "design" to "Design",
        "developer" to "Developer",
        "storage" to "Storage",
        "web" to "Web",
        "communication" to "Chat",
        "productivity" to "Productivity",
        "database" to "Database",
        "ai" to "AI",
        "media" to "Media",
        "finance" to "Finance",
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMcpSettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        applySafeSystemBarInsets(binding.mcpAppBarContainer, binding.rvMcpCatalog)

        binding.toolbarMcp.setNavigationOnClickListener { finish() }

        adapter = McpCatalogAdapter { item, enabled, done ->
            lifecycleScope.launch {
                runCatching { app.api.toggleMcp(item.id, enabled) }
                    .onSuccess { res ->
                        Toast.makeText(
                            this@McpSettingsActivity,
                            "${item.title} -> ${if (res.enabled) "ON" else "OFF"} (${res.activeToolCount} tools)",
                            Toast.LENGTH_SHORT,
                        ).show()
                        done(true)
                        loadCatalog()
                    }
                    .onFailure { err ->
                        Toast.makeText(
                            this@McpSettingsActivity,
                            "Toggle failed: ${err.message}",
                            Toast.LENGTH_LONG,
                        ).show()
                        done(false)
                    }
            }
        }

        binding.rvMcpCatalog.layoutManager = LinearLayoutManager(this)
        binding.rvMcpCatalog.adapter = adapter

        setupCategoryChips()

        binding.btnSyncCatalog.setOnClickListener {
            binding.btnSyncCatalog.isEnabled = false
            binding.tvCatalogSummary.text = "Updating catalog from GitHub registry…"
            lifecycleScope.launch {
                runCatching { app.api.syncMcpCatalog(200) }
                    .onSuccess { total ->
                        Toast.makeText(
                            this@McpSettingsActivity,
                            "Updated $total curated MCP integrations!",
                            Toast.LENGTH_SHORT,
                        ).show()
                        loadCatalog()
                    }
                    .onFailure { err ->
                        binding.tvCatalogSummary.text = "Catalog update failed: ${err.message}"
                    }
                binding.btnSyncCatalog.isEnabled = true
            }
        }

        binding.etMcpSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                searchJob?.cancel()
                searchJob = lifecycleScope.launch {
                    delay(180)
                    loadCatalog()
                }
            }
        })

        loadCatalog()
    }

    private fun setupCategoryChips() {
        val group = binding.chipGroupCategories
        group.removeAllViews()
        for ((index, pair) in defaultCategories.withIndex()) {
            val (key, label) = pair
            val chip = Chip(this).apply {
                text = label
                tag = key
                isCheckable = true
                isChecked = index == 0
                chipBackgroundColor = ColorStateList(
                    arrayOf(
                        intArrayOf(android.R.attr.state_checked),
                        intArrayOf(),
                    ),
                    intArrayOf(0xFF2563EB.toInt(), 0xFF131B2E.toInt()),
                )
                setTextColor(0xFFF1F5F9.toInt())
                chipStrokeColor = ColorStateList.valueOf(0xFF26334F.toInt())
                chipStrokeWidth = resources.displayMetrics.density * 1f
            }
            group.addView(chip)
        }

        group.setOnCheckedStateChangeListener { chipGroup, checkedIds ->
            val selectedId = checkedIds.firstOrNull() ?: return@setOnCheckedStateChangeListener
            val chip = chipGroup.findViewById<Chip>(selectedId) ?: return@setOnCheckedStateChangeListener
            val tagKey = chip.tag?.toString() ?: "all"
            if (tagKey == "enabled") {
                enabledOnly = true
                selectedCategory = "all"
            } else {
                enabledOnly = false
                selectedCategory = tagKey
            }
            loadCatalog()
        }
    }

    private fun loadCatalog() {
        val q = binding.etMcpSearch.text.toString().trim()
        lifecycleScope.launch {
            runCatching {
                app.api.searchMcpCatalog(
                    query = q,
                    category = selectedCategory,
                    enabledOnly = enabledOnly,
                    limit = 100,
                )
            }
                .onSuccess { page ->
                    binding.tvCatalogSummary.text =
                        "${page.totalCatalog} curated MCPs • Showing ${page.matched} • ${page.enabledCount} enabled"
                    adapter.submitList(page.items)
                }
                .onFailure { err ->
                    binding.tvCatalogSummary.text = "Cannot reach pezo-core: ${err.message}"
                }
        }
    }
}

package com.pezo.agent.ui

import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.pezo.agent.PezoApp
import com.pezo.agent.databinding.ActivityMcpSettingsBinding
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Searchable 1000+ MCP Settings screen backed by `GET /mcp/catalog`,
 * `POST /mcp/catalog/sync`, and `POST /mcp/{id}/toggle`.
 */
class McpSettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMcpSettingsBinding
    private lateinit var adapter: McpCatalogAdapter
    private var searchJob: Job? = null

    private val app get() = application as PezoApp

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMcpSettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        adapter = McpCatalogAdapter { item, enabled, done ->
            lifecycleScope.launch {
                runCatching { app.api.toggleMcp(item.id, enabled) }
                    .onSuccess { res ->
                        Toast.makeText(
                            this@McpSettingsActivity,
                            "${item.title} -> ${if (res.enabled) "ON" else "OFF"} (tools: ${res.activeToolCount})",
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

        binding.btnSyncCatalog.setOnClickListener {
            binding.btnSyncCatalog.isEnabled = false
            binding.tvCatalogSummary.text = "Syncing 1000+ servers from official MCP Registry…"
            lifecycleScope.launch {
                runCatching { app.api.syncMcpCatalog(1200) }
                    .onSuccess { total ->
                        Toast.makeText(
                            this@McpSettingsActivity,
                            "Synced $total MCP servers!",
                            Toast.LENGTH_SHORT,
                        ).show()
                        loadCatalog()
                    }
                    .onFailure { err ->
                        binding.tvCatalogSummary.text = "Sync failed: ${err.message}"
                    }
                binding.btnSyncCatalog.isEnabled = true
            }
        }

        binding.swEnabledOnly.setOnCheckedChangeListener { _, _ -> loadCatalog() }

        binding.etMcpSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                searchJob?.cancel()
                searchJob = lifecycleScope.launch {
                    delay(200)
                    loadCatalog()
                }
            }
        })

        loadCatalog()
    }

    private fun loadCatalog() {
        val q = binding.etMcpSearch.text.toString().trim()
        val enabledOnly = binding.swEnabledOnly.isChecked
        lifecycleScope.launch {
            runCatching { app.api.searchMcpCatalog(query = q, enabledOnly = enabledOnly, limit = 100) }
                .onSuccess { page ->
                    binding.tvCatalogSummary.text =
                        "Total cached: ${page.totalCatalog} • Matched: ${page.matched} • Enabled: ${page.enabledCount}"
                    adapter.submitList(page.items)
                }
                .onFailure { err ->
                    binding.tvCatalogSummary.text = "Cannot reach pezo-core: ${err.message}"
                }
        }
    }
}

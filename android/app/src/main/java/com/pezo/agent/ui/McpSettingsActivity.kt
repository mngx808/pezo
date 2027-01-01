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
 * متجر أدوات MCP داخل التطبيق مع حالات اتصال صادقة (بدون أزرار وهمية):
 * - جاهز محلياً (بدون ربط)
 * - يحتاج مفتاح/توكن (يفتح نافذة الربط والتحقق الفعلي)
 * - يتطلب إعداد OAuth — غير مفعّل بعد (المفتاح معطّل)
 */
class McpSettingsActivity : AppCompatActivity() {

    internal lateinit var binding: ActivityMcpSettingsBinding
    internal lateinit var adapter: McpCatalogAdapter
    private var searchJob: Job? = null
    private var selectedCategory: String = "all"
    private var enabledOnly: Boolean = false

    private val app get() = application as PezoApp

    private val defaultCategories = listOf(
        "all" to "الأكثر شهرة",
        "enabled" to "المفعّل",
        "developer" to "تطوير",
        "design" to "تصميم",
        "storage" to "تخزين",
        "web" to "ويب",
        "communication" to "تواصل",
        "productivity" to "إنتاجية",
        "database" to "قواعد بيانات",
        "ai" to "ذكاء اصطناعي",
        "media" to "وسائط",
        "finance" to "مالية",
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMcpSettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        applySafeSystemBarInsets(binding.mcpAppBarContainer, binding.rvMcpCatalog)

        binding.toolbarMcp.setNavigationOnClickListener { finish() }

        adapter = McpCatalogAdapter { item, enabled, done ->
            val honesty = McpAuthDialogHelper.classify(item)
            if (enabled && honesty == McpAuthDialogHelper.HonestyState.OAUTH_UNCONFIGURED) {
                Toast.makeText(
                    this,
                    "يتطلب إعداد OAuth — غير مفعّل بعد",
                    Toast.LENGTH_SHORT,
                ).show()
                done(false)
                return@McpCatalogAdapter
            }
            if (enabled && honesty == McpAuthDialogHelper.HonestyState.NEEDS_TOKEN) {
                McpAuthDialogHelper.showTokenSetupDialog(this, lifecycleScope, item) {
                    loadCatalog()
                }
                done(false)
                return@McpCatalogAdapter
            }

            lifecycleScope.launch {
                runCatching { app.api.toggleMcp(item.id, enabled) }
                    .onSuccess { res ->
                        Toast.makeText(
                            this@McpSettingsActivity,
                            "${item.title}: ${if (res.enabled) "● متصل ✓" else "متوقف"} (${res.activeToolCount} أداة)",
                            Toast.LENGTH_SHORT,
                        ).show()
                        done(true)
                        loadCatalog()
                    }
                    .onFailure { err ->
                        val msg = err.message.orEmpty()
                        if (msg.contains("AUTH_REQUIRED", ignoreCase = true) &&
                            honesty != McpAuthDialogHelper.HonestyState.OAUTH_UNCONFIGURED
                        ) {
                            McpAuthDialogHelper.showTokenSetupDialog(this@McpSettingsActivity, lifecycleScope, item) {
                                loadCatalog()
                            }
                        } else {
                            Toast.makeText(
                                this@McpSettingsActivity,
                                "تعذر التفعيل: $msg",
                                Toast.LENGTH_LONG,
                            ).show()
                        }
                        done(false)
                    }
            }
        }

        binding.rvMcpCatalog.layoutManager = LinearLayoutManager(this)
        binding.rvMcpCatalog.adapter = adapter

        setupCategoryChips()

        binding.btnSyncCatalog.setOnClickListener {
            binding.btnSyncCatalog.isEnabled = false
            binding.tvCatalogSummary.text = "جارٍ تحديث قائمة أدوات MCP…"
            lifecycleScope.launch {
                val url = app.keyStore.getMcpRegistryUrl()
                runCatching { app.api.syncMcpCatalog(limit = 1200, registryUrl = url) }
                    .onSuccess { total ->
                        Toast.makeText(
                            this@McpSettingsActivity,
                            "تم تحديث القائمة ($total أداة MCP)",
                            Toast.LENGTH_SHORT,
                        ).show()
                        loadCatalog()
                    }
                    .onFailure { err ->
                        binding.tvCatalogSummary.text = "فشل التحديث: ${err.message}"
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
                    intArrayOf(0xFF7C6AFF.toInt(), 0xFF12141D.toInt()),
                )
                setTextColor(0xFFF8FAFC.toInt())
                chipStrokeColor = ColorStateList.valueOf(0xFF23283D.toInt())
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
                    limit = 150,
                )
            }
                .onSuccess { page ->
                    val modeLabel = if (q.isEmpty() && selectedCategory == "all" && !enabledOnly) {
                        "الأدوات الأشهر أولاً"
                    } else {
                        "تم العثور على ${page.matched}"
                    }
                    binding.tvCatalogSummary.text =
                        "$modeLabel • ${page.totalCatalog} أداة • ${page.enabledCount} مفعّلة"
                    adapter.submitList(page.items)
                }
                .onFailure { err ->
                    binding.tvCatalogSummary.text = "تعذر الاتصال بنواة بيزو: ${err.message}"
                }
        }
    }
}

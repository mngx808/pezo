package com.pezo.agent.ui

import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.pezo.agent.PezoApp
import com.pezo.agent.databinding.SheetMcpDrawerBinding
import kotlinx.coroutines.launch

/**
 * درج أدوات MCP السريع داخل الدردشة مع التحقق الصادق من التوثيق قبل التفعيل.
 */
class McpDrawerBottomSheet(
    private val onMcpChanged: () -> Unit = {},
) : BottomSheetDialogFragment() {

    private var _binding: SheetMcpDrawerBinding? = null
    private val binding get() = _binding!!
    private lateinit var adapter: McpCatalogAdapter

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        _binding = SheetMcpDrawerBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val app = requireActivity().application as PezoApp
        val baseBottom = binding.sheetMcpDrawerContent.paddingBottom

        ViewCompat.setOnApplyWindowInsetsListener(binding.sheetMcpDrawerContent) { v, insets ->
            val nav = insets.getInsets(WindowInsetsCompat.Type.navigationBars())
            v.setPadding(v.paddingLeft, v.paddingTop, v.paddingRight, baseBottom + nav.bottom)
            insets
        }

        adapter = McpCatalogAdapter { item, enabled, done ->
            val honesty = McpAuthDialogHelper.classify(item)
            if (enabled && honesty == McpAuthDialogHelper.HonestyState.OAUTH_UNCONFIGURED) {
                Toast.makeText(requireContext(), "يتطلب إعداد OAuth — غير مفعّل بعد", Toast.LENGTH_SHORT).show()
                done(false)
                return@McpCatalogAdapter
            }
            if (enabled && honesty == McpAuthDialogHelper.HonestyState.NEEDS_TOKEN) {
                McpAuthDialogHelper.showTokenSetupDialog(requireContext(), viewLifecycleOwner.lifecycleScope, item) {
                    onMcpChanged()
                    loadQuickTools(app)
                }
                done(false)
                return@McpCatalogAdapter
            }

            viewLifecycleOwner.lifecycleScope.launch {
                runCatching { app.api.toggleMcp(item.id, enabled) }
                    .onSuccess { res ->
                        Toast.makeText(
                            requireContext(),
                            "${item.title}: ${if (res.enabled) "● متصل" else "متوقف"} (${res.activeToolCount} أداة)",
                            Toast.LENGTH_SHORT,
                        ).show()
                        done(true)
                        onMcpChanged()
                        loadQuickTools(app)
                    }
                    .onFailure { err ->
                        Toast.makeText(
                            requireContext(),
                            "تعذر التفعيل: ${err.message}",
                            Toast.LENGTH_LONG,
                        ).show()
                        done(false)
                    }
            }
        }

        binding.rvDrawerMcps.layoutManager = LinearLayoutManager(requireContext())
        binding.rvDrawerMcps.adapter = adapter

        binding.btnOpenFullStore.setOnClickListener {
            dismiss()
            startActivity(Intent(requireContext(), McpSettingsActivity::class.java))
        }

        loadQuickTools(app)
    }

    private fun loadQuickTools(app: PezoApp) {
        viewLifecycleOwner.lifecycleScope.launch {
            runCatching { app.api.searchMcpCatalog(limit = 20) }
                .onSuccess { page -> adapter.submitList(page.items) }
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}

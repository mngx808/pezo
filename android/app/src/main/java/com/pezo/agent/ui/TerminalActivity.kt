package com.pezo.agent.ui

import android.graphics.Typeface
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.pezo.agent.PezoApp
import com.pezo.agent.R
import com.pezo.agent.api.CliToolItem
import com.pezo.agent.api.CliToolsSnapshot
import com.pezo.agent.api.SshServerSummaryItem
import com.pezo.agent.databinding.ActivityTerminalBinding
import kotlinx.coroutines.launch

/**
 * Pezo v0.7 Milestone B:
 * 1) Lightweight In-App Terminal (Local Workspace + Active SSH Server)
 * 2) Pure-Rust Saved SSH Servers (Password + Private Key PEM paste/file import)
 * 3) Modular CLI-to-API Bridge Manager (`OpenCode`, `agy`, `Gemini CLI`) with SHA-256 & Thermal Guard
 */
class TerminalActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_INITIAL_TAB = "extra_initial_tab"
        const val TAB_LOCAL = 0
        const val TAB_SSH = 1
        const val TAB_CLI = 2
    }

    internal lateinit var binding: ActivityTerminalBinding
    private val app get() = application as PezoApp

    private var activeTab: Int = TAB_LOCAL
    private var activeSshServerId: String? = null
    private var activeSshLabel: String? = null
    private var pendingKeyInputTarget: EditText? = null
    private val commandHistory = ArrayList<String>()

    private val pickPrivateKeyLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri == null) return@registerForActivityResult
            runCatching {
                contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
            }.onSuccess { pem ->
                if (!pem.isNullOrBlank()) {
                    pendingKeyInputTarget?.setText(pem)
                    Toast.makeText(this, "تم تحميل المفتاح الخاص (${pem.length} حرف)", Toast.LENGTH_SHORT).show()
                }
            }.onFailure { err ->
                Toast.makeText(this, "فشل قراءة المفتاح: ${err.message}", Toast.LENGTH_LONG).show()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityTerminalBinding.inflate(layoutInflater)
        setContentView(binding.root)

        applySafeSystemBarInsets(binding.terminalAppBarContainer, binding.terminalBodyContainer)

        binding.toolbarTerminal.setNavigationOnClickListener { finish() }
        binding.tabTermLocal.setOnClickListener { selectTab(TAB_LOCAL) }
        binding.tabTermSsh.setOnClickListener { selectTab(TAB_SSH) }
        binding.tabTermCli.setOnClickListener { selectTab(TAB_CLI) }

        binding.btnTermRun.setOnClickListener { runTerminalCommand() }
        binding.etTermCommand.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND || actionId == EditorInfo.IME_ACTION_DONE) {
                runTerminalCommand()
                true
            } else {
                false
            }
        }
        binding.btnTermClear.setOnClickListener {
            binding.tvTermOutput.text = "$ تم المسح.\n"
        }
        binding.btnTermSwitchLocal.setOnClickListener {
            activeSshServerId = null
            activeSshLabel = null
            updateTargetBanner()
        }
        binding.btnAddSshServer.setOnClickListener { showAddSshDialog() }

        val initialTab = intent.getIntExtra(EXTRA_INITIAL_TAB, TAB_LOCAL)
        selectTab(initialTab)
        updateTargetBanner()
        refreshAll()
    }

    internal fun selectTab(tab: Int) {
        activeTab = tab
        val tabs = listOf(
            binding.tabTermLocal to TAB_LOCAL,
            binding.tabTermSsh to TAB_SSH,
            binding.tabTermCli to TAB_CLI,
        )
        for ((tv, idx) in tabs) {
            val active = idx == tab
            tv.setBackgroundResource(if (active) R.drawable.bg_pill_teal else R.drawable.bg_status_muted)
            tv.setTextColor(if (active) 0xFF2DD4BF.toInt() else 0xFF9CA3B8.toInt())
        }
        binding.panelTermLocal.visibility = if (tab == TAB_LOCAL) View.VISIBLE else View.GONE
        binding.panelTermSsh.visibility = if (tab == TAB_SSH) View.VISIBLE else View.GONE
        binding.panelTermCli.visibility = if (tab == TAB_CLI) View.VISIBLE else View.GONE
    }

    private fun updateTargetBanner() {
        if (activeSshServerId == null) {
            binding.tvTermTarget.text = "Target: Local Workspace"
            binding.btnTermSwitchLocal.visibility = View.GONE
        } else {
            binding.tvTermTarget.text = "Target: SSH • ${activeSshLabel ?: activeSshServerId}"
            binding.btnTermSwitchLocal.visibility = View.VISIBLE
        }
    }

    private fun appendOutput(text: String) {
        binding.tvTermOutput.append(text)
        binding.svTermOutput.post {
            binding.svTermOutput.fullScroll(ScrollView.FOCUS_DOWN)
        }
    }

    private fun runTerminalCommand() {
        val cmd = binding.etTermCommand.text.toString().trim()
        if (cmd.isEmpty()) return
        binding.etTermCommand.text.clear()
        commandHistory.add(cmd)
        val sshId = activeSshServerId
        val prefix = if (sshId == null) "local" else "ssh:${activeSshLabel ?: sshId}"
        appendOutput("\n[$prefix]$ $cmd\n")
        binding.btnTermRun.isEnabled = false

        lifecycleScope.launch {
            val target = if (sshId == null) "local" else "ssh"
            runCatching { app.api.execTerminal(target = target, command = cmd, serverId = sshId) }
                .onSuccess { res ->
                    if (res.stdout.isNotBlank()) appendOutput(res.stdout.trimEnd() + "\n")
                    if (res.stderr.isNotBlank()) appendOutput("[stderr] ${res.stderr.trimEnd()}\n")
                    if (res.stdout.isBlank() && res.stderr.isBlank() && res.summary.isNotBlank()) {
                        appendOutput(res.summary.trimEnd() + "\n")
                    }
                    appendOutput("[exit ${res.exitCode}]\n")
                }
                .onFailure { err ->
                    appendOutput("[error] ${err.message}\n")
                }
            binding.btnTermRun.isEnabled = true
        }
    }

    private fun refreshAll() {
        lifecycleScope.launch {
            val servers = runCatching { app.api.listSshServers() }.getOrDefault(emptyList())
            val cli = runCatching { app.api.listCliTools() }.getOrNull()
            renderSshServers(servers)
            renderCliTools(cli)
        }
    }

    private fun renderSshServers(servers: List<SshServerSummaryItem>) {
        val container = binding.llSshServers
        container.removeAllViews()
        if (servers.isEmpty()) {
            container.addView(TextView(this).apply {
                text = "لا توجد سيرفرات SSH محفوظة بعد.\nاضغط الزر بالأعلى لإضافة Colab/Tailscale أو لابتوب أو VPS."
                setTextColor(0xFF9CA3B8.toInt())
                textSize = 13f
            })
            return
        }
        val dp = resources.displayMetrics.density
        for (srv in servers) {
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundResource(R.drawable.bg_card)
                setPadding((12 * dp).toInt(), (10 * dp).toInt(), (12 * dp).toInt(), (10 * dp).toInt())
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = (8 * dp).toInt() }
            }
            card.addView(TextView(this).apply {
                text = "${srv.name}  (${srv.username}@${srv.host}:${srv.port})"
                setTextColor(0xFFF8FAFC.toInt())
                textSize = 13.5f
                setTypeface(null, Typeface.BOLD)
            })
            card.addView(TextView(this).apply {
                text = "Auth: ${srv.authKind} • ID: ${srv.id}"
                setTextColor(0xFF9CA3B8.toInt())
                textSize = 11.5f
            })
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = (8 * dp).toInt() }
            }
            val btnUse = MaterialButton(this).apply {
                text = "Open in Terminal"
                textSize = 11.5f
                setOnClickListener {
                    activeSshServerId = srv.id
                    activeSshLabel = srv.name
                    updateTargetBanner()
                    selectTab(TAB_LOCAL)
                    appendOutput("\n--- Switched to SSH target: ${srv.name} (${srv.username}@${srv.host}) ---\n")
                }
            }
            val btnDel = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                text = "Delete"
                textSize = 11.5f
                setTextColor(0xFFF87171.toInt())
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { marginStart = (8 * dp).toInt() }
                setOnClickListener {
                    lifecycleScope.launch {
                        runCatching { app.api.deleteSshServer(srv.id) }
                            .onSuccess {
                                if (activeSshServerId == srv.id) {
                                    activeSshServerId = null
                                    activeSshLabel = null
                                    updateTargetBanner()
                                }
                                refreshAll()
                            }
                    }
                }
            }
            row.addView(btnUse)
            row.addView(btnDel)
            card.addView(row)
            container.addView(card)
        }
    }

    private fun showAddSshDialog() {
        val dp = resources.displayMetrics.density
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((18 * dp).toInt(), (10 * dp).toInt(), (18 * dp).toInt(), (6 * dp).toInt())
        }
        fun field(hintText: String, multiLine: Boolean = false): EditText = EditText(this).apply {
            hint = hintText
            setTextColor(0xFFF8FAFC.toInt())
            setHintTextColor(0xFF9CA3B8.toInt())
            if (multiLine) {
                minLines = 3
                maxLines = 5
            } else {
                isSingleLine = true
            }
            box.addView(this)
        }
        val etName = field("Profile name (e.g. My Laptop / Colab)")
        val etHost = field("Host / Tailscale IP")
        val etPort = field("Port (default 22)").apply { setText("22") }
        val etUser = field("Username (e.g. root / ubuntu)")
        val etPass = field("Password (optional if using Private Key)")
        val etKey = field("Private Key PEM (paste or load file)", multiLine = true)
        val btnLoadKey = MaterialButton(this).apply {
            text = "Load Private Key File (.pem / id_ed25519)"
            textSize = 11.5f
            setOnClickListener {
                pendingKeyInputTarget = etKey
                pickPrivateKeyLauncher.launch(arrayOf("*/*"))
            }
        }
        box.addView(btnLoadKey)

        MaterialAlertDialogBuilder(this)
            .setTitle("Add Saved SSH Server")
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("Save") { _, _ ->
                val name = etName.text.toString().trim()
                val host = etHost.text.toString().trim()
                val port = etPort.text.toString().trim().toIntOrNull() ?: 22
                val user = etUser.text.toString().trim()
                val pass = etPass.text.toString().ifBlank { null }
                val pem = etKey.text.toString().ifBlank { null }
                if (name.isEmpty() || host.isEmpty() || user.isEmpty()) {
                    Toast.makeText(this, "Name, host, and username are required.", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                val authKind = if (!pem.isNullOrBlank()) "private_key" else "password"
                lifecycleScope.launch {
                    runCatching {
                        app.api.saveSshServer(
                            name = name,
                            host = host,
                            port = port,
                            username = user,
                            authKind = authKind,
                            password = pass,
                            privateKeyPem = pem,
                        )
                    }.onSuccess {
                        Toast.makeText(this@TerminalActivity, "Saved SSH server: $name", Toast.LENGTH_SHORT).show()
                        refreshAll()
                    }.onFailure { err ->
                        Toast.makeText(this@TerminalActivity, "Save failed: ${err.message}", Toast.LENGTH_LONG).show()
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun renderCliTools(snapshot: CliToolsSnapshot?) {
        val idleMins = (snapshot?.idleTimeoutSecs ?: 420) / 60
        val maxAct = snapshot?.maxActiveCli ?: 1
        val curAct = snapshot?.activeCount ?: 0
        binding.tvThermalGuardStatus.text =
            "الحماية الحرارية: نشط $curAct / $maxAct كحد أقصى • إيقاف تلقائي بعد ${idleMins}د خمول • تحقق SHA-256"

        val container = binding.llCliTools
        container.removeAllViews()
        val tools = snapshot?.tools.orEmpty()
        if (tools.isEmpty()) {
            container.addView(TextView(this).apply {
                text = "نواة بيزو غير متصلة حالياً — ستظهر أدوات OpenCode و agy عند الاتصال."
                setTextColor(0xFF9CA3B8.toInt())
                textSize = 13f
            })
            return
        }
        val dp = resources.displayMetrics.density
        for (tool in tools) {
            container.addView(buildCliToolCard(tool, dp))
        }
    }

    private fun buildCliToolCard(tool: CliToolItem, dp: Float): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_card)
            setPadding((12 * dp).toInt(), (10 * dp).toInt(), (12 * dp).toInt(), (10 * dp).toInt())
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = (10 * dp).toInt() }
        }
        val stateBadge = when {
            tool.running -> "● يعمل الآن${tool.pid?.takeIf { it > 0 }?.let { " • PID $it" }.orEmpty()}"
            tool.installed -> "○ مثبّت وجاهز"
            else -> "○ غير مثبّت"
        }
        card.addView(TextView(this).apply {
            text = "${tool.displayName}  —  $stateBadge"
            setTextColor(if (tool.running) 0xFF2DD4BF.toInt() else 0xFFF8FAFC.toInt())
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
        })
        card.addView(TextView(this).apply {
            text = "${tool.description}\nالموديل: ${tool.defaultModel} • المنفذ: ${tool.defaultPort}"
            setTextColor(0xFF9CA3B8.toInt())
            textSize = 11.5f
        })

        // Honest error banner whenever download / SHA-256 / spawn failed!
        if (!tool.lastError.isNullOrBlank()) {
            card.addView(TextView(this).apply {
                text = "⚠ آخر خطأ: ${tool.lastError}"
                setTextColor(0xFFFCA5A5.toInt())
                setBackgroundColor(0x33EF4444)
                setPadding((8 * dp).toInt(), (6 * dp).toInt(), (8 * dp).toInt(), (6 * dp).toInt())
                textSize = 11.5f
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = (6 * dp).toInt() }
            })
        }

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = (8 * dp).toInt() }
        }

        if (!tool.installed) {
            row.addView(MaterialButton(this).apply {
                text = "تثبيت (مع تحقق SHA-256)"
                textSize = 11.5f
                setOnClickListener { showInstallCliDialog(tool) }
            })
        } else {
            row.addView(MaterialButton(this).apply {
                text = if (tool.running) "إيقاف" else "تشغيل"
                textSize = 11.5f
                setOnClickListener {
                    lifecycleScope.launch {
                        val result = if (tool.running) {
                            runCatching { app.api.stopCliTool(tool.id) }
                        } else {
                            runCatching { app.api.startCliTool(tool.id) }
                        }
                        result.onSuccess {
                            Toast.makeText(
                                this@TerminalActivity,
                                if (tool.running) "تم إيقاف ${tool.displayName}" else "تم تشغيل ${tool.displayName}",
                                Toast.LENGTH_SHORT,
                            ).show()
                            refreshAll()
                        }.onFailure { err ->
                            binding.tvCliInstallStatus.visibility = View.VISIBLE
                            binding.tvCliInstallStatus.setTextColor(0xFFF87171.toInt())
                            binding.tvCliInstallStatus.text = "⚠ فشل تشغيل ${tool.displayName}: ${err.message}"
                            Toast.makeText(this@TerminalActivity, "فشل الإجراء: ${err.message}", Toast.LENGTH_LONG).show()
                            refreshAll()
                        }
                    }
                }
            })
            row.addView(MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                text = "إزالة"
                textSize = 11.5f
                setTextColor(0xFFF87171.toInt())
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { marginStart = (8 * dp).toInt() }
                setOnClickListener {
                    lifecycleScope.launch {
                        runCatching { app.api.uninstallCliTool(tool.id) }
                            .onSuccess {
                                Toast.makeText(this@TerminalActivity, "تمت إزالة ${tool.displayName}", Toast.LENGTH_SHORT).show()
                                refreshAll()
                            }
                    }
                }
            })
        }
        card.addView(row)
        return card
    }

    private fun showInstallCliDialog(tool: CliToolItem) {
        val dp = resources.displayMetrics.density
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((18 * dp).toInt(), (10 * dp).toInt(), (18 * dp).toInt(), (6 * dp).toInt())
        }
        val etUrl = EditText(this).apply {
            hint = "رابط التحميل المباشر (اختياري)"
            layoutDirection = View.LAYOUT_DIRECTION_LTR
            textDirection = View.TEXT_DIRECTION_LTR
            setTextColor(0xFFF8FAFC.toInt())
            setHintTextColor(0xFF9CA3B8.toInt())
            isSingleLine = true
        }
        val etSha = EditText(this).apply {
            hint = "بصمة SHA-256 المتوقعة للتحقق (اختياري)"
            layoutDirection = View.LAYOUT_DIRECTION_LTR
            textDirection = View.TEXT_DIRECTION_LTR
            setTextColor(0xFFF8FAFC.toInt())
            setHintTextColor(0xFF9CA3B8.toInt())
            isSingleLine = true
        }
        box.addView(etUrl)
        box.addView(etSha)

        MaterialAlertDialogBuilder(this)
            .setTitle("تثبيت ${tool.displayName}")
            .setView(box)
            .setPositiveButton("تثبيت") { _, _ ->
                binding.pbCliInstallProgress.visibility = View.VISIBLE
                binding.tvCliInstallStatus.visibility = View.VISIBLE
                binding.tvCliInstallStatus.setTextColor(0xFFF5B841.toInt())
                binding.tvCliInstallStatus.text = "جارٍ تحميل ${tool.displayName} والتحقق من SHA-256…"
                lifecycleScope.launch {
                    runCatching {
                        app.api.installCliTool(
                            id = tool.id,
                            url = etUrl.text.toString().trim().ifBlank { null },
                            sha256 = etSha.text.toString().trim().ifBlank { null },
                        )
                    }.onSuccess { resp ->
                        binding.pbCliInstallProgress.visibility = View.GONE
                        val sha = runCatching {
                            org.json.JSONObject(resp).optString("sha256").take(16)
                        }.getOrDefault("")
                        binding.tvCliInstallStatus.setTextColor(0xFF34D399.toInt())
                        binding.tvCliInstallStatus.text =
                            "✓ تم تثبيت ${tool.displayName} بنجاح${if (sha.isNotBlank()) " • SHA-256: $sha…" else ""}"
                        Toast.makeText(this@TerminalActivity, "تم تثبيت ${tool.displayName}", Toast.LENGTH_SHORT).show()
                        refreshAll()
                    }.onFailure { err ->
                        binding.pbCliInstallProgress.visibility = View.GONE
                        binding.tvCliInstallStatus.setTextColor(0xFFF87171.toInt())
                        binding.tvCliInstallStatus.text = "⚠ فشل تثبيت ${tool.displayName}: ${err.message}"
                        Toast.makeText(this@TerminalActivity, "فشل التثبيت: ${err.message}", Toast.LENGTH_LONG).show()
                        refreshAll()
                    }
                }
            }
            .setNegativeButton("إلغاء", null)
            .show()
    }
}

package com.pezo.agent.ui

import android.content.Intent
import android.content.res.ColorStateList
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.switchmaterial.SwitchMaterial
import com.pezo.agent.PezoApp
import com.pezo.agent.api.ScheduledTaskItem
import com.pezo.agent.databinding.ActivityScheduledTasksBinding
import com.pezo.agent.service.PezoForegroundService
import com.pezo.agent.worker.ScheduledTaskScheduler
import com.pezo.agent.worker.ScheduledTasksStore
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * User-controlled Scheduled Tasks screen backed by Android WorkManager.
 * Preserves battery/anti-auto-open safety: when 0 tasks are active, zero workers run.
 */
class ScheduledTasksActivity : AppCompatActivity() {

    internal lateinit var binding: ActivityScheduledTasksBinding
    private val app get() = application as PezoApp
    private var themeColors: PezoThemeColors = PezoThemeEngine.resolve(com.pezo.agent.api.UiConfigItem(), false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityScheduledTasksBinding.inflate(layoutInflater)
        setContentView(binding.root)

        applySafeSystemBarInsets(binding.scheduledAppBarContainer, binding.scheduledBottomBar)
        binding.toolbarScheduled.setNavigationOnClickListener { finish() }

        applyTheme()
        setupListeners()
        renderTasks()
        syncFromCoreIfRunning()
    }

    private fun applyTheme() {
        val cfg = PezoThemeEngine.loadCachedConfig(app.keyStore)
        val c = PezoThemeEngine.resolve(cfg, PezoThemeEngine.isSystemNightMode(this))
        themeColors = c
        val dp = resources.displayMetrics.density

        PezoThemeEngine.applySystemBarAppearance(this, c.isLight)
        binding.rootScheduledTasks.setBackgroundColor(c.bg)
        binding.scheduledAppBarContainer.setBackgroundColor(c.surface)
        binding.toolbarScheduled.setTitleTextColor(c.textPrimary)
        binding.toolbarScheduled.navigationIcon?.setTint(c.textPrimary)
        binding.scheduledBottomBar.setBackgroundColor(c.surface)
        binding.tvScheduledSafetyBanner.background = PezoThemeEngine.createRoundedBox(c.pillBg, c.accent, 14f, dp, 1f)
        binding.tvScheduledSafetyBanner.setTextColor(c.accent)
        binding.tvScheduledEmpty.background = PezoThemeEngine.createRoundedBox(c.surfaceElevated, c.stroke, 14f, dp, 1f)
        binding.tvScheduledEmpty.setTextColor(c.textSecondary)
        binding.btnAddScheduledTask.backgroundTintList = ColorStateList.valueOf(c.primary)
        binding.btnAddScheduledTask.setTextColor(android.graphics.Color.WHITE)
    }

    private fun setupListeners() {
        binding.btnAddScheduledTask.setOnClickListener {
            showCreateTaskDialog()
        }
        binding.btnTemplateDailySummary.setOnClickListener {
            showCreateTaskDialog(
                prefillTitle = "ملخص يومي",
                prefillPrompt = "/تلخيص أهم ما تعلمناه وما أنجزناه في آخر جلساتنا باختصار.",
                prefillKind = "interval",
                prefillMinutes = 1440,
            )
        }
        binding.btnTemplateCheckRepo.setOnClickListener {
            showCreateTaskDialog(
                prefillTitle = "فحص مستودع GitHub",
                prefillPrompt = "/فحص آخر تحديثات مستودع mngx808/pezo وإصداراته.",
                prefillKind = "interval",
                prefillMinutes = 360,
            )
        }
    }

    private fun syncFromCoreIfRunning() {
        if (!PezoForegroundService.isRunning.value) return
        lifecycleScope.launch {
            runCatching { app.api.listScheduledTasks() }
                .onSuccess { remote ->
                    if (remote.isNotEmpty() && ScheduledTasksStore.list(this@ScheduledTasksActivity).isEmpty()) {
                        ScheduledTasksStore.saveAll(this@ScheduledTasksActivity, remote)
                        ScheduledTaskScheduler.syncAll(this@ScheduledTasksActivity)
                        renderTasks()
                    }
                }
        }
    }

    internal fun renderTasks() {
        val tasks = ScheduledTasksStore.list(this)
        val activeCount = tasks.count { it.enabled }
        val dp = resources.displayMetrics.density
        val c = themeColors

        binding.tvScheduledActiveCount.text = "$activeCount نشطة"
        binding.tvScheduledActiveCount.setTextColor(if (activeCount > 0) c.accent else c.textSecondary)
        binding.tvScheduledActiveCount.background = PezoThemeEngine.createRoundedBox(
            if (activeCount > 0) c.pillBg else c.surfaceElevated,
            if (activeCount > 0) c.accent else c.stroke,
            12f,
            dp,
            0.9f,
        )

        val container = binding.llScheduledTasksList
        container.removeAllViews()
        if (tasks.isEmpty()) {
            binding.tvScheduledEmpty.visibility = View.VISIBLE
            return
        }
        binding.tvScheduledEmpty.visibility = View.GONE

        for (task in tasks) {
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = PezoThemeEngine.createRoundedBox(c.surfaceElevated, if (task.enabled) c.accent else c.stroke, 14f, dp, 1f)
                val p = (12 * dp).toInt()
                setPadding(p, p, p, p)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = (10 * dp).toInt() }
            }

            val topRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val titleCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = (8 * dp).toInt()
                }
            }
            titleCol.addView(TextView(this).apply {
                text = task.title
                setTextColor(c.textPrimary)
                textSize = 14f
                setTypeface(null, android.graphics.Typeface.BOLD)
            })
            titleCol.addView(TextView(this).apply {
                text = formatScheduleLabel(task.scheduleKind, task.intervalMinutes)
                setTextColor(c.accent)
                textSize = 11f
            })

            val toggle = SwitchMaterial(this).apply {
                isChecked = task.enabled
                setOnCheckedChangeListener { _, checked ->
                    ScheduledTasksStore.setEnabled(this@ScheduledTasksActivity, task.id, checked)
                    ScheduledTaskScheduler.syncAll(this@ScheduledTasksActivity)
                    if (PezoForegroundService.isRunning.value) {
                        lifecycleScope.launch {
                            runCatching { app.api.toggleScheduledTask(task.id, checked) }
                        }
                    }
                    renderTasks()
                }
            }
            topRow.addView(titleCol)
            topRow.addView(toggle)

            val promptTv = TextView(this).apply {
                text = task.prompt
                setTextColor(c.textSecondary)
                textSize = 12f
                maxLines = 3
                setPadding(0, (6 * dp).toInt(), 0, (4 * dp).toInt())
            }

            card.addView(topRow)
            card.addView(promptTv)

            if (!task.lastRunAt.isNullOrBlank() || !task.lastResult.isNullOrBlank()) {
                card.addView(TextView(this).apply {
                    text = "آخر تنفيذ: ${task.lastRunAt.orEmpty()} — ${task.lastResult.orEmpty()}"
                    setTextColor(c.textMuted)
                    textSize = 10.5f
                    setPadding(0, 0, 0, (6 * dp).toInt())
                })
            }

            val actions = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
            }
            val btnRunNow = MaterialButton(this).apply {
                text = "تشغيل الآن"
                textSize = 11.5f
                setTextColor(c.accent)
                backgroundTintList = ColorStateList.valueOf(c.pillBg)
                insetTop = 0
                insetBottom = 0
                cornerRadius = (10 * dp).toInt()
                layoutParams = LinearLayout.LayoutParams(0, (36 * dp).toInt(), 1f).apply { marginEnd = (8 * dp).toInt() }
                setOnClickListener {
                    startActivity(
                        Intent(this@ScheduledTasksActivity, MainActivity::class.java)
                            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                            .putExtra(MainActivity.EXTRA_PREFILL_PROMPT, task.prompt),
                    )
                }
            }
            val btnDelete = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                text = "حذف"
                textSize = 11.5f
                insetTop = 0
                insetBottom = 0
                setTextColor(0xFFF87171.toInt())
                cornerRadius = (10 * dp).toInt()
                layoutParams = LinearLayout.LayoutParams(0, (36 * dp).toInt(), 1f)
                setOnClickListener {
                    ScheduledTasksStore.delete(this@ScheduledTasksActivity, task.id)
                    ScheduledTaskScheduler.cancelTask(this@ScheduledTasksActivity, task.id)
                    ScheduledTaskScheduler.syncAll(this@ScheduledTasksActivity)
                    if (PezoForegroundService.isRunning.value) {
                        lifecycleScope.launch {
                            runCatching { app.api.deleteScheduledTask(task.id) }
                        }
                    }
                    renderTasks()
                    Toast.makeText(this@ScheduledTasksActivity, "تم حذف المهمة", Toast.LENGTH_SHORT).show()
                }
            }
            actions.addView(btnRunNow)
            actions.addView(btnDelete)
            card.addView(actions)
            container.addView(card)
        }
    }

    private fun showCreateTaskDialog(
        prefillTitle: String = "",
        prefillPrompt: String = "",
        prefillKind: String = "interval",
        prefillMinutes: Long = 1440L,
    ) {
        val dp = resources.displayMetrics.density
        val c = themeColors
        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((18 * dp).toInt(), (12 * dp).toInt(), (18 * dp).toInt(), (4 * dp).toInt())
        }
        val etTitle = EditText(this).apply {
            hint = "عنوان المهمة (مثال: ملخص صباحي)"
            setText(prefillTitle)
            setTextColor(c.textPrimary)
            setHintTextColor(c.textMuted)
            textSize = 13.5f
        }
        val etPrompt = EditText(this).apply {
            hint = "التعليمات التي ينفذها بيزو"
            setText(prefillPrompt)
            setTextColor(c.textPrimary)
            setHintTextColor(c.textMuted)
            minLines = 2
            textSize = 13f
        }
        val etMinutes = EditText(this).apply {
            hint = "الفاصل بالدقائق (15 فأكثر، أو 1440 ليومي)"
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            setText(prefillMinutes.toString())
            setTextColor(c.textPrimary)
            setHintTextColor(c.textMuted)
            textSize = 13f
        }
        val swOnce = SwitchMaterial(this).apply {
            text = "تشغيل مرة واحدة فقط (بدلاً من متكررة)"
            isChecked = prefillKind == "once"
            setTextColor(c.textSecondary)
        }
        wrap.addView(etTitle)
        wrap.addView(etPrompt)
        wrap.addView(etMinutes)
        wrap.addView(swOnce)

        MaterialAlertDialogBuilder(this)
            .setTitle("إنشاء مهمة مجدولة")
            .setView(wrap)
            .setPositiveButton("حفظ وتفعيل") { _, _ ->
                val title = etTitle.text?.toString()?.trim().orEmpty()
                val prompt = etPrompt.text?.toString()?.trim().orEmpty()
                val minutes = etMinutes.text?.toString()?.trim()?.toLongOrNull()?.coerceAtLeast(15L) ?: 1440L
                val kind = if (swOnce.isChecked) "once" else "interval"
                if (title.isBlank() || prompt.isBlank()) {
                    Toast.makeText(this, "أدخل العنوان والتعليمات أولاً", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                val item = ScheduledTaskItem(
                    id = "sched_${UUID.randomUUID().toString().take(8)}",
                    title = title,
                    prompt = prompt,
                    scheduleKind = kind,
                    intervalMinutes = minutes,
                    enabled = true,
                )
                ScheduledTasksStore.upsert(this, item)
                ScheduledTaskScheduler.syncAll(this)
                if (PezoForegroundService.isRunning.value) {
                    lifecycleScope.launch {
                        runCatching { app.api.upsertScheduledTask(item) }
                    }
                }
                renderTasks()
                Toast.makeText(this, "تمت جدولة «$title» بنجاح", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    private fun formatScheduleLabel(kind: String, intervalMinutes: Long): String {
        if (kind.equals("once", ignoreCase = true)) {
            return "مرة واحدة بعد $intervalMinutes دقيقة"
        }
        return when {
            intervalMinutes >= 1440L && intervalMinutes % 1440L == 0L ->
                "متكررة كل ${intervalMinutes / 1440L} يوم"
            intervalMinutes >= 60L && intervalMinutes % 60L == 0L ->
                "متكررة كل ${intervalMinutes / 60L} ساعة"
            else -> "متكررة كل $intervalMinutes دقيقة"
        }
    }
}

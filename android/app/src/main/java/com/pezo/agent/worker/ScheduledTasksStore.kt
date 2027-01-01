package com.pezo.agent.worker

import android.content.Context
import com.pezo.agent.api.ScheduledTaskItem
import org.json.JSONArray
import org.json.JSONObject

/**
 * Local persistent store for user-controlled scheduled tasks.
 * When empty or all disabled, zero WorkManager jobs are allowed to run.
 */
object ScheduledTasksStore {
    private const val PREFS_NAME = "pezo_scheduled_tasks_v1"
    private const val KEY_TASKS_JSON = "tasks_json"

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun list(context: Context): List<ScheduledTaskItem> {
        val raw = prefs(context).getString(KEY_TASKS_JSON, "[]") ?: "[]"
        return runCatching {
            val arr = JSONArray(raw)
            val out = ArrayList<ScheduledTaskItem>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val id = o.optString("id", "").trim()
                if (id.isEmpty()) continue
                out.add(
                    ScheduledTaskItem(
                        id = id,
                        title = o.optString("title", id),
                        prompt = o.optString("prompt", ""),
                        scheduleKind = o.optString("schedule_kind", "interval"),
                        intervalMinutes = o.optLong("interval_minutes", 1440L).coerceAtLeast(15L),
                        enabled = o.optBoolean("enabled", false),
                        lastRunAt = o.optString("last_run_at", "").takeIf { it.isNotBlank() && it != "null" },
                        lastResult = o.optString("last_result", "").takeIf { it.isNotBlank() && it != "null" },
                        lastStatus = o.optString("last_status", "").takeIf { it.isNotBlank() && it != "null" },
                    ),
                )
            }
            out
        }.getOrDefault(emptyList())
    }

    fun saveAll(context: Context, items: List<ScheduledTaskItem>) {
        val arr = JSONArray()
        for (item in items) {
            arr.put(
                JSONObject()
                    .put("id", item.id)
                    .put("title", item.title)
                    .put("prompt", item.prompt)
                    .put("schedule_kind", item.scheduleKind)
                    .put("interval_minutes", item.intervalMinutes.coerceAtLeast(15L))
                    .put("enabled", item.enabled)
                    .put("last_run_at", item.lastRunAt ?: JSONObject.NULL)
                    .put("last_result", item.lastResult ?: JSONObject.NULL)
                    .put("last_status", item.lastStatus ?: JSONObject.NULL),
            )
        }
        prefs(context).edit().putString(KEY_TASKS_JSON, arr.toString()).apply()
    }

    fun upsert(context: Context, item: ScheduledTaskItem) {
        val current = list(context).toMutableList()
        val idx = current.indexOfFirst { it.id == item.id }
        if (idx >= 0) current[idx] = item else current.add(0, item)
        saveAll(context, current)
    }

    fun setEnabled(context: Context, taskId: String, enabled: Boolean): ScheduledTaskItem? {
        var updated: ScheduledTaskItem? = null
        val next = list(context).map { item ->
            if (item.id == taskId) {
                item.copy(enabled = enabled).also { updated = it }
            } else {
                item
            }
        }
        saveAll(context, next)
        return updated
    }

    fun delete(context: Context, taskId: String) {
        saveAll(context, list(context).filterNot { it.id == taskId })
    }

    fun recordRun(context: Context, taskId: String, summary: String, timestamp: String, status: String = "ok") {
        val next = list(context).map { item ->
            if (item.id == taskId) {
                item.copy(lastRunAt = timestamp, lastResult = summary, lastStatus = status)
            } else {
                item
            }
        }
        saveAll(context, next)
    }

    fun activeTasks(context: Context): List<ScheduledTaskItem> =
        list(context).filter { it.enabled }

    fun activeCount(context: Context): Int = activeTasks(context).size

    fun toJsonArrayString(context: Context): String =
        prefs(context).getString(KEY_TASKS_JSON, "[]") ?: "[]"

    fun replaceFromJsonArrayString(context: Context, json: String): Boolean {
        return runCatching {
            val arr = JSONArray(json)
            val parsed = ArrayList<ScheduledTaskItem>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val id = o.optString("id", "").trim()
                if (id.isEmpty()) continue
                parsed.add(
                    ScheduledTaskItem(
                        id = id,
                        title = o.optString("title", id),
                        prompt = o.optString("prompt", ""),
                        scheduleKind = o.optString("schedule_kind", "interval"),
                        intervalMinutes = o.optLong("interval_minutes", 1440L).coerceAtLeast(15L),
                        enabled = false, // Restored tasks default OFF so nothing wakes unexpectedly.
                        lastRunAt = o.optString("last_run_at", "").takeIf { it.isNotBlank() && it != "null" },
                        lastResult = o.optString("last_result", "").takeIf { it.isNotBlank() && it != "null" },
                        lastStatus = o.optString("last_status", "").takeIf { it.isNotBlank() && it != "null" },
                    ),
                )
            }
            saveAll(context, parsed)
            true
        }.getOrDefault(false)
    }
}

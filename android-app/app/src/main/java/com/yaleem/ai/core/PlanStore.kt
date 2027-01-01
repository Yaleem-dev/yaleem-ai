package com.yaleem.ai.core

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import com.yaleem.ai.receiver.PlanCheckReceiver
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * plans.json — the structured half of the proactive loop.
 *
 * Every plan carries topic, deadline, status and last_checked, exactly as the blueprint
 * specifies, in a small JSON file next to the SQLite database. The chat text of the plan
 * stays in SQLite; this file owns the schedule.
 *
 * Check-ins use `setAndAllowWhileIdle`, which needs no special permission but is inexact:
 * the phone may deliver it a few minutes after the deadline, and that is stated in the reply
 * rather than hidden. Reboot re-arms from [rearmAll] via BootReceiver.
 */
object PlanStore {

    private const val FILE = "plans.json"
    private const val DEFAULT_INTERVAL_MS = 24L * 60L * 60L * 1000L

    data class PlanCheck(
        val id: Long,
        val topic: String,
        val deadline: Long,
        val status: String,
        val lastChecked: Long
    )

    private fun file(context: Context) = File(context.applicationContext.filesDir, FILE)

    fun all(context: Context): List<PlanCheck> {
        val raw = runCatching { file(context).takeIf { it.exists() }?.readText().orEmpty() }.getOrDefault("")
        if (raw.isBlank()) return emptyList()
        return runCatching {
            val array = JSONArray(raw)
            (0 until array.length()).mapNotNull { index -> read(array.optJSONObject(index)) }
        }.getOrDefault(emptyList())
    }

    private fun read(json: JSONObject?): PlanCheck? {
        val o = json ?: return null
        val topic = o.optString("topic")
        if (topic.isBlank()) return null
        return PlanCheck(
            id = o.optLong("id"),
            topic = topic,
            deadline = o.optLong("deadline"),
            status = o.optString("status", "open"),
            lastChecked = o.optLong("last_checked")
        )
    }

    private fun write(context: Context, plans: List<PlanCheck>) {
        val array = JSONArray()
        plans.forEach { plan ->
            array.put(
                JSONObject()
                    .put("id", plan.id)
                    .put("topic", plan.topic)
                    .put("deadline", plan.deadline)
                    .put("status", plan.status)
                    .put("last_checked", plan.lastChecked)
            )
        }
        runCatching { file(context).writeText(array.toString()) }
    }

    /** Stores the plan and arms its first check-in. */
    fun put(context: Context, id: Long, topic: String, intervalMs: Long = DEFAULT_INTERVAL_MS): PlanCheck {
        val plan = PlanCheck(
            id = id,
            topic = topic.trim(),
            deadline = System.currentTimeMillis() + intervalMs,
            status = "open",
            lastChecked = 0L
        )
        write(context, all(context).filter { it.id != id } + plan)
        if (plan.topic.isNotBlank()) arm(context, plan)
        return plan
    }

    /** "Not yet" (or a finished check-in): remember when we last asked, arm the next one. */
    fun markChecked(context: Context, id: Long, nextInMs: Long = DEFAULT_INTERVAL_MS) {
        val plans = all(context)
        val plan = plans.firstOrNull { it.id == id } ?: return
        val now = System.currentTimeMillis()
        val updated = plan.copy(lastChecked = now, deadline = now + nextInMs)
        write(context, plans.filter { it.id != id } + updated)
        arm(context, updated)
    }

    /** Marks the plan done and cancels its alarm. */
    fun close(context: Context, id: Long) {
        val plans = all(context)
        val plan = plans.firstOrNull { it.id == id } ?: return
        write(context, plans.filter { it.id != id } + plan.copy(status = "done"))
        cancel(context, plan)
    }

    fun arm(context: Context, plan: PlanCheck) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        runCatching { am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, plan.deadline, pendingIntent(context, plan)) }
    }

    fun cancel(context: Context, plan: PlanCheck) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        runCatching { am.cancel(pendingIntent(context, plan)) }
    }

    /** AlarmManager entries do not survive a reboot — BootReceiver calls this. */
    fun rearmAll(context: Context) {
        val now = System.currentTimeMillis()
        all(context)
            .filter { it.status == "open" && it.topic.isNotBlank() }
            .forEach { plan ->
                val at = if (plan.deadline <= now) now + SOON_MS else plan.deadline
                arm(context, plan.copy(deadline = at))
            }
    }

    private fun pendingIntent(context: Context, plan: PlanCheck): PendingIntent {
        val intent = Intent(context, PlanCheckReceiver::class.java).apply {
            action = PlanCheckReceiver.ACTION_CHECK
            putExtra(PlanCheckReceiver.EXTRA_TOPIC, plan.topic)
            putExtra(PlanCheckReceiver.EXTRA_ID, plan.id)
        }
        return PendingIntent.getBroadcast(
            context,
            plan.id.toInt() and REQUEST_CODE_MASK,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private const val SOON_MS = 60_000L
    private const val REQUEST_CODE_MASK = 0xFFFF
}

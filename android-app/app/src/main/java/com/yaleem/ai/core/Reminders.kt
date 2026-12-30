package com.yaleem.ai.core

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import com.yaleem.ai.data.MemoryDb
import com.yaleem.ai.receiver.ReminderReceiver

/**
 * Timers and alarms, on-device only. No server, no wake-word, no network:
 * AlarmManager + a broadcast receiver + a notification.
 */
object Reminders {

    fun arm(context: Context, id: Long, at: Long, title: String, subtitle: String) {
        val app = context.applicationContext
        val intent = Intent(app, ReminderReceiver::class.java).apply {
            putExtra(ReminderReceiver.EXTRA_ID, id)
            putExtra(ReminderReceiver.EXTRA_TITLE, title)
            putExtra(ReminderReceiver.EXTRA_SUBTITLE, subtitle)
        }
        val pending = PendingIntent.getBroadcast(
            app,
            id.toInt(),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val am = app.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val exact = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || am.canScheduleExactAlarms()
        if (exact) {
            am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pending)
        } else {
            // No SCHEDULE_EXACT_ALARM grant — still fires, just inside the doze window.
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pending)
        }
    }

    /** Called from BOOT_COMPLETED: AlarmManager forgets everything across a restart. */
    fun rearmAll(context: Context) {
        val db = MemoryDb.get(context)
        db.pendingReminders().forEach { arm(context, it.id, it.at, it.title, it.subtitle) }
    }
}

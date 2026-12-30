package com.yaleem.ai.receiver

import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import com.yaleem.ai.R
import com.yaleem.ai.core.YaleemNotifier
import com.yaleem.ai.data.MemoryDb

/**
 * Fires when a timer or alarm set from chat goes off. Posts a heads-up notification and
 * marks the row fired so it does not come back on the next reboot.
 */
class ReminderReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.getLongExtra(EXTRA_ID, -1L)
        val title = intent.getStringExtra(EXTRA_TITLE) ?: "Yaleem reminder"
        val subtitle = intent.getStringExtra(EXTRA_SUBTITLE).orEmpty()

        YaleemNotifier.ensureChannels(context)
        val notification = NotificationCompat.Builder(context, YaleemNotifier.CHANNEL_INBOUND)
            .setSmallIcon(R.drawable.ic_stat_yaleem)
            .setContentTitle(title)
            .setContentText(subtitle.ifBlank { "It's time." })
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .build()

        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIFICATION_BASE + (id.toInt() and 0xFFF), notification)

        if (id > 0) {
            runCatching { MemoryDb.get(context).markReminderFired(id) }
        }
    }

    companion object {
        const val EXTRA_ID = "reminder_id"
        const val EXTRA_TITLE = "reminder_title"
        const val EXTRA_SUBTITLE = "reminder_subtitle"
        private const val NOTIFICATION_BASE = 4000
    }
}

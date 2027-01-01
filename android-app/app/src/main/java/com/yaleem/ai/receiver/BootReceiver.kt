package com.yaleem.ai.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.yaleem.ai.core.PlanStore
import com.yaleem.ai.core.Reminders
import com.yaleem.ai.core.YaleemNotifier

/**
 * After a reboot nothing is listening and every AlarmManager entry is gone.
 *
 * This receiver does the two things that are safe to do without asking: re-arm the
 * timers the user already set, and post a notification that says "Tap to wake Yaleem's
 * ears" — the microphone is only opened when the user taps it.
 */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED &&
            action != Intent.ACTION_LOCKED_BOOT_COMPLETED &&
            action != "android.intent.action.QUICKBOOT_POWERON"
        ) {
            return
        }

        val app = context.applicationContext
        runCatching { Reminders.rearmAll(app) }
        // Plan check-ins are AlarmManager entries too — they do not survive a reboot.
        runCatching { PlanStore.rearmAll(app) }
        YaleemNotifier.postWakePrompt(app)
    }
}

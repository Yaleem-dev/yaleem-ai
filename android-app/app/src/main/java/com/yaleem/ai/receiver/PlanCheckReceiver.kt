package com.yaleem.ai.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.yaleem.ai.core.PlanStore
import com.yaleem.ai.core.QuizMode
import com.yaleem.ai.core.YaleemNotifier

/**
 * The proactive check-in, end to end.
 *
 *  1. [ACTION_CHECK] fires from AlarmManager: post "Boss, have you covered [topic] yet?"
 *     with a Yes and a Not-yet button.
 *  2. Yes  → QUIZ_MODE is armed; the chat picks the topic up and starts asking.
 *     Not yet → [PlanStore.markChecked] pushes the next check-in a day out.
 *
 * The notification buttons are the whole interaction — no app window is forced open.
 */
class PlanCheckReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext
        val topic = intent.getStringExtra(EXTRA_TOPIC).orEmpty()
        val id = intent.getLongExtra(EXTRA_ID, 0L)

        when (intent.action) {
            ACTION_CHECK -> {
                if (topic.isBlank()) return
                YaleemNotifier.postPlanCheck(app, id, topic)
            }

            ACTION_YES -> {
                if (topic.isBlank()) return
                QuizMode.markPending(app, topic)
                YaleemNotifier.postResult(
                    app,
                    "Quiz mode armed for \"$topic\". Open Yaleem and I'll ask you two questions."
                )
            }

            ACTION_NOT_YET -> {
                if (id == 0L) return
                PlanStore.markChecked(app, id)
            }
        }
    }

    companion object {
        const val ACTION_CHECK = "com.yaleem.ai.action.PLAN_CHECK"
        const val ACTION_YES = "com.yaleem.ai.action.PLAN_YES"
        const val ACTION_NOT_YET = "com.yaleem.ai.action.PLAN_NOT_YET"
        const val EXTRA_TOPIC = "topic"
        const val EXTRA_ID = "plan_id"
    }
}

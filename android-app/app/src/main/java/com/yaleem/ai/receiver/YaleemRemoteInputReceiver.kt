package com.yaleem.ai.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.RemoteInput
import com.yaleem.ai.core.CommandRouter
import com.yaleem.ai.core.YaleemNotifier
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Handles the notification shortcut: long-press the Yaleem card → Reply →
 * ".yaleem flash". The typed text arrives through RemoteInput, the leading ".yaleem"
 * marker is stripped, and the command runs through the same router as the in-app chat.
 */
class YaleemRemoteInputReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != YaleemNotifier.ACTION_REPLY) return

        val results = RemoteInput.getResultsFromIntent(intent) ?: return
        val raw = results.getCharSequence(YaleemNotifier.KEY_REPLY_TEXT)?.toString()?.trim().orEmpty()
        if (raw.isEmpty()) return

        val prompt = stripMarker(raw)
        if (prompt.isEmpty()) return

        // onReceive has ~10s; the work is short but it must not block the main thread.
        val pending = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                val router = CommandRouter(context.applicationContext)
                val outcome = router.execute(prompt)
                YaleemNotifier.postResult(context.applicationContext, outcome.text)
            } finally {
                pending.finish()
            }
        }
    }

    /** ".yaleem flash" → "flash"; "/flash" → "flash"; "flash" → "flash". */
    private fun stripMarker(input: String): String {
        val trimmed = input.trim()
        return when {
            trimmed.startsWith(".yaleem ", ignoreCase = true) -> trimmed.substring(".yaleem ".length).trim()
            trimmed.equals(".yaleem", ignoreCase = true) -> ""
            trimmed.startsWith(".yaleem", ignoreCase = true) -> trimmed.substring(".yaleem".length).trim()
            else -> trimmed
        }
    }
}

package com.yaleem.ai.service

import android.app.Notification
import android.app.RemoteInput
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import com.yaleem.ai.core.CommandRouter
import com.yaleem.ai.core.PrivacyBlocklist
import com.yaleem.ai.core.Shortcut
import com.yaleem.ai.core.YaleemNotifier
import com.yaleem.ai.data.MemoryDb
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * The inbox half of Yaleem's senses.
 *
 * Three jobs, all local:
 *
 *  1. Remember — allowlisted messengers (WhatsApp, Telegram, X, Instagram, LinkedIn, Gmail,
 *     SMS) are written into the SQLite `inbound` table so the chat can recall them.
 *  2. Answer in place — a notification whose text starts with `.yaleem <command>` is run
 *     through the same [CommandRouter] the chat box uses, and the reply is pushed back into
 *     the conversation through the notification's own RemoteInput action.
 *  3. Count — more than [UNREAD_ALERT_THRESHOLD] unreplied direct messages fires a
 *     call-style alert so a busy thread can't slip by.
 *
 * Nothing leaves the phone, and the privacy boundary is the shared [PrivacyBlocklist]:
 * banking, wallet, crypto and password apps are never read, and any text that looks like a
 * one-time code, card number or balance is dropped before it reaches the database.
 */
class YaleemNotificationService : NotificationListenerService() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val posted = sbn ?: return
        val pkg = posted.packageName ?: return
        if (pkg == packageName) return
        if (!isMonitored(pkg)) return
        if (PrivacyBlocklist.isBlockedPackage(pkg)) return

        val notification = posted.notification ?: return
        val extras = notification.extras
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        val text = (extras.getCharSequence(Notification.EXTRA_BIG_TEXT)
            ?: extras.getCharSequence(Notification.EXTRA_TEXT))?.toString()?.trim().orEmpty()

        if (text.isEmpty()) return
        if (PrivacyBlocklist.isSensitiveText("$title $text")) return

        // ".yaleem <command>" typed into a chat: run it, answer inside the same thread.
        val command = Shortcut.strip(text)
        if (command != null) {
            runShortcut(posted, pkg, command)
            return
        }

        runCatching {
            MemoryDb.get(this).addInbound(appLabel(pkg), title, text.take(MAX_TEXT))
        }.onFailure { Log.w(TAG, "could not store notification from $pkg", it) }

        trackUnread(pkg, title, text)
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        val gone = sbn ?: return
        val pkg = gone.packageName ?: return
        if (!isMonitored(pkg)) return
        val extras = gone.notification?.extras ?: return
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        // Reading or dismissing the thread counts as "caught up".
        setUnread(conversationKey(pkg, title), 0)
    }

    // ------------------------------------------------------------------ shortcut

    /** Runs ".yaleem <command>" and replies through the notification's RemoteInput. */
    private fun runShortcut(posted: StatusBarNotification, pkg: String, command: String) {
        scope.launch {
            val reply = try {
                CommandRouter(applicationContext).execute(command).text.trim()
            } catch (e: Exception) {
                Log.w(TAG, "shortcut failed", e)
                "That failed: ${e.message ?: e::class.java.simpleName}"
            }.ifEmpty { "I couldn't run that." }

            val replied = replyInPlace(posted, reply)
            if (!replied) YaleemNotifier.postResult(applicationContext, reply)
            runCatching {
                MemoryDb.get(applicationContext).addInbound(appLabel(pkg), "shortcut", reply.take(MAX_TEXT))
            }
        }
    }

    /**
     * Pushes [reply] back into the conversation using whatever RemoteInput the notification
     * exposes. False when the app offers no reply action — the caller then posts Yaleem's
     * own notification so the answer is never lost.
     */
    private fun replyInPlace(posted: StatusBarNotification, reply: String): Boolean {
        val actions = posted.notification?.actions ?: return false
        for (action in actions) {
            val inputs = action.remoteInputs ?: continue
            val input = inputs.firstOrNull() ?: continue
            val intent = Intent()
            val results = Bundle().apply { putCharSequence(input.resultKey, reply) }
            return try {
                RemoteInput.addResultsToIntent(arrayOf(input), intent, results)
                action.actionIntent.send(this, 0, intent)
                true
            } catch (e: Exception) {
                Log.w(TAG, "in-place reply refused by ${posted.packageName}", e)
                false
            }
        }
        return false
    }

    // -------------------------------------------------------------------- unread

    private fun conversationKey(pkg: String, title: String): String =
        "$pkg|${title.lowercase().ifBlank { "-" }}"

    private fun setUnread(key: String, value: Int) {
        runCatching {
            unreadPrefs().edit().putInt(key, value).apply()
        }
    }

    private fun unreadPrefs() = applicationContext
        .getSharedPreferences(PREFS_UNREAD, Context.MODE_PRIVATE)

    private fun trackUnread(pkg: String, title: String, text: String) {
        if (!countsAsDm(pkg)) return
        val key = conversationKey(pkg, title)
        val next = unreadPrefs().getInt(key, 0) + 1
        setUnread(key, next)
        if (next > UNREAD_ALERT_THRESHOLD) {
            // Alert once per burst, then start counting again.
            setUnread(key, 0)
            YaleemNotifier.postUnreadAlert(applicationContext, appLabel(pkg), next, text.take(120))
        }
    }

    // ------------------------------------------------------------- allow / block

    private fun isMonitored(pkg: String): Boolean = MONITORED_PACKAGES[pkg] != null

    private fun countsAsDm(pkg: String): Boolean = DM_PACKAGES.contains(pkg)

    private fun appLabel(pkg: String): String = MONITORED_PACKAGES[pkg] ?: pkg

    companion object {
        private const val TAG = "YaleemNotify"
        private const val MAX_TEXT = 500
        private const val PREFS_UNREAD = "yaleem_unread"

        /** More than this many unreplied messages on one thread → call-style alert. */
        const val UNREAD_ALERT_THRESHOLD = 5

        /** Apps Yaleem reads. Add a package→label pair here to widen the net. */
        private val MONITORED_PACKAGES: Map<String, String> = mapOf(
            "com.whatsapp" to "WhatsApp",
            "com.whatsapp.w4b" to "WhatsApp Business",
            "org.telegram.messenger" to "Telegram",
            "org.telegram.messenger.web" to "Telegram X",
            "com.twitter.android" to "X",
            "com.instagram.android" to "Instagram",
            "com.linkedin.android" to "LinkedIn",
            "com.google.android.gm" to "Gmail",
            "com.google.android.apps.messaging" to "SMS",
            "com.android.mms" to "SMS",
            "com.samsung.android.messaging" to "SMS"
        )

        /** Only direct-message apps count toward the >5 unread alert (not Gmail). */
        private val DM_PACKAGES: Set<String> = setOf(
            "com.whatsapp", "com.whatsapp.w4b", "org.telegram.messenger",
            "org.telegram.messenger.web", "com.twitter.android", "com.instagram.android",
            "com.linkedin.android", "com.google.android.apps.messaging", "com.android.mms",
            "com.samsung.android.messaging"
        )

        /** Kept for callers that only need to know whether a package is refused. */
        fun isBlocked(pkg: String): Boolean = PrivacyBlocklist.isBlockedPackage(pkg)
    }
}

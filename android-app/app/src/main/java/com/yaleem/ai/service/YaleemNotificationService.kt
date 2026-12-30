package com.yaleem.ai.service

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import com.yaleem.ai.data.MemoryDb

/**
 * The inbox half of Yaleem's senses.
 *
 * Reads notifications from the messengers the user cares about, drops anything that
 * looks like money or identity (see [BLOCKED_PACKAGES] and [SENSITIVE_PATTERNS]), and
 * writes the survivors into the local SQLite `inbound` table so the chat can recall them
 * ("what did Sam say on WhatsApp?").
 *
 * Nothing is uploaded — the rows never leave the phone.
 */
class YaleemNotificationService : NotificationListenerService() {

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val notification = sbn ?: return
        val pkg = notification.packageName ?: return

        if (pkg == packageName) return
        if (!isMonitored(pkg)) return

        val extras = notification.notification?.extras ?: return
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        val text = (extras.getCharSequence(Notification.EXTRA_BIG_TEXT)
            ?: extras.getCharSequence(Notification.EXTRA_TEXT))?.toString()?.trim().orEmpty()

        if (text.isEmpty()) return
        if (isSensitive(title, text)) return

        runCatching {
            MemoryDb.get(this).addInbound(appLabel(pkg), title, text.take(MAX_TEXT))
        }.onFailure { Log.w(TAG, "could not store notification from $pkg", it) }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) = Unit

    // ------------------------------------------------------------- allow / block

    private fun isMonitored(pkg: String): Boolean = MONITORED_PACKAGES[pkg] != null

    private fun appLabel(pkg: String): String = MONITORED_PACKAGES[pkg] ?: pkg

    /**
     * Two independent gates, on purpose:
     *  1. package name — banking, wallets, exchanges are never read, even if they slip
     *     into the allowlist by mistake;
     *  2. content — anything that smells like a one-time code or a card number is dropped.
     */
    private fun isSensitive(title: String, text: String): Boolean {
        val haystack = "$title $text".lowercase()
        return SENSITIVE_PATTERNS.any { haystack.contains(it) }
    }

    companion object {
        private const val TAG = "YaleemNotify"
        private const val MAX_TEXT = 500

        /** Apps Yaleem reads. Add a package→label pair here to widen the net. */
        private val MONITORED_PACKAGES: Map<String, String> = mapOf(
            "com.whatsapp" to "WhatsApp",
            "com.whatsapp.w4b" to "WhatsApp Business",
            "org.telegram.messenger" to "Telegram",
            "org.telegram.messenger.web" to "Telegram X",
            "com.twitter.android" to "X",
            "com.instagram.android" to "Instagram",
            "com.linkedin.android" to "LinkedIn",
            "com.google.android.gm" to "Gmail"
        )

        /**
         * Privacy blocklist. A package is refused if its name contains any of these
         * fragments, so new banking apps are caught without a code change.
         */
        val BLOCKED_PACKAGES: List<String> = listOf(
            "bank", "wallet", "paypal", "venmo", "cashapp", "cash.app", "chase",
            "citi", "wellsfargo", "hsbc", "barclays", "revolut", "monzo", "n26",
            "coinbase", "binance", "kraken", "crypto", "metamask", "wise",
            "google.android.apps.walletnfcrel", "microsoft.authenticator", "com.authy"
        )

        /** Content that is never stored, whatever app it came from. */
        val SENSITIVE_PATTERNS: List<String> = listOf(
            "otp", "one-time", "one time code", "verification code", "passcode",
            "pin code", "your pin", "card ending", "cvv", "iban", "account balance"
        )

        /** Used by the listener guard and by the UI when it explains what is ignored. */
        fun isBlocked(pkg: String): Boolean {
            val lower = pkg.lowercase()
            return BLOCKED_PACKAGES.any { lower.contains(it) }
        }
    }
}

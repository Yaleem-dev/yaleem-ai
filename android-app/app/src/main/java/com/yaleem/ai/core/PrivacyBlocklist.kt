package com.yaleem.ai.core

/**
 * The privacy boundary, in one place, so every sensor uses the same list.
 *
 * Two independent gates: the package a screen or notification came from, and the words
 * inside it. Banking, wallet, crypto and password-manager packages are refused outright
 * (matched as fragments, so a new bank app is caught without a code change), and anything
 * that reads like a one-time code, card number or balance is dropped whatever app sent it.
 *
 * Pure Kotlin on purpose — no Android imports — so the rules are unit-tested on the JVM.
 */
object PrivacyBlocklist {

    /** A package is refused when its name contains any of these fragments. */
    val BLOCKED_PACKAGE_FRAGMENTS: List<String> = listOf(
        "bank", "wallet", "paypal", "venmo", "cashapp", "cash.app", "chase", "citi",
        "wellsfargo", "hsbc", "barclays", "revolut", "monzo", "n26", "coinbase", "binance",
        "kraken", "crypto", "metamask", "wise", "walletnfcrel", "authenticator", "authy",
        "password", "keepass", "lastpass", "bitwarden", "dashlane"
    )

    /** Text that is never stored, never spoken and never sent to a model. */
    val SENSITIVE_PATTERNS: List<String> = listOf(
        "otp", "one-time", "one time code", "verification code", "passcode", "pin code",
        "your pin", "card ending", "cvv", "iban", "account balance", "ifsc", "sort code"
    )

    fun isBlockedPackage(pkg: String): Boolean {
        val lower = pkg.lowercase()
        if (lower.isEmpty()) return false
        return BLOCKED_PACKAGE_FRAGMENTS.any { fragment -> lower.contains(fragment) }
    }

    fun isSensitiveText(text: String): Boolean {
        val haystack = text.lowercase()
        if (haystack.isEmpty()) return false
        return SENSITIVE_PATTERNS.any { pattern -> haystack.contains(pattern) }
    }
}

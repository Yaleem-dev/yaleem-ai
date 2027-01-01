package com.yaleem.ai.core

/**
 * The `.yaleem <prompt>` shortcut.
 *
 * The same marker works everywhere the user can type at Yaleem without opening it: a
 * RemoteInput reply on Yaleem's own notification, a message typed into a chat that the
 * notification listener then reads, or the chat box itself.
 *
 * [strip] returns the command with the marker removed, or null when there is no marker —
 * that null is what stops ordinary text ("yaleem is a nice name") being treated as a
 * command. Pure Kotlin, so the marker rules are unit-tested.
 */
object Shortcut {

    /** Longest / most specific first, so ".yaleem " wins over "yaleem ". */
    private val MARKERS: List<String> = listOf(
        ".yaleem ", ".yaleem:", "/yaleem ", "/yaleem:", "@yaleem ", "yaleem:", "yaleem,", "yaleem "
    )

    fun strip(text: String): String? {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return null
        val lower = trimmed.lowercase()
        for (marker in MARKERS) {
            if (lower.startsWith(marker)) {
                val rest = trimmed.substring(marker.length).trim()
                return rest.ifEmpty { null }
            }
        }
        return null
    }

    fun has(text: String): Boolean = strip(text) != null
}

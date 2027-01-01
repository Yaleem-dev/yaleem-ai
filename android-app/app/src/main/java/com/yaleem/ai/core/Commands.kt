package com.yaleem.ai.core

/**
 * The command table. `requiresNetwork` is part of the contract with the user:
 *
 *  - false → the command is answered on-device in ~0ms, in airplane mode, with the
 *            radio off. Nothing here ever touches a socket.
 *  - true  → the router refuses to run it while the phone is offline and instead
 *            offers the "turn on mobile data" prompt.
 */
data class CommandSpec(
    val name: String,
    val requiresNetwork: Boolean,
    val usage: String
)

object Commands {
    val FLASH = CommandSpec("flash", requiresNetwork = false, usage = "/flash")
    val VOLUME = CommandSpec("volume", requiresNetwork = false, usage = "/volume up · down · mute · <0-100>")
    val BATTERY = CommandSpec("battery", requiresNetwork = false, usage = "/battery")
    val OPEN = CommandSpec("open", requiresNetwork = false, usage = "/open <app name>")
    val TIMER = CommandSpec("timer", requiresNetwork = false, usage = "/timer 20 · 5m · 30s [label]")
    val ALARM = CommandSpec("alarm", requiresNetwork = false, usage = "/alarm HH:MM <label>")
    val NOTE = CommandSpec("note", requiresNetwork = false, usage = "/note <text>")
    val NOTES = CommandSpec("notes", requiresNetwork = false, usage = "/notes [query]")
    val PLAN = CommandSpec("plan", requiresNetwork = false, usage = "/plan <text>  (also /plan add <text>)")
    val PLANS = CommandSpec("plans", requiresNetwork = false, usage = "/plans")
    val UI = CommandSpec("ui", requiresNetwork = false, usage = "/ui home · back · recents · settings")
    val SCREEN = CommandSpec("screen", requiresNetwork = false, usage = "/screen")
    val HELP = CommandSpec("help", requiresNetwork = false, usage = "/help")
    val AI = CommandSpec("ai", requiresNetwork = true, usage = "/ai <prompt>")
    val HUB = CommandSpec("hub", requiresNetwork = true, usage = "/hub <text>")

    val ALL: List<CommandSpec> = listOf(
        FLASH, VOLUME, BATTERY, OPEN, TIMER, ALARM,
        NOTE, NOTES, PLAN, PLANS, UI, SCREEN, HELP, AI, HUB
    )

    /** Words people actually type instead of the canonical command name. */
    val ALIASES: Map<String, String> = mapOf(
        "torch" to "flash",
        "flashlight" to "flash",
        "vol" to "volume",
        "launch" to "open",
        "apps" to "open",
        "remind" to "timer",
        "reminder" to "timer",
        "alarms" to "alarm",
        "memo" to "note",
        "search" to "notes",
        "screenshot" to "screen",
        "ask" to "ai",
        "gpt" to "ai"
    )

    fun canonical(token: String): String = ALIASES[token] ?: token

    fun byName(name: String): CommandSpec? = ALL.firstOrNull { it.name == name }
}

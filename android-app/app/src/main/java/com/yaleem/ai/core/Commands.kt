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
    // ---------------------------------------------------------------- on-device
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
    val UI = CommandSpec("ui", requiresNetwork = false, usage = "/ui home · back · recents · quick")
    val SCREEN = CommandSpec("screen", requiresNetwork = false, usage = "/screen  (saved to Gallery, no upload)")
    val DATA = CommandSpec("data", requiresNetwork = false, usage = "/data  (turn mobile data on)")
    val CALENDAR = CommandSpec("calendar", requiresNetwork = false, usage = "/calendar  (today's events)")
    val EVENT = CommandSpec("event", requiresNetwork = false, usage = "/event <title> <time>")
    val RECORD = CommandSpec("record", requiresNetwork = false, usage = "/record  (record a voice note)")
    val HELP = CommandSpec("help", requiresNetwork = false, usage = "/help")

    // ------------------------------------------------------------ needs a socket
    val AI = CommandSpec("ai", requiresNetwork = true, usage = "/ai <prompt>")
    val HUB = CommandSpec("hub", requiresNetwork = true, usage = "/hub  (WhatsApp hub status)")
    val VISION = CommandSpec("vision", requiresNetwork = true, usage = "/vision <question about the screen>")
    val NEWS = CommandSpec("news", requiresNetwork = true, usage = "/news [topic]")
    val QUIZ = CommandSpec("quiz", requiresNetwork = true, usage = "/quiz <topic>")

    val ALL: List<CommandSpec> = listOf(
        FLASH, VOLUME, BATTERY, OPEN, TIMER, ALARM,
        NOTE, NOTES, PLAN, PLANS, UI, SCREEN, DATA, CALENDAR, EVENT, RECORD, HELP,
        AI, HUB, VISION, NEWS, QUIZ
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
        "gpt" to "ai",
        "look" to "vision",
        "screenvision" to "vision",
        "headlines" to "news",
        "mobile" to "data",
        "mobiledata" to "data",
        "internet" to "data",
        "testme" to "quiz",
        "quizmode" to "quiz",
        "agenda" to "calendar",
        "schedule" to "calendar",
        "events" to "calendar",
        "voicenote" to "record",
        "voicememo" to "record"
    )

    fun canonical(token: String): String = ALIASES[token] ?: token

    fun byName(name: String): CommandSpec? = ALL.firstOrNull { it.name == name }
}

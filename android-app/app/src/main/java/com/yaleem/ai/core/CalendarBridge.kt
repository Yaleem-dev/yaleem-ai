package com.yaleem.ai.core

import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.provider.CalendarContract
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

/**
 * Calendar, the honest way (B8).
 *
 * Reads and writes the phone's own calendar through CalendarContract — no OAuth client, no
 * network, works offline with whatever account the user already has on the device. A Google
 * Calendar REST sync is deliberately *not* faked here: without an OAuth client id and the
 * Calendar API enabled in the user's own Cloud project there is nothing to talk to, so the
 * local contract is the wired path and the sync is documented as a TODO with the exact step.
 *
 * Every refusal is a sentence the user can act on: no permission, no calendar account, or
 * the device's own error text.
 */
object CalendarBridge {

    /** "what's on my calendar today" → the events, or an honest sentence. */
    fun today(context: Context): String {
        val resolver = context.contentResolver
        if (!hasPermission(context)) {
            return "Calendar permission is off — grant it in Yaleem (Calendar) and ask again."
        }
        val (start, end) = todayRange()
        return read(resolver, start, end)
    }

    /** "add event Gym 18:30" → inserts into the primary calendar. */
    fun addEvent(context: Context, title: String, whenText: String): String {
        if (title.isBlank()) return "What's the event called? Try: add event Gym at 18:30"
        if (!hasPermission(context)) {
            return "Calendar permission is off — grant it in Yaleem (Calendar) and try again."
        }
        val resolver = context.contentResolver
        val calendarId = primaryCalendarId(resolver)
            ?: return "No calendar account on this phone — add one in the Calendar app first."

        val start = parseWhen(whenText)
            ?: return "I couldn't read the time \"$whenText\". Try 18:30, 6:30pm, or \"tomorrow 9am\"."
        val end = start + DEFAULT_EVENT_MS

        val values = ContentValues().apply {
            put(CalendarContract.Events.DTSTART, start)
            put(CalendarContract.Events.DTEND, end)
            put(CalendarContract.Events.TITLE, title.trim())
            put(CalendarContract.Events.CALENDAR_ID, calendarId)
            put(CalendarContract.Events.EVENT_TIMEZONE, TimeZone.getDefault().id)
        }
        return try {
            val uri = resolver.insert(CalendarContract.Events.CONTENT_URI, values)
            val id = uri?.let { ContentUris.parseId(it) } ?: -1L
            if (id <= 0) "Could not create the event — the calendar app refused the insert."
            else "Event saved: $title at ${stamp(start)}."
        } catch (e: Exception) {
            "Could not create the event: ${e.message ?: e::class.java.simpleName}"
        }
    }

    /** "add event Gym 18:30" → separates the time from the title and inserts the event. */
    fun addEventFromPhrase(context: Context, phrase: String): String {
        val timeRegex = Regex(
            "(?i)\\b(?:at\\s+)?(tomorrow\\s+)?(\\d{1,2}[:.]\\d{2}\\s*(?:am|pm)?|\\d{1,2}\\s*(?:am|pm))"
        )
        val match = timeRegex.find(phrase)
        val whenText = match?.value?.trim().orEmpty()
        val title = if (match != null) phrase.removeRange(match.range).trim().trim(',', '-', ':') else phrase.trim()
        return addEvent(context, title.ifBlank { phrase }, whenText)
    }

    // ------------------------------------------------------------------ internals

    private fun hasPermission(context: Context): Boolean {
        val granted = context.checkSelfPermission(android.Manifest.permission.READ_CALENDAR) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        return granted
    }

    private fun read(resolver: ContentResolver, start: Long, end: Long): String {
        val projection = arrayOf(
            CalendarContract.Events.TITLE,
            CalendarContract.Events.DTSTART
        )
        val selection = "${CalendarContract.Events.DTSTART} >= ? AND ${CalendarContract.Events.DTSTART} <= ?"
        val args = arrayOf(start.toString(), end.toString())
        val events = mutableListOf<String>()
        runCatching {
            resolver.query(
                CalendarContract.Events.CONTENT_URI,
                projection,
                selection,
                args,
                "${CalendarContract.Events.DTSTART} ASC"
            )?.use { cursor ->
                while (cursor.moveToNext() && events.size < MAX_EVENTS) {
                    val title = cursor.getString(0) ?: "(no title)"
                    val at = cursor.getLong(1)
                    events.add("• ${stamp(at)} — $title")
                }
            }
        }.onFailure { return "Could not read the calendar: ${it.message ?: it::class.java.simpleName}" }

        if (events.isEmpty()) return "Nothing on your calendar today."
        return "Today:\n" + events.joinToString("\n")
    }

    private fun primaryCalendarId(resolver: ContentResolver): Long? {
        val projection = arrayOf(
            CalendarContract.Calendars._ID,
            CalendarContract.Calendars.IS_PRIMARY
        )
        return runCatching {
            resolver.query(
                CalendarContract.Calendars.CONTENT_URI,
                projection,
                null,
                null,
                null
            )?.use { cursor ->
                var firstId: Long? = null
                while (cursor.moveToNext()) {
                    val id = cursor.getLong(0)
                    if (firstId == null) firstId = id
                    if (cursor.getInt(1) == 1) return@use id
                }
                firstId
            }
        }.getOrNull()
    }

    private fun todayRange(): Pair<Long, Long> {
        val cal = Calendar.getInstance()
        cal.set(Calendar.HOUR_OF_DAY, 0)
        cal.set(Calendar.MINUTE, 0)
        cal.set(Calendar.SECOND, 0)
        cal.set(Calendar.MILLISECOND, 0)
        val start = cal.timeInMillis
        cal.add(Calendar.DAY_OF_YEAR, 1)
        return start to cal.timeInMillis
    }

    /**
     * Parses the time expressions people actually say. Returns epoch-ms or null.
     * Pure date arithmetic — no Android — so the shapes are unit-tested.
     */
    fun parseWhen(whenText: String): Long? {
        val text = whenText.trim().lowercase(Locale.US)
        if (text.isEmpty()) return null

        val clock = Regex("(\\d{1,2})[:.](\\d{2})\\s*(am|pm)?").find(text)
        val hourOnly = Regex("(\\d{1,2})\\s*(am|pm)").find(text)

        var hour = 9
        var minute = 0
        var found = false
        if (clock != null) {
            hour = clock.groupValues[1].toIntOrNull() ?: return null
            minute = clock.groupValues[2].toIntOrNull() ?: 0
            val suffix = clock.groupValues[3]
            found = true
            if (suffix == "pm" && hour < 12) hour += 12
            if (suffix == "am" && hour == 12) hour = 0
        } else if (hourOnly != null) {
            hour = hourOnly.groupValues[1].toIntOrNull() ?: return null
            val suffix = hourOnly.groupValues[2]
            found = true
            if (suffix == "pm" && hour < 12) hour += 12
            if (suffix == "am" && hour == 12) hour = 0
        }
        if (!found) return null
        if (hour !in 0..23 || minute !in 0..59) return null

        val cal = Calendar.getInstance()
        if (text.contains("tomorrow")) cal.add(Calendar.DAY_OF_YEAR, 1)
        cal.set(Calendar.HOUR_OF_DAY, hour)
        cal.set(Calendar.MINUTE, minute)
        cal.set(Calendar.SECOND, 0)
        cal.set(Calendar.MILLISECOND, 0)
        if (text.contains("tomorrow").not() && text.contains("today").not() && cal.timeInMillis < System.currentTimeMillis()) {
            // A bare "18:30" already past means tomorrow, not 1970-style ambiguity.
            cal.add(Calendar.DAY_OF_YEAR, 1)
        }
        return cal.timeInMillis
    }

    private fun stamp(at: Long): String =
        SimpleDateFormat("HH:mm", Locale.US).format(java.util.Date(at))

    private const val DEFAULT_EVENT_MS = 60L * 60L * 1000L
    private const val MAX_EVENTS = 20
}

package com.yaleem.ai.data

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

data class Turn(
    val id: Long,
    val role: String,
    val content: String,
    val createdAt: Long
)

data class Note(
    val id: Long,
    val text: String,
    val createdAt: Long
)

data class Plan(
    val id: Long,
    val title: String,
    val body: String,
    val status: String,
    val createdAt: Long
)

data class Inbound(
    val id: Long,
    val source: String,
    val title: String,
    val text: String,
    val createdAt: Long
)

data class StoredReminder(
    val id: Long,
    val at: Long,
    val title: String,
    val subtitle: String
)

/**
 * Yaleem's long-term memory: one local SQLite file, FTS5 indexes on everything worth
 * searching, and nothing leaving the phone unless the user asks for it.
 *
 * Tables
 *  - chat_turns  + chat_turns_fts (FTS5, external content, kept in sync by triggers)
 *  - notes       + notes_fts      (FTS5, external content)
 *  - plans                        (multi-step plans Yaleem is working through)
 *  - inbound                      (notifications captured by the listener, blocklist-filtered)
 *  - reminders                   (survives reboot; re-armed by BootReceiver)
 */
class MemoryDb(context: Context) : SQLiteOpenHelper(context.applicationContext, NAME, null, VERSION) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE chat_turns (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                role TEXT NOT NULL,
                content TEXT NOT NULL,
                created_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE VIRTUAL TABLE chat_turns_fts USING fts5(
                content,
                content='chat_turns',
                content_rowid='id',
                tokenize='unicode61'
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TRIGGER chat_turns_ai AFTER INSERT ON chat_turns BEGIN
                INSERT INTO chat_turns_fts(rowid, content) VALUES (new.id, new.content);
            END
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TRIGGER chat_turns_ad AFTER DELETE ON chat_turns BEGIN
                INSERT INTO chat_turns_fts(chat_turns_fts, rowid, content)
                VALUES ('delete', old.id, old.content);
            END
            """.trimIndent()
        )

        db.execSQL(
            """
            CREATE TABLE notes (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                text TEXT NOT NULL,
                created_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE VIRTUAL TABLE notes_fts USING fts5(
                text,
                content='notes',
                content_rowid='id',
                tokenize='unicode61'
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TRIGGER notes_ai AFTER INSERT ON notes BEGIN
                INSERT INTO notes_fts(rowid, text) VALUES (new.id, new.text);
            END
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TRIGGER notes_ad AFTER DELETE ON notes BEGIN
                INSERT INTO notes_fts(notes_fts, rowid, text) VALUES ('delete', old.id, old.text);
            END
            """.trimIndent()
        )

        db.execSQL(
            """
            CREATE TABLE plans (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                title TEXT NOT NULL,
                body TEXT NOT NULL,
                status TEXT NOT NULL DEFAULT 'open',
                created_at INTEGER NOT NULL
            )
            """.trimIndent()
        )

        db.execSQL(
            """
            CREATE TABLE inbound (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                source TEXT NOT NULL,
                title TEXT NOT NULL,
                text TEXT NOT NULL,
                created_at INTEGER NOT NULL
            )
            """.trimIndent()
        )

        db.execSQL(
            """
            CREATE TABLE reminders (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                at INTEGER NOT NULL,
                title TEXT NOT NULL,
                subtitle TEXT NOT NULL,
                fired INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // v1 is the first schema — a future migration drops nothing, it ALTERs.
    }

    // ---------------------------------------------------------------- chat turns

    fun addTurn(role: String, content: String): Long {
        val values = ContentValues().apply {
            put("role", role)
            put("content", content)
            put("created_at", System.currentTimeMillis())
        }
        return writableDatabase.insert("chat_turns", null, values)
    }

    fun recentTurns(limit: Int = 60): List<Turn> {
        val out = ArrayList<Turn>()
        readableDatabase.rawQuery(
            "SELECT id, role, content, created_at FROM chat_turns ORDER BY id DESC LIMIT ?",
            arrayOf(limit.toString())
        ).use { c -> while (c.moveToNext()) out.add(c.toTurn()) }
        out.reverse()
        return out
    }

    fun searchTurns(query: String): List<Turn> {
        val match = toFtsQuery(query) ?: return emptyList()
        val out = ArrayList<Turn>()
        readableDatabase.rawQuery(
            """
            SELECT chat_turns.id, chat_turns.role, chat_turns.content, chat_turns.created_at
            FROM chat_turns_fts
            JOIN chat_turns ON chat_turns.id = chat_turns_fts.rowid
            WHERE chat_turns_fts MATCH ?
            ORDER BY chat_turns.created_at DESC
            LIMIT 25
            """.trimIndent(),
            arrayOf(match)
        ).use { c -> while (c.moveToNext()) out.add(c.toTurn()) }
        return out
    }

    // --------------------------------------------------------------------- notes

    fun addNote(text: String): Long {
        val values = ContentValues().apply {
            put("text", text)
            put("created_at", System.currentTimeMillis())
        }
        return writableDatabase.insert("notes", null, values)
    }

    fun recentNotes(limit: Int = 40): List<Note> {
        val out = ArrayList<Note>()
        readableDatabase.rawQuery(
            "SELECT id, text, created_at FROM notes ORDER BY id DESC LIMIT ?",
            arrayOf(limit.toString())
        ).use { c -> while (c.moveToNext()) out.add(c.toNote()) }
        return out
    }

    fun searchNotes(query: String): List<Note> {
        val match = toFtsQuery(query) ?: return emptyList()
        val out = ArrayList<Note>()
        readableDatabase.rawQuery(
            """
            SELECT notes.id, notes.text, notes.created_at
            FROM notes_fts
            JOIN notes ON notes.id = notes_fts.rowid
            WHERE notes_fts MATCH ?
            ORDER BY notes.created_at DESC
            LIMIT 25
            """.trimIndent(),
            arrayOf(match)
        ).use { c -> while (c.moveToNext()) out.add(c.toNote()) }
        return out
    }

    // --------------------------------------------------------------------- plans

    fun addPlan(title: String, body: String, status: String = "open"): Long {
        val values = ContentValues().apply {
            put("title", title)
            put("body", body)
            put("status", status)
            put("created_at", System.currentTimeMillis())
        }
        return writableDatabase.insert("plans", null, values)
    }

    fun recentPlans(limit: Int = 40): List<Plan> {
        val out = ArrayList<Plan>()
        readableDatabase.rawQuery(
            "SELECT id, title, body, status, created_at FROM plans ORDER BY id DESC LIMIT ?",
            arrayOf(limit.toString())
        ).use { c ->
            while (c.moveToNext()) {
                out.add(
                    Plan(
                        id = c.getLong(0),
                        title = c.getString(1),
                        body = c.getString(2),
                        status = c.getString(3),
                        createdAt = c.getLong(4)
                    )
                )
            }
        }
        return out
    }

    // ------------------------------------------------------------------- inbound

    fun addInbound(source: String, title: String, text: String): Long {
        val values = ContentValues().apply {
            put("source", source)
            put("title", title)
            put("text", text)
            put("created_at", System.currentTimeMillis())
        }
        return writableDatabase.insert("inbound", null, values)
    }

    fun recentInbound(limit: Int = 40): List<Inbound> {
        val out = ArrayList<Inbound>()
        readableDatabase.rawQuery(
            "SELECT id, source, title, text, created_at FROM inbound ORDER BY id DESC LIMIT ?",
            arrayOf(limit.toString())
        ).use { c ->
            while (c.moveToNext()) {
                out.add(
                    Inbound(
                        id = c.getLong(0),
                        source = c.getString(1),
                        title = c.getString(2),
                        text = c.getString(3),
                        createdAt = c.getLong(4)
                    )
                )
            }
        }
        return out
    }

    // ----------------------------------------------------------------- reminders

    fun addReminder(at: Long, title: String, subtitle: String): Long {
        val values = ContentValues().apply {
            put("at", at)
            put("title", title)
            put("subtitle", subtitle)
        }
        return writableDatabase.insert("reminders", null, values)
    }

    fun pendingReminders(): List<StoredReminder> {
        val out = ArrayList<StoredReminder>()
        readableDatabase.rawQuery(
            "SELECT id, at, title, subtitle FROM reminders WHERE fired = 0 AND at > ? ORDER BY at ASC",
            arrayOf(System.currentTimeMillis().toString())
        ).use { c ->
            while (c.moveToNext()) {
                out.add(
                    StoredReminder(
                        id = c.getLong(0),
                        at = c.getLong(1),
                        title = c.getString(2),
                        subtitle = c.getString(3)
                    )
                )
            }
        }
        return out
    }

    fun markReminderFired(id: Long) {
        val values = ContentValues().apply { put("fired", 1) }
        writableDatabase.update("reminders", values, "id = ?", arrayOf(id.toString()))
    }

    /** The one destructive action in the app, exposed as "clear memory" in the Keys tab. */
    fun clearMemory() {
        writableDatabase.apply {
            delete("chat_turns", null, null)
            delete("notes", null, null)
            delete("plans", null, null)
            delete("inbound", null, null)
        }
    }

    // -------------------------------------------------------------------- utils

    private fun Cursor.toTurn() = Turn(
        id = getLong(0),
        role = getString(1),
        content = getString(2),
        createdAt = getLong(3)
    )

    private fun Cursor.toNote() = Note(
        id = getLong(0),
        text = getString(1),
        createdAt = getLong(2)
    )

    /**
     * FTS5 MATCH is a query language, so raw user text would throw on quotes or a stray
     * "AND". Every token is quoted and OR'd — searching "tax 2024" means tax OR 2024.
     */
    private fun toFtsQuery(raw: String): String? {
        val tokens = raw.trim()
            .split(Regex("\\s+"))
            .map { it.replace("\"", "").trim() }
            .filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return null
        return tokens.joinToString(" OR ") { "\"$it\"" }
    }

    companion object {
        private const val NAME = "yaleem_memory.db"
        private const val VERSION = 1

        @Volatile
        private var instance: MemoryDb? = null

        fun get(context: Context): MemoryDb =
            instance ?: synchronized(this) {
                instance ?: MemoryDb(context).also { instance = it }
            }
    }
}

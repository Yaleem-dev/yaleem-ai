package com.yaleem.ai.data

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import android.database.sqlite.SQLiteOpenHelper
import android.util.Log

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

data class VoiceNote(
    val id: Long,
    val path: String,
    val transcript: String,
    val durationMs: Long,
    val createdAt: Long
)

data class StoredReminder(
    val id: Long,
    val at: Long,
    val title: String,
    val subtitle: String
)

/**
 * Yaleem's long-term memory: one local SQLite file, and a full-text index that is
 * *optional by construction*.
 *
 * Not every Android build ships SQLite with FTS compiled in — some OEM ROMs answer
 * `no such module: fts5` the moment a virtual table is created, which used to take the
 * whole app down in [onCreate]. So the schema is created in two stages:
 *
 *  1. plain tables — always, unconditionally, `IF NOT EXISTS`;
 *  2. virtual tables + their triggers — attempted with fts5 first, then fts4, each
 *     inside a try/catch. If neither module exists the database is still perfectly
 *     usable and search degrades to `LIKE '%term%'` on the base tables.
 *
 * Nothing in [onCreate] can throw: a failed FTS attempt is logged, cleaned up, and
 * [searchBackend] records what actually worked.
 *
 * Tables
 *  - chat_turns  (+ chat_turns_fts when a module is available, kept in sync by triggers)
 *  - notes       (+ notes_fts)
 *  - plans                        (multi-step plans Yaleem is working through)
 *  - inbound                      (notifications captured by the listener, blocklist-filtered)
 *  - reminders                    (survives reboot; re-armed by BootReceiver)
 */
class MemoryDb(context: Context) : SQLiteOpenHelper(context.applicationContext, NAME, null, VERSION) {

    /** What actually happens when the user searches — decided on the device, never assumed. */
    enum class SearchBackend { FTS5, FTS4, LIKE }

    @Volatile
    private var backend: SearchBackend = SearchBackend.LIKE

    /** Exposed so the UI can say "full-text index" only when it really is one. */
    val searchBackend: SearchBackend
        get() = backend

    // ------------------------------------------------------------------ lifecycle

    override fun onCreate(db: SQLiteDatabase) {
        createBaseTables(db)
        backend = installFts(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // v1 created fts5 virtual tables unconditionally and threw on devices without the
        // module. v2 rebuilds the index with whatever this device supports.
        if (oldVersion < 2) {
            createBaseTables(db)
            backend = installFts(db)
        }
        if (oldVersion < 3) {
            // v3 adds the voice_notes table (B4) — every statement is IF NOT EXISTS.
            createBaseTables(db)
        }
    }

    override fun onOpen(db: SQLiteDatabase) {
        super.onOpen(db)
        backend = detectBackend(db)
    }

    // -------------------------------------------------------------------- schema

    private fun createBaseTables(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS chat_turns (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                role TEXT NOT NULL,
                content TEXT NOT NULL,
                created_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS voice_notes (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                path TEXT NOT NULL,
                transcript TEXT NOT NULL,
                duration_ms INTEGER NOT NULL,
                created_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS notes (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                text TEXT NOT NULL,
                created_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS plans (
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
            CREATE TABLE IF NOT EXISTS inbound (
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
            CREATE TABLE IF NOT EXISTS reminders (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                at INTEGER NOT NULL,
                title TEXT NOT NULL,
                subtitle TEXT NOT NULL,
                fired INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )
    }

    // ----------------------------------------------------------------------- FTS

    /**
     * Tries fts5, then fts4, then gives up gracefully. Every statement is guarded: a ROM
     * that compiles out the module, or ships a truncated build, lands in the catch and
     * the app keeps running on the LIKE path.
     */
    private fun installFts(db: SQLiteDatabase): SearchBackend {
        dropFts(db)

        val attempts = listOf(
            SearchBackend.FTS5 to "fts5",
            SearchBackend.FTS4 to "fts4"
        )

        for ((candidate, module) in attempts) {
            try {
                db.execSQL("CREATE VIRTUAL TABLE chat_turns_fts USING $module(content)")
                db.execSQL("CREATE VIRTUAL TABLE notes_fts USING $module(text)")
                db.execSQL(SQL_TRIGGER_TURNS_INSERT)
                db.execSQL(SQL_TRIGGER_TURNS_DELETE)
                db.execSQL(SQL_TRIGGER_NOTES_INSERT)
                db.execSQL(SQL_TRIGGER_NOTES_DELETE)
                // Backfill anything already stored (fresh installs are empty; upgrades are not).
                db.execSQL("INSERT INTO chat_turns_fts(rowid, content) SELECT id, content FROM chat_turns")
                db.execSQL("INSERT INTO notes_fts(rowid, text) SELECT id, text FROM notes")
                Log.i(TAG, "full-text search ready ($module)")
                return candidate
            } catch (e: SQLiteException) {
                Log.w(TAG, "full-text search unavailable with $module: ${e.message}")
                dropFts(db)
            }
        }

        Log.w(TAG, "no FTS module on this device — search will use LIKE")
        return SearchBackend.LIKE
    }

    /** Removes every FTS artefact. Safe on a database that never had any. */
    private fun dropFts(db: SQLiteDatabase) {
        listOf(
            "DROP TRIGGER IF EXISTS chat_turns_ai",
            "DROP TRIGGER IF EXISTS chat_turns_ad",
            "DROP TRIGGER IF EXISTS notes_ai",
            "DROP TRIGGER IF EXISTS notes_ad",
            "DROP TABLE IF EXISTS chat_turns_fts",
            "DROP TABLE IF EXISTS notes_fts"
        ).forEach { sql ->
            try {
                db.execSQL(sql)
            } catch (e: SQLiteException) {
                Log.w(TAG, "could not drop FTS object: $sql (${e.message})")
            }
        }
    }

    /** Reads back what the schema actually contains — never trusts a cached assumption. */
    private fun detectBackend(db: SQLiteDatabase): SearchBackend {
        if (!tableExists(db, TABLE_TURNS_FTS) || !tableExists(db, TABLE_NOTES_FTS)) {
            return SearchBackend.LIKE
        }
        val ddl = try {
            db.rawQuery(
                "SELECT sql FROM sqlite_master WHERE type = 'table' AND name = ? LIMIT 1",
                arrayOf(TABLE_TURNS_FTS)
            ).use { c -> if (c.moveToFirst()) c.getString(0).orEmpty() else "" }
        } catch (e: SQLiteException) {
            ""
        }
        return when {
            ddl.contains("fts5", ignoreCase = true) -> SearchBackend.FTS5
            ddl.contains("fts4", ignoreCase = true) -> SearchBackend.FTS4
            else -> SearchBackend.LIKE
        }
    }

    private fun tableExists(db: SQLiteDatabase, name: String): Boolean = try {
        db.rawQuery(
            "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = ? LIMIT 1",
            arrayOf(name)
        ).use { it.moveToFirst() }
    } catch (e: SQLiteException) {
        false
    }

    /** True only when the index for [table] exists on disk right now. */
    private fun ftsUsable(db: SQLiteDatabase, table: String): Boolean =
        backend != SearchBackend.LIKE && tableExists(db, table)

    // ---------------------------------------------------------------- chat turns

    fun addTurn(role: String, content: String): Long {
        val values = ContentValues().apply {
            put("role", role)
            put("content", content)
            put("created_at", System.currentTimeMillis())
        }
        return writableDatabase.insert("chat_turns", null, values)
    }

    /**
     * Startup path. Reads only the base table — it has no dependency on the FTS index,
     * so a device without a full-text module still renders its history.
     */
    fun recentTurns(limit: Int = 60): List<Turn> {
        val out = ArrayList<Turn>()
        try {
            readableDatabase.rawQuery(
                "SELECT id, role, content, created_at FROM chat_turns ORDER BY id DESC LIMIT ?",
                arrayOf(limit.toString())
            ).use { c -> while (c.moveToNext()) out.add(c.toTurn()) }
        } catch (e: SQLiteException) {
            Log.w(TAG, "recentTurns failed: ${e.message}")
            return emptyList()
        }
        out.reverse()
        return out
    }

    fun searchTurns(query: String): List<Turn> {
        val db = readableDatabase
        if (ftsUsable(db, TABLE_TURNS_FTS)) {
            val match = toFtsQuery(query) ?: return emptyList()
            try {
                val out = ArrayList<Turn>()
                db.rawQuery(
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
            } catch (e: SQLiteException) {
                Log.w(TAG, "FTS query failed, falling back to LIKE: ${e.message}")
            }
        }
        return likeTurns(db, query)
    }

    private fun likeTurns(db: SQLiteDatabase, raw: String): List<Turn> {
        val terms = likeTerms(raw)
        if (terms.isEmpty()) return emptyList()
        val where = terms.joinToString(" AND ") { "content LIKE ? ESCAPE '\\'" }
        val args = terms.map { "%${escapeLike(it)}%" }.toTypedArray()
        val out = ArrayList<Turn>()
        try {
            db.rawQuery(
                "SELECT id, role, content, created_at FROM chat_turns WHERE $where " +
                    "ORDER BY created_at DESC, id DESC LIMIT 25",
                args
            ).use { c -> while (c.moveToNext()) out.add(c.toTurn()) }
        } catch (e: SQLiteException) {
            Log.w(TAG, "LIKE search on chat_turns failed: ${e.message}")
        }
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

    fun addVoiceNote(path: String, transcript: String, durationMs: Long): Long {
        val values = ContentValues().apply {
            put("path", path)
            put("transcript", transcript)
            put("duration_ms", durationMs)
            put("created_at", System.currentTimeMillis())
        }
        return writableDatabase.insert("voice_notes", null, values)
    }

    fun recentVoiceNotes(limit: Int = 20): List<VoiceNote> {
        val out = ArrayList<VoiceNote>()
        try {
            readableDatabase.rawQuery(
                "SELECT id, path, transcript, duration_ms, created_at FROM voice_notes " +
                    "ORDER BY id DESC LIMIT ?",
                arrayOf(limit.toString())
            ).use { c ->
                while (c.moveToNext()) {
                    out.add(
                        VoiceNote(
                            id = c.getLong(0),
                            path = c.getString(1),
                            transcript = c.getString(2),
                            durationMs = c.getLong(3),
                            createdAt = c.getLong(4)
                        )
                    )
                }
            }
        } catch (e: SQLiteException) {
            Log.w(TAG, "recentVoiceNotes failed: ${e.message}")
        }
        return out
    }

    fun recentNotes(limit: Int = 40): List<Note> {
        val out = ArrayList<Note>()
        try {
            readableDatabase.rawQuery(
                "SELECT id, text, created_at FROM notes ORDER BY id DESC LIMIT ?",
                arrayOf(limit.toString())
            ).use { c -> while (c.moveToNext()) out.add(c.toNote()) }
        } catch (e: SQLiteException) {
            Log.w(TAG, "recentNotes failed: ${e.message}")
        }
        return out
    }

    fun searchNotes(query: String): List<Note> {
        val db = readableDatabase
        if (ftsUsable(db, TABLE_NOTES_FTS)) {
            val match = toFtsQuery(query) ?: return emptyList()
            try {
                val out = ArrayList<Note>()
                db.rawQuery(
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
            } catch (e: SQLiteException) {
                Log.w(TAG, "FTS query failed, falling back to LIKE: ${e.message}")
            }
        }
        return likeNotes(db, query)
    }

    private fun likeNotes(db: SQLiteDatabase, raw: String): List<Note> {
        val terms = likeTerms(raw)
        if (terms.isEmpty()) return emptyList()
        val where = terms.joinToString(" AND ") { "text LIKE ? ESCAPE '\\'" }
        val args = terms.map { "%${escapeLike(it)}%" }.toTypedArray()
        val out = ArrayList<Note>()
        try {
            db.rawQuery(
                "SELECT id, text, created_at FROM notes WHERE $where " +
                    "ORDER BY created_at DESC, id DESC LIMIT 25",
                args
            ).use { c -> while (c.moveToNext()) out.add(c.toNote()) }
        } catch (e: SQLiteException) {
            Log.w(TAG, "LIKE search on notes failed: ${e.message}")
        }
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

    /**
     * /plan <text> — the first line becomes the title, anything after the first newline
     * becomes the body. Kept separate from [addPlan] so the router never has to guess at
     * a title/body split.
     */
    fun addPlanText(text: String): Long {
        val clean = text.trim()
        val newline = clean.indexOf('\n')
        val title: String
        val body: String
        if (newline >= 0) {
            title = clean.substring(0, newline).trim().ifEmpty { "Plan" }
            body = clean.substring(newline + 1).trim()
        } else {
            title = clean.ifEmpty { "Plan" }
            body = ""
        }
        return addPlan(title, body, "open")
    }

    fun recentPlans(limit: Int = 40): List<Plan> {
        val out = ArrayList<Plan>()
        try {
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
        } catch (e: SQLiteException) {
            Log.w(TAG, "recentPlans failed: ${e.message}")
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
        try {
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
        } catch (e: SQLiteException) {
            Log.w(TAG, "recentInbound failed: ${e.message}")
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
        try {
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
        } catch (e: SQLiteException) {
            Log.w(TAG, "pendingReminders failed: ${e.message}")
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
     * MATCH is a query language, so raw user text would throw on quotes or a stray "AND".
     * Every token is quoted and OR'd — searching "tax 2024" means tax OR 2024.
     * The same syntax is valid for both fts4 and fts5.
     */
    private fun toFtsQuery(raw: String): String? {
        val tokens = raw.trim()
            .split(Regex("\\s+"))
            .map { it.replace("\"", "").trim() }
            .filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return null
        return tokens.joinToString(" OR ") { "\"$it\"" }
    }

    private fun likeTerms(raw: String): List<String> =
        raw.trim().split(Regex("\\s+")).map { it.trim() }.filter { it.isNotEmpty() }

    /** `%` and `_` are wildcards in LIKE — a note containing "50%" must not match everything. */
    private fun escapeLike(term: String): String = term
        .replace("\\", "\\\\")
        .replace("%", "\\%")
        .replace("_", "\\_")

    companion object {
        private const val TAG = "YaleemMemoryDb"

        private const val NAME = "yaleem_memory.db"
        private const val VERSION = 3

        private const val TABLE_TURNS_FTS = "chat_turns_fts"
        private const val TABLE_NOTES_FTS = "notes_fts"

        private val SQL_TRIGGER_TURNS_INSERT = """
            CREATE TRIGGER chat_turns_ai AFTER INSERT ON chat_turns BEGIN
                INSERT INTO chat_turns_fts(rowid, content) VALUES (new.id, new.content);
            END
        """.trimIndent()

        private val SQL_TRIGGER_TURNS_DELETE = """
            CREATE TRIGGER chat_turns_ad AFTER DELETE ON chat_turns BEGIN
                DELETE FROM chat_turns_fts WHERE rowid = old.id;
            END
        """.trimIndent()

        private val SQL_TRIGGER_NOTES_INSERT = """
            CREATE TRIGGER notes_ai AFTER INSERT ON notes BEGIN
                INSERT INTO notes_fts(rowid, text) VALUES (new.id, new.text);
            END
        """.trimIndent()

        private val SQL_TRIGGER_NOTES_DELETE = """
            CREATE TRIGGER notes_ad AFTER DELETE ON notes BEGIN
                DELETE FROM notes_fts WHERE rowid = old.id;
            END
        """.trimIndent()

        @Volatile
        private var instance: MemoryDb? = null

        fun get(context: Context): MemoryDb =
            instance ?: synchronized(this) {
                instance ?: MemoryDb(context).also { instance = it }
            }
    }
}

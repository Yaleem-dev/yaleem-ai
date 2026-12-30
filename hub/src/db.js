import Database from 'better-sqlite3';
import { mkdirSync } from 'node:fs';
import { dirname, resolve } from 'node:path';

const dbPath = resolve(process.cwd(), process.env.DB_PATH || './yaleem.db');
mkdirSync(dirname(dbPath), { recursive: true });

export const db = new Database(dbPath);

// WAL keeps the hub responsive while the reminder timer writes.
db.pragma('journal_mode = WAL');

db.exec(`
  CREATE TABLE IF NOT EXISTS notes (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    text TEXT NOT NULL,
    created_at INTEGER NOT NULL
  );

  CREATE TABLE IF NOT EXISTS turns (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    chat_jid TEXT NOT NULL,
    role TEXT NOT NULL,
    content TEXT NOT NULL,
    created_at INTEGER NOT NULL
  );

  CREATE TABLE IF NOT EXISTS reminders (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    chat_jid TEXT NOT NULL,
    at INTEGER NOT NULL,
    text TEXT NOT NULL,
    fired INTEGER NOT NULL DEFAULT 0
  );

  CREATE TABLE IF NOT EXISTS unread (
    chat_jid TEXT PRIMARY KEY,
    count INTEGER NOT NULL DEFAULT 0,
    alerted_at INTEGER
  );
`);

const now = () => Date.now();

export const notes = {
  add(text) {
    return db
      .prepare('INSERT INTO notes (text, created_at) VALUES (?, ?)')
      .run(text, now()).lastInsertRowid;
  },
  list(limit = 20) {
    return db
      .prepare('SELECT id, text, created_at FROM notes ORDER BY id DESC LIMIT ?')
      .all(limit);
  },
  count() {
    return db.prepare('SELECT COUNT(*) AS n FROM notes').get().n;
  }
};

export const turns = {
  add(chatJid, role, content) {
    return db
      .prepare('INSERT INTO turns (chat_jid, role, content, created_at) VALUES (?, ?, ?, ?)')
      .run(chatJid, role, content, now()).lastInsertRowid;
  },
  recent(chatJid, limit = 12) {
    return db
      .prepare('SELECT role, content FROM turns WHERE chat_jid = ? ORDER BY id DESC LIMIT ?')
      .all(chatJid, limit)
      .reverse();
  }
};

export const reminders = {
  add(chatJid, minutes, text) {
    const at = now() + minutes * 60_000;
    return {
      id: db
        .prepare('INSERT INTO reminders (chat_jid, at, text) VALUES (?, ?, ?)')
        .run(chatJid, at, text).lastInsertRowid,
      at
    };
  },
  due() {
    return db
      .prepare('SELECT id, chat_jid, at, text FROM reminders WHERE fired = 0 AND at <= ? ORDER BY at ASC')
      .all(now());
  },
  markFired(id) {
    db.prepare('UPDATE reminders SET fired = 1 WHERE id = ?').run(id);
  }
};

export const unread = {
  bump(chatJid) {
    db.prepare(
      `INSERT INTO unread (chat_jid, count) VALUES (?, 1)
       ON CONFLICT(chat_jid) DO UPDATE SET count = count + 1`
    ).run(chatJid);
    return db.prepare('SELECT count, alerted_at FROM unread WHERE chat_jid = ?').get(chatJid);
  },
  reset(chatJid) {
    db.prepare('UPDATE unread SET count = 0, alerted_at = NULL WHERE chat_jid = ?').run(chatJid);
  },
  markAlerted(chatJid) {
    db.prepare('UPDATE unread SET alerted_at = ? WHERE chat_jid = ?').run(now(), chatJid);
  },
  clearAll() {
    db.prepare('DELETE FROM unread').run();
  }
};

export const memory = {
  clear() {
    db.exec('DELETE FROM notes; DELETE FROM turns; DELETE FROM reminders; DELETE FROM unread;');
  }
};

export function closeDb() {
  try {
    db.close();
  } catch {
    /* already closed */
  }
}

import 'dotenv/config';
import express from 'express';
import pino from 'pino';
import makeWASocket, {
  useMultiFileAuthState,
  DisconnectReason,
  fetchLatestBaileysVersion,
  jidNormalizedUser
} from '@whiskeysockets/baileys';

import { notes, turns, reminders, unread, memory, closeDb } from './db.js';
import { ask } from './ai.js';

const logger = pino({ level: process.env.LOG_LEVEL || 'warn' });

const THRESHOLD = Number(process.env.UNREAD_ALERT_THRESHOLD || 5);
const WEBHOOK = process.env.ANDROID_WEBHOOK_URL || '';
const PORT = Number(process.env.PORT || 8787);

/** Only the paired number (plus anything in OWNER_NUMBERS) may drive the hub. */
function isOwner(senderDigits) {
  const owners = (process.env.OWNER_NUMBERS || '')
    .split(',')
    .map((s) => s.replace(/\D/g, ''))
    .filter(Boolean);
  const paired = (process.env.PHONE_NUMBER || '').replace(/\D/g, '');
  if (!senderDigits) return false;
  if (owners.length === 0 && !paired) return true;
  return owners.includes(senderDigits) || senderDigits === paired;
}

const isDm = (jid) => typeof jid === 'string' && jid.endsWith('@s.whatsapp.net');

const digitsOf = (jid) => jidNormalizedUser(jid).split('@')[0];

// ---------------------------------------------------------------- webhook

async function postWebhook(payload) {
  if (!WEBHOOK) return;
  try {
    const res = await fetch(WEBHOOK, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(payload)
    });
    if (!res.ok) {
      logger.warn({ status: res.status }, 'webhook rejected the payload');
    }
  } catch (error) {
    logger.warn({ err: String(error?.message || error) }, 'webhook failed');
  }
}

// ---------------------------------------------------------------- commands

function helpText() {
  return [
    'Yaleem hub — commands',
    '.ai <prompt> — ask Gemini',
    '.remind <minutes> <text> — set a reminder',
    '.note <text> — save a note',
    '.notes — list recent notes',
    '.memory clear — wipe notes, turns, reminders'
  ].join('\n');
}

async function handleCommand(chatJid, senderDigits, body) {
  const [head, ...rest] = body.trim().split(/\s+/);
  const command = head.toLowerCase().replace(/^\./, '');
  const args = rest.join(' ');

  if (!isOwner(senderDigits)) {
    return 'This hub only answers its owner.';
  }

  switch (command) {
    case 'help':
      return helpText();

    case 'ai': {
      if (!args) return 'Usage: .ai <prompt>';
      turns.add(chatJid, 'user', args);
      const answer = await ask(args, chatJid);
      turns.add(chatJid, 'assistant', answer.slice(0, 4000));
      return answer;
    }

    case 'remind': {
      const [minutesRaw, ...textParts] = args.split(/\s+/);
      const minutes = Number(minutesRaw);
      const text = textParts.join(' ').trim() || 'Reminder';
      if (!Number.isFinite(minutes) || minutes <= 0) {
        return 'Usage: .remind <minutes> <text>';
      }
      const { at } = reminders.add(chatJid, minutes, text);
      const when = new Date(at).toLocaleTimeString('en-GB', { hour: '2-digit', minute: '2-digit' });
      return `Reminder set for ${minutes} min (${when}) — ${text}`;
    }

    case 'note': {
      if (!args) return 'Usage: .note <text>';
      notes.add(args);
      return `Noted (${notes.count()} total).`;
    }

    case 'notes': {
      const list = notes.list(10);
      if (list.length === 0) return 'No notes yet.';
      return list.map((n) => `• ${n.text}`).join('\n');
    }

    case 'memory': {
      if (args.trim().toLowerCase() !== 'clear') return 'Usage: .memory clear';
      memory.clear();
      return 'Memory cleared — notes, chat turns, reminders and unread counters are gone.';
    }

    default:
      return null; // not a command
  }
}

// ---------------------------------------------------------------- the hub

let sock = null;

async function startHub() {
  const { state, saveCreds } = await useMultiFileAuthState('auth_info');
  const { version } = await fetchLatestBaileysVersion();

  sock = makeWASocket({
    version,
    logger,
    auth: state,
    printQRInTerminal: false,
    syncFullHistory: false,
    markOnlineOnConnect: true
  });

  // Pairing code instead of a QR — works on a phone-only Termux setup.
  if (!state.creds.registered) {
    const phone = (process.env.PHONE_NUMBER || '').replace(/\D/g, '');
    if (!phone) {
      console.error('PHONE_NUMBER is missing in .env — a pairing code cannot be requested.');
    } else {
      setTimeout(async () => {
        try {
          const code = await sock.requestPairingCode(phone);
          console.log(`\n  Pairing code for ${phone}: ${code}\n  WhatsApp → Linked devices → Link with phone number → enter it.\n`);
        } catch (error) {
          console.error('Pairing code failed:', error?.message || error);
        }
      }, 4000);
    }
  }

  sock.ev.on('creds.update', saveCreds);

  sock.ev.on('connection.update', async ({ connection, lastDisconnect }) => {
    if (connection === 'close') {
      const code = lastDisconnect?.error?.output?.statusCode;
      const loggedOut = code === DisconnectReason.loggedOut;
      console.log(`Connection closed (${code || 'unknown'}). ${loggedOut ? 'Session logged out — delete auth_info/ and pair again.' : 'Reconnecting…'}`);
      if (loggedOut) {
        process.exit(1);
      }
      setTimeout(startHub, 3000);
    } else if (connection === 'open') {
      console.log(`Yaleem hub connected. Listening. Webhook: ${WEBHOOK || 'disabled'}. Unread threshold: ${THRESHOLD}.`);
    }
  });

  sock.ev.on('messages.upsert', async (event) => {
    const messages = event?.messages || [];
    for (const msg of messages) {
      try {
        const chatJid = msg.key?.remoteJid;
        if (!chatJid) continue;

        const body = extractText(msg);
        const fromMe = Boolean(msg.key?.fromMe);

        // Unread accounting: only incoming DM text counts, and sending a reply clears it.
        if (isDm(chatJid)) {
          if (fromMe) {
            unread.reset(chatJid);
          } else if (body) {
            const row = unread.bump(chatJid);
            if (row.count >= THRESHOLD && !row.alerted_at) {
              unread.markAlerted(chatJid);
              await postWebhook({
                type: 'unread_alert',
                chat: digitsOf(chatJid),
                count: row.count,
                preview: body.slice(0, 180),
                at: Date.now()
              });
            }
          }
        }

        if (fromMe || !body) continue;

        const senderDigits = digitsOf(msg.key?.participant || chatJid);
        const reply = await handleCommand(chatJid, senderDigits, body);
        if (reply) {
          await sock.sendMessage(chatJid, { text: reply });
        }
      } catch (error) {
        logger.warn({ err: String(error?.message || error) }, 'message handling failed');
      }
    }
  });
}

function extractText(msg) {
  const m = msg?.message || {};
  return (
    m.conversation ||
    m.extendedTextMessage?.text ||
    m.imageMessage?.caption ||
    m.videoMessage?.caption ||
    ''
  );
}

// ---------------------------------------------------------------- reminder tick

setInterval(async () => {
  try {
    const due = reminders.due();
    for (const reminder of due) {
      reminders.markFired(reminder.id);
      if (sock) {
        await sock.sendMessage(reminder.chat_jid, { text: `⏰ Reminder: ${reminder.text}` });
      }
    }
  } catch (error) {
    logger.warn({ err: String(error?.message || error) }, 'reminder tick failed');
  }
}, 15_000);

// ---------------------------------------------------------------- local HTTP

const app = express();
app.use(express.json({ limit: '1mb' }));

app.get('/health', (_req, res) => {
  res.json({ ok: true, connected: Boolean(sock), webhook: Boolean(WEBHOOK), threshold: THRESHOLD });
});

/**
 * The phone calls this. `type: "command"` runs the same router as a WhatsApp message
 * and answers synchronously; anything else is acknowledged and logged.
 */
app.post('/inbound', async (req, res) => {
  const { type, text, chat } = req.body || {};
  if (type === 'command' && typeof text === 'string') {
    const target = chat ? `${String(chat).replace(/\D/g, '')}@s.whatsapp.net` : `${(process.env.PHONE_NUMBER || '').replace(/\D/g, '')}@s.whatsapp.net`;
    const reply = await handleCommand(target, digitsOf(target), text);
    return res.json({ ok: true, reply: reply || 'Not a hub command.' });
  }
  return res.json({ ok: true, received: true });
});

app.listen(PORT, () => {
  console.log(`Yaleem hub HTTP listening on http://0.0.0.0:${PORT} (POST /inbound, GET /health)`);
});

startHub().catch((error) => {
  console.error('Failed to start the hub:', error);
  process.exit(1);
});

for (const signal of ['SIGINT', 'SIGTERM']) {
  process.on(signal, () => {
    console.log(`\n${signal} received — shutting down.`);
    closeDb();
    process.exit(0);
  });
}

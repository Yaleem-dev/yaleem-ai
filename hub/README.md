# Yaleem hub

An optional Node.js (ESM) companion that gives Yaleem a WhatsApp presence: pair once with a
phone number, then talk to it from any chat. It stores notes, reminders and chat turns in a
local SQLite file and pings the phone when a DM thread piles up unread messages.

## What it does

| Command | Effect |
|---|---|
| `.ai <prompt>` | Asks Gemini, with the last 10 turns of that chat as context |
| `.remind <minutes> <text>` | Reminder posted back into the same chat |
| `.note <text>` | Saves a note to `yaleem.db` |
| `.notes` | Lists the 10 most recent notes |
| `.memory clear` | Wipes notes, turns, reminders and unread counters |

Unread tracking runs on every incoming DM. Once a thread reaches
`UNREAD_ALERT_THRESHOLD` (default **5**) unread messages, the hub POSTs this to
`ANDROID_WEBHOOK_URL`:

```json
{ "type": "unread_alert", "chat": "15551234567", "count": 5, "preview": "…", "at": 1730000000000 }
```

The alert fires once per thread (until you reply, which resets the counter).

## Termux setup

```bash
pkg update && pkg upgrade -y
pkg install -y nodejs python make clang git

git clone https://github.com/Yaleem-dev/yaleem-ai.git
cd yaleem-ai/hub

cp .env.example .env
nano .env            # PHONE_NUMBER, GEMINI_API_KEY, ANDROID_WEBHOOK_URL

termux-wake-lock     # keeps the process alive when the screen is off
npm install
npm start
```

On first run the hub prints a pairing code instead of a QR:

```
Pairing code for 919876543210: ABCD-EFGH
```

Enter it in **WhatsApp → Linked devices → Link with phone number**. The session is saved in
`auth_info/` (git-ignored — it is a live login, never commit or share it) and later runs
skip pairing entirely.

## Keep it alive

```bash
nohup node src/index.js > hub.log 2>&1 &
```

`termux-wake-lock` is what stops Android from killing the socket in the background; re-run it
after every reboot (there is a `termux-boot` add-on if you want it automatic).

## HTTP surface

| Method | Path | Purpose |
|---|---|---|
| `GET` | `/health` | `{ ok, connected, webhook, threshold }` |
| `POST` | `/inbound` | `{ type: "command", text: ".notes" }` → runs the same router and returns `{ reply }` |

## Notes on security

- One owner: `PHONE_NUMBER` plus anything listed in `OWNER_NUMBERS` may run commands;
  everyone else gets "This hub only answers its owner."
- `.env`, `auth_info/`, and `*.db` are all covered by the root `.gitignore`.
- `better-sqlite3` compiles a native module — `npm install` needs `python`, `make` and
  `clang` from the Termux step above.

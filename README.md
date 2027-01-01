# Yaleem — a personal AI OS

Two halves that talk to each other: an Android companion app that owns the phone (flash,
volume, timers, notifications, screen vision) and an optional Node.js hub that owns your
WhatsApp. Nothing is hosted, nothing phones home, and no key ships in the repo.

```
yaleem-ai/
├─ .github/workflows/build-android.yml   CI: JDK 17 + Android SDK → assembleDebug → yaleem-debug-apk
├─ android-app/                          Kotlin + Jetpack Compose, minSdk 26
└─ hub/                                  Node.js ESM, Termux-ready WhatsApp hub
```

## android-app/

**Design principle: the router knows which commands need the network before it opens a
socket.** Every command carries a `requiresNetwork` flag. Offline commands return in ~0ms with
the radio off; online commands check `ConnectivityManager` first and, if the phone is offline,
park themselves and offer to turn mobile data on instead of timing out.

| Piece | What it does |
|---|---|
| `data/SettingsStore.kt` | `EncryptedSharedPreferences` (Keystore master key) for `GEMINI_API_KEY`, `GROQ_API_KEY`, `HUB_WEBHOOK_URL` — typed in the Keys tab, never compiled in |
| `data/MemoryDb.kt` | SQLite holding chat turns, notes, plans and captured notifications; the full-text index is optional — fts5, else fts4, else a `LIKE '%term%'` fallback, decided at runtime so a device without FTS never crashes on startup |
| `core/Commands.kt` | The command table; `requiresNetwork` lives on every entry |
| `core/CommandRouter.kt` | 0ms local router — offline verbs run on-device, online verbs gate on connectivity |
| `core/DeviceController.kt` | Torch, volume, battery, app launch, timers/alarms, UI actions, screenshot |
| `service/YaleemNotificationService.kt` | Reads WhatsApp / Telegram / X / Instagram / LinkedIn / Gmail notifications, with a package-and-content blocklist for banking, wallets and OTP codes |
| `service/YaleemAccessibilityService.kt` | Global actions (home, back, recents, quick settings) plus `takeScreenshot()` on Android 11+ |
| `service/WakeWordService.kt` | Typed-microphone foreground service; `BootReceiver` posts "Tap to wake Yaleem's ears" after a reboot |
| `ui/` | Compose, dark midnight navy `#0F172A` + gold `#F5C518`: Chat, Memory, Keys |

### Commands

⚡ runs on-device (airplane mode safe) · 🌐 needs data

| ⚡ | ⚡ | ⚡ |
|---|---|---|
| `/flash` | `/volume up\|down\|mute\|0-100` | `/battery` |
| `/open <app>` | `/timer <min> <label>` | `/alarm HH:MM <label>` |
| `/note <text>` | `/notes [query]` | `/plan <text>` · `/plans` |
| `/ui home\|back\|recents\|quick` | `/screen` | `/help` |

| 🌐 | 🌐 |
|---|---|
| `/ai <prompt>` (Gemini, Groq fallback) | `/hub <text>` |

Anything typed without a slash is treated as natural language and routed to `/ai`.

### Shortcut prompt

Long-press the "Yaleem shortcut" notification → **Reply** → type `.yaleem flash`. The text
comes back through `RemoteInput`, the marker is stripped, and the same router executes it.

### Build

The Gradle wrapper is committed, so CI is just:

```bash
cd android-app && ./gradlew assembleDebug
```

`.github/workflows/build-android.yml` runs on every push to `main` (and on manual dispatch):
JDK 17 + Android SDK, `assembleDebug`, then uploads
`android-app/app/build/outputs/apk/debug/app-debug.apk` as the artifact **`yaleem-debug-apk`**.

## hub/

Optional. See [hub/README.md](hub/README.md) for the Termux walkthrough. Short version:

```bash
cd hub && cp .env.example .env && npm install && npm start
```

`.ai`, `.remind`, `.note`, `.notes`, `.memory clear` over WhatsApp, pairing by phone number
(`requestPairingCode`, no QR), unread-DM webhook at `UNREAD_ALERT_THRESHOLD` (default 5).

## Security posture

- No API keys in the repo or the APK; the phone stores its keys encrypted at rest.
- Banking, wallet and crypto notifications are refused by package name; OTP and card-like
  text is refused by content, whichever app it came from.
- The microphone is never opened on its own — the wake service starts only from the
  post-reboot notification the user taps.
- `.env`, `auth_info/`, `*.db`, `*.sqlite`, keystores and build output are all git-ignored.


## Phase 1 & 2 coverage

Where each blueprint deliverable lives:

| Blueprint item | Where |
|---|---|
| 0ms command router, `requiresNetwork` on every verb | `core/Commands.kt`, `core/CommandRouter.kt` |
| Mobile data: `svc data enable` then Quick Settings tile | `core/MobileData.kt`, `service/YaleemAccessibilityService.kt` |
| Offline verbs | `core/DeviceController.kt` |
| Online verbs (/ai, /vision, /news, /quiz) | `core/AiClient.kt`, `core/VisionClient.kt`, `core/News.kt`, `core/QuizMode.kt` |
| Wake word, boot quick-launch, ongoing badge | `service/WakeWordService.kt`, `receiver/BootReceiver.kt`, `core/YaleemNotifier.kt` |
| SQLite + FTS5 -> fts4 -> LIKE memory | `data/MemoryDb.kt` |
| Screen vision with banking blocklist | `service/YaleemAccessibilityService.kt` |
| Notification hub, `.yaleem` shortcuts, >5 unread alert | `service/YaleemNotificationService.kt`, `core/Shortcut.kt` |
| Privacy boundary (packages + OTP/card text) | `core/PrivacyBlocklist.kt` |
| Proactive check-ins -> QUIZ_MODE | `core/PlanStore.kt`, `receiver/PlanCheckReceiver.kt`, `core/QuizMode.kt` |
| Encrypted keys | `data/SettingsStore.kt` |
| Optional hub | `hub/` |
| Unit tests | `android-app/app/src/test/java/com/yaleem/ai/core/` |

Device setup (battery optimisation, Autostart, lock in Recents) is in
[docs/DEVICE_SETUP.md](docs/DEVICE_SETUP.md).

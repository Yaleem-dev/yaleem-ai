# Yaleem capability matrix (B10)

Status legend: **works** = implemented and unit-tested on the JVM; **partial** = implemented but
depends on a permission/OEM behaviour or a third-party service being reachable; **blocked** =
platform/API does not permit it; **not wired** = code exists but no path calls it.

Every offline verb runs in the local router with no socket, so it answers with the radio off.

| # | Command / integration | Net | Status | Where | Note |
|---|---|---|---|---|---|
| 1 | `/flash` | no | works | `core/DeviceController.kt` `toggleTorch` | CameraManager FLASH_INFO_AVAILABLE; honest error when no flash unit |
| 2 | `/volume up·down·mute·<0-100>` | no | works | `core/DeviceController.kt` volume | STREAM_MUSIC/RING |
| 3 | `/battery` | no | works | `core/DeviceController.kt` battery | BatteryManager sticky intent |
| 4 | `/open <app>` | no | works | `core/DeviceController.kt` `openApp` + `aliasTargets` | aliases incl. "whatsapp business", "trading view" |
| 5 | `/timer 20·5m·30s` | no | works | `core/DeviceController.kt` timer | AlarmClock.ACTION_SET_TIMER, EXTRA_LENGTH seconds |
| 6 | `/alarm HH:MM` | no | works | `core/DeviceController.kt` alarm | SET_ALARM permission, EXTRA_SKIP_UI=false |
| 7 | `/note`, `/notes [q]` | no | works | `data/MemoryDb.kt` addNote/searchNotes | FTS5 → FTS4 → LIKE |
| 8 | `/plan`, `/plans` | no | works | `data/MemoryDb.kt` addPlanText/recentPlans + `core/PlanStore.kt` | mirrored to plans.json for check-ins |
| 9 | `/ui home·back·recents·quick` | no | partial | `service/YaleemAccessibilityService.kt` `performUiAction` | needs the accessibility service enabled |
| 10 | `/screen` | no (capture) | partial | `service/YaleemAccessibilityService.kt` `takeScreenshot` + `core/DeviceController.kt` | API 30+; blocklist checked before capture; saved to Gallery |
| 11 | `/data` (mobile data on) | no | partial | `core/MobileData.kt` | `svc data enable` needs Shizuku/root; else Quick Settings tile |
| 12 | `/calendar`, `/event` | no | partial | `core/CalendarBridge.kt` `today` / `addEventFromPhrase` | READ/WRITE_CALENDAR + a primary calendar |
| 13 | `/record` (voice note) | no | works | `core/VoiceNotes.kt` + `ui/YaleemRoot.kt` mic button | m4a, RECORD_AUDIO, blocked-app guard |
| 14 | `/help` | no | works | `core/CommandRouter.kt` `helpText` | lists every verb with ⚡/🌐 |
| 15 | `/ai <prompt>` | yes | partial | `core/StreamingAsk.kt` + `core/AiClient.kt` | Gemini SSE, first sentence to TTS; Groq fallback |
| 16 | `/vision <question>` | yes | partial | `core/VisionClient.kt` + `core/DeviceController.kt` `visionScreen` | explicit errors: accessibility off / blocked app / no key / 429·502 fallback |
| 17 | `/news [topic]` | yes | works | `core/News.kt` fetchTitles + `AiClient.ask` | Google News RSS, no key |
| 18 | `/quiz <topic>` | yes | partial | `core/QuizMode.kt` | 2–3 questions, spoken grading |
| 19 | `/hub` | yes | partial | `core/HubClient.kt` `status` | needs the Node hub reachable on HUB_WEBHOOK_URL |
| 20 | WhatsApp — hub (Baileys) | yes | partial | `hub/src/index.js` | pairing by phone number via `requestPairingCode`, auth_info/ git-ignored |
| 21 | WhatsApp — Android fallback | no | partial | `service/YaleemNotificationService.kt` | RemoteInput `.yaleem <cmd>`; no .ogg download, no proactive send |
| 22 | Telegram / Instagram / X / Gmail / SMS notifications | no | partial | `service/YaleemNotificationService.kt` `MONITORED_PACKAGES` | read + in-place reply where the app offers RemoteInput |
| 23 | Gmail API (read/draft/send, unread) | yes | not wired | Keys tab stores the OAuth client; no Gmail client class yet | needs OAuth2 consent screen + token refresh |
| 24 | Google Calendar sync | yes | not wired | local CalendarContract only (`core/CalendarBridge.kt`) | remote sync needs the same OAuth2 token |
| 25 | LinkedIn DMs / posting | — | blocked | `service/YaleemNotificationService.kt` | no free official API; notifications + RemoteInput only, no scraping |
| 26 | 1-shot wake word ("Yaleem!") | — | not wired | `core/WakeWordDetector.kt` `detect()` returns false | no openWakeWord/Sherpa-ONNX model bundled; mic loop uses SpeechRecognizer |
| 27 | Follow-up window (B2) | — | works | `core/FollowUpWindow.kt` | 10s default, clamped 8–12s |
| 28 | STOP-INTENT (B1) | — | works | `core/StopIntent.kt` | hard stop → TTS.stop(), buffer cleared, IDLE, "Okay." |

## Top gaps by user impact

1. **Wake-word model missing** — `WakeWordDetector.detect()` is a stub; the wake path relies on
   Android's SpeechRecognizer, which needs a network round trip on many ROMs. Ship an
   openWakeWord `.onnx`/`.tflite` model and run it in `WakeWordService`.
2. **Gmail API not implemented** — the biggest blueprint feature with zero code behind it.
3. **Latency numbers unmeasured on a device** — `core/Latency.kt` marks the six timestamps but no
   real device run has been recorded yet.
4. **`svc data enable`** — needs Shizuku; the Quick Settings fallback requires the user to tap.
5. **Google Calendar sync** — local CalendarContract works, OAuth2 mirror does not.
6. **Vision on 429/502** — falls back to Groq text only, so a screenshot cannot be described.
7. **Hub reachability** — needs a LAN-reachable host; background Android may drop the socket.
8. **Quiz grading** — depends on the model returning the exact `Q:/A:` shape.
9. **RemoteInput on some apps** — WhatsApp notifications without a reply action cannot be answered.
10. **Instrumented tests** — none; unit tests only cover pure-Kotlin logic.

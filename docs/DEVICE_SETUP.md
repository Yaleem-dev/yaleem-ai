# Yaleem device setup

Yaleem keeps a microphone service, a notification listener and an accessibility service
alive at the same time. Android kills all three unless the app is exempt from battery
management, so this is the one-time setup that makes the always-on parts actually stay on.

## 1. Install the APK

Download `yaleem-debug-apk` from the Actions tab of a green build and install it
(Settings -> Install unknown apps -> allow your browser).

## 2. Battery optimisation off (required)

Settings -> Apps -> Yaleem -> Battery -> **Unrestricted** (Android 12+: "No restrictions").
Without this, Doze suspends the wake-word service within minutes of the screen going off.

## 3. Autostart (OEM phones)

Xiaomi / Redmi / POCO: Security -> Permissions -> **Autostart** -> enable Yaleem.
Samsung: Battery -> Background usage limits -> add Yaleem to **Never sleeping apps**.
OnePlus / Realme / OPPO: Battery -> Battery optimisation -> Yaleem -> Don't optimise.

## 4. Lock the app in Recents

Open Yaleem, open the Recents view, tap the Yaleem card -> **Lock** (padlock).
This stops the "Clear all" button from killing the listener.

## 5. Grant the three services

| Service | Where | What it enables |
|---|---|---|
| Microphone | Yaleem -> Keys -> Voice -> Start listener | Wake word "Yaleem" |
| Notification access | Settings -> Notifications -> Device & app notifications -> Yaleem | Reading DMs, `.yaleem` shortcuts, >5 unread alert |
| Accessibility | Settings -> Accessibility -> Yaleem | `/ui home/back/recents/quick`, `/screen`, `/vision`, mobile-data tile |

After installing a new APK, **toggle Yaleem off and on again in Accessibility** - Android
keeps the old service capability until the service is re-bound.

## 6. After every reboot

Nothing listens until you tap, by design. Yaleem posts a silent high-priority card
**"Tap to wake Yaleem's ears"**; tapping it starts the microphone service directly (no app
window opens) and swaps it for a quiet ongoing badge. Timers and plan check-ins re-arm
themselves from the same boot broadcast.

## 7. Optional: hands-free unlocking

Yaleem cannot enter a PIN. Pair it with Android's **Extend Unlock** (Trusted Places or
On-body detection) so the screen is unlocked when you talk to it.

## 8. Optional: gesture-only typing UI

Set Yaleem as the default **Digital Assistant** app (corner swipe), or use Back Tap /
an accessibility Quick Ball, so the typing interface appears only when you ask for it.

## 9. Optional: Shizuku for silent mobile data

`/data` first tries `svc data enable` through a shell. That succeeds on a rooted phone or
when Shizuku is running and Yaleem is authorised. Without it, Yaleem falls back to opening
Quick Settings and tapping the "Mobile data" tile itself (needs Accessibility from step 5).

package com.yaleem.ai.core

import android.app.SearchManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.provider.AlarmClock
import android.provider.MediaStore
import android.view.KeyEvent
import com.yaleem.ai.data.MemoryDb
import com.yaleem.ai.data.SettingsStore
import com.yaleem.ai.service.YaleemAccessibilityService
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.Locale
import kotlin.coroutines.resume

/**
 * The offline half of Yaleem: things that touch the phone itself and return in
 * milliseconds. Every function here is synchronous except [screenshot], which waits
 * on the accessibility service callback.
 */
class DeviceController(private val context: Context) {

    private val db = MemoryDb.get(context)

    // -------------------------------------------------------------------- torch

    fun toggleTorch(): String {
        val cm = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
            ?: return "This phone exposes no camera service."
        val id = cm.cameraIdList.firstOrNull { cameraId ->
            cm.getCameraCharacteristics(cameraId)
                .get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
        } ?: return "No flash unit found on this device."

        val next = !torchOn
        return try {
            cm.setTorchMode(id, next)
            torchOn = next
            if (next) "Flashlight on." else "Flashlight off."
        } catch (e: Exception) {
            "Could not switch the flash: ${e.message}"
        }
    }

    // ------------------------------------------------------------------- volume

    fun volume(args: String): String {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            ?: return "No audio service on this device."
        val arg = args.trim().lowercase()
        val step = (am.getStreamMaxVolume(AudioManager.STREAM_MUSIC) / 5).coerceAtLeast(1)

        when {
            arg.isBlank() || arg == "status" -> Unit
            arg == "up" -> am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI)
            arg == "down" -> am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
            arg == "mute" || arg == "silent" -> {
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, AudioManager.FLAG_SHOW_UI)
                am.adjustStreamVolume(AudioManager.STREAM_RING, AudioManager.ADJUST_MUTE, 0)
            }
            arg == "unmute" -> {
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, AudioManager.FLAG_SHOW_UI)
                am.adjustStreamVolume(AudioManager.STREAM_RING, AudioManager.ADJUST_UNMUTE, 0)
            }
            arg.toIntOrNull() != null -> {
                val pct = arg.toInt().coerceIn(0, 100)
                val target = (am.getStreamMaxVolume(AudioManager.STREAM_MUSIC) * pct) / 100
                am.setStreamVolume(AudioManager.STREAM_MUSIC, target, AudioManager.FLAG_SHOW_UI)
            }
            arg.startsWith("+") -> am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI)
            arg.startsWith("-") -> am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
            else -> return "Volume: I understand /volume up, down, mute, unmute, or a number 0-100."
        }

        val now = am.getStreamVolume(AudioManager.STREAM_MUSIC)
        val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val pct = if (max == 0) 0 else (now * 100) / max
        val muted = am.isStreamMute(AudioManager.STREAM_MUSIC) || am.isStreamMute(AudioManager.STREAM_RING)
        return "Media volume $pct% ($now/$max)" + if (muted) " · ringer muted" else ""
    }

    // ------------------------------------------------------------------ battery

    fun battery(): String {
        val bm = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
            ?: return "No battery service on this device."
        val level = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        val charging = bm.isCharging
        val chargingState = if (charging) "charging" else "on battery"
        return "Battery $level% · $chargingState"
    }

    // ---------------------------------------------------------------- open an app

    @Suppress("DEPRECATION")
    fun openApp(query: String): String {
        val q = query.trim()
        if (q.isEmpty()) return "Tell me which app: /open WhatsApp"
        val pm = context.packageManager
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)

        val installed = pm.queryIntentActivities(launcher, 0)

        // The spoken name first, then every alias it is known by: "wa business" →
        // "WhatsApp Business", "trading view" → "TradingView".
        val names = listOf(q) + aliasTargets(q)
        var packageName: String? = null
        for (name in names) {
            val match = installed.firstOrNull { info ->
                info.loadLabel(pm).toString().trim().equals(name, ignoreCase = true)
            } ?: installed.firstOrNull { info ->
                info.loadLabel(pm).toString().contains(name, ignoreCase = true)
            }
            packageName = match?.activityInfo?.packageName
                ?: name.takeIf { it.contains('.') && pm.getLaunchIntentForPackage(it) != null }
            if (packageName != null) break
        }

        val resolved = packageName ?: return "No installed app matches \"$q\"."
        val intent = pm.getLaunchIntentForPackage(resolved)
            ?: return "Package $resolved has no launch activity."
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            context.startActivity(intent)
            val label = runCatching { pm.getApplicationLabel(pm.getApplicationInfo(resolved, 0)).toString() }
                .getOrDefault(resolved)
            "Opened $label."
        } catch (e: Exception) {
            "Could not launch $resolved: ${e.message}"
        }
    }

    /**
     * Spoken names → what the launcher actually calls the app or its package.
     *
     * "WhatsApp Business" is labelled "WA Business" on some phones and "WhatsApp
     * Business" on others, "TradingView" is one word on the launcher, and people say
     * "trading view", "wa business", "insta", "tv chart". Matching only the literal
     * query is why those launches used to fail.
     */
    private fun aliasTargets(query: String): List<String> {
        val key = query.lowercase(Locale.US).replace(Regex("[^a-z0-9]+"), " ").trim()
            .replace(Regex("\\s+"), " ")
        val compact = key.replace(" ", "")
        return when {
            key == "whatsapp business" || compact == "whatsappbusiness" ||
                key == "wa business" || compact == "wabusiness" ||
                key == "whatsapp biz" || compact == "whatsappbiz" ||
                key == "business whatsapp" || key == "whatsapp for business" ->
                listOf("WhatsApp Business", "WA Business", "com.whatsapp.w4b")
            key == "whatsapp" || key == "whats app" || compact == "whatsapp" || key == "wa" ||
                key == "whatsap" ->
                listOf("WhatsApp", "com.whatsapp")
            key == "tradingview" || key == "trading view" || compact == "tradingview" ||
                key == "trading veiw" || key == "tv chart" ->
                listOf("TradingView", "com.tradingview.tradingviewapp")
            key == "instagram" || key == "insta" || key == "ig" ->
                listOf("Instagram", "com.instagram.android")
            key == "telegram" || key == "tg" -> listOf("Telegram", "org.telegram.messenger")
            key == "gmail" || key == "google mail" || key == "mail" ->
                listOf("Gmail", "com.google.android.gm")
            key == "spotify" -> listOf("Spotify", "com.spotify.music")
            key == "youtube" || key == "you tube" -> listOf("YouTube", "com.google.android.youtube")
            key == "chrome" || key == "google chrome" -> listOf("Chrome", "com.android.chrome")
            key == "x" || key == "twitter" -> listOf("X", "Twitter", "com.twitter.android")
            key == "linkedin" -> listOf("LinkedIn", "com.linkedin.android")
            key == "maps" || key == "google maps" ->
                listOf("Maps", "Google Maps", "com.google.android.apps.maps")
            key == "play store" || key == "google play" || key == "playstore" ->
                listOf("Google Play Store", "Play Store", "com.android.vending")
            key == "photos" || key == "gallery" || key == "google photos" ->
                listOf("Photos", "Gallery", "Google Photos")
            key == "phone" || key == "dialer" -> listOf("Phone", "Dialer")
            key == "messages" || key == "sms" || key == "texts" -> listOf("Messages", "SMS")
            key == "camera" -> listOf("Camera")
            key == "settings" -> listOf("Settings")
            key == "clock" || key == "alarms" -> listOf("Clock", "Alarms")
            else -> emptyList()
        }
    }

    // ----------------------------------------------------------- timers & alarms

    /**
     * /timer 20 · /timer 5m · /timer 30s — hands the duration to the phone's own Clock
     * app through AlarmClock.ACTION_SET_TIMER. AlarmClock.EXTRA_LENGTH is in *seconds*,
     * so a bare number is read as minutes (the /timer 20 habit) and converted here.
     * EXTRA_SKIP_UI is false, so Clock shows the running timer for the user to confirm.
     * Success is reported only if startActivity returned; every failure is returned
     * verbatim instead of falling through as an empty reply.
     */
    fun setTimer(durationArg: String, label: String): String {
        val rawArg = durationArg.trim()
        if (rawArg.isEmpty()) {
            return "How long? /timer 20 (minutes), /timer 5m or /timer 30s."
        }

        val seconds = parseDurationSeconds(rawArg)
            ?: return "\"$rawArg\" isn't a duration I understand. Try /timer 20 (minutes), /timer 5m or /timer 30s."
        if (seconds <= 0) return "The timer has to be at least one second."

        val title = label.trim().ifEmpty { "Yaleem timer" }
        val intent = Intent(AlarmClock.ACTION_SET_TIMER).apply {
            putExtra(AlarmClock.EXTRA_LENGTH, seconds)
            putExtra(AlarmClock.EXTRA_MESSAGE, title)
            putExtra(AlarmClock.EXTRA_SKIP_UI, false)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

        return try {
            context.startActivity(intent)
            "Timer for ${describeDuration(seconds)} handed to Clock — $title. Confirm it there."
        } catch (e: ActivityNotFoundException) {
            "No Clock app answered AlarmClock.ACTION_SET_TIMER: ${e.message}"
        } catch (e: SecurityException) {
            "The system refused to open the Clock app: ${e.message}"
        } catch (e: Exception) {
            "Could not open the Clock app: ${e.message ?: e::class.java.simpleName}"
        }
    }

    /** "30s" / "5m" / "2h" / "20" (minutes) → seconds, or null when unparseable. */
    private fun parseDurationSeconds(raw: String): Int? {
        val match = Regex("^(\\d+)([smh]?)$").find(raw.trim().lowercase()) ?: return null
        val amount = match.groupValues[1].toIntOrNull() ?: return null
        return when (match.groupValues[2]) {
            "s" -> amount
            "h" -> amount * 3600
            else -> amount * 60 // "m" and a bare number both mean minutes
        }
    }

    private fun describeDuration(seconds: Int): String = when {
        seconds % 3600 == 0 -> "${seconds / 3600}h"
        seconds % 60 == 0 -> "${seconds / 60}m"
        else -> "${seconds}s"
    }

    /**
     * /alarm HH:MM — hands the request to the phone's real Clock app through
     * AlarmClock.ACTION_SET_ALARM rather than arming a private alarm of our own.
     * EXTRA_SKIP_UI is false, so Clock shows its set screen for the user to confirm.
     * Success is reported only if startActivity actually returned; anything it throws is
     * returned verbatim as the failure reason.
     */
    fun setAlarm(timeArg: String, label: String): String {
        val parts = timeArg.trim().split(":")
        val hour = parts.getOrNull(0)?.toIntOrNull()
        val minute = parts.getOrNull(1)?.toIntOrNull()
        if (hour == null || minute == null || hour !in 0..23 || minute !in 0..59) {
            return "Give me a time like 06:30 — /alarm 06:30 gym"
        }

        val title = label.trim().ifEmpty { "Yaleem alarm" }
        val intent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
            putExtra(AlarmClock.EXTRA_HOUR, hour)
            putExtra(AlarmClock.EXTRA_MINUTES, minute)
            putExtra(AlarmClock.EXTRA_MESSAGE, title)
            putExtra(AlarmClock.EXTRA_SKIP_UI, false)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

        val stamp = String.format(Locale.getDefault(), "%02d:%02d", hour, minute)
        return try {
            context.startActivity(intent)
            "Alarm $stamp handed to Clock — $title. Confirm it there."
        } catch (e: ActivityNotFoundException) {
            "No Clock app answered AlarmClock.ACTION_SET_ALARM: ${e.message}"
        } catch (e: SecurityException) {
            "The system refused to open the Clock app: ${e.message}"
        } catch (e: Exception) {
            "Could not open the Clock app: ${e.message ?: e::class.java.simpleName}"
        }
    }

    // ------------------------------------------------------------------ music

    /**
     * "play <song>" / "switch song to <query>".
     *
     * Three attempts, in order, each of which really happens on this phone:
     *  1. Spotify's search deep link, if the package is installed;
     *  2. the platform's play-from-search intent, which any assistant/media app may claim;
     *  3. a media PLAY key event to whatever session owns the audio right now.
     *
     * The reply always says which one worked (or that none could) — it never claims a
     * song is playing when nothing was started.
     */
    fun playSong(query: String): String {
        val song = query.trim()
        if (song.isEmpty()) return "What should I play?"
        val pm = context.packageManager

        // 1. Spotify search deep link.
        val spotifyInstalled = runCatching { pm.getPackageInfo(SPOTIFY_PACKAGE, 0) }.isSuccess
        if (spotifyInstalled) {
            val deepLink = Intent(Intent.ACTION_VIEW, Uri.parse("spotify:search:${Uri.encode(song)}")).apply {
                setPackage(SPOTIFY_PACKAGE)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (startSafely(deepLink)) {
                return "Searched Spotify for \"$song\" — tap the track to play it."
            }
            val main = pm.getLaunchIntentForPackage(SPOTIFY_PACKAGE)
            if (main != null) {
                main.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                if (startSafely(main)) {
                    return "Opened Spotify for \"$song\" — search it there (the deep link was refused)."
                }
            }
        }

        // 2. Platform play-from-search — any installed media app may handle it.
        val playFromSearch = Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH).apply {
            putExtra(MediaStore.EXTRA_MEDIA_FOCUS, "vnd.android.cursor.item/audio")
            putExtra(SearchManager.QUERY, song)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (startSafely(playFromSearch)) {
            return "Asked the default music app to play \"$song\"."
        }

        // 3. Media button: play/pause on whatever session owns the audio right now.
        val keysSent = sendMediaKey(KeyEvent.KEYCODE_MEDIA_PLAY)
        return if (keysSent) {
            "No Spotify or search handler on this phone. I sent PLAY to the current media session instead, " +
                "so the last track will resume — I can't pick \"$song\" by name without Spotify."
        } else {
            "I couldn't play \"$song\": Spotify isn't installed, no app answered the search intent, " +
                "and the media key was refused. Install Spotify or start a player manually."
        }
    }

    private fun startSafely(intent: Intent): Boolean = try {
        context.startActivity(intent)
        true
    } catch (e: ActivityNotFoundException) {
        false
    } catch (e: SecurityException) {
        false
    } catch (e: Exception) {
        false
    }

    private fun sendMediaKey(keyCode: Int): Boolean {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false
        return try {
            am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
            am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
            true
        } catch (e: Exception) {
            false
        }
    }

    // ------------------------------------------------------ accessibility actions

    fun uiAction(action: String): String {
        val service = YaleemAccessibilityService.instance
            ?: return "Accessibility is off. Enable Yaleem in Settings → Accessibility, then try again."
        return service.performUiAction(action.trim().lowercase())
    }

    /**
     * /vision <question> — capture the screen, then ask Gemini about it.
     *
     * The capture itself refuses a blocked app (banking, wallet, crypto, password managers)
     * before a pixel is taken, so the refusal message comes from the accessibility service
     * and nothing is uploaded.
     */
    suspend fun visionScreen(question: String): String {
        val service = YaleemAccessibilityService.instance
            ?: return "Accessibility is off. Enable Yaleem in Settings → Accessibility to use screen vision."
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            return "Screen capture through accessibility needs Android 11 or newer."
        }

        val shot = suspendCancellableCoroutine<Result<YaleemAccessibilityService.SavedScreenshot>> { cont ->
            service.captureScreenshot { result -> if (cont.isActive) cont.resume(result) }
        }

        val saved = shot.getOrElse { error ->
            return "Screen vision refused: ${error.message ?: error::class.java.simpleName}"
        }

        val bytes = runCatching {
            context.contentResolver.openInputStream(Uri.parse(saved.uri))?.use { it.readBytes() }
        }.getOrNull()
        if (bytes == null || bytes.isEmpty()) return "Screen vision failed: could not read the captured PNG."

        return VisionClient.describe(SettingsStore(context), question, bytes)
    }

    suspend fun screenshot(): String {
        val service = YaleemAccessibilityService.instance
            ?: return "Accessibility is off. Enable Yaleem in Settings → Accessibility to use screen vision."
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            return "Screen capture through accessibility needs Android 11 or newer."
        }
        return suspendCancellableCoroutine { cont ->
            service.captureScreenshot { result ->
                val text = result.fold(
                    onSuccess = { shot ->
                        db.addInbound("screen", "Screenshot", shot.uri)
                        val kb = if (shot.sizeBytes >= 0) " (${shot.sizeBytes / 1024} KB)" else ""
                        "Screenshot saved to ${shot.path}$kb\n${shot.uri}"
                    },
                    onFailure = { error -> "Screenshot failed: ${error.message}" }
                )
                if (cont.isActive) cont.resume(text)
            }
        }
    }

    companion object {
        private const val SPOTIFY_PACKAGE = "com.spotify.music"

        @Volatile
        private var torchOn: Boolean = false
    }
}

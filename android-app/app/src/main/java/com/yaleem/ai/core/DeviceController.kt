package com.yaleem.ai.core

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.os.BatteryManager
import android.os.Build
import android.provider.AlarmClock
import com.yaleem.ai.data.MemoryDb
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

        val match = pm.queryIntentActivities(launcher, 0).firstOrNull { info ->
            info.loadLabel(pm).toString().trim().equals(q, ignoreCase = true)
        } ?: pm.queryIntentActivities(launcher, 0).firstOrNull { info ->
            info.loadLabel(pm).toString().contains(q, ignoreCase = true)
        }

        val packageName = match?.activityInfo?.packageName
            ?: q.takeIf { it.contains('.') && pm.getLaunchIntentForPackage(it) != null }
            ?: return "No installed app matches \"$q\"."

        val intent = pm.getLaunchIntentForPackage(packageName)
            ?: return "Package $packageName has no launch activity."
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            context.startActivity(intent)
            val label = runCatching { pm.getApplicationLabel(pm.getApplicationInfo(packageName, 0)).toString() }
                .getOrDefault(packageName)
            "Opened $label."
        } catch (e: Exception) {
            "Could not launch $packageName: ${e.message}"
        }
    }

    // ----------------------------------------------------------- timers & alarms

    fun setTimer(minutesArg: String, label: String): String {
        val minutes = minutesArg.trim().toIntOrNull()
            ?: return "How many minutes? /timer 25 deep work"
        if (minutes <= 0) return "The timer has to be at least one minute."
        val at = System.currentTimeMillis() + minutes * 60_000L
        val title = label.trim().ifEmpty { "Timer" }
        val id = db.addReminder(at, title, "Timer finished")
        Reminders.arm(context, id, at, title, "Timer finished")
        return "Timer set for $minutes min" + if (label.isBlank()) "" else " — $title"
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

    // ------------------------------------------------------ accessibility actions

    fun uiAction(action: String): String {
        val service = YaleemAccessibilityService.instance
            ?: return "Accessibility is off. Enable Yaleem in Settings → Accessibility, then try again."
        return service.performUiAction(action.trim().lowercase())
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
        @Volatile
        private var torchOn: Boolean = false
    }
}

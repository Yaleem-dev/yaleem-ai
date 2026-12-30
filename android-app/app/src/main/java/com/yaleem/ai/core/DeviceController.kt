package com.yaleem.ai.core

import android.app.AlarmManager
import android.content.Context
import android.content.Intent
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.os.BatteryManager
import android.os.Build
import com.yaleem.ai.data.MemoryDb
import com.yaleem.ai.service.YaleemAccessibilityService
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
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

    fun setAlarm(timeArg: String, label: String): String {
        val parts = timeArg.trim().split(":")
        val hour = parts.getOrNull(0)?.toIntOrNull()
        val minute = parts.getOrNull(1)?.toIntOrNull()
        if (hour == null || minute == null || hour !in 0..23 || minute !in 0..59) {
            return "Give me a time like 06:30 — /alarm 06:30 gym"
        }

        val cal = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, hour)
            set(Calendar.MINUTE, minute)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
            if (timeInMillis <= System.currentTimeMillis()) add(Calendar.DAY_OF_YEAR, 1)
        }
        val at = cal.timeInMillis
        val title = label.trim().ifEmpty { "Alarm" }
        val id = db.addReminder(at, title, "Alarm")
        Reminders.arm(context, id, at, title, "Alarm")

        val stamp = SimpleDateFormat("EEE HH:mm", Locale.getDefault()).format(Date(at))
        val exact = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            (context.getSystemService(Context.ALARM_SERVICE) as AlarmManager).canScheduleExactAlarms()
        return "Alarm set for $stamp — $title" + if (exact) "" else " (inexact: exact-alarm permission is off)"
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
                    onSuccess = { file ->
                        db.addInbound("screen", "Screenshot", file.absolutePath)
                        "Screenshot saved: ${file.name} (${file.length() / 1024} KB)"
                    },
                    onFailure = { error -> "Screenshot failed: ${error.message}" }
                )
                if (cont.isActive) cont.resume(text)
            }
        }
    }

    fun exportScreenshotDir(): File = File(context.filesDir, "screens").apply { mkdirs() }

    companion object {
        @Volatile
        private var torchOn: Boolean = false
    }
}

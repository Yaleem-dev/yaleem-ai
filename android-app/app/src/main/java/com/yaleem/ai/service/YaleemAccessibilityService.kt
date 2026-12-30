package com.yaleem.ai.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.graphics.Bitmap
import android.os.Build
import android.util.Log
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import androidx.annotation.RequiresApi
import java.io.File
import java.io.FileOutputStream

/**
 * Gives Yaleem the global buttons: home, back, recents, the quick-settings shade
 * (where mobile data is toggled) and, on Android 11+, a real screen grab.
 *
 * Only the actions below are implemented — no window scraping, no text reading.
 */
class YaleemAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this

        // Keep the service alive through config changes and pick up the capabilities
        // declared in res/xml/accessibility_service_config.xml.
        val info = serviceInfo ?: AccessibilityServiceInfo()
        info.eventTypes = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
        info.feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC
        info.flags = info.flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        info.notificationTimeout = 100
        serviceInfo = info
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Deliberately quiet: Yaleem reacts to commands, it does not watch the screen.
    }

    override fun onInterrupt() = Unit

    /** Maps a router verb onto a global action. Returns the sentence shown in chat. */
    fun performUiAction(action: String): String {
        val globalAction = when (action) {
            "home" -> GLOBAL_ACTION_HOME
            "back" -> GLOBAL_ACTION_BACK
            "recents", "recent" -> GLOBAL_ACTION_RECENTS
            "notifications", "shade" -> GLOBAL_ACTION_NOTIFICATIONS
            "quick", "quick settings", "settings", "data" -> GLOBAL_ACTION_QUICK_SETTINGS
            "power", "power menu" -> GLOBAL_ACTION_POWER_DIALOG
            "lock", "lock screen" -> GLOBAL_ACTION_LOCK_SCREEN
            else -> return "Unknown action \"$action\" — try home, back, recents, quick, notifications."
        }
        val ok = performGlobalAction(globalAction)
        return if (ok) {
            when (action) {
                "quick", "quick settings", "settings" -> "Quick settings open — mobile data is the second tile."
                "data" -> "Quick settings open — tap the mobile data tile to go online."
                else -> "Done: $action."
            }
        } else {
            "The system refused \"$action\" (it may not exist on this Android version)."
        }
    }

    /**
     * Android 11+ screen capture through accessibility. The PNG lands in
     * filesDir/screens and the caller gets a Result with the file or the failure.
     */
    fun captureScreenshot(onResult: (Result<File>) -> Unit) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            onResult(Result.failure(IllegalStateException("Screen capture needs Android 11+")))
            return
        }
        captureScreenshotR(onResult)
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun captureScreenshotR(onResult: (Result<File>) -> Unit) {
        try {
            takeScreenshot(
                Display.DEFAULT_DISPLAY,
                mainExecutor,
                object : AccessibilityService.TakeScreenshotCallback {
                    override fun onSuccess(screenshot: AccessibilityService.ScreenshotResult) {
                        try {
                            val bitmap = Bitmap.wrapHardwareBuffer(
                                screenshot.hardwareBuffer,
                                screenshot.colorSpace
                            ) ?: throw IllegalStateException("empty screenshot buffer")
                            val dir = File(filesDir, "screens").apply { mkdirs() }
                            val file = File(dir, "yaleem-${System.currentTimeMillis()}.png")
                            FileOutputStream(file).use { out ->
                                bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
                            }
                            bitmap.recycle()
                            screenshot.hardwareBuffer.close()
                            onResult(Result.success(file))
                        } catch (e: Exception) {
                            Log.w(TAG, "screenshot encode failed", e)
                            onResult(Result.failure(e))
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        onResult(Result.failure(IllegalStateException("screenshot error code $errorCode")))
                    }
                }
            )
        } catch (e: Exception) {
            onResult(Result.failure(e))
        }
    }

    companion object {
        private const val TAG = "YaleemA11y"

        @Volatile
        var instance: YaleemAccessibilityService? = null
            private set

        /** Convenience for the ViewModel: is the accessibility service bound right now? */
        fun isRunning(): Boolean = instance != null
    }
}

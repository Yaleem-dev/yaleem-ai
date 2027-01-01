package com.yaleem.ai.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ContentValues
import android.graphics.Bitmap
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Log
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.annotation.RequiresApi
import com.yaleem.ai.core.PrivacyBlocklist
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Gives Yaleem the global buttons: home, back, recents, the quick-settings shade
 * (where mobile data is toggled) and, on Android 11+, a real screen grab.
 *
 * Only the actions below are implemented — no window scraping, no text reading.
 */
class YaleemAccessibilityService : AccessibilityService() {

    private val main = Handler(Looper.getMainLooper())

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
     * Method B for turning mobile data on: open Quick Settings, find the "Mobile data" tile
     * by its label and tap it, then close the shade. Blocking — call it from a background
     * thread; it posts the taps to the main looper and waits for the result.
     *
     * Returns true only when a tile was found and its click was accepted.
     */
    fun toggleMobileDataTile(): Boolean {
        val latch = CountDownLatch(1)
        val clicked = AtomicBoolean(false)

        main.post {
            try {
                if (!performGlobalAction(GLOBAL_ACTION_QUICK_SETTINGS)) {
                    latch.countDown()
                    return@post
                }
                main.postDelayed({
                    try {
                        val root = windows.firstOrNull()?.root ?: rootInActiveWindow
                        val tile = findByLabel(root, DATA_TILE_LABELS, 0)
                        clicked.set(tile != null && clickSelfOrParent(tile))
                    } catch (e: Exception) {
                        Log.w(TAG, "data tile lookup failed", e)
                    } finally {
                        // Close the shade whether or not the tap landed.
                        main.postDelayed({ performGlobalAction(GLOBAL_ACTION_BACK) }, SHADE_CLOSE_DELAY_MS)
                        latch.countDown()
                    }
                }, SHADE_OPEN_DELAY_MS)
            } catch (e: Exception) {
                Log.w(TAG, "quick settings failed", e)
                latch.countDown()
            }
        }

        runCatching { latch.await(SHADE_TIMEOUT_SEC, TimeUnit.SECONDS) }
        return clicked.get()
    }

    /** Depth-first search for a node whose text or content description names the tile. */
    private fun findByLabel(
        node: AccessibilityNodeInfo?,
        labels: List<String>,
        depth: Int
    ): AccessibilityNodeInfo? {
        val current = node ?: return null
        if (depth > MAX_TREE_DEPTH) return null
        val haystack = (current.text?.toString().orEmpty() + " " +
            current.contentDescription?.toString().orEmpty()).lowercase()
        if (labels.any { label -> haystack.contains(label) }) return current
        for (index in 0 until current.childCount) {
            val found = findByLabel(current.getChild(index), labels, depth + 1)
            if (found != null) return found
        }
        return null
    }

    /** Tiles are often a label inside a clickable container — walk up a few parents. */
    private fun clickSelfOrParent(node: AccessibilityNodeInfo?): Boolean {
        var current = node
        var hops = 0
        while (current != null && hops <= MAX_CLICK_UP) {
            if (current.isClickable && current.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
            current = current.parent
            hops++
        }
        return false
    }

    /** Where a captured frame ended up — readable path plus the content URI. */
    data class SavedScreenshot(
        val path: String,
        val uri: String,
        val sizeBytes: Long
    )

    /**
     * Android 11+ screen capture through accessibility. The PNG goes to the public
     * Gallery — MediaStore `Pictures/Yaleem` on Android 10+, the classic
     * Environment.getExternalStoragePublicDirectory(Pictures)/Yaleem below that — so it
     * lands in the user's photos app instead of hiding in app-private storage.
     */
    fun captureScreenshot(onResult: (Result<SavedScreenshot>) -> Unit) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            onResult(Result.failure(IllegalStateException("Screen capture needs Android 11+")))
            return
        }
        // The one rule that outranks convenience: never capture a blocked app's screen.
        val active = runCatching { rootInActiveWindow?.packageName?.toString().orEmpty() }.getOrDefault("")
        if (PrivacyBlocklist.isBlockedPackage(active)) {
            onResult(
                Result.failure(
                    SecurityException(
                        "refused — $active is on Yaleem's banking/wallet blocklist, so the screen was not captured"
                    )
                )
            )
            return
        }
        captureScreenshotR(onResult)
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun captureScreenshotR(onResult: (Result<SavedScreenshot>) -> Unit) {
        try {
            takeScreenshot(
                Display.DEFAULT_DISPLAY,
                mainExecutor,
                object : AccessibilityService.TakeScreenshotCallback {
                    override fun onSuccess(screenshot: AccessibilityService.ScreenshotResult) {
                        val buffer = screenshot.hardwareBuffer
                        try {
                            val bitmap = Bitmap.wrapHardwareBuffer(buffer, screenshot.colorSpace)
                                ?: throw IllegalStateException("empty screenshot buffer")
                            val saved = try {
                                saveScreenshot(bitmap, "yaleem-${System.currentTimeMillis()}.png")
                            } finally {
                                bitmap.recycle()
                            }
                            onResult(Result.success(saved))
                        } catch (e: Exception) {
                            Log.w(TAG, "screenshot save failed", e)
                            onResult(Result.failure(e))
                        } finally {
                            runCatching { buffer.close() }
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

    // ------------------------------------------------------------- gallery write

    private fun saveScreenshot(bitmap: Bitmap, name: String): SavedScreenshot =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                saveToMediaStore(bitmap, name)
            } catch (e: Exception) {
                // Some OEM ROMs reject the insert or hand back no stream — fall back to
                // the classic public directory so /screen still produces a file.
                Log.w(TAG, "MediaStore write failed, using public dir: ${e.message}")
                saveToPublicDir(bitmap, name)
            }
        } else {
            saveToPublicDir(bitmap, name)
        }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun saveToMediaStore(bitmap: Bitmap, name: String): SavedScreenshot {
        val resolver = contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, MIME_PNG)
            put(MediaStore.Images.Media.RELATIVE_PATH, GALLERY_RELATIVE_PATH)
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("MediaStore refused the insert")

        try {
            val stream = resolver.openOutputStream(uri)
                ?: throw IllegalStateException("MediaStore returned no output stream")
            stream.use { out ->
                if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) {
                    throw IllegalStateException("PNG encode failed")
                }
            }
            val publish = ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }
            resolver.update(uri, publish, null, null)

            val size = runCatching {
                resolver.openFileDescriptor(uri, "r")?.use { it.statSize }
            }.getOrNull() ?: -1L

            return SavedScreenshot("$GALLERY_RELATIVE_PATH/$name", uri.toString(), size)
        } catch (e: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            throw e
        }
    }

    @Suppress("DEPRECATION")
    private fun saveToPublicDir(bitmap: Bitmap, name: String): SavedScreenshot {
        val dir = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES),
            GALLERY_FOLDER
        )
        if (!dir.exists() && !dir.mkdirs()) {
            throw IllegalStateException("could not create ${dir.absolutePath}")
        }
        val file = File(dir, name)
        FileOutputStream(file).use { out ->
            if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) {
                throw IllegalStateException("PNG encode failed")
            }
        }
        MediaScannerConnection.scanFile(this, arrayOf(file.absolutePath), arrayOf(MIME_PNG), null)
        return SavedScreenshot(file.absolutePath, Uri.fromFile(file).toString(), file.length())
    }

    companion object {
        private const val TAG = "YaleemA11y"

        /** Gallery folder name — the tail of both storage paths. */
        const val GALLERY_FOLDER = "Yaleem"
        const val GALLERY_RELATIVE_PATH = "Pictures/Yaleem"
        private const val MIME_PNG = "image/png"

        @Volatile
        var instance: YaleemAccessibilityService? = null
            private set

        /** What the Quick Settings tile is called on stock Android and common ROMs. */
        private val DATA_TILE_LABELS = listOf(
            "mobile data", "cellular data", "mobile network", "mobile data 2"
        )

        private const val MAX_TREE_DEPTH = 12
        private const val MAX_CLICK_UP = 4
        private const val SHADE_OPEN_DELAY_MS = 450L
        private const val SHADE_CLOSE_DELAY_MS = 350L
        private const val SHADE_TIMEOUT_SEC = 3L

        /** Convenience for the ViewModel: is the accessibility service bound right now? */
        fun isRunning(): Boolean = instance != null
    }
}

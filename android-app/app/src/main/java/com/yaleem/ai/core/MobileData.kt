package com.yaleem.ai.core

import android.content.Context
import android.provider.Settings
import com.yaleem.ai.service.YaleemAccessibilityService
import java.util.concurrent.TimeUnit

/**
 * Turning mobile data on when a task needs it — the blueprint's two methods, in cost order.
 *
 * Method A: the `svc data enable` shell command. Silent and instant when the phone allows
 * it (Shizuku-enabled shell, or root). It is tried first and its refusal is checked, so a
 * silent "Permission denied" never looks like success.
 *
 * Method B: the accessibility service opens Quick Settings, finds the "Mobile data" tile
 * by its label and taps it. No extra apps, works on stock Android.
 *
 * Both paths are verified the only way that matters: wait for a real connection. If the
 * phone still reports no internet, the reply says so instead of claiming success.
 */
object MobileData {

    data class Outcome(val enabled: Boolean, val message: String)

    /** True when the radio is in airplane mode — the cellular side cannot come up. */
    fun isAirplaneModeOn(context: Context): Boolean = runCatching {
        Settings.Global.getInt(context.contentResolver, Settings.Global.AIRPLANE_MODE_ON, 0) == 1
    }.getOrDefault(false)

    /**
     * Blocking: call from Dispatchers.IO. Never call on the main thread — the tile tap is
     * posted to the main looper and waited for.
     */
    fun enable(context: Context): Outcome {
        if (Network.isOnline(context)) return Outcome(true, "You're already online.")

        if (isAirplaneModeOn(context)) {
            return Outcome(
                false,
                "Airplane mode is on, so the cellular radio is off. Turn airplane mode off and ask me again."
            )
        }

        // Method A.
        if (runSvcDataEnable() && awaitOnline(context, SHELL_WAIT_MS)) {
            return Outcome(true, "Mobile data is on (svc data enable) — running your task now.")
        }

        // Method B.
        val service = YaleemAccessibilityService.instance
            ?: return Outcome(
                false,
                "I couldn't switch data on: svc data enable was refused and accessibility is off, " +
                    "so I can't tap the Quick Settings tile. Enable Yaleem in Settings → Accessibility, " +
                    "or turn mobile data on by hand."
            )
        val tapped = service.toggleMobileDataTile()
        if (!tapped) {
            return Outcome(
                false,
                "I opened Quick Settings but couldn't find a \"Mobile data\" tile to tap. " +
                    "Turn it on by hand and send the command again."
            )
        }
        if (awaitOnline(context, TILE_WAIT_MS)) {
            return Outcome(true, "Mobile data is on (tapped the Quick Settings tile) — running your task now.")
        }
        return Outcome(
            false,
            "I tapped the data tile but the phone still reports no connection. " +
                "Check the SIM, data allowance, or that mobile data is allowed while roaming."
        )
    }

    /** Polls until a real INTERNET capability shows up, or the budget runs out. */
    fun awaitOnline(context: Context, timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (Network.isOnline(context)) return true
            runCatching { Thread.sleep(POLL_MS) }
        }
        return Network.isOnline(context)
    }

    /**
     * `svc data enable`. Returns true only when the process finished cleanly and its output
     * carries no permission/syntax complaint — an exit code on its own is not proof.
     */
    private fun runSvcDataEnable(): Boolean = try {
        val process = ProcessBuilder("sh", "-c", "svc data enable")
            .redirectErrorStream(true)
            .start()
        val finished = process.waitFor(SHELL_TIMEOUT_SEC, TimeUnit.SECONDS)
        val output = runCatching { process.inputStream.bufferedReader().readText() }.getOrDefault("")
        if (!finished) runCatching { process.destroy() }
        val refused = REFUSALS.any { output.contains(it, ignoreCase = true) }
        finished && !refused
    } catch (e: Exception) {
        false
    }

    private const val SHELL_TIMEOUT_SEC = 3L
    private const val SHELL_WAIT_MS = 4_000L
    private const val TILE_WAIT_MS = 6_000L
    private const val POLL_MS = 250L

    private val REFUSALS = listOf("permission", "denied", "not found", "inaccessible", "usage:")
}

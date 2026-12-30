package com.yaleem.ai.core

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.RemoteInput
import com.yaleem.ai.MainActivity
import com.yaleem.ai.R
import com.yaleem.ai.receiver.YaleemRemoteInputReceiver

/**
 * Every notification Yaleem posts: the wake-word prompt after a reboot, the control
 * notification that listens for a finer-top ".yaleem <prompt>" reply, and command results.
 */
object YaleemNotifier {

    const val CHANNEL_CONTROL = "yaleem_control"
    const val CHANNEL_INBOUND = "yaleem_inbound"
    const val CHANNEL_LISTENING = "yaleem_listening"

    const val ID_WAKE = 1001
    const val ID_REPLY = 1002
    const val ID_RESULT = 1003
    const val ID_LISTENING = 1004

    const val KEY_REPLY_TEXT = "yaleem_reply_text"
    const val ACTION_REPLY = "com.yaleem.ai.action.REMOTE_REPLY"
    const val EXTRA_START_WAKE = "start_wake"

    fun ensureChannels(context: Context) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val control = NotificationChannel(
            CHANNEL_CONTROL,
            "Yaleem control",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "Quick-launch and reply prompts for Yaleem."
        }
        val inbound = NotificationChannel(
            CHANNEL_INBOUND,
            "Yaleem answers",
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            description = "Results of commands you typed into Yaleem."
        }
        val listening = NotificationChannel(
            CHANNEL_LISTENING,
            "Yaleem is listening",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Ongoing notification while the microphone is open."
            setShowBadge(false)
        }
        nm.createNotificationChannel(control)
        nm.createNotificationChannel(inbound)
        nm.createNotificationChannel(listening)
    }

    /** The post-reboot card: "Tap to wake Yaleem's ears". */
    fun postWakePrompt(context: Context) {
        ensureChannels(context)
        val open = Intent(context, MainActivity::class.java).apply {
            putExtra(EXTRA_START_WAKE, true)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        val pending = PendingIntent.getActivity(
            context,
            ID_WAKE,
            open,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_CONTROL)
            .setSmallIcon(R.drawable.ic_stat_yaleem)
            .setContentTitle("Yaleem is asleep")
            .setContentText("Tap to wake Yaleem's ears")
            .setStyle(NotificationCompat.BigTextStyle().bigText("Tap to wake Yaleem's ears — the microphone is closed until you do."))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(pending)
            .build()
        notify(context, ID_WAKE, notification)
    }

    /**
     * A notification with a RemoteInput field. Long-press → Reply → type
     * ".yaleem flash" and the command runs without opening the app.
     */
    fun postReplyPrompt(context: Context) {
        ensureChannels(context)
        val remoteInput = RemoteInput.Builder(KEY_REPLY_TEXT)
            .setLabel("Type .yaleem <prompt>")
            .build()

        val replyIntent = Intent(context, YaleemRemoteInputReceiver::class.java).apply {
            action = ACTION_REPLY
        }
        val replyPending = PendingIntent.getBroadcast(
            context,
            ID_REPLY,
            replyIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
        )
        val replyAction = NotificationCompat.Action.Builder(
            R.drawable.ic_stat_yaleem,
            "Reply to Yaleem",
            replyPending
        ).addRemoteInput(remoteInput).setAllowGeneratedReplies(false).build()

        val open = Intent(context, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        val openPending = PendingIntent.getActivity(
            context,
            ID_REPLY + 1,
            open,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(context, CHANNEL_CONTROL)
            .setSmallIcon(R.drawable.ic_stat_yaleem)
            .setContentTitle("Yaleem shortcut")
            .setContentText("Reply with .yaleem <prompt> from here")
            .setStyle(
                NotificationCompat.BigTextStyle()
                    .bigText("Long-press this card → Reply → type \".yaleem flash\" or \".yaleem what's on my calendar\".")
            )
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setOngoing(true)
            .setContentIntent(openPending)
            .addAction(replyAction)
            .build()
        notify(context, ID_REPLY, notification)
    }

    fun postResult(context: Context, text: String) {
        ensureChannels(context)
        val open = Intent(context, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        val pending = PendingIntent.getActivity(
            context,
            ID_RESULT,
            open,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_INBOUND)
            .setSmallIcon(R.drawable.ic_stat_yaleem)
            .setContentTitle("Yaleem")
            .setContentText(text.lineSequence().firstOrNull().orEmpty())
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setAutoCancel(true)
            .setContentIntent(pending)
            .build()
        notify(context, ID_RESULT, notification)
    }

    fun listeningNotification(context: Context, text: String): android.app.Notification {
        ensureChannels(context)
        val stop = Intent(context, com.yaleem.ai.service.WakeWordService::class.java).apply {
            action = com.yaleem.ai.service.WakeWordService.ACTION_STOP
        }
        val stopPending = PendingIntent.getService(
            context,
            ID_LISTENING,
            stop,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val open = Intent(context, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        val openPending = PendingIntent.getActivity(
            context,
            ID_LISTENING + 1,
            open,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(context, CHANNEL_LISTENING)
            .setSmallIcon(R.drawable.ic_stat_yaleem)
            .setContentTitle("Yaleem is listening")
            .setContentText(text)
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(openPending)
            .addAction(0, "Stop", stopPending)
            .build()
    }

    private fun notify(context: Context, id: Int, notification: android.app.Notification) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            // Without POST_NOTIFICATIONS the manager silently drops it — nothing to do but
            // still call notify() so the call site reads the same on every version.
            nm.notify(id, notification)
        } else {
            nm.notify(id, notification)
        }
    }
}

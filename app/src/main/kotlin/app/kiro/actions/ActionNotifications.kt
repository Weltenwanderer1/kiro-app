package app.kiro.actions

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import app.kiro.MainActivity
import app.kiro.R
import app.kiro.i18n.Lang
import app.kiro.push.PushChannels
import app.kiro.push.ServerNotifications

/** "Kiro hat eine Aktion": what the lock screen shows (nothing but this line) and what the buttons do. */
object ActionNotificationFactory {
    /** What the lock screen shows, and the notification title; resolved in the active language when asked. */
    val PUBLIC_TEXT: String get() = Lang.s(R.string.act_notif_public)
    val TITLE: String get() = Lang.s(R.string.act_notif_title)

    /** One id per inbox entry, apart from the report notifications. */
    fun notificationId(inboxId: String) = ("act:$inboxId").hashCode()

    fun build(context: Context, inboxId: String, raw: String, text: String, confirm: Boolean, expiresSec: Long, nowMs: Long = System.currentTimeMillis(), server: String = ""): Notification {
        val code = notificationId(inboxId)
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE

        // Starts a transparent Activity: Android (12+) forbids starting an Activity from a receiver or service behind a notification tap.
        val runIntent = Intent(context, ActionActivity::class.java)
            .putExtra(ActionReceiver.EXTRA_INBOX_ID, inboxId)
            .putExtra(ActionReceiver.EXTRA_RAW, raw)
            .putExtra(ActionReceiver.EXTRA_SERVER, server)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
        val run = NotificationCompat.Action.Builder(0, Lang.s(R.string.act_notif_run), PendingIntent.getActivity(context, code, runIntent, flags))
            .setAuthenticationRequired(true) // on the lock screen: unlock first
            .build()

        val tap = PendingIntent.getActivity(context, code + 1, MainActivity.inboxIntent(context, inboxId, server), flags)
        val publicVersion = NotificationCompat.Builder(context, PushChannels.ACTIONS)
            .setSmallIcon(R.drawable.ic_stat_kiro)
            .setContentTitle(PUBLIC_TEXT)
            .build()
        val b = NotificationCompat.Builder(context, PushChannels.ACTIONS)
            .setSmallIcon(R.drawable.ic_stat_kiro)
            .setContentTitle(TITLE)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setCategory(NotificationCompat.CATEGORY_RECOMMENDATION)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(tap)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(publicVersion)
            .addAction(run)
            .also { ServerNotifications.mark(it, server, action = true) }
        if (confirm) {
            val declineIntent = Intent(ActionReceiver.ACTION_DECLINE)
                .setComponent(ComponentName(context, ActionReceiver::class.java))
                .putExtra(ActionReceiver.EXTRA_INBOX_ID, inboxId)
                .putExtra(ActionReceiver.EXTRA_RAW, raw)
                .putExtra(ActionReceiver.EXTRA_SERVER, server)
            b.addAction(NotificationCompat.Action.Builder(0, Lang.s(R.string.act_notif_decline), PendingIntent.getBroadcast(context, code + 2, declineIntent, flags)).build())
        }
        val left = expiresSec * 1000 - nowMs
        if (left > 0) b.setTimeoutAfter(left)
        return b.build()
    }
}

/** Posts them. Without the notification permission nothing is shown (the inbox entry still waits); nothing crashes. */
class AndroidActionNotifier(private val context: Context, private val server: String = "") : ActionNotifier {
    private val manager = NotificationManagerCompat.from(context)

    private fun allowed(): Boolean =
        Build.VERSION.SDK_INT < 33 || ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    @SuppressLint("MissingPermission")
    override fun ask(inboxId: String, raw: String, text: String, confirm: Boolean, expiresSec: Long) {
        if (!allowed()) return
        try {
            manager.notify(ActionNotificationFactory.notificationId(inboxId), ActionNotificationFactory.build(context, inboxId, raw, text, confirm, expiresSec, server = server))
        } catch (e: Exception) {
            // A notification that cannot be shown is not worth a crash.
        }
    }

    override fun cancel(inboxId: String) {
        try {
            manager.cancel(ActionNotificationFactory.notificationId(inboxId))
        } catch (e: Exception) {
            // nothing
        }
    }
}

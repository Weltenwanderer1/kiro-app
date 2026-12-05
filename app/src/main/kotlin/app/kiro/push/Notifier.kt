package app.kiro.push

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import app.kiro.Contacts
import app.kiro.MainActivity
import app.kiro.R

/** What the push code needs from the notification side; tests record calls instead of posting. */
interface PushNotifier {
    fun message(item: InboxItem)
    fun turnDone(profile: String, firstLine: String?)
    fun needsYou(profile: String)

    /** The offline queue sent [count] messages while the app was in the background (0.5). */
    fun queueSent(count: Int) {}
}

object PushChannels {
    const val STATUS = "push_status"
    const val REPORTS = "push_reports"
    const val IMPORTANT = "push_important"

    /** Phone actions of Kiro (0.4): "Kiro hat eine Aktion" with the Ausführen button. Apart from the messages, so it can be muted on its own. */
    const val ACTIONS = "push_actions"

    /** Idempotent; Android keeps the user's changes to an existing channel. */
    fun create(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        fun channel(id: String, name: String, importance: Int, text: String, badge: Boolean) =
            NotificationChannel(id, name, importance).apply {
                description = text
                lockscreenVisibility = Notification.VISIBILITY_PRIVATE
                setShowBadge(badge)
            }
        nm.createNotificationChannels(
            listOf(
                channel(STATUS, "Verbindung", NotificationManager.IMPORTANCE_MIN, "Dauer-Hinweis „Kiro verbunden“. Kann ausgeblendet werden.", false),
                channel(REPORTS, "Berichte", NotificationManager.IMPORTANCE_DEFAULT, "Nachrichten von Kiro und „Kiro ist fertig“.", true),
                channel(IMPORTANT, "Wichtig", NotificationManager.IMPORTANCE_HIGH, "Wichtige Nachrichten und „braucht dich“.", true),
                channel(ACTIONS, "Aktionen", NotificationManager.IMPORTANCE_HIGH, "Aktionen, die Kiro am Handy ausführen möchte (Timer, Navigation, Entwürfe …).", true),
            ),
        )
    }
}

/** Builds the notifications. Every one that can carry content hides it on the lock screen (private + a plain public version). */
object NotificationFactory {
    const val PUBLIC_TEXT_KIRO = "Neue Nachricht von Kiro"
    private const val PRIORITY_IMPORTANT = 4

    fun channelFor(priority: Int) = if (priority >= PRIORITY_IMPORTANT) PushChannels.IMPORTANT else PushChannels.REPORTS

    private fun openApp(context: Context, intent: Intent, requestCode: Int): PendingIntent =
        PendingIntent.getActivity(context, requestCode, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

    /** The lock-screen stand-in: same channel and icon, a fixed headline and nothing else. */
    private fun publicVersion(context: Context, channel: String, headline: String): Notification =
        NotificationCompat.Builder(context, channel)
            .setSmallIcon(R.drawable.ic_stat_kiro)
            .setContentTitle(headline)
            .build()

    private fun hideOnLockScreen(b: NotificationCompat.Builder, context: Context, channel: String, headline: String) =
        b.setVisibility(NotificationCompat.VISIBILITY_PRIVATE).setPublicVersion(publicVersion(context, channel, headline))

    fun message(context: Context, item: InboxItem): Notification {
        val channel = channelFor(item.priority)
        val tap = openApp(context, MainActivity.inboxIntent(context, item.id), item.id.hashCode())
        return NotificationCompat.Builder(context, channel)
            .setSmallIcon(R.drawable.ic_stat_kiro)
            .setContentTitle(item.title.ifBlank { "Kiro" })
            .setContentText(item.message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(item.message))
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setAutoCancel(true)
            .setContentIntent(tap)
            .setWhen(if (item.time > 0) item.time * 1000 else System.currentTimeMillis())
            .also { hideOnLockScreen(it, context, channel, PUBLIC_TEXT_KIRO) }
            .build()
    }

    fun turnDone(context: Context, profile: String, firstLine: String?): Notification {
        val name = Contacts.byProfile(profile).name
        val tap = openApp(context, MainActivity.intentFor(context, profile), TURN_REQUEST + indexOf(profile))
        return NotificationCompat.Builder(context, PushChannels.REPORTS)
            .setSmallIcon(R.drawable.ic_stat_kiro)
            .setContentTitle("$name ist fertig")
            .apply { if (!firstLine.isNullOrBlank()) setContentText(firstLine) }
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setAutoCancel(true)
            .setContentIntent(tap)
            .also { hideOnLockScreen(it, context, PushChannels.REPORTS, "Neue Nachricht von $name") }
            .build()
    }

    fun needsYou(context: Context, profile: String): Notification {
        val name = Contacts.byProfile(profile).name
        val tap = openApp(context, MainActivity.intentFor(context, profile), TURN_REQUEST + indexOf(profile))
        return NotificationCompat.Builder(context, PushChannels.IMPORTANT)
            .setSmallIcon(R.drawable.ic_stat_kiro)
            .setContentTitle("$name braucht dich")
            .setContentText("Eine Freigabe oder Rückfrage wartet.")
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setAutoCancel(true)
            .setContentIntent(tap)
            .also { hideOnLockScreen(it, context, PushChannels.IMPORTANT, "Neue Nachricht von $name") }
            .build()
    }

    /** The permanent "Kiro verbunden" line of the foreground service: minimal importance, nothing private on it. */
    fun status(context: Context, text: String): Notification =
        NotificationCompat.Builder(context, PushChannels.STATUS)
            .setSmallIcon(R.drawable.ic_stat_kiro)
            .setContentTitle(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setVisibility(NotificationCompat.VISIBILITY_SECRET)
            .setContentIntent(openApp(context, Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP), STATUS_REQUEST))
            .build()

    private fun indexOf(profile: String) = Contacts.all.indexOfFirst { it.profile == profile }.coerceAtLeast(0)

    /** "N Nachrichten gesendet": only the number, on the lock screen not even that. */
    fun queueSent(context: Context, count: Int): Notification {
        val tap = openApp(context, Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP), QUEUE_REQUEST)
        return NotificationCompat.Builder(context, PushChannels.REPORTS)
            .setSmallIcon(R.drawable.ic_stat_kiro)
            .setContentTitle(if (count == 1) "1 Nachricht gesendet" else "$count Nachrichten gesendet")
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setAutoCancel(true)
            .setContentIntent(tap)
            .also { hideOnLockScreen(it, context, PushChannels.REPORTS, "Nachrichten gesendet") }
            .build()
    }

    const val STATUS_ID = 1
    private const val QUEUE_REQUEST = 2
    const val QUEUE_NOTIFICATION_ID = 9100
    private const val STATUS_REQUEST = 1
    private const val TURN_REQUEST = 100
    internal const val TURN_NOTIFICATION_BASE = 9000

    fun turnNotificationId(profile: String, needsYou: Boolean) = TURN_NOTIFICATION_BASE + indexOf(profile) * 2 + if (needsYou) 1 else 0
}

/** Posts them. Without the notification permission nothing is shown (and nothing crashes); the inbox still has the message. */
class AndroidNotifier(private val context: Context) : PushNotifier {
    private val manager = NotificationManagerCompat.from(context)

    private fun allowed(): Boolean =
        Build.VERSION.SDK_INT < 33 || ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    @SuppressLint("MissingPermission")
    private fun post(id: Int, n: Notification) {
        if (!allowed()) return
        try {
            manager.notify(id, n)
        } catch (e: Exception) {
            // A notification that cannot be shown is not worth a crash.
        }
    }

    override fun message(item: InboxItem) = post(item.id.hashCode(), NotificationFactory.message(context, item))

    override fun turnDone(profile: String, firstLine: String?) =
        post(NotificationFactory.turnNotificationId(profile, false), NotificationFactory.turnDone(context, profile, firstLine))

    override fun needsYou(profile: String) =
        post(NotificationFactory.turnNotificationId(profile, true), NotificationFactory.needsYou(context, profile))

    override fun queueSent(count: Int) = post(NotificationFactory.QUEUE_NOTIFICATION_ID, NotificationFactory.queueSent(context, count))
}

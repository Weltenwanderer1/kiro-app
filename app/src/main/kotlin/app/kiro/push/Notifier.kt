package app.kiro.push

import app.kiro.i18n.text
import app.kiro.i18n.Lang
import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import app.kiro.Contacts
import app.kiro.MainActivity
import app.kiro.R
import app.kiro.car.CarConversation
import app.kiro.data.ServerIds

/** What the push code needs from the notification side; tests record calls instead of posting. */
interface PushNotifier {
    fun message(item: InboxItem)
    /** A watched turn is over (0.9.3: its reply comes as a conversation notification that Android Auto can read and answer). */
    fun turnDone(profile: String, done: TurnDone)
    fun needsYou(profile: String)

    /** The offline queue sent [count] messages while the app was in the background (0.5). */
    fun queueSent(count: Int) {}

    /** 0.9.4: a scheduled message went out while the app was in the background; [late]: later than planned (offline at the time, or the phone was off). */
    fun scheduledSent(profile: String, dueAtMs: Long, sentAtMs: Long, late: Boolean) {}

    /** 0.9.4: a scheduled message is due but cannot go out (not signed in, or the server refused it): it waits in the app, this says so. */
    fun scheduledStuck(profile: String, id: String, reason: String) {}

    /** 0.11: the same two for a server that is not necessarily the active one; the tap on the notification opens that server. */
    fun scheduledSentFor(server: String, profile: String, dueAtMs: Long, sentAtMs: Long, late: Boolean) = scheduledSent(profile, dueAtMs, sentAtMs, late)
    fun scheduledStuckFor(server: String, profile: String, id: String, reason: String) = scheduledStuck(profile, id, reason)
}

object PushChannels {
    const val STATUS = "push_status"
    const val REPORTS = "push_reports"
    const val IMPORTANT = "push_important"

    /** Phone actions of Kiro (0.4): "Kiro hat eine Aktion" with the Ausführen button. Apart from the messages, so it can be muted on its own. */
    const val ACTIONS = "push_actions"

    /** Kiro's replies as a conversation (0.9.3): high importance, because Android Auto only shows and reads messages of at least normal importance. */
    const val REPLIES = "push_replies"

    /** Idempotent and callable again (after a language switch): Android keeps the user's changes to an existing channel and only renames it. */
    fun create(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        fun channel(id: String, name: String, importance: Int, text: String, badge: Boolean) =
            NotificationChannel(id, name, importance).apply {
                description = text
                lockscreenVisibility = Notification.VISIBILITY_PRIVATE
                setShowBadge(badge)
                if (id == STATUS) {
                    setSound(null, null)
                    enableVibration(false)
                }
            }
        nm.createNotificationChannels(
            listOf(
                channel(STATUS, Lang.s(R.string.push_channel_status_name), NotificationManager.IMPORTANCE_MIN, Lang.s(R.string.push_channel_status_desc), false),
                channel(REPORTS, Lang.s(R.string.push_channel_reports_name), NotificationManager.IMPORTANCE_DEFAULT, Lang.s(R.string.push_channel_reports_desc), true),
                channel(IMPORTANT, Lang.s(R.string.push_channel_important_name), NotificationManager.IMPORTANCE_HIGH, Lang.s(R.string.push_channel_important_desc), true),
                channel(ACTIONS, Lang.s(R.string.push_channel_actions_name), NotificationManager.IMPORTANCE_HIGH, Lang.s(R.string.push_channel_actions_desc), true),
                channel(REPLIES, Lang.s(R.string.push_channel_replies_name), NotificationManager.IMPORTANCE_HIGH, Lang.s(R.string.push_channel_replies_desc), true),
            ),
        )
        LockScreenPreviews.protectPreviouslyPosted(context)
    }
}

/** Builds protected notifications. Only actual content may opt in to lock-screen eligibility. */
object NotificationFactory {
    /** The fixed lock-screen headline of a message from Kiro (resolved on use, so it follows the chosen language). */
    val PUBLIC_TEXT_KIRO: String get() = Lang.s(R.string.push_public_kiro)
    private const val PRIORITY_IMPORTANT = 4

    fun channelFor(priority: Int) = if (priority >= PRIORITY_IMPORTANT) PushChannels.IMPORTANT else PushChannels.REPORTS

    /**
     * 0.11: the server the notifications of the active session belong to (the app sets it). A tap on one of them opens that server,
     * also when another one is active by then. Empty = no server named (the first one).
     */
    @Volatile var activeServer: () -> String = { "" }

    /** Request codes must differ per server: a PendingIntent of the same code would be updated with the other server's extras. */
    internal fun codeFor(base: Int, server: String) = base + ServerIds.slot(server.ifBlank { ServerIds.FIRST }) * SERVER_CODE_STEP

    private const val SERVER_CODE_STEP = 10_000

    internal fun openApp(context: Context, intent: Intent, requestCode: Int): PendingIntent =
        PendingIntent.getActivity(context, requestCode, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

    /** The lock-screen stand-in: same channel and icon, a fixed headline and nothing else. */
    internal fun publicVersion(context: Context, channel: String, headline: String): Notification =
        NotificationCompat.Builder(context, channel)
            .setSmallIcon(R.drawable.ic_stat_kiro)
            .setContentTitle(headline)
            .build()

    // PRIVATE alone would show the original on phones set to show sensitive content.
    internal fun hideOnLockScreen(b: NotificationCompat.Builder, context: Context, channel: String, headline: String) =
        b.setVisibility(NotificationCompat.VISIBILITY_SECRET).setPublicVersion(publicVersion(context, channel, headline))

    fun message(context: Context, item: InboxItem): Notification {
        val channel = channelFor(item.priority)
        // Android ignores Intent extras when comparing pending intents; even equal hashes must not replace another tap.
        val intent = MainActivity.inboxIntent(context, item.id, item.server).setData(
            Uri.Builder().scheme("kiro-notification").authority("inbox")
                .appendPath(item.server.ifBlank { ServerIds.FIRST }).appendPath(item.id).build(),
        )
        val tap = openApp(context, intent, codeFor(item.id.hashCode(), item.server))
        return NotificationCompat.Builder(context, channel)
            .setSmallIcon(R.drawable.ic_stat_kiro)
            .setContentTitle(item.title.ifBlank { "Kiro" })
            .setContentText(item.message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(item.message))
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setAutoCancel(true)
            .setContentIntent(tap)
            .setWhen(if (item.time > 0) item.time * 1000 else System.currentTimeMillis())
            .also { ServerNotifications.mark(it, item.server) }
            .also {
                if (item.status == null) LockScreenPreviews.applyToContent(context, it, channel)
                else hideOnLockScreen(it, context, channel, PUBLIC_TEXT_KIRO)
            }
            .build()
    }

    fun needsYou(context: Context, profile: String, server: String = activeServer()): Notification {
        val name = Contacts.byProfile(profile).name
        val tap = openApp(context, MainActivity.intentFor(context, profile, server), codeFor(TURN_REQUEST + indexOf(profile), server))
        return NotificationCompat.Builder(context, PushChannels.IMPORTANT)
            .setSmallIcon(R.drawable.ic_stat_kiro)
            .setContentTitle(Lang.s(R.string.push_needs_you_title, name))
            .setContentText(Lang.s(R.string.push_needs_you_text))
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setAutoCancel(true)
            .setContentIntent(tap)
            .also { ServerNotifications.mark(it, server) }
            .also { hideOnLockScreen(it, context, PushChannels.IMPORTANT, Lang.s(R.string.push_public_from)) }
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
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setVisibility(NotificationCompat.VISIBILITY_SECRET)
            .setContentIntent(openApp(context, Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP), STATUS_REQUEST))
            .build()

    internal fun indexOf(profile: String) = Contacts.all.indexOfFirst { it.profile == profile }.coerceAtLeast(0)

    /** "N Nachrichten gesendet": only the number, on the lock screen not even that. */
    fun queueSent(context: Context, count: Int): Notification {
        val tap = openApp(context, Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP), QUEUE_REQUEST)
        return NotificationCompat.Builder(context, PushChannels.REPORTS)
            .setSmallIcon(R.drawable.ic_stat_kiro)
            .setContentTitle(Lang.n(R.plurals.push_queue_sent, count))
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setAutoCancel(true)
            .setContentIntent(tap)
            .also { hideOnLockScreen(it, context, PushChannels.REPORTS, Lang.s(R.string.queue_sent_title)) }
            .build()
    }

    /**
     * 0.9.4: "Geplante Nachricht gesendet" / "… verspätet gesendet". Never the text of the message (it stays private, also on the lock
     * screen, where nothing but the headline of the public version shows).
     */
    fun scheduledSent(context: Context, profile: String, dueAtMs: Long, sentAtMs: Long, late: Boolean, server: String = activeServer()): Notification {
        val name = Contacts.byProfile(profile).name
        val tap = openApp(context, MainActivity.intentFor(context, profile, server), codeFor(SCHEDULED_REQUEST + indexOf(profile), server))
        return NotificationCompat.Builder(context, PushChannels.REPORTS)
            .setSmallIcon(R.drawable.ic_stat_kiro)
            .setContentTitle(Lang.s(if (late) R.string.push_scheduled_sent_late_title else R.string.push_scheduled_sent_title, name))
            .setContentText(app.kiro.protocol.ScheduleText.sentNote(dueAtMs, sentAtMs, late).text())
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setAutoCancel(true)
            .setContentIntent(tap)
            .also { ServerNotifications.mark(it, server) }
            .also { hideOnLockScreen(it, context, PushChannels.REPORTS, Lang.s(R.string.push_scheduled_sent_public)) }
            .build()
    }

    fun scheduledStuck(context: Context, profile: String, reason: String, server: String = activeServer()): Notification {
        val name = Contacts.byProfile(profile).name
        val tap = openApp(context, MainActivity.intentFor(context, profile, server), codeFor(SCHEDULED_REQUEST + indexOf(profile), server))
        return NotificationCompat.Builder(context, PushChannels.IMPORTANT)
            .setSmallIcon(R.drawable.ic_stat_kiro)
            .setContentTitle(Lang.s(R.string.push_scheduled_stuck_title, name))
            .setContentText(reason)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setAutoCancel(true)
            .setContentIntent(tap)
            .also { ServerNotifications.mark(it, server) }
            .also { hideOnLockScreen(it, context, PushChannels.IMPORTANT, Lang.s(R.string.push_scheduled_stuck_public)) }
            .build()
    }

    /** One notification per scheduled message, so a second one does not replace the first. */
    fun scheduledNotificationId(id: String) = SCHEDULED_NOTIFICATION_BASE + (id.hashCode() and 0xFFF)

    const val STATUS_ID = 1
    private const val SCHEDULED_REQUEST = 300
    private const val SCHEDULED_NOTIFICATION_BASE = 9200
    private const val QUEUE_REQUEST = 2
    const val QUEUE_NOTIFICATION_ID = 9100
    private const val STATUS_REQUEST = 1
    internal const val TURN_REQUEST = 100
    internal const val TURN_NOTIFICATION_BASE = 9000

    fun turnNotificationId(profile: String, needsYou: Boolean) = TURN_NOTIFICATION_BASE + indexOf(profile) * 2 + if (needsYou) 1 else 0
}

/** Posts a notification unless Android forbids it; a notification that cannot be shown is not worth a crash. */
internal class NotificationPoster(private val context: Context) {
    private val manager = NotificationManagerCompat.from(context)

    fun allowed(): Boolean =
        Build.VERSION.SDK_INT < 33 || ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    @SuppressLint("MissingPermission")
    fun post(id: Int, n: Notification, tag: String? = null) {
        if (!allowed()) return
        try {
            manager.notify(tag, id, n)
        } catch (e: Exception) {
            // A notification that cannot be shown is not worth a crash.
        }
    }

    /** Content that may be readable on the lock screen only goes out through here, so a revocation knows about it. */
    fun postContent(id: Int, tag: String? = null, build: () -> Notification) {
        if (allowed()) LockScreenPreviews.handOver(context, tag, id, build) { post(id, it, tag) }
    }

    fun cancel(id: Int) {
        try {
            manager.cancel(id)
        } catch (e: Exception) {
            // Nothing to take back is not an error.
        }
    }
}

/**
 * Posts them. Without the notification permission nothing is shown (and nothing crashes); the inbox still has the message.
 * A finished turn is posted as a conversation by [car] (0.9.3).
 */
class AndroidNotifier(private val context: Context, private val car: CarConversation = CarConversation(context)) : PushNotifier {
    private val poster = NotificationPoster(context)

    override fun message(item: InboxItem) = poster.postContent(
        item.id.hashCode(), "message:${item.server.ifBlank { ServerIds.FIRST }}:${item.id}",
    ) { NotificationFactory.message(context, item) }

    override fun scheduledSentFor(server: String, profile: String, dueAtMs: Long, sentAtMs: Long, late: Boolean) =
        poster.post(NotificationFactory.scheduledNotificationId("$server:$profile:$dueAtMs"), NotificationFactory.scheduledSent(context, profile, dueAtMs, sentAtMs, late, server))

    override fun scheduledStuckFor(server: String, profile: String, id: String, reason: String) =
        poster.post(NotificationFactory.scheduledNotificationId(id), NotificationFactory.scheduledStuck(context, profile, reason, server))

    override fun turnDone(profile: String, done: TurnDone) = car.agentSaid(profile, done.sessionId, done.text)

    override fun needsYou(profile: String) =
        poster.post(NotificationFactory.turnNotificationId(profile, true), NotificationFactory.needsYou(context, profile))

    override fun queueSent(count: Int) = poster.post(NotificationFactory.QUEUE_NOTIFICATION_ID, NotificationFactory.queueSent(context, count))

    override fun scheduledSent(profile: String, dueAtMs: Long, sentAtMs: Long, late: Boolean) =
        poster.post(NotificationFactory.scheduledNotificationId("$profile:$dueAtMs"), NotificationFactory.scheduledSent(context, profile, dueAtMs, sentAtMs, late))

    override fun scheduledStuck(profile: String, id: String, reason: String) =
        poster.post(NotificationFactory.scheduledNotificationId(id), NotificationFactory.scheduledStuck(context, profile, reason))
}

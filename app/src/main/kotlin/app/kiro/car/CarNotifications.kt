package app.kiro.car

import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.app.NotificationCompat
import androidx.core.app.Person
import androidx.core.app.RemoteInput
import app.kiro.Contacts
import app.kiro.MainActivity
import app.kiro.R
import app.kiro.data.ServerIds
import app.kiro.i18n.Lang
import app.kiro.push.NotificationFactory
import app.kiro.push.LockScreenPreviews
import app.kiro.push.PushChannels

/**
 * Kiro's replies as the messaging notification Android Auto asks for ("Extend messaging notifications to Android Auto"):
 * one conversation per contact, a [NotificationCompat.MessagingStyle] with the contact as sender, a reply action with a
 * [RemoteInput] and a mark-as-read action, both without a screen of their own. The same notification is the one in the shade.
 */
object CarNotifications {
    const val ACTION_REPLY = "app.kiro.car.REPLY"
    const val ACTION_MARK_READ = "app.kiro.car.MARK_READ"
    const val EXTRA_PROFILE = "app.kiro.car.PROFILE"
    const val EXTRA_SESSION = "app.kiro.car.SESSION"

    /** 0.11: the server the conversation belongs to; a reply from the notification goes to that server. */
    const val EXTRA_SERVER = "app.kiro.car.SERVER"

    /** Key of the text in the reply's result bundle. */
    const val REPLY_KEY = "app.kiro.car.REPLY_TEXT"

    private const val REQUEST_BASE = 7000

    private fun user() = Person.Builder().setName(Lang.s(R.string.car_user_name)).setKey("kiro:user").build()
    fun agent(profile: String): Person = Contacts.byProfile(profile).let { Person.Builder().setName(it.name).setKey("kiro:${it.profile}").setImportant(true).build() }
    private fun app() = Person.Builder().setName("Kiro App").setKey("kiro:app").build()

    /**
     * The conversation of [profile] with [lines] (oldest first, at least one). [sessionId] is the conversation the reply goes into.
     * [alert]: a new message (Android Auto shows and reads it); false for the update that only shows what the user just said.
     */
    fun conversation(context: Context, profile: String, sessionId: String?, lines: List<CarLine>, alert: Boolean, server: String = NotificationFactory.activeServer()): Notification {
        val contact = Contacts.byProfile(profile)
        val me = user()
        val last = lines.lastOrNull { it.from != CarLine.Who.USER } ?: lines.last()
        // A preview-eligible conversation must not carry an earlier app diagnostic into the lock screen.
        val preview = last.from == CarLine.Who.AGENT && LockScreenPreviews.enabled(context)
        val style = NotificationCompat.MessagingStyle(me).setGroupConversation(false)
        for (l in lines) {
            if (preview && l.from == CarLine.Who.APP) continue
            val who = when (l.from) {
                CarLine.Who.USER -> me
                CarLine.Who.AGENT -> agent(profile)
                CarLine.Who.APP -> app()
            }
            style.addMessage(l.text, l.time, who)
        }
        val markRead = markReadIntent(context, profile, sessionId, server)
        return NotificationCompat.Builder(context, PushChannels.REPLIES)
            .setSmallIcon(R.drawable.ic_stat_kiro)
            .setContentTitle(contact.name)
            .setContentText(last.text)
            .setStyle(style)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setOnlyAlertOnce(!alert)
            .setWhen(lines.last().time)
            .setShowWhen(true)
            .setContentIntent(NotificationFactory.openApp(context, MainActivity.intentFor(context, profile, server), NotificationFactory.codeFor(NotificationFactory.TURN_REQUEST + NotificationFactory.indexOf(profile), server)))
            // Swiped away counts as read: the next answer starts a fresh conversation instead of repeating what was heard.
            .setDeleteIntent(markRead)
            .addAction(replyAction(context, profile, sessionId, server))
            .addInvisibleAction(markReadAction(context, profile, markRead))
            .also { app.kiro.push.ServerNotifications.mark(it, server) }
            .also {
                if (preview) LockScreenPreviews.applyToContent(context, it, PushChannels.REPLIES)
                else NotificationFactory.hideOnLockScreen(it, context, PushChannels.REPLIES, Lang.s(R.string.car_public_new_message))
            }
            .build()
    }

    private fun requestCode(profile: String, slot: Int) = REQUEST_BASE + NotificationFactory.indexOf(profile) * 2 + slot

    /**
     * Android compares pending intents without their extras. Server, agent and conversation are therefore part of the address: a newer
     * notification can never redirect an action that is still held for an older conversation (shade, Android Auto, watch).
     */
    private fun target(what: String, server: String, profile: String, sessionId: String?): Uri =
        Uri.Builder().scheme("kiro-notification").authority(what)
            .appendPath(server.ifBlank { ServerIds.FIRST }).appendPath(profile)
            .apply { if (sessionId != null) appendPath(sessionId) }.build()

    private fun replyAction(context: Context, profile: String, sessionId: String?, server: String): NotificationCompat.Action {
        val intent = Intent(context, CarReplyReceiver::class.java)
            .setAction(ACTION_REPLY)
            .setData(target("reply", server, profile, sessionId))
            .putExtra(EXTRA_PROFILE, profile)
            .putExtra(EXTRA_SERVER, server)
            .also { if (sessionId != null) it.putExtra(EXTRA_SESSION, sessionId) }
        // Mutable on purpose: the system puts the spoken text into this very intent (RemoteInput). Explicit target, so it cannot be hijacked.
        val pending = PendingIntent.getBroadcast(context, NotificationFactory.codeFor(requestCode(profile, 0), server), intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE)
        val input = RemoteInput.Builder(REPLY_KEY).setLabel(Lang.s(R.string.car_reply_label, Contacts.byProfile(profile).name)).build()
        return NotificationCompat.Action.Builder(R.drawable.ic_mic, Lang.s(R.string.car_action_reply), pending)
            .setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_REPLY)
            // Android Auto needs this: the action runs in the background, no screen opens.
            .setShowsUserInterface(false)
            .setAllowGeneratedReplies(false)
            .addRemoteInput(input)
            .build()
    }

    private fun markReadIntent(context: Context, profile: String, sessionId: String?, server: String): PendingIntent =
        PendingIntent.getBroadcast(
            context, NotificationFactory.codeFor(requestCode(profile, 1), server),
            Intent(context, CarReplyReceiver::class.java).setAction(ACTION_MARK_READ)
                .setData(target("read", server, profile, sessionId))
                .putExtra(EXTRA_PROFILE, profile)
                .putExtra(EXTRA_SERVER, server)
                .also { if (sessionId != null) it.putExtra(EXTRA_SESSION, sessionId) },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

    private fun markReadAction(context: Context, profile: String, pending: PendingIntent): NotificationCompat.Action =
        NotificationCompat.Action.Builder(R.drawable.ic_stat_kiro, Lang.s(R.string.car_action_read), pending)
            .setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_MARK_AS_READ)
            .setShowsUserInterface(false)
            .build()
}

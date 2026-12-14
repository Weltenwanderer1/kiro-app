package app.kiro.car

import android.content.Context
import app.kiro.Contacts
import app.kiro.R
import app.kiro.i18n.Lang
import app.kiro.push.NotificationFactory
import app.kiro.push.NotificationPoster

/**
 * The conversation notifications of 0.9.3 (Android Auto and the shade): what Kiro answered, what the user said back from the
 * notification, and what went wrong. One notification per contact, always the same id, so a new answer replaces the old one.
 * Content only lives in the unread [log] (memory) and in the notification itself, which hides it on the lock screen as before.
 */
class CarConversation(private val context: Context, val log: ConversationLog = ConversationLog()) {
    private val poster = NotificationPoster(context)

    private fun id(profile: String) = NotificationFactory.turnNotificationId(profile, false)

    /** Which server each conversation notification was last posted for (one notification per contact; the newest answer owns it). */
    private val serverOf = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** 0.11: a server is removed, signed out of or switched off: its conversation lines and notifications go, other servers' stay. */
    fun dropServer(server: String) {
        for ((profile, owner) in serverOf.entries.toList()) if (owner == server) markRead(profile)
    }

    /** Kiro's answer has arrived (the app is in the background): shown and, in the car, read aloud. */
    fun agentSaid(profile: String, sessionId: String?, rawText: String?) {
        val text = CarText.forNotification(rawText)
        if (text.isEmpty()) return
        log.add(profile, CarLine.Who.AGENT, text)
        show(profile, sessionId, alert = true)
    }

    /** What the user answered from the notification: shown at once (that also ends the spinner of the reply field), without a new alert. */
    fun userSaid(profile: String, sessionId: String?, text: String) {
        log.add(profile, CarLine.Who.USER, text)
        show(profile, sessionId, alert = false)
    }

    /** The reply did not get through: said as a message, so it is heard in the car instead of silently lost. */
    fun failed(profile: String, sessionId: String?, why: String) = notice(profile, sessionId, Lang.s(R.string.car_failed, why))

    /** A note of the app itself (not Kiro's), shown and read like a message. */
    fun notice(profile: String, sessionId: String?, text: String) {
        log.add(profile, CarLine.Who.APP, text)
        show(profile, sessionId, alert = true)
    }

    /** Read in the car, swiped away, or the app is open: the lines are gone and so is the notification. */
    fun markRead(profile: String) {
        log.clear(profile)
        serverOf.remove(profile)
        poster.cancel(id(profile))
    }

    fun markAllRead() {
        Contacts.all.forEach { markRead(it.profile) }
    }

    private fun show(profile: String, sessionId: String?, alert: Boolean) {
        val lines = log.lines(profile)
        if (lines.isEmpty()) return
        val server = NotificationFactory.activeServer()
        serverOf[profile] = server.ifBlank { app.kiro.data.ServerIds.FIRST }
        poster.post(id(profile), CarNotifications.conversation(context, profile, sessionId, lines, alert, server))
    }
}

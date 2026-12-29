package app.kiro.car

import android.content.Context
import app.kiro.Contacts
import app.kiro.data.ServerIds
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

    /** One notification per contact, as before, but never mix lines from separate sessions/servers in it. */
    private data class Owner(val server: String, val sessionId: String?)
    private val owners = mutableMapOf<String, Owner>()

    /** 0.11: a server is removed, signed out of or switched off: its conversation lines and notifications go, other servers' stay. */
    @Synchronized fun dropServer(server: String) {
        for ((profile, owner) in owners.toList()) if (owner.server == server) markRead(profile)
    }

    /** Kiro's answer has arrived (the app is in the background): shown and, in the car, read aloud. */
    fun agentSaid(profile: String, sessionId: String?, rawText: String?) {
        val text = CarText.forNotification(rawText)
        if (text.isEmpty()) return
        show(profile, sessionId, CarLine.Who.AGENT, text, alert = true)
    }

    /** What the user answered from the notification: shown at once (that also ends the spinner of the reply field), without a new alert. */
    fun userSaid(profile: String, sessionId: String?, text: String) {
        show(profile, sessionId, CarLine.Who.USER, text, alert = false)
    }

    /** The reply did not get through: said as a message, so it is heard in the car instead of silently lost. */
    fun failed(profile: String, sessionId: String?, why: String) = notice(profile, sessionId, Lang.s(R.string.car_failed, why))

    /** A note of the app itself (not Kiro's), shown and read like a message. */
    fun notice(profile: String, sessionId: String?, text: String) {
        show(profile, sessionId, CarLine.Who.APP, text, alert = true)
    }

    /** Read in the car, swiped away, or the app is open: the lines are gone and so is the notification. */
    @Synchronized fun markRead(profile: String) {
        log.clear(profile)
        owners.remove(profile)
        poster.cancel(id(profile))
    }

    /** The same from an action of a notification: one kept for an earlier conversation must not clear the one shown now. */
    @Synchronized fun markRead(profile: String, server: String?, sessionId: String?) {
        val shown = owners[profile]
        if (server == null || shown == null || shown == Owner(server, sessionId)) markRead(profile)
    }

    fun markAllRead() {
        Contacts.all.forEach { markRead(it.profile) }
    }

    @Synchronized private fun show(profile: String, sessionId: String?, from: CarLine.Who, text: String, alert: Boolean) {
        val server = NotificationFactory.activeServer().ifBlank { ServerIds.FIRST }
        val owner = Owner(server, sessionId)
        if (owners.put(profile, owner) != owner) log.clear(profile)
        log.add(profile, from, text)
        val lines = log.lines(profile)
        if (lines.isEmpty()) return
        poster.postContent(id(profile)) { CarNotifications.conversation(context, profile, sessionId, lines, alert, server) }
    }
}

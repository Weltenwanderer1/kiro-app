package app.kiro.car

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.RemoteInput
import app.kiro.Contacts
import app.kiro.KiroApplication
import kotlinx.coroutines.launch

/**
 * The two actions of a reply notification, with no screen (Android Auto, or the shade): the reply is sent into the session the
 * notification belongs to, as a spoken turn; mark-as-read clears the notification. Not exported: only the system fires the
 * PendingIntents of our notification. Nothing here ever throws into the system.
 */
class CarReplyReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        // The sending takes a moment (connect, submit): the system is told to wait. Null when the receiver is called directly (tests).
        val pending = goAsync()
        var handedOver = false
        try {
            if (intent == null) return
            val container = (context.applicationContext as? KiroApplication)?.container ?: return
            // 0.11: a notification of another server than the active one names it; its agent list is not the one in memory yet.
            val named = intent.getStringExtra(CarNotifications.EXTRA_SERVER)?.takeIf { app.kiro.data.ServerIds.valid(it) }
            val server = named?.takeIf { it != container.activeId }
            val rawProfile = intent.getStringExtra(CarNotifications.EXTRA_PROFILE)
            val profile = (if (server != null) rawProfile?.takeIf { it.isNotBlank() } else Contacts.sanitize(rawProfile)) ?: return
            val session = intent.getStringExtra(CarNotifications.EXTRA_SESSION)?.takeIf { it.isNotBlank() }
            when (intent.action) {
                CarNotifications.ACTION_MARK_READ -> container.car.markRead(profile, named, session)
                CarNotifications.ACTION_REPLY -> {
                    val text = RemoteInput.getResultsFromIntent(intent)?.getCharSequence(CarNotifications.REPLY_KEY)?.toString()?.trim()
                    if (text.isNullOrEmpty()) return
                    handedOver = true
                    container.scope.launch {
                        try {
                            container.replyFromNotification(profile, session, text, named)
                        } catch (e: Exception) {
                            // The container reports what went wrong itself; a receiver must never crash the app.
                        } finally {
                            pending?.finish()
                        }
                    }
                }
            }
        } catch (e: Exception) {
            // A receiver must never crash the app.
        } finally {
            if (!handedOver) pending?.finish()
        }
    }
}

package app.kiro.push

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.os.Bundle
import androidx.core.app.NotificationCompat
import app.kiro.data.ServerIds

/**
 * 0.11: every notification that belongs to one Hermes server carries that server's id (and, for a phone action, its kind), so that
 * removing a server, signing out of it, or switching its phone actions off takes back exactly its notifications and nobody else's.
 * Ids are never reused ([app.kiro.data.Settings.nextServerId]), so an id on an old notification can never name another server.
 */
object ServerNotifications {
    private const val EXTRA_SERVER = "app.kiro.notification.SERVER"
    private const val EXTRA_KIND = "app.kiro.notification.KIND"
    private const val KIND_ACTION = "action"

    /** Marks the notification as belonging to [server] (blank = the first server, as everywhere else). [action]: it asks for a phone action. */
    fun mark(b: NotificationCompat.Builder, server: String, action: Boolean = false): NotificationCompat.Builder =
        b.addExtras(Bundle().apply {
            putString(EXTRA_SERVER, server.ifBlank { ServerIds.FIRST })
            if (action) putString(EXTRA_KIND, KIND_ACTION)
        })

    fun serverOf(n: Notification): String? = n.extras?.getString(EXTRA_SERVER)

    private fun isAction(n: Notification) = n.extras?.getString(EXTRA_KIND) == KIND_ACTION

    /** Cancels what [server] has in the notification shade; with [onlyActions] only its phone-action questions. Returns how many went. */
    fun cancelOf(context: Context, server: String, onlyActions: Boolean = false): Int {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return 0
        var n = 0
        val active = try { nm.activeNotifications } catch (e: Exception) { return 0 }
        for (sbn in active) {
            if (serverOf(sbn.notification) != server) continue
            if (onlyActions && !isAction(sbn.notification)) continue
            try { nm.cancel(sbn.tag, sbn.id); n++ } catch (e: Exception) { /* already gone */ }
        }
        return n
    }
}

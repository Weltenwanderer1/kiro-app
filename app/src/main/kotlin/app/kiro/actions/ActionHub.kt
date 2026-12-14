package app.kiro.actions

import app.kiro.data.ServerIds
import app.kiro.push.NtfyMessage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * 0.11: one [ActionEngine] per server. Each has its own ledger (an id is remembered per server), its own switch "phone actions
 * allowed", and writes into its own server's inbox. What the open app shows (questions, notices) is the sum over the servers;
 * a notification button names its server, so a yes from a notification never runs against another server's switch.
 */
class ActionHub(
    private val scope: CoroutineScope,
    private val create: (server: String) -> ActionEngine,
    private val activeId: () -> String,
    /** 0.11: the server is still set up. A late message, tap or intent that names a removed (or never existing) server is dropped, never answered. */
    private val exists: (server: String) -> Boolean = { true },
) {
    private val engines = LinkedHashMap<String, ActionEngine>()
    private val jobs = HashMap<String, List<kotlinx.coroutines.Job>>()
    private val _notices = MutableSharedFlow<ActionNotice>(extraBufferCapacity = 16, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val notices: SharedFlow<ActionNotice> = _notices.asSharedFlow()

    private val _asks = MutableStateFlow<List<PendingAsk>>(emptyList())

    /** The questions of every server for the dialog of the open app, oldest first per server. */
    val asks: StateFlow<List<PendingAsk>> = _asks.asStateFlow()

    @Synchronized
    fun engine(server: String): ActionEngine = engines.getOrPut(server) {
        create(server).also { e ->
            jobs[server] = listOf(
                scope.launch { e.notices.collect { _notices.tryEmit(it) } },
                scope.launch { e.asks.collect { recompute() } },
            )
        }
    }

    private fun recompute() {
        _asks.value = synchronized(this) { engines.values.flatMap { it.asks.value } }
    }

    private fun serverOr(server: String?): String = server?.takeIf { ServerIds.valid(it) } ?: ServerIds.FIRST

    /** One message of a server's action topic. */
    fun handle(m: NtfyMessage, server: String = activeId()) {
        if (exists(server)) engine(server).handle(m)
    }

    /** The dialog's "Ausführen": the question knows which server it came from. */
    fun approve(inboxId: String): ActionOutcome? {
        val e = synchronized(this) { engines.values.firstOrNull { en -> en.asks.value.any { it.inboxId == inboxId } } } ?: return null
        return e.approve(inboxId)
    }

    /** "Ausführen" of a notification: [server] is the one the notification names (none: the first server, as before 0.11). */
    fun approve(inboxId: String, raw: String, on: PhoneControl, server: String?): ActionOutcome? {
        val id = serverOr(server)
        return if (exists(id)) engine(id).approve(inboxId, raw, on) else null
    }

    fun decline(inboxId: String) {
        val e = synchronized(this) { engines.values.firstOrNull { en -> en.asks.value.any { it.inboxId == inboxId } } } ?: return
        e.decline(inboxId)
    }

    fun decline(inboxId: String, raw: String?, server: String?) {
        val id = serverOr(server)
        if (exists(id)) engine(id).decline(inboxId, raw)
    }

    /** The phone actions of [server] went off: its waiting questions in the dialog are withdrawn (its notifications are taken back by the app). */
    fun withdraw(server: String) {
        synchronized(this) { engines[server] }?.dropAsks()
    }

    fun isBlocked(): Boolean = engine(activeId()).isBlocked()

    fun onBackgrounded() = synchronized(this) { engines.values.toList() }.forEach { it.onBackgrounded() }

    fun sweepExpired() = synchronized(this) { engines.values.toList() }.forEach { it.sweepExpired() }

    /** Sign-out of one server: its pending questions and its ledger go. */
    fun clear(server: String = activeId()) {
        if (exists(server)) engine(server).clear()
    }

    /** The server is gone: its engine goes with it. */
    fun remove(server: String) {
        synchronized(this) {
            engines.remove(server)?.clear()
            jobs.remove(server)?.forEach { it.cancel() }
        }
        recompute()
    }
}

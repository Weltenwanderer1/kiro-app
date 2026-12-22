package app.kiro

import android.app.Application
import android.content.Context
import app.kiro.actions.ActionLedger
import app.kiro.actions.PrefsActionLedger
import app.kiro.data.DraftBook
import app.kiro.data.EncryptedDraftStorage
import app.kiro.data.EncryptedSeenSessionStorage
import app.kiro.data.PersistentCookieJar
import app.kiro.data.SecureBox
import app.kiro.data.ServerIds
import app.kiro.outbox.EncryptedOutboxFiles
import app.kiro.outbox.EncryptedOutboxStorage
import app.kiro.protocol.Outbox
import app.kiro.protocol.ScheduledStore
import app.kiro.push.FileInboxStorage
import app.kiro.push.Inbox
import app.kiro.push.PrefsPushState
import app.kiro.schedule.EncryptedScheduledStorage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import java.io.File

/**
 * Everything the phone stores for ONE Hermes server (0.11), apart from the preferences in [app.kiro.data.ServerScope]: the login
 * cookies, the inbox, the offline queue and its files, the scheduled messages, the remembered conversation rows, the push
 * cursor and the phone-action ledger. Each has its own file (or preferences file); the first server's names are those of 0.10
 * ([ServerIds.name]), so nothing was moved when 0.11 came. Nothing here is ever shared with another server.
 */
class ServerData(val id: String, private val app: Application, box: SecureBox, baseHttp: OkHttpClient) {
    private val files get() = app.filesDir

    private fun prefsOf(base: String) = app.getSharedPreferences(ServerIds.name(base, id), Context.MODE_PRIVATE)

    val cookieJar = PersistentCookieJar(prefsOf("kiro_session"), box)

    /** The client of this server: the shared connection pool and the guards, this server's own cookie jar. */
    val okHttp: OkHttpClient = baseHttp.newBuilder().cookieJar(cookieJar).build()

    val pushState = PrefsPushState(prefsOf("kiro_push"))
    val ledger: ActionLedger = PrefsActionLedger(prefsOf("kiro_actions"))

    val inboxStorage = FileInboxStorage(File(files, ServerIds.name("inbox", id, ".json")))
    val inbox = Inbox(inboxStorage, server = id)

    private val outboxStorage = EncryptedOutboxStorage(File(files, ServerIds.name("outbox", id, ".bin")), box)
    val outbox = Outbox(outboxStorage)
    val outboxFiles = EncryptedOutboxFiles(File(files, ServerIds.name("outbox", id)), box, File(app.cacheDir, "outgoing"))

    private val scheduledStorage = EncryptedScheduledStorage(File(files, ServerIds.name("scheduled", id, ".bin")), box)
    val scheduled = ScheduledStore(scheduledStorage)

    /** The composer drafts of this server's conversations, by agent; since 0.14.3 they survive the end of the process. */
    val drafts = DraftBook(EncryptedDraftStorage(File(files, ServerIds.name("drafts", id, ".bin")), box))

    /** The rows "Gespräche" has seen (metadata only) and when each was looked at: the base of the bell. */
    val seenSessions = EncryptedSeenSessionStorage(File(files, ServerIds.name("seen-sessions", id)), box)

    /** Reads the stored lists off the main thread; whatever arrived meanwhile stays (see the stores' own `load`). */
    fun load(scope: CoroutineScope, afterInbox: suspend () -> Unit, afterScheduled: suspend () -> Unit) {
        scope.launch(Dispatchers.IO) {
            inbox.load(inboxStorage.load())
            afterInbox()
        }
        scope.launch(Dispatchers.IO) { outbox.load(outboxStorage.load()) }
        scope.launch(Dispatchers.IO) { drafts.run() }
        scope.launch(Dispatchers.IO) {
            scheduled.load(scheduledStorage.load())
            afterScheduled()
        }
    }

    /** Messages that still wait for this server: planned ones and the unsent queue. */
    fun waitingCount(): Int = scheduled.items.value.size + outbox.items.value.size

    /** The server is removed or signed out: its login, lists, files and push cursor are gone. */
    fun wipeData(scope: CoroutineScope) {
        cookieJar.clear()
        outbox.clear()
        scheduled.clear()
        inbox.clear()
        runCatching { ledger.clear() }
        scope.launch(Dispatchers.IO) {
            runCatching { drafts.clear() }
            runCatching { pushState.reset() }
            runCatching { outboxFiles.deleteAll() }
            runCatching { seenSessions.clearAll() }
        }
    }

    /** Removal: what is in memory is emptied, then the files and preference files themselves go, not only their content. */
    fun forget() {
        cookieJar.clear()
        outbox.clear()
        scheduled.clear()
        inbox.clear()
        runCatching { ledger.clear() }
        runCatching { drafts.forget() }
        // The stores write on their own threads: what they still have queued (even the empty list just written) lands first, then the files go.
        runCatching { inbox.sync(); outbox.sync(1_000); scheduled.sync() }
        deleteStorage()
    }

    private fun deleteStorage() {
        runCatching { File(files, ServerIds.name("inbox", id, ".json")).delete() }
        runCatching { File(files, ServerIds.name("outbox", id, ".bin")).delete() }
        runCatching { File(files, ServerIds.name("scheduled", id, ".bin")).delete() }
        runCatching { File(files, ServerIds.name("scheduled", id, ".bin.unreadable")).delete() }
        runCatching { File(files, ServerIds.name("outbox", id)).deleteRecursively() }
        runCatching { File(files, ServerIds.name("seen-sessions", id)).deleteRecursively() }
        for (base in listOf("kiro_session", "kiro_push", "kiro_actions")) {
            runCatching { prefsOf(base).edit().clear().commit() }
            if (id != ServerIds.FIRST) runCatching { app.deleteSharedPreferences(ServerIds.name(base, id)) }
        }
    }
}

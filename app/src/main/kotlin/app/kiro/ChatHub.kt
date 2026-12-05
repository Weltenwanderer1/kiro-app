package app.kiro

import app.kiro.attach.DraftAttachment
import app.kiro.data.Settings
import app.kiro.protocol.ChatBackend
import app.kiro.protocol.ChatController
import app.kiro.protocol.ConnectionState
import app.kiro.protocol.IncomingFrame
import app.kiro.protocol.SessionBrowser
import app.kiro.protocol.SessionListState
import app.kiro.protocol.SessionRow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** Message the user is composing for one contact (text + staged attachments); survives rotation and share intents. */
data class Draft(val text: String = "", val attachments: List<DraftAttachment> = emptyList())

/** Everything per contact: the conversation controller, the composer draft, the session list. */
class ChatHub(
    private val backend: ChatBackend,
    private val events: Flow<IncomingFrame.Event>,
    connection: StateFlow<ConnectionState>,
    private val scope: CoroutineScope,
    private val settings: Settings,
) {
    val controllers: Map<String, ChatController> =
        Contacts.all.associate { it.profile to ChatController(it.profile, backend, scope, events, connection) }

    private val drafts = Contacts.all.associate { it.profile to MutableStateFlow(Draft()) }
    private val browsers = Contacts.all.associate { it.profile to SessionBrowser(it.profile, backend) }
    private val opened = mutableSetOf<String>()

    fun controller(profile: String): ChatController = controllers.getValue(profile)
    fun draft(profile: String): StateFlow<Draft> = drafts.getValue(profile).asStateFlow()

    /** The "Gespräche" list of one contact. */
    fun browser(profile: String): SessionBrowser = browsers.getValue(profile)
    fun sessions(profile: String): StateFlow<SessionListState> = browser(profile).state

    fun start() {
        controllers.forEach { (profile, c) ->
            c.attach()
            // Remember which conversation each contact had open, so the app reopens where Günther left off.
            // A chat shown for reading only (Telegram) is not "the open chat": the app must not reopen it as one after a restart.
            scope.launch {
                c.state.map { it.sessionId to (it.readOnly != null) }.distinctUntilChanged().collect { (id, readOnly) ->
                    if (!readOnly && (id != null || opened.contains(profile))) settings.setLastSession(profile, id)
                }
            }
        }
        // Another client (or a turn finishing) changed the list: reload quietly, but only a list somebody already looked at.
        scope.launch {
            events.filter { it.type == "sessions.changed" }.collect { browsers.values.forEach { b -> launch { runCatching { b.changedElsewhere() } } } }
        }
    }

    /** First visit of a contact in this process: reopen the last conversation (or start a draft). */
    fun ensureOpen(profile: String) {
        if (!opened.add(profile)) return
        scope.launch { controller(profile).open(settings.lastSession(profile)) }
    }

    fun openSession(profile: String, sessionId: String?) {
        opened.add(profile)
        scope.launch { controller(profile).open(sessionId) }
    }

    fun refreshSessions(profile: String) {
        scope.launch { runCatching { browser(profile).refresh() } }
    }

    /**
     * A row of the list was tapped. Our own chats are resumed and carried on in the same context; a Telegram chat is only read
     * (resuming it would mount it on the Telegram lane, see ChatController.openReadOnly); automatic runs are read like Telegram.
     */
    fun openRow(profile: String, row: SessionRow) {
        opened.add(profile)
        scope.launch { if (row.isOwn) controller(profile).open(row.id) else controller(profile).openReadOnly(row) }
    }

    /** "Hier weitermachen" in a read-only chat: a fresh app chat whose composer starts with the short reference. */
    fun continueHere(profile: String) {
        scope.launch { controller(profile).continueFromReadOnly()?.let { setDraftText(profile, it) } }
    }

    /** Deleting the chat that is open leaves an empty draft behind instead of a dead screen. */
    fun deleteRow(profile: String, row: SessionRow) {
        scope.launch {
            val wasOpen = controller(profile).sessionId == row.id
            if (browser(profile).delete(row) && wasOpen) controller(profile).open(null)
        }
    }

    fun setDraftText(profile: String, text: String) = drafts.getValue(profile).update { it.copy(text = text) }
    fun addAttachment(profile: String, a: DraftAttachment) = drafts.getValue(profile).update { it.copy(attachments = it.attachments + a) }
    fun removeAttachment(profile: String, id: String) =
        drafts.getValue(profile).update { d -> d.copy(attachments = d.attachments.filterNot { it.id == id }) }

    fun clearDraft(profile: String) {
        drafts.getValue(profile).value = Draft()
    }

    /** Share-sheet content lands in the chosen contact's composer, ready to edit and send. */
    fun receiveShare(profile: String, text: String, files: List<DraftAttachment>) {
        drafts.getValue(profile).update { d ->
            d.copy(text = listOf(d.text, text).filter { it.isNotBlank() }.joinToString("\n"), attachments = d.attachments + files)
        }
    }

    fun reset() {
        controllers.values.forEach { it.detachController() }
        opened.clear()
    }
}

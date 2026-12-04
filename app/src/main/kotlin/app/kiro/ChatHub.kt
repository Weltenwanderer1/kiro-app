package app.kiro

import app.kiro.attach.DraftAttachment
import app.kiro.data.Settings
import app.kiro.protocol.ChatBackend
import app.kiro.protocol.ChatController
import app.kiro.protocol.ConnectionState
import app.kiro.protocol.IncomingFrame
import app.kiro.protocol.SessionRow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** Message the user is composing for one contact (text + staged attachments); survives rotation and share intents. */
data class Draft(val text: String = "", val attachments: List<DraftAttachment> = emptyList())

/** Everything per contact: the conversation controller, the composer draft, the session list. */
class ChatHub(
    private val backend: ChatBackend,
    events: Flow<IncomingFrame.Event>,
    connection: StateFlow<ConnectionState>,
    private val scope: CoroutineScope,
    private val settings: Settings,
) {
    val controllers: Map<String, ChatController> =
        Contacts.all.associate { it.profile to ChatController(it.profile, backend, scope, events, connection) }

    private val drafts = Contacts.all.associate { it.profile to MutableStateFlow(Draft()) }
    private val sessionLists = Contacts.all.associate { it.profile to MutableStateFlow<List<SessionRow>>(emptyList()) }
    private val opened = mutableSetOf<String>()

    fun controller(profile: String): ChatController = controllers.getValue(profile)
    fun draft(profile: String): StateFlow<Draft> = drafts.getValue(profile).asStateFlow()
    fun sessions(profile: String): StateFlow<List<SessionRow>> = sessionLists.getValue(profile).asStateFlow()

    fun start() {
        controllers.forEach { (profile, c) ->
            c.attach()
            // Remember which conversation each contact had open, so the app reopens where Günther left off.
            scope.launch { c.state.map { it.sessionId }.distinctUntilChanged().collect { if (it != null || opened.contains(profile)) settings.setLastSession(profile, it) } }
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
        scope.launch {
            runCatching { backend.listSessions(profile) }.onSuccess { rows ->
                sessionLists.getValue(profile).value = rows.sortedByDescending { it.sortKey }
            }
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

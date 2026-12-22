package app.kiro

import app.kiro.i18n.Lang
import app.kiro.i18n.text
import app.kiro.attach.DraftAttachment
import app.kiro.attach.Prepared
import app.kiro.data.DraftBook
import app.kiro.done.DoneBell
import app.kiro.protocol.LiveModelChoice
import app.kiro.protocol.ChatBackend
import app.kiro.protocol.ChatController
import app.kiro.protocol.ConnectionState
import app.kiro.protocol.Outbox
import app.kiro.protocol.OutboxFiles
import app.kiro.protocol.QueuedAttachment
import app.kiro.protocol.QueuedMessage
import app.kiro.protocol.ScheduledStore
import app.kiro.protocol.IncomingFrame
import app.kiro.protocol.LiveModel
import app.kiro.protocol.LiveModelResolution
import app.kiro.protocol.ModelOption
import app.kiro.protocol.ChatOffer
import app.kiro.protocol.MemoryQuickPickStore
import app.kiro.protocol.ModelCatalog
import app.kiro.protocol.QuickPickStore
import app.kiro.protocol.QuickPicker
import app.kiro.protocol.SeenSessionStorage
import app.kiro.protocol.SessionBrowser
import app.kiro.protocol.SessionListState
import app.kiro.protocol.SessionRow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** Message the user is composing for one contact (text + staged attachments); survives rotation and share intents. */
data class Draft(val text: String = "", val attachments: List<DraftAttachment> = emptyList()) {
    val isEmpty: Boolean get() = text.isBlank() && attachments.isEmpty()

    /** This draft with [later] behind it: both texts, all files. */
    operator fun plus(later: Draft) =
        Draft(listOf(text, later.text).filter { it.isNotBlank() }.joinToString("\n"), attachments + later.attachments)
}

/** What the hub reads and writes about its server (0.11: per server; [app.kiro.data.ServerScope] is the real one). */
interface ChatHubPrefs {
    fun lastSession(profile: String): String?
    fun setLastSession(profile: String, sessionId: String?)
    fun liveChoice(): LiveModelChoice
}

/** Everything per contact: the conversation controller, the composer draft, the session list. */
class ChatHub(
    private val backend: ChatBackend,
    private val events: Flow<IncomingFrame.Event>,
    private val connection: StateFlow<ConnectionState>,
    private val scope: CoroutineScope,
    private val settings: ChatHubPrefs,
    /** Offline queue (0.5): messages written without a connection wait here and go out by themselves. */
    outbox: Outbox? = null,
    outboxFiles: OutboxFiles? = null,
    /** "Bearbeiten" of a queued message: puts a stored file back as a draft attachment. */
    private val restoreFile: (suspend (QueuedAttachment) -> DraftAttachment)? = null,
    onQueueSent: (Int) -> Unit = {},
    /** 0.9.4: scheduled messages ("Senden planen") and what to do when a queued message went out. */
    scheduled: ScheduledStore? = null,
    onDelivered: (QueuedMessage) -> Unit = {},
    /** 0.9.5: where the "Gespräche" list remembers the rows it has seen (metadata only); null = for this process only. */
    private val seen: SeenSessionStorage? = null,
    /** The agents of this server (0.11); the hub of the active server takes the app's list. */
    private val profiles: List<String> = Contacts.all.map { it.profile },
    /** 0.11: where the drafts live; the container keeps one per server, so a draft is still there after a switch to another server and back. */
    draftBook: DraftBook = DraftBook(),
    /** 0.13: this server's store of the quick picker (recent models, recommendation, "New" badge) and of "Offer in chat". */
    private val quickStore: QuickPickStore = MemoryQuickPickStore(),
    /** 0.13: `GET api/model/recommended-default` of this server (agent, provider) -> model id; null = no recommendation. */
    recommend: (suspend (profile: String, provider: String) -> String)? = null,
) {
    private val browsers = profiles.associateWith { SessionBrowser(it, backend, seen = seen) }

    /** 0.13: the quick picker of an empty new chat, one per agent. */
    private val quickPickers: Map<String, QuickPicker> = profiles.associateWith { p ->
        QuickPicker(p, quickStore, recommend?.let { r -> { provider: String -> r(p, provider) } })
    }

    fun quick(profile: String): QuickPicker = quickPickers[profile] ?: quickPickers.getValue(profiles.first())

    /** The catalogue of the server narrowed to what this server offers in the chat (a pending decision of 0.13 is taken here). */
    private fun offered(all: ModelCatalog): ModelCatalog = ChatOffer.settle(quickStore, all).filter(all)

    /** "Offer in chat" of this server as it is stored now. */
    fun chatOffer(): ChatOffer = ChatOffer.load(quickStore)

    /** The switches changed: stored, and every loaded catalogue is narrowed again. */
    fun setChatOffer(offer: ChatOffer) {
        ChatOffer.save(quickStore, offer)
        controllers.values.forEach { it.reapplyOffer() }
    }

    val controllers: Map<String, ChatController> =
        profiles.associateWith { profile ->
            ChatController(
                profile, backend, scope, events, connection,
                outbox = outbox, outboxFiles = outboxFiles, onQueueSent = onQueueSent,
                scheduled = scheduled, onDelivered = onDelivered,
                // "Not found" on opening: the conversation is gone, so the list stops showing it.
                onNotFound = { id -> scope.launch { runCatching { browsers.getValue(profile).forget(id) } } },
                offer = ::offered,
                attachmentOnlyText = { Lang.s(R.string.chat_see_attachment) },
                onTurnDone = { sel -> quick(profile).recordTurn(sel, controllers[profile]?.catalog?.value?.catalog) },
            )
        }

    /** 0.9.6: the bell „Heute erledigt“, fed by the picker rows of every agent and the turns of the open chats. */
    val bell = DoneBell(
        scope, profiles,
        rows = { p -> browsers.getValue(p).state.map { it.rows }.distinctUntilChanged() },
        viewed = { p -> browsers.getValue(p).viewed },
        markViewed = { p, id, at -> browsers.getValue(p).markViewed(id, at) },
        reload = { p -> browsers.getValue(p).refresh(quiet = true) },
    )

    private val drafts = profiles.associateWith { draftBook.of(it) }
    private val opened = mutableSetOf<String>()

    private val warming = java.util.concurrent.ConcurrentHashMap<String, Job>()

    /**
     * The controller of an agent. An agent the server has dropped since (the list is the server's, 0.10) falls back to the default
     * agent, like [Contacts.byProfile] does for what is drawn: never a crash, and never a request for a profile that is not there.
     */
    fun controller(profile: String): ChatController = controllers[profile] ?: controllers.getValue(profiles.first())
    fun draft(profile: String): StateFlow<Draft> = drafts.getValue(profile).asStateFlow()

    /** The "Gespräche" list of one contact. */
    fun browser(profile: String): SessionBrowser = browsers.getValue(profile)
    fun sessions(profile: String): StateFlow<SessionListState> = browser(profile).state

    fun start() {
        controllers.forEach { (profile, c) ->
            c.attach()
            // Remember which conversation each contact had open, so the app reopens where the user left off.
            // A chat shown for reading only (Telegram) is not "the open chat": the app must not reopen it as one after a restart.
            scope.launch {
                c.state.map { it.sessionId to (it.readOnly != null) }.distinctUntilChanged().collect { (id, readOnly) ->
                    if (!readOnly && (id != null || opened.contains(profile))) settings.setLastSession(profile, id)
                }
            }
        }
        // Another client (or a turn finishing) changed the list: reload quietly. 0.9.6: every agent's list, also one nobody opened
        // (the bell needs the rows of all of them).
        scope.launch {
            events.filter { it.type == "sessions.changed" }.collect { browsers.values.forEach { b -> launch { runCatching { b.changedElsewhere(force = true) } } } }
        }
        // The bell: follow every open chat's turns, and load the lists as soon as the connection is there.
        controllers.forEach { (profile, c) -> bell.watch(profile, c.state) }
        scope.launch {
            connection.map { it is ConnectionState.Connected }.distinctUntilChanged().filter { it }.collect { bell.refresh() }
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

    /**
     * "Live-Gespräch starten" (0.9): [profile] gets a brand-new chat with [option]/[effort] for this session only. The chat that
     * was open is not interrupted (a running turn stays on the server). The session itself is created in the background
     * ([warmSession]) while the microphone opens, so the model and depth are set before the first sentence is sent.
     */
    suspend fun openLive(profile: String, option: ModelOption?, effort: String?) {
        opened.add(profile)
        controller(profile).openFresh(option, effort)
        warming[profile] = scope.launch { runCatching { controller(profile).warmSession() } }
    }

    /**
     * The one start of a live conversation (0.9.7), for the live button and for "Hey Kiro" alike, and independent of any screen:
     * the model list comes from the server (waits [CATALOG_WAIT_MS] at most), the live model and depth of the settings are resolved
     * against it (a model that is gone there falls back to the server default, [LiveModelResolution.notice] says so), then
     * [openLive]. The caller opens the talk mode afterwards and calls [closeLive] when it is over.
     */
    suspend fun startLive(profile: String): LiveModelResolution {
        val c = controller(profile)
        if (c.catalog.value.catalog == null) withTimeoutOrNull(CATALOG_WAIT_MS) { c.loadCatalog() }
        val live = LiveModel.resolve(c.catalog.value.catalog, settings.liveChoice())
        openLive(profile, live.option, live.effort)
        return live
    }

    /** The live conversation is over: a chat that never got a word is not left behind as an empty "Neues Gespräch". */
    fun closeLive(profile: String) {
        // Waits for the warm-up: ending the talk within a blink of the tap must not leave the just-created session behind.
        scope.launch {
            warming.remove(profile)?.join()
            runCatching { controller(profile).discardEmptySession() }
        }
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
        scope.launch { controller(profile).continueFromReadOnly()?.let { setDraftText(profile, it.text()) } }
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

    /**
     * Sends what is in the composer as a message. Preparing the photos takes a moment, and the work belongs to the hub, not to the
     * screen: turning the phone meanwhile does not lose the message. When it cannot be prepared ([onFailed] gets the reason) or the
     * hub ends first (server switch, sign-out), text and files are back in the composer. [cleanup] drops a staged file once it is sent.
     */
    fun sendDraft(profile: String, prepare: suspend (List<DraftAttachment>) -> Prepared, cleanup: (DraftAttachment) -> Unit, onFailed: (String) -> Unit) {
        val d = drafts.getValue(profile).value
        if (d.isEmpty) return
        clearDraft(profile)
        scope.launch {
            val prepared = try {
                prepare(d.attachments)
            } catch (e: CancellationException) {
                restoreDraft(profile, d)
                throw e
            }
            when (prepared) {
                is Prepared.Ok -> {
                    controller(profile).send(d.text, prepared.items)
                    d.attachments.forEach(cleanup)
                }
                is Prepared.Failed -> {
                    restoreDraft(profile, d)
                    onFailed(prepared.text)
                }
            }
        }
    }

    /** "Umlenken": the text of the composer goes into the running turn. When the server does not take it, it is back in the composer. */
    fun steerDraft(profile: String) {
        val text = drafts.getValue(profile).value.text
        if (text.isBlank()) return
        setDraftText(profile, "")
        scope.launch {
            val taken = try {
                controller(profile).steer(text)
            } catch (e: CancellationException) {
                restoreDraft(profile, Draft(text))
                throw e
            }
            if (!taken) restoreDraft(profile, Draft(text))
        }
    }

    /** Puts [d] back in front of whatever was written since. */
    private fun restoreDraft(profile: String, d: Draft) = drafts.getValue(profile).update { d + it }

    /** Share-sheet content lands in the chosen contact's composer, ready to edit and send. */
    fun receiveShare(profile: String, text: String, files: List<DraftAttachment>) {
        drafts.getValue(profile).update { d ->
            d.copy(text = listOf(d.text, text).filter { it.isNotBlank() }.joinToString("\n"), attachments = d.attachments + files)
        }
    }

    /**
     * "Bearbeiten" on a queued message: it leaves the queue and its text and files are back in the composer, ready to change
     * and send again. Files that cannot be read any more are left out (the text is not lost).
     */
    fun editQueued(profile: String, id: String) {
        scope.launch {
            val c = controller(profile)
            val m = c.takeQueued(id) ?: return@launch
            val files = m.attachments.mapNotNull { a -> runCatching { restoreFile?.invoke(a) }.getOrNull() }
            c.releaseQueuedFiles(id)
            val d = drafts.getValue(profile)
            d.update { cur -> cur.copy(text = listOf(cur.text, m.text).filter { it.isNotBlank() }.joinToString("\n"), attachments = cur.attachments + files) }
        }
    }

    /**
     * 0.9.4 "Bearbeiten" on a scheduled message: it leaves the schedule ([take]) and its text and files are back in the composer.
     * [release] deletes the stored copies of the files once they are restored. Files that cannot be read are left out; the text stays.
     */
    fun editScheduled(profile: String, m: app.kiro.protocol.ScheduledMessage, release: () -> Unit) {
        scope.launch {
            val files = m.attachments.mapNotNull { a -> runCatching { restoreFile?.invoke(a) }.getOrNull() }
            release()
            val d = drafts.getValue(profile)
            d.update { cur -> cur.copy(text = listOf(cur.text, m.text).filter { it.isNotBlank() }.joinToString("\n"), attachments = cur.attachments + files) }
        }
    }

    fun reset() {
        controllers.values.forEach { it.detachController() }
        opened.clear()
    }

    companion object {
        /** How long a live start waits for the model list before it uses the server default. */
        const val CATALOG_WAIT_MS = 2_500L
    }
}

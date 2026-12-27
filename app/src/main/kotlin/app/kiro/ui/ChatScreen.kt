package app.kiro.ui

import app.kiro.i18n.text
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.Send
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.hazeSource
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import app.kiro.R
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import app.kiro.Contact
import app.kiro.Draft
import app.kiro.media.MediaCache
import app.kiro.protocol.ChatItem
import app.kiro.protocol.ChatScreenState
import app.kiro.protocol.PromptState
import app.kiro.protocol.QueuedMessage
import app.kiro.protocol.SlashCatalog
import app.kiro.protocol.SlashCatalogState

/** Everything the chat UI can ask for; the host wires it to the controller. */
class ChatActions(
    val onSend: () -> Unit,
    val onStop: () -> Unit,
    val onSteer: () -> Unit,
    val onDraftText: (String) -> Unit,
    val onPickImage: () -> Unit,
    val onPickFile: () -> Unit,
    val onCamera: () -> Unit,
    val onRemoveAttachment: (String) -> Unit,
    val onAnswer: (ChatItem.Prompt, String) -> Unit,
    val onRetry: (String) -> Unit,
    val onReload: () -> Unit,
    val onLoadOlder: () -> Unit,
    val onDismissError: () -> Unit,
    val onOpenModel: () -> Unit = {},
    /** Microphone button (empty composer): starts the talk mode for this chat. */
    val onMic: () -> Unit = {},
    /** "Befehle neu laden" at the end of the "/" suggestions. */
    val onReloadCommands: () -> Unit = {},
    /** "Hier weitermachen" below a chat that is shown for reading only. */
    val onContinueHere: () -> Unit = {},
    /** Offline queue (0.5), long press on a waiting bubble: "Jetzt senden" (also "Senden" of a message that was too old). */
    val onQueuedSendNow: (String) -> Unit = {},
    /** "Bearbeiten": the message goes back into the composer. */
    val onQueuedEdit: (String) -> Unit = {},
    /** "Verwerfen". */
    val onQueuedDiscard: (String) -> Unit = {},
    /** 0.9.4: the send button was held ("Senden planen"). */
    val onSchedule: () -> Unit = {},
    /** 0.9.4: a scheduled message in the chat: "Zeit ändern", "Jetzt senden", "Bearbeiten", "Löschen". */
    val onScheduledChangeTime: (String) -> Unit = {},
    val onScheduledSendNow: (String) -> Unit = {},
    val onScheduledEdit: (String) -> Unit = {},
    val onScheduledDelete: (String) -> Unit = {},
)

/**
 * One visual row: a single item, or a run of consecutive tool chips shown together. With [showTools] off the tool items
 * are left out of the list (only what is drawn; the chat state, the running dots and the prompts are untouched).
 */
sealed interface Row_ {
    val key: String

    data class One(val item: ChatItem) : Row_ { override val key get() = item.id }
    data class Tools(val tools: List<ChatItem.Tool>) : Row_ { override val key get() = "tools:" + tools.first().id }
}

fun groupRows(items: List<ChatItem>, showTools: Boolean, showNotices: Boolean = true): List<Row_> {
    val out = mutableListOf<Row_>()
    var run = mutableListOf<ChatItem.Tool>()
    fun flush() { if (run.isNotEmpty()) { out += Row_.Tools(run); run = mutableListOf() } }
    for (i in items) {
        if (i is ChatItem.Tool) {
            if (showTools) run += i
        } else {
            flush()
            // A notice is the server talking to the model (a finished background process, a Kanban card); hidden on request.
            if (showNotices || !isNotice(i)) out += Row_.One(i)
        }
    }
    flush()
    return out
}

/** A row the server wrote to itself rather than to the reader: hidden with the notices (settings, default off). */
private fun isNotice(i: ChatItem): Boolean =
    i is ChatItem.Notice || (i is ChatItem.Assistant && i.notice)

/** Programmatic scrolling in progress: the "did the user scroll away?" tracker must not read our own scrolls as the user's. */
internal class AutoScroll {
    var running = false
    var animating = false
}

/** What the chat last showed of the user's own messages, to tell "I just sent something" from older pages or a reload. */
internal class SentTracker {
    private var users = -1
    private var lastId: String? = null
    private var queued = 0

    /**
     * True when this state is the result of the user sending a message: one more user message at the END of the chat, or a new
     * message in the offline queue. Older pages (prepended), a reload with other ids, and a queued message that leaves the outbox
     * (it is the same message, sent earlier) do not count.
     */
    fun consume(users: Int, lastUserId: String?, queued: Int): Boolean {
        val own = (users > this.users && lastUserId != this.lastId && queued >= this.queued) || queued > this.queued
        this.users = users; this.lastId = lastUserId; this.queued = queued
        return own
    }
}

/** Up to this many rows away the jump to the newest message is animated, farther away it is direct (a long animation is just waiting). */
internal const val SMOOTH_ROWS = 4

internal fun smoothToEnd(lastVisibleIndex: Int, endIndex: Int): Boolean = endIndex - lastVisibleIndex in 1..SMOOTH_ROWS

/** The "to the newest message" button only appears when the list has been away from the bottom this long: streaming flickers it for a frame or two. */
internal const val AWAY_BEFORE_BUTTON_MS = 180L

@Composable
fun ChatScreen(
    contact: Contact,
    screen: ChatScreenState,
    draft: Draft,
    media: MediaCache,
    actions: ChatActions,
    modifier: Modifier = Modifier,
    /** Text of the model chip in the header, e.g. `Sonnet 5.5 · hoch`; the chip is hidden when null. */
    modelChip: String? = null,
    /** The "/" commands of this contact; the suggestion list above the composer is built from them. */
    commands: SlashCatalogState = SlashCatalogState(),
    /** Messages of this chat that wait for a connection, oldest first; shown below the conversation. */
    queued: List<QueuedMessage> = emptyList(),
    /** 0.9.4: messages of this chat planned for later, soonest first; shown below the waiting ones with a clock and their time. */
    scheduled: List<app.kiro.protocol.ScheduledMessage> = emptyList(),
    /** Raised by the widget's "Schreiben": every increase puts the cursor in the composer and opens the keyboard. */
    focusRequest: Int = 0,
    /** Search hit (0.7): the start of a message to scroll to once the chat is open; older pages are loaded on the way, a few at most. */
    findText: String? = null,
    /** The conversation the hit belongs to: nothing is looked for in another one (the chat opens a moment after the tap). */
    findSession: String? = null,
    onFindDone: () -> Unit = {},
    /** "Werkzeug-Aufrufe anzeigen" (settings, default off): the tool chips between the messages. */
    showToolCalls: Boolean = false,
    /** "Server-Mitteilungen anzeigen" (settings, default off): notice rows such as a finished background process. */
    showServerNotices: Boolean = false,
    /** 0.8.1: the contact bar and connection banner. Drawn in a glass bar over the list, which runs behind it. */
    topBar: @Composable ColumnScope.() -> Unit = {},
    /** 0.8.1: where the snackbar sits: directly above the composer bar (and above it the "to the newest message" button). */
    snackbarHost: @Composable () -> Unit = {},
    /** 0.13: the model quick picker; drawn only while this is an empty new chat (no session, no message yet). */
    quickPick: QuickPickUi? = null,
) {
    val chat = screen.chat
    val rows = remember(chat.items, showToolCalls, showServerNotices) { groupRows(chat.items, showToolCalls, showServerNotices) }
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    var stick by remember { mutableStateOf(true) }
    var newBelow by remember { mutableStateOf(false) }
    val auto = remember { AutoScroll() }
    val sent = remember { SentTracker() }
    var findTries by remember(findText) { mutableIntStateOf(0) }

    // Glass bars (0.8.1): the list fills the whole area and is the blur source; the bars are measured and the list keeps its content clear of them.
    val haze = remember { HazeState() }
    val density = LocalDensity.current
    var topPx by remember { mutableIntStateOf(0) }
    var barPx by remember { mutableIntStateOf(0) }
    // The keyboard lifts the composer bar; the list keeps its last message above the whole stack (bar + keyboard).
    val bottomPx = barPx + WindowInsets.ime.getBottom(density)
    val topDp = with(density) { topPx.toDp() }
    val bottomDp = with(density) { bottomPx.toDp() }

    // The list: [older] rows queued [typing] [end]. The 1 dp "end" item is what we scroll to: it is always last, so the list
    // lands with the bottom of the last message at the bottom edge, however tall that message is.
    val showTyping = chat.running && chat.items.lastOrNull() !is ChatItem.Assistant && !chat.hasOpenPrompt
    val endIndex = (if (screen.historyCursor != null) 1 else 0) + rows.size + queued.size + scheduled.size + (if (showTyping) 1 else 0)
    val listShown = !screen.loading && !(rows.isEmpty() && queued.isEmpty() && scheduled.isEmpty() && chat.items.isEmpty())

    LaunchedEffect(findText, findSession, rows, screen.loading, screen.olderLoading, screen.sessionId) {
        if (findText == null || screen.loading || screen.olderLoading) return@LaunchedEffect
        if (findSession != null && findSession != (screen.sessionId ?: screen.readOnly?.sourceId)) return@LaunchedEffect
        val needle = app.kiro.search.SearchText.fold(findText, loose = false)
        val at = rows.indexOfFirst { r ->
            val t = ((r as? Row_.One)?.item).let { (it as? ChatItem.User)?.text ?: (it as? ChatItem.Assistant)?.text }
            t != null && app.kiro.search.SearchText.fold(t.trim().replace(Regex("\\s+"), " "), loose = false).startsWith(needle)
        }
        when {
            at >= 0 -> {
                stick = false
                auto.running = true
                try { listState.scrollToItem(at + if (screen.historyCursor != null) 1 else 0) } finally { auto.running = false }
                onFindDone()
            }
            screen.historyCursor != null && findTries < 4 -> { findTries++; actions.onLoadOlder() }
            else -> onFindDone()
        }
    }

    // At the bottom = nothing more to scroll forward (the end item counts, so a tall last message must be fully in view).
    val atBottom by remember { derivedStateOf { !listState.canScrollForward } }

    // The user dragging or flinging decides whether the list keeps following: away from the bottom = stop, back at the bottom = follow again.
    LaunchedEffect(listState) {
        snapshotFlow { listState.isScrollInProgress to atBottom }.collect { (scrolling, bottom) -> if (scrolling && !auto.running) stick = bottom }
    }

    // Another conversation (or contact) opens at the newest message.
    val chatKey = contact.profile + "/" + (screen.sessionId ?: screen.readOnly?.sourceId)
    LaunchedEffect(chatKey) { if (findText == null) { stick = true; newBelow = false } }

    // New row at the end while the user is reading further up: a dot on the button.
    val lastKey = rows.lastOrNull()?.key ?: queued.lastOrNull()?.id
    LaunchedEffect(lastKey) { if (!stick && findText == null && lastKey != null) newBelow = true }

    // Follow the newest text, and after the user's own send always go all the way down (also from far up).
    val tailLen = (chat.items.lastOrNull() as? ChatItem.Assistant)?.text?.length ?: 0
    val users = chat.items.count { it is ChatItem.User }
    val lastUserId = chat.items.lastOrNull { it is ChatItem.User }?.id
    LaunchedEffect(endIndex, tailLen, screen.loading, queued.size, bottomPx, users, lastUserId, chatKey) {
        val own = sent.consume(users, lastUserId, queued.size)
        if (own && findText == null) { stick = true; newBelow = false }
        if (!stick || findText != null || (rows.isEmpty() && queued.isEmpty())) return@LaunchedEffect
        if (auto.animating) return@LaunchedEffect // a smooth jump is on its way; it ends at the end item
        val lastVisible = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1
        if (own && smoothToEnd(lastVisible, endIndex)) {
            scope.launch { listState.animateToEnd(auto, endIndex) }
        } else {
            auto.running = true
            try { listState.scrollToItem(endIndex) } finally { auto.running = false }
        }
    }

    // The button: shown after being away from the bottom for a moment, gone the instant we are back.
    var showButton by remember { mutableStateOf(false) }
    LaunchedEffect(listState) {
        snapshotFlow { !atBottom }.collectLatest { away ->
            if (away) { delay(AWAY_BEFORE_BUTTON_MS); showButton = true } else { showButton = false; newBelow = false }
        }
    }
    val toNewest: () -> Unit = {
        stick = true
        newBelow = false
        scope.launch {
            val lastVisible = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1
            if (smoothToEnd(lastVisible, endIndex)) listState.animateToEnd(auto, endIndex)
            else { auto.running = true; try { listState.scrollToItem(endIndex) } finally { auto.running = false } }
        }
    }

    val readOnly = screen.readOnly
    Box(modifier.fillMaxSize()) {
        Box(Modifier.fillMaxSize().hazeSource(haze).pointerInput(Unit) { detectTapGestures { } }) {
            when {
                screen.loading -> CircularProgressIndicator(Modifier.align(Alignment.Center), color = KiroColors.Accent)
                !listShown -> EmptyState(
                    contact, Modifier.padding(top = topDp, bottom = bottomDp),
                    quickPick = quickPick?.takeIf { screen.sessionId == null && readOnly == null && !it.state.isEmpty },
                )
                else -> LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = topDp + 8.dp, bottom = bottomDp + 4.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    if (screen.historyCursor != null) {
                        item(key = "older") {
                            TextButton(onClick = actions.onLoadOlder, modifier = Modifier.fillMaxWidth()) {
                                Text(stringResource(if (screen.olderLoading) R.string.ui_loading else R.string.chat_load_older))
                            }
                        }
                    }
                    items(rows, key = { it.key }) { row ->
                        when (row) {
                            is Row_.Tools -> ToolChips(row.tools)
                            is Row_.One -> when (val it = row.item) {
                                is ChatItem.User -> UserBubble(it) { actions.onRetry(it.id) }
                                is ChatItem.Assistant -> AssistantBubble(it, media)
                                is ChatItem.Prompt -> PromptCard(it) { a -> actions.onAnswer(it, a) }
                                is ChatItem.Notice -> NoticeRow(it.text.text())
                                is ChatItem.System -> SystemBubble(it)
                                is ChatItem.Tool -> ToolChips(listOf(it))
                            }
                        }
                    }
                    items(queued, key = { "o:" + it.id }) { m ->
                        QueuedBubble(m, onSendNow = { actions.onQueuedSendNow(m.id) }, onEdit = { actions.onQueuedEdit(m.id) }, onDiscard = { actions.onQueuedDiscard(m.id) })
                    }
                    items(scheduled, key = { "t:" + it.id }) { m ->
                        ScheduledBubble(
                            m, System.currentTimeMillis(),
                            onChangeTime = { actions.onScheduledChangeTime(m.id) }, onSendNow = { actions.onScheduledSendNow(m.id) },
                            onEdit = { actions.onScheduledEdit(m.id) }, onDelete = { actions.onScheduledDelete(m.id) },
                        )
                    }
                    if (showTyping) {
                        item(key = "typing") { TypingDots() }
                    }
                    item(key = "end") { Spacer(Modifier.height(1.dp)) }
                }
            }
        }
        if (screen.syncing) Text(
            stringResource(R.string.chat_syncing), color = KiroColors.TextSoft, style = MaterialTheme.typography.labelSmall,
            modifier = Modifier.align(Alignment.TopCenter).padding(top = topDp + 4.dp).background(KiroColors.SurfaceHigh, RoundedCornerShape(50)).padding(horizontal = 10.dp, vertical = 3.dp),
        )

        // Top glass bar: contact bar, connection banner, model chip.
        Column(Modifier.align(Alignment.TopCenter).fillMaxWidth().onSizeChanged { topPx = it.height }.glassBar(haze).hairlineBottom()) {
            topBar()
            if (modelChip != null) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 5.dp), horizontalArrangement = Arrangement.Center) {
                    ModelChip(modelChip, if (screen.pending != null) KiroColors.Warn else contact.color, actions.onOpenModel)
                }
            }
        }

        // Bottom: what floats over the list (button, snackbar, "/" suggestions) and under it the glass bar with the composer.
        Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth().imePadding()) {
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
                ScrollToNewestButton(visible = showButton, dot = newBelow, onClick = toNewest)
            }
            snackbarHost()
            if (readOnly == null && draft.text.startsWith("/") && draft.attachments.isEmpty()) {
                // Only while the line is a lone "/word" (no space yet): the list narrows as the user types and disappears at the first space.
                Box(Modifier.padding(horizontal = 8.dp)) {
                    SlashSuggestions(commands, draft.text, onPick = { actions.onDraftText("$it ") }, onReload = actions.onReloadCommands)
                }
            }
            // imePadding is on the whole stack above, so the blur only covers the bar itself, never the area under the keyboard.
            Column(Modifier.fillMaxWidth().onSizeChanged { barPx = it.height }.glassBar(haze).hairlineTop().navigationBarsPadding()) {
                screen.error?.let { ErrorBar(it.text(), actions.onReload, actions.onDismissError) }
                if (readOnly != null) ReadOnlyBar(readOnly.origin.text(), actions.onContinueHere)
                else Composer(contact, draft, running = chat.running, actions = actions, focusRequest = focusRequest)
            }
        }
    }
}

/** Smooth jump to the end item; a user drag cancels it (the scroll mutex lets the user win), and the flags are always reset. */
internal suspend fun LazyListState.animateToEnd(auto: AutoScroll, endIndex: Int) {
    auto.running = true
    auto.animating = true
    try { animateScrollToItem(endIndex) } finally { auto.animating = false; auto.running = false }
}

/**
 * Round "to the newest message" button, bottom right above the composer (48 dp, X style: dark disc, 1 px border, chevron).
 * A small blue dot says that something new arrived below while the user was reading further up.
 */
@Composable
internal fun ScrollToNewestButton(visible: Boolean, dot: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val label = stringResource(R.string.chat_to_newest)
    val newMessages = stringResource(R.string.chat_new_messages)
    AnimatedVisibility(
        visible = visible, modifier = modifier,
        enter = fadeIn(tween(140)) + scaleIn(tween(140), initialScale = 0.8f),
        exit = fadeOut(tween(120)) + scaleOut(tween(120), targetScale = 0.8f),
    ) {
        Box(Modifier.padding(end = 12.dp, bottom = 8.dp).size(48.dp)) {
            Box(
                Modifier.size(48.dp).clip(CircleShape).background(KiroColors.Surface).border(1.dp, KiroColors.OutlineStrong, CircleShape)
                    .clickable(role = Role.Button, onClick = onClick)
                    .semantics { contentDescription = label; if (dot) stateDescription = newMessages },
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.Default.KeyboardArrowDown, contentDescription = null, tint = KiroColors.Text, modifier = Modifier.size(28.dp))
            }
            if (dot) Box(Modifier.align(Alignment.TopEnd).offset(x = (-1).dp, y = 1.dp).size(12.dp).background(KiroColors.Accent, CircleShape).border(2.dp, KiroColors.Ground, CircleShape))
        }
    }
}

/** A chat of another surface (Telegram) is read here; carrying on starts a new app chat with a short reference. */
@Composable
private fun ReadOnlyBar(origin: String, onContinue: () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp)) {
        Text(
            stringResource(R.string.chat_read_only, origin),
            color = KiroColors.TextSoft, style = MaterialTheme.typography.labelMedium, modifier = Modifier.padding(bottom = 6.dp),
        )
        PrimaryButton(onClick = onContinue, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.chat_continue_here)) }
    }
}

/** The "/" suggestions: name and short description, narrowing while typing; a tap puts `/name ` into the field. */
@Composable
private fun SlashSuggestions(commands: SlashCatalogState, typed: String, onPick: (String) -> Unit, onReload: () -> Unit) {
    val list = remember(typed, commands.catalog) { (commands.catalog ?: SlashCatalog.EMPTY).suggest(typed) { app.kiro.i18n.UiTexts.resolve(it) } }
    if (list.isEmpty() && !typed.trimStart().startsWith("/")) return
    if (typed.any { it.isWhitespace() }) return
    Column(Modifier.fillMaxWidth().padding(bottom = 6.dp).background(KiroColors.SurfaceHigh, RoundedCornerShape(16.dp))) {
        LazyColumn(Modifier.heightIn(max = 232.dp)) {
            if (list.isEmpty()) item(key = "none") {
                Text(stringResource(R.string.chat_slash_none), color = KiroColors.TextSoft, modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp), style = MaterialTheme.typography.bodyMedium)
            }
            items(list, key = { it.name }) { c ->
                Column(Modifier.fillMaxWidth().clickable { onPick(c.name) }.padding(horizontal = 14.dp, vertical = 7.dp)) {
                    Text(c.name, color = KiroColors.Accent, style = MaterialTheme.typography.bodyLarge, maxLines = 1)
                    val d = listOfNotNull(c.description.text().takeIf { it.isNotBlank() }, c.usage?.let { stringResource(R.string.chat_slash_usage, it.text()) }).joinToString(" · ")
                    if (d.isNotBlank()) Text(d, color = KiroColors.TextSoft, style = MaterialTheme.typography.labelMedium, maxLines = 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                }
            }
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
                commands.error?.text() ?: if (commands.loading) stringResource(R.string.chat_slash_loading) else if (commands.catalog == null) stringResource(R.string.chat_slash_not_loaded) else "",
                color = KiroColors.TextSoft, style = MaterialTheme.typography.labelSmall, modifier = Modifier.weight(1f).padding(start = 14.dp), maxLines = 1,
            )
            TextButton(onClick = onReload) { Text(stringResource(R.string.chat_slash_reload)) }
        }
    }
}

@Composable
private fun EmptyState(contact: Contact, modifier: Modifier = Modifier, quickPick: QuickPickUi? = null) {
    // Centred in the free space; scrolls when the picker does not fit (small screen, keyboard open).
    androidx.compose.foundation.layout.BoxWithConstraints(modifier.fillMaxSize()) {
    Column(
        Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).heightIn(min = maxHeight).padding(horizontal = 24.dp, vertical = 32.dp),
        verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(Modifier.size(72.dp).background(contact.color.copy(alpha = 0.18f), CircleShape), contentAlignment = Alignment.Center) {
            Text(contact.initial, style = MaterialTheme.typography.headlineMedium, color = contact.color)
        }
        Text(contact.name, style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(top = 12.dp))
        Text(stringResource(R.string.chat_empty), color = KiroColors.TextDim, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 4.dp))
        if (quickPick != null) QuickModelPicker(quickPick, Modifier.padding(top = 24.dp))
    }
    }
}

@Composable
private fun TypingDots() {
    Box(Modifier.padding(horizontal = 4.dp, vertical = 8.dp)) {
        CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = KiroColors.Accent)
    }
}

@Composable
private fun ErrorBar(text: String, onReload: () -> Unit, onDismiss: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp).border(1.dp, KiroColors.Danger.copy(alpha = 0.5f), RoundedCornerShape(16.dp)).padding(start = 14.dp, end = 4.dp, top = 2.dp, bottom = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text, color = KiroColors.Danger, style = MaterialTheme.typography.labelLarge, modifier = Modifier.weight(1f))
        TextButton(onClick = onReload) { Text(stringResource(R.string.home_menu_reload)) }
        TextButton(onClick = onDismiss) { Text(stringResource(R.string.ui_ok)) }
    }
}

@Composable
private fun Composer(contact: Contact, draft: Draft, running: Boolean, actions: ChatActions, focusRequest: Int) {
    var menu by remember { mutableStateOf(false) }
    val focus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    // The widget's "Schreiben": cursor into the field, keyboard up. Not on the first composition without a request.
    LaunchedEffect(focusRequest) {
        if (focusRequest > 0) {
            runCatching { focus.requestFocus() }
            keyboard?.show()
        }
    }
    val hasContent = draft.text.isNotBlank() || draft.attachments.isNotEmpty()
    // The glass bar (fill, hairline, system bar and keyboard insets) belongs to ChatScreen; this is its content.
    Column(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp)) {
        if (draft.attachments.isNotEmpty()) {
            androidx.compose.foundation.lazy.LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.padding(bottom = 6.dp)) {
                items(draft.attachments, key = { it.id }) { a -> AttachmentChip(a.displayName) { actions.onRemoveAttachment(a.id) } }
            }
        }
        Row(verticalAlignment = Alignment.Bottom) {
            Box {
                IconButton(onClick = { menu = true }) { Icon(Icons.Default.Add, contentDescription = stringResource(R.string.chat_attach_add), tint = KiroColors.TextSoft) }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(text = { Text(stringResource(R.string.chat_attach_gallery)) }, onClick = { menu = false; actions.onPickImage() })
                    DropdownMenuItem(text = { Text(stringResource(R.string.chat_attach_camera)) }, onClick = { menu = false; actions.onCamera() })
                    DropdownMenuItem(text = { Text(stringResource(R.string.chat_attach_file)) }, onClick = { menu = false; actions.onPickFile() })
                }
            }
            Box(
                Modifier.weight(1f).background(KiroColors.SurfaceHigh, RoundedCornerShape(20.dp)).padding(horizontal = 14.dp, vertical = 10.dp),
            ) {
                if (draft.text.isEmpty()) Text(stringResource(R.string.chat_composer_hint, contact.name), color = KiroColors.TextSoft, style = MaterialTheme.typography.bodyLarge)
                BasicTextField(
                    value = draft.text, onValueChange = actions.onDraftText,
                    textStyle = TextStyle(fontFamily = Inter, color = KiroColors.Text, fontSize = MaterialTheme.typography.bodyLarge.fontSize, lineHeight = MaterialTheme.typography.bodyLarge.lineHeight),
                    cursorBrush = SolidColor(KiroColors.Accent), maxLines = 6,
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
                    modifier = Modifier.fillMaxWidth().focusRequester(focus),
                )
            }
            if (running && !hasContent) {
                // Stop: a square on a blue disc, the usual "cancel generation" sign.
                val stop = stringResource(R.string.chat_stop)
                IconButton(onClick = actions.onStop, modifier = Modifier.semantics { contentDescription = stop }, colors = IconButtonDefaults.iconButtonColors(containerColor = KiroColors.AccentFill)) {
                    Box(Modifier.size(14.dp).background(KiroColors.OnUser, RoundedCornerShape(2.dp)))
                }
            } else if (!hasContent) {
                // Empty field: the microphone starts the talk mode (the send button would be disabled anyway).
                IconButton(
                    onClick = actions.onMic,
                    colors = IconButtonDefaults.iconButtonColors(containerColor = KiroColors.AccentFill, contentColor = KiroColors.OnUser),
                ) { Icon(painterResource(R.drawable.ic_mic), contentDescription = stringResource(R.string.chat_talk_to, contact.name)) }
            } else {
                if (running && draft.text.isNotBlank()) {
                    TextButton(onClick = actions.onSteer) { Text(stringResource(R.string.chat_steer)) }
                }
                SendButton(enabled = hasContent, running = running, onSend = actions.onSend, onSchedule = actions.onSchedule)
            }
        }
    }
}

/**
 * The send button (0.9.4). A tap sends as before. Holding it - with a short buzz, so the finger knows - opens "Senden planen". The
 * long press is also offered to TalkBack as an action ("Senden planen"). The look is the one of the old icon button: a blue disc,
 * 48 dp, white arrow.
 */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
internal fun SendButton(enabled: Boolean, running: Boolean, onSend: () -> Unit, onSchedule: () -> Unit, modifier: Modifier = Modifier) {
    val haptic = androidx.compose.ui.platform.LocalHapticFeedback.current
    val scheduleLabel = stringResource(R.string.chat_schedule_send)
    val description = stringResource(if (running) R.string.chat_queued else R.string.chat_send)
    Box(
        modifier.size(48.dp).clip(CircleShape).background(if (enabled) KiroColors.AccentFill else KiroColors.SurfaceHigh)
            .combinedClickable(
                enabled = enabled, role = Role.Button, onClick = onSend,
                onLongClickLabel = scheduleLabel,
                onLongClick = {
                    haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.LongPress)
                    onSchedule()
                },
            )
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) {
        Icon(Icons.Default.Send, contentDescription = null, tint = if (enabled) KiroColors.OnUser else KiroColors.TextSoft)
    }
}

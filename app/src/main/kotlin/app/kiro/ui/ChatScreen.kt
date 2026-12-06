package app.kiro.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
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
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.painterResource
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

fun groupRows(items: List<ChatItem>, showTools: Boolean): List<Row_> {
    val out = mutableListOf<Row_>()
    var run = mutableListOf<ChatItem.Tool>()
    fun flush() { if (run.isNotEmpty()) { out += Row_.Tools(run); run = mutableListOf() } }
    for (i in items) {
        if (i is ChatItem.Tool) { if (showTools) run += i } else { flush(); out += Row_.One(i) }
    }
    flush()
    return out
}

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
    /** Raised by the widget's "Schreiben": every increase puts the cursor in the composer and opens the keyboard. */
    focusRequest: Int = 0,
    /** Search hit (0.7): the start of a message to scroll to once the chat is open; older pages are loaded on the way, a few at most. */
    findText: String? = null,
    /** The conversation the hit belongs to: nothing is looked for in another one (the chat opens a moment after the tap). */
    findSession: String? = null,
    onFindDone: () -> Unit = {},
    /** "Werkzeug-Aufrufe anzeigen" (settings, default off): the tool chips between the messages. */
    showToolCalls: Boolean = false,
) {
    val chat = screen.chat
    val rows = remember(chat.items, showToolCalls) { groupRows(chat.items, showToolCalls) }
    val listState = rememberLazyListState()
    var stick by remember { mutableStateOf(true) }
    var findTries by remember(findText) { mutableIntStateOf(0) }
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
                listState.scrollToItem(at + if (screen.historyCursor != null) 1 else 0)
                onFindDone()
            }
            screen.historyCursor != null && findTries < 4 -> { findTries++; actions.onLoadOlder() }
            else -> onFindDone()
        }
    }
    val atBottom by remember {
        derivedStateOf {
            val info = listState.layoutInfo
            info.totalItemsCount == 0 || (info.visibleItemsInfo.lastOrNull()?.index ?: -1) >= info.totalItemsCount - 1
        }
    }
    LaunchedEffect(listState) {
        snapshotFlow { listState.isScrollInProgress to atBottom }.collect { (scrolling, bottom) -> if (scrolling) stick = bottom }
    }
    val tailLen = (chat.items.lastOrNull() as? ChatItem.Assistant)?.text?.length ?: 0
    LaunchedEffect(rows.size, tailLen, screen.loading, queued.size) {
        if (stick && findText == null && (rows.isNotEmpty() || queued.isNotEmpty())) listState.scrollToItem(rows.size + queued.size - 1)
    }
    val lastUser = chat.items.count { it is ChatItem.User }
    LaunchedEffect(lastUser) { stick = true }

    Column(modifier.fillMaxSize()) {
        if (modelChip != null) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 5.dp), horizontalArrangement = Arrangement.Center) {
                ModelChip(modelChip, if (screen.pending != null) KiroColors.Warn else contact.color, actions.onOpenModel)
            }
        }
        Box(Modifier.weight(1f).fillMaxWidth().pointerInput(Unit) { detectTapGestures { } }) {
            when {
                screen.loading -> CircularProgressIndicator(Modifier.align(Alignment.Center), color = KiroColors.Accent)
                rows.isEmpty() && queued.isEmpty() && chat.items.isEmpty() -> EmptyState(contact)
                else -> LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    if (screen.historyCursor != null) {
                        item(key = "older") {
                            TextButton(onClick = actions.onLoadOlder, modifier = Modifier.fillMaxWidth()) {
                                Text(if (screen.olderLoading) "Lädt …" else "Ältere Nachrichten laden")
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
                                is ChatItem.Notice -> NoticeRow(it.text)
                                is ChatItem.System -> SystemBubble(it)
                                is ChatItem.Tool -> ToolChips(listOf(it))
                            }
                        }
                    }
                    items(queued, key = { "o:" + it.id }) { m ->
                        QueuedBubble(m, onSendNow = { actions.onQueuedSendNow(m.id) }, onEdit = { actions.onQueuedEdit(m.id) }, onDiscard = { actions.onQueuedDiscard(m.id) })
                    }
                    if (chat.running && chat.items.lastOrNull() !is ChatItem.Assistant && !chat.hasOpenPrompt) {
                        item(key = "typing") { TypingDots() }
                    }
                }
            }
            if (screen.syncing) Text(
                "Gleiche ab …", color = KiroColors.TextSoft, style = MaterialTheme.typography.labelSmall,
                modifier = Modifier.align(Alignment.TopCenter).padding(top = 4.dp).background(KiroColors.SurfaceHigh, RoundedCornerShape(50)).padding(horizontal = 10.dp, vertical = 3.dp),
            )
        }
        screen.error?.let { ErrorBar(it, actions.onReload, actions.onDismissError) }
        val readOnly = screen.readOnly
        if (readOnly != null) ReadOnlyBar(readOnly.origin, actions.onContinueHere)
        else Composer(contact, draft, running = chat.running, actions = actions, commands = commands, focusRequest = focusRequest)
    }
}

/** A chat of another surface (Telegram) is read here; carrying on starts a new app chat with a short reference. */
@Composable
private fun ReadOnlyBar(origin: String, onContinue: () -> Unit) {
    Column(Modifier.fillMaxWidth().background(KiroColors.Ground).hairlineTop().navigationBarsPadding().padding(horizontal = 14.dp, vertical = 8.dp)) {
        Text(
            "Dieses $origin-Gespräch ist hier nur zum Lesen – so bleibt es in $origin ungestört.",
            color = KiroColors.TextDim, style = MaterialTheme.typography.labelMedium, modifier = Modifier.padding(bottom = 6.dp),
        )
        PrimaryButton(onClick = onContinue, modifier = Modifier.fillMaxWidth()) { Text("Hier weitermachen") }
    }
}

/** The "/" suggestions: name and short description, narrowing while typing; a tap puts `/name ` into the field. */
@Composable
private fun SlashSuggestions(commands: SlashCatalogState, typed: String, onPick: (String) -> Unit, onReload: () -> Unit) {
    val list = remember(typed, commands.catalog) { (commands.catalog ?: SlashCatalog.EMPTY).suggest(typed) }
    if (list.isEmpty() && !typed.trimStart().startsWith("/")) return
    if (typed.any { it.isWhitespace() }) return
    Column(Modifier.fillMaxWidth().padding(bottom = 6.dp).background(KiroColors.SurfaceHigh, RoundedCornerShape(16.dp))) {
        LazyColumn(Modifier.heightIn(max = 232.dp)) {
            if (list.isEmpty()) item(key = "none") {
                Text("Kein passender Befehl", color = KiroColors.TextSoft, modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp), style = MaterialTheme.typography.bodyMedium)
            }
            items(list, key = { it.name }) { c ->
                Column(Modifier.fillMaxWidth().clickable { onPick(c.name) }.padding(horizontal = 14.dp, vertical = 7.dp)) {
                    Text(c.name, color = KiroColors.Accent, style = MaterialTheme.typography.bodyLarge, maxLines = 1)
                    val d = listOfNotNull(c.description.takeIf { it.isNotBlank() }, c.usage?.let { "Aufruf: $it" }).joinToString(" · ")
                    if (d.isNotBlank()) Text(d, color = KiroColors.TextSoft, style = MaterialTheme.typography.labelMedium, maxLines = 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                }
            }
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
                commands.error ?: if (commands.loading) "Befehle werden geladen …" else if (commands.catalog == null) "Befehlsliste noch nicht geladen" else "",
                color = KiroColors.TextSoft, style = MaterialTheme.typography.labelSmall, modifier = Modifier.weight(1f).padding(start = 14.dp), maxLines = 1,
            )
            TextButton(onClick = onReload) { Text("Befehle neu laden") }
        }
    }
}

@Composable
private fun EmptyState(contact: Contact) {
    Column(Modifier.fillMaxSize().padding(32.dp), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.size(72.dp).background(contact.color.copy(alpha = 0.18f), CircleShape), contentAlignment = Alignment.Center) {
            Text(contact.initial, style = MaterialTheme.typography.headlineMedium, color = contact.color)
        }
        Text(contact.name, style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(top = 12.dp))
        Text("Schreib etwas, um ein neues Gespräch zu beginnen.", color = KiroColors.TextDim, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 4.dp))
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
        TextButton(onClick = onReload) { Text("Neu laden") }
        TextButton(onClick = onDismiss) { Text("OK") }
    }
}

@Composable
private fun Composer(contact: Contact, draft: Draft, running: Boolean, actions: ChatActions, commands: SlashCatalogState, focusRequest: Int) {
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
    Column(Modifier.fillMaxWidth().background(KiroColors.Ground).hairlineTop().navigationBarsPadding().imePadding().padding(horizontal = 8.dp, vertical = 6.dp)) {
        // Only while the line is a lone "/word" (no space yet): the list narrows as the user types and disappears at the first space.
        if (draft.text.startsWith("/") && draft.attachments.isEmpty()) {
            SlashSuggestions(commands, draft.text, onPick = { actions.onDraftText("$it ") }, onReload = actions.onReloadCommands)
        }
        if (draft.attachments.isNotEmpty()) {
            androidx.compose.foundation.lazy.LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.padding(bottom = 6.dp)) {
                items(draft.attachments, key = { it.id }) { a -> AttachmentChip(a.displayName) { actions.onRemoveAttachment(a.id) } }
            }
        }
        Row(verticalAlignment = Alignment.Bottom) {
            Box {
                IconButton(onClick = { menu = true }) { Icon(Icons.Default.Add, contentDescription = "Anhang hinzufügen", tint = KiroColors.TextDim) }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(text = { Text("Foto aus Galerie") }, onClick = { menu = false; actions.onPickImage() })
                    DropdownMenuItem(text = { Text("Foto aufnehmen") }, onClick = { menu = false; actions.onCamera() })
                    DropdownMenuItem(text = { Text("Datei auswählen") }, onClick = { menu = false; actions.onPickFile() })
                }
            }
            Box(
                Modifier.weight(1f).background(KiroColors.SurfaceHigh, RoundedCornerShape(20.dp)).padding(horizontal = 14.dp, vertical = 10.dp),
            ) {
                if (draft.text.isEmpty()) Text("Nachricht an ${contact.name}", color = KiroColors.TextSoft, style = MaterialTheme.typography.bodyLarge)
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
                IconButton(onClick = actions.onStop, colors = IconButtonDefaults.iconButtonColors(containerColor = KiroColors.AccentFill)) {
                    Box(Modifier.size(14.dp).background(KiroColors.OnUser, RoundedCornerShape(2.dp)))
                }
            } else if (!hasContent) {
                // Empty field: the microphone starts the talk mode (the send button would be disabled anyway).
                IconButton(
                    onClick = actions.onMic,
                    colors = IconButtonDefaults.iconButtonColors(containerColor = KiroColors.AccentFill, contentColor = KiroColors.OnUser),
                ) { Icon(painterResource(R.drawable.ic_mic), contentDescription = "Mit ${contact.name} sprechen") }
            } else {
                if (running && draft.text.isNotBlank()) {
                    TextButton(onClick = actions.onSteer) { Text("Umlenken") }
                }
                IconButton(
                    onClick = actions.onSend, enabled = hasContent,
                    colors = IconButtonDefaults.iconButtonColors(containerColor = KiroColors.AccentFill, disabledContainerColor = KiroColors.SurfaceHigh, contentColor = KiroColors.OnUser, disabledContentColor = KiroColors.TextSoft),
                ) { Icon(Icons.Default.Send, contentDescription = if (running) "In Warteschlange" else "Senden") }
            }
        }
    }
}

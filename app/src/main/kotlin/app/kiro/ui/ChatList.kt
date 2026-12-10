package app.kiro.ui

import app.kiro.i18n.text
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import app.kiro.Contact
import app.kiro.R
import app.kiro.protocol.RenameResult
import app.kiro.protocol.SessionListState
import app.kiro.protocol.SessionRow

/** What the "Gespräche" list can ask for; the host wires it to the hub. */
class ChatListActions(
    val onNew: () -> Unit,
    val onOpen: (SessionRow) -> Unit,
    val onLoadMore: () -> Unit,
    val onShowAutomatic: (Boolean) -> Unit,
    /** Renames; answers [RenameResult.Taken] (with the next free name) instead of failing when the title is already in use. */
    val onRename: suspend (SessionRow, String) -> RenameResult,
    val onDelete: (SessionRow) -> Unit,
    /** 0.9.5: pins ([pinned] = true) or unpins a row; any row can be pinned. A refusal shows in [SessionListState.error]. */
    val onPin: (SessionRow, Boolean) -> Unit = { _, _ -> },
    val onDismissError: () -> Unit,
    /** The magnifier in the header (0.7): opens the search over conversations and reports. */
    val onSearch: () -> Unit = {},
)

/**
 * The list of conversations with one contact: the content of the navigation drawer (header symbol or swipe from the left).
 * A drawer instead of a full screen because the chat stays visible behind it and one swipe brings the user back; the chat's
 * state (draft, scroll position) is not touched while it is open.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun ChatListPanel(
    contact: Contact,
    state: SessionListState,
    currentId: String?,
    actions: ChatListActions,
    modifier: Modifier = Modifier,
) {
    var menuFor by remember { mutableStateOf<String?>(null) }
    var renaming by remember { mutableStateOf<SessionRow?>(null) }
    var deleting by remember { mutableStateOf<SessionRow?>(null) }
    val rows = state.visible
    val listState = rememberLazyListState()
    val nearEnd by remember(rows.size) {
        derivedStateOf { rows.isNotEmpty() && (listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0) >= rows.size - 3 }
    }
    LaunchedEffect(nearEnd, state.hasMore, state.loadingMore, state.loading) {
        if (nearEnd && state.hasMore && !state.loadingMore && !state.loading) actions.onLoadMore()
    }

    Column(modifier.fillMaxSize().statusBarsPadding().padding(top = 12.dp)) {
        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.list_title, contact.name), style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
            IconButton(onClick = actions.onSearch) { Icon(androidx.compose.material.icons.Icons.Default.Search, contentDescription = stringResource(R.string.list_search), tint = KiroColors.TextDim) }
        }
        PrimaryButton(onClick = actions.onNew, modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp)) { Text(stringResource(R.string.home_menu_new_chat)) }
        // A text button, not a switch: the label says what a tap does, and the drawer stays out of the way of the settings' switches.
        TextButton(onClick = { actions.onShowAutomatic(!state.showAutomatic) }, modifier = Modifier.padding(horizontal = 8.dp)) {
            Text(stringResource(if (state.showAutomatic) R.string.list_automatic_hide else R.string.list_automatic_show))
        }
        KiroDivider()
        state.error?.let {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp).border(1.dp, KiroColors.Danger.copy(alpha = 0.5f), RoundedCornerShape(16.dp)).padding(start = 14.dp, end = 2.dp, top = 2.dp, bottom = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(it.text(), color = KiroColors.Danger, style = MaterialTheme.typography.labelMedium, modifier = Modifier.weight(1f))
                TextButton(onClick = actions.onDismissError) { Text(stringResource(R.string.ui_ok)) }
            }
        }
        Box(Modifier.weight(1f).fillMaxWidth()) {
            when {
                !state.loaded && state.loading -> CircularProgressIndicator(Modifier.align(Alignment.Center), color = KiroColors.Accent)
                rows.isEmpty() -> Text(
                    stringResource(if (state.loaded) R.string.list_empty else R.string.list_loading),
                    color = KiroColors.TextDim, modifier = Modifier.align(Alignment.Center).padding(24.dp),
                )
                else -> LazyColumn(state = listState, modifier = Modifier.fillMaxSize()) {
                    // Pinned rows come first (the browser sorts them so); with some, the two blocks get a small heading each.
                    val hasPinned = rows.first().pinned
                    if (hasPinned) item(key = "head-pinned") { ListHeading(stringResource(R.string.list_pinned), pin = true) }
                    itemsIndexed(rows, key = { _, r -> r.id }) { i, r ->
                        if (hasPinned && !r.pinned && rows[i - 1].pinned) ListHeading(stringResource(R.string.list_more), pin = false)
                        val current = r.id == currentId
                        Box {
                            ChatListRow(
                                r, current, contact,
                                Modifier.combinedClickable(
                                    onClick = { actions.onOpen(r) },
                                    // Every row can be pinned; only chats of the app itself can be renamed or deleted.
                                    onLongClick = { menuFor = r.id },
                                ),
                            )
                            DropdownMenu(expanded = menuFor == r.id, onDismissRequest = { menuFor = null }) {
                                DropdownMenuItem(text = { Text(stringResource(if (r.pinned) R.string.list_unpin else R.string.list_pin)) }, onClick = { menuFor = null; actions.onPin(r, !r.pinned) })
                                if (r.isOwn) {
                                    DropdownMenuItem(text = { Text(stringResource(R.string.list_rename)) }, onClick = { menuFor = null; renaming = r })
                                    DropdownMenuItem(text = { Text(stringResource(R.string.ui_delete)) }, onClick = { menuFor = null; deleting = r })
                                }
                            }
                        }
                        KiroDivider()
                    }
                    if (state.loadingMore) item(key = "more") {
                        Box(Modifier.fillMaxWidth().padding(12.dp), contentAlignment = Alignment.Center) {
                            CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = KiroColors.Accent)
                        }
                    }
                }
            }
        }
    }

    renaming?.let { r ->
        var text by remember(r.id) { mutableStateOf(r.title.takeIf { it.isNotBlank() && it != "<private>" } ?: "") }
        // The next free name while the typed one is in use; null while nothing is wrong.
        var suggestion by remember(r.id) { mutableStateOf<String?>(null) }
        var busy by remember(r.id) { mutableStateOf(false) }
        val scope = rememberCoroutineScope()
        AlertDialog(
            onDismissRequest = { renaming = null },
            title = { Text(stringResource(R.string.list_rename_title)) },
            text = {
                Column {
                    OutlinedTextField(
                        value = text, onValueChange = { text = it.take(100); suggestion = null }, singleLine = true,
                        label = { Text(stringResource(R.string.list_title_label)) }, modifier = Modifier.fillMaxWidth(), isError = suggestion != null,
                    )
                    suggestion?.let { s ->
                        Text(stringResource(R.string.list_name_taken), color = KiroColors.Danger, style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(top = 8.dp))
                        TextButton(onClick = { text = s; suggestion = null }) { Text(stringResource(R.string.list_use_name, s), maxLines = 2, overflow = TextOverflow.Ellipsis) }
                    }
                }
            },
            confirmButton = {
                TextButton(enabled = text.isNotBlank() && !busy, onClick = {
                    busy = true
                    scope.launch {
                        val result = actions.onRename(r, text)
                        busy = false
                        if (result is RenameResult.Taken) suggestion = result.suggestion else renaming = null
                    }
                }) { Text(stringResource(R.string.ui_save)) }
            },
            dismissButton = { TextButton(onClick = { renaming = null }) { Text(stringResource(R.string.ui_cancel)) } },
        )
    }
    deleting?.let { r ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text(stringResource(R.string.list_delete_title)) },
            text = { Text(stringResource(R.string.list_delete_text, r.displayTitle.text())) },
            confirmButton = { TextButton(onClick = { deleting = null; actions.onDelete(r) }) { Text(stringResource(R.string.ui_delete), color = KiroColors.Danger) } },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text(stringResource(R.string.ui_cancel)) } },
        )
    }
}

@Composable
private fun ChatListRow(r: SessionRow, current: Boolean, contact: Contact, modifier: Modifier) {
    // Timeline row, flat on black (0.8): round avatar on the left, bold title, grey meta. The open conversation is the lifted row.
    Row(
        modifier.fillMaxWidth().background(if (current) KiroColors.SurfaceHigh else androidx.compose.ui.graphics.Color.Transparent)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Box {
            Avatar(contact.initial, contact.color)
            // Still running: X's green "online" dot on the avatar.
            if (r.running) Box(Modifier.align(Alignment.BottomEnd).size(12.dp).background(KiroColors.Ok, CircleShape).border(2.dp, if (current) KiroColors.SurfaceHigh else KiroColors.Ground, CircleShape))
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    r.displayTitle.text(), maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
                    color = if (current) contact.color else KiroColors.Text, style = MaterialTheme.typography.titleSmall,
                )
                Spacer(Modifier.width(8.dp))
                if (r.pinned) {
                    Icon(painterResource(R.drawable.ic_pin), contentDescription = stringResource(R.string.list_pinned), tint = KiroColors.TextDim, modifier = Modifier.size(12.dp))
                    Spacer(Modifier.width(6.dp))
                }
                Text(Format.whenShort(r.sortKey), color = KiroColors.TextDim, style = MaterialTheme.typography.labelMedium)
            }
            (r.lastReply ?: r.preview)?.takeIf { it.isNotBlank() && it != "<private>" }?.let {
                Text(it, maxLines = 1, overflow = TextOverflow.Ellipsis, color = KiroColors.TextDim, style = MaterialTheme.typography.bodyMedium)
            }
            OriginTag(r.originLabel.text(), r.isOwn)
        }
    }
}

/** A quiet heading over a block of the list (0.9.5: "Angepinnt" / "Weitere Gespräche"). */
@Composable
private fun ListHeading(text: String, pin: Boolean) {
    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 10.dp, bottom = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        if (pin) {
            Icon(painterResource(R.drawable.ic_pin), contentDescription = null, tint = KiroColors.TextDim, modifier = Modifier.size(12.dp))
            Spacer(Modifier.width(6.dp))
        }
        Text(text, color = KiroColors.TextDim, style = MaterialTheme.typography.labelMedium)
    }
}

/** "App" is the quiet default; anything from elsewhere gets a visible tag so Telegram chats are recognised at a glance. */
@Composable
private fun OriginTag(label: String, own: Boolean) {
    Text(
        label,
        color = if (own) KiroColors.TextSoft else KiroColors.Accent,
        style = MaterialTheme.typography.labelSmall,
        modifier = Modifier.padding(top = 4.dp).border(1.dp, KiroColors.Outline, RoundedCornerShape(50)).padding(horizontal = 8.dp, vertical = 2.dp),
    )
}

package app.kiro.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import app.kiro.R
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.graphics.Color
import app.kiro.actions.ActionStatus
import app.kiro.push.InboxItem

/**
 * "Mitteilungen": what the push stream brought, newest first. A tap on a message marks it read, the bin deletes it,
 * "Alle gelesen" clears the counter. [focusId] (a tapped notification) scrolls to that message and marks it read.
 */
@Composable
fun InboxScreen(
    items: List<InboxItem>,
    unread: Int,
    focusId: String?,
    onRead: (String) -> Unit,
    onDelete: (String) -> Unit,
    onAllRead: () -> Unit,
    onBack: () -> Unit,
    /** The magnifier (0.7): the search over conversations and reports. */
    onSearch: () -> Unit = {},
    /** 0.11: the name of each server by id; given only while there are several servers, then every entry says where it came from. */
    serverLabels: Map<String, String> = emptyMap(),
) {
    BackHandler(onBack = onBack)
    val list = rememberLazyListState()
    // 0.5: "Berichte" shows only the reports of the cron jobs (tag `bericht`). Not remembered across starts: "Alle" is the default.
    var reportsOnly by rememberSaveable { mutableStateOf(false) }
    val shown = remember(items, reportsOnly) { InboxFilter.apply(items, reportsOnly) }
    // Scroll to the tapped message once; it may only be in the list a moment later (the inbox file loads in the background).
    var pending by remember(focusId) { mutableStateOf(focusId) }
    LaunchedEffect(pending, items, shown) {
        val id = pending ?: return@LaunchedEffect
        // A tapped notification of something that is not a report must not hide behind the report filter.
        if (reportsOnly && items.any { it.id == id && !it.isReport }) reportsOnly = false
        val index = shown.indexOfFirst { it.id == id }
        if (index >= 0) {
            list.scrollToItem(index)
            onRead(id)
            pending = null
        }
    }
    Column(Modifier.fillMaxSize().background(KiroColors.Ground)) {
        Row(
            Modifier.fillMaxWidth().background(KiroColors.Ground).statusBarsPadding().hairlineBottom().padding(start = 4.dp, end = 8.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.ui_back), tint = KiroColors.TextDim) }
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.inbox_title), style = MaterialTheme.typography.titleMedium)
                Text(
                    if (unread == 0) stringResource(R.string.inbox_all_read) else pluralStringResource(R.plurals.inbox_unread_count, unread, unread),
                    color = KiroColors.TextDim, style = MaterialTheme.typography.labelMedium,
                )
            }
            IconButton(onClick = onSearch) { Icon(Icons.Default.Search, contentDescription = stringResource(R.string.list_search), tint = KiroColors.TextDim) }
            TextButton(onClick = onAllRead, enabled = unread > 0) { Text(stringResource(R.string.inbox_mark_all_read)) }
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(selected = !reportsOnly, onClick = { reportsOnly = false }, label = { Text(stringResource(R.string.inbox_filter_all)) })
            FilterChip(
                selected = reportsOnly, onClick = { reportsOnly = true }, label = { Text(stringResource(R.string.inbox_filter_reports)) },
                leadingIcon = { Icon(painterResource(R.drawable.ic_report), contentDescription = null, modifier = Modifier.size(16.dp)) },
            )
        }
        if (shown.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(stringResource(if (items.isEmpty() || !reportsOnly) R.string.inbox_empty else R.string.inbox_empty_reports), color = KiroColors.TextDim)
            }
        } else {
            LazyColumn(
                state = list,
                modifier = Modifier.fillMaxSize().navigationBarsPadding(),
            ) {
                items(shown, key = { it.id }) { m ->
                    MessageCard(m, serverLabel = serverLabels[m.server], highlighted = m.id == focusId, onRead = { onRead(m.id) }, onDelete = { onDelete(m.id) })
                    KiroDivider()
                }
            }
        }
    }
}

@Composable
private fun MessageCard(m: InboxItem, serverLabel: String?, highlighted: Boolean, onRead: () -> Unit, onDelete: () -> Unit) {
    // Timeline row, flat on black (0.8): round symbol on the left; the unread dot and the bold title carry "new".
    Row(
        Modifier.fillMaxWidth()
            .background(if (highlighted) KiroColors.SurfaceHigh else Color.Transparent)
            .clickable(onClick = onRead)
            .padding(start = 16.dp, top = 8.dp, end = 4.dp, bottom = 12.dp),
    ) {
        Box(Modifier.padding(top = 4.dp).size(40.dp).background(KiroColors.SurfaceHigh, CircleShape), contentAlignment = Alignment.Center) {
            if (m.isReport) Icon(painterResource(R.drawable.ic_report), contentDescription = stringResource(R.string.inbox_report), tint = KiroColors.Accent, modifier = Modifier.size(20.dp))
            else Icon(Icons.Default.Notifications, contentDescription = null, tint = KiroColors.Accent, modifier = Modifier.size(20.dp))
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (!m.read) Box(Modifier.padding(end = 8.dp).size(9.dp).background(KiroColors.Accent, CircleShape))
                Text(
                    m.title, modifier = Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis,
                    fontWeight = if (m.read) FontWeight.Medium else FontWeight.Bold, style = MaterialTheme.typography.titleSmall,
                )
                Text(Format.whenShort(m.time.toDouble()), color = KiroColors.TextDim, style = MaterialTheme.typography.labelMedium)
                IconButton(onClick = onDelete) { Icon(Icons.Default.Delete, contentDescription = stringResource(R.string.ui_delete), tint = KiroColors.TextDim) }
            }
            if (serverLabel != null) Text(stringResource(R.string.servers_inbox_from, serverLabel), color = KiroColors.TextDim, style = MaterialTheme.typography.labelMedium)
            ActionStatus.of(m.status)?.let { st ->
                // Phone actions: how the action ended up, in one word.
                val color: Color = when (st) {
                    ActionStatus.Done -> KiroColors.Ok
                    ActionStatus.Failed, ActionStatus.Invalid -> KiroColors.Danger
                    ActionStatus.Pending -> KiroColors.Accent
                    else -> KiroColors.TextDim
                }
                Text(st.label, color = color, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold)
            }
            if (m.message.isNotBlank()) MarkdownView(m.message, Modifier.padding(end = 10.dp))
        }
    }
}

/** Which messages the inbox lists: everything, or only the reports. Pure, so it is unit-tested. */
object InboxFilter {
    fun apply(items: List<InboxItem>, reportsOnly: Boolean): List<InboxItem> = if (reportsOnly) items.filter { it.isReport } else items
}

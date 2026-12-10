package app.kiro.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.kiro.Contacts
import app.kiro.R
import app.kiro.done.DoneEntry
import app.kiro.done.DoneList
import app.kiro.done.DoneNotice
import kotlinx.coroutines.delay

/**
 * The bell „Heute erledigt“ (0.9.6): the conversations in which Kiro has finished answering today. New ones (not looked at since) on top and
 * marked; looked-at ones stay dimmed until midnight. A tap opens the conversation. Below, quiet: the reports of the cron jobs and the
 * other messages, which no longer count in the bell ([reports] in the inbox, [reportsUnread] not read yet); the row opens the inbox.
 */
@Composable
fun DoneScreen(
    list: DoneList,
    reports: Int,
    reportsUnread: Int,
    onOpen: (DoneEntry) -> Unit,
    onReports: () -> Unit,
    onBack: () -> Unit,
) {
    BackHandler(onBack = onBack)
    Column(Modifier.fillMaxSize().background(KiroColors.Ground)) {
        Row(
            Modifier.fillMaxWidth().background(KiroColors.Ground).statusBarsPadding().hairlineBottom().padding(start = 4.dp, end = 8.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.ui_back), tint = KiroColors.TextDim) }
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.home_done), style = MaterialTheme.typography.titleMedium)
                val n = list.unseen
                Text(
                    when {
                        list.entries.isEmpty() -> stringResource(R.string.done_none_short)
                        n == 0 -> stringResource(R.string.done_all_seen)
                        else -> pluralStringResource(R.plurals.done_new_count, n, n)
                    },
                    color = KiroColors.TextDim, style = MaterialTheme.typography.labelMedium,
                )
            }
        }
        if (list.entries.isEmpty()) {
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                Text(stringResource(R.string.done_empty), color = KiroColors.TextDim)
            }
        } else {
            LazyColumn(Modifier.weight(1f).fillMaxWidth()) {
                items(list.entries, key = { it.key }) { e ->
                    DoneCard(e, onClick = { onOpen(e) })
                    KiroDivider()
                }
            }
        }
        // The reports: a quiet row at the very bottom, not part of the bell's count.
        Row(
            Modifier.fillMaxWidth().hairlineTop().clickable(onClick = onReports).navigationBarsPadding().padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(painterResource(R.drawable.ic_report), contentDescription = null, tint = KiroColors.TextSoft, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(10.dp))
            Text(stringResource(R.string.done_reports, reports), color = KiroColors.TextSoft, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
            if (reportsUnread > 0) Box(Modifier.size(8.dp).background(KiroColors.Accent, CircleShape))
        }
    }
}

@Composable
private fun DoneCard(e: DoneEntry, onClick: () -> Unit) {
    // Timeline row like the inbox: the check mark on the left; the blue ring, the dot and the bold title carry „neu“. Seen ones are dimmed.
    Row(
        Modifier.fillMaxWidth().alpha(if (e.isNew) 1f else 0.55f).clickable(onClick = onClick)
            .padding(start = 16.dp, top = 10.dp, end = 16.dp, bottom = 12.dp),
    ) {
        Box(
            Modifier.padding(top = 2.dp).size(40.dp).background(KiroColors.SurfaceHigh, CircleShape)
                .then(if (e.isNew) Modifier.border(2.dp, KiroColors.Accent, CircleShape) else Modifier),
            contentAlignment = Alignment.Center,
        ) {
            Icon(Icons.Default.Check, contentDescription = stringResource(if (e.isNew) R.string.done_item_new else R.string.done_item), tint = if (e.isNew) KiroColors.Accent else KiroColors.TextSoft, modifier = Modifier.size(22.dp))
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (e.isNew) Box(Modifier.padding(end = 8.dp).size(9.dp).background(KiroColors.Accent, CircleShape))
                Text(
                    e.title, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
                    fontWeight = if (e.isNew) FontWeight.Bold else FontWeight.Medium, style = MaterialTheme.typography.titleSmall,
                )
                Spacer(Modifier.width(8.dp))
                Text(Format.whenShort(e.doneAtMs / 1000.0), color = KiroColors.TextSoft, style = MaterialTheme.typography.labelMedium)
            }
            if (e.firstLine.isNotBlank()) Text(e.firstLine, color = KiroColors.TextSoft, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
            // Kiro is the default; only another agent is named.
            if (e.profile != Contacts.all.first().profile) Text(Contacts.byProfile(e.profile).name, color = KiroColors.TextSoft, style = MaterialTheme.typography.labelMedium)
        }
    }
}

/** „Fertig: <Titel>“ at the top for about four seconds, when a turn ends while the user is in another conversation. Tap opens it. */
@Composable
fun DoneHint(notice: DoneNotice?, onTap: (DoneNotice) -> Unit, onGone: () -> Unit, modifier: Modifier = Modifier) {
    if (notice == null) return
    LaunchedEffect(notice) {
        delay(HINT_MS)
        onGone()
    }
    Box(modifier.fillMaxWidth().statusBarsPadding().padding(horizontal = 16.dp, vertical = 8.dp), contentAlignment = Alignment.TopCenter) {
        Row(
            Modifier.background(KiroColors.SurfaceHigh, RoundedCornerShape(24.dp)).border(androidx.compose.ui.unit.Dp.Hairline, KiroColors.Outline, RoundedCornerShape(24.dp))
                .clickable { onTap(notice) }.padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Default.Check, contentDescription = null, tint = KiroColors.Accent, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text(stringResource(R.string.done_hint, notice.title), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelLarge)
        }
    }
}

private const val HINT_MS = 4_000L

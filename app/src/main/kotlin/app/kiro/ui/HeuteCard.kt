package app.kiro.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.kiro.R
import app.kiro.heute.Aufgabe
import app.kiro.heute.HeuteData
import app.kiro.heute.HeutePlan
import app.kiro.heute.HeuteState
import app.kiro.heute.Termin
import app.kiro.push.InboxItem
import java.time.LocalDate

/** What the card does outside itself. */
data class HeuteActions(
    val onRefresh: () -> Unit,
    val onToggle: () -> Unit,
    val onOpenBrief: (InboxItem) -> Unit,
)

/**
 * "Heute" (0.7): appointments, what waits for you, what is in progress, the last morning brief. Only drawn inside the unlocked app
 * (nothing of it goes to the widget, a notification or the lock screen). [hour] is the hour of the day (from 18 on: also tomorrow).
 * Pulling the card down fetches again, like the symbol in its header.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HeuteCard(
    state: HeuteState,
    brief: InboxItem?,
    collapsed: Boolean,
    hour: Int,
    today: String,
    actions: HeuteActions,
    modifier: Modifier = Modifier,
) {
    // Nothing known yet and nothing loading: no empty card in the way (a first start without a connection to the server).
    val data = state.data
    if (data == null && !state.loading && brief == null) return
    val briefOpenLabel = stringResource(R.string.heute_brief_open)
    Surface(modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp), shape = RoundedCornerShape(16.dp), color = KiroColors.Surface, border = androidx.compose.foundation.BorderStroke(androidx.compose.ui.unit.Dp.Hairline, KiroColors.Outline)) {
        Column {
            Row(
                Modifier.fillMaxWidth().clickable(onClick = actions.onToggle).padding(start = 14.dp, top = 4.dp, bottom = 4.dp, end = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.heute_title), style = MaterialTheme.typography.titleSmall, color = KiroColors.Accent)
                    val stand = data?.let { HeutePlan.stand(it, state.fetchedAtMs) }
                    val sub = listOfNotNull(
                        stand?.let { if (state.offline) stringResource(R.string.heute_offline, it) else it },
                        data?.takeIf { HeutePlan.outdated(it, today) }?.let { stringResource(R.string.heute_data_from, it.datum) },
                    ).joinToString(" · ")
                    if (sub.isNotEmpty()) Text(sub, style = MaterialTheme.typography.labelSmall, color = KiroColors.TextSoft)
                }
                IconButton(onClick = actions.onRefresh, enabled = !state.loading) {
                    Icon(Icons.Default.Refresh, contentDescription = stringResource(if (state.loading) R.string.ui_loading else R.string.heute_refresh), tint = KiroColors.TextSoft)
                }
                Icon(
                    if (collapsed) Icons.Default.KeyboardArrowDown else Icons.Default.KeyboardArrowUp,
                    contentDescription = stringResource(if (collapsed) R.string.heute_expand else R.string.heute_collapse),
                    tint = KiroColors.TextSoft, modifier = Modifier.padding(end = 10.dp),
                )
            }
            if (!collapsed) {
                PullToRefreshBox(isRefreshing = state.loading, onRefresh = actions.onRefresh) {
                    Column(
                        Modifier.heightIn(max = 260.dp).verticalScroll(rememberScrollState()).padding(horizontal = 14.dp).padding(bottom = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        // A server without a `heute.json` is no error (0.10): no "not loaded" line, the card shows what it has (the last brief) or nothing.
                        if (data != null) HeuteBody(data, hour)
                        if (brief != null) {
                            Section(stringResource(R.string.heute_brief)) {
                                Text(
                                    brief.title.ifBlank { stringResource(R.string.heute_brief) } + " · " + Format.whenShort(brief.time.toDouble()),
                                    style = MaterialTheme.typography.bodyMedium, color = KiroColors.Accent, maxLines = 2, overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.fillMaxWidth().clickable { actions.onOpenBrief(brief) }.padding(vertical = 4.dp)
                                        .semantics { contentDescription = briefOpenLabel },
                                )
                            }
                        }
                        if (data != null && data.fehler.isNotEmpty()) {
                            Text(data.fehler.joinToString(" · "), style = MaterialTheme.typography.labelSmall, color = KiroColors.TextSoft)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun HeuteBody(d: HeuteData, hour: Int) {
    Section(stringResource(R.string.heute_appointments_today)) {
        if (d.termineHeute.isEmpty()) Dim(stringResource(R.string.heute_no_appointments)) else d.termineHeute.forEach { TerminRow(it) }
    }
    if (HeutePlan.showTomorrow(hour)) {
        Section(stringResource(R.string.heute_tomorrow)) {
            if (d.termineMorgen.isEmpty()) Dim(stringResource(R.string.heute_no_appointments)) else d.termineMorgen.forEach { TerminRow(it) }
        }
    }
    if (d.aufgabenWarten.isNotEmpty()) Section(stringResource(R.string.heute_waiting)) { d.aufgabenWarten.forEach { AufgabeRow(it) } }
    if (d.aufgabenAktuell.isNotEmpty()) Section(stringResource(R.string.heute_in_progress)) { d.aufgabenAktuell.forEach { AufgabeRow(it) } }
}

@Composable
private fun Section(title: String, content: @Composable () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(title, style = MaterialTheme.typography.labelMedium, color = KiroColors.TextSoft)
        content()
    }
}

@Composable
private fun Dim(text: String) = Text(text, style = MaterialTheme.typography.bodyMedium, color = KiroColors.TextSoft)

@Composable
private fun TerminRow(t: Termin) {
    Row {
        Text(t.zeit.ifBlank { "–" }, style = MaterialTheme.typography.bodyMedium, color = KiroColors.Accent, modifier = Modifier.width(92.dp))
        Column(Modifier.weight(1f)) {
            Text(t.titel, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            val sub = listOfNotNull(t.ort, t.kalender).joinToString(" · ")
            if (sub.isNotEmpty()) Text(sub, style = MaterialTheme.typography.labelSmall, color = KiroColors.TextSoft, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun AufgabeRow(a: Aufgabe) {
    Row {
        Text(if (a.nr.isBlank()) "•" else "#${a.nr}", style = MaterialTheme.typography.bodyMedium, color = KiroColors.TextSoft, modifier = Modifier.width(44.dp))
        Text(a.titel, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
    }
}

/** Today as the server writes the date in `heute.json`. */
fun todayIso(): String = LocalDate.now().toString()

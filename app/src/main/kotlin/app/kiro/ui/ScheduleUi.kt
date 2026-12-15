package app.kiro.ui

import app.kiro.i18n.text
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.ui.platform.LocalContext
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SelectableDates
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimePicker
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.kiro.Contacts
import app.kiro.R
import app.kiro.i18n.Lang
import app.kiro.protocol.SchedulePolicy
import app.kiro.protocol.ScheduleText
import app.kiro.protocol.ScheduledMessage
import app.kiro.protocol.ScheduledOutcome
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset

/**
 * "Senden planen" (0.9.4), the sheet that opens when the send button is held: shortcuts (in 1 Stunde, heute Abend, morgen früh) and a
 * date and time of the user's own. A time in the past is refused right here, with the reason. [onPick] gets the chosen moment.
 * [title]/[preview] say what is being planned; [now] is the clock (tests set it).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ScheduleSheet(
    title: String,
    preview: String,
    onPick: (atMs: Long) -> Unit,
    onDismiss: () -> Unit,
    initialAtMs: Long? = null,
    now: () -> Long = System::currentTimeMillis,
) {
    val zone = remember { ZoneId.systemDefault() }
    val options = remember { SchedulePolicy.quickOptions(now(), zone) }
    var error by remember { mutableStateOf<String?>(null) }
    var picking by remember { mutableStateOf(false) }

    fun pick(at: Long) {
        if (!SchedulePolicy.isAllowed(at, now())) error = ScheduleText.PAST.text() else onPick(at)
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = KiroColors.Ground,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        Column(Modifier.padding(horizontal = 20.dp).padding(bottom = 24.dp).navigationBarsPadding(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(painterResource(R.drawable.ic_schedule), contentDescription = null, tint = KiroColors.Accent, modifier = Modifier.size(22.dp))
                Text(title, style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(start = 10.dp))
            }
            if (preview.isNotBlank()) {
                Text(preview, color = KiroColors.TextSoft, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 4.dp, bottom = 8.dp))
            }
            for (o in options) {
                QuickRow(quickLabel(o), ScheduleText.whenLabel(o.atMs, now(), zone).text()) { pick(o.atMs) }
            }
            HorizontalDivider(color = KiroColors.Outline, modifier = Modifier.padding(vertical = 6.dp))
            QuickRow(stringResource(R.string.sched_pick_datetime), "") { error = null; picking = true }
            error?.let { Text(it, color = KiroColors.Danger, style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(top = 6.dp)) }
        }
    }

    if (picking) {
        PickDateAndTime(
            initialAtMs = initialAtMs ?: now() + 60 * 60_000L,
            now = now, zone = zone,
            onDone = { at -> picking = false; pick(at) },
            onCancel = { picking = false },
        )
    }
}

private fun quickLabel(o: SchedulePolicy.QuickOption) = when (o.kind) {
    SchedulePolicy.Quick.IN_ONE_HOUR -> Lang.s(R.string.sched_quick_hour)
    SchedulePolicy.Quick.TODAY_MORNING -> Lang.s(R.string.sched_quick_today_morning)
    SchedulePolicy.Quick.TODAY_EVENING -> Lang.s(R.string.sched_quick_today_evening)
    SchedulePolicy.Quick.TOMORROW_MORNING -> Lang.s(R.string.sched_quick_tomorrow_morning)
}

@Composable
private fun QuickRow(label: String, detail: String, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
        if (detail.isNotEmpty()) Text(detail, color = KiroColors.TextSoft, style = MaterialTheme.typography.bodyMedium)
    }
}

/** First the day, then the time of day; today and later only. Two small dialogs of Material, in the language of the phone. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PickDateAndTime(initialAtMs: Long, now: () -> Long, zone: ZoneId, onDone: (Long) -> Unit, onCancel: () -> Unit) {
    val initial = remember { Instant.ofEpochMilli(initialAtMs).atZone(zone) }
    val todayUtc = remember { LocalDate.now(zone).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli() }
    var day by remember { mutableStateOf<Long?>(null) }
    if (day == null) {
        val state = rememberDatePickerState(
            initialSelectedDateMillis = initial.toLocalDate().atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli().coerceAtLeast(todayUtc),
            selectableDates = object : SelectableDates {
                override fun isSelectableDate(utcTimeMillis: Long) = utcTimeMillis >= todayUtc
                override fun isSelectableYear(year: Int) = year >= LocalDate.now(zone).year
            },
        )
        DatePickerDialog(
            onDismissRequest = onCancel,
            confirmButton = { TextButton(onClick = { state.selectedDateMillis?.let { day = it } }, enabled = state.selectedDateMillis != null) { Text(stringResource(R.string.sched_next)) } },
            dismissButton = { TextButton(onClick = onCancel) { Text(stringResource(R.string.ui_cancel)) } },
        ) { DatePicker(state) }
    } else {
        val picked = day ?: return
        val time = rememberTimePickerState(initialHour = initial.hour, initialMinute = initial.minute, is24Hour = true)
        AlertDialog(
            onDismissRequest = onCancel,
            title = { Text(stringResource(R.string.sched_time_title)) },
            text = { Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) { TimePicker(time) } },
            confirmButton = { TextButton(onClick = { onDone(SchedulePolicy.combine(picked, time.hour, time.minute, zone)) }) { Text(stringResource(R.string.sched_plan)) } },
            dismissButton = { TextButton(onClick = { day = null }) { Text(stringResource(R.string.ui_back)) } },
        )
    }
}

/**
 * The question about exact alarms, asked ONCE (the host remembers). Android 12+ gives an app the exact minute only with the user's
 * permission "Wecker & Erinnerungen". The message is planned already when this shows; "Erlauben" opens the system setting, the other
 * button keeps things as they are (an alarm that may come a few minutes late).
 */
@Composable
fun ExactAlarmDialog(onAllow: () -> Unit, onWithout: () -> Unit) {
    AlertDialog(
        onDismissRequest = onWithout,
        title = { Text(stringResource(R.string.sched_exact_title)) },
        text = {
            Text(stringResource(R.string.sched_exact_text))
        },
        confirmButton = { TextButton(onClick = onAllow) { Text(stringResource(R.string.sched_exact_allow)) } },
        dismissButton = { TextButton(onClick = onWithout) { Text(stringResource(R.string.sched_exact_without)) } },
    )
}

/**
 * A scheduled message in the chat: like a waiting bubble (dimmed), with a clock and the time it goes out. A tap on the bubble or the
 * small ⋮ opens Ganze Nachricht kopieren / Zeit ändern / Jetzt senden / Bearbeiten / Löschen; a long press on the text selects it (0.12).
 */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
fun ScheduledBubble(m: ScheduledMessage, now: Long, onChangeTime: () -> Unit, onSendNow: () -> Unit, onEdit: () -> Unit, onDelete: () -> Unit) {
    var menu by remember { mutableStateOf(false) }
    val whenText = ScheduleText.waiting(m, now).text()
    val bubbleDescription = stringResource(R.string.sched_bubble_description, whenText)
    val context = LocalContext.current
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.End) {
        Box {
            Row(verticalAlignment = Alignment.CenterVertically) {
                BubbleMenuButton { menu = true }
                Column(
                    Modifier.widthIn(max = 320.dp)
                        .background(KiroColors.UserBubble.copy(alpha = 0.55f), RoundedCornerShape(20.dp, 20.dp, 4.dp, 20.dp))
                        .clickable { menu = true } // the long press is the text selection's
                        .semantics { contentDescription = bubbleDescription }
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                ) {
                    if (m.attachments.isNotEmpty()) {
                        androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            m.attachments.forEach { AttachmentChip(it.displayName) }
                        }
                        Spacer(Modifier.size(6.dp))
                    }
                    if (m.text.isNotBlank()) SelectableText(onFill = true) { Text(m.text, color = KiroColors.OnUser, style = MaterialTheme.typography.bodyLarge) }
                }
            }
            ScheduledMenu(menu, { menu = false }, m.text.takeIf { it.isNotBlank() }?.let { t -> { CopyText.toClipboard(context, t) } }, onChangeTime, onSendNow, onEdit, onDelete)
        }
        Row(Modifier.padding(top = 2.dp, end = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(painterResource(R.drawable.ic_schedule), contentDescription = null, tint = KiroColors.TextDim, modifier = Modifier.size(12.dp))
            Text(whenText, color = KiroColors.TextDim, style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(start = 4.dp))
        }
    }
}

@Composable
private fun ScheduledMenu(expanded: Boolean, onDismiss: () -> Unit, onCopy: (() -> Unit)?, onChangeTime: () -> Unit, onSendNow: () -> Unit, onEdit: () -> Unit, onDelete: () -> Unit) {
    DropdownMenu(expanded = expanded, onDismissRequest = onDismiss) {
        if (onCopy != null) DropdownMenuItem(text = { Text(stringResource(R.string.bubble_copy_all)) }, onClick = { onDismiss(); onCopy() })
        DropdownMenuItem(text = { Text(stringResource(R.string.sched_change_time)) }, onClick = { onDismiss(); onChangeTime() })
        DropdownMenuItem(text = { Text(stringResource(R.string.bubble_send_now)) }, onClick = { onDismiss(); onSendNow() })
        DropdownMenuItem(text = { Text(stringResource(R.string.bubble_edit)) }, onClick = { onDismiss(); onEdit() })
        DropdownMenuItem(text = { Text(stringResource(R.string.ui_delete), color = KiroColors.Danger) }, onClick = { onDismiss(); onDelete() })
    }
}

/**
 * "Geplante Nachrichten": everything planned for all agents, soonest first, with the same four actions, then the last ones that went
 * out (and whether they were late). [exactAllowed] says whether Android lets the app wake at the exact minute; the row below it opens
 * the system setting - the only way back to that question after it was asked once.
 */
@Composable
fun ScheduledScreen(
    items: List<ScheduledMessage>,
    sent: List<ScheduledOutcome>,
    exactAllowed: Boolean,
    now: Long,
    onBack: () -> Unit,
    onChangeTime: (String) -> Unit,
    onSendNow: (String) -> Unit,
    onEdit: (ScheduledMessage) -> Unit,
    onDelete: (String) -> Unit,
    onOpenChat: (ScheduledMessage) -> Unit,
    onExactSettings: () -> Unit,
) {
    BackHandler(onBack = onBack)
    Column(Modifier.fillMaxSize().background(KiroColors.Ground)) {
        Row(
            Modifier.fillMaxWidth().background(KiroColors.Ground).statusBarsPadding().hairlineBottom().padding(start = 4.dp, end = 8.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.ui_back), tint = KiroColors.TextDim) }
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.home_menu_scheduled), style = MaterialTheme.typography.titleMedium)
                Text(
                    if (items.isEmpty()) stringResource(R.string.settings_scheduled_none) else pluralStringResource(R.plurals.settings_scheduled_count, items.size, items.size),
                    color = KiroColors.TextDim, style = MaterialTheme.typography.labelMedium,
                )
            }
        }
        LazyColumn(Modifier.fillMaxSize().navigationBarsPadding(), contentPadding = androidx.compose.foundation.layout.PaddingValues(bottom = 24.dp)) {
            item(key = "exact") {
                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(stringResource(if (exactAllowed) R.string.sched_exact_allowed else R.string.sched_exact_not_allowed), style = MaterialTheme.typography.bodyMedium)
                        if (!exactAllowed) Text(stringResource(R.string.sched_exact_late_note), color = KiroColors.TextSoft, style = MaterialTheme.typography.labelMedium)
                    }
                    TextButton(onClick = onExactSettings) { Text(stringResource(if (exactAllowed) R.string.sched_exact_change else R.string.sched_exact_allow)) }
                }
                HorizontalDivider(color = KiroColors.Outline)
            }
            if (items.isEmpty()) item(key = "none") {
                Text(
                    stringResource(R.string.sched_empty),
                    color = KiroColors.TextDim, modifier = Modifier.padding(16.dp),
                )
            }
            items(items, key = { "s:" + it.id }) { m -> ScheduledRow(m, now, onChangeTime, onSendNow, onEdit, onDelete, onOpenChat) }
            if (sent.isNotEmpty()) {
                item(key = "sent-head") { Text(stringResource(R.string.sched_sent_head), color = KiroColors.TextSoft, style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(start = 16.dp, top = 20.dp, bottom = 4.dp)) }
                items(sent, key = { "o:" + it.id }) { o -> SentRow(o) }
            }
        }
    }
}

@Composable
private fun ScheduledRow(
    m: ScheduledMessage, now: Long,
    onChangeTime: (String) -> Unit, onSendNow: (String) -> Unit, onEdit: (ScheduledMessage) -> Unit, onDelete: (String) -> Unit, onOpenChat: (ScheduledMessage) -> Unit,
) {
    Column(Modifier.fillMaxWidth().clickable { onOpenChat(m) }.padding(horizontal = 16.dp, vertical = 10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(painterResource(R.drawable.ic_schedule), contentDescription = null, tint = KiroColors.Accent, modifier = Modifier.size(16.dp))
            Text(
                stringResource(R.string.sched_row_title, ScheduleText.whenLabel(m.dueAtMs, now).text(), Contacts.byProfile(m.profile).name),
                style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(start = 6.dp),
            )
        }
        val body = m.text.ifBlank { m.attachments.joinToString { it.displayName } }
        Text(body, maxLines = 3, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 4.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
            TextButton(onClick = { onChangeTime(m.id) }) { Text(stringResource(R.string.sched_change_time)) }
            TextButton(onClick = { onSendNow(m.id) }) { Text(stringResource(R.string.bubble_send_now)) }
            TextButton(onClick = { onEdit(m) }) { Text(stringResource(R.string.bubble_edit)) }
            TextButton(onClick = { onDelete(m.id) }) { Text(stringResource(R.string.ui_delete), color = KiroColors.Danger) }
        }
        HorizontalDivider(color = KiroColors.Outline)
    }
}

@Composable
private fun SentRow(o: ScheduledOutcome) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Text(
            stringResource(R.string.sched_row_title, ScheduleText.sentNote(o.dueAtMs, o.sentAtMs, o.late).text(), Contacts.byProfile(o.profile).name),
            color = if (o.late) KiroColors.Warn else KiroColors.TextSoft, style = MaterialTheme.typography.labelMedium,
        )
        if (o.preview.isNotBlank()) Text(o.preview, color = KiroColors.TextSoft, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
    }
}

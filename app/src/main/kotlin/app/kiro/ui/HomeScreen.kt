package app.kiro.ui

import app.kiro.i18n.text
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.OutlinedTextField
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.kiro.AgentAttention
import app.kiro.Contact
import app.kiro.Contacts
import app.kiro.R
import app.kiro.wake.WakeDiagnosis
import app.kiro.wake.WakeFix
import app.kiro.wake.WakeMode
import app.kiro.wake.WakeWhy
import app.kiro.wake.WakeThreshold
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import app.kiro.i18n.AppLanguage
import app.kiro.i18n.Lang
import app.kiro.protocol.ConnectionState
import kotlinx.coroutines.delay
import androidx.compose.ui.platform.LocalContext
import app.kiro.net.Tailscale

/**
 * Top area (0.9): ONE agent - the one chosen last - as avatar, name and a small chevron; a tap opens the list of all agents.
 * Next to it the "Live-Gespräch" button, then Gespräche, Mitteilungen and the overflow menu. The host draws the glass behind it.
 */
@Composable
fun ContactBar(
    selected: String,
    busy: Set<String>,
    onSelect: (String) -> Unit,
    onChats: () -> Unit,
    onNewChat: () -> Unit,
    onReload: () -> Unit,
    onSettings: () -> Unit,
    /** 0.9.6: conversations Kiro finished today that were not looked at yet (the bell „Heute erledigt“). */
    unread: Int = 0,
    onInbox: () -> Unit = {},
    /** Agents whose turn finished while another one was on screen (a new answer waits there). */
    unseen: Set<String> = emptySet(),
    onLive: () -> Unit = {},
    /** 0.9.4: how many messages are planned for later (all agents); the menu entry opens the overview. */
    scheduledCount: Int = 0,
    onScheduled: () -> Unit = {},
    /** 0.9.5: "Gespräch komprimieren" (the same as `/compress`). */
    onCompress: () -> Unit = {},
) {
    var menu by remember { mutableStateOf(false) }
    // No background of its own: the host draws the glass bar behind it (ChatScreen, 0.8.1). Icons use TextSoft: 4.3:1 even over pure white.
    Row(Modifier.fillMaxWidth().statusBarsPadding().padding(start = 8.dp, end = 4.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        AgentSwitcher(selected, busy, unseen, onSelect, Modifier.weight(1f))
        LiveTalkButton(onLive)
        IconButton(onClick = onChats) {
            Icon(painterResource(R.drawable.ic_chats), contentDescription = stringResource(R.string.home_chats), tint = KiroColors.TextSoft)
        }
        IconButton(onClick = onInbox) {
            BadgedBox(badge = { if (unread > 0) Badge(containerColor = KiroColors.AccentFill, contentColor = KiroColors.OnUser) { Text(if (unread > 99) "99+" else unread.toString()) } }) {
                Icon(Icons.Default.Notifications, contentDescription = if (unread > 0) stringResource(R.string.home_done_unread, unread) else stringResource(R.string.home_done), tint = KiroColors.TextSoft)
            }
        }
        Box {
            IconButton(onClick = { menu = true }) { Icon(Icons.Default.MoreVert, contentDescription = stringResource(R.string.home_menu), tint = KiroColors.TextSoft) }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                DropdownMenuItem(text = { Text(stringResource(R.string.home_menu_new_chat)) }, onClick = { menu = false; onNewChat() })
                DropdownMenuItem(text = { Text(stringResource(R.string.home_chats)) }, onClick = { menu = false; onChats() })
                DropdownMenuItem(text = { Text(if (scheduledCount > 0) stringResource(R.string.home_menu_scheduled_count, scheduledCount) else stringResource(R.string.home_menu_scheduled)) }, onClick = { menu = false; onScheduled() })
                DropdownMenuItem(text = { Text(stringResource(R.string.home_menu_compress)) }, onClick = { menu = false; onCompress() })
                DropdownMenuItem(text = { Text(stringResource(R.string.home_menu_reload)) }, onClick = { menu = false; onReload() })
                DropdownMenuItem(text = { Text(stringResource(R.string.home_menu_settings)) }, onClick = { menu = false; onSettings() })
            }
        }
    }
}

/**
 * The agent on screen. Hint dot on the avatar: another agent is working or has a new answer (the menu says which). A dot
 * after the name: the agent on screen is working itself. Touch target at least 48 dp high; the name shortens, the chevron stays.
 */
@Composable
internal fun AgentSwitcher(current: String, busy: Set<String>, unseen: Set<String>, onSelect: (String) -> Unit, modifier: Modifier = Modifier) {
    var open by remember { mutableStateOf(false) }
    val c = Contacts.byProfile(current)
    val elsewhere = AgentAttention.others(current, busy, unseen)
    val switchLabel = stringResource(R.string.home_agent_switch, c.name)
    val selfWorking = stringResource(R.string.home_agent_self_working, c.name)
    val said = buildString {
        append(switchLabel)
        if (c.profile in busy) append(". ").append(selfWorking)
        elsewhere.forEach { o ->
            append(". ").append(stringResource(if (o.profile in busy) R.string.home_agent_other_working else R.string.home_agent_other_new, o.name))
        }
    }
    val listOpen = stringResource(R.string.home_agent_list_open)
    val listClosed = stringResource(R.string.home_agent_list_closed)
    Box(modifier, contentAlignment = Alignment.CenterStart) {
        Row(
            Modifier.heightIn(min = 48.dp).clip(RoundedCornerShape(50))
                .clickable(role = Role.Button, onClickLabel = stringResource(R.string.home_agent_pick)) { open = true }
                .semantics { contentDescription = said; stateDescription = if (open) listOpen else listClosed }
                .padding(start = 4.dp, end = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box {
                Avatar(c.initial, c.color, size = 32.dp)
                if (elsewhere.isNotEmpty()) {
                    // One agent: its colour; several: neutral white. A black ring cuts the dot out of the avatar.
                    Box(
                        Modifier.align(Alignment.TopEnd).offset(x = 3.dp, y = (-3).dp).size(11.dp)
                            .background(KiroColors.Ground, CircleShape).padding(1.5.dp)
                            .background(elsewhere.singleOrNull()?.color ?: KiroColors.Text, CircleShape),
                    )
                }
            }
            Spacer(Modifier.width(8.dp))
            Text(c.name, color = KiroColors.Text, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
            if (c.profile in busy) {
                Spacer(Modifier.width(6.dp))
                Box(Modifier.size(8.dp).background(c.color, CircleShape))
            }
            Icon(
                Icons.Default.KeyboardArrowDown, contentDescription = null, tint = KiroColors.TextSoft,
                modifier = Modifier.padding(start = 2.dp).size(20.dp).rotate(if (open) 180f else 0f),
            )
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }, modifier = Modifier.widthIn(min = 232.dp)) {
            Contacts.all.forEach { a ->
                val isSelected = a.profile == current
                val status = when {
                    a.profile in busy -> stringResource(R.string.home_agent_working_now)
                    a.profile in unseen && !isSelected -> stringResource(R.string.home_agent_new_answer)
                    else -> a.tagline
                }
                val itemDescription = stringResource(if (isSelected) R.string.home_agent_item_selected else R.string.home_agent_item, a.name, status)
                DropdownMenuItem(
                    modifier = Modifier.semantics {
                        selected = isSelected
                        role = Role.RadioButton
                        contentDescription = itemDescription
                    },
                    leadingIcon = { Avatar(a.initial, a.color, size = 32.dp) },
                    text = {
                        Column {
                            Text(a.name, color = KiroColors.Text, style = MaterialTheme.typography.bodyLarge)
                            Text(status, color = KiroColors.TextSoft, style = MaterialTheme.typography.labelMedium)
                        }
                    },
                    trailingIcon = {
                        when {
                            isSelected -> Icon(Icons.Default.Check, contentDescription = null, tint = KiroColors.Accent)
                            a.profile in busy -> Box(Modifier.size(8.dp).background(a.color, CircleShape))
                            a.profile in unseen -> Box(Modifier.size(8.dp).background(KiroColors.Text, CircleShape))
                        }
                    },
                    onClick = { open = false; onSelect(a.profile) },
                )
            }
        }
    }
}

/** "Live-Gespräch starten": a light disc (the X call-to-action) with the microphone-and-waves glyph; 48 dp to hit, 36 dp to see. */
@Composable
internal fun LiveTalkButton(onClick: () -> Unit) {
    IconButton(onClick = onClick, modifier = Modifier.size(48.dp)) {
        Box(Modifier.size(36.dp).background(KiroColors.Cta, CircleShape), contentAlignment = Alignment.Center) {
            Icon(painterResource(R.drawable.ic_live), contentDescription = stringResource(R.string.home_live_start), tint = KiroColors.Ground, modifier = Modifier.size(22.dp))
        }
    }
}

@Composable
fun ConnectionBanner(state: ConnectionState, onRetry: () -> Unit, restarting: Boolean = false) {
    // After `/restart` the drop is expected: say so instead of "Keine Verbindung" and its retry countdown.
    if (restarting && state !is ConnectionState.AuthRequired) {
        Banner(stringResource(R.string.home_banner_restarting), null, false, onRetry)
        return
    }
    when (state) {
        is ConnectionState.Connected, ConnectionState.Idle -> Unit
        is ConnectionState.Connecting -> Banner(stringResource(R.string.home_banner_connecting), null, false, onRetry)
        is ConnectionState.Waiting -> {
            val left by produceState(state.retryInMs / 1000, state) {
                var ms = state.retryInMs
                while (ms > 0) { value = (ms + 999) / 1000; delay(500); ms -= 500 }
                value = 0
            }
            if (state.vpnRequired) {
                val context = LocalContext.current
                Banner(stringResource(R.string.home_banner_vpn), "Tailscale", true) { Tailscale.open(context) }
            } else {
                Banner(stringResource(R.string.home_banner_offline, state.reason.text(), left), stringResource(R.string.home_banner_retry_now), true, onRetry)
            }
        }
        is ConnectionState.AuthRequired -> Banner(stringResource(R.string.home_banner_auth), null, true, onRetry)
    }
}

@Composable
private fun Banner(text: String, action: String?, warn: Boolean, onAction: () -> Unit) {
    Row(Modifier.fillMaxWidth().background(KiroColors.SurfaceHigh).padding(horizontal = 14.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(text, style = MaterialTheme.typography.labelMedium, color = if (warn) KiroColors.Warn else KiroColors.Text, modifier = Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis)
        if (action != null) TextButton(onClick = onAction) { Text(action) }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsSheet(
    serverUrl: String,
    username: String,
    lockEnabled: Boolean,
    lockAvailable: Boolean,
    version: String,
    onLockChange: (Boolean) -> Unit,
    onLogout: () -> Unit,
    onDismiss: () -> Unit,
    push: PushSettingsUi? = null,
    actions: ActionSettingsUi? = null,
    wake: WakeSettingsUi? = null,
    updates: UpdateUi? = null,
    assist: AssistSettingsUi? = null,
    chat: ChatDisplaySettingsUi? = null,
    speech: SpeechSettingsUi? = null,
    liveModel: LiveModelSettingsUi? = null,
    scheduled: ScheduledSettingsUi? = null,
    agents: AgentSettingsUi? = null,
    /** 0.11: the "Servers" entry at the top: the active server's name and a tap that opens the servers screen. */
    servers: ServersEntry? = null,
) {
    var confirm by remember { mutableStateOf(false) }
    var licenses by remember { mutableStateOf(false) }
    if (licenses) LicensesDialog(onDismiss = { licenses = false })
    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = KiroColors.Ground) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 28.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(stringResource(R.string.settings_title), style = MaterialTheme.typography.titleMedium)
            if (servers != null) {
                Row(Modifier.fillMaxWidth().clickable(onClick = servers.onOpen).padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(stringResource(R.string.servers_title))
                        Text(
                            if (servers.count > 1) stringResource(R.string.servers_row_hint, servers.activeLabel, servers.count) else servers.activeLabel,
                            color = KiroColors.TextDim, style = MaterialTheme.typography.labelMedium,
                        )
                    }
                }
            }
            InfoRow(stringResource(R.string.settings_server), serverUrl)
            InfoRow(stringResource(R.string.settings_user), username.ifBlank { "–" })
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.settings_lock_title))
                    Text(
                        stringResource(if (lockAvailable) R.string.settings_lock_available else R.string.settings_lock_unavailable),
                        color = KiroColors.TextDim, style = MaterialTheme.typography.labelMedium,
                    )
                }
                Switch(checked = lockEnabled && lockAvailable, onCheckedChange = onLockChange, enabled = lockAvailable)
            }
            LanguageSetting()
            if (scheduled != null) ScheduledSettings(scheduled)
            if (push != null) PushSettings(push)
            if (actions != null) ActionSettings(actions)
            if (speech != null) SpeechSettings(speech)
            if (liveModel != null) LiveModelSettings(liveModel)
            if (wake != null) WakeSettings(wake)
            if (assist != null) AssistSettings(assist)
            if (chat != null) ChatDisplaySettings(chat)
            if (updates != null) UpdateSettings(updates)
            if (agents != null) AgentSettings(agents)
            InfoRow(stringResource(R.string.settings_version), version)
            TextButton(onClick = { licenses = true }) { Text(stringResource(R.string.settings_licenses_button)) }
            SecondaryButton(onClick = { confirm = true }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.settings_logout)) }
        }
    }
    if (confirm) {
        AlertDialog(
            onDismissRequest = { confirm = false },
            title = { Text(stringResource(R.string.settings_logout_title)) },
            text = { Text(stringResource(R.string.settings_logout_text)) },
            confirmButton = { TextButton(onClick = { confirm = false; onLogout() }) { Text(stringResource(R.string.settings_logout)) } },
            dismissButton = { TextButton(onClick = { confirm = false }) { Text(stringResource(R.string.ui_cancel)) } },
        )
    }
}

/** The licences of the open-source parts inside the app (asset `licenses/THIRD_PARTY.txt`), read off the main thread. */
@Composable
fun LicensesDialog(onDismiss: () -> Unit) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val text by produceState<String?>(null) { value = Licenses.load(context) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.settings_licenses_title)) },
        text = {
            Text(
                text ?: stringResource(R.string.ui_loading),
                modifier = Modifier.verticalScroll(rememberScrollState()),
                style = MaterialTheme.typography.labelSmall,
            )
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.ui_close)) } },
    )
}

/** Where the licence texts live: shipped in the APK, so they are there offline too. */
object Licenses {
    const val ASSET = "licenses/THIRD_PARTY.txt"

    suspend fun load(context: android.content.Context): String = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        try {
            context.assets.open(ASSET).bufferedReader(Charsets.UTF_8).use { it.readText() }
        } catch (e: Exception) {
            Lang.s(R.string.settings_licenses_error)
        }
    }
}

@Composable
private fun InfoRow(label: String, value: String) {
    Row {
        Text(label, color = KiroColors.TextDim, modifier = Modifier.width(88.dp))
        Text(value, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}

/** 0.9.4: the entry to the planned messages; [exactAllowed] is the state of the Android permission "Wecker & Erinnerungen". */
data class ScheduledSettingsUi(val count: Int, val exactAllowed: Boolean, val onOpen: () -> Unit)

@Composable
private fun ScheduledSettings(s: ScheduledSettingsUi) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(stringResource(R.string.home_menu_scheduled))
            Text(
                (if (s.count == 0) stringResource(R.string.settings_scheduled_none) else pluralStringResource(R.plurals.settings_scheduled_count, s.count, s.count)) +
                    " · " + stringResource(if (s.exactAllowed) R.string.settings_scheduled_exact else R.string.settings_scheduled_approx),
                color = KiroColors.TextDim, style = MaterialTheme.typography.labelMedium,
            )
        }
        TextButton(onClick = s.onOpen) { Text(stringResource(R.string.ui_open)) }
    }
}

/** The "Chat" block of the settings: what the conversation draws. */
data class ChatDisplaySettingsUi(val showToolCalls: Boolean, val onShowToolCalls: (Boolean) -> Unit)

@Composable
private fun ChatDisplaySettings(c: ChatDisplaySettingsUi) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(stringResource(R.string.settings_tool_calls_title))
            Text(
                stringResource(R.string.settings_tool_calls_note),
                color = KiroColors.TextDim, style = MaterialTheme.typography.labelMedium,
            )
        }
        Switch(checked = c.showToolCalls, onCheckedChange = c.onShowToolCalls)
    }
    KiroDivider()
}

/** The "Agents" block of the settings (0.10): what the assistant is called, and whether every agent of the server is shown. */
data class AgentSettingsUi(
    val assistantName: String,
    val showAll: Boolean,
    val onAssistantName: (String) -> Unit,
    val onShowAll: (Boolean) -> Unit,
)

/** A one-line text setting that is applied when the keyboard says "done" or the field loses focus; blank/invalid input snaps back. */
@Composable
private fun SettingTextField(label: String, value: String, note: String? = null, keyboard: KeyboardType = KeyboardType.Text, onApply: (String) -> Unit) {
    var text by remember(value) { mutableStateOf(value) }
    fun apply() { if (text != value) onApply(text) }
    OutlinedTextField(
        value = text, onValueChange = { text = it }, label = { Text(label) }, singleLine = true,
        supportingText = note?.let { n -> { Text(n) } },
        keyboardOptions = KeyboardOptions(keyboardType = keyboard, imeAction = ImeAction.Done),
        keyboardActions = KeyboardActions(onDone = { apply() }),
        modifier = Modifier.fillMaxWidth().onFocusChanged { if (!it.isFocused) apply() },
    )
}

@Composable
private fun AgentSettings(a: AgentSettingsUi) {
    KiroDivider()
    Text(stringResource(R.string.settings_agents_title))
    SettingTextField(stringResource(R.string.settings_assistant_name), a.assistantName, stringResource(R.string.settings_assistant_name_note), onApply = a.onAssistantName)
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(stringResource(R.string.settings_agents_all))
            Text(stringResource(R.string.settings_agents_all_note), color = KiroColors.TextDim, style = MaterialTheme.typography.labelMedium)
        }
        Switch(checked = a.showAll, onCheckedChange = a.onShowAll)
    }
    KiroDivider()
}

/** Everything the "Push-Nachrichten" block of the settings shows and does; the screen holds no logic of its own. */
data class PushSettingsUi(
    val enabled: Boolean,
    val port: Int,
    val statusLine: String,
    val notificationsAllowed: Boolean,
    val ntfyUrl: String = "",
    val topic: String = "",
    val actionTopic: String = "",
    val onNtfyUrl: (String) -> Unit = {},
    val onTopic: (String) -> Unit = {},
    val onActionTopic: (String) -> Unit = {},
    val onEnabled: (Boolean) -> Unit,
    val onPort: (Int) -> Unit,
    val onOpenBatterySettings: () -> Unit,
    val onOpenNotificationSettings: () -> Unit,
)

@Composable
private fun PushSettings(p: PushSettingsUi) {
    KiroDivider()
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(stringResource(R.string.settings_push_title))
            Text(stringResource(R.string.settings_push_note), color = KiroColors.TextDim, style = MaterialTheme.typography.labelMedium)
        }
        Switch(checked = p.enabled, onCheckedChange = p.onEnabled)
    }
    if (!p.enabled) {
        Text(stringResource(R.string.settings_push_off_note), color = KiroColors.TextDim, style = MaterialTheme.typography.labelMedium)
    }
    if (p.enabled) {
        Text(p.statusLine, color = KiroColors.TextDim, style = MaterialTheme.typography.bodyMedium)
        SettingTextField(stringResource(R.string.settings_ntfy_url), p.ntfyUrl, stringResource(R.string.settings_ntfy_url_note), KeyboardType.Uri, p.onNtfyUrl)
        SettingTextField(stringResource(R.string.settings_push_topic), p.topic, stringResource(R.string.settings_push_topic_note), onApply = p.onTopic)
        SettingTextField(stringResource(R.string.settings_push_action_topic), p.actionTopic, stringResource(R.string.settings_push_action_topic_note), onApply = p.onActionTopic)
        var text by remember(p.port) { mutableStateOf(p.port.toString()) }
        fun apply() {
            val v = text.toIntOrNull()
            if (v != null && v in 1..65535) { if (v != p.port) p.onPort(v) } else text = p.port.toString()
        }
        OutlinedTextField(
            value = text, onValueChange = { text = it.filter(Char::isDigit).take(5) },
            label = { Text(stringResource(R.string.settings_push_port)) }, singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { apply() }),
            modifier = Modifier.fillMaxWidth().onFocusChanged { if (!it.isFocused) apply() },
        )
        if (!p.notificationsAllowed) {
            Text(stringResource(R.string.settings_push_notif_off), color = KiroColors.Danger, style = MaterialTheme.typography.labelMedium)
            SecondaryButton(onClick = p.onOpenNotificationSettings, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.settings_push_notif_allow)) }
        }
        Text(
            stringResource(R.string.settings_battery_hint),
            color = KiroColors.TextDim, style = MaterialTheme.typography.labelMedium,
        )
        SecondaryButton(onClick = p.onOpenBatterySettings, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.settings_battery_open)) }
    }
    KiroDivider()
}

/** Everything the "Handy-Aktionen" block of the settings shows and does. */
data class ActionSettingsUi(
    val enabled: Boolean,
    val direct: Boolean,
    /** The "Nicht stören" access (system settings) is granted. */
    val dndAccess: Boolean,
    /** Push is switched off: actions arrive on the push stream, so none can come. */
    val pushOff: Boolean,
    val onEnabled: (Boolean) -> Unit,
    val onDirect: (Boolean) -> Unit,
    val onOpenDndSettings: () -> Unit,
)

@Composable
private fun ActionSettings(a: ActionSettingsUi) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(stringResource(R.string.settings_actions_title))
            Text(stringResource(R.string.settings_actions_note), color = KiroColors.TextDim, style = MaterialTheme.typography.labelMedium)
        }
        Switch(checked = a.enabled, onCheckedChange = a.onEnabled)
    }
    if (a.enabled) {
        if (a.pushOff) {
            Text(stringResource(R.string.settings_actions_push_off), color = KiroColors.Danger, style = MaterialTheme.typography.labelMedium)
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.settings_actions_direct_title))
                Text(stringResource(R.string.settings_actions_direct_note), color = KiroColors.TextDim, style = MaterialTheme.typography.labelMedium)
            }
            Switch(checked = a.direct, onCheckedChange = a.onDirect)
        }
        if (!a.dndAccess) {
            Text(stringResource(R.string.settings_actions_dnd_missing), color = KiroColors.TextDim, style = MaterialTheme.typography.labelMedium)
            SecondaryButton(onClick = a.onOpenDndSettings, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.settings_actions_dnd_allow)) }
        }
    }
    KiroDivider()
}

/** The question for an action that needs a yes while the app is open. Back or a tap outside means "Ablehnen". */
@Composable
fun ActionAskDialog(question: String, onRun: () -> Unit, onDecline: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDecline,
        title = { Text(stringResource(R.string.settings_action_ask_title)) },
        text = { Text(question) },
        confirmButton = { TextButton(onClick = onRun) { Text(stringResource(R.string.settings_action_ask_run)) } },
        dismissButton = { TextButton(onClick = onDecline) { Text(stringResource(R.string.ui_decline)) } },
    )
}

/** Everything the "Hey Kiro" block of the settings shows and does. */
data class WakeSettingsUi(
    val enabled: Boolean,
    val mode: WakeMode,
    val whenLocked: Boolean,
    val threshold: WakeThreshold,
    val statusLine: String,
    val falseStarts: Int,
    val onEnabled: (Boolean) -> Unit,
    val onMode: (WakeMode) -> Unit,
    val onWhenLocked: (Boolean) -> Unit,
    val onThreshold: (WakeThreshold) -> Unit,
    val onOpenBatterySettings: () -> Unit,
    /** Why it is (not) listening, with the button that fixes it (0.7). Null: only [statusLine]. */
    val diagnosis: WakeDiagnosis? = null,
    val onFix: (WakeFix) -> Unit = {},
    val onTest: () -> Unit = {},
)

/** The "Assistent- und Kopfhörer-Taste" block (0.7): a short guide and the button to Android's assistant choice. */
data class AssistSettingsUi(val onOpenAssistantSettings: () -> Unit)

@Composable
private fun AssistSettings(a: AssistSettingsUi) {
    Text(stringResource(R.string.settings_assist_title))
    Text(
        stringResource(R.string.settings_assist_text),
        color = KiroColors.TextDim, style = MaterialTheme.typography.labelMedium,
    )
    SecondaryButton(onClick = a.onOpenAssistantSettings, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.settings_assist_button)) }
    KiroDivider()
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun WakeSettings(w: WakeSettingsUi) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("Hey Kiro")
            Text(
                stringResource(R.string.settings_wake_note),
                color = KiroColors.TextDim, style = MaterialTheme.typography.labelMedium,
            )
        }
        Switch(checked = w.enabled, onCheckedChange = w.onEnabled)
    }
    if (w.enabled) {
        val d = w.diagnosis
        val bad = d != null && d.why != WakeWhy.LISTENING && d.why != WakeWhy.CONVERSATION && d.why != WakeWhy.TESTING
        Text(d?.text ?: w.statusLine, color = if (bad) KiroColors.Warn else KiroColors.TextDim, style = MaterialTheme.typography.bodyMedium)
        if (d?.fix != null) SecondaryButton(onClick = { w.onFix(d.fix) }, modifier = Modifier.fillMaxWidth()) { Text(d.fix.label) }
        SecondaryButton(onClick = w.onTest, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.settings_wake_test)) }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            WakeMode.entries.forEach { m ->
                FilterChip(selected = w.mode == m, onClick = { w.onMode(m) }, label = { Text(m.label) })
            }
        }
        Text(
            stringResource(if (w.mode == WakeMode.CHARGING) R.string.settings_wake_charging else R.string.settings_wake_always),
            color = KiroColors.TextDim, style = MaterialTheme.typography.labelMedium,
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.settings_wake_locked_title))
                Text(
                    stringResource(R.string.settings_wake_locked_note),
                    color = KiroColors.TextDim, style = MaterialTheme.typography.labelMedium,
                )
            }
            Switch(checked = w.whenLocked, onCheckedChange = w.onWhenLocked)
        }
        Text(stringResource(R.string.settings_wake_threshold_title), style = MaterialTheme.typography.bodyMedium)
        Text(
            stringResource(R.string.settings_wake_threshold_note),
            color = KiroColors.TextDim, style = MaterialTheme.typography.labelMedium,
        )
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            WakeThreshold.entries.forEach { t ->
                FilterChip(selected = w.threshold == t, onClick = { w.onThreshold(t) }, label = { Text(t.label) })
            }
        }
        Text(stringResource(R.string.settings_wake_false_starts, w.falseStarts), color = KiroColors.TextDim, style = MaterialTheme.typography.labelMedium)
        Text(
            stringResource(R.string.settings_wake_reboot),
            color = KiroColors.TextDim, style = MaterialTheme.typography.labelMedium,
        )
        SecondaryButton(onClick = w.onOpenBatterySettings, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.settings_battery_open)) }
    }
    KiroDivider()
}

/**
 * 0.9.12 "App language": system default, English, Deutsch, Español - every name in its own language. The choice is stored by
 * [Lang.set]; Android 13+ recreates the activity itself (per-app language), below that we do it.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun LanguageSetting() {
    val context = LocalContext.current
    var chosen by remember { mutableStateOf(Lang.current) }
    Text(stringResource(R.string.language_title))
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        AppLanguage.entries.forEach { language ->
            FilterChip(
                selected = chosen == language,
                onClick = {
                    if (language == Lang.current) return@FilterChip
                    Lang.set(language)
                    chosen = language
                    if (!Lang.systemRecreates) context.findActivity()?.recreate()
                },
                label = {
                    Text(
                        stringResource(
                            when (language) {
                                AppLanguage.SYSTEM -> R.string.language_system
                                AppLanguage.ENGLISH -> R.string.language_name_en
                                AppLanguage.GERMAN -> R.string.language_name_de
                                AppLanguage.SPANISH -> R.string.language_name_es
                            },
                        ),
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                },
            )
        }
    }
    KiroDivider()
}

/** The "Servers" row of the settings (0.11). */
data class ServersEntry(val activeLabel: String, val count: Int, val onOpen: () -> Unit)

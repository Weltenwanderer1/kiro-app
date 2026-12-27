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
import androidx.compose.material.icons.filled.Add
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
    /** 0.13.1: the server's update check says a Hermes update is there; the icon runs the same flow as `/update`. */
    hermesUpdate: Boolean = false,
    onHermesUpdate: () -> Unit = {},
    /** 0.14.4: the server in use, named above the agent; a tap opens the server list (null with only one server). */
    serverLabel: String? = null,
    onServerTap: (() -> Unit)? = null,
) {
    var menu by remember { mutableStateOf(false) }
    // No background of its own: the host draws the glass bar behind it (ChatScreen, 0.8.1). Icons use TextSoft: 4.3:1 even over pure white.
    Row(Modifier.fillMaxWidth().statusBarsPadding().padding(start = 8.dp, end = 4.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        AgentSwitcher(selected, busy, unseen, onSelect, Modifier.weight(1f), serverLabel, onServerTap)
        // Left of the fixed buttons, so they keep their places; no space at all while there is nothing to update.
        if (hermesUpdate) {
            IconButton(onClick = onHermesUpdate) {
                Icon(painterResource(R.drawable.ic_hermes_update), contentDescription = stringResource(R.string.home_hermes_update), tint = KiroColors.Accent)
            }
        }
        LiveTalkButton(onLive)
        // 0.14.4: a new conversation in one tap (it sat behind the agent name and the overflow menu before).
        IconButton(onClick = onNewChat) {
            Icon(Icons.Default.Add, contentDescription = stringResource(R.string.home_menu_new_chat), tint = KiroColors.TextSoft)
        }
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

/** How much of the server's label the top bar shows; a long server name must never squeeze the agent out of the bar. */
private const val MAX_SERVER_LABEL = 22

/**
 * The server above, the agent below (0.14.4). Hint dot on the avatar: another agent is working or has a new answer (the list
 * says which). A dot after the name: the agent on screen is working itself. Touch target at least 48 dp; both lines shorten.
 * Without [serverLabel] the row looks as before: one line with a chevron and the same description for the screen reader.
 */
@Composable
internal fun AgentSwitcher(
    current: String,
    busy: Set<String>,
    unseen: Set<String>,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
    serverLabel: String? = null,
    onServerTap: (() -> Unit)? = null,
) {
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
    val serverLine = stringResource(R.string.home_server_above)
    Box(modifier, contentAlignment = Alignment.CenterStart) {
        Column(Modifier.heightIn(min = 48.dp).clip(RoundedCornerShape(50)), verticalArrangement = Arrangement.Center) {
            if (serverLabel != null) {
                val name = serverLabel
                val label = Modifier.widthIn(max = 200.dp).padding(start = 12.dp)
                val text = name.take(MAX_SERVER_LABEL)
                Text(
                    text, color = KiroColors.TextSoft, style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    // With more than one server the line also switches them (it replaced the chip that sat under the bar).
                    modifier = if (onServerTap != null) {
                        label.clickable(role = Role.Button, onClickLabel = serverLine) { onServerTap() }
                            .semantics { contentDescription = "$name, $serverLine" }
                    } else {
                        label
                    },
                )
            }
            // The whole line (server above, agent below) opens the agent list, as it did when there was only one line.
            Row(
                // 48 dp to hit is on the column around both lines (the server line is part of the same button).
                Modifier.heightIn(min = 48.dp)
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
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }, modifier = Modifier.widthIn(min = 232.dp)) {
            Contacts.all.forEach { a ->
                val isSelected = a.profile == current
                // Only a live status shows under the name; the role line stays out of the list (long server descriptions
                // filled the menu) and is kept for the screen reader only.
                val status = when {
                    a.profile in busy -> stringResource(R.string.home_agent_working_now)
                    a.profile in unseen && !isSelected -> stringResource(R.string.home_agent_new_answer)
                    else -> null
                }
                val itemDescription = stringResource(if (isSelected) R.string.home_agent_item_selected else R.string.home_agent_item, a.name, status ?: a.tagline)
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
                            if (status != null) Text(status, color = KiroColors.TextSoft, style = MaterialTheme.typography.labelMedium)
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

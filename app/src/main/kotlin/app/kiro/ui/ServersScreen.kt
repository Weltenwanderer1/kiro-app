package app.kiro.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.kiro.R
import app.kiro.data.ServerIds
import app.kiro.data.ServerInfo

/** What the servers screen can do (0.11); the container does it. */
data class ServersUi(
    val servers: List<ServerInfo>,
    val activeId: String,
    val onSwitch: (String) -> Unit,
    val onRename: (id: String, label: String) -> Unit,
    val onSignOut: (String) -> Unit,
    val onRemove: (String) -> Unit,
    val onPhoneActions: (id: String, on: Boolean) -> Unit,
    val onUpdates: (id: String, on: Boolean) -> Unit,
    val onAdd: () -> Unit,
    /** How many planned or unsent messages wait for a server (the confirmation of "Remove" says so). */
    val waitingFor: (String) -> Int,
)

/** The label shown in the settings row: the active server's name, and how many there are. */
fun ServersUi.summary(): String {
    val active = servers.firstOrNull { it.id == activeId } ?: servers.firstOrNull()
    return active?.label.orEmpty()
}

/** Servers: one card per server with make active, rename, sign out, remove and the two switches; and "Add server". */
@Composable
fun ServersScreen(ui: ServersUi, onBack: () -> Unit) {
    BackHandler(onBack = onBack)
    var renaming by remember { mutableStateOf<ServerInfo?>(null) }
    var removing by remember { mutableStateOf<ServerInfo?>(null) }
    var signingOut by remember { mutableStateOf<ServerInfo?>(null) }
    var warnActions by remember { mutableStateOf<ServerInfo?>(null) }
    Column(Modifier.fillMaxSize().background(KiroColors.Ground)) {
        Row(
            Modifier.fillMaxWidth().background(KiroColors.Ground).statusBarsPadding().hairlineBottom().padding(start = 4.dp, end = 8.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.ui_back), tint = KiroColors.TextDim) }
            Text(stringResource(R.string.servers_title), style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
        }
        Column(
            Modifier.weight(1f).verticalScroll(rememberScrollState()).navigationBarsPadding().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            ui.servers.forEach { s ->
                ServerCard(
                    s, active = s.id == ui.activeId,
                    onSwitch = { ui.onSwitch(s.id) }, onRename = { renaming = s }, onSignOut = { signingOut = s }, onRemove = { removing = s },
                    onPhoneActions = { on -> if (on) warnActions = s else ui.onPhoneActions(s.id, false) },
                    onUpdates = { on -> ui.onUpdates(s.id, on) },
                )
            }
            if (ui.servers.size < ServerIds.MAX) {
                SecondaryButton(onClick = ui.onAdd, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.servers_add)) }
            } else {
                Text(stringResource(R.string.servers_limit_reached), color = KiroColors.TextDim, style = MaterialTheme.typography.labelMedium)
            }
        }
    }
    renaming?.let { s ->
        var text by remember(s.id) { mutableStateOf(s.label) }
        AlertDialog(
            onDismissRequest = { renaming = null },
            title = { Text(stringResource(R.string.servers_rename)) },
            text = {
                OutlinedTextField(value = text, onValueChange = { text = it.take(40) }, label = { Text(stringResource(R.string.servers_rename_hint)) }, singleLine = true)
            },
            confirmButton = { TextButton(onClick = { ui.onRename(s.id, text); renaming = null }) { Text(stringResource(R.string.servers_save)) } },
            dismissButton = { TextButton(onClick = { renaming = null }) { Text(stringResource(R.string.servers_cancel)) } },
        )
    }
    removing?.let { s ->
        val waiting = remember(s.id) { ui.waitingFor(s.id) }
        AlertDialog(
            onDismissRequest = { removing = null },
            title = { Text(stringResource(R.string.servers_remove_title, s.label)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.servers_remove_body))
                    if (waiting > 0) Text(stringResource(R.string.servers_remove_waiting, waiting), color = KiroColors.Danger)
                }
            },
            confirmButton = { TextButton(onClick = { ui.onRemove(s.id); removing = null }) { Text(stringResource(R.string.servers_remove_confirm)) } },
            dismissButton = { TextButton(onClick = { removing = null }) { Text(stringResource(R.string.servers_cancel)) } },
        )
    }
    signingOut?.let { s ->
        AlertDialog(
            onDismissRequest = { signingOut = null },
            title = { Text(stringResource(R.string.servers_sign_out_title, s.label)) },
            text = { Text(stringResource(R.string.servers_sign_out_body)) },
            confirmButton = { TextButton(onClick = { ui.onSignOut(s.id); signingOut = null }) { Text(stringResource(R.string.servers_sign_out)) } },
            dismissButton = { TextButton(onClick = { signingOut = null }) { Text(stringResource(R.string.servers_cancel)) } },
        )
    }
    warnActions?.let { s ->
        AlertDialog(
            onDismissRequest = { warnActions = null },
            title = { Text(stringResource(R.string.servers_phone_actions)) },
            text = { Text(stringResource(R.string.servers_phone_actions_warning)) },
            confirmButton = { TextButton(onClick = { ui.onPhoneActions(s.id, true); warnActions = null }) { Text(stringResource(R.string.servers_phone_actions)) } },
            dismissButton = { TextButton(onClick = { warnActions = null }) { Text(stringResource(R.string.servers_cancel)) } },
        )
    }
}

@Composable
private fun ServerCard(
    s: ServerInfo,
    active: Boolean,
    onSwitch: () -> Unit,
    onRename: () -> Unit,
    onSignOut: () -> Unit,
    onRemove: () -> Unit,
    onPhoneActions: (Boolean) -> Unit,
    onUpdates: (Boolean) -> Unit,
) {
    Column(
        Modifier.fillMaxWidth().background(KiroColors.Surface, androidx.compose.foundation.shape.RoundedCornerShape(12.dp)).padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(s.label, style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
            if (active) Text(stringResource(R.string.servers_active), color = KiroColors.Accent, style = MaterialTheme.typography.labelMedium)
        }
        Text(s.url, color = KiroColors.TextDim, style = MaterialTheme.typography.labelMedium)
        Text(
            if (s.signedIn) s.username.ifBlank { "–" } else stringResource(R.string.servers_signed_out),
            color = if (s.signedIn) KiroColors.TextDim else KiroColors.Danger, style = MaterialTheme.typography.labelMedium,
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.servers_phone_actions), modifier = Modifier.weight(1f))
            Switch(checked = s.phoneActions, onCheckedChange = onPhoneActions)
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.servers_updates))
                Text(stringResource(R.string.servers_updates_note), color = KiroColors.TextDim, style = MaterialTheme.typography.labelMedium)
            }
            Switch(checked = s.updates, onCheckedChange = onUpdates)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            if (!active) TextButton(onClick = onSwitch) { Text(stringResource(if (s.signedIn) R.string.servers_make_active else R.string.servers_sign_in)) }
            TextButton(onClick = onRename) { Text(stringResource(R.string.servers_rename)) }
            if (s.signedIn) TextButton(onClick = onSignOut) { Text(stringResource(R.string.servers_sign_out)) }
            TextButton(onClick = onRemove) { Text(stringResource(R.string.servers_remove), color = KiroColors.Danger) }
        }
    }
}

/**
 * The quick switch (0.11): the active server's name at the top of the home screen, only while there are several servers. A tap lists
 * them; picking one closes this connection, opens the other and shows its last conversation.
 */
@Composable
fun ServerSwitcher(servers: List<ServerInfo>, activeId: String, onSwitch: (String) -> Unit, modifier: Modifier = Modifier) {
    if (servers.size < 2) return
    var open by remember { mutableStateOf(false) }
    val active = servers.firstOrNull { it.id == activeId } ?: return
    val said = stringResource(R.string.servers_switcher_label, active.label)
    Box(modifier) {
        TextButton(onClick = { open = true }, modifier = Modifier.semantics { contentDescription = said }) {
            Text(active.label, color = KiroColors.TextSoft, style = MaterialTheme.typography.labelLarge, maxLines = 1)
            Icon(Icons.Default.ArrowDropDown, contentDescription = null, tint = KiroColors.TextSoft)
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            servers.forEach { s ->
                val switchTo = stringResource(R.string.servers_switch_to, s.label)
                DropdownMenuItem(
                    text = { Text(s.label) },
                    trailingIcon = { if (s.id == activeId) Icon(Icons.Default.Check, contentDescription = stringResource(R.string.servers_active)) },
                    modifier = Modifier.semantics { contentDescription = switchTo },
                    onClick = { open = false; if (s.id != activeId) onSwitch(s.id) },
                )
            }
        }
    }
}

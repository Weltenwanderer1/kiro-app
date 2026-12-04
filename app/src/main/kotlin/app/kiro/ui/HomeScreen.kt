package app.kiro.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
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
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.kiro.Contact
import app.kiro.Contacts
import app.kiro.protocol.ConnectionState
import app.kiro.protocol.SessionRow
import kotlinx.coroutines.delay
import androidx.compose.ui.platform.LocalContext
import app.kiro.net.Tailscale

/** Top area: the three contacts as tabs with a "busy" dot, overflow menu, and the connection banner. */
@Composable
fun ContactBar(
    selected: String,
    busy: Set<String>,
    onSelect: (String) -> Unit,
    onHistory: () -> Unit,
    onNewChat: () -> Unit,
    onReload: () -> Unit,
    onSettings: () -> Unit,
) {
    var menu by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().background(KiroColors.Surface).statusBarsPadding().padding(start = 8.dp, end = 4.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Contacts.all.forEach { c -> ContactTab(c, c.profile == selected, c.profile in busy) { onSelect(c.profile) } }
        }
        Box {
            IconButton(onClick = { menu = true }) { Icon(Icons.Default.MoreVert, contentDescription = "Menü", tint = KiroColors.TextDim) }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                DropdownMenuItem(text = { Text("Neues Gespräch") }, onClick = { menu = false; onNewChat() })
                DropdownMenuItem(text = { Text("Verlauf") }, onClick = { menu = false; onHistory() })
                DropdownMenuItem(text = { Text("Neu laden") }, onClick = { menu = false; onReload() })
                DropdownMenuItem(text = { Text("Einstellungen") }, onClick = { menu = false; onSettings() })
            }
        }
    }
}

@Composable
private fun ContactTab(c: Contact, selected: Boolean, busy: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.background(if (selected) c.color.copy(alpha = 0.2f) else KiroColors.Ground.copy(alpha = 0f), RoundedCornerShape(20.dp))
            .border(1.dp, if (selected) c.color else KiroColors.Outline, RoundedCornerShape(20.dp))
            .clickable(onClick = onClick).padding(horizontal = 12.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(8.dp).background(if (busy) c.color else KiroColors.Outline, CircleShape))
        Spacer(Modifier.width(7.dp))
        Text(c.name, color = if (selected) KiroColors.Text else KiroColors.TextDim, style = MaterialTheme.typography.labelLarge, maxLines = 1)
    }
}

@Composable
fun ConnectionBanner(state: ConnectionState, onRetry: () -> Unit) {
    when (state) {
        is ConnectionState.Connected, ConnectionState.Idle -> Unit
        is ConnectionState.Connecting -> Banner("Verbinde …", null, KiroColors.SurfaceHigh, onRetry)
        is ConnectionState.Waiting -> {
            val left by produceState(state.retryInMs / 1000, state) {
                var ms = state.retryInMs
                while (ms > 0) { value = (ms + 999) / 1000; delay(500); ms -= 500 }
                value = 0
            }
            if (state.vpnRequired) {
                val context = LocalContext.current
                Banner("Tailscale ist aus – ohne VPN verbindet sich Kiro nicht", "Tailscale", Color3) { Tailscale.open(context) }
            } else {
                Banner("Keine Verbindung – ${state.reason}. Neuer Versuch in $left s", "Jetzt", Color3, onRetry)
            }
        }
        is ConnectionState.AuthRequired -> Banner("Anmeldung abgelaufen", null, Color3, onRetry)
    }
}

private val Color3 = androidx.compose.ui.graphics.Color(0xFF4A2A1A)

@Composable
private fun Banner(text: String, action: String?, bg: androidx.compose.ui.graphics.Color, onAction: () -> Unit) {
    Row(Modifier.fillMaxWidth().background(bg).padding(horizontal = 14.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(text, style = MaterialTheme.typography.labelMedium, color = KiroColors.OnUser, modifier = Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis)
        if (action != null) TextButton(onClick = onAction) { Text(action) }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SessionsSheet(
    contact: Contact,
    rows: List<SessionRow>,
    currentId: String?,
    onRefresh: () -> Unit,
    onOpen: (String) -> Unit,
    onNew: () -> Unit,
    onDismiss: () -> Unit,
) {
    LaunchedEffect(contact.profile) { onRefresh() }
    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = KiroColors.Surface) {
        Column(Modifier.padding(horizontal = 16.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("Verlauf – ${contact.name}", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                Button(onClick = onNew) { Text("Neu") }
            }
            Spacer(Modifier.size(8.dp))
            if (rows.isEmpty()) {
                Text("Noch keine Gespräche.", color = KiroColors.TextDim, modifier = Modifier.padding(vertical = 24.dp))
            } else {
                LazyColumn(Modifier.padding(bottom = 24.dp)) {
                    items(rows, key = { it.id }) { r ->
                        Column(Modifier.fillMaxWidth().clickable { onOpen(r.id) }.padding(vertical = 10.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(r.displayTitle, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f), color = if (r.id == currentId) contact.color else KiroColors.Text, style = MaterialTheme.typography.bodyLarge)
                                Text(Format.whenShort(r.sortKey), color = KiroColors.TextDim, style = MaterialTheme.typography.labelMedium)
                            }
                            (r.lastReply ?: r.preview)?.takeIf { it.isNotBlank() }?.let {
                                Text(it, maxLines = 1, overflow = TextOverflow.Ellipsis, color = KiroColors.TextDim, style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                        HorizontalDivider(color = KiroColors.Outline)
                    }
                }
            }
        }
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
) {
    var confirm by remember { mutableStateOf(false) }
    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = KiroColors.Surface) {
        Column(Modifier.padding(horizontal = 20.dp).padding(bottom = 28.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Einstellungen", style = MaterialTheme.typography.titleMedium)
            InfoRow("Server", serverUrl)
            InfoRow("Benutzer", username.ifBlank { "–" })
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("App-Sperre")
                    Text(
                        if (lockAvailable) "Fingerabdruck, Gesicht oder Geräte-PIN beim Öffnen" else "Am Handy ist keine Bildschirmsperre eingerichtet",
                        color = KiroColors.TextDim, style = MaterialTheme.typography.labelMedium,
                    )
                }
                Switch(checked = lockEnabled && lockAvailable, onCheckedChange = onLockChange, enabled = lockAvailable)
            }
            InfoRow("Version", version)
            OutlinedButton(onClick = { confirm = true }, modifier = Modifier.fillMaxWidth()) { Text("Abmelden") }
        }
    }
    if (confirm) {
        AlertDialog(
            onDismissRequest = { confirm = false },
            title = { Text("Abmelden?") },
            text = { Text("Danach musst du dich mit Benutzername und Passwort neu anmelden.") },
            confirmButton = { TextButton(onClick = { confirm = false; onLogout() }) { Text("Abmelden") } },
            dismissButton = { TextButton(onClick = { confirm = false }) { Text("Abbrechen") } },
        )
    }
}

@Composable
private fun InfoRow(label: String, value: String) {
    Row {
        Text(label, color = KiroColors.TextDim, modifier = Modifier.width(88.dp))
        Text(value, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}

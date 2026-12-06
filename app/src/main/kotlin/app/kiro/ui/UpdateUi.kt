package app.kiro.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import app.kiro.update.UpdateInfo
import app.kiro.update.UpdateState
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** What the "Updates" block of the settings (and the dialog) show and do. */
data class UpdateUi(
    val installed: String,
    val state: UpdateState,
    val lastCheckAtMs: Long?,
    val onCheck: () -> Unit,
    val onInstall: () -> Unit,
    val onCancel: () -> Unit,
)

object UpdateText {
    fun line(s: UpdateState, lastCheckAtMs: Long?, zone: ZoneId = ZoneId.systemDefault()): String = when (s) {
        UpdateState.Idle -> lastCheckAtMs?.let { "Zuletzt geprüft: " + stamp(it, zone) } ?: "Noch nicht geprüft"
        UpdateState.Checking -> "Suche nach Updates …"
        UpdateState.UpToDate -> "Kiro ist aktuell" + (lastCheckAtMs?.let { " (geprüft " + stamp(it, zone) + ")" } ?: "")
        is UpdateState.Available -> "Neue Version ${s.info.versionName}"
        is UpdateState.Downloading -> "Lade ${s.info.versionName} … " + progress(s.bytes, s.info.size)
        is UpdateState.Verifying -> "Prüfe die Datei …"
        is UpdateState.Ready -> "Version ${s.info.versionName} ist geladen und geprüft"
        is UpdateState.Failed -> s.message
    }

    fun progress(bytes: Long, total: Long): String =
        if (total <= 0) Format.fileSize(bytes) else "${Format.fileSize(bytes)} von ${Format.fileSize(total)}"

    private fun stamp(ms: Long, zone: ZoneId): String =
        DateTimeFormatter.ofPattern("d. MMM HH:mm", Locale.GERMAN).format(Instant.ofEpochMilli(ms).atZone(zone))
}

@Composable
fun UpdateSettings(u: UpdateUi) {
    HorizontalDivider(color = KiroColors.Outline)
    Text("Updates")
    Text(
        "Kiro sucht beim Öffnen höchstens alle 6 Stunden nach einer neuen Version auf deinem Server. Geladen und installiert wird nur, wenn du tippst.",
        color = KiroColors.TextDim, style = MaterialTheme.typography.labelMedium,
    )
    Text(UpdateText.line(u.state, u.lastCheckAtMs), color = if (u.state is UpdateState.Failed) KiroColors.Danger else KiroColors.TextDim, style = MaterialTheme.typography.bodyMedium)
    when (val s = u.state) {
        is UpdateState.Downloading -> {
            LinearProgressIndicator(progress = { if (s.info.size > 0) (s.bytes.toFloat() / s.info.size).coerceIn(0f, 1f) else 0f }, modifier = Modifier.fillMaxWidth())
            OutlinedButton(onClick = u.onCancel, modifier = Modifier.fillMaxWidth()) { Text("Abbrechen") }
        }
        is UpdateState.Verifying -> LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        is UpdateState.Available -> {
            if (s.info.notes.isNotBlank()) Text(s.info.notes, style = MaterialTheme.typography.bodyMedium)
            Button(onClick = u.onInstall, modifier = Modifier.fillMaxWidth()) { Text("Laden & installieren") }
        }
        is UpdateState.Ready -> Button(onClick = u.onInstall, modifier = Modifier.fillMaxWidth()) { Text("Jetzt installieren") }
        is UpdateState.Failed -> {
            if (s.info != null) Button(onClick = u.onInstall, modifier = Modifier.fillMaxWidth()) { Text("Nochmal laden & installieren") }
            OutlinedButton(onClick = u.onCheck, modifier = Modifier.fillMaxWidth()) { Text("Nach Updates suchen") }
        }
        UpdateState.Checking -> Unit
        else -> OutlinedButton(onClick = u.onCheck, modifier = Modifier.fillMaxWidth()) { Text("Nach Updates suchen") }
    }
    HorizontalDivider(color = KiroColors.Outline)
}

/** The hint that shows up when the app opened and found a newer version. "Später" only hides it; the settings keep the button. */
@Composable
fun UpdateDialog(info: UpdateInfo, installed: String, onInstall: () -> Unit, onLater: () -> Unit) {
    AlertDialog(
        onDismissRequest = onLater,
        title = { Text("Neue Version ${info.versionName}") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Installiert ist $installed. Größe: ${Format.fileSize(info.size)}.", color = KiroColors.TextDim, style = MaterialTheme.typography.bodyMedium)
                if (info.notes.isNotBlank()) Text(info.notes)
                Text("Kiro prüft die Datei (Größe, Prüfsumme, Signatur), bevor Android dich zur Installation fragt.", color = KiroColors.TextDim, style = MaterialTheme.typography.labelMedium)
            }
        },
        confirmButton = { TextButton(onClick = onInstall) { Text("Laden & installieren") } },
        dismissButton = { TextButton(onClick = onLater) { Text("Später") } },
    )
}

/** While the file comes down (started from the hint): progress and a way out. The settings show the same state. */
@Composable
fun UpdateProgressDialog(state: UpdateState, onCancel: () -> Unit) {
    val (info, bytes) = when (state) {
        is UpdateState.Downloading -> state.info to state.bytes
        is UpdateState.Verifying -> state.info to state.info.size
        else -> return
    }
    AlertDialog(
        onDismissRequest = {},
        title = { Text("Version ${info.versionName} wird geladen") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                LinearProgressIndicator(progress = { if (info.size > 0) (bytes.toFloat() / info.size).coerceIn(0f, 1f) else 0f }, modifier = Modifier.fillMaxWidth())
                Text(UpdateText.line(state, null), color = KiroColors.TextDim, style = MaterialTheme.typography.bodyMedium)
            }
        },
        confirmButton = { if (state is UpdateState.Downloading) TextButton(onClick = onCancel) { Text("Abbrechen") } },
    )
}

package app.kiro.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import app.kiro.voice.local.ModelState
import app.kiro.voice.local.SpeechMode
import app.kiro.voice.local.SpeechModel
import app.kiro.voice.local.SpeechModels
import app.kiro.voice.local.UtteranceEndpointer

/** Everything the "Spracherkennung" block of the settings shows and does (0.9). */
data class SpeechSettingsUi(
    val mode: SpeechMode,
    val modelId: String,
    val silenceMs: Int,
    val states: Map<String, ModelState>,
    /** The last spoken turns' timings and recognizer costs, newest last. */
    val latencyLines: List<String>,
    val onMode: (SpeechMode) -> Unit,
    val onModel: (SpeechModel) -> Unit,
    val onSilence: (Int) -> Unit,
    val onDownload: (SpeechModel) -> Unit,
    val onCancel: () -> Unit,
    val onDelete: (SpeechModel) -> Unit,
    val onClearLatency: () -> Unit,
)

@Composable
fun SpeechSettings(s: SpeechSettingsUi) {
    var askDownload by remember { mutableStateOf<SpeechModel?>(null) }
    var askDelete by remember { mutableStateOf<SpeechModel?>(null) }
    val chosen = SpeechModels.byId(s.modelId) ?: SpeechModels.default
    val chosenReady = s.states[chosen.id] == ModelState.Ready

    Text("Spracherkennung im Live-Chat")
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        SpeechMode.entries.forEach { m ->
            FilterChip(selected = s.mode == m, onClick = { s.onMode(m) }, label = { Text(m.label) })
        }
    }
    Text(
        when (s.mode) {
            SpeechMode.LOCAL ->
                if (chosenReady) "Das Modell „${chosen.label}“ erkennt dein Deutsch auf dem Handy. Nichts davon geht ins Netz."
                else "Noch kein Modell geladen – bis dahin benutzt der Live-Chat die Android-Erkennung wie bisher."
            SpeechMode.ANDROID -> "Die Erkennung von Android (Samsung/Google), wie vor 0.9."
            SpeechMode.SERVER -> "Die Aufnahme einer Äußerung geht an deinen Server und wird dort erkannt."
        },
        color = KiroColors.TextDim, style = MaterialTheme.typography.labelMedium,
    )

    Text("Modelle auf dem Handy", style = MaterialTheme.typography.bodyMedium)
    SpeechModels.all.forEach { m ->
        ModelRow(m, s.states[m.id] ?: ModelState.Missing, selected = m.id == chosen.id, s = s, onAskDownload = { askDownload = m }, onAskDelete = { askDelete = m })
    }

    Text("Pause bis zum Senden", style = MaterialTheme.typography.bodyMedium)
    Text(
        "So lange darfst du schweigen, bevor Kiro deinen Satz abschickt. Kürzer heißt schnellere Antwort, aber bei Denkpausen wirst du leichter unterbrochen.",
        color = KiroColors.TextDim, style = MaterialTheme.typography.labelMedium,
    )
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        UtteranceEndpointer.SILENCE_CHOICES.forEach { ms ->
            FilterChip(selected = s.silenceMs == ms, onClick = { s.onSilence(ms) }, label = { Text("%.1f s".format(java.util.Locale.GERMANY, ms / 1000.0)) })
        }
    }

    Text("Antwortzeiten (letzte Runden)", style = MaterialTheme.typography.bodyMedium)
    if (s.latencyLines.isEmpty()) {
        Text("Noch nichts gemessen. Sprich im Live-Chat, dann steht hier, wo die Zeit hingeht.", color = KiroColors.TextDim, style = MaterialTheme.typography.labelMedium)
    } else {
        s.latencyLines.takeLast(6).forEach { Text(it, color = KiroColors.TextDim, style = MaterialTheme.typography.labelSmall) }
        TextButton(onClick = s.onClearLatency) { Text("Liste leeren") }
    }
    KiroDivider()

    askDownload?.let { m ->
        AlertDialog(
            onDismissRequest = { askDownload = null },
            title = { Text("${m.label} laden?") },
            text = {
                Text(
                    "Das Modell ist ${SpeechModels.sizeText(m.totalBytes)} groß und wird einmal über eine verschlüsselte Verbindung (HTTPS) von Hugging Face geladen, " +
                        "per Prüfsumme (SHA-256) kontrolliert und auf dem Handy gespeichert. Danach erkennt die App Sprache ohne Internet. " +
                        "Am besten im WLAN. Lizenz: ${m.license}.",
                )
            },
            confirmButton = { TextButton(onClick = { askDownload = null; s.onDownload(m) }) { Text("Jetzt laden") } },
            dismissButton = { TextButton(onClick = { askDownload = null }) { Text("Abbrechen") } },
        )
    }
    askDelete?.let { m ->
        AlertDialog(
            onDismissRequest = { askDelete = null },
            title = { Text("${m.label} löschen?") },
            text = { Text("Das Modell wird vom Handy gelöscht. Du kannst es später wieder laden. Bis dahin nutzt der Live-Chat die Android-Erkennung.") },
            confirmButton = { TextButton(onClick = { askDelete = null; s.onDelete(m) }) { Text("Löschen") } },
            dismissButton = { TextButton(onClick = { askDelete = null }) { Text("Abbrechen") } },
        )
    }
}

@Composable
private fun ModelRow(m: SpeechModel, state: ModelState, selected: Boolean, s: SpeechSettingsUi, onAskDownload: () -> Unit, onAskDelete: () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text("${m.label} · ${SpeechModels.sizeText(m.totalBytes)}")
        Text(m.note, color = KiroColors.TextDim, style = MaterialTheme.typography.labelMedium)
        when (state) {
            ModelState.Missing -> SecondaryButton(onClick = onAskDownload, modifier = Modifier.fillMaxWidth()) { Text("Laden (${SpeechModels.sizeText(m.totalBytes)})") }
            is ModelState.Downloading -> {
                LinearProgressIndicator(progress = { state.percent / 100f }, modifier = Modifier.fillMaxWidth())
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "${state.percent} % · ${SpeechModels.sizeText(state.done)} von ${SpeechModels.sizeText(state.total)}",
                        color = KiroColors.TextDim, style = MaterialTheme.typography.labelMedium, modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = s.onCancel) { Text("Abbrechen") }
                }
            }
            ModelState.Ready -> Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(selected = selected, onClick = { s.onModel(m) }, label = { Text(if (selected) "In Benutzung" else "Benutzen") })
                Text("Geladen", color = KiroColors.TextDim, style = MaterialTheme.typography.labelMedium, modifier = Modifier.weight(1f))
                TextButton(onClick = onAskDelete) { Text("Löschen") }
            }
            is ModelState.Failed -> {
                Text(state.message, color = KiroColors.Warn, style = MaterialTheme.typography.labelMedium)
                Row {
                    TextButton(onClick = onAskDownload) { Text("Erneut versuchen") }
                    TextButton(onClick = onAskDelete) { Text("Reste löschen") }
                }
            }
        }
    }
}

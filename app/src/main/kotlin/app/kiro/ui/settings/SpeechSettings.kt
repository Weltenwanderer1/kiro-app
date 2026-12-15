package app.kiro.ui.settings

import app.kiro.ui.KiroColors
import app.kiro.ui.KiroDivider
import app.kiro.ui.PrimaryButton
import app.kiro.ui.SecondaryButton
import app.kiro.ui.ModelSheetContent
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.kiro.R
import app.kiro.i18n.Lang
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
    /** "Laden" / "Erneut versuchen": starts at once, no question. */
    val onDownload: (SpeechModel) -> Unit,
    /** The settings are open with local recognition wanted and the chosen model missing: the app decides (it starts the download unless the user stopped it before). */
    val onModelMissing: (SpeechModel) -> Unit = {},
    val onCancel: () -> Unit,
    val onDelete: (SpeechModel) -> Unit,
    val onClearLatency: () -> Unit,
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SpeechSettings(s: SpeechSettingsUi) {
    var askDelete by remember { mutableStateOf<SpeechModel?>(null) }
    val chosen = SpeechModels.byId(s.modelId) ?: SpeechModels.default
    val chosenState = s.states[chosen.id] ?: ModelState.Missing
    val chosenReady = chosenState == ModelState.Ready
    // Local recognition is the default: when its model is missing the download starts by itself (no question), the Android recognizer carries on meanwhile.
    LaunchedEffect(s.mode, chosen.id, chosenState) { if (s.mode == SpeechMode.LOCAL && chosenState == ModelState.Missing) s.onModelMissing(chosen) }

    Text(stringResource(R.string.ui_speech_title))
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        SpeechMode.entries.forEach { m ->
            FilterChip(selected = s.mode == m, onClick = { s.onMode(m) }, label = { Text(m.label) })
        }
    }
    Text(
        when (s.mode) {
            SpeechMode.LOCAL ->
                when {
                    chosenReady -> stringResource(R.string.ui_speech_local_ready, chosen.label)
                    chosenState is ModelState.Downloading -> stringResource(R.string.ui_speech_local_downloading, chosenState.percent)
                    else -> stringResource(R.string.ui_speech_local_missing)
                }
            SpeechMode.ANDROID -> stringResource(R.string.ui_speech_android)
            SpeechMode.SERVER -> stringResource(R.string.ui_speech_server)
        },
        color = KiroColors.TextDim, style = MaterialTheme.typography.labelMedium,
    )

    Text(stringResource(R.string.ui_speech_models), style = MaterialTheme.typography.bodyMedium)
    SpeechModels.all.forEach { m ->
        ModelRow(m, s.states[m.id] ?: ModelState.Missing, selected = m.id == chosen.id, s = s, onAskDelete = { askDelete = m })
    }

    Text(stringResource(R.string.ui_speech_pause_title), style = MaterialTheme.typography.bodyMedium)
    Text(
        stringResource(R.string.ui_speech_pause_note),
        color = KiroColors.TextDim, style = MaterialTheme.typography.labelMedium,
    )
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        UtteranceEndpointer.SILENCE_CHOICES.forEach { ms ->
            FilterChip(selected = s.silenceMs == ms, onClick = { s.onSilence(ms) }, label = { Text("%.1f s".format(Lang.locale(), ms / 1000.0)) })
        }
    }

    Text(stringResource(R.string.ui_speech_latency_title), style = MaterialTheme.typography.bodyMedium)
    if (s.latencyLines.isEmpty()) {
        Text(stringResource(R.string.ui_speech_latency_empty), color = KiroColors.TextDim, style = MaterialTheme.typography.labelMedium)
    } else {
        s.latencyLines.takeLast(6).forEach { Text(it, color = KiroColors.TextDim, style = MaterialTheme.typography.labelSmall) }
        TextButton(onClick = s.onClearLatency) { Text(stringResource(R.string.ui_speech_latency_clear)) }
    }

    askDelete?.let { m ->
        AlertDialog(
            onDismissRequest = { askDelete = null },
            title = { Text(stringResource(R.string.ui_speech_delete_title, m.label)) },
            text = { Text(stringResource(R.string.ui_speech_delete_text)) },
            confirmButton = { TextButton(onClick = { askDelete = null; s.onDelete(m) }) { Text(stringResource(R.string.ui_delete)) } },
            dismissButton = { TextButton(onClick = { askDelete = null }) { Text(stringResource(R.string.ui_cancel)) } },
        )
    }
}

@Composable
private fun ModelRow(m: SpeechModel, state: ModelState, selected: Boolean, s: SpeechSettingsUi, onAskDelete: () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text("${m.label} · ${SpeechModels.sizeText(m.totalBytes)}")
        Text(m.note, color = KiroColors.TextDim, style = MaterialTheme.typography.labelMedium)
        when (state) {
            ModelState.Missing -> SecondaryButton(onClick = { s.onDownload(m) }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.ui_speech_download)) }
            is ModelState.Downloading -> {
                LinearProgressIndicator(progress = { state.percent / 100f }, modifier = Modifier.fillMaxWidth())
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        stringResource(R.string.ui_speech_progress, state.percent, SpeechModels.sizeText(state.done), SpeechModels.sizeText(state.total)),
                        color = KiroColors.TextDim, style = MaterialTheme.typography.labelMedium, modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = s.onCancel) { Text(stringResource(R.string.ui_cancel)) }
                }
            }
            ModelState.Ready -> Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(selected = selected, onClick = { s.onModel(m) }, label = { Text(stringResource(if (selected) R.string.ui_speech_in_use else R.string.ui_speech_use)) })
                Text(stringResource(R.string.ui_speech_loaded), color = KiroColors.TextDim, style = MaterialTheme.typography.labelMedium, modifier = Modifier.weight(1f))
                TextButton(onClick = onAskDelete) { Text(stringResource(R.string.ui_delete)) }
            }
            is ModelState.Failed -> {
                Text(state.message, color = KiroColors.Warn, style = MaterialTheme.typography.labelMedium)
                Row {
                    TextButton(onClick = { s.onDownload(m) }) { Text(stringResource(R.string.ui_retry)) }
                    TextButton(onClick = onAskDelete) { Text(stringResource(R.string.ui_speech_delete_rest)) }
                }
            }
        }
    }
}

package app.kiro.ui.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.kiro.Contact
import app.kiro.R
import app.kiro.protocol.EdgeVoices
import app.kiro.protocol.TtsConfig
import app.kiro.protocol.TtsSetting
import app.kiro.protocol.VoiceChoice
import app.kiro.protocol.VoiceController
import app.kiro.ui.Avatar
import app.kiro.ui.KiroColors
import app.kiro.ui.KiroDivider
import app.kiro.ui.SecondaryButton

/**
 * What the "Voice" group of "Speech & live mode" needs (0.14): the agents (the same list as the Models page), the controller that
 * holds the state, the app's language code (`de`) to narrow the Edge list, and the fixed sample sentence of the "Listen" button.
 */
class VoiceChoiceUi(
    val agents: List<Contact>,
    val controller: VoiceController,
    val languageCode: String,
    val sampleText: String,
)

/** The provider as the row names it: Edge and ElevenLabs by their names, any other by the id the server reports. */
@Composable
private fun providerName(provider: String): String = when (provider) {
    TtsConfig.EDGE -> stringResource(R.string.st_tts_provider_edge)
    TtsConfig.ELEVENLABS -> stringResource(R.string.st_tts_provider_elevenlabs)
    else -> provider
}

/** "Jonas · Edge": a friendly voice name (Edge short names are shortened), and the provider. */
@Composable
private fun voiceLine(tts: TtsSetting): String {
    val voice = when {
        tts.voice.isBlank() -> stringResource(R.string.st_tts_default_voice)
        tts.provider == TtsConfig.EDGE -> EdgeVoices.plainName(tts.voice)
        else -> tts.voice
    }
    return stringResource(R.string.st_tts_row, voice, providerName(tts.provider))
}

/** The group "Voice": one row per agent, a note under it, the result of the last change with its "Listen" button. */
@Composable
fun VoiceChoiceSettings(ui: VoiceChoiceUi) {
    val s by ui.controller.state.collectAsState()
    SettingsGroupLabel(stringResource(R.string.st_tts_title))
    s.outcome?.let { o -> VoiceOutcome(o, ui, s.listening, s.listenFailed) }
    if (s.loading && s.rows.all { it.tts == null && it.problem == null }) {
        CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp, color = KiroColors.Accent)
    }
    ui.agents.forEach { agent ->
        val row = s.rows.firstOrNull { it.profile == agent.profile }
        val tts = row?.tts
        Row(
            Modifier.fillMaxWidth().heightIn(min = 56.dp).clickable(role = Role.Button) {
                when {
                    tts != null && tts.editable -> ui.controller.openPicker(agent.profile)
                    tts == null && row?.problem != null -> ui.controller.load(ui.agents.map { it.profile })
                }
            },
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Avatar(agent.initial, agent.color, size = 36.dp)
            Column(Modifier.weight(1f).padding(vertical = 8.dp)) {
                Text(agent.name, color = KiroColors.Text, style = MaterialTheme.typography.bodyLarge)
                when {
                    tts != null -> {
                        Text(voiceLine(tts), color = KiroColors.TextSoft, style = MaterialTheme.typography.labelMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        if (!tts.editable) Text(stringResource(R.string.st_tts_desktop_only, providerName(tts.provider)), color = KiroColors.TextDim, style = MaterialTheme.typography.labelMedium)
                    }
                    row?.problem != null -> Text(adminProblemText(row.problem!!), color = KiroColors.Danger, style = MaterialTheme.typography.labelMedium)
                    else -> Text(stringResource(R.string.model_loading), color = KiroColors.TextDim, style = MaterialTheme.typography.labelMedium)
                }
            }
        }
        KiroDivider()
    }
    SettingNote(stringResource(R.string.st_tts_note))
    s.picker?.let { p -> VoicePickerSheet(ui, p, s.rows.firstOrNull { it.profile == p.profile }?.tts, s.allLanguages, s.working) }
}

@Composable
private fun VoiceOutcome(o: VoiceController.Outcome, ui: VoiceChoiceUi, listening: String?, listenFailed: Boolean) {
    val agent = ui.agents.firstOrNull { it.profile == o.profile }?.name ?: o.profile
    when (o) {
        is VoiceController.Outcome.Saved -> {
            val shown = o.stored?.takeIf { it.isNotBlank() } ?: o.voice
            val name = if (shown.contains('-')) EdgeVoices.plainName(shown) else shown
            Text(
                stringResource(if (o.changed) R.string.st_tts_saved else R.string.st_tts_unchanged, agent, name),
                color = KiroColors.Ok, style = MaterialTheme.typography.bodyMedium,
            )
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                SecondaryButton(onClick = { ui.controller.listen(o.profile, ui.sampleText) }, enabled = listening == null) {
                    Text(stringResource(if (listening == o.profile) R.string.st_tts_listening else R.string.st_tts_listen))
                }
                if (listenFailed && listening == null) Text(stringResource(R.string.st_tts_listen_failed), color = KiroColors.Danger, style = MaterialTheme.typography.labelMedium)
            }
        }
        is VoiceController.Outcome.Failed -> Text(adminProblemText(o.problem), color = KiroColors.Danger, style = MaterialTheme.typography.bodyMedium)
        is VoiceController.Outcome.Managed -> Text(stringResource(R.string.st_tts_managed), color = KiroColors.Warn, style = MaterialTheme.typography.bodyMedium)
        is VoiceController.Outcome.Locked -> Text(stringResource(R.string.st_locked), color = KiroColors.Warn, style = MaterialTheme.typography.bodyMedium)
    }
}

/** The picker of one agent: search, the "All languages" switch (Edge), the voices with the current one marked and first. A tap writes. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun VoicePickerSheet(ui: VoiceChoiceUi, picker: VoiceController.Picker, current: TtsSetting?, allLanguages: Boolean, working: Boolean) {
    val agent = ui.agents.firstOrNull { it.profile == picker.profile }?.name ?: picker.profile
    var query by remember { mutableStateOf("") }
    val isEdge = picker.provider == TtsConfig.EDGE
    val currentVoice = current?.voice.orEmpty()
    val list = picker.voices
    val shown = remember(list, currentVoice, allLanguages, query, isEdge, ui.languageCode) {
        if (list == null) emptyList() else EdgeVoices.shown(list, currentVoice, if (isEdge) ui.languageCode else "", allLanguages || !isEdge).filter { it.matches(query) }
    }
    ModalBottomSheet(
        onDismissRequest = ui.controller::closePicker,
        containerColor = KiroColors.Ground,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        Column(Modifier.padding(horizontal = 16.dp)) {
            Row(Modifier.fillMaxWidth().padding(bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.st_tts_picker_title, agent), color = KiroColors.Text, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                if (picker.loading || working) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = KiroColors.Accent)
            }
            SettingNote(stringResource(R.string.st_tts_note))
            picker.problem?.let { p ->
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(adminProblemText(p), color = KiroColors.Danger, style = MaterialTheme.typography.labelLarge, modifier = Modifier.weight(1f))
                    TextButton(onClick = ui.controller::retryPicker) { Text(stringResource(R.string.ui_retry)) }
                }
            }
            if (picker.listUnreachable) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.st_tts_list_unreachable), color = KiroColors.Danger, style = MaterialTheme.typography.labelLarge, modifier = Modifier.weight(1f))
                    TextButton(onClick = ui.controller::retryPicker) { Text(stringResource(R.string.ui_retry)) }
                }
            }
            if (picker.noKey) Text(stringResource(R.string.st_tts_no_key), color = KiroColors.Warn, style = MaterialTheme.typography.labelLarge)
            OutlinedTextField(
                value = query, onValueChange = { query = it }, singleLine = true,
                label = { Text(stringResource(R.string.st_tts_search)) },
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
            )
            if (isEdge) {
                Row(Modifier.fillMaxWidth().padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.st_tts_all_languages), color = KiroColors.Text, modifier = Modifier.weight(1f))
                    Switch(checked = allLanguages, onCheckedChange = ui.controller::setAllLanguages)
                }
            }
            LazyColumn(Modifier.padding(top = 8.dp, bottom = 12.dp)) {
                // The current voice is listed even when the server's list is missing (it is the one thing that can always be shown).
                val rows = if (list == null && currentVoice.isNotBlank() && query.isBlank()) EdgeVoices.shown(emptyList(), currentVoice, "", true) else shown
                items(rows, key = { it.id }) { v ->
                    VoiceRow(v, active = v.id == currentVoice, enabled = !working) { ui.controller.pick(v.id) }
                }
                if (rows.isEmpty() && !picker.loading && picker.problem == null && !picker.listUnreachable && !picker.noKey) {
                    item(key = "none") { Text(stringResource(R.string.st_tts_empty), color = KiroColors.TextDim, modifier = Modifier.padding(vertical = 16.dp)) }
                }
            }
        }
    }
}

@Composable
private fun VoiceRow(v: VoiceChoice, active: Boolean, enabled: Boolean, onClick: () -> Unit) {
    val gender = when (v.gender) {
        VoiceChoice.Gender.FEMALE -> stringResource(R.string.st_tts_female)
        VoiceChoice.Gender.MALE -> stringResource(R.string.st_tts_male)
        else -> null
    }
    val detail = listOfNotNull(v.locale.ifBlank { null }, gender).joinToString(" · ")
    Row(Modifier.fillMaxWidth().clickable(enabled = enabled, role = Role.Button, onClick = onClick).padding(vertical = 11.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(v.label, color = if (active) KiroColors.Accent else KiroColors.Text, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (detail.isNotEmpty()) Text(detail, color = KiroColors.TextDim, style = MaterialTheme.typography.labelMedium)
        }
        if (active) Icon(Icons.Default.Check, contentDescription = stringResource(R.string.model_active), tint = KiroColors.Accent)
    }
}

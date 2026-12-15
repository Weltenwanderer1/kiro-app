package app.kiro.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.kiro.R
import app.kiro.ui.KiroColors
import app.kiro.ui.KiroDivider
import app.kiro.ui.SecondaryButton

/** The "Agents" block of the settings (0.10): what the assistant is called, and whether every agent of the server is shown. */
data class AgentSettingsUi(
    val assistantName: String,
    val showAll: Boolean,
    val onAssistantName: (String) -> Unit,
    val onShowAll: (Boolean) -> Unit,
)

@Composable
fun AgentSettings(a: AgentSettingsUi) {
    SettingTextField(stringResource(R.string.settings_assistant_name), a.assistantName, stringResource(R.string.settings_assistant_name_note), onApply = a.onAssistantName)
    SettingToggleRow(stringResource(R.string.settings_agents_all), stringResource(R.string.settings_agents_all_note), a.showAll, a.onShowAll)
}

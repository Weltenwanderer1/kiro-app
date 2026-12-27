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

/** The "Chat" block of the settings: what the conversation draws. */
data class ChatDisplaySettingsUi(
    val showToolCalls: Boolean,
    val onShowToolCalls: (Boolean) -> Unit,
    /** 0.14.4: the server's own notices (background process finished, Kanban task done, …). Default off. */
    val showServerNotices: Boolean = false,
    val onShowServerNotices: (Boolean) -> Unit = {},
)

@Composable
fun ChatDisplaySettings(c: ChatDisplaySettingsUi) {
    SettingToggleRow(stringResource(R.string.settings_tool_calls_title), stringResource(R.string.settings_tool_calls_note), c.showToolCalls, c.onShowToolCalls)
    SettingToggleRow(stringResource(R.string.settings_server_notices_title), stringResource(R.string.settings_server_notices_note), c.showServerNotices, c.onShowServerNotices)
}

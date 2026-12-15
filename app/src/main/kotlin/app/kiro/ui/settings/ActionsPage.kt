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
fun ActionSettings(a: ActionSettingsUi) {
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
    }

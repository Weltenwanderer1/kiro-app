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
import androidx.compose.material3.TextButton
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

/** 0.9.4: the entry to the planned messages; [exactAllowed] is the state of the Android permission "Wecker & Erinnerungen". */
data class ScheduledSettingsUi(val count: Int, val exactAllowed: Boolean, val onOpen: () -> Unit)

@Composable
fun ScheduledSettings(s: ScheduledSettingsUi) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(scheduledSummary(s), color = KiroColors.TextDim, style = MaterialTheme.typography.labelMedium)
        }
        TextButton(onClick = s.onOpen) { Text(stringResource(R.string.ui_open)) }
    }
}

/** "3 planned · exact" for the page and the main row. */
@Composable
fun scheduledSummary(s: ScheduledSettingsUi): String =
    (if (s.count == 0) stringResource(R.string.settings_scheduled_none) else pluralStringResource(R.plurals.settings_scheduled_count, s.count, s.count)) +
        " · " + stringResource(if (s.exactAllowed) R.string.settings_scheduled_exact else R.string.settings_scheduled_approx)

/** The "Servers" row of the settings (0.11), now the header card of the main page. */
data class ServersEntry(val activeLabel: String, val count: Int, val onOpen: () -> Unit)

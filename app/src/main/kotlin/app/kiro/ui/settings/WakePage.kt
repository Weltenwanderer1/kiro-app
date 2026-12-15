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
import app.kiro.wake.WakeDiagnosis
import app.kiro.wake.WakeFix
import app.kiro.wake.WakeMode
import app.kiro.wake.WakeWhy
import app.kiro.wake.WakeThreshold

/** Everything the "Hey Kiro" block of the settings shows and does. */
data class WakeSettingsUi(
    val enabled: Boolean,
    val mode: WakeMode,
    val whenLocked: Boolean,
    val threshold: WakeThreshold,
    val statusLine: String,
    val falseStarts: Int,
    val onEnabled: (Boolean) -> Unit,
    val onMode: (WakeMode) -> Unit,
    val onWhenLocked: (Boolean) -> Unit,
    val onThreshold: (WakeThreshold) -> Unit,
    val onOpenBatterySettings: () -> Unit,
    /** Why it is (not) listening, with the button that fixes it (0.7). Null: only [statusLine]. */
    val diagnosis: WakeDiagnosis? = null,
    val onFix: (WakeFix) -> Unit = {},
    val onTest: () -> Unit = {},
)

/** The "Assistent- und Kopfhörer-Taste" block (0.7): a short guide and the button to Android's assistant choice. */
data class AssistSettingsUi(val onOpenAssistantSettings: () -> Unit)

@Composable
fun AssistSettings(a: AssistSettingsUi) {
    Text(stringResource(R.string.settings_assist_title))
    Text(
        stringResource(R.string.settings_assist_text),
        color = KiroColors.TextDim, style = MaterialTheme.typography.labelMedium,
    )
    SecondaryButton(onClick = a.onOpenAssistantSettings, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.settings_assist_button)) }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun WakeSettings(w: WakeSettingsUi) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("Hey Kiro")
            Text(
                stringResource(R.string.settings_wake_note),
                color = KiroColors.TextDim, style = MaterialTheme.typography.labelMedium,
            )
        }
        Switch(checked = w.enabled, onCheckedChange = w.onEnabled)
    }
    if (w.enabled) {
        val d = w.diagnosis
        val bad = d != null && d.why != WakeWhy.LISTENING && d.why != WakeWhy.CONVERSATION && d.why != WakeWhy.TESTING
        Text(d?.text ?: w.statusLine, color = if (bad) KiroColors.Warn else KiroColors.TextDim, style = MaterialTheme.typography.bodyMedium)
        if (d?.fix != null) SecondaryButton(onClick = { w.onFix(d.fix) }, modifier = Modifier.fillMaxWidth()) { Text(d.fix.label) }
        SecondaryButton(onClick = w.onTest, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.settings_wake_test)) }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            WakeMode.entries.forEach { m ->
                FilterChip(selected = w.mode == m, onClick = { w.onMode(m) }, label = { Text(m.label) })
            }
        }
        Text(
            stringResource(if (w.mode == WakeMode.CHARGING) R.string.settings_wake_charging else R.string.settings_wake_always),
            color = KiroColors.TextDim, style = MaterialTheme.typography.labelMedium,
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.settings_wake_locked_title))
                Text(
                    stringResource(R.string.settings_wake_locked_note),
                    color = KiroColors.TextDim, style = MaterialTheme.typography.labelMedium,
                )
            }
            Switch(checked = w.whenLocked, onCheckedChange = w.onWhenLocked)
        }
        Text(stringResource(R.string.settings_wake_threshold_title), style = MaterialTheme.typography.bodyMedium)
        Text(
            stringResource(R.string.settings_wake_threshold_note),
            color = KiroColors.TextDim, style = MaterialTheme.typography.labelMedium,
        )
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            WakeThreshold.entries.forEach { t ->
                FilterChip(selected = w.threshold == t, onClick = { w.onThreshold(t) }, label = { Text(t.label) })
            }
        }
        Text(stringResource(R.string.settings_wake_false_starts, w.falseStarts), color = KiroColors.TextDim, style = MaterialTheme.typography.labelMedium)
        Text(
            stringResource(R.string.settings_wake_reboot),
            color = KiroColors.TextDim, style = MaterialTheme.typography.labelMedium,
        )
        SecondaryButton(onClick = w.onOpenBatterySettings, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.settings_battery_open)) }
    }
}

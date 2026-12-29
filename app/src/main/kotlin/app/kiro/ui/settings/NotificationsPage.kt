package app.kiro.ui.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.selection.toggleable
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import app.kiro.R
import app.kiro.push.LockScreenPreviews
import app.kiro.ui.KiroColors
import app.kiro.ui.SecondaryButton

/** Everything the "Push-Nachrichten" block of the settings shows and does; the screen holds no logic of its own. */
data class PushSettingsUi(
    val enabled: Boolean,
    val port: Int,
    val statusLine: String,
    val notificationsAllowed: Boolean,
    val ntfyUrl: String = "",
    val topic: String = "",
    val actionTopic: String = "",
    val onNtfyUrl: (String) -> Unit = {},
    val onTopic: (String) -> Unit = {},
    val onActionTopic: (String) -> Unit = {},
    val onEnabled: (Boolean) -> Unit,
    val onPort: (Int) -> Unit,
    val onOpenBatterySettings: () -> Unit,
    val onOpenNotificationSettings: () -> Unit,
)

@Composable
fun PushSettings(p: PushSettingsUi) {
    val context = LocalContext.current.applicationContext
    var showPreviews by remember(context) { mutableStateOf(LockScreenPreviews.enabled(context)) }
    Row(
        modifier = Modifier.fillMaxWidth().toggleable(showPreviews, role = Role.Switch) { enabled ->
            LockScreenPreviews.setEnabled(context, enabled)
            showPreviews = enabled
        },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(stringResource(R.string.notifications_lock_screen_previews))
            SettingNote(stringResource(R.string.notifications_lock_screen_previews_note))
        }
        Switch(checked = showPreviews, onCheckedChange = null)
    }
    Row(
        modifier = Modifier.fillMaxWidth().toggleable(p.enabled, role = Role.Switch, onValueChange = p.onEnabled),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(stringResource(R.string.settings_push_title))
            Text(stringResource(R.string.settings_push_note), color = KiroColors.TextDim, style = MaterialTheme.typography.labelMedium)
        }
        Switch(checked = p.enabled, onCheckedChange = null)
    }
    if (!p.enabled) {
        Text(stringResource(R.string.settings_push_off_note), color = KiroColors.TextDim, style = MaterialTheme.typography.labelMedium)
    }
    if (p.enabled) {
        Text(p.statusLine, color = KiroColors.TextDim, style = MaterialTheme.typography.bodyMedium)
        SettingTextField(stringResource(R.string.settings_ntfy_url), p.ntfyUrl, stringResource(R.string.settings_ntfy_url_note), KeyboardType.Uri, p.onNtfyUrl)
        SettingTextField(stringResource(R.string.settings_push_topic), p.topic, stringResource(R.string.settings_push_topic_note), onApply = p.onTopic)
        SettingTextField(stringResource(R.string.settings_push_action_topic), p.actionTopic, stringResource(R.string.settings_push_action_topic_note), onApply = p.onActionTopic)
        var text by remember(p.port) { mutableStateOf(p.port.toString()) }
        fun apply() {
            val v = text.toIntOrNull()
            if (v != null && v in 1..65535) { if (v != p.port) p.onPort(v) } else text = p.port.toString()
        }
        OutlinedTextField(
            value = text, onValueChange = { text = it.filter(Char::isDigit).take(5) },
            label = { Text(stringResource(R.string.settings_push_port)) }, singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { apply() }),
            modifier = Modifier.fillMaxWidth().onFocusChanged { if (!it.isFocused) apply() },
        )
        if (!p.notificationsAllowed) {
            Text(stringResource(R.string.settings_push_notif_off), color = KiroColors.Danger, style = MaterialTheme.typography.labelMedium)
            SecondaryButton(onClick = p.onOpenNotificationSettings, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.settings_push_notif_allow)) }
        }
        Text(
            stringResource(R.string.settings_battery_hint),
            color = KiroColors.TextDim, style = MaterialTheme.typography.labelMedium,
        )
        SecondaryButton(onClick = p.onOpenBatterySettings, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.settings_battery_open)) }
    }
}

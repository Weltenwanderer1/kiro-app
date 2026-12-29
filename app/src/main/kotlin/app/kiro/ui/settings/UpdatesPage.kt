package app.kiro.ui.settings

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import app.kiro.R
import app.kiro.ui.KiroColors
import app.kiro.ui.PrimaryButton
import app.kiro.ui.SecondaryButton
import app.kiro.update.UpdateState
import app.kiro.ui.UpdateText
import app.kiro.ui.UpdateUi

@Composable
fun UpdateSettings(u: UpdateUi) {
    Text(
        stringResource(R.string.update_settings_note),
        color = KiroColors.TextDim, style = MaterialTheme.typography.labelMedium,
    )
    u.onAutoInstall?.let { onChange ->
        SettingToggleRow(stringResource(R.string.update_auto_title), stringResource(R.string.update_auto_note), u.autoInstall, onChange = onChange)
    }
    Text(UpdateText.line(u.state, u.lastCheckAtMs), color = if (u.state is UpdateState.Failed) KiroColors.Danger else KiroColors.TextDim, style = MaterialTheme.typography.bodyMedium)
    when (val s = u.state) {
        is UpdateState.Downloading -> {
            LinearProgressIndicator(progress = { if (s.info.size > 0) (s.bytes.toFloat() / s.info.size).coerceIn(0f, 1f) else 0f }, modifier = Modifier.fillMaxWidth())
            SecondaryButton(onClick = u.onCancel, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.ui_cancel)) }
        }
        is UpdateState.Verifying -> LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        is UpdateState.Available -> {
            if (s.info.notes.isNotBlank()) Text(s.info.notes, style = MaterialTheme.typography.bodyMedium)
            PrimaryButton(onClick = u.onInstall, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.update_download_install)) }
        }
        is UpdateState.Ready -> PrimaryButton(onClick = u.onInstall, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.update_install_now)) }
        is UpdateState.Failed -> {
            if (s.info != null) PrimaryButton(onClick = u.onInstall, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.update_retry_install)) }
            SecondaryButton(onClick = u.onCheck, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.update_check)) }
        }
        UpdateState.Checking -> Unit
        else -> SecondaryButton(onClick = u.onCheck, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.update_check)) }
    }
    }

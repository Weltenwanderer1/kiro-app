package app.kiro.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.kiro.R
import app.kiro.i18n.Lang
import app.kiro.update.UpdateInfo
import app.kiro.update.UpdateState
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** What the "Updates" block of the settings (and the dialog) show and do. */
data class UpdateUi(
    val installed: String,
    val state: UpdateState,
    val lastCheckAtMs: Long?,
    val onCheck: () -> Unit,
    val onInstall: () -> Unit,
    val onCancel: () -> Unit,
    /** 0.16: "Install updates automatically"; null hides the switch. */
    val autoInstall: Boolean = false,
    val onAutoInstall: ((Boolean) -> Unit)? = null,
)

object UpdateText {
    fun line(s: UpdateState, lastCheckAtMs: Long?, zone: ZoneId = ZoneId.systemDefault()): String = when (s) {
        UpdateState.Idle -> lastCheckAtMs?.let { Lang.s(R.string.update_last_checked, stamp(it, zone)) } ?: Lang.s(R.string.update_never_checked)
        UpdateState.Checking -> Lang.s(R.string.update_checking)
        UpdateState.UpToDate -> lastCheckAtMs?.let { Lang.s(R.string.update_up_to_date_checked, stamp(it, zone)) } ?: Lang.s(R.string.update_up_to_date)
        is UpdateState.Available -> Lang.s(R.string.update_new_version, s.info.versionName)
        is UpdateState.Downloading -> Lang.s(R.string.update_downloading, s.info.versionName, progress(s.bytes, s.info.size))
        is UpdateState.Verifying -> Lang.s(R.string.update_verifying)
        is UpdateState.Ready -> Lang.s(R.string.update_ready, s.info.versionName)
        is UpdateState.Failed -> s.message
    }

    fun progress(bytes: Long, total: Long): String =
        if (total <= 0) Format.fileSize(bytes) else Lang.s(R.string.update_progress, Format.fileSize(bytes), Format.fileSize(total))

    private fun stamp(ms: Long, zone: ZoneId): String =
        DateTimeFormatter.ofPattern(Lang.s(R.string.ui_date_stamp), Lang.locale()).format(Instant.ofEpochMilli(ms).atZone(zone))
}

/** The hint that shows up when the app opened and found a newer version. "Später" only hides it; the settings keep the button. */
@Composable
fun UpdateDialog(info: UpdateInfo, installed: String, onInstall: () -> Unit, onLater: () -> Unit, loaded: Boolean = false) {
    AlertDialog(
        onDismissRequest = onLater,
        title = { Text(stringResource(R.string.update_new_version, info.versionName)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.update_dialog_installed, installed, Format.fileSize(info.size)), color = KiroColors.TextSoft, style = MaterialTheme.typography.bodyMedium)
                if (info.notes.isNotBlank()) Text(info.notes)
                Text(stringResource(R.string.update_dialog_verify), color = KiroColors.TextSoft, style = MaterialTheme.typography.labelMedium)
            }
        },
        confirmButton = { TextButton(onClick = onInstall) { Text(stringResource(if (loaded) R.string.update_install_now else R.string.update_download_install)) } },
        dismissButton = { TextButton(onClick = onLater) { Text(stringResource(R.string.ui_later)) } },
    )
}

/** While the file comes down (started from the hint): progress and a way out. The settings show the same state. */
@Composable
fun UpdateProgressDialog(state: UpdateState, onCancel: () -> Unit) {
    val (info, bytes) = when (state) {
        is UpdateState.Downloading -> state.info to state.bytes
        is UpdateState.Verifying -> state.info to state.info.size
        else -> return
    }
    AlertDialog(
        onDismissRequest = {},
        title = { Text(stringResource(R.string.update_downloading_title, info.versionName)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                LinearProgressIndicator(progress = { if (info.size > 0) (bytes.toFloat() / info.size).coerceIn(0f, 1f) else 0f }, modifier = Modifier.fillMaxWidth())
                Text(UpdateText.line(state, null), color = KiroColors.TextSoft, style = MaterialTheme.typography.bodyMedium)
            }
        },
        confirmButton = { if (state is UpdateState.Downloading) TextButton(onClick = onCancel) { Text(stringResource(R.string.ui_cancel)) } },
    )
}

package app.kiro.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.kiro.R
import androidx.compose.ui.text.style.TextOverflow
import app.kiro.protocol.HermesUpdateUi

/**
 * `/update`: the question before Hermes on the server is updated. Updating restarts it, so running answers and agent work
 * break off; what is running right now is listed (up to three titles) so the choice is an informed one.
 */
@Composable
fun HermesUpdateDialog(ask: HermesUpdateUi.Confirm, onUpdate: () -> Unit, onCancel: () -> Unit) {
    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text(stringResource(R.string.update_hermes_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    ask.version?.let { stringResource(R.string.update_hermes_body_version, it) }
                        ?: stringResource(R.string.update_hermes_body),
                )
                if (ask.workCount > 0) {
                    Text(stringResource(R.string.update_hermes_active, ask.workCount), color = KiroColors.TextSoft, style = MaterialTheme.typography.bodyMedium)
                    ask.workTitles.forEach { t ->
                        Text("• $t", color = KiroColors.TextSoft, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier)
                    }
                }
            }
        },
        confirmButton = { PrimaryButton(onClick = onUpdate) { Text(stringResource(R.string.update_hermes_confirm)) } },
        dismissButton = { TextButton(onClick = onCancel) { Text(stringResource(R.string.ui_cancel)) } },
    )
}

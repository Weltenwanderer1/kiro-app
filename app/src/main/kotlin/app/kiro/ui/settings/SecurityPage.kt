package app.kiro.ui.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import app.kiro.R
import app.kiro.ui.KiroColors

/** "Security": the app lock (fingerprint, face or device PIN when opening). */
@Composable
fun SecurityPageContent(lockEnabled: Boolean, lockAvailable: Boolean, onLockChange: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(stringResource(R.string.settings_lock_title))
            Text(
                stringResource(if (lockAvailable) R.string.settings_lock_available else R.string.settings_lock_unavailable),
                color = KiroColors.TextDim, style = MaterialTheme.typography.labelMedium,
            )
        }
        Switch(checked = lockEnabled && lockAvailable, onCheckedChange = onLockChange, enabled = lockAvailable)
    }
}

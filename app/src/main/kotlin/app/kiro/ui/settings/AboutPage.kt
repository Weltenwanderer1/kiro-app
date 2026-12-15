package app.kiro.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.TextButton
import androidx.compose.runtime.produceState
import app.kiro.i18n.Lang

/** The licences of the open-source parts inside the app (asset `licenses/THIRD_PARTY.txt`), read off the main thread. */
@Composable
fun LicensesDialog(onDismiss: () -> Unit) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val text by produceState<String?>(null) { value = Licenses.load(context) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.settings_licenses_title)) },
        text = {
            Text(
                text ?: stringResource(R.string.ui_loading),
                modifier = Modifier.verticalScroll(rememberScrollState()),
                style = MaterialTheme.typography.labelSmall,
            )
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.ui_close)) } },
    )
}

/** Where the licence texts live: shipped in the APK, so they are there offline too. */
object Licenses {
    const val ASSET = "licenses/THIRD_PARTY.txt"

    suspend fun load(context: android.content.Context): String = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        try {
            context.assets.open(ASSET).bufferedReader(Charsets.UTF_8).use { it.readText() }
        } catch (e: Exception) {
            Lang.s(R.string.settings_licenses_error)
        }
    }
}

@Composable
internal fun InfoRow(label: String, value: String) {
    Row {
        Text(label, color = KiroColors.TextDim, modifier = Modifier.width(88.dp))
        Text(value, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}

/** "About": the version and the licences of the open-source parts. */
@Composable
fun AboutPageContent(version: String) {
    var licenses by remember { mutableStateOf(false) }
    if (licenses) LicensesDialog(onDismiss = { licenses = false })
    InfoRow(stringResource(R.string.settings_version), version)
    TextButton(onClick = { licenses = true }) { Text(stringResource(R.string.settings_licenses_button)) }
}

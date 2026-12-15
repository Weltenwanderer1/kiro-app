package app.kiro.ui.settings

import android.view.View
import android.view.WindowManager
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.kiro.Contact
import app.kiro.R
import app.kiro.protocol.AdminProblem
import app.kiro.protocol.KeyProvider
import app.kiro.protocol.KeyResult
import app.kiro.protocol.KeysController
import app.kiro.protocol.Secret
import app.kiro.ui.KiroColors
import app.kiro.ui.KiroDivider
import app.kiro.ui.PrimaryButton
import app.kiro.ui.SecondaryButton
import app.kiro.ui.findActivity
import kotlinx.coroutines.launch

/** What the API keys page needs: the server it talks to (named in the header), the agents, and the controller that holds the state. */
class KeysPageUi(val serverLabel: String, val agents: List<Contact>, val controller: KeysController)

/**
 * "API keys" of the active server: which providers have a key (the server's redacted preview only), set or replace one, remove one.
 * The page blocks screenshots while it is open (same flag as the login form). A key is typed into a field that is wiped the moment
 * it is sent; there is no "show" button and the app never asks the server for the real value.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun KeysPageContent(ui: KeysPageUi) {
    val context = LocalContext.current
    DisposableEffect(Unit) {
        val window = context.findActivity()?.window
        window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        onDispose { window?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE) }
    }
    val s by ui.controller.state.collectAsState()
    var editing by remember { mutableStateOf<KeyProvider?>(null) }
    var removing by remember { mutableStateOf<KeyProvider?>(null) }
    val scope = rememberCoroutineScope()

    Text(stringResource(R.string.st_keys_server, ui.serverLabel), style = MaterialTheme.typography.titleSmall)
    SettingNote(stringResource(R.string.st_keys_note))
    if (ui.agents.size > 1) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ui.agents.forEach { a ->
                FilterChip(selected = s.profile == a.profile, onClick = { ui.controller.selectProfile(a.profile) }, label = { Text(a.name) })
            }
        }
    }
    if (editing == null) s.result?.let { r -> KeyResultLine(r) }
    s.problem?.let { p ->
        Text(adminProblemText(p), color = KiroColors.Danger, style = MaterialTheme.typography.bodyMedium)
        SecondaryButton(onClick = ui.controller::load) { Text(stringResource(R.string.ui_retry)) }
    }
    if (s.loading && s.providers.isEmpty()) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp, color = KiroColors.Accent)

    s.shown.forEach { p ->
        Row(
            Modifier.fillMaxWidth().heightIn(min = 56.dp).clickable(role = Role.Button) { editing = p },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f).padding(vertical = 8.dp)) {
                Text(p.label, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    keyStatusText(p),
                    color = if (p.isSet) KiroColors.Ok else KiroColors.TextDim, style = MaterialTheme.typography.labelMedium, maxLines = 2,
                )
            }
        }
        KiroDivider()
    }
    if (s.hiddenCount > 0 || s.showAll) {
        SettingToggleRow(stringResource(R.string.st_keys_show_all), stringResource(R.string.st_keys_show_all_note, s.hiddenCount), s.showAll, ui.controller::setShowAll)
    }

    editing?.let { p ->
        // The live entry (not the copy captured when the row was tapped), so a save shows its new preview next time.
        val live = s.providers.firstOrNull { it.id == p.id } ?: p
        KeySheet(
            provider = live, working = s.working,
            onDismiss = { ui.controller.discardPending(); ui.controller.dismissResult(); editing = null },
            result = s.result, canSaveAnyway = ui.controller.hasPending,
            onSubmit = { value, restore ->
                scope.launch {
                    when (ui.controller.submit(live, value)) {
                        is KeyResult.Saved -> editing = null
                        KeyResult.Locked -> restore() // nothing was sent: the typed key stays in the field
                        else -> {}
                    }
                }
            },
            onSaveAnyway = { scope.launch { if (ui.controller.saveAnyway() is KeyResult.Saved) editing = null } },
            onRemove = { removing = live },
        )
    }
    removing?.let { p ->
        AlertDialog(
            onDismissRequest = { removing = null },
            title = { Text(stringResource(R.string.st_keys_remove_title, p.label)) },
            text = { Text(stringResource(R.string.st_keys_remove_text, ui.serverLabel, p.envVar)) },
            confirmButton = {
                TextButton(onClick = { removing = null; editing = null; scope.launch { ui.controller.remove(p) } }) { Text(stringResource(R.string.st_keys_remove)) }
            },
            dismissButton = { TextButton(onClick = { removing = null }) { Text(stringResource(R.string.ui_cancel)) } },
        )
    }
}

/** What the row says: the preview of the var the app writes, "set via token" when only an alias holds a value, or "not set". */
@Composable
private fun keyStatusText(p: KeyProvider): String = when {
    p.primarySet -> stringResource(R.string.st_keys_set_preview, p.redacted ?: "•••")
    p.aliasOnly -> stringResource(R.string.st_keys_alias_only)
    else -> stringResource(R.string.st_keys_not_set)
}

@Composable
private fun KeyResultLine(r: KeyResult) {
    val (text, color) = when (r) {
        is KeyResult.Saved -> stringResource(R.string.st_keys_saved, r.label) to KiroColors.Ok
        is KeyResult.Removed -> stringResource(R.string.st_keys_removed, r.label) to KiroColors.Ok
        is KeyResult.Rejected -> (stringResource(R.string.st_keys_rejected) + (r.message?.let { "\n$it" } ?: "")) to KiroColors.Danger
        KeyResult.CouldNotCheck -> stringResource(R.string.st_keys_unchecked) to KiroColors.Warn
        KeyResult.Locked -> stringResource(R.string.st_locked) to KiroColors.Warn
        is KeyResult.Failed -> adminProblemText(r.problem) to KiroColors.Danger
    }
    Text(text, color = color, style = MaterialTheme.typography.bodyMedium)
}

/**
 * Set, replace or remove one key. The typed text lives in this composable only (`remember`, not saved with the instance state);
 * it is wiped as soon as it has been handed to the controller as a [Secret]; only when the app lock refuses (nothing was sent) it is put back.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun KeySheet(
    provider: KeyProvider, working: Boolean, result: KeyResult?, canSaveAnyway: Boolean, onDismiss: () -> Unit,
    onSubmit: (Secret, restore: () -> Unit) -> Unit, onSaveAnyway: () -> Unit, onRemove: () -> Unit,
) {
    var value by remember { mutableStateOf("") }
    var visible by remember { mutableStateOf(false) } // only while typing: gone with the sheet
    val uri = LocalUriHandler.current
    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = KiroColors.Ground, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        NoAutofill()
        Column(Modifier.padding(horizontal = 20.dp).padding(bottom = 28.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(provider.label, style = MaterialTheme.typography.titleMedium)
            SettingNote(keyStatusText(provider), if (provider.isSet) KiroColors.Ok else KiroColors.TextDim)
            if (provider.aliasVars.isNotEmpty()) SettingNote(stringResource(R.string.st_keys_alias_note, provider.aliasVars.joinToString(", ")))
            if (provider.description.isNotBlank()) SettingNote(provider.description)
            OutlinedTextField(
                value = value, onValueChange = { value = it }, singleLine = true,
                label = { Text(stringResource(if (provider.primarySet) R.string.st_keys_field_replace else R.string.st_keys_field_new)) },
                visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
                trailingIcon = { TextButton(onClick = { visible = !visible }) { Text(stringResource(if (visible) R.string.st_keys_hide else R.string.st_keys_show)) } },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                enabled = !working,
                modifier = Modifier.fillMaxWidth(),
            )
            result?.let { KeyResultLine(it) }
            if (result == KeyResult.CouldNotCheck || (result == KeyResult.Locked && canSaveAnyway)) {
                SecondaryButton(onClick = onSaveAnyway, enabled = !working, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.st_keys_save_anyway)) }
            }
            PrimaryButton(
                onClick = {
                    val typed = value
                    value = "" // wiped the moment it is sent
                    visible = false
                    onSubmit(Secret(typed)) { value = typed }
                },
                enabled = value.isNotBlank() && !working, modifier = Modifier.fillMaxWidth(),
            ) { Text(stringResource(R.string.st_keys_check_save)) }
            provider.url?.let { link ->
                TextButton(onClick = { runCatching { uri.openUri(link) } }) { Text(stringResource(R.string.st_keys_get_key)) }
            }
            if (provider.primarySet) { // an alias (OAuth token, ...) is never removed from here
                SecondaryButton(onClick = onRemove, enabled = !working, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.st_keys_remove)) }
            }
        }
    }
}


/**
 * No password manager offer to save or fill in this window. The flag has to sit on the view of the sheet's own window (the parent
 * of the compose view inside it); the activity's view, which [LocalView] would give outside the sheet, is another window.
 */
@Composable
private fun NoAutofill() {
    val view = LocalView.current
    DisposableEffect(view) {
        val target = (view.parent as? View) ?: view
        val before = target.importantForAutofill
        target.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        onDispose { target.importantForAutofill = before }
    }
}

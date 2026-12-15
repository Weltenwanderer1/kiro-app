package app.kiro.ui.settings

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.kiro.R
import app.kiro.protocol.AdminProblem
import app.kiro.ui.KiroColors
import app.kiro.ui.hairlineBottom

/**
 * The frame of every page of the settings (0.12): a top bar with the back arrow and the title, then the content in a scrolling
 * column. System back does what the arrow does. The content lays out like the old bottom sheet did (12 dp between the blocks), so
 * the blocks that moved here are unchanged.
 */
@Composable
fun SettingsPage(title: String, onBack: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    BackHandler(onBack = onBack)
    Column(Modifier.fillMaxSize().background(KiroColors.Ground).imePadding()) {
        Row(
            Modifier.fillMaxWidth().background(KiroColors.Ground).statusBarsPadding().hairlineBottom().padding(start = 4.dp, end = 8.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.ui_back), tint = KiroColors.TextDim) }
            Text(title, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Column(
            Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).navigationBarsPadding().padding(horizontal = 20.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            content = content,
        )
    }
}

/** The small coloured title over a group of rows of the main page. */
@Composable
fun SettingsGroupLabel(text: String) {
    Text(text, color = KiroColors.Accent, style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(top = 10.dp, bottom = 2.dp))
}

/**
 * A row of the main page: the name, a one-line summary in dim text, a chevron. Disabled it says why in the summary (e.g. "Offline")
 * and a tap does nothing.
 */
@Composable
fun SettingsNavRow(title: String, summary: String?, onClick: () -> Unit, enabled: Boolean = true) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 56.dp)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics { if (!enabled) stateDescription = summary.orEmpty() },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).padding(vertical = 8.dp)) {
            Text(title, color = if (enabled) KiroColors.Text else KiroColors.TextDim, style = MaterialTheme.typography.bodyLarge)
            if (!summary.isNullOrBlank()) Text(summary, color = KiroColors.TextDim, style = MaterialTheme.typography.labelMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        if (enabled) Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null, tint = KiroColors.TextSoft)
    }
}

/** A switch with a title and a note, as the blocks of the settings have always had them. */
@Composable
fun SettingToggleRow(title: String, note: String?, checked: Boolean, onChange: (Boolean) -> Unit, enabled: Boolean = true) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title)
            if (note != null) Text(note, color = KiroColors.TextDim, style = MaterialTheme.typography.labelMedium)
        }
        Switch(checked = checked, onCheckedChange = onChange, enabled = enabled)
    }
}

/** A dim note line. */
@Composable
fun SettingNote(text: String, color: androidx.compose.ui.graphics.Color = KiroColors.TextDim) {
    Text(text, color = color, style = MaterialTheme.typography.labelMedium)
}

/** A one-line text setting that is applied when the keyboard says "done" or the field loses focus; blank/invalid input snaps back. */
@Composable
fun SettingTextField(label: String, value: String, note: String? = null, keyboard: KeyboardType = KeyboardType.Text, onApply: (String) -> Unit) {
    var text by remember(value) { mutableStateOf(value) }
    fun apply() { if (text != value) onApply(text) }
    OutlinedTextField(
        value = text, onValueChange = { text = it }, label = { Text(label) }, singleLine = true,
        supportingText = note?.let { n -> { Text(n) } },
        keyboardOptions = KeyboardOptions(keyboardType = keyboard, imeAction = ImeAction.Done),
        keyboardActions = KeyboardActions(onDone = { apply() }),
        modifier = Modifier.fillMaxWidth().onFocusChanged { if (!it.isFocused) apply() },
    )
}

/** What the admin pages say about a failure, in the chosen language; the server's own reason follows as it is. */
@Composable
fun adminProblemText(p: AdminProblem): String {
    val base = stringResource(
        when (p.kind) {
            AdminProblem.Kind.OFFLINE -> R.string.st_problem_offline
            AdminProblem.Kind.SIGNED_OUT -> R.string.st_problem_signed_out
            AdminProblem.Kind.NOT_OFFERED -> R.string.st_problem_not_offered
            AdminProblem.Kind.RESTART_REQUIRED -> R.string.st_problem_restart
            AdminProblem.Kind.REJECTED -> R.string.st_problem_rejected
            AdminProblem.Kind.SERVER -> R.string.st_problem_server
        },
    )
    val why = p.serverText?.takeIf { it.isNotBlank() }
    return if (why != null) "$base\n$why" else base
}

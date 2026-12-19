package app.kiro.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.kiro.R
import app.kiro.i18n.text
import app.kiro.protocol.ModelCatalog
import app.kiro.protocol.ModelOption
import app.kiro.protocol.ModelSelection
import app.kiro.protocol.QuickEntry
import app.kiro.protocol.QuickPickState

/** What the empty new chat needs for the 0.13 quick picker; null = no picker (not an empty new chat, or nothing to offer). */
class QuickPickUi(
    val state: QuickPickState,
    val catalog: ModelCatalog,
    /** What the chat shows now (confirmed values with unconfirmed picks on top); empty = the agent's default. */
    val selection: ModelSelection,
    /** Per-session pick, exactly like a row of the model sheet. Never the agent's default model. */
    val onPick: (ModelOption) -> Unit,
    /** "More models…": the model sheet. */
    val onMore: () -> Unit,
)

/** The entry the chat runs with now: the shown selection, or for a new chat that knows nothing yet the agent's default. */
internal fun QuickPickUi.isActive(e: QuickEntry): Boolean {
    val model = selection.model ?: catalog.default?.id
    val provider = if (selection.model != null) selection.provider else catalog.default?.provider
    return catalog.matches(e.option, model, provider)
}

/**
 * "Model for this chat": up to three recent models and one recommended, centred in the empty new chat above the composer. A tap sets
 * the model of this conversation only (the header chip shows it with "…" until the server confirms it).
 */
@Composable
fun QuickModelPicker(ui: QuickPickUi, modifier: Modifier = Modifier) {
    Column(modifier.widthIn(max = 440.dp).fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            stringResource(R.string.quick_title), color = KiroColors.TextSoft, style = MaterialTheme.typography.labelLarge,
            modifier = Modifier.padding(bottom = 8.dp),
        )
        Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            ui.state.entries.forEach { e -> QuickRow(e, ui.isActive(e)) { ui.onPick(e.option) } }
        }
        TextButton(onClick = ui.onMore, modifier = Modifier.heightIn(min = 48.dp).padding(top = 4.dp)) {
            Text(stringResource(R.string.quick_more))
        }
    }
}

@Composable
private fun QuickRow(e: QuickEntry, active: Boolean, onClick: () -> Unit) {
    val name = e.option.name.text()
    val provider = e.providerTitle.text()
    val role = stringResource(if (e.role == QuickEntry.Role.RECOMMENDED) R.string.quick_recommended else R.string.quick_recent)
    val newLabel = stringResource(R.string.quick_new)
    val roles = if (e.isNew) "$role, $newLabel" else role
    val spoken = stringResource(R.string.quick_entry_a11y, name, provider, roles)
    val shape = RoundedCornerShape(16.dp)
    Row(
        Modifier.fillMaxWidth().heightIn(min = 56.dp)
            .background(KiroColors.SurfaceHigh, shape)
            .border(1.dp, if (active) KiroColors.Accent else KiroColors.Outline, shape)
            .clickable(role = Role.Button, onClick = onClick)
            .clearAndSetSemantics {
                contentDescription = spoken
                this.role = Role.Button
                selected = active
                onClick { onClick(); true }
            }
            .padding(horizontal = 14.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(name, color = if (active) KiroColors.Accent else KiroColors.Text, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text("$provider · $role", color = KiroColors.TextDim, style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (e.isNew) {
            Box(Modifier.padding(start = 8.dp).background(KiroColors.Accent, RoundedCornerShape(50)).padding(horizontal = 8.dp, vertical = 2.dp)) {
                Text(newLabel, color = KiroColors.OnUser, style = MaterialTheme.typography.labelSmall)
            }
        }
        if (active) Icon(Icons.Default.Check, contentDescription = null, tint = KiroColors.Accent, modifier = Modifier.padding(start = 8.dp))
    }
}

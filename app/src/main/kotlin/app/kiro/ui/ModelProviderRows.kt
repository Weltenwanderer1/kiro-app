package app.kiro.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import app.kiro.R
import app.kiro.i18n.text
import app.kiro.protocol.ModelCatalog
import app.kiro.protocol.ModelOption
import app.kiro.protocol.ModelSelection
import app.kiro.protocol.ProviderGroup

/** Same provider heading and lazy model rows for chat, live settings and agent defaults. */
internal fun LazyListScope.modelProviderRows(
    catalog: ModelCatalog,
    selection: ModelSelection,
    isExpanded: (String) -> Boolean,
    onToggle: (String) -> Unit,
    onPick: (ModelOption) -> Unit,
    groups: List<ProviderGroup> = catalog.groups,
) {
    for (group in groups) {
        val open = isExpanded(group.slug)
        item(key = "provider:${group.slug}", contentType = "provider") {
            ProviderHeading(group.title.text(), open) { onToggle(group.slug) }
        }
        if (open) {
            val options = group.main + group.more
            if (options.isEmpty()) item(key = "provider-empty:${group.slug}") {
                Text(
                    stringResource(R.string.model_provider_empty), color = KiroColors.TextSoft,
                    style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(start = 28.dp, top = 8.dp, bottom = 8.dp),
                )
            }
            // Both the provider slug and the model ID can themselves contain colons.
            items(options, key = { "model:${group.slug.length}:${group.slug}:${it.id}" }, contentType = { "model" }) { option ->
                ModelOptionRow(
                    title = option.name.text(),
                    active = catalog.matches(option, selection.model, selection.provider),
                    indent = true,
                    onClick = { onPick(option) },
                )
            }
        }
    }
}

@Composable
private fun ProviderHeading(title: String, expanded: Boolean, onClick: () -> Unit) {
    val state = stringResource(if (expanded) R.string.model_provider_expanded else R.string.model_provider_collapsed)
    Row(
        Modifier.fillMaxWidth().padding(top = 6.dp).heightIn(min = 48.dp)
            .clip(RoundedCornerShape(12.dp)).background(KiroColors.SurfaceHigh)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { heading(); stateDescription = state }
            .padding(horizontal = 12.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(title, style = MaterialTheme.typography.titleMedium, color = KiroColors.Text, modifier = Modifier.weight(1f))
        Icon(Icons.Default.KeyboardArrowDown, null, tint = KiroColors.TextSoft, modifier = Modifier.rotate(if (expanded) 180f else 0f))
    }
}

@Composable
internal fun ModelOptionRow(
    title: String,
    active: Boolean,
    subtitle: String? = null,
    indent: Boolean = false,
    onClick: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 52.dp)
            .clickable(role = Role.Button, onClick = onClick).semantics { selected = active }
            .padding(start = if (indent) 28.dp else 12.dp, end = 12.dp, top = 8.dp, bottom = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, color = if (active) KiroColors.Accent else KiroColors.Text, style = MaterialTheme.typography.bodyLarge)
            if (subtitle != null) Text(subtitle, color = KiroColors.TextSoft, style = MaterialTheme.typography.labelMedium)
        }
        if (active) Icon(Icons.Default.Check, contentDescription = null, tint = KiroColors.Accent)
    }
}

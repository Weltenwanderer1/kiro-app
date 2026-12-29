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
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SecondaryTabRow
import androidx.compose.material3.Tab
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

/** "Newest" / "All" above a model list (0.16). [all] false = only the newest version of every model line, see [app.kiro.protocol.ModelLines]. */
@Composable
internal fun ModelAgeTabs(all: Boolean, onChange: (Boolean) -> Unit) {
    SecondaryTabRow(selectedTabIndex = if (all) 1 else 0, containerColor = KiroColors.Ground, contentColor = KiroColors.Text) {
        Tab(selected = !all, onClick = { onChange(false) }, text = { Text(stringResource(R.string.model_tab_newest)) }, unselectedContentColor = KiroColors.TextSoft)
        Tab(selected = all, onClick = { onChange(true) }, text = { Text(stringResource(R.string.model_tab_all)) }, unselectedContentColor = KiroColors.TextSoft)
    }
}

/** Same provider heading and lazy model rows for chat, live settings and agent defaults. */
internal fun LazyListScope.modelProviderRows(
    catalog: ModelCatalog,
    selection: ModelSelection,
    isExpanded: (String) -> Boolean,
    onToggle: (String) -> Unit,
    onPick: (ModelOption) -> Unit,
    groups: List<ProviderGroup> = catalog.groups,
    /** True shows the older versions too, under their own small heading. */
    all: Boolean = true,
) {
    for (group in groups) {
        val open = isExpanded(group.slug)
        item(key = "provider:${group.slug}", contentType = "provider") {
            ProviderHeading(group.title.text(), open) { onToggle(group.slug) }
        }
        if (open) {
            // The model that is running now never disappears, however old it is.
            val older = if (all) group.more else group.more.filter { catalog.matches(it, selection.model, selection.provider) }
            val options = group.main + older
            if (options.isEmpty()) item(key = "provider-empty:${group.slug}") {
                Text(
                    stringResource(R.string.model_provider_empty), color = KiroColors.TextSoft,
                    style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(start = 28.dp, top = 8.dp, bottom = 8.dp),
                )
            }
            // Both the provider slug and the model ID can themselves contain colons.
            itemsIndexed(options, key = { _, it -> "model:${group.slug.length}:${group.slug}:${it.id}" }, contentType = { _, _ -> "model" }) { i, option ->
                if (all && i == group.main.size && i > 0) {
                    Text(
                        stringResource(R.string.model_older), color = KiroColors.TextSoft, style = MaterialTheme.typography.labelLarge,
                        modifier = Modifier.padding(start = 28.dp, top = 12.dp, bottom = 4.dp).semantics { heading() },
                    )
                }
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

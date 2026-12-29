package app.kiro.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.kiro.Contact
import app.kiro.R
import app.kiro.i18n.text
import app.kiro.protocol.CatalogState
import app.kiro.protocol.ModelNames
import app.kiro.protocol.ModelOption
import app.kiro.protocol.ModelSelection

/** Small pill in the chat header: current model and thinking depth; tap opens [ModelSheet]. */
@Composable
fun ModelChip(text: String, tint: androidx.compose.ui.graphics.Color, onClick: () -> Unit, modifier: Modifier = Modifier) {
    Row(
        modifier.background(KiroColors.SurfaceHigh, RoundedCornerShape(50)).clickable(onClick = onClick).padding(horizontal = 12.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(7.dp).background(tint, RoundedCornerShape(4.dp)))
        Text(text, color = KiroColors.Text, style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(start = 7.dp))
    }
}

/**
 * Model and thinking depth for this chat. [selection] is what the chat shows now (confirmed values with unconfirmed
 * picks on top). Opening the sheet asks the host to refresh the catalogue; the cached list stays visible meanwhile.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ModelSheet(
    contact: Contact,
    catalogState: CatalogState,
    selection: ModelSelection,
    pendingNote: Boolean,
    onPickModel: (ModelOption) -> Unit,
    onPickEffort: (String) -> Unit,
    onRefresh: () -> Unit,
    onDismiss: () -> Unit,
) {
    LaunchedEffect(contact.profile) { onRefresh() }
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = KiroColors.Ground,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        ModelSheetContent(contact, catalogState, selection, pendingNote, onPickModel, onPickEffort, onRefresh, allowFullCatalog = true)
    }
}

/** The sheet's scrollable body also serves the live model settings, without the chat-only catalogue switch. */
@Composable
fun ModelSheetContent(
    contact: Contact,
    catalogState: CatalogState,
    selection: ModelSelection,
    pendingNote: Boolean,
    onPickModel: (ModelOption) -> Unit,
    onPickEffort: (String) -> Unit,
    onRetry: () -> Unit,
    title: String = stringResource(R.string.model_title, contact.name),
    hint: String = stringResource(R.string.model_hint),
    defaultLabel: String = stringResource(R.string.model_default_for, contact.name),
    efforts: List<String> = ModelNames.efforts,
    allowFullCatalog: Boolean = false,
) {
    // This visit only. The quick picker and all other callers continue to use the saved offer.
    var showAll by remember(contact.profile) { mutableStateOf(false) }
    val fullCatalog = catalogState.fullCatalog.takeIf { allowFullCatalog }
    val catalog = if (showAll) fullCatalog ?: catalogState.catalog else catalogState.catalog
    var expanded by remember(contact.profile) { mutableStateOf(emptySet<String>()) }
    var older by remember(contact.profile) { mutableStateOf(false) }
    LazyColumn(
        Modifier.fillMaxWidth(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        item(key = "intro") {
            Column {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(title, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                    if (catalogState.loading) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = KiroColors.Accent)
                }
                Text(hint, color = KiroColors.TextSoft, style = MaterialTheme.typography.labelMedium)
                if (pendingNote) {
                    Text(stringResource(R.string.model_pending), color = KiroColors.Accent, style = MaterialTheme.typography.labelMedium, modifier = Modifier.padding(top = 4.dp))
                }
            }
        }
        catalogState.error?.let { error ->
            item(key = "error") {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(error.text(), color = KiroColors.Danger, style = MaterialTheme.typography.labelLarge, modifier = Modifier.weight(1f))
                    TextButton(onClick = onRetry) { Text(stringResource(R.string.ui_retry)) }
                }
            }
        }
        if (fullCatalog != null) {
            item(key = "show-all") {
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 48.dp)
                        .toggleable(value = showAll, role = Role.Switch, onValueChange = { showAll = it })
                        .padding(vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(stringResource(R.string.model_show_all_providers), style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
                    Switch(checked = showAll, onCheckedChange = null)
                }
            }
            if (showAll) item(key = "catalog-source") {
                Text(stringResource(R.string.model_all_providers_note), color = KiroColors.TextSoft, style = MaterialTheme.typography.labelMedium)
            }
        }
        catalog?.default?.let { option ->
            item(key = "default") {
                KiroDivider()
                ModelOptionRow(defaultLabel, catalog.matches(option, selection.model, selection.provider), subtitle = option.name.text()) { onPickModel(option) }
            }
        }
        // Reasoning stays near the top rather than after a potentially very long provider group.
        item(key = "effort") {
            Column(Modifier.padding(vertical = 8.dp)) {
                Text(stringResource(R.string.model_effort_title), style = MaterialTheme.typography.titleSmall)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    (if (selection.effort == ModelNames.EFFORT_OFF) ModelNames.liveEfforts else efforts).forEach { effort ->
                        FilterChip(
                            selected = selection.effort == effort,
                            onClick = { onPickEffort(effort) },
                            label = { Text(ModelNames.effortChoiceLabel(effort).text()) },
                        )
                    }
                }
            }
        }
        if (catalog == null && catalogState.error == null) {
            item(key = "loading") {
                Text(stringResource(R.string.model_loading), color = KiroColors.TextSoft, modifier = Modifier.padding(vertical = 12.dp))
            }
        } else if (catalog != null) {
            if (catalog.groups.isEmpty()) item(key = "empty") {
                Text(stringResource(R.string.model_catalog_empty), color = KiroColors.TextSoft, modifier = Modifier.padding(vertical = 12.dp))
            }
            if (catalog.groups.isNotEmpty()) item(key = "age") { ModelAgeTabs(older) { older = it } }
            modelProviderRows(
                catalog, selection, isExpanded = { it in expanded },
                onToggle = { expanded = if (it in expanded) expanded - it else expanded + it },
                onPick = onPickModel, all = older,
            )
        }
    }
}

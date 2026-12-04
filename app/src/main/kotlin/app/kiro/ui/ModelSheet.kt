package app.kiro.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.kiro.Contact
import app.kiro.protocol.CatalogState
import app.kiro.protocol.ModelCatalog
import app.kiro.protocol.ModelNames
import app.kiro.protocol.ModelOption
import app.kiro.protocol.ModelSelection

/** Small pill in the chat header: current model and thinking depth; tap opens [ModelSheet]. */
@Composable
fun ModelChip(text: String, tint: androidx.compose.ui.graphics.Color, onClick: () -> Unit, modifier: Modifier = Modifier) {
    Row(
        modifier.background(KiroColors.SurfaceHigh, RoundedCornerShape(14.dp)).clickable(onClick = onClick).padding(horizontal = 12.dp, vertical = 5.dp),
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
        containerColor = KiroColors.Surface,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        ModelSheetContent(contact, catalogState, selection, pendingNote, onPickModel, onPickEffort, onRefresh)
    }
}

/** The sheet's body, separate from the window so it can be tested and previewed on its own. */
@Composable
fun ModelSheetContent(
    contact: Contact,
    catalogState: CatalogState,
    selection: ModelSelection,
    pendingNote: Boolean,
    onPickModel: (ModelOption) -> Unit,
    onPickEffort: (String) -> Unit,
    onRetry: () -> Unit,
) {
    val catalog = catalogState.catalog
    var expanded by remember { mutableStateOf(setOf<String>()) }
    Column(Modifier.padding(horizontal = 16.dp)) {
        Row(Modifier.fillMaxWidth().padding(bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Modell – ${contact.name}", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
            if (catalogState.loading) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = KiroColors.Orange)
        }
        Text("Gilt nur für dieses Gespräch.", color = KiroColors.TextDim, style = MaterialTheme.typography.labelMedium)
        if (pendingNote) {
            Text("Vorgemerkt – wird nach der Antwort übernommen.", color = KiroColors.OrangeSoft, style = MaterialTheme.typography.labelMedium, modifier = Modifier.padding(top = 4.dp))
        }
        catalogState.error?.let {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(it, color = KiroColors.Danger, style = MaterialTheme.typography.labelLarge, modifier = Modifier.weight(1f))
                TextButton(onClick = onRetry) { Text("Erneut versuchen") }
            }
        }
        if (catalog == null) {
            if (!catalogState.loading && catalogState.error == null) Text("Modelle werden geladen …", color = KiroColors.TextDim, modifier = Modifier.padding(vertical = 16.dp))
        }
        LazyColumn(Modifier.padding(top = 8.dp, bottom = 12.dp)) {
            if (catalog != null) {
                catalog.default?.let { d ->
                    item(key = "default") {
                        ModelRow("Standard für ${contact.name}", d.name, catalog.matches(d, selection.model, selection.provider)) { onPickModel(d) }
                        HorizontalDivider(color = KiroColors.Outline)
                    }
                }
                catalog.groups.forEach { g ->
                    item(key = "h:${g.slug}") {
                        Text(g.title, color = KiroColors.OrangeSoft, style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(top = 14.dp, bottom = 2.dp))
                    }
                    g.main.forEach { o ->
                        item(key = "m:${o.provider}:${o.id}") { ModelRow(o.name, null, catalog.matches(o, selection.model, selection.provider)) { onPickModel(o) } }
                    }
                    if (g.more.isNotEmpty()) {
                        val open = g.slug in expanded
                        item(key = "w:${g.slug}") {
                            TextButton(onClick = { expanded = if (open) expanded - g.slug else expanded + g.slug }) {
                                Text(if (open) "Weitere ausblenden" else "Weitere (${g.more.size})")
                            }
                        }
                        if (open) g.more.forEach { o ->
                            item(key = "x:${o.provider}:${o.id}") { ModelRow(o.name, null, catalog.matches(o, selection.model, selection.provider)) { onPickModel(o) } }
                        }
                    }
                }
            }
            item(key = "effort") {
                Column(Modifier.padding(top = 16.dp)) {
                    Text("Denktiefe", style = MaterialTheme.typography.titleSmall)
                    Row(Modifier.padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        ModelNames.efforts.forEach { e ->
                            FilterChip(
                                selected = selection.effort == e,
                                onClick = { onPickEffort(e) },
                                label = { Text(ModelNames.effortChoiceLabel(e)) },
                                colors = FilterChipDefaults.filterChipColors(selectedContainerColor = KiroColors.UserBubble, selectedLabelColor = KiroColors.OnUser),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ModelRow(title: String, subtitle: String?, active: Boolean, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 11.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, color = if (active) KiroColors.Orange else KiroColors.Text, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (subtitle != null) Text(subtitle, color = KiroColors.TextDim, style = MaterialTheme.typography.labelMedium)
        }
        if (active) Icon(Icons.Default.Check, contentDescription = "Aktiv", tint = KiroColors.Orange)
    }
}

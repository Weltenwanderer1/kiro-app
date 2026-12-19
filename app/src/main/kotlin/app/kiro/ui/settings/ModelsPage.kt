package app.kiro.ui.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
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
import app.kiro.protocol.AgentModelInfo
import app.kiro.protocol.ChatOffer
import androidx.compose.runtime.LaunchedEffect
import app.kiro.protocol.ModelCatalog
import app.kiro.protocol.ModelNames
import app.kiro.protocol.ModelOption
import app.kiro.protocol.ModelsController
import app.kiro.ui.Avatar
import app.kiro.ui.KiroColors
import app.kiro.ui.KiroDivider
import app.kiro.ui.SecondaryButton
import androidx.compose.runtime.collectAsState

/** What the Models page needs: the server it talks to (named in the header), the agents, and the controller that holds the state. */
class ModelsPageUi(
    val serverLabel: String,
    val agents: List<Contact>,
    val controller: ModelsController,
    /** 0.13 "Offer in chat" of this server (as stored; a pending decision of the update is shown resolved). */
    val chatOffer: ChatOffer = ChatOffer.DEFAULT,
    /** A switch changed: the new offer of this server (stored per server, applied to the chat at once). */
    val onChatOffer: ((ChatOffer) -> Unit)? = null,
)

/** The friendly "Model · Provider" line of an agent's default (blank while nothing is known). */
internal fun modelLine(info: AgentModelInfo, notSet: String): String {
    if (!info.isSet) return notSet
    val provider = ModelCatalog.ALLOWED_PROVIDERS[info.provider]?.text() ?: info.provider.ifBlank { null }
    return listOfNotNull(ModelNames.plainName(info.model), provider).joinToString(" · ")
}

/** "Models": the default model of every agent of the active server; a tap picks another one (new conversations only). */
@Composable
fun ModelsPageContent(ui: ModelsPageUi) {
    val s by ui.controller.state.collectAsState()
    val notSet = stringResource(R.string.st_models_not_set)
    Text(stringResource(R.string.st_models_server, ui.serverLabel), style = MaterialTheme.typography.titleSmall)
    SettingNote(stringResource(R.string.st_models_note))
    s.outcome?.let { o -> ModelOutcomeLine(o, ui) }
    if (s.loading && s.rows.all { it.info == null && it.problem == null }) {
        CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp, color = KiroColors.Accent)
    }
    ui.agents.forEach { agent ->
        val row = s.rows.firstOrNull { it.profile == agent.profile }
        Row(
            Modifier.fillMaxWidth().heightIn(min = 56.dp).clickable(role = Role.Button) {
                if (row?.info == null && row?.problem != null) ui.controller.load(ui.agents.map { it.profile }) else ui.controller.openPicker(agent.profile)
            },
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Avatar(agent.initial, agent.color, size = 36.dp)
            Column(Modifier.weight(1f).padding(vertical = 8.dp)) {
                Text(agent.name, style = MaterialTheme.typography.bodyLarge)
                when {
                    row?.info != null -> Text(modelLine(row.info!!, notSet), color = KiroColors.TextSoft, style = MaterialTheme.typography.labelMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    row?.problem != null -> Text(adminProblemText(row.problem!!), color = KiroColors.Danger, style = MaterialTheme.typography.labelMedium)
                    else -> Text(stringResource(R.string.model_loading), color = KiroColors.TextDim, style = MaterialTheme.typography.labelMedium)
                }
            }
        }
        KiroDivider()
    }

    if (ui.onChatOffer != null) OfferInChat(ui, s.offer)

    s.picker?.let { p -> ModelPickerSheet(ui, p, s.rows.firstOrNull { it.profile == p.profile }?.info) }
    s.confirm?.let { c -> ModelConfirmDialog(ui, c, working = s.working) }
}

/**
 * 0.13 "Offer in chat": one switch per authenticated provider of the server. What is switched on is what the chat's model sheet, the
 * quick picker and its recommendation offer on this server. Changing it never touches the server.
 */
@Composable
private fun OfferInChat(ui: ModelsPageUi, offer: ModelsController.OfferProviders?) {
    val profile = ui.agents.firstOrNull()?.profile ?: "default"
    LaunchedEffect(ui.controller, profile) { ui.controller.loadOfferProviders(profile) }
    SettingsGroupLabel(stringResource(R.string.st_offer_title))
    SettingNote(stringResource(R.string.st_offer_note))
    val groups = offer?.groups.orEmpty()
    val problem = offer?.problem
    when {
        groups.isEmpty() && (offer == null || offer.loading) -> CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp, color = KiroColors.Accent)
        groups.isEmpty() && problem != null -> Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(adminProblemText(problem), color = KiroColors.Danger, style = MaterialTheme.typography.labelLarge, modifier = Modifier.weight(1f))
            TextButton(onClick = { ui.controller.loadOfferProviders(profile) }) { Text(stringResource(R.string.ui_retry)) }
        }
        groups.isEmpty() -> SettingNote(stringResource(R.string.st_offer_none))
        else -> {
            val resolved = ui.chatOffer.resolve(groups.map { it.slug })
            groups.forEach { g ->
                SettingToggleRow(g.title.text(), null, resolved.allows(g.slug), onChange = { on -> ui.onChatOffer?.invoke(resolved.with(g.slug, on)) })
            }
        }
    }
}

@Composable
private fun ModelOutcomeLine(o: ModelsController.Outcome, ui: ModelsPageUi) {
    when (o) {
        is ModelsController.Outcome.Saved -> {
            val agent = ui.agents.firstOrNull { it.profile == o.profile }?.name ?: o.profile
            val shown = o.info?.takeIf { it.isSet }?.let { ModelNames.plainName(it.model) } ?: ModelNames.plainName(o.option.id)
            Text(stringResource(R.string.st_models_saved, agent, shown), color = KiroColors.Ok, style = MaterialTheme.typography.bodyMedium)
        }
        is ModelsController.Outcome.Failed -> Text(adminProblemText(o.problem), color = KiroColors.Danger, style = MaterialTheme.typography.bodyMedium)
        is ModelsController.Outcome.Locked -> Text(stringResource(R.string.st_locked), color = KiroColors.Warn, style = MaterialTheme.typography.bodyMedium)
    }
}

/** The two questions: the plain one every time, then the server's own warning for an expensive model. */
@Composable
private fun ModelConfirmDialog(ui: ModelsPageUi, c: ModelsController.Confirm, working: Boolean) {
    val agent = ui.agents.firstOrNull { it.profile == c.profile }?.name ?: c.profile
    val modelName = c.option.name.text()
    when (c) {
        is ModelsController.Confirm.Apply -> AlertDialog(
            onDismissRequest = { if (!working) ui.controller.cancelConfirm() },
            title = { Text(stringResource(R.string.st_models_confirm_title)) },
            text = { Text(stringResource(R.string.st_models_confirm_text, agent, ui.serverLabel, modelName)) },
            confirmButton = { TextButton(onClick = ui.controller::confirm, enabled = !working) { Text(stringResource(R.string.ui_save)) } },
            dismissButton = { TextButton(onClick = ui.controller::cancelConfirm, enabled = !working) { Text(stringResource(R.string.ui_cancel)) } },
        )
        is ModelsController.Confirm.Expensive -> AlertDialog(
            onDismissRequest = { if (!working) ui.controller.cancelConfirm() },
            title = { Text(stringResource(R.string.st_models_expensive_title)) },
            text = { Text(c.message.ifBlank { stringResource(R.string.st_models_expensive_fallback) }) },
            confirmButton = { TextButton(onClick = ui.controller::confirm, enabled = !working) { Text(stringResource(R.string.st_models_expensive_yes)) } },
            dismissButton = { TextButton(onClick = ui.controller::cancelConfirm, enabled = !working) { Text(stringResource(R.string.ui_cancel)) } },
        )
    }
}

/**
 * The picker of one agent: providers as sections, models as rows, the current one marked, a search field and "Refresh". Choosing a
 * row sends nothing; the confirmation dialog does the asking.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ModelPickerSheet(ui: ModelsPageUi, picker: ModelsController.Picker, current: AgentModelInfo?) {
    val agent = ui.agents.firstOrNull { it.profile == picker.profile }?.name ?: picker.profile
    var query by remember { mutableStateOf("") }
    var expanded by remember { mutableStateOf(setOf<String>()) }
    val catalog = picker.catalog
    ModalBottomSheet(
        onDismissRequest = ui.controller::closePicker,
        containerColor = KiroColors.Ground,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        Column(Modifier.padding(horizontal = 16.dp)) {
            Row(Modifier.fillMaxWidth().padding(bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.st_models_picker_title, agent), style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                if (picker.loading) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = KiroColors.Accent)
            }
            SettingNote(stringResource(R.string.st_models_note))
            picker.problem?.let { p ->
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(adminProblemText(p), color = KiroColors.Danger, style = MaterialTheme.typography.labelLarge, modifier = Modifier.weight(1f))
                    TextButton(onClick = ui.controller::refreshPicker) { Text(stringResource(R.string.ui_retry)) }
                }
            }
            OutlinedTextField(
                value = query, onValueChange = { query = it }, singleLine = true,
                label = { Text(stringResource(R.string.st_models_search)) },
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
            )
            SecondaryButton(onClick = ui.controller::refreshPicker, enabled = !picker.loading, modifier = Modifier.padding(top = 8.dp)) { Text(stringResource(R.string.st_models_refresh)) }
            val needle = query.trim().lowercase()
            LazyColumn(Modifier.padding(top = 8.dp, bottom = 12.dp)) {
                if (catalog != null) {
                    var shownAny = false
                    catalog.groups.forEach { g ->
                        val all = g.main + g.more
                        val hits = if (needle.isEmpty()) null else all.filter { o -> o.id.lowercase().contains(needle) || o.name.text().lowercase().contains(needle) }
                        if (hits != null && hits.isEmpty()) return@forEach
                        shownAny = true
                        item(key = "h:${g.slug}") {
                            Text(g.title.text(), color = KiroColors.Accent, style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(top = 14.dp, bottom = 2.dp))
                        }
                        val open = g.slug in expanded
                        val rows = hits ?: if (open) all else g.main
                        rows.forEach { o ->
                            item(key = "m:${o.provider}:${o.id}") {
                                PickRow(o.name.text(), catalog.matches(o, current?.model, current?.provider.orEmpty().ifBlank { null })) { ui.controller.pick(o) }
                            }
                        }
                        if (hits == null && g.more.isNotEmpty()) item(key = "w:${g.slug}") {
                            TextButton(onClick = { expanded = if (open) expanded - g.slug else expanded + g.slug }) {
                                Text(if (open) stringResource(R.string.model_more_hide) else stringResource(R.string.model_more, g.more.size))
                            }
                        }
                    }
                    if (!shownAny && !picker.loading) item(key = "none") {
                        Text(stringResource(R.string.st_models_empty), color = KiroColors.TextDim, modifier = Modifier.padding(vertical = 16.dp))
                    }
                } else if (!picker.loading && picker.problem == null) {
                    item(key = "loading") { Text(stringResource(R.string.model_loading), color = KiroColors.TextDim, modifier = Modifier.padding(vertical = 16.dp)) }
                }
            }
        }
    }
}

@Composable
private fun PickRow(title: String, active: Boolean, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onClick).padding(vertical = 11.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(title, color = if (active) KiroColors.Accent else KiroColors.Text, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        if (active) Icon(Icons.Default.Check, contentDescription = stringResource(R.string.model_active), tint = KiroColors.Accent)
    }
}

// Used by the main page for the summary line.
internal fun ModelsController.State.defaultSummary(defaultProfile: String, notSet: String): String? =
    rows.firstOrNull { it.profile == defaultProfile }?.info?.let { modelLine(it, notSet) }

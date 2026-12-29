package app.kiro.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.background as bg
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import app.kiro.R
import app.kiro.i18n.Lang
import app.kiro.ui.KiroColors
import app.kiro.ui.SecondaryButton
import app.kiro.ui.UpdateText
import app.kiro.ui.UpdateUi

/** The pages of the settings. [key] is what survives rotation; unknown keys open the main page. */
enum class SettingsDest(val key: String) {
    Main("main"), Models("models"), Keys("keys"), ProviderSignIn("provider-sign-in"), Agents("agents"),
    Chat("chat"), Scheduled("scheduled"),
    Voice("voice"), Wake("wake"),
    Notifications("notifications"), Actions("actions"),
    Security("security"), Language("language"), Updates("updates"), About("about");

    companion object {
        fun of(key: String) = entries.firstOrNull { it.key == key } ?: Main
    }
}

/**
 * The settings (0.12): a full screen with groups instead of one long sheet. System back and the arrow go up one level; from the main
 * page they close it ([onDismiss]). Rows of the pages that need the server (Models, API keys, Agents) say "Offline" and do nothing
 * while [online] is false. Every setting that was in the sheet lives on exactly one page and behaves as before.
 */
@Composable
fun SettingsScreen(
    serverUrl: String,
    username: String,
    lockEnabled: Boolean,
    lockAvailable: Boolean,
    version: String,
    onLockChange: (Boolean) -> Unit,
    onLogout: () -> Unit,
    onDismiss: () -> Unit,
    online: Boolean = true,
    push: PushSettingsUi? = null,
    actions: ActionSettingsUi? = null,
    wake: WakeSettingsUi? = null,
    updates: UpdateUi? = null,
    assist: AssistSettingsUi? = null,
    chat: ChatDisplaySettingsUi? = null,
    speech: SpeechSettingsUi? = null,
    liveModel: LiveModelSettingsUi? = null,
    voiceChoice: VoiceChoiceUi? = null,
    scheduled: ScheduledSettingsUi? = null,
    agents: AgentSettingsUi? = null,
    servers: ServersEntry? = null,
    models: ModelsPageUi? = null,
    keys: KeysPageUi? = null,
    startAt: SettingsDest = SettingsDest.Main,
    providerSignIn: ProviderSignInUi? = null,
) {
    var destKey by rememberSaveable { mutableStateOf(startAt.key) }
    val dest = SettingsDest.of(destKey)
    var confirmLogout by remember { mutableStateOf(false) }
    fun go(d: SettingsDest) { destKey = d.key }
    val back = { if (dest == SettingsDest.Main) onDismiss() else go(SettingsDest.Main) }
    val on = stringResource(R.string.st_on)
    val off = stringResource(R.string.st_off)
    val offline = stringResource(R.string.st_offline)
    val modelsState = models?.controller?.state?.collectAsState()?.value
    val keysState = keys?.controller?.state?.collectAsState()?.value
    val modelsSummary = modelsState?.defaultSummary(agents0(models), stringResource(R.string.st_models_not_set)) ?: stringResource(R.string.st_models_summary)
    val keysSummary = keysState?.takeIf { it.providers.isNotEmpty() }?.let { pluralStringResource(R.plurals.st_keys_count, it.setCount, it.setCount) } ?: stringResource(R.string.st_keys_summary)

    when (dest) {
        SettingsDest.Main -> SettingsPage(stringResource(R.string.settings_title), onDismiss) {
            ServerHeader(serverUrl, username, servers)

            SettingsGroupLabel(stringResource(R.string.st_group_hermes))
            if (models != null) SettingsNavRow(stringResource(R.string.st_models_title), if (online) modelsSummary else offline, { go(SettingsDest.Models) }, enabled = online)
            if (keys != null) SettingsNavRow(stringResource(R.string.st_keys_title), if (online) keysSummary else offline, { go(SettingsDest.Keys) }, enabled = online)
            if (providerSignIn != null) SettingsNavRow(stringResource(R.string.oauth_title), if (online) stringResource(R.string.oauth_summary) else offline,
                { go(SettingsDest.ProviderSignIn) }, enabled = online)
            if (agents != null) SettingsNavRow(stringResource(R.string.settings_agents_title), if (online) agents.assistantName.ifBlank { stringResource(R.string.st_agents_summary) } else offline, { go(SettingsDest.Agents) }, enabled = online)

            SettingsGroupLabel(stringResource(R.string.st_group_chat))
            if (chat != null) SettingsNavRow(stringResource(R.string.st_chat_title), stringResource(R.string.settings_tool_calls_title) + " · " + if (chat.showToolCalls) on else off, { go(SettingsDest.Chat) })
            if (scheduled != null) SettingsNavRow(stringResource(R.string.home_menu_scheduled), scheduledSummary(scheduled), { go(SettingsDest.Scheduled) })

            SettingsGroupLabel(stringResource(R.string.st_group_voice))
            if (speech != null || liveModel != null || voiceChoice != null) SettingsNavRow(stringResource(R.string.st_voice_title), stringResource(R.string.st_voice_summary), { go(SettingsDest.Voice) })
            if (wake != null || assist != null) SettingsNavRow(stringResource(R.string.st_wake_title), if (wake != null) (if (wake.enabled) on else off) else stringResource(R.string.settings_assist_title), { go(SettingsDest.Wake) })

            SettingsGroupLabel(stringResource(R.string.st_group_phone))
            if (push != null) SettingsNavRow(stringResource(R.string.st_notifications_title), if (push.enabled) on else off, { go(SettingsDest.Notifications) })
            if (actions != null) SettingsNavRow(stringResource(R.string.settings_actions_title), if (actions.enabled) on else off, { go(SettingsDest.Actions) })

            SettingsGroupLabel(stringResource(R.string.st_group_app))
            SettingsNavRow(stringResource(R.string.st_security_title), if (lockEnabled && lockAvailable) on else off, { go(SettingsDest.Security) })
            SettingsNavRow(stringResource(R.string.language_title), languageName(), { go(SettingsDest.Language) })
            if (updates != null) SettingsNavRow(stringResource(R.string.update_settings_title), UpdateText.line(updates.state, updates.lastCheckAtMs), { go(SettingsDest.Updates) })
            SettingsNavRow(stringResource(R.string.st_about_title), version, { go(SettingsDest.About) })

            SecondaryButton(onClick = { confirmLogout = true }, modifier = Modifier.fillMaxWidth().padding(top = 16.dp)) { Text(stringResource(R.string.settings_logout)) }
        }
        SettingsDest.Models -> SettingsPage(stringResource(R.string.st_models_title), back) { if (models != null) ModelsPageContent(models) }
        SettingsDest.Keys -> SettingsPage(stringResource(R.string.st_keys_title), back) { if (keys != null) KeysPageContent(keys) }
        SettingsDest.ProviderSignIn -> SettingsPage(stringResource(R.string.oauth_title), back) {
            if (providerSignIn != null) androidx.compose.runtime.key(providerSignIn.controller) {
                ProviderSignInContent(providerSignIn, online)
            }
        }
        SettingsDest.Agents -> SettingsPage(stringResource(R.string.settings_agents_title), back) { if (agents != null) AgentSettings(agents) }
        SettingsDest.Chat -> SettingsPage(stringResource(R.string.st_chat_title), back) { if (chat != null) ChatDisplaySettings(chat) }
        SettingsDest.Scheduled -> SettingsPage(stringResource(R.string.home_menu_scheduled), back) { if (scheduled != null) ScheduledSettings(scheduled) }
        SettingsDest.Voice -> SettingsPage(stringResource(R.string.st_voice_title), back) { VoicePageContent(speech, liveModel, voiceChoice) }
        SettingsDest.Wake -> SettingsPage(stringResource(R.string.st_wake_title), back) {
            if (wake != null) WakeSettings(wake)
            if (assist != null) AssistSettings(assist)
        }
        SettingsDest.Notifications -> SettingsPage(stringResource(R.string.st_notifications_title), back) { if (push != null) PushSettings(push) }
        SettingsDest.Actions -> SettingsPage(stringResource(R.string.settings_actions_title), back) { if (actions != null) ActionSettings(actions) }
        SettingsDest.Security -> SettingsPage(stringResource(R.string.st_security_title), back) { SecurityPageContent(lockEnabled, lockAvailable, onLockChange) }
        SettingsDest.Language -> SettingsPage(stringResource(R.string.language_title), back) { LanguageSetting() }
        SettingsDest.Updates -> SettingsPage(stringResource(R.string.update_settings_title), back) { if (updates != null) UpdateSettings(updates) }
        SettingsDest.About -> SettingsPage(stringResource(R.string.st_about_title), back) { AboutPageContent(version) }
    }

    if (confirmLogout) {
        AlertDialog(
            onDismissRequest = { confirmLogout = false },
            title = { Text(stringResource(R.string.settings_logout_title)) },
            text = { Text(stringResource(R.string.settings_logout_text)) },
            confirmButton = { TextButton(onClick = { confirmLogout = false; onLogout() }) { Text(stringResource(R.string.settings_logout)) } },
            dismissButton = { TextButton(onClick = { confirmLogout = false }) { Text(stringResource(R.string.ui_cancel)) } },
        )
    }
}


/** The language row's summary: the name of the chosen language (or "System default"). */
@Composable
private fun languageName(): String = stringResource(languageNameRes(Lang.current))

/**
 * The card at the top: the active server's name, its address and the user. With several servers it says how many and a tap opens
 * the servers screen; with one it looks like the row it replaces.
 */
@Composable
private fun ServerHeader(serverUrl: String, username: String, servers: ServersEntry?) {
    val shape = RoundedCornerShape(12.dp)
    Column(
        Modifier.fillMaxWidth().bg(KiroColors.Surface, shape)
            .then(if (servers != null) Modifier.clickable(role = Role.Button, onClick = servers.onOpen) else Modifier)
            .padding(horizontal = 16.dp, vertical = 12.dp),
    ) {
        Text(stringResource(R.string.servers_title), color = KiroColors.TextDim, style = MaterialTheme.typography.labelMedium)
        if (servers != null) {
            Text(
                if (servers.count > 1) stringResource(R.string.servers_row_hint, servers.activeLabel, servers.count) else servers.activeLabel,
                style = MaterialTheme.typography.titleSmall,
            )
        }
        Row { Text(serverUrl, color = KiroColors.TextSoft, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis) }
        Text(username.ifBlank { "–" }, color = KiroColors.TextDim, style = MaterialTheme.typography.labelMedium)
    }
}

/** The default agent of the models page (the first one the app lists). */
private fun agents0(models: ModelsPageUi?): String = models?.agents?.firstOrNull()?.profile.orEmpty()

package app.kiro.ui.settings

import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.graphics.Color
import androidx.test.core.app.ApplicationProvider
import app.kiro.Contact
import app.kiro.R
import app.kiro.protocol.AdminException
import app.kiro.protocol.AdminFailure
import app.kiro.protocol.AgentModelInfo
import app.kiro.protocol.EnvRow
import app.kiro.protocol.KeyCheck
import app.kiro.protocol.KeysController
import app.kiro.protocol.ModelCatalog
import app.kiro.protocol.ModelSetResult
import app.kiro.protocol.ModelsController
import app.kiro.protocol.ProviderGroup
import app.kiro.protocol.ModelOption
import app.kiro.protocol.Secret
import app.kiro.protocol.ServerAdminBackend
import app.kiro.protocol.verbatim
import app.kiro.ui.KiroTheme
import app.kiro.ui.UpdateUi
import app.kiro.update.UpdateState
import app.kiro.voice.local.SpeechMode
import app.kiro.voice.local.SpeechModels
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 0.12 settings: the main page and every sub-page open and come back; the Models and API keys pages against a fake server. Texts are
 * read from the resources of the test device (German), so a renamed string does not hide a missing page.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "de-w411dp-h1100dp-xxhdpi")
class SettingsScreenTest {
    @get:Rule val compose = createAndroidComposeRule<androidx.activity.ComponentActivity>()
    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val claude = "claude-subscription-directsdk-experimental"
    private val secret = "sk-test-DO-NOT-LEAK-12345"

    @After fun tearDown() = scope.cancel()

    private fun s(id: Int, vararg a: Any) = ctx.getString(id, *a)
    private fun shown(text: String) = compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()
    private fun shownExact(text: String) = compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()

    private val agents = listOf(
        Contact("default", "Kiro", 0, Color.Blue),
        Contact("willie", "Willie", 0, Color.Red),
    )

    private class Fake : ServerAdminBackend {
        val calls = CopyOnWriteArrayList<String>()
        val info = mutableMapOf("default" to AgentModelInfo("claude-sonnet-5-5[1m]", "claude-subscription-directsdk-experimental", null), "willie" to AgentModelInfo("", "", null))
        var setAnswers = ArrayDeque<Any>()
        var check: KeyCheck = KeyCheck.Accepted
        var rows = listOf(
            EnvRow("OPENROUTER_API_KEY", true, "sk-or…ab12", "OpenRouter key", "https://openrouter.ai/keys", "provider", true, "openrouter", "OpenRouter", true, false, false, false),
            EnvRow("MISTRAL_API_KEY", false, null, "Mistral key", null, "provider", true, "mistral", "Mistral", true, false, false, false),
        )
        var catalog = ModelCatalog(
            "claude-sonnet-5-5[1m]", "claude-subscription-directsdk-experimental",
            listOf(ProviderGroup("claude-subscription-directsdk-experimental", verbatim("Claude"), listOf(ModelOption("claude-subscription-directsdk-experimental", "claude-opus-5-5[1m]"), ModelOption("claude-subscription-directsdk-experimental", "claude-sonnet-5-5[1m]")), emptyList())),
        )
        override suspend fun modelInfo(profile: String) = info[profile] ?: throw AdminException(AdminFailure.NOT_OFFERED, 404)
        override suspend fun modelOptions(profile: String, refresh: Boolean): ModelCatalog { calls += "options:$profile:$refresh"; return catalog }
        override suspend fun setModel(profile: String, provider: String, model: String, confirmExpensive: Boolean): ModelSetResult {
            calls += "set:$profile:$model:$confirmExpensive"
            val a = setAnswers.removeFirstOrNull() ?: ModelSetResult.Saved
            if (a is Exception) throw a
            if (a == ModelSetResult.Saved) info[profile] = AgentModelInfo(model, provider, null)
            return a as ModelSetResult
        }
        override suspend fun envRows(profile: String): List<EnvRow> { calls += "env:$profile"; return rows }
        override suspend fun validateKey(key: String, value: Secret): KeyCheck { calls += "validate:$key"; return check }
        override suspend fun saveKey(profile: String, key: String, value: Secret) { calls += "save:$profile:$key" }
        override suspend fun removeKey(profile: String, key: String) { calls += "remove:$profile:$key" }
    }

    private fun screen(
        fake: Fake = Fake(), online: Boolean = true, startAt: SettingsDest = SettingsDest.Main,
        lock: (suspend () -> Boolean) = { true },
        models: ModelsController = ModelsController(scope, fake, { lock() }),
        keys: KeysController = KeysController(scope, fake, { lock() }),
        closed: () -> Unit = {},
        chatOffer: app.kiro.protocol.ChatOffer = app.kiro.protocol.ChatOffer.DEFAULT,
        onChatOffer: ((app.kiro.protocol.ChatOffer) -> Unit)? = null,
    ) {
        compose.setContent {
            KiroTheme {
                SettingsScreen(
                    serverUrl = "http://x", username = "u", lockEnabled = true, lockAvailable = true, version = "0.12.0",
                    onLockChange = {}, onLogout = {}, onDismiss = closed, online = online, startAt = startAt,
                    chat = ChatDisplaySettingsUi(true, {}), scheduled = ScheduledSettingsUi(2, true) {},
                    agents = AgentSettingsUi("Kiro", false, {}, {}),
                    push = PushSettingsUi(true, 8766, "ok", true, onEnabled = {}, onPort = {}, onOpenBatterySettings = {}, onOpenNotificationSettings = {}),
                    actions = ActionSettingsUi(true, true, true, false, {}, {}, {}),
                    assist = AssistSettingsUi {},
                    speech = SpeechSettingsUi(SpeechMode.LOCAL, SpeechModels.default.id, 1200, emptyMap(), emptyList(), {}, {}, {}, {}, {}, {}, {}, {}),
                    updates = UpdateUi("0.12.0", UpdateState.Idle, null, {}, {}, {}),
                    servers = ServersEntry("Home", 1) {},
                    models = ModelsPageUi("Home", agents, models, chatOffer, onChatOffer), keys = KeysPageUi("Home", agents, keys),
                )
            }
        }
    }

    // ---- navigation -------------------------------------------------------------------------------------------------------

    @Test
    fun theMainPageHasTheGroupsInOrderAndASummaryUnderEachRow() {
        screen()
        listOf(R.string.st_group_hermes, R.string.st_group_chat, R.string.st_group_voice, R.string.st_group_phone, R.string.st_group_app).forEach {
            assertTrue(ctx.getString(it), shown(s(it)))
        }
        assertTrue(shown(s(R.string.st_models_summary)))
        assertTrue(shown(s(R.string.st_keys_summary)))
        assertTrue("the server header names the server, address and user", shown("Home") && shown("http://x"))
        assertTrue(shown(s(R.string.settings_logout)))
    }

    @Test
    fun everyRowOpensItsPageAndBackComesBackToTheMainPage() {
        val rows = listOf(
            R.string.st_models_title, R.string.st_keys_title, R.string.settings_agents_title,
            R.string.st_chat_title, R.string.home_menu_scheduled,
            R.string.st_voice_title, R.string.st_wake_title,
            R.string.st_notifications_title, R.string.settings_actions_title,
            R.string.st_security_title, R.string.language_title, R.string.update_settings_title, R.string.st_about_title,
        )
        screen()
        for (row in rows) {
            val title = s(row)
            compose.onAllNodesWithText(title)[0].performScrollTo().performClick()
            compose.waitForIdle()
            assertFalse("$title: the main page is gone", shownExact(s(R.string.st_group_hermes)))
            assertTrue("$title: the page opened", shown(title))
            compose.onNodeWithContentDescription(s(R.string.ui_back)).performClick()
            compose.waitForIdle()
            assertTrue("$title: back is the main page", shownExact(s(R.string.st_group_hermes)))
        }
    }

    @Test
    fun backOnTheMainPageClosesTheSettings() {
        var closed = 0
        screen(closed = { closed++ })
        compose.onNodeWithContentDescription(s(R.string.ui_back)).performClick()
        assertEquals(1, closed)
    }

    @Test
    fun theMovedSettingsStillWorkOnTheirPages() {
        screen(startAt = SettingsDest.Security)
        assertTrue(shown(s(R.string.settings_lock_title)))
    }

    @Test
    fun withoutAConnectionTheServerRowsSayOfflineAndDoNothing() {
        screen(online = false)
        assertEquals(3, compose.onAllNodesWithText(s(R.string.st_offline)).fetchSemanticsNodes().size)
        compose.onNodeWithText(s(R.string.st_models_title)).assertIsNotEnabled()
        compose.onNodeWithText(s(R.string.st_keys_title)).assertIsNotEnabled()
        compose.onNodeWithText(s(R.string.st_models_title)).performClick()
        assertTrue("still the main page", shownExact(s(R.string.st_group_hermes)))
        compose.onNodeWithText(s(R.string.st_chat_title)).assertIsEnabled()
    }

    // ---- models -----------------------------------------------------------------------------------------------------------

    private fun openModels(fake: Fake, models: ModelsController = ModelsController(scope, fake)) {
        models.load(agents.map { it.profile })
        screen(fake, startAt = SettingsDest.Models, models = models)
        compose.waitUntil(5_000) { shown("Claude Sonnet 5.5") }
    }

    @Test
    fun theModelsPageNamesTheServerAndListsEveryAgentWithItsModel() {
        openModels(Fake())
        assertTrue(shown(s(R.string.st_models_server, "Home")))
        assertTrue(shown("Kiro") && shown("Willie"))
        assertTrue(shown("Claude Sonnet 5.5"))
        assertTrue("an agent without a model says so", shown(s(R.string.st_models_not_set)))
    }

    @Test
    fun offerInChatHasASwitchPerSignedInProviderAndAPendingServerStartsWithTheOldAllowList() {
        val fake = Fake().apply {
            catalog = catalog.copy(groups = catalog.groups + ProviderGroup("openrouter", verbatim("OpenRouter"), listOf(ModelOption("openrouter", "x/y")), emptyList()))
        }
        var offer = app.kiro.protocol.ChatOffer(app.kiro.protocol.ChatOffer.Base.PENDING)
        val models = ModelsController(scope, fake)
        models.load(agents.map { it.profile })
        screen(fake, startAt = SettingsDest.Models, models = models, chatOffer = offer, onChatOffer = { offer = it })
        compose.waitUntil(5_000) { shownExact("OpenRouter") }
        assertTrue(shown(s(R.string.st_offer_title)))
        assertTrue(fake.calls.contains("options:default:false"))
        val switches = compose.onAllNodes(androidx.compose.ui.test.isToggleable())
        switches[0].assertIsOn() // Claude: allow-listed, signed in
        switches[1].assertIsOff() // OpenRouter: signed in, but not offered on a server from before 0.13
        switches[1].performScrollTo().performClick()
        compose.waitUntil(5_000) { offer.base != app.kiro.protocol.ChatOffer.Base.PENDING }
        assertEquals(app.kiro.protocol.ChatOffer.Base.ALLOW_LIST, offer.base)
        assertTrue(offer.allows("openrouter") && offer.allows(claude) && !offer.allows("nous"))
        assertTrue("nothing is written to the server", fake.calls.none { it.startsWith("set:") || it.startsWith("save:") || it.startsWith("remove:") })
    }

    @Test
    fun pickingAModelAsksFirstAndTheYesSavesAndShowsWhatTheServerAnswered() {
        val fake = Fake()
        openModels(fake)
        compose.onNodeWithText("Kiro").performClick()
        expandClaude()
        compose.waitUntil(5_000) { shown("Claude Opus 5.5") }
        compose.onNodeWithText("Claude Opus 5.5").performClick()
        compose.waitUntil(5_000) { shown(s(R.string.st_models_confirm_title)) }
        assertTrue(shown(s(R.string.st_models_confirm_text, "Kiro", "Home", "Claude Opus 5.5")))
        assertTrue("nothing is sent before the yes", fake.calls.none { it.startsWith("set:") })
        compose.onNodeWithText(s(R.string.ui_save)).performClick()
        compose.waitUntil(5_000) { shown(s(R.string.st_models_saved, "Kiro", "Claude Opus 5.5")) }
        assertEquals(listOf("set:default:claude-opus-5-5[1m]:false"), fake.calls.filter { it.startsWith("set:") })
    }

    @Test
    fun anExpensiveModelAsksASecondTimeWithTheServersWarning() {
        val fake = Fake().apply { setAnswers += ModelSetResult.ConfirmRequired("Costs ten times more."); }
        openModels(fake)
        compose.onNodeWithText("Kiro").performClick()
        expandClaude()
        compose.waitUntil(5_000) { shown("Claude Opus 5.5") }
        compose.onNodeWithText("Claude Opus 5.5").performClick()
        compose.waitUntil(5_000) { shown(s(R.string.st_models_confirm_title)) }
        compose.onNodeWithText(s(R.string.ui_save)).performClick()
        compose.waitUntil(5_000) { shown("Costs ten times more.") }
        compose.onNodeWithText(s(R.string.st_models_expensive_yes)).performClick()
        compose.waitUntil(5_000) { shown(s(R.string.st_models_saved, "Kiro", "Claude Opus 5.5")) }
        assertEquals(listOf("set:default:claude-opus-5-5[1m]:false", "set:default:claude-opus-5-5[1m]:true"), fake.calls.filter { it.startsWith("set:") })
    }

    @Test
    fun aRestartRequiredAnswerShowsTheServersTextAndKeepsTheOldModel() {
        val fake = Fake().apply { setAnswers += AdminException(AdminFailure.RESTART_REQUIRED, 503, "Restart required: please restart.") }
        openModels(fake)
        compose.onNodeWithText("Kiro").performClick()
        expandClaude()
        compose.waitUntil(5_000) { shown("Claude Opus 5.5") }
        compose.onNodeWithText("Claude Opus 5.5").performClick()
        compose.waitUntil(5_000) { shown(s(R.string.st_models_confirm_title)) }
        compose.onNodeWithText(s(R.string.ui_save)).performClick()
        compose.waitUntil(5_000) { shown("Restart required: please restart.") }
        assertEquals("claude-sonnet-5-5[1m]", fake.info.getValue("default").model)
    }

    @Test
    fun aLockedGateSendsNothingAndSaysSo() {
        val fake = Fake()
        openModels(fake, ModelsController(scope, fake, { false }))
        compose.onNodeWithText("Kiro").performClick()
        expandClaude()
        compose.waitUntil(5_000) { shown("Claude Opus 5.5") }
        compose.onNodeWithText("Claude Opus 5.5").performClick()
        compose.waitUntil(5_000) { shown(s(R.string.st_models_confirm_title)) }
        compose.onNodeWithText(s(R.string.ui_save)).performClick()
        compose.waitUntil(5_000) { shown(s(R.string.st_locked)) }
        assertTrue(fake.calls.none { it.startsWith("set:") })
    }

    private fun expandClaude() {
        compose.waitUntil(5_000) { shownExact("Claude") }
        compose.onNodeWithText("Claude Opus 5.5").assertDoesNotExist()
        compose.onNodeWithText("Claude").performClick()
    }

    @Test
    fun searchingFindsAModelInACollapsedProviderWithoutApplyingIt() {
        val option = ModelOption(claude, "example/model-variant")
        val fake = Fake().apply {
            catalog = catalog.copy(groups = catalog.groups.map { it.copy(more = listOf(option)) })
        }
        openModels(fake)
        compose.onNodeWithText("Kiro").performClick()
        compose.waitUntil(5_000) { shownExact("Claude") }
        compose.onNodeWithText(option.id).assertDoesNotExist()
        compose.onNodeWithText(s(R.string.st_models_search)).performTextInput("model-variant")
        compose.onNodeWithText(option.id).assertIsDisplayed()
        compose.onNodeWithText("Claude Opus 5.5").assertDoesNotExist()
        assertTrue(fake.calls.none { it.startsWith("set:") })
    }

    // ---- API keys ---------------------------------------------------------------------------------------------------------

    private fun openKeys(fake: Fake, keys: KeysController = KeysController(scope, fake)) {
        keys.load()
        screen(fake, startAt = SettingsDest.Keys, keys = keys)
        compose.waitUntil(5_000) { shown("OpenRouter") }
    }

    @Test
    fun theKeysPageShowsOnlyTheMaskedPreviewAndWhichProvidersHaveNoKey() {
        openKeys(Fake())
        assertTrue(shown(s(R.string.st_keys_server, "Home")))
        assertTrue(shown(s(R.string.st_keys_set_preview, "sk-or…ab12")))
        assertTrue(shown(s(R.string.st_keys_not_set)))
    }

    @Test
    fun aKeyIsCheckedThenSavedThenTheFieldIsEmptyAndTheValueIsInNoState() {
        val fake = Fake()
        val keys = KeysController(scope, fake)
        openKeys(fake, keys)
        compose.onNodeWithText("Mistral").performClick()
        compose.waitUntil(5_000) { shown(s(R.string.st_keys_field_new)) }
        compose.onNodeWithText(s(R.string.st_keys_field_new)).performTextInput(secret)
        compose.onNode(androidx.compose.ui.test.SemanticsMatcher.keyIsDefined(androidx.compose.ui.semantics.SemanticsProperties.Password)).assertExists() // masked and flagged as a password for accessibility
        compose.onNodeWithText(s(R.string.st_keys_check_save)).performClick()
        compose.waitUntil(5_000) { fake.calls.any { it.startsWith("save:") } }
        assertEquals(listOf("env:default", "validate:MISTRAL_API_KEY", "save:default:MISTRAL_API_KEY"), fake.calls.take(3))
        compose.waitUntil(5_000) { shown(s(R.string.st_keys_saved, "Mistral")) }
        assertFalse("the value is in no state", keys.state.value.toString().contains(secret))
    }

    @Test
    fun aRejectedKeyIsNotSavedAndTheFieldIsAlreadyCleared() {
        val fake = Fake().apply { check = KeyCheck.Rejected("Nope.") }
        openKeys(fake)
        compose.onNodeWithText("Mistral").performClick()
        compose.waitUntil(5_000) { shown(s(R.string.st_keys_field_new)) }
        compose.onNodeWithText(s(R.string.st_keys_field_new)).performTextInput(secret)
        compose.onNodeWithText(s(R.string.st_keys_check_save)).performClick()
        compose.waitUntil(5_000) { shown(s(R.string.st_keys_rejected)) }
        assertTrue(fake.calls.none { it.startsWith("save:") })
        compose.onNodeWithText(s(R.string.st_keys_check_save)).assertIsNotEnabled() // empty again
    }

    @Test
    fun aKeyThatCouldNotBeCheckedCanBeSavedAnywayWithoutTypingItAgain() {
        val fake = Fake().apply { check = KeyCheck.Unchecked }
        openKeys(fake)
        compose.onNodeWithText("Mistral").performClick()
        compose.waitUntil(5_000) { shown(s(R.string.st_keys_field_new)) }
        compose.onNodeWithText(s(R.string.st_keys_field_new)).performTextInput(secret)
        compose.onNodeWithText(s(R.string.st_keys_check_save)).performClick()
        compose.waitUntil(5_000) { shown(s(R.string.st_keys_unchecked)) }
        assertTrue(fake.calls.none { it.startsWith("save:") })
        compose.onNodeWithText(s(R.string.st_keys_save_anyway)).performClick()
        compose.waitUntil(5_000) { fake.calls.any { it.startsWith("save:") } }
    }

    @Test
    fun removingAKeyAsksFirstAndThenClearsIt() {
        val fake = Fake()
        openKeys(fake)
        compose.onNodeWithText("OpenRouter").performClick()
        compose.waitUntil(5_000) { shown(s(R.string.st_keys_remove)) }
        compose.onNodeWithText(s(R.string.st_keys_remove)).performClick()
        compose.waitUntil(5_000) { shown(s(R.string.st_keys_remove_text, "Home", "OPENROUTER_API_KEY")) }
        assertTrue(fake.calls.none { it.startsWith("remove:") })
        compose.onAllNodesWithText(s(R.string.st_keys_remove)).fetchSemanticsNodes().let { assertTrue(it.size >= 2) }
        compose.onAllNodesWithText(s(R.string.st_keys_remove))[compose.onAllNodesWithText(s(R.string.st_keys_remove)).fetchSemanticsNodes().size - 1].performClick()
        compose.waitUntil(5_000) { fake.calls.any { it.startsWith("remove:") } }
        assertEquals("remove:default:OPENROUTER_API_KEY", fake.calls.last { it.startsWith("remove:") })
    }

    private fun anthropicRows(primarySet: Boolean) = listOf(
        EnvRow("ANTHROPIC_API_KEY", primarySet, if (primarySet) "sk-ant…a1b2" else null, "Anthropic key", null, "provider", true, "anthropic", "Anthropic", true, false, false, false),
        EnvRow("CLAUDE_CODE_OAUTH_TOKEN", true, "sk-ant-oat…9z", "Claude Code token", null, "provider", true, "anthropic", "Anthropic", false, false, false, false),
    )

    @Test
    fun aProviderSetOnlyByAnOauthTokenSaysSoAndOffersNoRemoveAndNeverDeletesIt() {
        val fake = Fake().apply { rows = anthropicRows(primarySet = false) }
        val keys = KeysController(scope, fake)
        keys.load()
        screen(fake, startAt = SettingsDest.Keys, keys = keys)
        compose.waitUntil(5_000) { shown("Anthropic") }
        assertTrue(shown(s(R.string.st_keys_alias_only)))
        assertFalse("no preview of the token on the row", shown("sk-ant-oat"))
        compose.onNodeWithText("Anthropic").performClick()
        compose.waitUntil(5_000) { shown(s(R.string.st_keys_field_new)) } // nothing of the primary var to replace yet
        assertTrue(shown(s(R.string.st_keys_alias_note, "CLAUDE_CODE_OAUTH_TOKEN")))
        assertTrue("no Remove for a var the app does not manage", compose.onAllNodesWithText(s(R.string.st_keys_remove)).fetchSemanticsNodes().isEmpty())
        assertTrue(fake.calls.none { it.startsWith("remove:") })
    }

    @Test
    fun withoutAProviderPrimaryFlagFromTheServerThereIsNoRemoveAtAllSoNoAliasIsEverDeleted() {
        // an older server: no var carries provider_primary, and the first var of the group is the OAuth token
        val rows = listOf(
            EnvRow("CLAUDE_CODE_OAUTH_TOKEN", true, "sk-ant-oat…9z", "Claude Code token", null, "provider", true, "anthropic", "Anthropic", false, false, false, false),
            EnvRow("ANTHROPIC_API_KEY", true, "sk-ant…a1b2", "Anthropic key", null, "provider", true, "anthropic", "Anthropic", false, false, false, false),
        )
        val fake = Fake().apply { this.rows = rows }
        val keys = KeysController(scope, fake)
        keys.load()
        screen(fake, startAt = SettingsDest.Keys, keys = keys)
        compose.waitUntil(5_000) { shown("Anthropic") }
        compose.onNodeWithText("Anthropic").performClick()
        compose.waitUntil(5_000) { shown(s(R.string.st_keys_field_new)) }
        assertTrue("no Remove when the server names no primary var", compose.onAllNodesWithText(s(R.string.st_keys_remove)).fetchSemanticsNodes().isEmpty())
        assertTrue(fake.calls.none { it.startsWith("remove:") })
    }

    @Test
    fun removeNamesTheVariableAndDeletesOnlyThatOneNotTheOauthTokenNextToIt() {
        val fake = Fake().apply { rows = anthropicRows(primarySet = true) }
        val keys = KeysController(scope, fake)
        keys.load()
        screen(fake, startAt = SettingsDest.Keys, keys = keys)
        compose.waitUntil(5_000) { shown("Anthropic") }
        assertTrue("the row shows the preview of the var Replace writes", shown(s(R.string.st_keys_set_preview, "sk-ant…a1b2")))
        compose.onNodeWithText("Anthropic").performClick()
        compose.waitUntil(5_000) { shown(s(R.string.st_keys_remove)) }
        compose.onNodeWithText(s(R.string.st_keys_remove)).performClick()
        compose.waitUntil(5_000) { shown(s(R.string.st_keys_remove_text, "Home", "ANTHROPIC_API_KEY")) }
        val buttons = compose.onAllNodesWithText(s(R.string.st_keys_remove))
        buttons[buttons.fetchSemanticsNodes().size - 1].performClick()
        compose.waitUntil(5_000) { fake.calls.any { it.startsWith("remove:") } }
        assertEquals(listOf("remove:default:ANTHROPIC_API_KEY"), fake.calls.filter { it.startsWith("remove:") })
    }

    @Test
    fun whenTheLockRefusesTheTypedKeyStaysInTheFieldAndNothingIsSent() {
        val fake = Fake()
        val keys = KeysController(scope, fake, { false })
        openKeys(fake, keys)
        compose.onNodeWithText("Mistral").performClick()
        compose.waitUntil(5_000) { shown(s(R.string.st_keys_field_new)) }
        compose.onNodeWithText(s(R.string.st_keys_field_new)).performTextInput(secret)
        compose.onNodeWithText(s(R.string.st_keys_check_save)).performClick()
        compose.waitUntil(5_000) { shown(s(R.string.st_locked)) }
        assertTrue(fake.calls.none { it.startsWith("validate:") || it.startsWith("save:") })
        // The field is masked (its semantics text is dots), so "still holds the key" is read from the button: it is only enabled for a non-empty field.
        compose.waitUntil(5_000) { runCatching { compose.onNodeWithText(s(R.string.st_keys_check_save)).assertIsEnabled() }.isSuccess }
        compose.onNodeWithText(s(R.string.st_keys_check_save)).assertIsEnabled() // still there to try again
    }

    @Test
    fun theKeySheetsOwnWindowIsExcludedFromAutofill() {
        val fake = Fake()
        openKeys(fake)
        compose.onNodeWithText("Mistral").performClick()
        compose.waitUntil(5_000) { shown(s(R.string.st_keys_field_new)) }
        val wm = Class.forName("android.view.WindowManagerGlobal")
        val global = wm.getMethod("getInstance").invoke(null)
        val f = wm.getDeclaredField("mViews").also { it.isAccessible = true }
        @Suppress("UNCHECKED_CAST") val roots = f.get(global) as List<android.view.View>
        val decor = compose.activity.window.decorView
        fun composeViews(v: android.view.View, out: MutableList<android.view.View>) {
            if (v.javaClass.simpleName == "AndroidComposeView") out += v
            if (v is android.view.ViewGroup) for (i in 0 until v.childCount) composeViews(v.getChildAt(i), out)
        }
        val inSheet = mutableListOf<android.view.View>()
        roots.filter { it !== decor }.forEach { composeViews(it, inSheet) }
        inSheet.retainAll { it.parent?.javaClass?.simpleName == "ModalBottomSheetDialogLayout" } // the sheet, not another popup window
        assertTrue("the sheet has its own window with a compose view", inSheet.isNotEmpty())
        inSheet.forEach { v ->
            var node: android.view.View? = v
            var excluded = false
            while (node != null) {
                if (node.importantForAutofill == android.view.View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS) excluded = true
                node = node.parent as? android.view.View
            }
            assertTrue("autofill ignores the sheet window", excluded)
        }
    }

    @Test
    fun theKeysPageBlocksScreenshotsWhileItIsOpen() {
        val fake = Fake()
        val keys = KeysController(scope, fake)
        keys.load()
        compose.setContent {
            KiroTheme { KeysPageHost(KeysPageUi("Home", agents, keys)) }
        }
        compose.waitUntil(5_000) { shown("OpenRouter") }
        val flags = compose.activity.window.attributes.flags
        assertTrue("FLAG_SECURE", (flags and android.view.WindowManager.LayoutParams.FLAG_SECURE) != 0)
    }
}

/** The keys page alone, in a column, for the test that looks at the window flag. */
@androidx.compose.runtime.Composable
private fun KeysPageHost(ui: KeysPageUi) {
    androidx.compose.foundation.layout.Column { KeysPageContent(ui) }
}

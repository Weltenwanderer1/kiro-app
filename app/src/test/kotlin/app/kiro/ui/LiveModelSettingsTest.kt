package app.kiro.ui

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import app.kiro.data.Settings
import app.kiro.protocol.CatalogState
import app.kiro.protocol.LiveModel
import app.kiro.protocol.LiveModelChoice
import app.kiro.protocol.ModelCatalog
import app.kiro.protocol.ModelOption
import app.kiro.protocol.ProviderGroup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** 0.9 settings: "Modell für Live-Gespräche" - stored per app, offered from the server's list, fall back with a hint. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-xxhdpi")
class LiveModelSettingsTest {
    @get:Rule val rule = createComposeRule()

    private val ctx: Context get() = ApplicationProvider.getApplicationContext()
    private val claude = "claude-subscription-directsdk-experimental"
    private val catalog = ModelCatalog(
        "claude-sonnet-5-5[1m]", claude,
        listOf(
            ProviderGroup(claude, "Claude-Abo", main = listOf("claude-opus-5-5[1m]", "claude-sonnet-5-5[1m]", "claude-haiku-5-5[1m]").map { ModelOption(claude, it) }, more = emptyList()),
            ProviderGroup("mistral", "Mistral-API", main = listOf(ModelOption("mistral", "mistral-large-4")), more = emptyList(), aliases = setOf("custom:mistral")),
        ),
    )

    private fun shown(text: String) = rule.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()

    private fun ui(choice: LiveModelChoice, state: CatalogState = CatalogState(catalog), pick: (ModelOption) -> Unit = {}, effort: (String) -> Unit = {}) =
        LiveModelSettingsUi(state, choice, pick, effort, onRefresh = {})

    @Test
    fun theDefaultsAreHaikuAndThinkingOff() {
        val s = Settings(ctx)
        assertNull(s.liveModel)
        assertEquals("none", s.liveEffort)
        assertEquals(LiveModelChoice(null, null, "none"), s.liveChoice())
    }

    @Test
    fun theChoiceIsStoredAndABrokenValueFallsBack() {
        val s = Settings(ctx)
        s.setLiveModel(ModelOption("mistral", "mistral-large-4"))
        s.liveEffort = "high"
        val again = Settings(ctx)
        assertEquals(LiveModelChoice("mistral", "mistral-large-4", "high"), again.liveChoice())
        again.liveEffort = "turbo"
        assertEquals("an unknown depth is thinking off", "none", again.liveEffort)
        again.prefs.edit().putString("live_model", "kaputt").apply()
        assertNull("a value without provider is ignored", again.liveModel)
        again.liveModel = null
        assertNull(Settings(ctx).liveModel)
    }

    @Test
    fun theRowNamesTheModelAndTheDepth() {
        rule.setContent { KiroTheme { Column { LiveModelSettings(ui(LiveModelChoice())) } } }
        rule.onNodeWithText("Modell für Live-Gespräche").assertIsDisplayed()
        rule.onNodeWithText("Claude Haiku 5.5 (schnell) · Denken aus").assertIsDisplayed()
        assertTrue("no warning while the model exists", !shown("gibt es am Server nicht mehr"))
    }

    @Test
    fun theSheetOffersTheServersModelsAndPicksModelAndDepth() {
        val models = mutableListOf<ModelOption>()
        val depths = mutableListOf<String>()
        rule.setContent { KiroTheme { Column { LiveModelSettings(ui(LiveModelChoice(), pick = { models += it }, effort = { depths += it })) } } }
        rule.onNodeWithText("Modell für Live-Gespräche").performClick()
        // the same list as the model sheet: Claude-Abo and Mistral-API with the friendly names, the server default on top
        rule.onNodeWithText("Standard des Servers").assertIsDisplayed()
        rule.onNodeWithText("Claude Opus 5.5").assertIsDisplayed()
        rule.onNodeWithText("Mistral Large 4").assertIsDisplayed()
        rule.onNodeWithText("Gilt für jedes neue Live-Gespräch, nicht für deine anderen Gespräche.").assertIsDisplayed()
        rule.onNodeWithText("Mistral Large 4").performClick()
        rule.onNodeWithText("Hoch").performClick()
        // "Aus" (thinking off) is the first of the depths here, and it goes out as the server's own word
        rule.onNodeWithText("Aus").performClick()
        assertEquals(listOf(ModelOption("mistral", "mistral-large-4")), models)
        assertEquals(listOf("high", "none"), depths)
    }

    @Test
    fun aModelTheServerDroppedShowsTheFallbackInTheRow() {
        rule.setContent { KiroTheme { Column { LiveModelSettings(ui(LiveModelChoice(claude, "claude-haiku-4-0", "medium"))) } } }
        rule.onNodeWithText("Standard (Claude Sonnet 5.5) · Denktiefe mittel").assertIsDisplayed()
        rule.onNodeWithText("„claude-haiku-4-0“ gibt es am Server nicht mehr – das Live-Gespräch nutzt das Standardmodell.").assertIsDisplayed()
        assertEquals(null, LiveModel.resolve(catalog, LiveModelChoice(claude, "claude-haiku-4-0")).option)
    }
}

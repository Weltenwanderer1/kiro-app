package app.kiro.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** "Modell für Live-Gespräche" (0.9): default Haiku/low, what the server offers, and the fall back when the saved model is gone. */
class LiveModelTest {
    private val claude = "claude-subscription-directsdk-experimental"
    private val catalog get() = ModelCatalog.parse(Fixtures.resultOf("13_model", "model.options"))

    @Test
    fun theDefaultIsClaudeHaikuWithLowDepth() {
        val r = LiveModel.resolve(catalog, LiveModelChoice())
        assertEquals(ModelOption(claude, "claude-haiku-5-5[1m]"), r.option)
        assertEquals("low", r.effort)
        assertEquals("low", LiveModel.DEFAULT_EFFORT)
        assertNull(r.notice)
        assertEquals("Claude Haiku 5.5 (schnell) · Denktiefe niedrig", (LiveModel.summary(catalog, LiveModelChoice())).de())
        assertEquals("thinking off is still pickable and named", "Claude Haiku 5.5 (schnell) · Denken aus", (LiveModel.summary(catalog, LiveModelChoice(effort = "none"))).de())
        assertEquals("a chosen \"none\" is kept", "none", LiveModel.resolve(catalog, LiveModelChoice(effort = "none")).effort)
    }

    @Test
    fun aSavedModelOfTheServerIsUsedAsChosenWithItsDepth() {
        val r = LiveModel.resolve(catalog, LiveModelChoice("mistral", "mistral-large-4", "high"))
        assertEquals(ModelOption("mistral", "mistral-large-4"), r.option)
        assertEquals("high", r.effort)
        assertNull(r.notice)
        // The gateway's alias spelling of the provider counts as the same one.
        assertNotNull(LiveModel.resolve(catalog, LiveModelChoice("custom:mistral", "mistral-large-4")).option)
    }

    @Test
    fun aModelTheServerNoLongerOffersFallsBackToTheServerDefaultAndSaysSo() {
        val r = LiveModel.resolve(catalog, LiveModelChoice(claude, "claude-haiku-4-0", "medium"))
        assertNull("nothing is sent for it: the new chat starts on the server's own default", r.option)
        assertEquals("the depth still applies", "medium", r.effort)
        assertEquals("„claude-haiku-4-0“ gibt es am Server nicht mehr – das Live-Gespräch nutzt das Standardmodell.", r.notice!!.de())
        assertEquals("Standard (Claude Sonnet 5.5) · Denktiefe mittel", (LiveModel.summary(catalog, LiveModelChoice(claude, "claude-haiku-4-0", "medium"))).de())
    }

    @Test
    fun withoutAnyHaikuOnTheServerTheDefaultFallsBackToo() {
        val noHaiku = catalog.copy(groups = catalog.groups.map { g -> g.copy(main = g.main.filterNot { "haiku" in it.id }, more = g.more.filterNot { "haiku" in it.id }) })
        val r = LiveModel.resolve(noHaiku, LiveModelChoice())
        assertNull(r.option)
        assertEquals("Haiku gibt es am Server nicht mehr – das Live-Gespräch nutzt das Standardmodell.", r.notice!!.de())
    }

    @Test
    fun aNewerHaikuIsFoundWithoutAnAppUpdate() {
        val newer = catalog.copy(groups = catalog.groups.map { g ->
            if (g.slug != claude) g else g.copy(main = emptyList(), more = listOf(ModelOption(claude, "claude-haiku-6-0"), ModelOption(claude, "claude-opus-6-0")))
        })
        assertEquals("claude-haiku-6-0", LiveModel.resolve(newer, LiveModelChoice()).option?.id)
    }

    @Test
    fun withoutACatalogueYetTheChoiceGoesOutAsItIsAndTheGatewayDecides() {
        assertEquals(LiveModel.FALLBACK_DEFAULT, LiveModel.resolve(null, LiveModelChoice()).option)
        assertEquals(ModelOption("mistral", "mistral-large-4"), LiveModel.resolve(null, LiveModelChoice("mistral", "mistral-large-4")).option)
        assertNull(LiveModel.resolve(null, LiveModelChoice()).notice)
    }

    @Test
    fun anUnknownDepthBecomesLow() {
        assertEquals("low", LiveModel.resolve(catalog, LiveModelChoice(effort = "turbo")).effort)
        assertEquals("low", LiveModel.effortOrDefault(null))
        assertEquals("none", LiveModel.effortOrDefault("none"))
        assertEquals("a depth the user picked survives", "low", LiveModel.effortOrDefault("low"))
        assertEquals("thinking off is what the server calls reasoning=none", listOf("none", "low", "medium", "high"), ModelNames.liveEfforts)
        assertEquals("the chat sheet keeps its three depths", listOf("low", "medium", "high"), ModelNames.efforts)
        assertTrue(LiveModel.options(catalog).any { it.id == "claude-haiku-5-5[1m]" })
    }
}

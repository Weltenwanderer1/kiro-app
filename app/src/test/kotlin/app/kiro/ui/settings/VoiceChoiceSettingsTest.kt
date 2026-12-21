package app.kiro.ui.settings

import android.content.Context
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import app.kiro.Contact
import app.kiro.R
import app.kiro.protocol.AdminException
import app.kiro.protocol.AdminFailure
import app.kiro.protocol.EdgeVoiceSource
import app.kiro.protocol.ElevenLabsVoices
import app.kiro.protocol.TtsSetting
import app.kiro.protocol.VoiceBackend
import app.kiro.protocol.VoiceChoice
import app.kiro.protocol.VoiceController
import app.kiro.ui.KiroTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList

/** 0.14 voice group of "Speech & live mode", against a fake backend (never a server). Texts come from the resources of the test device (German). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "de-w411dp-h1100dp-xxhdpi")
class VoiceChoiceSettingsTest {
    @get:Rule val compose = createAndroidComposeRule<androidx.activity.ComponentActivity>()
    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @After fun tearDown() = scope.cancel()

    private fun s(id: Int, vararg a: Any) = ctx.getString(id, *a)
    private fun shown(text: String) = compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()

    private val agents = listOf(Contact("default", "Kiro", 0, Color.Blue), Contact("willie", "Willie", 0, Color.Red))

    private class Fake : VoiceBackend {
        val calls = CopyOnWriteArrayList<String>()
        val tts = mutableMapOf(
            "default" to TtsSetting("edge", "de-AT-JonasNeural"),
            "willie" to TtsSetting("openai", "alloy"),
        )
        var putFailure: Exception? = null
        override suspend fun tts(profile: String): TtsSetting = tts[profile] ?: throw AdminException(AdminFailure.NOT_OFFERED, 404)
        override suspend fun setVoice(profile: String, provider: String, voice: String) {
            calls += "set:$profile:$provider:$voice"
            putFailure?.let { throw it }
            tts[profile] = TtsSetting(provider, voice)
        }
        override suspend fun elevenLabsVoices(profile: String) = ElevenLabsVoices.NoKey
    }

    private val edge = EdgeVoiceSource {
        listOf(
            VoiceChoice("de-AT-IngridNeural", "Ingrid", "de-AT", VoiceChoice.Gender.FEMALE),
            VoiceChoice("de-AT-JonasNeural", "Jonas", "de-AT", VoiceChoice.Gender.MALE),
            VoiceChoice("en-US-AvaNeural", "Ava", "en-US", VoiceChoice.Gender.FEMALE),
        )
    }

    private fun show(fake: Fake, listen: MutableList<String> = mutableListOf()): VoiceController {
        val ctl = VoiceController(scope, fake, edge, sampler = { p, t -> listen += "$p:$t"; true })
        ctl.load(agents.map { it.profile })
        compose.setContent {
            KiroTheme { SettingsPage("x", {}) { VoiceChoiceSettings(VoiceChoiceUi(agents, ctl, "de", "Sample")) } }
        }
        return ctl
    }

    @Test
    fun rowsShowVoiceAndProviderAndTheNoteNamesTelegram() {
        show(Fake())
        compose.waitUntil(5_000) { shown("Jonas · Edge") }
        assertTrue(shown("alloy · openai"))
        assertTrue("other providers point to Hermes Desktop", shown(s(R.string.st_tts_desktop_only, "openai")))
        assertTrue(shown(s(R.string.st_tts_note)))
        assertTrue(shown("Telegram"))
    }

    @Test
    fun pickingAVoiceWritesItShowsTheResultAndListenSpeaksTheSample() {
        val fake = Fake()
        val listen = CopyOnWriteArrayList<String>()
        show(fake, listen)
        compose.waitUntil(5_000) { shown("Jonas · Edge") }
        compose.onNodeWithText("Jonas · Edge").performClick()
        compose.waitUntil(5_000) { shown("Ingrid") }
        assertTrue("the app language narrows the list", !shown("Ava"))
        compose.onNodeWithText("Ingrid").performClick()
        compose.waitUntil(5_000) { shown(s(R.string.st_tts_saved, "Kiro", "Ingrid")) }
        assertEquals(listOf("set:default:edge:de-AT-IngridNeural"), fake.calls.toList())
        compose.onNodeWithText(s(R.string.st_tts_listen)).performScrollTo().performClick()
        compose.waitUntil(5_000) { listen.isNotEmpty() }
        assertEquals(listOf("default:Sample"), listen.toList())
    }

    @Test
    fun theAllLanguagesSwitchAddsTheOtherLanguages() {
        show(Fake())
        compose.waitUntil(5_000) { shown("Jonas · Edge") }
        compose.onNodeWithText("Jonas · Edge").performClick()
        compose.waitUntil(5_000) { shown("Ingrid") }
        assertTrue(!shown("Ava"))
        compose.onNode(isToggleable()).performClick()
        compose.waitUntil(5_000) { shown("Ava") }
    }

    @Test
    fun aManagedConfigIsSaidAndKeepsTheOldVoice() {
        val fake = Fake().apply { putFailure = AdminException(AdminFailure.REJECTED, 409, "managed") }
        show(fake)
        compose.waitUntil(5_000) { shown("Jonas · Edge") }
        compose.onNodeWithText("Jonas · Edge").performClick()
        compose.waitUntil(5_000) { shown("Ingrid") }
        compose.onNodeWithText("Ingrid").performClick()
        compose.waitUntil(5_000) { shown(s(R.string.st_tts_managed)) }
        assertEquals("de-AT-JonasNeural", fake.tts.getValue("default").voice)
    }
}

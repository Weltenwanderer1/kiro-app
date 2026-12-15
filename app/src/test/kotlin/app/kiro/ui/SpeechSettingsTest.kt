package app.kiro.ui

import app.kiro.ui.settings.SpeechSettingsUi
import app.kiro.ui.settings.SpeechSettings
import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import app.kiro.data.Settings
import app.kiro.voice.local.ModelState
import app.kiro.voice.local.SpeechMode
import app.kiro.voice.local.SpeechModel
import app.kiro.voice.local.SpeechModels
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SpeechSettingsTest {
    @get:Rule val rule = createComposeRule()

    private val ctx: Context get() = ApplicationProvider.getApplicationContext()

    @Test
    fun theDefaultsAreLocalParakeetAndAShortPause() {
        val s = Settings(ctx)
        assertEquals(SpeechMode.LOCAL, s.speechMode)
        assertEquals(SpeechModels.PARAKEET_V3.id, s.speechModelId)
        assertEquals(800, s.speechSilenceMs)
    }

    @Test
    fun choicesAreStoredAndAnUnknownModelFallsBackToTheDefault() {
        val s = Settings(ctx)
        s.speechMode = SpeechMode.SERVER
        s.speechModelId = SpeechModels.WHISPER_SMALL.id
        s.speechSilenceMs = 1_000
        val again = Settings(ctx)
        assertEquals(SpeechMode.SERVER, again.speechMode)
        assertEquals(SpeechModels.WHISPER_SMALL.id, again.speechModelId)
        assertEquals(1_000, again.speechSilenceMs)
        again.speechModelId = "gone"
        assertEquals(SpeechModels.default.id, again.speechModelId)
        again.speechSilenceMs = 5
        assertEquals("kept in range", 400, again.speechSilenceMs)
    }

    private fun ui(states: Map<String, ModelState>, mode: SpeechMode = SpeechMode.LOCAL, download: (SpeechModel) -> Unit = {}, missing: (SpeechModel) -> Unit = {}, delete: (SpeechModel) -> Unit = {}, cancel: () -> Unit = {}) =
        SpeechSettingsUi(
            mode = mode, modelId = SpeechModels.default.id, silenceMs = 800, states = states, latencyLines = emptyList(),
            onMode = {}, onModel = {}, onSilence = {}, onDownload = download, onModelMissing = missing, onCancel = cancel, onDelete = delete, onClearLatency = {},
        )

    @Test
    fun theLadenButtonStartsTheDownloadAtOnceWithoutAQuestion() {
        val started = mutableListOf<String>()
        rule.setContent { KiroTheme { androidx.compose.foundation.layout.Column { SpeechSettings(ui(emptyMap(), download = { started += it.id })) } } }
        rule.onAllNodesWithText("Laden").onFirst().performClick()
        assertEquals("no dialog in between: the first model (Parakeet) starts", listOf(SpeechModels.PARAKEET_V3.id), started)
        assertTrue("no size warning, no confirmation", rule.onAllNodesWithText("Jetzt laden").fetchSemanticsNodes().isEmpty())
        assertTrue(rule.onAllNodesWithText("Parakeet v3 (Standard) laden?").fetchSemanticsNodes().isEmpty())
    }

    @Test
    fun localRecognitionWithAMissingModelAsksTheAppToStartTheDownload() {
        val missing = mutableListOf<String>()
        rule.setContent { KiroTheme { androidx.compose.foundation.layout.Column { SpeechSettings(ui(emptyMap(), missing = { missing += it.id })) } } }
        rule.waitForIdle()
        assertEquals("the chosen (default) model, once", listOf(SpeechModels.PARAKEET_V3.id), missing)
    }

    @Test
    fun nothingIsAskedWhenTheModelIsThereIsLoadingOrAnotherModeIsChosen() {
        val m = SpeechModels.PARAKEET_V3
        val missing = mutableListOf<String>()
        rule.setContent {
            KiroTheme {
                androidx.compose.foundation.layout.Column {
                    SpeechSettings(ui(mapOf(m.id to ModelState.Ready), missing = { missing += it.id }))
                    SpeechSettings(ui(mapOf(m.id to ModelState.Downloading(1, m.totalBytes)), missing = { missing += it.id }))
                    SpeechSettings(ui(emptyMap(), mode = SpeechMode.ANDROID, missing = { missing += it.id }))
                    SpeechSettings(ui(mapOf(m.id to ModelState.Failed("kaputt")), missing = { missing += it.id }))
                }
            }
        }
        rule.waitForIdle()
        assertTrue("a failure is never retried by itself: $missing", missing.isEmpty())
    }

    @Test
    fun theSettingsTellThatTheModelLoadsInTheBackground() {
        val m = SpeechModels.PARAKEET_V3
        rule.setContent { KiroTheme { androidx.compose.foundation.layout.Column { SpeechSettings(ui(mapOf(m.id to ModelState.Downloading(m.totalBytes / 4, m.totalBytes)))) } } }
        rule.onNodeWithText("Das Modell lädt im Hintergrund (25 %). Bis dahin benutzt der Live-Chat die Android-Erkennung wie bisher.").assertIsDisplayed()
    }

    @Test
    fun autoDownloadIsWantedOnlyForLocalRecognitionThatTheUserDidNotStop() {
        assertTrue(app.kiro.voice.local.AutoDownload.wanted(SpeechMode.LOCAL, allowed = true))
        assertTrue(!app.kiro.voice.local.AutoDownload.wanted(SpeechMode.LOCAL, allowed = false))
        assertTrue(!app.kiro.voice.local.AutoDownload.wanted(SpeechMode.ANDROID, allowed = true))
        assertTrue(!app.kiro.voice.local.AutoDownload.wanted(SpeechMode.SERVER, allowed = true))
        // the first talk starts the download on its own (this talk still uses Android's recognizer), but only when it is needed
        assertTrue(app.kiro.voice.local.AutoDownload.atTalkStart(SpeechMode.LOCAL, allowed = true, modelKnown = true, localReady = false))
        assertTrue(!app.kiro.voice.local.AutoDownload.atTalkStart(SpeechMode.LOCAL, allowed = true, modelKnown = true, localReady = true))
        assertTrue(!app.kiro.voice.local.AutoDownload.atTalkStart(SpeechMode.LOCAL, allowed = false, modelKnown = true, localReady = false))
        assertTrue(!app.kiro.voice.local.AutoDownload.atTalkStart(SpeechMode.SERVER, allowed = true, modelKnown = true, localReady = false))
        val s = Settings(ctx)
        assertTrue("on by default", s.speechAutoDownload)
        s.speechAutoDownload = false
        assertTrue(!Settings(ctx).speechAutoDownload)
    }

    @Test
    fun withoutAModelTheSettingsSayTheOldRecognizerStaysInUse() {
        rule.setContent { KiroTheme { androidx.compose.foundation.layout.Column { SpeechSettings(ui(emptyMap())) } } }
        rule.onNodeWithText("Noch kein Modell geladen – bis dahin benutzt der Live-Chat die Android-Erkennung wie bisher.").assertIsDisplayed()
    }

    @Test
    fun progressAndCancelAreShownWhileDownloading() {
        var cancelled = 0
        val m = SpeechModels.PARAKEET_V3
        rule.setContent {
            KiroTheme {
                androidx.compose.foundation.layout.Column {
                    SpeechSettings(ui(mapOf(m.id to ModelState.Downloading(m.totalBytes / 2, m.totalBytes)), cancel = { cancelled++ }))
                }
            }
        }
        val half = m.totalBytes / 2
        rule.onNodeWithText("50 % · ${SpeechModels.sizeText(half)} von 671 MB").assertIsDisplayed()
        rule.onNodeWithText("Abbrechen").performClick()
        assertEquals(1, cancelled)
    }

    @Test
    fun aReadyModelCanBeDeletedAfterConfirming() {
        val deleted = mutableListOf<String>()
        val m = SpeechModels.PARAKEET_V3
        rule.setContent { KiroTheme { androidx.compose.foundation.layout.Column { SpeechSettings(ui(mapOf(m.id to ModelState.Ready), delete = { deleted += it.id })) } } }
        rule.onNodeWithText("In Benutzung").assertIsDisplayed()
        rule.onNodeWithText("Löschen").performClick()
        assertTrue(deleted.isEmpty())
        rule.onNodeWithText("Parakeet v3 (Standard) löschen?").assertIsDisplayed()
        rule.onAllNodesWithText("Löschen").onLast().performClick()
        assertEquals(listOf(m.id), deleted)
    }
}

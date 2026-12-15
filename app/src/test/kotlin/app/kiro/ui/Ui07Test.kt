package app.kiro.ui

import app.kiro.ui.settings.UpdateSettings
import app.kiro.ui.settings.AssistSettingsUi
import app.kiro.ui.settings.ChatDisplaySettingsUi
import app.kiro.ui.settings.SettingsDest
import app.kiro.ui.settings.SettingsScreen
import app.kiro.ui.settings.WakeSettingsUi

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import app.kiro.heute.HeuteParser
import app.kiro.heute.HeuteState
import app.kiro.push.InboxItem
import app.kiro.search.HitKind
import app.kiro.search.IndexProgress
import app.kiro.search.SearchHit
import app.kiro.search.SearchText
import app.kiro.protocol.SessionRow
import app.kiro.update.UpdateInfo
import app.kiro.update.UpdateState
import app.kiro.wake.ProbeAttempt
import app.kiro.wake.ProbeEvent
import app.kiro.wake.WakeDiagnosis
import app.kiro.wake.WakeFix
import app.kiro.wake.WakeMode
import app.kiro.wake.WakeTestState
import app.kiro.wake.WakeThreshold
import app.kiro.wake.WakeWhy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

private fun fixture(name: String) = Ui07Test::class.java.getResourceAsStream("/fixtures/real/$name")!!.bufferedReader().readText()

/** What the new 0.7 screens show and do; also a smoke test that none of them throws when composed. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "de-w411dp-h1100dp-xxhdpi")
class Ui07Test {
    @get:Rule val compose = createComposeRule()

    private fun shown(t: String) = compose.onAllNodesWithText(t, substring = true).fetchSemanticsNodes().isNotEmpty()

    // ---- Heute ----

    private val real = HeuteParser.parse(fixture("heute.json"))!!
    private val withEvents = HeuteParser.parse(
        """{"version":1,"erstellt":"2026-12-06T11:06:18+01:00","datum":"2026-12-06",
           "termine_heute":[{"zeit":"09:00","titel":"Zahnarzt","ort":"Praxis"}],"termine_morgen":[{"zeit":"08:00","titel":"Elternabend"}],
           "aufgaben_aktuell":[{"nr":"12","titel":"App bauen"}],"aufgaben_warten":[{"nr":"41","titel":"Kiro App"}],"fehler":[]}""",
    )!!
    private val brief = InboxItem("m1", 1_800_000_000L, "Morgenbrief 06.12.", "text", 3, tags = listOf("bericht"))

    private fun heute(state: HeuteState, hour: Int = 9, collapsed: Boolean = false, b: InboxItem? = brief, log: MutableList<String> = mutableListOf()) =
        compose.setContent {
            KiroTheme {
                HeuteCard(
                    state, b, collapsed, hour, "2026-12-06",
                    HeuteActions({ log += "refresh" }, { log += "toggle" }, { log += "brief:${it.id}" }),
                )
            }
        }

    @Test fun `the real heute json - waiting tasks, the discreet error, the stand, the morning brief`() {
        val log = mutableListOf<String>()
        heute(HeuteState(real, fetchedAtMs = 0L), log = log)
        assertTrue(shown("Heute"))
        assertTrue(shown("Termine heute")); assertTrue(shown("Keine Termine"))
        assertTrue(shown("Wartet auf dich")); assertTrue(shown("Kiro App")); assertTrue(shown("#41"))
        assertTrue("an empty section is not drawn", !shown("In Arbeit"))
        assertTrue(shown("Kalender nicht lesbar"))
        assertTrue(shown("Stand "))
        compose.onNodeWithContentDescription("Letzten Morgenbrief öffnen").performClick()
        assertEquals(listOf("brief:m1"), log)
    }

    @Test fun `tomorrow only in the evening`() {
        heute(HeuteState(withEvents), hour = 9)
        assertTrue(shown("Zahnarzt")); assertTrue(!shown("Elternabend")); assertTrue(shown("In Arbeit")); assertTrue(shown("App bauen"))
    }

    @Test fun `tomorrow in the evening`() {
        heute(HeuteState(withEvents), hour = 19)
        assertTrue(shown("Morgen")); assertTrue(shown("Elternabend"))
    }

    @Test fun `offline copy says so and the refresh button asks`() {
        val log = mutableListOf<String>()
        heute(HeuteState(withEvents, offline = true, fetchedAtMs = 0L), log = log)
        assertTrue(shown("offline"))
        compose.onNodeWithContentDescription("Heute aktualisieren").performClick()
        assertEquals(listOf("refresh"), log)
    }

    @Test fun `an old file says from which day`() {
        heute(HeuteState(HeuteParser.parse("""{"datum":"2026-12-04"}""")!!, offline = true, fetchedAtMs = 0L))
        assertTrue(shown("Daten vom 2026-12-04"))
    }

    @Test fun `folded shows only the header, a tap toggles`() {
        val log = mutableListOf<String>()
        heute(HeuteState(withEvents), collapsed = true, log = log)
        assertTrue(shown("Heute")); assertTrue(!shown("Zahnarzt"))
        compose.onNodeWithText("Heute").performClick()
        assertEquals(listOf("toggle"), log)
    }

    @Test fun `nothing known and nothing loading draws no empty card`() {
        heute(HeuteState(), b = null)
        assertTrue(!shown("Heute"))
    }

    // ---- Update ----

    private val info = UpdateInfo("0.7.0", 700, "kiro-v0.7.0.apk", 56_815_534, "a".repeat(64), "b".repeat(64), "Neu: Suche, Heute, Updates")

    private fun updates(state: UpdateState, log: MutableList<String> = mutableListOf()) = compose.setContent {
        KiroTheme { androidx.compose.foundation.layout.Column { UpdateSettings(UpdateUi("0.6.0", state, null, { log += "check" }, { log += "install" }, { log += "cancel" })) } }
    }

    @Test fun `idle offers the check button`() {
        val log = mutableListOf<String>()
        updates(UpdateState.Idle, log)
        compose.onNodeWithText("Nach Updates suchen").performClick()
        assertEquals(listOf("check"), log)
    }

    @Test fun `available shows version, notes and the install button - nothing is downloaded by showing it`() {
        val log = mutableListOf<String>()
        updates(UpdateState.Available(info), log)
        assertTrue(shown("Neue Version 0.7.0")); assertTrue(shown("Neu: Suche, Heute, Updates"))
        compose.onNodeWithText("Laden & installieren").performClick()
        assertEquals(listOf("install"), log)
    }

    @Test fun `downloading shows progress and a way to cancel`() {
        val log = mutableListOf<String>()
        updates(UpdateState.Downloading(info, 28_000_000), log)
        assertTrue(shown("Lade 0.7.0")); assertTrue(shown("von 54,2 MB"))
        compose.onNodeWithText("Abbrechen").performClick()
        assertEquals(listOf("cancel"), log)
    }

    @Test fun `a rejected file says nothing was installed and offers another try`() {
        updates(UpdateState.Failed("Die Prüfsumme der Datei stimmt nicht – nichts installiert.", info))
        assertTrue(shown("nichts installiert")); assertTrue(shown("Nochmal laden & installieren"))
    }

    @Test fun `the hint dialog`() {
        val log = mutableListOf<String>()
        compose.setContent { KiroTheme { UpdateDialog(info, "0.6.0", { log += "go" }, { log += "later" }) } }
        assertTrue(shown("Neue Version 0.7.0")); assertTrue(shown("Installiert ist 0.6.0"))
        compose.onNodeWithText("Später").performClick()
        compose.onNodeWithText("Laden & installieren").performClick()
        assertEquals(listOf("later", "go"), log)
    }

    // ---- Search ----

    private fun row(id: String, title: String) = SessionRow(id, title, null, 1.0, 2.0, 3, false, null, null)

    @Test fun `search finds, highlights and opens`() {
        val opened = mutableListOf<SearchHit>()
        val hit = SearchHit(HitKind.SESSION_TEXT, "batman", row("s1", "Urlaub"), null, "Urlaub", 1_800_000_000.0, SearchText.snippet("Wir fliegen nach Wien", listOf("wien")), "user", "Wir fliegen")
        compose.setContent {
            KiroTheme { SearchScreen(IndexProgress(titlesLoaded = true, loaded = 1, total = 1), { q -> if (q.contains("wien")) listOf(hit) else emptyList() }, { opened += it }, {}) }
        }
        assertTrue(shown("Mindestens zwei Buchstaben"))
        compose.onNodeWithText("Gespräche und Berichte durchsuchen").performTextInput("wien")
        compose.waitUntil(5_000) { shown("Urlaub") }
        compose.onNodeWithText("Urlaub").performClick()
        assertEquals(listOf(hit), opened)
    }

    @Test fun `search says when nothing is found and that it is still loading`() {
        compose.setContent { KiroTheme { SearchScreen(IndexProgress(titlesLoaded = true, loaded = 3, total = 90), { emptyList() }, {}, {}) } }
        assertTrue(shown("3 von 90"))
        compose.onNodeWithText("Gespräche und Berichte durchsuchen").performTextInput("nichtda")
        compose.waitUntil(5_000) { shown("noch nicht alle Gespräche sind durchsucht") }
    }

    // ---- Hey-Kiro test and status ----

    @Test fun `test sheet shows the level, the tries per threshold and offers the best stage`() {
        val used = mutableListOf<WakeThreshold>()
        val all = WakeThreshold.entries.toSet()
        val st = WakeTestState(
            running = true, level = 0.4f, speech = true,
            attempts = listOf(ProbeAttempt(1, ProbeEvent.Detected(all)), ProbeAttempt(2, ProbeEvent.Detected(setOf(WakeThreshold.LOW, WakeThreshold.MEDIUM))), ProbeAttempt(3, ProbeEvent.Missed(900))),
        )
        compose.setContent { KiroTheme { WakeTestSheet(st, WakeThreshold.HIGH, {}, {}, { used += it }, {}) } }
        assertTrue(shown("Ich höre dich")); assertTrue(shown("Versuch 1: erkannt")); assertTrue(shown("Versuch 3: nicht erkannt"))
        assertTrue(shown("niedrig ✓   mittel ✓   hoch ✗"))
        compose.onNodeWithText("Stufe „mittel“ übernehmen").performClick()
        assertEquals(listOf(WakeThreshold.MEDIUM), used)
    }

    @Test fun `test sheet says how many tries a threshold recognised and never claims all when some failed`() {
        val all = WakeThreshold.entries.toSet()
        val st = WakeTestState(
            attempts = listOf(ProbeAttempt(1, ProbeEvent.Detected(all)), ProbeAttempt(2, ProbeEvent.Detected(all)), ProbeAttempt(3, ProbeEvent.Missed(900))),
        )
        compose.setContent { KiroTheme { WakeTestSheet(st, WakeThreshold.HIGH, {}, {}, {}, {}) } }
        assertTrue(shown("Deine Stufe „hoch“: 2 von 3 erkannt."))
        assertFalse("no \"alle\" with a missed try", shown("alle bisherigen"))
        assertEquals("the current stage is already the best one", 0, compose.onAllNodesWithText("übernehmen", substring = true).fetchSemanticsNodes().size)
    }

    @Test fun `test sheet names the better stage with both counts`() {
        val low = setOf(WakeThreshold.LOW)
        val st = WakeTestState(attempts = listOf(ProbeAttempt(1, ProbeEvent.Detected(low)), ProbeAttempt(2, ProbeEvent.Detected(low)), ProbeAttempt(3, ProbeEvent.Missed(900))))
        compose.setContent { KiroTheme { WakeTestSheet(st, WakeThreshold.HIGH, {}, {}, {}, {}) } }
        assertTrue(shown("Am meisten erkennt die Stufe „niedrig“: 2 von 3 erkannt (jetzt gewählt: „hoch“: 0 von 3)."))
        assertTrue(shown("Stufe „niedrig“ übernehmen"))
    }

    @Test fun `test sheet says it honestly when no try was recognised at any stage`() {
        val st = WakeTestState(attempts = List(2) { ProbeAttempt(it + 1, ProbeEvent.Missed(700)) })
        compose.setContent { KiroTheme { WakeTestSheet(st, WakeThreshold.MEDIUM, {}, {}, {}, {}) } }
        assertTrue(shown("Bei keiner Stufe erkannt (0 von 2)"))
        assertFalse(shown("alle bisherigen") || shown("erkennt alle"))
        assertEquals(0, compose.onAllNodesWithText("übernehmen", substring = true).fetchSemanticsNodes().size)
    }

    @Test fun `test sheet with an error and the start button`() {
        val log = mutableListOf<String>()
        compose.setContent { KiroTheme { WakeTestSheet(WakeTestState(error = "Das Mikrofon ist gerade nicht verfügbar."), WakeThreshold.MEDIUM, { log += "start" }, {}, {}, {}) } }
        assertTrue(shown("nicht verfügbar"))
        compose.onNodeWithText("Test starten").performClick()
        assertEquals(listOf("start"), log)
    }

    @Test fun `closing the test sheet stops the microphone`() {
        var stops = 0
        val show = androidx.compose.runtime.mutableStateOf(true)
        compose.setContent { KiroTheme { if (show.value) WakeTestSheet(WakeTestState(running = true), WakeThreshold.MEDIUM, {}, { stops++ }, {}, {}) } }
        compose.runOnIdle { show.value = false }
        compose.waitForIdle()
        assertTrue("onStop ran when the sheet left the screen", stops >= 1)
    }

    @Test fun `the settings show the reason and its button`() {
        val log = mutableListOf<String>()
        compose.setContent {
            KiroTheme {
                SettingsScreen(
                    "http://x", "u", true, true, "0.6.0", {}, {}, {}, startAt = SettingsDest.Wake,
                    wake = WakeSettingsUi(
                        enabled = true, mode = WakeMode.CHARGING, whenLocked = false, threshold = WakeThreshold.MEDIUM, statusLine = "x", falseStarts = 0,
                        onEnabled = {}, onMode = {}, onWhenLocked = {}, onThreshold = {}, onOpenBatterySettings = {},
                        diagnosis = WakeDiagnosis(WakeWhy.WAITING_FOR_CHARGER, "Hört nicht zu: wartet auf das Ladegerät („Nur beim Laden“)", WakeFix.ALWAYS_MODE),
                        onFix = { log += "fix:${it.name}" }, onTest = { log += "test" },
                    ),
                )
            }
        }
        assertTrue(shown("wartet auf das Ladegerät"))
        compose.onNodeWithText("Auf „Immer“ stellen").performClick()
        compose.onNodeWithText("Testen: Wird „Hey Kiro“ erkannt?").performClick()
        assertEquals(listOf("fix:ALWAYS_MODE", "test"), log)
    }
}

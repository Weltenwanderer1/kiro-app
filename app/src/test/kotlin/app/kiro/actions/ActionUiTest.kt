package app.kiro.actions

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import app.kiro.push.FileInboxStorage
import app.kiro.push.InboxItem
import app.kiro.ui.ActionAskDialog
import app.kiro.ui.settings.ActionSettingsUi
import app.kiro.ui.InboxScreen
import app.kiro.ui.KiroTheme
import app.kiro.ui.settings.SettingsDest
import app.kiro.ui.settings.SettingsScreen
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "de-w411dp-h1100dp-xxhdpi")
class ActionUiTest {
    @get:Rule val compose = createComposeRule()

    @Test fun `the dialog names the thing and the buttons answer`() {
        var run = 0
        var no = 0
        compose.setContent { KiroTheme { ActionAskDialog("Das Wählfeld mit 112 öffnen (es wird nicht angerufen)", { run++ }, { no++ }) } }
        compose.onNodeWithText("Kiro möchte etwas tun").assertExists()
        compose.onNodeWithText("Das Wählfeld mit 112 öffnen (es wird nicht angerufen)").assertExists()
        compose.onNodeWithText("Ablehnen").performClick()
        assertEquals(0, run)
        assertEquals(1, no)
        compose.onNodeWithText("Ausführen").performClick()
        assertEquals(1, run)
    }

    private fun sheet(ui: ActionSettingsUi) = compose.setContent {
        KiroTheme { SettingsScreen("http://x", "u", true, true, "0.4.0", {}, {}, {}, actions = ui, startAt = SettingsDest.Actions) }
    }

    private fun ui(enabled: Boolean = true, direct: Boolean = true, dnd: Boolean = false, pushOff: Boolean = false, log: MutableList<String> = mutableListOf()) =
        ActionSettingsUi(enabled, direct, dnd, pushOff, { log += "enabled=$it" }, { log += "direct=$it" }, { log += "dnd" })

    @Test fun `the settings show both switches, the hint and the button for the dnd access`() {
        val log = mutableListOf<String>()
        sheet(ui(log = log))
        assertTrue(compose.onAllNodesWithTextCount("Handy-Aktionen erlauben") >= 1)
        compose.onNodeWithText("Harmlose Aktionen direkt ausführen").assertExists()
        compose.onNodeWithText("„Nicht stören“-Zugriff erlauben").performClick()
        assertEquals(listOf("dnd"), log)
    }

    @Test fun `with the access granted there is no hint, with actions off no further rows`() {
        sheet(ui(dnd = true))
        assertTrue(compose.onAllNodesWithTextCount("„Nicht stören“-Zugriff erlauben") == 0)
    }

    @Test fun `with actions off the direct row is gone`() {
        sheet(ui(enabled = false))
        assertTrue(compose.onAllNodesWithTextCount("Handy-Aktionen erlauben") >= 1)
        assertEquals(0, compose.onAllNodesWithTextCount("Harmlose Aktionen direkt ausführen"))
    }

    @Test fun `with push off the settings say no action can come`() {
        sheet(ui(pushOff = true))
        compose.onNodeWithText("Push-Nachrichten sind aus – dann kommen auch keine Aktionen an.").assertExists()
    }

    @Test fun `the inbox shows a label per status`() {
        val now = System.currentTimeMillis() / 1000
        val items = ActionStatus.entries.mapIndexed { i, s -> InboxItem("a$i", now - i, "Kiro-Aktion: Timer", "Text $i", 3, status = s.code) }
        compose.setContent { KiroTheme { InboxScreen(items, 0, null, {}, {}, {}, {}) } }
        for (s in ActionStatus.entries) assertEquals(s.label, 1, compose.onAllNodesWithTextCount(s.label))
    }

    @Test fun `a plain message has no status label`() {
        val items = listOf(InboxItem("plain", System.currentTimeMillis() / 1000, "Morgenbrief", "Hallo", 3))
        compose.setContent { KiroTheme { InboxScreen(items, 0, null, {}, {}, {}, {}) } }
        compose.onNodeWithText("Morgenbrief").assertExists()
        for (s in ActionStatus.entries) assertEquals(s.label, 0, compose.onAllNodesWithTextCount(s.label))
    }

    @Test fun `the status survives the inbox file, and an old file without it still loads`() {
        val items = listOf(
            InboxItem("a", 100, "Kiro-Aktion: Timer", "Timer 10 min", 3, read = true, status = ActionStatus.Done.code, expires = 1796482825),
            InboxItem("b", 99, "Morgenbrief", "Hallo", 3),
        )
        val back = FileInboxStorage.decode(FileInboxStorage.encode(items))
        assertEquals(items, back)
        val old = """{"v":1,"items":[{"id":"x","time":5,"title":"T","message":"m","priority":3,"read":false}]}"""
        val x = FileInboxStorage.decode(old).single()
        assertNull(x.status)
        assertEquals(0L, x.expires)
        assertFalse(x.read)
    }
}

private fun androidx.compose.ui.test.junit4.ComposeContentTestRule.onAllNodesWithTextCount(t: String) =
    onAllNodesWithText(t).fetchSemanticsNodes().size

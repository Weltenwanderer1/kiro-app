package app.kiro.push

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import app.kiro.ui.InboxScreen
import app.kiro.ui.KiroTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class InboxScreenTest {
    @get:Rule val compose = createComposeRule()

    private val now = System.currentTimeMillis() / 1000
    private val items = listOf(
        InboxItem("b", now - 10, "Morgenbrief", "**Wetter** heute: Regen", 3),
        InboxItem("a", now - 100, "Fitness", "Training steht", 3, read = true),
    )

    private val read = mutableListOf<String>()
    private val deleted = mutableListOf<String>()
    private var allRead = 0
    private var back = 0

    private fun show(list: List<InboxItem> = items, unread: Int = list.count { !it.read }, focus: String? = null) = compose.setContent {
        KiroTheme { InboxScreen(list, unread, focus, { read += it }, { deleted += it }, { allRead++ }, { back++ }) }
    }

    @Test fun `shows the messages with markdown rendered and the unread counter`() {
        show()
        compose.onNodeWithText("Mitteilungen").assertIsDisplayed()
        compose.onNodeWithText("1 ungelesen").assertIsDisplayed()
        compose.onNodeWithText("Morgenbrief").assertIsDisplayed()
        compose.onNodeWithText("Fitness").assertIsDisplayed()
        // **Wetter** is rendered bold, the stars are gone
        assertTrue(compose.onAllNodesWithText("Wetter heute: Regen", substring = true).fetchSemanticsNodes().isNotEmpty())
        assertTrue(compose.onAllNodesWithText("**", substring = true).fetchSemanticsNodes().isEmpty())
    }

    @Test fun `tap marks read, bin deletes, all-read clears and back leaves`() {
        show()
        compose.onNodeWithText("Morgenbrief").performClick()
        assertEquals(listOf("b"), read)
        compose.onAllNodesWithContentDescription("Löschen")[1].performClick()
        assertEquals(listOf("a"), deleted)
        compose.onNodeWithText("Alle gelesen").assertIsEnabled().performClick()
        assertEquals(1, allRead)
        compose.onAllNodesWithContentDescription("Zurück")[0].performClick()
        assertEquals(1, back)
    }

    @Test fun `all read button is off when nothing is unread`() {
        show(items.map { it.copy(read = true) })
        compose.onNodeWithText("Alles gelesen").assertIsDisplayed()
        compose.onNodeWithText("Alle gelesen").assertIsNotEnabled()
    }

    @Test fun `empty inbox says so`() {
        show(emptyList())
        compose.onNodeWithText("Noch keine Mitteilungen.").assertIsDisplayed()
    }

    @Test fun `a tapped notification marks its message read`() {
        show(focus = "b")
        compose.waitUntil(3_000) { read.contains("b") }
        assertEquals(listOf("b"), read)
    }

    @Test fun `a focus on a message that is not there yet waits for it`() {
        val shown = androidx.compose.runtime.mutableStateOf(emptyList<InboxItem>())
        compose.setContent { KiroTheme { InboxScreen(shown.value, shown.value.count { !it.read }, "b", { read += it }, {}, {}, {}) } }
        compose.waitForIdle()
        assertTrue(read.isEmpty())
        compose.runOnIdle { shown.value = items }
        compose.waitForIdle()
        compose.waitUntil(3_000) { read.contains("b") }
    }
}

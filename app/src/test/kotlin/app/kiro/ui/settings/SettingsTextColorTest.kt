package app.kiro.ui.settings

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.text.TextLayoutResult
import app.kiro.ui.KiroColors
import app.kiro.ui.KiroTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 0.14: a `Text` without `color =` on a settings page must be readable on the black ground. The settings sit in a plain column, not a
 * `Surface`, and `MaterialTheme` alone leaves the content colour at Material's black; [KiroTheme] provides the text colour.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "de-w411dp-h1100dp-xxhdpi")
class SettingsTextColorTest {
    @get:Rule val compose = createAndroidComposeRule<androidx.activity.ComponentActivity>()

    /** The colour the text was laid out with (after the theme's content colour was applied). */
    private fun SemanticsNodeInteraction.textColor(): Color {
        val results = mutableListOf<TextLayoutResult>()
        fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action?.invoke(results)
        return results.first().layoutInput.style.color
    }

    private val page: @androidx.compose.runtime.Composable () -> Unit = {
        SettingsPage("Page title", {}) {
            SettingToggleRow("Toggle title", null, true, {})
        }
    }

    @Test
    fun titleAndToggleRowUseTheKiroTextColourWithoutASurface() {
        compose.setContent { KiroTheme(page) }
        val title = compose.onNodeWithText("Page title").textColor()
        val toggle = compose.onNodeWithText("Toggle title").textColor()
        assertEquals(KiroColors.Text, title)
        assertEquals(KiroColors.Text, toggle)
        assertNotEquals(Color.Black, title)
    }

    @Test
    fun withoutTheKiroThemeTheSameTextIsBlack() {
        // The control that proves the test sees the bug: Material alone gives the black default.
        compose.setContent { MaterialTheme(content = page) }
        assertEquals(Color.Black, compose.onNodeWithText("Toggle title").textColor())
    }
}

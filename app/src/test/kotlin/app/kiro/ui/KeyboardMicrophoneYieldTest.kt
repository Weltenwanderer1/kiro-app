package app.kiro.ui

import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** 0.9: what the root tells the app about the soft keyboard (the keyword listener gives the microphone to the keyboard's voice typing). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class KeyboardMicrophoneYieldTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun itReportsTheKeyboardWhenItComesAndWhenItGoesAndReleasesWhenItLeavesTheComposition() {
        val seen = mutableListOf<Boolean>()
        var shown by mutableStateOf(true)
        rule.runOnUiThread { androidx.core.view.WindowCompat.setDecorFitsSystemWindows(rule.activity.window, false) }
        rule.setContent { if (shown) KeyboardMicrophoneYield { seen += it } }
        rule.waitForIdle()
        assertEquals("closed at the start", listOf(false), seen)

        fun dispatch(imeBottom: Int) = rule.runOnUiThread {
            val root = (rule.activity.findViewById<android.view.ViewGroup>(android.R.id.content)).getChildAt(0)
            ViewCompat.dispatchApplyWindowInsets(
                root,
                WindowInsetsCompat.Builder().setInsets(WindowInsetsCompat.Type.ime(), Insets.of(0, 0, 0, imeBottom))
                    .setVisible(WindowInsetsCompat.Type.ime(), imeBottom > 0).build(),
            )
        }
        dispatch(800); rule.waitForIdle()
        assertTrue("keyboard up: $seen", seen.last())
        dispatch(0); rule.waitForIdle()
        assertEquals("keyboard gone: $seen", false, seen.last())
        dispatch(800); rule.waitForIdle()
        assertTrue(seen.last())
        shown = false; rule.waitForIdle()
        assertEquals("a screen that goes away never leaves the keyboard flag set", false, seen.last())
    }
}

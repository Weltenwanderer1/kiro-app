package app.kiro.ui

import app.kiro.ui.settings.LanguageSetting
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import app.kiro.i18n.AppLanguage
import app.kiro.i18n.Lang
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** 0.9.12 "App language" row of the settings: the four options in their own language, and a tap stores the choice. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LanguageSettingTest {
    @get:Rule val rule = createComposeRule()

    @Before fun fresh() = Lang.set(AppLanguage.SYSTEM)

    @After fun back() = Lang.set(AppLanguage.SYSTEM)

    @Test
    fun theFourOptionsAreShownInTheirOwnLanguage() {
        rule.setContent { KiroTheme { LanguageSetting() } }
        // The test phone speaks German: "system default" follows it, the three languages never do. (The title "App-Sprache" is the settings page's.)
        rule.onNodeWithText("Systemstandard").assertIsDisplayed()
        rule.onNodeWithText("English").assertIsDisplayed()
        rule.onNodeWithText("Deutsch").assertIsDisplayed()
        rule.onNodeWithText("Español").assertIsDisplayed()
        rule.onNodeWithText("Systemstandard").assertIsSelected()
    }

    @Test
    fun tappingEspanolChoosesSpanish() {
        rule.setContent { KiroTheme { LanguageSetting() } }
        rule.onNodeWithText("Español").performClick()
        rule.waitForIdle()
        assertEquals(AppLanguage.SPANISH, Lang.current)
        rule.onNodeWithText("Español").assertIsSelected()
        rule.onNodeWithText("Systemstandard").assertIsNotSelected()
        rule.onNodeWithText("Deutsch").performClick()
        rule.waitForIdle()
        assertEquals(AppLanguage.GERMAN, Lang.current)
    }

    @Test
    fun theSelectedOptionReadsTheStoredChoice() {
        Lang.set(AppLanguage.ENGLISH)
        rule.setContent { KiroTheme { LanguageSetting() } }
        rule.onNodeWithText("English").assertIsSelected()
    }
}

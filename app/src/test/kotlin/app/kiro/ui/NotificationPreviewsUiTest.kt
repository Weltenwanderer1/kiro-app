package app.kiro.ui

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import app.kiro.R
import app.kiro.data.Settings
import app.kiro.ui.settings.PushSettings
import app.kiro.ui.settings.PushSettingsUi
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "en-w411dp-h891dp-xxhdpi")
class NotificationPreviewsUiTest {
    @get:Rule val compose = createComposeRule()

    @Test fun previewSwitchIsLabelledAndIndependentOfServerPush() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val push = PushSettingsUi(false, 80, "", false, onEnabled = { error("Server push changed") },
            onPort = {}, onOpenBatterySettings = {}, onOpenNotificationSettings = {})
        compose.setContent { KiroTheme { Column { PushSettings(push) } } }
        val switch = compose.onNode(isToggleable() and hasText(ctx.getString(R.string.notifications_lock_screen_previews)))
        switch.assertIsOff().performClick()
        switch.assertIsOn()
        assertTrue(Settings(ctx).lockScreenMessagePreviews)
        switch.performClick()
        switch.assertIsOff()
        assertFalse(Settings(ctx).lockScreenMessagePreviews)
    }
}

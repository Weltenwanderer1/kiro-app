package app.kiro.i18n

import android.app.NotificationManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** 0.9.12: a language switch also renames what Android keeps outside of our screens (here: the notification channels). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LanguageSwitchTest {
    private val manager: NotificationManager
        get() = ApplicationProvider.getApplicationContext<Context>().getSystemService(NotificationManager::class.java)

    @After fun back() = Lang.set(AppLanguage.GERMAN)

    @Test fun `switching the language renames the notification channels in place`() {
        // The app starts in German (the test phone is German, and the real application created the container and its channels).
        Lang.set(AppLanguage.GERMAN)
        assertEquals("Berichte", manager.getNotificationChannel("push_reports").name.toString())
        Lang.set(AppLanguage.SPANISH)
        assertEquals("Informes", manager.getNotificationChannel("push_reports").name.toString())
        Lang.set(AppLanguage.ENGLISH)
        assertEquals("Reports", manager.getNotificationChannel("push_reports").name.toString())
    }
}

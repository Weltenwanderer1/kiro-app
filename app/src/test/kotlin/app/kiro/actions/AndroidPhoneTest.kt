package app.kiro.actions

import android.app.AlarmManager
import android.app.Application
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ResolveInfo
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** The real phone adapter on Robolectric's system services: what can be seen without a device. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AndroidPhoneTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private val phone = AndroidPhone(app)
    private val nm get() = app.getSystemService(NotificationManager::class.java)
    private val alarms get() = shadowOf(app.getSystemService(AlarmManager::class.java))

    @Test fun `without the access nothing is switched and the answer says so`() {
        assertFalse(phone.dndAccessGranted())
        assertEquals(ActionOutcome.NeedsDndAccess, ActionExecutor(phone).execute(PhoneAction.Dnd(true, 30)))
        assertEquals(NotificationManager.INTERRUPTION_FILTER_ALL, nm.currentInterruptionFilter)
    }

    @Test fun `dnd on with minutes switches to priority only and plans the end`() {
        shadowOf(nm).setNotificationPolicyAccessGranted(true)
        assertTrue(phone.dndAccessGranted())
        assertEquals(ActionOutcome.Done("„Nicht stören“ ist an (30 min)"), ActionExecutor(phone).execute(PhoneAction.Dnd(true, 30)))
        assertEquals(NotificationManager.INTERRUPTION_FILTER_PRIORITY, nm.currentInterruptionFilter)
        assertNotNull("the end is planned", alarms.peekNextScheduledAlarm())
    }

    @Test fun `dnd on without minutes plans no end, off switches back and drops a planned end`() {
        shadowOf(nm).setNotificationPolicyAccessGranted(true)
        phone.setDnd(true, null)
        assertNull(alarms.peekNextScheduledAlarm())
        phone.setDnd(true, 10)
        assertNotNull(alarms.peekNextScheduledAlarm())
        phone.setDnd(false, null)
        assertEquals(NotificationManager.INTERRUPTION_FILTER_ALL, nm.currentInterruptionFilter)
        assertNull(alarms.peekNextScheduledAlarm())
    }

    @Test fun `the end of a timed dnd switches it off through the receiver`() {
        shadowOf(nm).setNotificationPolicyAccessGranted(true)
        phone.setDnd(true, 10)
        ActionReceiver().onReceive(app, Intent(ActionReceiver.ACTION_DND_END))
        assertEquals(NotificationManager.INTERRUPTION_FILTER_ALL, nm.currentInterruptionFilter)
    }

    @Test fun `the receiver ignores strangers and junk`() {
        ActionReceiver().onReceive(app, null)
        ActionReceiver().onReceive(app, Intent("com.evil.OTHER"))
        ActionReceiver().onReceive(app, Intent(ActionReceiver.ACTION_DECLINE)) // no extras
    }

    @Test fun `a torch on a phone without flash and media keys do not crash`() {
        assertFalse(phone.setTorch(true))
        assertTrue(phone.mediaKey(MediaCmd.Next))
    }

    @Test fun `startFirst takes the next candidate when one has no app`() {
        shadowOf(app).checkActivities(true)
        val dead = Intent("com.nobody.HANDLES")
        val ok = Intent(Intent.ACTION_VIEW, android.net.Uri.parse("geo:0,0?q=x"))
        shadowOf(app.packageManager).addResolveInfoForIntent(ok, ResolveInfo().apply { activityInfo = ActivityInfo().apply { packageName = "x"; name = "x.Y" } })
        assertTrue(phone.startFirst(listOf(dead, ok)))
        assertEquals("geo", shadowOf(app).nextStartedActivity.data?.scheme)
        assertFalse(phone.startFirst(listOf(dead)))
    }

    @Test fun `launcher apps list labels and leaves our own app out`() {
        val main = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        fun ri(pkg: String, label: String) = ResolveInfo().apply {
            activityInfo = ActivityInfo().apply { packageName = pkg; name = "$pkg.Main"; applicationInfo = android.content.pm.ApplicationInfo().apply { packageName = pkg } }
            nonLocalizedLabel = label
        }
        shadowOf(app.packageManager).addResolveInfoForIntent(main, ri("com.spotify.music", "Spotify"))
        shadowOf(app.packageManager).addResolveInfoForIntent(main, ri(app.packageName, "Kiro"))
        val apps = phone.launcherApps()
        assertEquals(listOf("Spotify"), apps.map { it.label })
        assertEquals("com.spotify.music", apps.single().packageName)
    }
}

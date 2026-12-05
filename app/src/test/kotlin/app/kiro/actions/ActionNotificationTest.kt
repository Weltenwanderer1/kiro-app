package app.kiro.actions

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import app.kiro.MainActivity
import app.kiro.push.PushChannels
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** "Kiro hat eine Aktion": private on the lock screen, own channel, the right buttons, they unlock first. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ActionNotificationTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private val nm: NotificationManager get() = app.getSystemService(NotificationManager::class.java)
    private val nowMs = ActionFixtures.CREATED * 1000

    @Before fun channels() = PushChannels.create(app)

    private fun build(confirm: Boolean, text: String = "Telefonnummer 0664 1234567 wählen", raw: String = ActionFixtures.dial) =
        ActionNotificationFactory.build(app, "ntfy1", raw, text, confirm, ActionFixtures.EXPIRES + 120, nowMs)

    private fun title(n: Notification) = n.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()
    private fun text(n: Notification) = n.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()

    @Test fun `its own channel with high importance`() {
        val ch = nm.getNotificationChannel(PushChannels.ACTIONS)
        assertNotNull(ch)
        assertEquals("Aktionen", ch.name.toString())
        assertEquals(NotificationManager.IMPORTANCE_HIGH, ch.importance)
        assertEquals(PushChannels.ACTIONS, build(true).channelId)
    }

    @Test fun `private on the lock screen, the public version says only that there is an action`() {
        val n = build(true, text = "SMS-Entwurf an +436641234567: Geheimer Text")
        assertEquals(Notification.VISIBILITY_PRIVATE, n.visibility)
        assertEquals("Kiro hat eine Aktion", title(n.publicVersion))
        assertNull(text(n.publicVersion))
        assertNull(n.publicVersion.extras.getCharSequence(Notification.EXTRA_BIG_TEXT))
        assertEquals("SMS-Entwurf an +436641234567: Geheimer Text", text(n))
        assertEquals(PushChannels.ACTIONS, n.publicVersion.channelId)
    }

    @Test fun `a question has Ausfuehren and Ablehnen, a harmless one only Ausfuehren`() {
        assertEquals(listOf("Ausführen", "Ablehnen"), build(true).actions.map { it.title.toString() })
        assertEquals(listOf("Ausführen"), build(false).actions.map { it.title.toString() })
    }

    @Test fun `Ausfuehren needs the phone unlocked and starts our see-through activity with the message`() {
        val run = build(true).actions.first()
        assertTrue(run.isAuthenticationRequired)
        val i = shadowOf(run.actionIntent).savedIntent
        assertEquals(ActionActivity::class.java.name, i.component?.className)
        assertEquals("ntfy1", i.getStringExtra(ActionReceiver.EXTRA_INBOX_ID))
        assertEquals(ActionFixtures.dial, i.getStringExtra(ActionReceiver.EXTRA_RAW))
        assertTrue(shadowOf(run.actionIntent).isActivityIntent)
    }

    @Test fun `Ablehnen is an explicit broadcast to our receiver, nothing else`() {
        val decline = build(true).actions[1]
        val sp = shadowOf(decline.actionIntent)
        assertTrue(sp.isBroadcastIntent)
        assertEquals(ActionReceiver::class.java.name, sp.savedIntent.component?.className)
        assertEquals(ActionReceiver.ACTION_DECLINE, sp.savedIntent.action)
    }

    @Test fun `the notification goes away by itself when the action runs out`() {
        val n = build(true)
        assertEquals((ActionFixtures.EXPIRES + 120) * 1000 - nowMs, n.timeoutAfter)
    }

    @Test fun `a tap on the notification opens the inbox on that entry`() {
        val i = shadowOf(build(true).contentIntent).savedIntent
        assertEquals("ntfy1", i.getStringExtra(MainActivity.EXTRA_INBOX))
    }

    @Test fun `ids differ per entry and apart from reports`() {
        assertFalse(ActionNotificationFactory.notificationId("a") == ActionNotificationFactory.notificationId("b"))
        assertFalse(ActionNotificationFactory.notificationId("a") == "a".hashCode())
    }

    @Test fun `posting needs the permission, then shows and cancels`() {
        val notifier = AndroidActionNotifier(app)
        notifier.ask("ntfy1", ActionFixtures.dial, "Wählfeld öffnen", true, ActionFixtures.EXPIRES + 120)
        assertTrue("no permission, nothing shown, no crash", shadowOf(nm).allNotifications.isEmpty())
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        notifier.ask("ntfy1", ActionFixtures.dial, "Wählfeld öffnen", true, System.currentTimeMillis() / 1000 + 600)
        assertEquals(1, shadowOf(nm).allNotifications.size)
        notifier.cancel("ntfy1")
        assertTrue(shadowOf(nm).allNotifications.isEmpty())
    }
}

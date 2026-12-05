package app.kiro.push

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import app.kiro.MainActivity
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

/** What the lock screen shows (nothing), which channel, and where a tap goes. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class NotifierTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private val nm: NotificationManager get() = app.getSystemService(NotificationManager::class.java)

    @Before fun channels() = PushChannels.create(app)

    private fun item(id: String = "id1", prio: Int = 3, title: String = "Morgenbrief", text: String = "**Wetter** 14 °C, Regen") =
        InboxItem(id, 1_796_454_285L, title, text, prio)

    private fun title(n: Notification) = n.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()
    private fun text(n: Notification) = n.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()

    // ---- lock screen ----

    @Test fun `a push message is private on the lock screen and the public version has no content`() {
        val n = NotificationFactory.message(app, item(text = "Geheimer Inhalt", title = "Geheimer Titel"))
        assertEquals(Notification.VISIBILITY_PRIVATE, n.visibility)
        val pub = n.publicVersion
        assertNotNull(pub)
        assertEquals("Neue Nachricht von Kiro", title(pub))
        assertNull("no text on the public version", text(pub))
        assertNull(pub.extras.getCharSequence(Notification.EXTRA_BIG_TEXT))
        assertEquals(pub.channelId, n.channelId)
        // and the full one has the content
        assertEquals("Geheimer Titel", title(n))
        assertEquals("Geheimer Inhalt", text(n))
        assertEquals("Geheimer Inhalt", n.extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString())
    }

    @Test fun `done and needs-you notifications are private as well`() {
        val done = NotificationFactory.turnDone(app, "willie", "Der Preis ist gefallen")
        assertEquals(Notification.VISIBILITY_PRIVATE, done.visibility)
        assertEquals("Neue Nachricht von Willie", title(done.publicVersion))
        assertNull(text(done.publicVersion))
        assertEquals("Willie ist fertig", title(done))
        assertEquals("Der Preis ist gefallen", text(done))

        val needs = NotificationFactory.needsYou(app, "default")
        assertEquals(Notification.VISIBILITY_PRIVATE, needs.visibility)
        assertNull(text(needs.publicVersion))
        assertEquals("Kiro braucht dich", title(needs))
    }

    @Test fun `done without a first line has just the headline`() {
        val n = NotificationFactory.turnDone(app, "default", null)
        assertEquals("Kiro ist fertig", title(n))
        assertNull(text(n))
    }

    @Test fun `all channels hide content on the lock screen too`() {
        for (id in listOf(PushChannels.STATUS, PushChannels.REPORTS, PushChannels.IMPORTANT)) {
            assertEquals(id, Notification.VISIBILITY_PRIVATE, nm.getNotificationChannel(id).lockscreenVisibility)
        }
    }

    // ---- channels ----

    @Test fun `priority 4 and 5 go to the important channel, the rest to reports`() {
        assertEquals(PushChannels.REPORTS, NotificationFactory.message(app, item(prio = 1)).channelId)
        assertEquals(PushChannels.REPORTS, NotificationFactory.message(app, item(prio = 3)).channelId)
        assertEquals(PushChannels.IMPORTANT, NotificationFactory.message(app, item(prio = 4)).channelId)
        assertEquals(PushChannels.IMPORTANT, NotificationFactory.message(app, item(prio = 5)).channelId)
        assertEquals(PushChannels.IMPORTANT, NotificationFactory.message(app, item(prio = 4)).publicVersion.channelId)
    }

    @Test fun `channel importances`() {
        assertEquals(NotificationManager.IMPORTANCE_MIN, nm.getNotificationChannel(PushChannels.STATUS).importance)
        assertEquals(NotificationManager.IMPORTANCE_DEFAULT, nm.getNotificationChannel(PushChannels.REPORTS).importance)
        assertEquals(NotificationManager.IMPORTANCE_HIGH, nm.getNotificationChannel(PushChannels.IMPORTANT).importance)
        assertEquals("Berichte", nm.getNotificationChannel(PushChannels.REPORTS).name)
        assertEquals("Wichtig", nm.getNotificationChannel(PushChannels.IMPORTANT).name)
    }

    @Test fun `creating the channels twice changes nothing`() {
        PushChannels.create(app)
        PushChannels.create(app)
        assertEquals(4, nm.notificationChannels.count { it.id.startsWith("push_") })
    }

    @Test fun `the permanent notification is quiet, ongoing and secret`() {
        val n = NotificationFactory.status(app, "Kiro verbunden")
        assertEquals(PushChannels.STATUS, n.channelId)
        assertEquals("Kiro verbunden", title(n))
        assertTrue(n.flags and Notification.FLAG_ONGOING_EVENT != 0)
        assertEquals(Notification.VISIBILITY_SECRET, n.visibility)
    }

    // ---- tap targets ----

    @Test fun `tapping a push message opens the app on that message`() {
        val n = NotificationFactory.message(app, item(id = "wZgH7geLabFq"))
        val intent = shadowOf(n.contentIntent).savedIntent
        assertEquals(MainActivity::class.java.name, intent.component?.className)
        assertEquals("wZgH7geLabFq", intent.getStringExtra(MainActivity.EXTRA_INBOX))
    }

    @Test fun `different messages get different pending intents`() {
        val a = NotificationFactory.message(app, item(id = "aaa"))
        val b = NotificationFactory.message(app, item(id = "bbb"))
        assertEquals("aaa", shadowOf(a.contentIntent).savedIntent.getStringExtra(MainActivity.EXTRA_INBOX))
        assertEquals("bbb", shadowOf(b.contentIntent).savedIntent.getStringExtra(MainActivity.EXTRA_INBOX))
    }

    @Test fun `done opens exactly that chat`() {
        val n = NotificationFactory.turnDone(app, "batman", "x")
        assertEquals("batman", shadowOf(n.contentIntent).savedIntent.getStringExtra(MainActivity.EXTRA_PROFILE))
    }

    // ---- posting ----

    @Test fun `posting needs the permission, without it nothing shows and nothing crashes`() {
        val notifier = AndroidNotifier(app)
        notifier.message(item())
        assertEquals(0, shadowOf(nm).allNotifications.size)

        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        notifier.message(item())
        assertEquals(1, shadowOf(nm).allNotifications.size)
    }

    @Test fun `the same message posted twice is one notification`() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val notifier = AndroidNotifier(app)
        notifier.message(item(id = "same"))
        notifier.message(item(id = "same"))
        assertEquals(1, shadowOf(nm).allNotifications.size)
    }

    @Test fun `tracker to notification - background and end of turn shows exactly one, foreground none`() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val notifier = AndroidNotifier(app)
        val tracker = TurnTracker(notifier::turnDone, notifier::needsYou)

        // in front: the turn ends, no notification
        tracker.update(listOf(TurnSnapshot("default", true)))
        tracker.update(listOf(TurnSnapshot("default", false, lastReply = "Fertig.")))
        assertEquals(0, shadowOf(nm).allNotifications.size)

        // away: one
        tracker.update(listOf(TurnSnapshot("default", true)))
        tracker.setForeground(false)
        tracker.update(listOf(TurnSnapshot("default", false, lastReply = "Alles erledigt.\nDetails folgen.")))
        tracker.update(listOf(TurnSnapshot("default", false, lastReply = "Alles erledigt.\nDetails folgen.")))
        val shown = shadowOf(nm).allNotifications
        assertEquals(1, shown.size)
        assertEquals("Kiro ist fertig", title(shown.single()))
        assertEquals("Alles erledigt.", text(shown.single()))
        assertFalse(shown.single().publicVersion == null)
    }

    @Test fun `without a context for the app the factory still names unknown contacts as Kiro`() {
        val n = NotificationFactory.turnDone(app as Context, "unbekannt", "x")
        assertEquals("Kiro ist fertig", title(n))
    }
}

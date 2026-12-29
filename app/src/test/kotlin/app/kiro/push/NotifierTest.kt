package app.kiro.push

import app.kiro.Contacts
import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import androidx.core.app.NotificationCompat
import androidx.test.core.app.ApplicationProvider
import app.kiro.MainActivity
import app.kiro.car.CarLine
import app.kiro.car.CarNotifications
import app.kiro.data.Settings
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
    /** The agent list is process-wide (0.10: the server's list): these tests are about the three agents of 0.9.x. */
    @org.junit.Before fun contactsOf0912() = Contacts.install(Contacts.LEGACY)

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
        assertEquals(Notification.VISIBILITY_SECRET, n.visibility)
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

    @Test fun `a reply and needs-you notifications are private as well`() {
        val car = CarNotifications.conversation(app, "willie", "s1", listOf(CarLine(CarLine.Who.AGENT, "Der Preis ist gefallen", 1_796_454_285_000L)), alert = true)
        assertEquals(Notification.VISIBILITY_SECRET, car.visibility)
        assertEquals("Neue Nachricht", title(car.publicVersion))
        assertNull(text(car.publicVersion))
        assertEquals("Willie", title(car))
        assertEquals("Der Preis ist gefallen", text(car))

        val needs = NotificationFactory.needsYou(app, "default")
        assertEquals(Notification.VISIBILITY_SECRET, needs.visibility)
        assertNull(text(needs.publicVersion))
        assertEquals("Kiro braucht dich", title(needs))
    }

    @Test fun `all channels hide content on the lock screen too`() {
        for (id in listOf(PushChannels.STATUS, PushChannels.REPORTS, PushChannels.IMPORTANT)) {
            assertEquals(id, Notification.VISIBILITY_PRIVATE, nm.getNotificationChannel(id).lockscreenVisibility)
        }
    }

    @Test fun `opting in previews only actual content with no app group`() {
        LockScreenPreviews.setEnabled(app, true)
        val push = NotificationFactory.message(app, item(title = "Report", text = "Actual push"))
        val reply = CarNotifications.conversation(app, "default", "s1",
            listOf(CarLine(CarLine.Who.APP, "Connection diagnostics", 1L), CarLine(CarLine.Who.AGENT, "Actual reply", 2L)), alert = true)
        val status = CarNotifications.conversation(app, "default", "s1", listOf(CarLine(CarLine.Who.APP, "Connection diagnostics", 3L)), alert = true)
        assertEquals("Actual push", text(push))
        assertEquals("Actual reply", text(reply))
        val messages = NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(reply)?.messages?.map { it.text.toString() }
        assertEquals(listOf("Actual reply"), messages)
        listOf(push, reply).forEach { n ->
            assertEquals(Notification.VISIBILITY_PRIVATE, n.visibility)
            assertNull(text(n.publicVersion)) // the system's Hide sensitive content setting still works
            assertNull(n.group)
        }
        val protected = listOf(status, NotificationFactory.needsYou(app, "default"),
            NotificationFactory.scheduledStuck(app, "default", "Details"), NotificationFactory.queueSent(app, 2),
            NotificationFactory.message(app, item().copy(status = "pending")))
        protected.forEach { n ->
            assertEquals(Notification.VISIBILITY_SECRET, n.visibility)
            assertNull(text(n.publicVersion))
            assertNull(n.group)
        }
    }

    @Test fun `revocation replaces active copies across servers without removing inboxes or Auto actions`() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        LockScreenPreviews.setEnabled(app, true)
        val notifier = AndroidNotifier(app)
        val inboxes = listOf("1", "2").associateWith { server ->
            val arrivalTime = 1_800_000_000L
            Inbox(InboxStorage {}, clock = { arrivalTime * 1000 }, writer = java.util.concurrent.Executor { it.run() }, server = server).also { inbox ->
                PushProcessor(MemoryPushState(), inbox, notifier, server = server)
                    .handle(NtfyMessage("same-id", arrivalTime, "Report", "From server $server"))
            }
        }
        val previous = NotificationFactory.activeServer
        try {
            NotificationFactory.activeServer = { "2" }
            notifier.turnDone("willie", TurnDone("local-7", null, "Actual reply."))
        } finally { NotificationFactory.activeServer = previous }
        notifier.queueSent(2)
        val before = nm.activeNotifications.map { it.notification }
        assertEquals(4, before.size)
        assertEquals(setOf("From server 1", "From server 2", "Actual reply."),
            before.filter { it.visibility == Notification.VISIBILITY_PRIVATE }.mapNotNull(::text).toSet())

        LockScreenPreviews.setEnabled(app, false)
        assertFalse(Settings(app).lockScreenMessagePreviews)
        val after = nm.activeNotifications.map { it.notification }
        assertEquals(4, after.size)
        after.forEach {
            assertEquals(Notification.VISIBILITY_SECRET, it.visibility)
            assertNull(text(it.publicVersion))
        }
        val pushes = after.filter { it.channelId == PushChannels.REPORTS && it.category == Notification.CATEGORY_MESSAGE }
        val servers = pushes.map { n ->
            val tap = shadowOf(n.contentIntent).savedIntent
            assertEquals("same-id", tap.getStringExtra(MainActivity.EXTRA_INBOX))
            val server = tap.getStringExtra(MainActivity.EXTRA_SERVER)!!
            assertEquals("From server $server", inboxes.getValue(server).items.value.single().message)
            assertEquals("From server $server", text(n))
            assertTrue(n.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)
            server
        }
        assertEquals(setOf("1", "2"), servers.toSet())
        val reply = after.single { it.channelId == PushChannels.REPLIES }
        assertEquals("2", shadowOf(reply.contentIntent).savedIntent.getStringExtra(MainActivity.EXTRA_SERVER))
        val action = NotificationCompat.getAction(reply, 0)!!
        val auto = shadowOf(action.actionIntent).savedIntent
        assertEquals("local-7", auto.getStringExtra(CarNotifications.EXTRA_SESSION))
        assertEquals("2", auto.getStringExtra(CarNotifications.EXTRA_SERVER))
        assertEquals(CarNotifications.REPLY_KEY, action.remoteInputs!!.single().resultKey)
        assertEquals(1, NotificationCompat.getInvisibleActions(reply).size)
        assertNull(text(NotificationFactory.message(app, item()).publicVersion))
    }

    @Test fun `upgrading does not opt in or couple previews to the app lock`() {
        val upgraded = Settings(Settings.devicePrefs(app), hadSession = true)
        assertFalse(upgraded.lockScreenMessagePreviews)
        val initialLock = upgraded.lockEnabled
        LockScreenPreviews.setEnabled(app, true)
        assertTrue(Settings(app).lockScreenMessagePreviews)
        assertEquals(initialLock, upgraded.lockEnabled)
    }

    @Test fun `startup protects an already posted pre-upgrade notification without losing its tap target`() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val legacy = NotificationFactory.message(app, item(id = "legacy-id")).apply {
            visibility = Notification.VISIBILITY_PRIVATE
        }
        nm.notify(682, legacy)
        PushChannels.create(app)
        val safe = nm.activeNotifications.single { it.id == 682 }.notification
        assertEquals(Notification.VISIBILITY_SECRET, safe.visibility)
        assertNull(text(safe.publicVersion))
        assertEquals("legacy-id", shadowOf(safe.contentIntent).savedIntent.getStringExtra(MainActivity.EXTRA_INBOX))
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
        assertEquals(5, nm.notificationChannels.count { it.id.startsWith("push_") })
    }

    @Test fun `the permanent notification is quiet, ongoing and secret`() {
        val n = NotificationFactory.status(app, "Kiro verbunden")
        assertEquals(PushChannels.STATUS, n.channelId)
        assertEquals("Kiro verbunden", title(n))
        assertTrue(n.flags and Notification.FLAG_ONGOING_EVENT != 0)
        assertEquals(Notification.VISIBILITY_SECRET, n.visibility)
        assertNull(n.group)
    }

    // ---- tap targets ----

    @Test fun `tapping a push message opens the app on that message`() {
        val n = NotificationFactory.message(app, item(id = "wZgH7geLabFq"))
        val intent = shadowOf(n.contentIntent).savedIntent
        assertEquals(MainActivity::class.java.name, intent.component?.className)
        assertEquals("wZgH7geLabFq", intent.getStringExtra(MainActivity.EXTRA_INBOX))
    }

    @Test fun `different messages get different pending intents`() {
        val a = NotificationFactory.message(app, item(id = "Aa"))
        val b = NotificationFactory.message(app, item(id = "BB")) // same hash code
        assertEquals("Aa", shadowOf(a.contentIntent).savedIntent.getStringExtra(MainActivity.EXTRA_INBOX))
        assertEquals("BB", shadowOf(b.contentIntent).savedIntent.getStringExtra(MainActivity.EXTRA_INBOX))
    }

    @Test fun `a reply opens exactly that chat`() {
        val n = CarNotifications.conversation(app, "batman", null, listOf(CarLine(CarLine.Who.AGENT, "x", 1L)), alert = true)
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
        tracker.update(listOf(TurnSnapshot("default", false, lastReply = "Alles erledigt.\nDetails folgen.", sessionId = "local-1")))
        tracker.update(listOf(TurnSnapshot("default", false, lastReply = "Alles erledigt.\nDetails folgen.", sessionId = "local-1")))
        val shown = shadowOf(nm).allNotifications
        assertEquals(1, shown.size)
        assertEquals("Kiro", title(shown.single()))
        assertEquals("Alles erledigt. Details folgen.", text(shown.single()))
        assertFalse(shown.single().publicVersion == null)
    }

    @Test fun `without a context for the app the factory still names unknown contacts as Kiro`() {
        val n = CarNotifications.conversation(app as Context, "unbekannt", null, listOf(CarLine(CarLine.Who.AGENT, "x", 1L)), alert = true)
        assertEquals("Kiro", title(n))
    }
}

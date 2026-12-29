package app.kiro.car

import app.kiro.Contacts
import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.pm.PackageManager
import androidx.core.app.NotificationCompat
import androidx.core.app.RemoteInput
import androidx.test.core.app.ApplicationProvider
import app.kiro.MainActivity
import app.kiro.push.PushChannels
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * What Android Auto requires of a messaging notification ("Extend messaging notifications to Android Auto"): MessagingStyle with the
 * agent as sender, a reply action (SEMANTIC_ACTION_REPLY, RemoteInput, no UI), a mark-as-read action (no UI), and the manifest
 * declaration. Whether the car really shows and reads it is only visible in the car.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CarNotificationTest {
    /** The agent list is process-wide (0.10: the server's list): these tests are about the three agents of 0.9.x. */
    @org.junit.Before fun contactsOf0912() = Contacts.install(Contacts.LEGACY)

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val nm: NotificationManager get() = app.getSystemService(NotificationManager::class.java)

    @Before fun channels() = PushChannels.create(app)

    private fun agent(text: String, t: Long = 1_796_454_285_000L) = CarLine(CarLine.Who.AGENT, text, t)
    private fun user(text: String, t: Long = 1_796_454_290_000L) = CarLine(CarLine.Who.USER, text, t)
    private fun build(profile: String = "default", session: String? = "local-1", lines: List<CarLine> = listOf(agent("Guten Morgen.")), alert: Boolean = true) =
        CarNotifications.conversation(app, profile, session, lines, alert)

    private fun style(n: Notification) = NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(n)!!
    private fun actions(n: Notification) = (0 until NotificationCompat.getActionCount(n)).map { i -> NotificationCompat.getAction(n, i)!! }
    private fun invisible(n: Notification) = NotificationCompat.getInvisibleActions(n)
    private fun replyAction(n: Notification) = (actions(n) + invisible(n)).first { it.semanticAction == NotificationCompat.Action.SEMANTIC_ACTION_REPLY }
    private fun readAction(n: Notification) = (actions(n) + invisible(n)).first { it.semanticAction == NotificationCompat.Action.SEMANTIC_ACTION_MARK_AS_READ }

    // ---- the notification ----

    @Test fun `a reply is a MessagingStyle conversation with the agent as the sender`() {
        val n = build(profile = "willie", lines = listOf(agent("Der Preis ist gefallen.")))
        val s = style(n)
        assertFalse("one-to-one, not a group", s.isGroupConversation)
        val m = s.messages.single()
        assertEquals("Der Preis ist gefallen.", m.text.toString())
        assertEquals("Willie", m.person!!.name.toString())
        assertEquals("kiro:willie", m.person!!.key)
        assertEquals(NotificationCompat.CATEGORY_MESSAGE, n.category)
        assertEquals(PushChannels.REPLIES, n.channelId)
    }

    @Test fun `each contact is its own conversation with its own notification id and request codes`() {
        val kiro = build("default"); val willie = build("willie"); val batman = build("batman")
        assertEquals(setOf("Kiro", "Willie", "Batman"), listOf(kiro, willie, batman).map { style(it).messages.single().person!!.name.toString() }.toSet())
        val reqs = listOf("default", "willie", "batman").map { shadowOf(replyAction(build(it)).actionIntent).requestCode }
        assertEquals("distinct pending intents per contact", 3, reqs.toSet().size)
    }

    @Test fun `what the user said shows as the device user and the agent line stays the sender`() {
        val n = build(lines = listOf(agent("Soll ich das machen?"), user("Ja, bitte."), agent("Erledigt.", 1_796_454_300_000L)))
        val ms = style(n).messages
        assertEquals(listOf("Kiro", "Ich", "Kiro"), ms.map { it.person!!.name.toString() })
        assertEquals(listOf("Soll ich das machen?", "Ja, bitte.", "Erledigt."), ms.map { it.text.toString() })
        assertEquals("the newest message of Kiro is the text of the notification", "Erledigt.", n.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
    }

    @Test fun `a notice of the app is not signed as Kiro`() {
        val n = build(lines = listOf(CarLine(CarLine.Who.APP, "Das hat nicht geklappt: Keine Verbindung.", 1L)))
        assertEquals("Kiro App", style(n).messages.single().person!!.name.toString())
    }

    // ---- reply action ----

    @Test fun `the reply action is what Android Auto asks for`() {
        val a = replyAction(build())
        assertEquals(NotificationCompat.Action.SEMANTIC_ACTION_REPLY, a.semanticAction)
        assertFalse("must not open a screen", a.showsUserInterface)
        assertFalse(a.allowGeneratedReplies)
        val input = a.remoteInputs!!.single()
        assertEquals(CarNotifications.REPLY_KEY, input.resultKey)
        assertTrue(input.allowFreeFormInput)
    }

    @Test fun `the reply pending intent is an explicit mutable broadcast to our receiver with profile and session`() {
        val a = replyAction(build(profile = "batman", session = "local-42"))
        val pi = shadowOf(a.actionIntent)
        assertTrue("broadcast: no activity, no UI", pi.isBroadcastIntent)
        val intent = pi.savedIntent
        assertEquals(CarReplyReceiver::class.java.name, intent.component?.className)
        assertEquals(CarNotifications.ACTION_REPLY, intent.action)
        assertEquals("batman", intent.getStringExtra(CarNotifications.EXTRA_PROFILE))
        assertEquals("local-42", intent.getStringExtra(CarNotifications.EXTRA_SESSION))
        assertTrue("mutable, or the system cannot put the spoken text in", pi.flags and android.app.PendingIntent.FLAG_MUTABLE != 0)
    }

    @Test fun `a newer notification of the same contact updates the session its reply goes to`() {
        build(session = "local-1")
        val newer = build(session = "local-2")
        assertEquals("local-2", shadowOf(replyAction(newer).actionIntent).savedIntent.getStringExtra(CarNotifications.EXTRA_SESSION))
    }

    @Test fun `an action kept from an older conversation still names that conversation after newer ones were posted`() {
        fun of(server: String, session: String) = CarNotifications.conversation(app, "default", session, listOf(agent("x")), true, server)
        for (action in listOf(::replyAction, ::readAction)) {
            val kept = action(of("1", "local-a")).actionIntent
            val others = listOf(action(of("1", "local-b")).actionIntent, action(of("2", "local-a")).actionIntent)
            others.forEach { org.junit.Assert.assertNotEquals(kept, it) }
            val target = shadowOf(kept).savedIntent
            assertEquals("local-a", target.getStringExtra(CarNotifications.EXTRA_SESSION))
            assertEquals("1", target.getStringExtra(CarNotifications.EXTRA_SERVER))
            assertEquals("local-b", shadowOf(others[0]).savedIntent.getStringExtra(CarNotifications.EXTRA_SESSION))
            assertEquals("2", shadowOf(others[1]).savedIntent.getStringExtra(CarNotifications.EXTRA_SERVER))
        }
    }

    // ---- mark as read ----

    @Test fun `mark as read is an invisible action without a screen`() {
        val n = build()
        val a = readAction(n)
        assertEquals(NotificationCompat.Action.SEMANTIC_ACTION_MARK_AS_READ, a.semanticAction)
        assertFalse(a.showsUserInterface)
        assertNull("no input needed", a.remoteInputs?.firstOrNull())
        assertFalse("not among the visible buttons", actions(n).any { it.semanticAction == NotificationCompat.Action.SEMANTIC_ACTION_MARK_AS_READ })
        val pi = shadowOf(a.actionIntent)
        assertTrue(pi.isBroadcastIntent)
        assertEquals(CarNotifications.ACTION_MARK_READ, pi.savedIntent.action)
        assertEquals("default", pi.savedIntent.getStringExtra(CarNotifications.EXTRA_PROFILE))
        assertTrue("immutable", pi.flags and android.app.PendingIntent.FLAG_IMMUTABLE != 0)
    }

    @Test fun `swiping the notification away counts as read`() {
        val n = build(profile = "willie")
        val d = shadowOf(n.deleteIntent)
        assertEquals(CarNotifications.ACTION_MARK_READ, d.savedIntent.action)
        assertEquals("willie", d.savedIntent.getStringExtra(CarNotifications.EXTRA_PROFILE))
    }

    // ---- lock screen, alerting, tap ----

    @Test fun `the lock screen shows no content`() {
        val n = build(profile = "willie", lines = listOf(agent("Geheimer Inhalt")))
        assertEquals(Notification.VISIBILITY_SECRET, n.visibility)
        val pub = n.publicVersion
        assertNotNull(pub)
        assertEquals("Neue Nachricht", pub.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        assertNull(pub.extras.getCharSequence(Notification.EXTRA_TEXT))
        assertEquals(PushChannels.REPLIES, pub.channelId)
        assertEquals(Notification.VISIBILITY_PRIVATE, nm.getNotificationChannel(PushChannels.REPLIES).lockscreenVisibility)
    }

    @Test fun `the replies channel is loud enough for the car and an update that only shows the user's line stays quiet`() {
        assertEquals(NotificationManager.IMPORTANCE_HIGH, nm.getNotificationChannel(PushChannels.REPLIES).importance)
        assertFalse(build(alert = true).flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)
        assertTrue(build(alert = false).flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)
    }

    @Test fun `a tap opens the chat of that contact`() {
        val n = build(profile = "batman")
        assertEquals("batman", shadowOf(n.contentIntent).savedIntent.getStringExtra(MainActivity.EXTRA_PROFILE))
    }

    // ---- manifest ----

    @Test fun `the manifest declares Android Auto notification support`() {
        val info = app.packageManager.getApplicationInfo(app.packageName, PackageManager.GET_META_DATA)
        val resId = info.metaData.getInt("com.google.android.gms.car.application")
        assertNotEquals("meta-data points at a resource", 0, resId)
        assertEquals("@xml/automotive_app_desc", "@xml/" + app.resources.getResourceEntryName(resId))
        val xml = app.resources.getXml(resId)
        val uses = mutableListOf<String>()
        var root: String? = null
        while (xml.eventType != org.xmlpull.v1.XmlPullParser.END_DOCUMENT) {
            if (xml.eventType == org.xmlpull.v1.XmlPullParser.START_TAG) {
                if (root == null) root = xml.name
                if (xml.name == "uses") uses += xml.getAttributeValue(null, "name")
            }
            xml.next()
        }
        assertEquals("automotiveApp", root)
        assertEquals(listOf("notification"), uses)
    }

    @Test fun `the receiver is declared and not exported`() {
        val info = app.packageManager.getPackageInfo(app.packageName, PackageManager.GET_RECEIVERS)
        val r = info.receivers!!.first { it.name == CarReplyReceiver::class.java.name }
        assertFalse(r.exported)
    }

    @Test fun `no new permission is needed`() {
        val p = app.packageManager.getPackageInfo(app.packageName, PackageManager.GET_PERMISSIONS).requestedPermissions!!.toSet()
        assertTrue(Manifest.permission.POST_NOTIFICATIONS in p)
        assertFalse(p.any { it.contains("CAR", ignoreCase = false) && !it.contains("CARRIER") })
    }
}

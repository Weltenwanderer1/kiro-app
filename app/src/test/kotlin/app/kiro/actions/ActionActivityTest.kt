package app.kiro.actions

import android.app.Application
import android.content.Intent
import android.provider.AlarmClock
import androidx.test.core.app.ApplicationProvider
import app.kiro.KiroApplication
import app.kiro.push.InboxItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** The "Ausführen" button of a notification: the see-through activity runs the message once and finishes. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ActionActivityTest {
    private val app: KiroApplication = ApplicationProvider.getApplicationContext()
    private val container get() = app.container

    /** The notification buttons belong to a server that is set up and has phone actions on (0.11: a removed or switched-off server runs nothing). */
    @Before fun serverWithPhoneActions() {
        container.settings.addServer("1", "http://100.64.0.1:8642", "alex")
        container.settings.server("1").actionsEnabled = true
    }

    private fun fresh(type: String, params: String, id: String, expires: Long) =
        ActionFixtures.make(type, params, id = id, expires = expires)

    @Test fun `with the app lock up (cold start, no fingerprint yet) the button does nothing and the question stays open`() {
        val raw = fresh("timer", """{"seconds": 90, "label": ""}""", "act-9", soon)
        val (c, started) = launch(raw, unlock = false)
        assertNull(started)
        assertTrue(c.get().isFinishing)
        assertEquals(ActionStatus.Pending.code, container.inbox.find("ntfy1")?.status)
        container.lock.unlock() // the fingerprint in the app
        assertEquals(AlarmClock.ACTION_SET_TIMER, launch(raw, "ntfy1").second?.action)
    }

    private val soon get() = System.currentTimeMillis() / 1000 + 300

    /** [unlock]: the fingerprint lock is on by default and locked at cold start; the button tests act as after an unlock. */
    private fun launch(raw: String, inboxId: String = "ntfy1", unlock: Boolean = true): Pair<org.robolectric.android.controller.ActivityController<ActionActivity>, Intent?> {
        if (unlock) container.lock.unlock()
        container.inbox.put(InboxItem(inboxId, System.currentTimeMillis() / 1000, "Kiro-Aktion", "wartet", 3, status = ActionStatus.Pending.code, expires = soon))
        val i = Intent(app, ActionActivity::class.java).putExtra(ActionReceiver.EXTRA_INBOX_ID, inboxId).putExtra(ActionReceiver.EXTRA_RAW, raw)
        val c = Robolectric.buildActivity(ActionActivity::class.java, i).setup()
        return c to shadowOf(c.get()).nextStartedActivity
    }

    @Test fun `the button runs a timer through the clock app, marks the entry done and finishes`() {
        val raw = fresh("timer", """{"seconds": 90, "label": "Ei"}""", "act-1", soon)
        val (c, started) = launch(raw)
        assertEquals(AlarmClock.ACTION_SET_TIMER, started?.action)
        assertEquals(90, started?.getIntExtra(AlarmClock.EXTRA_LENGTH, 0))
        assertTrue(c.get().isFinishing)
        assertEquals(ActionStatus.Done.code, container.inbox.find("ntfy1")?.status)
    }

    @Test fun `a dial question opens only the dialer`() {
        val (_, started) = launch(fresh("dial", """{"number": "+43 1 234567"}""", "act-2", soon))
        assertEquals(Intent.ACTION_DIAL, started?.action)
    }

    @Test fun `the same message a second time does nothing`() {
        val raw = fresh("timer", """{"seconds": 90, "label": "Ei"}""", "act-3", soon)
        launch(raw)
        val (c, second) = launch(raw)
        assertNull(second)
        assertTrue(c.get().isFinishing)
    }

    @Test fun `a message that ran out meanwhile does nothing`() {
        val (c, started) = launch(fresh("timer", """{"seconds": 90, "label": ""}""", "act-4", System.currentTimeMillis() / 1000 - 600))
        assertNull(started)
        assertTrue(c.get().isFinishing)
        assertEquals(ActionStatus.Expired.code, container.inbox.find("ntfy1")?.status)
    }

    @Test fun `junk in the extras does nothing and does not crash`() {
        val (c, started) = launch("{kaputt")
        assertNull(started)
        assertTrue(c.get().isFinishing)
        assertEquals(ActionStatus.Invalid.code, container.inbox.find("ntfy1")?.status)
        val empty = Robolectric.buildActivity(ActionActivity::class.java, Intent(app, ActionActivity::class.java)).setup()
        assertTrue(empty.get().isFinishing)
    }

    @Test fun `dnd without access sends the user to the access settings instead of failing silently`() {
        val (_, started) = launch(fresh("dnd", """{"on": true, "minutes": 30}""", "act-5", soon))
        assertEquals(android.provider.Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS, started?.action)
        assertEquals(ActionStatus.Failed.code, container.inbox.find("ntfy1")?.status)
    }
}

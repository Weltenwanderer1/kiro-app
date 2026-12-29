package app.kiro.push

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationCompat
import androidx.test.core.app.ApplicationProvider
import app.kiro.Contacts
import app.kiro.MainActivity
import app.kiro.car.CarNotifications
import app.kiro.data.Settings
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowNotificationManager

/**
 * The order of the real NotificationManagerService (android-12, -14 and -16): notify() and cancel() only queue work for one worker, the
 * app's own list does not contain what is still queued, and updates of a known notification can be dropped without an error.
 */
@Implements(NotificationManager::class)
class SlowNotificationManager : ShadowNotificationManager() {
    @Implementation public override fun notify(tag: String?, id: Int, notification: Notification) {
        if (dropUpdates && super.getActiveNotifications().any { it.tag == tag && it.id == id }) return
        run { super.notify(tag, id, notification) }
    }

    @Implementation public override fun cancel(tag: String?, id: Int) = run { super.cancel(tag, id) }

    @Implementation public override fun getActiveNotifications(): Array<StatusBarNotification> = super.getActiveNotifications()

    private fun run(work: () -> Unit) { if (held) queue += work else work() }

    companion object {
        var held = false
        var dropUpdates = false
        private val queue = ArrayDeque<() -> Unit>()

        fun work() { held = false; while (queue.isNotEmpty()) { queue.removeFirst()() } }
        fun reset() { held = false; dropUpdates = false; queue.clear() }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], shadows = [SlowNotificationManager::class])
class LockScreenRevocationTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private val nm: NotificationManager get() = app.getSystemService(NotificationManager::class.java)
    private val notifier by lazy { AndroidNotifier(app) }

    @Before fun ready() {
        SlowNotificationManager.reset()
        Contacts.install(Contacts.LEGACY)
        PushChannels.create(app)
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        LockScreenPreviews.setEnabled(app, false) // the object outlives a test
        LockScreenPreviews.setEnabled(app, true)
    }

    @After fun clean() = SlowNotificationManager.reset()

    private fun push(id: String, text: String) = notifier.message(InboxItem(id, 1_796_454_285L, "Report", text, 3))
    private fun text(n: Notification) = n.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()
    private fun shown() = nm.activeNotifications.map { it.notification }
    private fun readable() = shown().filter { it.visibility != Notification.VISIBILITY_SECRET }

    @Test fun `a preview still on its way to the shade does not survive switching previews off`() {
        SlowNotificationManager.held = true
        push("late", "Private text")
        notifier.turnDone("willie", TurnDone("local-7", null, "Private reply."))
        assertTrue("Android does not list them yet", shown().isEmpty())
        LockScreenPreviews.setEnabled(app, false)
        SlowNotificationManager.work()
        assertEquals(emptyList<Notification>(), readable())
    }

    @Test fun `an update on its way keeps its newest text and tap target, but only as secret`() {
        notifier.turnDone("willie", TurnDone("local-7", null, "First answer."))
        SlowNotificationManager.held = true
        notifier.turnDone("willie", TurnDone("local-7", null, "Second answer."))
        LockScreenPreviews.setEnabled(app, false)
        SlowNotificationManager.work()
        val n = shown().single()
        assertEquals(Notification.VISIBILITY_SECRET, n.visibility)
        assertEquals("Second answer.", text(n))
        assertNull(text(n.publicVersion))
        assertEquals("willie", shadowOf(n.contentIntent).savedIntent.getStringExtra(MainActivity.EXTRA_PROFILE))
        val reply = NotificationCompat.getAction(n, 0)!!
        assertEquals("local-7", shadowOf(reply.actionIntent).savedIntent.getStringExtra(CarNotifications.EXTRA_SESSION))
        assertEquals(CarNotifications.REPLY_KEY, reply.remoteInputs!!.single().resultKey)
        assertEquals(1, NotificationCompat.getInvisibleActions(n).size)
        assertEquals(2, NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(n)!!.messages.size)
    }

    @Test fun `the redacted copy makes no second sound and joins no other notification`() {
        push("a", "One"); push("b", "Two")
        LockScreenPreviews.setEnabled(app, false)
        val now = shown()
        assertEquals(setOf("One", "Two"), now.map(::text).toSet())
        assertEquals("each on its own", 2, now.map { it.group }.toSet().size)
        now.forEach {
            assertEquals(Notification.VISIBILITY_SECRET, it.visibility)
            assertEquals(Notification.GROUP_ALERT_SUMMARY, it.groupAlertBehavior)
            assertTrue(it.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)
        }
    }

    @Test fun `a dropped update cannot leave the readable text behind`() {
        push("a", "One")
        SlowNotificationManager.dropUpdates = true
        SlowNotificationManager.held = true
        LockScreenPreviews.setEnabled(app, false)
        SlowNotificationManager.work()
        assertEquals(emptyList<Notification>(), readable())
    }

    @Test fun `a message that was already dismissed does not come back`() {
        push("a", "One")
        nm.activeNotifications.single().let { nm.cancel(it.tag, it.id) }
        LockScreenPreviews.setEnabled(app, false)
        assertTrue(shown().isEmpty())
    }

    @Test fun `messages after switching off are secret, and nothing readable follows them`() {
        SlowNotificationManager.held = true
        push("a", "One")
        LockScreenPreviews.setEnabled(app, false)
        push("b", "Two")
        SlowNotificationManager.work()
        assertEquals(listOf("Two"), shown().map(::text))
        assertEquals(emptyList<Notification>(), readable())
    }

    @Test fun `an interrupted revocation is finished at the next start from the stored list, which holds no content`() {
        SlowNotificationManager.held = true
        push("late", "Private text")
        val stored = app.getSharedPreferences("kiro_notification_previews", Context.MODE_PRIVATE).all.values.joinToString()
        assertTrue(stored, "late" in stored)
        assertFalse(stored, "Private" in stored || "Report" in stored)
        // The process ended after the choice was saved and before anything was withdrawn; memory is gone too.
        Settings.devicePrefs(app).edit().putBoolean(Settings.KEY_LOCK_SCREEN_MESSAGE_PREVIEWS, false).commit()
        LockScreenPreviews.forgetMemoryForTest()
        PushChannels.create(app)
        SlowNotificationManager.work()
        assertEquals(emptyList<Notification>(), readable())
        assertTrue(app.getSharedPreferences("kiro_notification_previews", Context.MODE_PRIVATE).all.isEmpty())
    }
}

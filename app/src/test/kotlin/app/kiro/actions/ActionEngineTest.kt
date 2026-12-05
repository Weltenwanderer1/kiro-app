package app.kiro.actions

import android.content.Intent
import android.provider.AlarmClock
import app.kiro.push.Inbox
import app.kiro.push.InboxStorage
import kotlinx.coroutines.launch
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.Executor

class FakePhone : PhoneControl {
    val started = mutableListOf<Intent>()
    val torch = mutableListOf<Boolean>()
    val keys = mutableListOf<MediaCmd>()
    val dnd = mutableListOf<Pair<Boolean, Int?>>()
    var apps: List<LauncherApp> = listOf(LauncherApp("Spotify", "com.spotify.music", "com.spotify.music.Main"))
    var canStart = true
    var dndAccess = true
    var boom = false

    override fun startFirst(candidates: List<Intent>): Boolean {
        if (boom) error("boom")
        if (!canStart) return false
        started += candidates.first()
        return true
    }
    override fun setTorch(on: Boolean): Boolean { if (boom) error("boom"); torch += on; return true }
    override fun mediaKey(cmd: MediaCmd): Boolean { keys += cmd; return true }
    override fun dndAccessGranted() = dndAccess
    override fun setDnd(on: Boolean, minutes: Int?): Boolean { dnd += on to minutes; return true }
    override fun launcherApps() = apps
}

class FakeActionNotifier : ActionNotifier {
    data class Asked(val inboxId: String, val raw: String, val text: String, val confirm: Boolean, val expiresSec: Long)
    val asked = mutableListOf<Asked>()
    val cancelled = mutableListOf<String>()
    override fun ask(inboxId: String, raw: String, text: String, confirm: Boolean, expiresSec: Long) { asked += Asked(inboxId, raw, text, confirm, expiresSec) }
    override fun cancel(inboxId: String) { cancelled += inboxId }
}

/** The engine with fakes: what runs, what asks, what the inbox says. Robolectric only for real Intent objects. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ActionEngineTest {
    private val phone = FakePhone()
    private val notifier = FakeActionNotifier()
    private val ledger = MemoryActionLedger()
    private val inbox = Inbox(InboxStorage { }, { clock }, Executor { it.run() }).also { it.load(emptyList()) }
    private var clock = (ActionFixtures.CREATED + 5) * 1000
    private var visible = true
    private var enabled = true
    private var direct = true
    private var locked = false
    private var lockOn = false
    private var lockNow = 0L
    private val appLock = app.kiro.lock.AppLock(enabled = { lockOn }, graceMs = 30_000, clock = { lockNow })
    // The same wiring as AppContainer: the phone lock or the app's own lock.
    private val engine = ActionEngine({ enabled }, { direct }, ledger, inbox, notifier, phone, { visible }, { clock }, locked = { locked || appLock.needsUnlock() })

    private var n = 0
    private fun send(raw: String) = engine.handle(ActionFixtures.message("n${++n}", raw))
    private fun entry() = inbox.items.value.single()
    private fun status() = ActionStatus.of(entry().status)

    // ---- direct tier ----

    @Test fun `a harmless action with the app in front runs at once and says so`() {
        val notices = collectNotices()
        send(ActionFixtures.timer)
        assertEquals(AlarmClock.ACTION_SET_TIMER, phone.started.single().action)
        assertEquals(ActionStatus.Done, status())
        assertTrue(entry().message, entry().message.startsWith("⏱ Timer 10 min"))
        assertTrue(entry().read)
        assertTrue(engine.asks.value.isEmpty())
        assertTrue(notifier.asked.isEmpty())
        assertEquals(listOf("⏱ Timer 10 min „Nudeln“ gestellt"), notices())
    }

    @Test fun `every harmless type runs at once when the app is in front`() {
        for (raw in listOf(ActionFixtures.timer, ActionFixtures.alarm, ActionFixtures.navigateWalk, ActionFixtures.openApp, ActionFixtures.torchOn, ActionFixtures.mediaPause)) send(raw)
        assertEquals(4, phone.started.size) // timer, alarm, navigate, open_app
        assertEquals(listOf(true), phone.torch)
        assertEquals(listOf(MediaCmd.Pause), phone.keys)
        assertTrue(inbox.items.value.all { it.status == ActionStatus.Done.code })
        assertTrue(notifier.asked.isEmpty())
    }

    @Test fun `with the app away torch and media run in the service without any notification`() {
        visible = false
        send(ActionFixtures.torchOn)
        send(ActionFixtures.mediaPause)
        assertEquals(listOf(true), phone.torch)
        assertEquals(listOf(MediaCmd.Pause), phone.keys)
        assertTrue(notifier.asked.isEmpty())
        assertTrue(inbox.items.value.all { it.status == ActionStatus.Done.code })
    }

    @Test fun `with the app away timer alarm navigate and open_app wait behind a notification with Ausfuehren only`() {
        visible = false
        for (raw in listOf(ActionFixtures.timer, ActionFixtures.alarm, ActionFixtures.navigateWalk, ActionFixtures.openApp)) send(raw)
        assertTrue("nothing is started from the background", phone.started.isEmpty())
        assertEquals(4, notifier.asked.size)
        assertTrue(notifier.asked.none { it.confirm })
        assertTrue(inbox.items.value.all { it.status == ActionStatus.Pending.code && !it.read })
        assertTrue(notifier.asked.first().text.contains("Timer 10 min"))
    }

    @Test fun `Ausfuehren on that notification runs it once, a second tap does nothing`() {
        visible = false
        send(ActionFixtures.timer)
        val a = notifier.asked.single()
        val r = engine.approve(a.inboxId, a.raw)
        assertTrue(r is ActionOutcome.Done)
        assertEquals(1, phone.started.size)
        assertEquals(ActionStatus.Done, status())
        assertNull(engine.approve(a.inboxId, a.raw))
        assertEquals("still one", 1, phone.started.size)
        assertTrue(a.inboxId in notifier.cancelled)
    }

    // ---- tier with confirmation ----

    private val confirmTypes = listOf(ActionFixtures.openUrl, ActionFixtures.dial, ActionFixtures.smsDraft, ActionFixtures.dndOn60)

    @Test fun `dial sms url and dnd always ask, also with the app in front, and nothing starts before the yes`() {
        for (raw in confirmTypes) send(raw)
        assertTrue(phone.started.isEmpty() && phone.dnd.isEmpty())
        assertEquals(4, engine.asks.value.size)
        assertTrue(notifier.asked.isEmpty())
        assertTrue(inbox.items.value.all { it.status == ActionStatus.Pending.code })
    }

    @Test fun `dial sms url and dnd ask with Ausfuehren and Ablehnen when the app is away`() {
        visible = false
        for (raw in confirmTypes) send(raw)
        assertTrue(phone.started.isEmpty() && phone.dnd.isEmpty())
        assertEquals(4, notifier.asked.size)
        assertTrue(notifier.asked.all { it.confirm })
        assertTrue(engine.asks.value.isEmpty())
    }

    @Test fun `the dialog names what happens, and the yes opens the dialer, never a call`() {
        send(ActionFixtures.dial)
        val ask = engine.asks.value.single()
        assertEquals("Das Wählfeld mit +43 1 234567 öffnen (es wird nicht angerufen)", ActionText.ask(ask.action))
        val r = engine.approve(ask.inboxId)
        assertTrue(r is ActionOutcome.Done)
        assertEquals(Intent.ACTION_DIAL, phone.started.single().action)
        assertTrue(engine.asks.value.isEmpty())
        assertEquals(ActionStatus.Done, status())
    }

    @Test fun `the sms yes opens a draft and sends nothing`() {
        send(ActionFixtures.smsDraft)
        engine.approve(engine.asks.value.single().inboxId)
        val i = phone.started.single()
        assertEquals(Intent.ACTION_SENDTO, i.action)
        assertEquals("smsto", i.data?.scheme)
        assertEquals("Hallo Käse", i.getStringExtra("sms_body"))
        assertFalse(entry().message.contains("Käse")) // the inbox keeps no message text
    }

    @Test fun `Ablehnen runs nothing and a later yes is refused`() {
        send(ActionFixtures.dial)
        val ask = engine.asks.value.single()
        engine.decline(ask.inboxId)
        assertEquals(ActionStatus.Declined, status())
        assertTrue(engine.asks.value.isEmpty())
        assertNull(engine.approve(ask.inboxId, ask.raw))
        assertTrue(phone.started.isEmpty())
    }

    @Test fun `declining on the notification works with the raw message only`() {
        visible = false
        send(ActionFixtures.smsDraft)
        val a = notifier.asked.single()
        engine.decline(a.inboxId, a.raw)
        assertEquals(ActionStatus.Declined, status())
        assertNull(engine.approve(a.inboxId, a.raw))
        assertTrue(phone.started.isEmpty())
    }

    @Test fun `the dialog going away with the app becomes a notification`() {
        send(ActionFixtures.dial)
        engine.onBackgrounded()
        assertTrue(engine.asks.value.isEmpty())
        val a = notifier.asked.single()
        assertTrue(a.confirm)
        assertEquals(inbox.items.value.single().id, a.inboxId)
        engine.approve(a.inboxId, a.raw)
        assertEquals(Intent.ACTION_DIAL, phone.started.single().action)
    }

    // ---- locked phone (0.6: a conversation by "Hey Kiro" on a locked phone) ----

    @Test fun `on a locked phone a confirmation neither runs from the dialog nor from the notification, and it stays open`() {
        send(ActionFixtures.dial)
        val id = inbox.items.value.single().id
        val raw = engine.asks.value.single().raw
        locked = true
        assertNull(engine.approve(id))
        assertNull(engine.approve(id, raw))
        assertTrue(phone.started.isEmpty())
        assertEquals("still waiting for the yes", 1, engine.asks.value.size)
        locked = false
        assertEquals(Intent.ACTION_DIAL, engine.approve(id)?.let { phone.started.single().action })
    }

    @Test fun `the app lock blocks approve too - while it asks, and after its grace time in the background - and a fingerprint frees it`() {
        lockOn = true
        send(ActionFixtures.dial)
        val id = inbox.items.value.single().id
        val raw = engine.asks.value.single().raw
        // the fingerprint screen is up (locked flag set, e.g. after the grace time at the last return): both yes do nothing
        appLock.onBackgrounded(); lockNow += 31_000; appLock.onForegrounded()
        assertNull(engine.approve(id)); assertNull(engine.approve(id, raw))
        assertTrue(phone.started.isEmpty())
        appLock.unlock()
        // the app goes to the background (screen off), the grace time passes: the notification button must not run it
        appLock.onBackgrounded(); lockNow += 31_000
        assertNull(engine.approve(id, raw))
        assertTrue(phone.started.isEmpty())
        assertEquals("still waiting for the yes", 1, engine.asks.value.size)
        // fingerprint again: ok
        appLock.onForegrounded(); appLock.unlock()
        assertEquals(Intent.ACTION_DIAL, engine.approve(id)?.let { phone.started.single().action })
    }

    @Test fun `within the grace time a notification button still works`() {
        lockOn = true; appLock.unlock()
        send(ActionFixtures.dial)
        val id = inbox.items.value.single().id
        val raw = engine.asks.value.single().raw
        appLock.onBackgrounded(); lockNow += 10_000
        assertEquals(Intent.ACTION_DIAL, engine.approve(id, raw)?.let { phone.started.single().action })
    }

    // ---- switches ----

    @Test fun `with direct off every action asks`() {
        direct = false
        send(ActionFixtures.timer)
        send(ActionFixtures.torchOn)
        assertTrue(phone.started.isEmpty() && phone.torch.isEmpty())
        assertEquals(2, engine.asks.value.size)
        visible = false
        send(ActionFixtures.mediaPause)
        send(ActionFixtures.alarm)
        assertTrue(phone.keys.isEmpty())
        assertEquals(2, notifier.asked.size)
        assertTrue("with Ablehnen too", notifier.asked.all { it.confirm })
    }

    @Test fun `with actions off nothing runs, the inbox says ignoriert`() {
        enabled = false
        send(ActionFixtures.timer)
        send(ActionFixtures.dial)
        assertTrue(phone.started.isEmpty())
        assertTrue(engine.asks.value.isEmpty() && notifier.asked.isEmpty())
        assertEquals(2, inbox.items.value.size)
        assertTrue(inbox.items.value.all { it.status == ActionStatus.Ignored.code && it.read })
    }

    // ---- age and duplicates ----

    @Test fun `an expired action is never run, the inbox says abgelaufen`() {
        clock = (ActionFixtures.EXPIRES + 121) * 1000
        send(ActionFixtures.timer)
        assertTrue(phone.started.isEmpty())
        assertEquals(ActionStatus.Expired, status())
        assertTrue(notifier.asked.isEmpty() && engine.asks.value.isEmpty())
    }

    @Test fun `two minutes after expiry are still forgiven, three are not`() {
        clock = (ActionFixtures.EXPIRES + 120) * 1000
        send(ActionFixtures.timer)
        assertEquals(1, phone.started.size)
        clock = (ActionFixtures.EXPIRES + 121) * 1000
        send(ActionFixtures.timerNoLabel)
        assertEquals(1, phone.started.size)
    }

    @Test fun `an action that waits past its time is expired when its button is tapped`() {
        visible = false
        send(ActionFixtures.timer)
        val a = notifier.asked.single()
        clock = (ActionFixtures.EXPIRES + 500) * 1000
        assertNull(engine.approve(a.inboxId, a.raw))
        assertTrue(phone.started.isEmpty())
        assertEquals(ActionStatus.Expired, status())
    }

    @Test fun `waiting entries run out by themselves`() {
        visible = false
        send(ActionFixtures.timer)
        assertEquals(ActionStatus.Pending, status())
        clock = (ActionFixtures.EXPIRES + 500) * 1000
        engine.sweepExpired()
        assertEquals(ActionStatus.Expired, status())
        assertTrue(entry().read)
    }

    @Test fun `the same action id twice runs once and makes one inbox entry`() {
        send(ActionFixtures.timer)
        send(ActionFixtures.timer) // another ntfy message, same action id
        assertEquals(1, phone.started.size)
        assertEquals(1, inbox.items.value.size)
    }

    @Test fun `an id that was received is not accepted again after a restart of the engine`() {
        send(ActionFixtures.torchOn)
        val again = ActionEngine({ true }, { true }, ledger, inbox, notifier, phone, { true }, { clock }) // new engine, same ledger
        again.handle(ActionFixtures.message("later", ActionFixtures.torchOn))
        assertEquals(listOf(true), phone.torch)
    }

    // ---- broken and failing ----

    @Test fun `a broken message is noted as ungueltig and never crashes`() {
        for (raw in listOf("", "{kaputt", "[]", ActionFixtures.timer.replace("\"v\": 1", "\"v\": 2"), ActionFixtures.make("dial", """{"number": "abc"}"""))) send(raw)
        assertEquals(5, inbox.items.value.size)
        assertTrue(inbox.items.value.all { it.status == ActionStatus.Invalid.code && it.read })
        assertTrue(phone.started.isEmpty())
        assertTrue("no content of the message in the entry", inbox.items.value.none { it.message.contains("abc") || it.message.contains("kaputt") })
    }

    @Test fun `when no app can take it the action failed and the inbox says why`() {
        phone.canStart = false
        send(ActionFixtures.timer)
        assertEquals(ActionStatus.Failed, status())
        assertTrue(entry().message.contains("Keine Uhr-App"))
        assertFalse("a failure stays unread", entry().read)
    }

    @Test fun `an exception from the phone is a failure not a crash`() {
        phone.boom = true
        send(ActionFixtures.timer)
        send(ActionFixtures.torchOn)
        assertTrue(inbox.items.value.all { it.status == ActionStatus.Failed.code })
    }

    @Test fun `open_app names the app or says it is not found`() {
        send(ActionFixtures.openApp)
        assertEquals("com.spotify.music", phone.started.single().component?.packageName)
        phone.apps = emptyList()
        send(ActionFixtures.make("open_app", """{"app": "Nope"}""", id = "x2"))
        val failed = inbox.items.value.first { it.status == ActionStatus.Failed.code }
        assertTrue(failed.message, failed.message.contains("App „Nope“ nicht gefunden"))
    }

    @Test fun `dnd without access fails with a hint to the settings`() {
        phone.dndAccess = false
        val notices = collectNotices()
        send(ActionFixtures.dndOn60)
        engine.approve(engine.asks.value.single().inboxId)
        assertTrue(phone.dnd.isEmpty())
        assertEquals(ActionStatus.Failed, status())
        val last = notices.notices().last()
        assertTrue(last.openDndSettings)
    }

    @Test fun `dnd with access switches and passes the minutes`() {
        send(ActionFixtures.dndOn60)
        engine.approve(engine.asks.value.single().inboxId)
        assertEquals(listOf(true to 60), phone.dnd)
        send(ActionFixtures.dndOff)
        engine.approve(engine.asks.value.single().inboxId)
        assertEquals(listOf(true to 60, false to null), phone.dnd)
    }

    @Test fun `sign out forgets the questions and the ids`() {
        send(ActionFixtures.dial)
        engine.clear()
        assertTrue(engine.asks.value.isEmpty())
        assertTrue(ledger.receive("94d92853-cd05-46e3-909c-c9163f405a34"))
    }

    // ---- helpers ----

    private class Collected(val list: MutableList<ActionNotice>) {
        fun notices() = list.toList()
        operator fun invoke() = list.map { it.text }
    }

    private fun collectNotices(): Collected {
        val list = java.util.Collections.synchronizedList(mutableListOf<ActionNotice>())
        // SharedFlow without replay: collect from now on, started eagerly on this thread.
        kotlinx.coroutines.GlobalScope.launch(Dispatchers.Unconfined, CoroutineStart.UNDISPATCHED) { engine.notices.collect { list += it } }
        return Collected(list)
    }
}

package app.kiro.push

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.Executor

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PushStateAndInboxTest {
    @get:Rule val tmp = TemporaryFolder()

    private val prefsName = "push-test"
    private fun prefs() = ApplicationProvider.getApplicationContext<Context>().getSharedPreferences(prefsName, Context.MODE_PRIVATE)
    private fun m(id: String, time: Long = 1_796_454_285L, title: String? = null, text: String = "t", prio: Int = 3) = NtfyMessage(id, time, title, text, prio)

    // ---- since cursor and duplicates ----

    @Test fun `cursor is empty at first, then the first server time, then the last message id`() {
        val s = PrefsPushState(prefs())
        assertNull(s.cursor())
        s.noteConnected(1796454285)
        assertEquals("1796454285", s.cursor())
        s.noteConnected(1796999999) // a later open does not move it
        assertEquals("1796454285", s.cursor())
        s.markSeen(m("abc"), 5)
        assertEquals("abc", s.cursor())
        s.noteConnected(1797000000)
        assertEquals("abc", s.cursor())
    }

    @Test fun `cursor and seen ids survive a restart`() {
        val a = PrefsPushState(prefs())
        a.markSeen(m("one"), 1_000)
        a.markSeen(m("two"), 2_000)
        val b = PrefsPushState(prefs()) // new process: new object on the same file
        assertEquals("two", b.cursor())
        assertTrue(b.hasSeen("one"))
        assertTrue(b.hasSeen("two"))
        assertFalse(b.hasSeen("three"))
        assertEquals(2_000L, b.lastMessageAtMs())
    }

    @Test fun `the seen list is capped`() {
        val s = PrefsPushState(prefs())
        for (i in 1..(MemoryPushState.SEEN_LIMIT + 50)) s.markSeen(m("id$i"), 1)
        assertFalse(s.hasSeen("id1"))
        assertTrue(s.hasSeen("id${MemoryPushState.SEEN_LIMIT + 50}"))
        assertTrue(PrefsPushState(prefs()).hasSeen("id${MemoryPushState.SEEN_LIMIT + 50}"))
    }

    @Test fun `nothing seen yet means no last message time`() {
        assertNull(PrefsPushState(prefs()).lastMessageAtMs())
    }

    // ---- processor ----

    private class RecordingNotifier : PushNotifier {
        val shown = mutableListOf<InboxItem>()
        override fun message(item: InboxItem) { shown += item }
        override fun turnDone(profile: String, firstLine: String?) = Unit
        override fun needsYou(profile: String) = Unit
    }

    @Test fun `a message is stored, announced once and its id is remembered`() {
        val state = MemoryPushState()
        val inbox = syncInbox()
        val n = RecordingNotifier()
        val p = PushProcessor(state, inbox, n)
        p.handle(m("a", title = "Morgenbrief", text = "**Guten Morgen**"))
        p.handle(m("a", title = "Morgenbrief", text = "**Guten Morgen**")) // replay
        assertEquals(1, n.shown.size)
        assertEquals("Morgenbrief", n.shown.single().title)
        assertEquals(1, inbox.items.value.size)
        assertEquals("a", state.cursor())
    }

    @Test fun `a message without title is titled Kiro`() {
        val inbox = syncInbox()
        val n = RecordingNotifier()
        PushProcessor(MemoryPushState(), inbox, n).handle(m("a"))
        assertEquals("Kiro", inbox.items.value.single().title)
        assertEquals("Kiro", n.shown.single().title)
    }

    // ---- inbox ----

    private fun syncInbox(storage: InboxStorage = InboxStorage { }, clock: () -> Long = { 1_796_454_285_000L }, max: Int = Inbox.MAX_ITEMS) =
        Inbox(storage, clock, Executor { it.run() }, maxItems = max).also { it.load(emptyList()) }

    @Test fun `newest first, unread counted, read and delete and mark all`() {
        val inbox = syncInbox()
        inbox.add(m("old", time = 1_796_454_000))
        inbox.add(m("new", time = 1_796_454_200))
        inbox.add(m("mid", time = 1_796_454_100))
        assertEquals(listOf("new", "mid", "old"), inbox.items.value.map { it.id })
        assertEquals(3, inbox.unread.value)
        inbox.markRead("mid")
        assertEquals(2, inbox.unread.value)
        inbox.markRead("mid") // again: nothing changes
        assertEquals(2, inbox.unread.value)
        inbox.delete("new")
        assertEquals(listOf("mid", "old"), inbox.items.value.map { it.id })
        assertEquals(1, inbox.unread.value)
        inbox.markAllRead()
        assertEquals(0, inbox.unread.value)
        assertTrue(inbox.items.value.all { it.read })
    }

    @Test fun `only the newest 100 are kept`() {
        val inbox = syncInbox()
        for (i in 1..130) inbox.add(m("m$i", time = 1_796_000_000L + i))
        assertEquals(100, inbox.items.value.size)
        assertEquals("m130", inbox.items.value.first().id)
        assertEquals("m31", inbox.items.value.last().id)
    }

    @Test fun `messages older than 14 days are dropped`() {
        val now = 1_796_454_285_000L
        val day = 86_400L
        val inbox = syncInbox(clock = { now })
        inbox.add(m("fresh", time = now / 1000 - 13 * day))
        inbox.add(m("stale", time = now / 1000 - 15 * day))
        assertEquals(listOf("fresh"), inbox.items.value.map { it.id })
    }

    @Test fun `an id that is already there is not added twice`() {
        val inbox = syncInbox()
        assertTrue(inbox.add(m("x")))
        assertFalse(inbox.add(m("x")))
        assertEquals(1, inbox.items.value.size)
    }

    @Test fun `the inbox is written to the file and read back field by field`() {
        val f = File(tmp.newFolder(), "inbox.json")
        val a = syncInbox(FileInboxStorage(f))
        a.add(m("1", time = 1_796_454_200, title = "Größe & \"Zitat\"", text = "Zeile 1\nZeile 2 ✓", prio = 5))
        a.add(m("2", time = 1_796_454_100, text = "zweite"))
        a.markRead("2")
        assertTrue(f.exists())
        assertFalse("tmp file is renamed away", File(f.parentFile, "inbox.json.tmp").exists())

        val b = Inbox(FileInboxStorage(f), { 1_796_454_285_000L }, Executor { it.run() })
        b.load(FileInboxStorage(f).load())
        assertEquals(a.items.value, b.items.value)
        assertEquals("Größe & \"Zitat\"", b.items.value[0].title)
        assertEquals("Zeile 1\nZeile 2 ✓", b.items.value[0].message)
        assertEquals(5, b.items.value[0].priority)
        assertTrue(b.items.value[1].read)
        assertEquals(1, b.unread.value)
    }

    @Test fun `a damaged or missing file gives an empty inbox, never a crash`() {
        val f = File(tmp.newFolder(), "inbox.json")
        assertEquals(emptyList<InboxItem>(), FileInboxStorage(f).load())
        f.writeText("{ this is not json")
        assertEquals(emptyList<InboxItem>(), FileInboxStorage(f).load())
        f.writeText("""{"v":1,"items":[{"id":"ok","time":1796454200,"title":"t","message":"m","priority":3,"read":false},{"nope":1},"x"]}""")
        assertEquals(listOf("ok"), FileInboxStorage(f).load().map { it.id })
    }

    @Test fun `nothing is written before the file was loaded, messages in between are kept`() {
        val saved = mutableListOf<List<InboxItem>>()
        val inbox = Inbox(InboxStorage { saved += it }, { 1_796_454_285_000L }, Executor { it.run() })
        inbox.add(m("early", time = 1_796_454_200))
        assertTrue("the file must not be replaced before it was read", saved.isEmpty())
        inbox.load(listOf(InboxItem("stored", 1_796_454_100, "t", "m", 3, read = true)))
        assertEquals(listOf("early", "stored"), inbox.items.value.map { it.id })
        assertEquals(listOf("early", "stored"), saved.last().map { it.id })
    }

    @Test fun `changes reach the storage on the writer thread`() {
        val saved = mutableListOf<List<InboxItem>>()
        val inbox = syncInbox(InboxStorage { saved += it })
        inbox.add(m("a"))
        inbox.markRead("a")
        assertEquals(listOf(false, true), saved.takeLast(2).map { it.single().read })
    }
}

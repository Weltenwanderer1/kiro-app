package app.kiro.push

import app.kiro.actions.ActionFixtures
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Collections
import java.util.concurrent.TimeUnit

/** One stream, two topics: `kiro` goes to the inbox as text, `kiro-act` to the actions and nowhere else. */
class MultiTopicStreamTest {
    private val server = MockWebServer()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val actions = Collections.synchronizedList(mutableListOf<NtfyMessage>())

    @Before fun setUp() = server.start()

    @After fun tearDown() {
        scope.cancel()
        server.shutdown()
    }

    private fun lines(vararg l: String) = l.joinToString("\n", postfix = "\n")
    private fun open(topic: String = "kiro,kiro-act") = """{"id":"o","time":1796482000,"event":"open","topic":"$topic"}"""
    private fun report(id: String, text: String = "t-$id", topic: String = "kiro") = """{"id":"$id","time":1796482100,"event":"message","topic":"$topic","title":"Bericht","message":"$text"}"""
    private fun waitFor(ms: Long = 20_000, cond: () -> Boolean) = runBlocking { withTimeout(ms) { while (!cond()) delay(5) } }

    private fun inbox() = Inbox(InboxStorage { }, { 1_796_482_200_000L }, { it.run() }).also { it.load(emptyList()) }

    private class Notifier : PushNotifier {
        val shown = Collections.synchronizedList(mutableListOf<InboxItem>())
        override fun message(item: InboxItem) { shown += item }
        override fun turnDone(profile: String, firstLine: String?) = Unit
        override fun needsYou(profile: String) = Unit
    }

    private fun stream(state: PushState, processor: PushProcessor) = NtfyStream(
        client = OkHttpClient.Builder().readTimeout(10, TimeUnit.SECONDS).build(),
        urlFor = { cursor -> NtfyEndpoint.url("http://${server.hostName}:9120", server.port, cursor) },
        state = state, scope = scope, onMessage = processor::handle, backoff = PushBackoff(listOf(30, 30, 30)),
    )

    @Test fun `the parser tells the topic, and a missing one counts as the report topic`() {
        val act = NtfyParser.parse(ActionFixtures.ntfyLine("x1", ActionFixtures.mediaPause)) as NtfyLine.Message
        assertEquals("kiro-act", act.message.topic)
        assertEquals(ActionFixtures.mediaPause, act.message.message)
        assertEquals("kiro", (NtfyParser.parse(report("r1")) as NtfyLine.Message).message.topic)
        assertEquals("kiro", (NtfyParser.parse("""{"id":"z","event":"message","message":"m"}""") as NtfyLine.Message).message.topic)
    }

    @Test fun `the request asks for both topics in one stream`() {
        server.enqueue(MockResponse().setBody(lines(open())))
        val s = stream(MemoryPushState(), PushProcessor(MemoryPushState(), inbox(), Notifier(), actions = { actions += it }))
        s.start()
        val req = server.takeRequest(20, TimeUnit.SECONDS)!!
        s.stop()
        assertEquals("/kiro,kiro-act/json", req.requestUrl!!.encodedPath)
    }

    @Test fun `kiro goes to the inbox and kiro-act to the actions, never crossed`() {
        val state = MemoryPushState()
        val inbox = inbox()
        val n = Notifier()
        val processor = PushProcessor(state, inbox, n, actions = { actions += it })
        server.enqueue(MockResponse().setBody(lines(
            open(), report("r1"), ActionFixtures.ntfyLine("a1", ActionFixtures.torchOn), report("r2"), ActionFixtures.ntfyLine("a2", ActionFixtures.dial),
        )))
        val s = stream(state, processor)
        s.start()
        waitFor { actions.size >= 2 && inbox.items.value.size >= 2 }
        s.stop()
        assertEquals(listOf("a1", "a2"), actions.map { it.id })
        assertEquals(setOf("r1", "r2"), inbox.items.value.map { it.id }.toSet())
        assertEquals("only reports are announced as messages", listOf("r1", "r2"), n.shown.map { it.id }.sorted())
        assertTrue("no action text in the inbox", inbox.items.value.none { it.message.contains("\"type\"") })
    }

    @Test fun `an action that arrives on the report topic is only a report and never runs`() {
        val state = MemoryPushState()
        val inbox = inbox()
        val processor = PushProcessor(state, inbox, Notifier(), actions = { actions += it })
        server.enqueue(MockResponse().setBody(lines(open(), ActionFixtures.ntfyLine("evil", ActionFixtures.dial, topic = "kiro"))))
        val s = stream(state, processor)
        s.start()
        waitFor { inbox.items.value.isNotEmpty() }
        s.stop()
        assertTrue(actions.isEmpty())
        assertEquals("evil", inbox.items.value.single().id)
    }

    @Test fun `an action moves the cursor, so a reconnect continues after it`() {
        val state = MemoryPushState()
        val processor = PushProcessor(state, inbox(), Notifier(), actions = { actions += it })
        server.enqueue(MockResponse().setBody(lines(open(), report("r1"), ActionFixtures.ntfyLine("a1", ActionFixtures.torchOn))))
        server.enqueue(MockResponse().setBody(lines(open(), ActionFixtures.ntfyLine("a2", ActionFixtures.torchOff))))
        val s = stream(state, processor)
        s.start()
        waitFor { actions.size >= 2 }
        s.stop()
        assertNull(server.takeRequest(20, TimeUnit.SECONDS)!!.requestUrl!!.queryParameter("since"))
        assertEquals("a1", server.takeRequest(20, TimeUnit.SECONDS)!!.requestUrl!!.queryParameter("since"))
    }

    @Test fun `a replayed action message is handled once`() {
        val state = MemoryPushState()
        val processor = PushProcessor(state, inbox(), Notifier(), actions = { actions += it })
        val a = ActionFixtures.ntfyLine("a1", ActionFixtures.torchOn)
        server.enqueue(MockResponse().setBody(lines(open(), a, a)))
        server.enqueue(MockResponse().setBody(lines(open(), a, ActionFixtures.ntfyLine("a2", ActionFixtures.torchOff))))
        val s = stream(state, processor)
        s.start()
        waitFor { actions.size >= 2 }
        s.stop()
        assertEquals(listOf("a1", "a2"), actions.map { it.id })
    }

    @Test fun `a crash in the action handler neither ends the stream nor repeats the message`() {
        val state = MemoryPushState()
        val seen = Collections.synchronizedList(mutableListOf<String>())
        val processor = PushProcessor(state, inbox(), Notifier(), actions = { seen += it.id; error("boom") })
        server.enqueue(MockResponse().setBody(lines(open(), ActionFixtures.ntfyLine("a1", ActionFixtures.torchOn), ActionFixtures.ntfyLine("a2", ActionFixtures.torchOff))))
        val s = stream(state, processor)
        s.start()
        waitFor { seen.size >= 2 }
        s.stop()
        assertEquals(listOf("a1", "a2"), seen.toList())
        assertTrue(state.hasSeen("a1") && state.hasSeen("a2"))
    }

    @Test fun `broken lines between the topics are skipped`() {
        val state = MemoryPushState()
        val processor = PushProcessor(state, inbox(), Notifier(), actions = { actions += it })
        server.enqueue(MockResponse().setBody(lines(open(), "{kaputt", ActionFixtures.ntfyLine("a1", ActionFixtures.torchOn), """{"id":"p","event":"poll_request"}""", ActionFixtures.ntfyLine("a2", "{kaputt"))))
        val s = stream(state, processor)
        s.start()
        waitFor { actions.size >= 2 }
        s.stop()
        assertEquals(listOf("a1", "a2"), actions.map { it.id }) // the broken action text reaches the engine, which says "ungültig"
    }
}

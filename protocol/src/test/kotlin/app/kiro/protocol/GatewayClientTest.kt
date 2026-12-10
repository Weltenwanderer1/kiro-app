package app.kiro.protocol

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The reconnect state machine, driven with virtual time and a fake socket. */
@OptIn(ExperimentalCoroutinesApi::class)
class GatewayClientTest {

    private class FakeLink : GatewayLink {
        val chan = Channel<IncomingFrame.Event>(Channel.UNLIMITED)
        override val events: ReceiveChannel<IncomingFrame.Event> get() = chan
        override val closed = CompletableDeferred<Throwable?>()
        val calls = mutableListOf<String>()

        override suspend fun call(method: String, params: JsonObject, timeoutMs: Long): JsonElement {
            calls += method
            return JsonPrimitive("ok:$method")
        }

        override fun close() = drop(null)

        fun drop(reason: Throwable?) {
            closed.complete(reason)
            chan.close()
        }
    }

    /** Hands out scripted outcomes: a link, or an exception. */
    private class Script(vararg steps: Any) : LinkFactory {
        private val queue = ArrayDeque(steps.toList())
        var opens = 0
        val links = mutableListOf<FakeLink>()

        override suspend fun open(): GatewayLink {
            opens++
            return when (val s = queue.removeFirst()) {
                is Throwable -> throw s
                is FakeLink -> s.also { links += it }
                else -> error("bad script step")
            }
        }
    }

    private fun TestScope.client(factory: LinkFactory, stable: Long = 10_000) =
        GatewayClient(factory, backgroundScope, BackoffPolicy(), stable) { currentTime }

    @Test
    fun connectsAndExposesCalls() = runTest {
        val link = FakeLink()
        val c = client(Script(link))
        c.start()
        runCurrent()
        assertEquals(ConnectionState.Connected(1), c.state.value)
        assertEquals(JsonPrimitive("ok:x"), c.call("x", JsonObject(emptyMap())))
        assertEquals(listOf("x"), link.calls)
    }

    @Test
    fun callWithoutConnectionFailsFastInsteadOfHanging() = runTest {
        val c = client(Script(ConnectionLostException("down")))
        c.start()
        runCurrent()
        var failed = false
        try {
            c.call("x", JsonObject(emptyMap()))
        } catch (e: NotConnectedException) {
            failed = true
        }
        assertTrue(failed)
    }

    @Test
    fun socketLossReconnectsWithGrowingBackoff() = runTest {
        val l1 = FakeLink()
        val l2 = FakeLink()
        val script = Script(l1, ConnectionLostException("offline"), ConnectionLostException("offline"), l2)
        val c = client(script)
        c.start()
        runCurrent()
        assertEquals(ConnectionState.Connected(1), c.state.value)

        l1.drop(ConnectionLostException("wifi gone"))
        runCurrent()
        // attempt 1 after a stable-less connection: waits 1 s
        var st = c.state.value as ConnectionState.Waiting
        assertEquals(1_000L, st.retryInMs)
        assertEquals("wifi gone", st.reason.de())

        advanceTimeBy(1_001)
        runCurrent()
        st = c.state.value as ConnectionState.Waiting
        assertEquals(2, st.attempt)
        assertEquals(2_000L, st.retryInMs)

        advanceTimeBy(2_001)
        runCurrent()
        st = c.state.value as ConnectionState.Waiting
        assertEquals(4_000L, st.retryInMs)

        advanceTimeBy(4_001)
        runCurrent()
        assertEquals(ConnectionState.Connected(2), c.state.value)
        assertEquals(4, script.opens)
    }

    @Test
    fun backoffCapsAtThirtySeconds() {
        val b = BackoffPolicy()
        assertEquals(30_000L, b.delayFor(6))
        assertEquals(30_000L, b.delayFor(99))
        assertEquals(1_000L, b.delayFor(0))
    }

    @Test
    fun nudgeSkipsTheWaitAndRestartsTheLadder() = runTest {
        val l2 = FakeLink()
        val script = Script(ConnectionLostException("no route"), ConnectionLostException("no route"), l2)
        val c = client(script)
        c.start()
        runCurrent()
        advanceTimeBy(1_001) // second failure => now waiting 2 s
        runCurrent()
        assertEquals(2_000L, (c.state.value as ConnectionState.Waiting).retryInMs)
        c.nudge() // network came back
        runCurrent()
        assertEquals(ConnectionState.Connected(1), c.state.value)
        assertEquals(3, script.opens)
    }

    @Test
    fun authFailureStopsRetryingAndAsksForSignIn() = runTest {
        val script = Script(AuthException("Anmeldung abgelaufen"))
        val c = client(script)
        c.start()
        runCurrent()
        assertEquals(ConnectionState.AuthRequired(verbatim("Anmeldung abgelaufen")), c.state.value)
        advanceTimeBy(120_000)
        runCurrent()
        assertEquals(1, script.opens) // no hammering the login endpoint
    }

    @Test
    fun authLossOnAnEstablishedSocketAlsoStops() = runTest {
        val l1 = FakeLink()
        val script = Script(l1)
        val c = client(script)
        c.start()
        runCurrent()
        l1.drop(AuthException("Sitzung beendet"))
        runCurrent()
        assertTrue(c.state.value is ConnectionState.AuthRequired)
    }

    @Test
    fun aStableConnectionResetsTheLadder() = runTest {
        val l1 = FakeLink()
        val script = Script(ConnectionLostException("x"), l1, ConnectionLostException("x"), FakeLink())
        val c = client(script, stable = 10_000)
        c.start()
        runCurrent()
        advanceTimeBy(1_001) // attempt 2 connects
        runCurrent()
        assertEquals(ConnectionState.Connected(1), c.state.value)
        advanceTimeBy(20_000) // stays up well past the stability threshold
        l1.drop(ConnectionLostException("blip"))
        runCurrent()
        assertEquals(1_000L, (c.state.value as ConnectionState.Waiting).retryInMs)
    }

    @Test
    fun eventsFlowThroughAndSurviveAReconnect() = runTest {
        val l1 = FakeLink()
        val l2 = FakeLink()
        val c = client(Script(l1, l2))
        val seen = mutableListOf<String>()
        backgroundScope.launch { c.events.collect { seen += it.type } }
        c.start()
        runCurrent()
        l1.chan.trySend(ev("message.start"))
        runCurrent()
        l1.drop(ConnectionLostException("blip"))
        advanceTimeBy(1_001)
        runCurrent()
        l2.chan.trySend(ev("message.complete"))
        runCurrent()
        assertEquals(listOf("message.start", "message.complete"), seen)
    }

    @Test
    fun stopReturnsToIdleAndClosesTheSocket() = runTest {
        val l1 = FakeLink()
        val c = client(Script(l1))
        c.start()
        runCurrent()
        c.stop()
        assertEquals(ConnectionState.Idle, c.state.value)
        assertTrue(l1.closed.isCompleted)
    }

    private fun ev(type: String) = IncomingFrame.Event(type, "s", JsonObject(emptyMap()), 1, 1, null, null)
}

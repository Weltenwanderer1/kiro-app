package app.kiro.push

import app.kiro.protocol.ChatReducer
import app.kiro.protocol.ChatScreenState
import app.kiro.protocol.ChatState
import app.kiro.protocol.GatewayJson
import app.kiro.protocol.IncomingFrame
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** "Kiro ist fertig" / "braucht dich": exactly the rules of docs/SPEC-0.3.md item 4. */
class TurnTrackerTest {
    private val done = mutableListOf<Pair<String, String?>>()
    private val dones = mutableListOf<TurnDone>()
    private val needs = mutableListOf<String>()
    private var now = 0L
    private var enabled = true

    private fun tracker(maxHoldMs: Long = 30 * 60_000L) =
        TurnTracker({ p, d -> done += p to d.firstLine; dones += d }, { needs += it }, clock = { now }, maxHoldMs = maxHoldMs, armingEnabled = { enabled })

    private fun busy(profile: String = "default", prompts: Set<String> = emptySet()) = TurnSnapshot(profile, true, prompts)
    private fun idle(profile: String = "default", reply: String? = null, session: String? = null) = TurnSnapshot(profile, false, emptySet(), reply, session)

    @Test fun `background plus end of turn gives exactly one notification`() {
        val t = tracker()
        t.update(listOf(busy()))
        t.setForeground(false)
        assertTrue(t.holding.value)
        t.update(listOf(busy())) // more streaming: nothing
        t.update(listOf(idle(reply = "Fertig, die Datei liegt im Ordner.\nMehr Text.")))
        t.update(listOf(idle(reply = "Fertig, die Datei liegt im Ordner.\nMehr Text."))) // same state again
        assertEquals(listOf("default" to "Fertig, die Datei liegt im Ordner."), done)
        assertFalse(t.holding.value)
    }

    @Test fun `a turn that ends while the app is in front says nothing`() {
        val t = tracker()
        t.update(listOf(busy()))
        t.update(listOf(idle(reply = "Antwort")))
        assertTrue(done.isEmpty())
        assertFalse(t.holding.value)
    }

    @Test fun `a producer result stays quiet while its actual question still asks for attention`() {
        val t = tracker()
        t.update(listOf(busy().copy(noticeTurn = true)))
        t.setForeground(false)
        t.update(listOf(busy(prompts = setOf("question")).copy(noticeTurn = true)))
        t.update(listOf(idle(reply = "Internal result").copy(noticeTurn = true)))
        assertEquals(listOf("default"), needs)
        assertTrue(done.isEmpty())
        assertFalse(t.holding.value)
    }

    @Test fun `a notice does not steal the watched user reply`() {
        val t = tracker()
        t.setForeground(false)
        t.watch("default")
        t.update(listOf(busy().copy(noticeTurn = true)))
        t.update(listOf(idle(reply = "Internal result").copy(noticeTurn = true)))
        assertTrue(done.isEmpty())
        assertTrue(t.holding.value)
        t.update(listOf(busy()))
        t.update(listOf(idle(reply = "Actual reply")))
        assertEquals(listOf("default" to "Actual reply"), done)
        assertFalse(t.holding.value)
    }

    @Test fun `gateway cards cannot become done notifications through the chat state adapter`() {
        val t = tracker()
        var seq = 0L
        var chat = ChatState()
        fun feed(type: String, payload: String) {
            chat = ChatReducer.reduce(chat, IncomingFrame.Event(type, "local-1", GatewayJson.parseToJsonElement(payload) as JsonObject,
                ++seq, executionGeneration = 1, admissionId = null, replayEpoch = null))
            t.update(listOf(ChatScreenState(sessionId = "local-1", chat = chat).toTurnSnapshot("default")))
        }
        feed("message.start", """{"display_kind":"internal_notification","display_text":"Background work finished"}""")
        t.setForeground(false)
        feed("approval.request", """{"prompt_id":"approval-1","kind":"approval","command":"edit report"}""")
        feed("message.complete", """{"status":"complete","text":"Internal response"}""")
        feed("session.info", """{"running":false}""")
        assertEquals(listOf("default"), needs)
        assertTrue(done.isEmpty())
        assertFalse(t.holding.value)

        t.watch("default") // a reply sent from Android Auto while in the background
        feed("message.start", """{"user_text":"How did it go?"}""")
        feed("message.complete", """{"status":"complete","text":"Actual response"}""")
        feed("session.info", """{"running":false}""")
        assertEquals(listOf("default" to "Actual response"), done)
        assertEquals("local-1", dones.single().sessionId)
    }

    @Test fun `going to the background without a running turn does not hold anything`() {
        val t = tracker()
        t.update(listOf(idle()))
        t.setForeground(false)
        assertFalse(t.holding.value)
        t.update(listOf(busy())) // a turn that starts later is not ours to announce
        t.update(listOf(idle(reply = "x")))
        assertTrue(done.isEmpty())
    }

    @Test fun `coming back to the front disarms silently`() {
        val t = tracker()
        t.update(listOf(busy()))
        t.setForeground(false)
        t.setForeground(true)
        assertFalse(t.holding.value)
        t.update(listOf(idle(reply = "Antwort")))
        assertTrue(done.isEmpty())
        // and a second trip to the background is a fresh start
        t.update(listOf(busy()))
        t.setForeground(false)
        t.update(listOf(idle(reply = "Zweite")))
        assertEquals(listOf("default" to "Zweite"), done)
    }

    @Test fun `each contact is announced for itself`() {
        val t = tracker()
        t.update(listOf(busy("default"), busy("willie"), idle("batman")))
        t.setForeground(false)
        t.update(listOf(busy("default"), idle("willie", "Willie ist durch"), idle("batman")))
        assertEquals(listOf("willie" to "Willie ist durch"), done)
        assertTrue(t.holding.value)
        t.update(listOf(idle("default", "Kiro ist durch"), idle("willie", "Willie ist durch"), idle("batman")))
        assertEquals(listOf("willie", "default"), done.map { it.first })
        assertFalse(t.holding.value)
    }

    @Test fun `a question or approval while away says needs you once per prompt, the end still says done`() {
        val t = tracker()
        t.update(listOf(busy()))
        t.setForeground(false)
        t.update(listOf(busy(prompts = setOf("p:1"))))
        t.update(listOf(busy(prompts = setOf("p:1")))) // same prompt again
        assertEquals(listOf("default"), needs)
        t.update(listOf(busy(prompts = setOf("p:1", "p:2"))))
        assertEquals(listOf("default", "default"), needs)
        t.update(listOf(idle(reply = "Erledigt")))
        assertEquals(1, done.size)
    }

    @Test fun `a prompt that was already on screen when the user left is not announced`() {
        val t = tracker()
        t.update(listOf(busy(prompts = setOf("p:1"))))
        t.setForeground(false)
        t.update(listOf(busy(prompts = setOf("p:1"))))
        assertTrue(needs.isEmpty())
    }

    @Test fun `thirty minutes is the limit, then nothing is announced and the hold ends`() {
        val t = tracker()
        t.update(listOf(busy()))
        t.setForeground(false)
        now += 30 * 60_000L + 1
        t.update(listOf(busy()))
        assertFalse(t.holding.value)
        t.update(listOf(idle(reply = "zu spät")))
        assertTrue(done.isEmpty())
    }

    @Test fun `expire from the timer lets go without a notification`() {
        val t = tracker()
        t.update(listOf(busy()))
        t.setForeground(false)
        t.expire()
        assertFalse(t.holding.value)
        t.update(listOf(idle(reply = "x")))
        assertTrue(done.isEmpty())
    }

    @Test fun `a chat that disappears is not announced`() {
        val t = tracker()
        t.update(listOf(busy()))
        t.setForeground(false)
        t.update(emptyList())
        assertTrue(done.isEmpty())
        assertFalse(t.holding.value)
    }

    @Test fun `with push switched off nothing is armed`() {
        enabled = false
        val t = tracker()
        t.update(listOf(busy()))
        t.setForeground(false)
        assertFalse(t.holding.value)
        t.update(listOf(idle(reply = "x")))
        assertTrue(done.isEmpty())
    }

    @Test fun `a failing callback does not break the tracker`() {
        val t = TurnTracker({ _, _ -> error("boom") }, { }, clock = { now })
        t.update(listOf(busy()))
        t.setForeground(false)
        t.update(listOf(idle(reply = "x"))) // must not throw
        assertFalse(t.holding.value)
    }

    @Test fun `the whole reply and its session go to the callback, not only the first line`() {
        val t = tracker()
        t.update(listOf(busy()))
        t.setForeground(false)
        t.update(listOf(idle(reply = "Erste Zeile.\nZweite Zeile.", session = "local-7")))
        assertEquals(listOf(TurnDone("local-7", "Erste Zeile.", "Erste Zeile.\nZweite Zeile.")), dones)
    }

    // ---- watch: a turn that starts while the app is already away (the reply from Android Auto) ----

    @Test fun `watch announces a turn that starts only after the reply was sent`() {
        val t = tracker()
        t.setForeground(false)
        t.update(listOf(idle(reply = "Alte Antwort")))
        t.watch("default")
        assertTrue("holds the connection while it waits", t.holding.value)
        t.update(listOf(idle(reply = "Alte Antwort"))) // still idle: the old reply is no result
        assertTrue(done.isEmpty())
        t.update(listOf(busy()))
        assertTrue(done.isEmpty())
        t.update(listOf(idle(reply = "Neue Antwort", session = "local-1")))
        assertEquals(listOf("default" to "Neue Antwort"), done)
        assertFalse(t.holding.value)
    }

    @Test fun `watch also ends when the turn was so fast that running was never seen`() {
        val t = tracker()
        t.setForeground(false)
        t.update(listOf(idle(reply = "Alt")))
        t.watch("default")
        t.update(listOf(idle(reply = "Neu")))
        assertEquals(listOf("default" to "Neu"), done)
    }

    @Test fun `watch does nothing while the app is in front or push is off`() {
        val front = tracker()
        front.watch("default")
        assertFalse(front.holding.value)
        enabled = false
        val off = tracker()
        off.setForeground(false)
        off.watch("default")
        assertFalse(off.holding.value)
        off.update(listOf(busy())); off.update(listOf(idle(reply = "x")))
        assertTrue(done.isEmpty())
    }

    @Test fun `coming to the front ends a watch silently`() {
        val t = tracker()
        t.setForeground(false)
        t.update(listOf(idle(reply = "Alt")))
        t.watch("default")
        t.setForeground(true)
        assertFalse(t.holding.value)
        t.update(listOf(busy())); t.update(listOf(idle(reply = "Neu")))
        assertTrue(done.isEmpty())
    }

    @Test fun `unwatch after a failed send releases the hold and announces nothing`() {
        val t = tracker()
        t.setForeground(false)
        t.update(listOf(idle(reply = "Alt")))
        t.watch("default")
        t.unwatch("default")
        assertFalse(t.holding.value)
        t.update(listOf(busy())); t.update(listOf(idle(reply = "Neu")))
        assertTrue(done.isEmpty())
    }

    @Test fun `unwatch leaves a turn alone that is already running and armed`() {
        val t = tracker()
        t.update(listOf(busy()))
        t.setForeground(false)
        t.unwatch("default")
        assertTrue(t.holding.value)
        t.update(listOf(idle(reply = "Fertig")))
        assertEquals(1, done.size)
    }

    @Test fun `first line of a reply`() {
        assertEquals("Hallo Alex", TurnTracker.firstLine("\n\n  Hallo Alex  \nzweite"))
        assertEquals("Titel", TurnTracker.firstLine("# Titel\ntext"))
        assertEquals("fett und code", TurnTracker.firstLine("**fett** und `code`"))
        assertEquals("Punkt", TurnTracker.firstLine("- Punkt"))
        assertEquals("nach dem Block", TurnTracker.firstLine("```\n```\nnach dem Block"))
        assertNull(TurnTracker.firstLine(null))
        assertNull(TurnTracker.firstLine("   \n  "))
        assertNull(TurnTracker.firstLine("###"))
        val long = TurnTracker.firstLine("a".repeat(500))!!
        assertEquals(140, long.length)
        assertTrue(long.endsWith("…"))
    }
}

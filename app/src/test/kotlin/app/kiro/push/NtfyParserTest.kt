package app.kiro.push

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The wire format of the ntfy `/kiro/json` stream (as the live server sends it, see docs/SPEC-0.3.md). */
class NtfyParserTest {

    @Test fun `message from the live server`() {
        val line = """{"id":"wZgH7geLabFq","time":1796454285,"expires":1796627085,"event":"message","topic":"kiro","title":"Kiro-Push Test","message":"Testnachricht vom Server"}"""
        val m = (NtfyParser.parse(line) as NtfyLine.Message).message
        assertEquals("wZgH7geLabFq", m.id)
        assertEquals(1796454285L, m.time)
        assertEquals("Kiro-Push Test", m.title)
        assertEquals("Testnachricht vom Server", m.message)
        assertEquals(3, m.priority)
    }

    @Test fun `optional fields title priority tags click`() {
        val line = """{"id":"a1","time":10,"event":"message","topic":"kiro","message":"Hi","priority":5,"tags":["warning"],"click":"https://example.org"}"""
        val m = (NtfyParser.parse(line) as NtfyLine.Message).message
        assertNull(m.title)
        assertEquals(5, m.priority)
    }

    @Test fun `priority is clamped to 1 to 5`() {
        fun p(v: Int) = (NtfyParser.parse("""{"id":"x","event":"message","message":"m","priority":$v}""") as NtfyLine.Message).message.priority
        assertEquals(5, p(9))
        assertEquals(1, p(0))
        assertEquals(2, p(2))
    }

    @Test fun `open carries the server time and keepalive is told apart`() {
        assertEquals(NtfyLine.Open(1796454285L), NtfyParser.parse("""{"id":"o","time":1796454285,"event":"open","topic":"kiro"}"""))
        assertEquals(NtfyLine.Keepalive, NtfyParser.parse("""{"id":"k","time":1796454330,"event":"keepalive","topic":"kiro"}"""))
    }

    @Test fun `broken lines are ignored and never throw`() {
        for (bad in listOf("", "   ", "{", "not json", "[1,2]", "null", """{"event":"message"}""", """{"id":"","event":"message","message":"x"}""", """{"id":"z","event":"poll_request"}""", "\u0000\u0001")) {
            assertEquals("<$bad>", NtfyLine.Ignored, NtfyParser.parse(bad))
        }
    }

    @Test fun `a message without text is still a message and umlauts survive`() {
        val m = (NtfyParser.parse("""{"id":"u","time":1,"event":"message","title":"Größe","message":"Käse ✓"}""") as NtfyLine.Message).message
        assertEquals("Größe", m.title)
        assertEquals("Käse ✓", m.message)
        val empty = (NtfyParser.parse("""{"id":"e","time":1,"event":"message"}""") as NtfyLine.Message).message
        assertEquals("", empty.message)
    }

    @Test fun `a huge message is cut`() {
        val big = "x".repeat(50_000)
        val m = (NtfyParser.parse("""{"id":"b","time":1,"event":"message","message":"$big"}""") as NtfyLine.Message).message
        assertTrue(m.message.length < 10_000)
    }

    // ---- endpoint ----

    @Test fun `url uses the gateway host, the push port and the topic`() {
        val u = NtfyEndpoint.url("http://100.89.227.22:9120", 2586, null)!!
        assertEquals("http://100.89.227.22:2586/kiro,kiro-act/json", u.toString())
    }

    @Test fun `url carries since only when there is a cursor`() {
        assertEquals("http://100.89.227.22:2586/kiro,kiro-act/json?since=wZgH7geLabFq", NtfyEndpoint.url("http://100.89.227.22:9120", 2586, "wZgH7geLabFq").toString())
        assertEquals("http://100.89.227.22:2586/kiro,kiro-act/json?since=1796454285", NtfyEndpoint.url("http://100.89.227.22:9120", 2586, "1796454285").toString())
        assertFalse(NtfyEndpoint.url("http://100.89.227.22:9120", 2586, "").toString().contains("since"))
    }

    @Test fun `url keeps the scheme of the gateway and drops its path`() {
        assertEquals("https://kiro.example/kiro,kiro-act/json", NtfyEndpoint.url("https://kiro.example:443/app/sub?x=1", 443, null).toString())
        assertEquals("http://10.0.0.5:8080/kiro,kiro-act/json", NtfyEndpoint.url("http://10.0.0.5:9120/some/path", 8080, null).toString())
    }

    @Test fun `url is null for nonsense`() {
        assertNull(NtfyEndpoint.url("", 2586))
        assertNull(NtfyEndpoint.url("not a url", 2586))
        assertNull(NtfyEndpoint.url("http://100.89.227.22:9120", 0))
        assertNull(NtfyEndpoint.url("http://100.89.227.22:9120", 70000))
    }

    // ---- backoff ----

    @Test fun `backoff ladder 2 5 10 30 60 and then stays at 60`() {
        val b = PushBackoff()
        assertEquals(listOf(2_000L, 5_000L, 10_000L, 30_000L, 60_000L, 60_000L, 60_000L), (1..7).map { b.delayFor(it) })
        assertEquals(2_000L, b.delayFor(0))
    }
}

package app.kiro.heute

import app.kiro.dist.DistHttp
import app.kiro.push.InboxItem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.ZoneId

private fun fixture(name: String): String =
    HeuteParserTest::class.java.getResourceAsStream("/fixtures/real/$name")!!.bufferedReader().readText()

class HeuteParserTest {
    @Test fun `the real heute json (REAL fixture, curl 2026-12-06) is understood`() {
        val d = HeuteParser.parse(fixture("heute.json"))!!
        assertEquals("2026-12-06", d.datum)
        assertTrue(d.termineHeute.isEmpty())
        assertTrue(d.termineMorgen.isEmpty())
        assertTrue(d.aufgabenAktuell.isEmpty())
        assertEquals(3, d.aufgabenWarten.size)
        assertEquals(Aufgabe("", "GitHub Actions: 0-Dollar-Ausgabensperre und kürzere Artefakt-Aufbewah…"), d.aufgabenWarten[0])
        assertEquals(Aufgabe("41", "📱 Kiro App"), d.aufgabenWarten[1])
        assertEquals(listOf("Kalender nicht lesbar"), d.fehler)
        assertNotNull("the +01:00 timestamp is read", d.erstelltMs)
        assertFalse(d.isEmpty)
    }

    @Test fun `empty lists and empty object give an empty card, not a failure (synthetic)`() {
        val d = HeuteParser.parse("""{"version":1,"erstellt":"","datum":"","termine_heute":[],"termine_morgen":[],"aufgaben_aktuell":[],"aufgaben_warten":[],"fehler":[]}""")!!
        assertTrue(d.isEmpty)
        assertNull(d.erstelltMs)
        assertTrue(HeuteParser.parse("{}")!!.isEmpty)
    }

    @Test fun `appointments as the server script writes them (synthetic, keys from kiro-heute py)`() {
        val d = HeuteParser.parse(
            """{"version":1,"datum":"2026-12-06","termine_heute":[
                {"zeit":"09:00-10:30","titel":"Elternabend","kalender":"Familie","ort":"Schule"},
                {"zeit":"ganztägig","titel":"Geburtstag Oma"}],
               "termine_morgen":[{"zeit":"08:00","titel":"Zahnarzt"}]}""",
        )!!
        assertEquals(Termin("09:00-10:30", "Elternabend", "Familie", "Schule"), d.termineHeute[0])
        assertEquals(Termin("ganztägig", "Geburtstag Oma", null, null), d.termineHeute[1])
        assertEquals("Zahnarzt", d.termineMorgen.single().titel)
    }

    @Test fun `unknown fields and unknown future version fields are ignored (synthetic)`() {
        val d = HeuteParser.parse("""{"version":2,"neu":{"a":1},"fehler":["x"],"aufgaben_warten":[{"nr":"7","titel":"T","extra":true}],"wetter":"sonnig"}""")!!
        assertEquals(listOf("x"), d.fehler)
        assertEquals(Aufgabe("7", "T"), d.aufgabenWarten.single())
    }

    @Test fun `damaged entries are skipped, the rest stays (synthetic)`() {
        val d = HeuteParser.parse("""{"termine_heute":[1,"x",null,{"zeit":"1"},{"titel":"  "},{"zeit":"10:00","titel":"Gut"}],"aufgaben_warten":["x",{"nr":5,"titel":"Zahl als nr"},{"titel":""}],"fehler":[1,null,"",  "ok"]}""")!!
        assertEquals(listOf("Gut"), d.termineHeute.map { it.titel })
        assertEquals("a number as nr is read as its text, not dropped", listOf(Aufgabe("5", "Zahl als nr")), d.aufgabenWarten)
        assertEquals(listOf("ok"), d.fehler)
    }

    @Test fun `not an object, or a version that cannot be right, is nothing (synthetic)`() {
        for (bad in listOf("", "x", "[]", "null", "\"s\"", """{"version":0}""", """{"version":"abc"}""", """{"version":-3}""")) {
            assertNull("[$bad]", HeuteParser.parse(bad))
        }
    }

    @Test fun `lists and texts are capped (synthetic)`() {
        val many = (1..200).joinToString(",") { """{"nr":"$it","titel":"T$it"}""" }
        val d = HeuteParser.parse("""{"aufgaben_warten":[$many],"fehler":["${"y".repeat(5000)}"]}""")!!
        assertEquals(40, d.aufgabenWarten.size)
        assertEquals(200, d.fehler.single().length)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class HeutePlanTest {
    @Test fun `tomorrow only from 18 o clock`() {
        assertFalse(HeutePlan.showTomorrow(0))
        assertFalse(HeutePlan.showTomorrow(17))
        assertTrue(HeutePlan.showTomorrow(18))
        assertTrue(HeutePlan.showTomorrow(23))
    }

    @Test fun `stand is the time the server built it, in the phone's zone`() {
        val d = HeuteParser.parse("""{"erstellt":"2026-12-06T11:06:18+01:00"}""")!!
        assertEquals("Stand 11:06", HeutePlan.stand(d, 0L, ZoneId.of("Europe/Vienna")))
        assertEquals("Stand 10:06", HeutePlan.stand(d, null, ZoneId.of("UTC")))
    }

    @Test fun `stand falls back to when the phone fetched it`() {
        val d = HeuteParser.parse("""{"erstellt":"kaputt"}""")!!
        assertEquals("Stand 00:00", HeutePlan.stand(d, 0L, ZoneId.of("UTC")))
        assertNull(HeutePlan.stand(d, null))
    }

    @Test fun `an old file is recognised`() {
        val d = HeuteParser.parse("""{"datum":"2026-12-05"}""")!!
        assertTrue(HeutePlan.outdated(d, "2026-12-06"))
        assertFalse(HeutePlan.outdated(d, "2026-12-05"))
        assertFalse("no date, no verdict", HeutePlan.outdated(HeuteParser.parse("{}")!!, "2026-12-06"))
    }

    private fun m(id: String, title: String, time: Long, report: Boolean = true) =
        InboxItem(id, time, title, "text", 3, tags = if (report) listOf(InboxItem.REPORT_TAG) else emptyList())

    @Test fun `the newest morning brief of the local inbox`() {
        val items = listOf(
            m("1", "Morgenbrief 05.12.", 100),
            m("2", "Morgenbrief 06.12.", 200),
            m("3", "Abendbericht", 300),
            m("4", "Morgenbrief (Entwurf)", 400, report = false),
            m("5", "Morgenbrief fehlgeschlagen", 500),
        )
        assertEquals("2", HeutePlan.lastMorningBrief(items)?.id)
        assertNull(HeutePlan.lastMorningBrief(emptyList()))
        assertNull(HeutePlan.lastMorningBrief(listOf(m("9", "Abendbericht", 1))))
    }
}

// Robolectric: the failure texts of the transport (DistException) come from string resources, so the language layer must be set up.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class HeuteRepositoryTest {
    private class Store : HeuteStorage {
        var saved: Pair<Long, String>? = null
        var cleared = 0
        override fun save(fetchedAtMs: Long, raw: String) { saved = fetchedAtMs to raw }
        override fun load() = saved
        override fun clear() { saved = null; cleared++ }
    }

    private fun run(block: (CoroutineScope, MockWebServer) -> Unit) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val server = MockWebServer()
        try { server.start(); block(scope, server) } finally { scope.cancel(); runCatching { server.shutdown() } }
    }

    private fun repo(scope: CoroutineScope, server: MockWebServer, store: Store, now: () -> Long = { 5_000_000L }) =
        HeuteRepository(scope, { DistHttp(OkHttpClient(), Dispatchers.IO) }, { server.url("/") }, store, clock = now, io = Dispatchers.IO)

    private fun HeuteRepository.await(timeoutMs: Long = 20_000, cond: (HeuteState) -> Boolean): HeuteState {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) { if (cond(state.value)) return state.value; Thread.sleep(20) }
        error("never reached: ${state.value}")
    }

    @Test fun `fetch shows the data and keeps a copy`() = run { scope, server ->
        server.enqueue(MockResponse().setBody(fixture("heute.json")))
        val store = Store()
        val r = repo(scope, server, store)
        r.refresh()
        val s = r.await { it.data != null && !it.loading }
        assertFalse(s.offline)
        assertEquals(3, s.data!!.aufgabenWarten.size)
        assertEquals("/heute.json", server.takeRequest().path)
        assertEquals(5_000_000L, store.saved!!.first)
    }

    @Test fun `offline keeps the last copy and says so`() = run { scope, server ->
        server.enqueue(MockResponse().setBody(fixture("heute.json")))
        val r = repo(scope, server, Store())
        r.refresh(); r.await { it.data != null && !it.loading }
        server.enqueue(MockResponse().setResponseCode(500))
        r.refresh(force = true)
        val s = r.await { it.offline && !it.loading }
        assertNotNull("the copy from before is still shown", s.data)
        assertEquals(5_000_000L, s.fetchedAtMs)
    }

    @Test fun `a garbage answer does not replace a good copy`() = run { scope, server ->
        server.enqueue(MockResponse().setBody(fixture("heute.json")))
        val r = repo(scope, server, Store())
        r.refresh(); r.await { it.data != null && !it.loading }
        server.enqueue(MockResponse().setBody("<html>captive portal</html>"))
        r.refresh(force = true)
        val s = r.await { it.offline && !it.loading }
        assertEquals(3, s.data!!.aufgabenWarten.size)
    }

    @Test fun `the saved copy is shown at start, marked offline until the server answered`() = run { scope, server ->
        val store = Store().also { it.saved = 1_000L to fixture("heute.json") }
        val r = repo(scope, server, store)
        r.loadSaved()
        val s = r.await { it.data != null }
        assertTrue(s.offline)
        assertEquals(1_000L, s.fetchedAtMs)
    }

    @Test fun `opening twice within a minute asks once, pulling asks again`() = run { scope, server ->
        server.enqueue(MockResponse().setBody(fixture("heute.json")))
        server.enqueue(MockResponse().setBody(fixture("heute.json")))
        val r = repo(scope, server, Store())
        r.refresh(); r.await { it.data != null && !it.loading }
        r.refresh(); Thread.sleep(300)
        assertEquals(1, server.requestCount)
        r.refresh(force = true)
        val end = System.currentTimeMillis() + 5_000
        while (server.requestCount < 2 && System.currentTimeMillis() < end) Thread.sleep(20)
        assertEquals(2, server.requestCount)
    }

    @Test fun `sign-out removes memory and disk`() = run { scope, server ->
        server.enqueue(MockResponse().setBody(fixture("heute.json")))
        val store = Store()
        val r = repo(scope, server, store)
        r.refresh(); r.await { it.data != null && !it.loading }
        r.clear()
        assertNull(r.state.value.data)
        val end = System.currentTimeMillis() + 3_000
        while (store.saved != null && System.currentTimeMillis() < end) Thread.sleep(20)
        assertNull(store.saved)
    }

    @Test fun `no server answering never throws`() = run { scope, server ->
        server.shutdown()
        val r = repo(scope, server, Store())
        r.refresh()
        val s = r.await { it.offline && !it.loading }
        assertNull(s.data)
    }
}

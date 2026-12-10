package app.kiro.protocol

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * `/update` (0.9.11). Fixtures `spike/fixtures/rest/update_*.json`: check, active-work, status and receipt are live captures
 * (GET only, 10.12.); the refusal and the start answers are written from `actions.py` because the real POST starts a real
 * update with a gateway restart and is never sent to the real server. The flows run against a MockWebServer that speaks those
 * shapes; every request it sees is recorded, so "no POST" and "one POST" are asserted, not assumed.
 */
class HermesUpdateTest {
    private val restDir = File(System.getProperty("fixtures.dir") ?: error("fixtures.dir not set")).parentFile.resolve("rest")
    private fun fixture(name: String): String = File(restDir, "$name.json").readText()
    private fun obj(name: String) = GatewayJson.parseToJsonElement(fixture(name)) as JsonObject

    // ---- parsers ---------------------------------------------------------------------------------------------------------

    @Test
    fun theLiveCheckAnswerIsReadWithBehindMinusOneMeaningUnknownCount() {
        val c = HermesUpdateCheck.parse(obj("update_check"))
        assertEquals("git", c.installMethod)
        assertEquals(-1L, c.behind)
        assertTrue(c.updateAvailable)
        assertTrue(c.canApply)
        assertNull(c.message)
        assertEquals("1.0.0+394.gde69cdd.dirty", c.currentVersion)
        assertEquals("1.0.0", c.shownVersion)
    }

    @Test
    fun behindNullMeansTheCheckDidNotRun() {
        val c = HermesUpdateCheck.parse(GatewayJson.parseToJsonElement("""{"behind":null,"update_available":false,"can_apply":true,"message":"Couldn't reach the update source — try again later."}""") as JsonObject)
        assertNull(c.behind)
        assertNull(c.shownVersion)
    }

    @Test
    fun theLiveActiveWorkAnswerListsTheUnitsWithTheirSession() {
        val w = HermesActiveWork.parseAll(obj("update_active_work"))
        assertEquals(1, w.size)
        assertEquals("managed", w[0].kind)
        assertEquals("forge", w[0].profile)
        assertTrue(w[0].sessionId!!.startsWith("local-"))
        assertEquals("Kiro App 0.9.11: /update – Hermes aus der App aktualisieren", w[0].shown)
        // a unit without a title shows who it belongs to
        assertEquals("willie", HermesActiveWork("cron", null, "willie", null).shown)
    }

    @Test
    fun theLiveStatusAnswerOfAnIdleServerIsNotRunning() {
        val s = HermesUpdateStatus.parse(obj("update_status_idle"))
        assertFalse(s.running)
        assertNull(s.exitCode)
        assertFalse(s.waitingForIdle)
    }

    @Test
    fun theLiveReceiptGivesOutcomeVersionsAndTimes() {
        val r = HermesUpdateReceipt.parse(obj("update_receipt"))!!
        assertEquals("success", r.outcome)
        assertTrue(r.isFinal)
        assertEquals("0.23.6", r.preVersion)
        assertEquals("1.0.0", r.postVersion)
        assertEquals(Instant.parse("2026-12-09T02:05:25.604861Z").toEpochMilli(), r.startedAtMs)
        assertEquals(Instant.parse("2026-12-09T02:15:52.553212Z").toEpochMilli(), r.finishedAtMs)
        // a run that is still going says "running" and is not an outcome yet
        assertFalse(HermesUpdateReceipt.parse(GatewayJson.parseToJsonElement("""{"receipt":{"outcome":"running","started_at":"2026-12-10T08:00:00+00:00","finished_at":null}}""") as JsonObject)!!.isFinal)
        assertNull(HermesUpdateReceipt.parse(GatewayJson.parseToJsonElement("""{"receipt":null}""") as JsonObject))
    }

    @Test
    fun theRefusalIsHttp200WithOkFalseAndACode() {
        val s = HermesUpdateStart.parse(obj("update_refused_from_source"))
        s as HermesUpdateStart.Refused
        assertEquals("dashboard_update_managed_externally", s.error)
        assertTrue(s.message!!.startsWith("Hermes updates are managed outside"))
        assertEquals("", s.updateCommand)
    }

    @Test
    fun startedAndAlreadyRunningAreBothOkTrue() {
        assertEquals(HermesUpdateStart.Started("0123456789abcdef0123456789abcdef", false), HermesUpdateStart.parse(obj("update_started_from_source")))
        assertEquals(HermesUpdateStart.Started("0123456789abcdef0123456789abcdef", true), HermesUpdateStart.parse(obj("update_already_running_from_source")))
    }

    // ---- the flow against a MockWebServer -------------------------------------------------------------------------------

    private lateinit var server: MockWebServer
    private lateinit var scope: CoroutineScope
    private val seen = CopyOnWriteArrayList<String>()
    private val handlers = HashMap<String, () -> MockResponse>()
    private val lines = CopyOnWriteArrayList<Triple<String?, String, Boolean>>()
    private val sink = HermesUpdateSink { t, x, e -> lines += Triple(t, x.de(), e) }

    @Before
    fun setUp() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val key = "${request.method} ${request.path}"
                seen += key
                return handlers[key]?.invoke() ?: MockResponse().setResponseCode(404).setBody("""{"detail":"Not Found"}""")
            }
        }
        server.start()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    }

    @After
    fun tearDown() {
        scope.cancel()
        server.shutdown()
    }

    private fun json(body: String, code: Int = 200) = MockResponse().setResponseCode(code).setHeader("Content-Type", "application/json").setBody(body)
    private fun on(method: String, path: String, r: () -> MockResponse) { handlers["$method $path"] = r }
    private fun get(path: String, body: String, code: Int = 200) = on("GET", path) { json(body, code) }

    private val CHECK = "/api/hermes/update/check"
    private val WORK = "/api/hermes/update/active-work"
    private val STATUS = "/api/actions/hermes-update/status"
    private val RECEIPT = "/api/hermes/update/receipt"
    private val START = "/api/hermes/update"

    private fun tracker(pollMs: Long = 20, maxWatchMs: Long = 30_000, skewMs: Long = 60_000): HermesUpdateTracker {
        val http = GatewayHttp(server.url("/"), OkHttpClient())
        return HermesUpdateTracker(scope, HttpHermesUpdate(http), pollMs = pollMs, maxWatchMs = maxWatchMs, skewMs = skewMs)
    }

    /** Waits for the run to end (not for the state: a quick run goes Idle -> Checking -> Idle between two looks). */
    private fun awaitIdle(t: HermesUpdateTracker) = runBlocking { withTimeout(20_000) { t.current?.join() } }
    private fun awaitConfirm(t: HermesUpdateTracker): HermesUpdateUi.Confirm = runBlocking {
        withTimeout(20_000) { t.state.first { it is HermesUpdateUi.Confirm } as HermesUpdateUi.Confirm }
    }

    /** Runs `/update` until the tracker is idle again (nothing asks anything). */
    private fun runToEnd(t: HermesUpdateTracker, ownSession: String? = null, ownRunning: Boolean = false) {
        t.begin(sink, ownSession, ownRunning)
        awaitIdle(t)
    }

    private val updateAvailable = """{"install_method":"git","current_version":"1.0.0+394.gde69cdd.dirty","behind":-1,"update_available":true,"can_apply":true,"update_command":"hermes update","message":null,"commits":[]}"""
    private val idle = """{"name":"hermes-update","running":false,"exit_code":null,"pid":null,"lines":[]}"""
    private fun running(code: String = "null") = """{"name":"hermes-update","running":true,"exit_code":$code,"pid":42,"lines":["=== hermes-update started x ==="]}"""
    private fun receipt(outcome: String, startedAt: Instant, pre: String = "1.0.0", post: String = "1.0.1", actionId: String? = null) =
        """{"receipt":{"outcome":"$outcome","started_at":"$startedAt","finished_at":${if (outcome == "running") "null" else "\"${startedAt.plusSeconds(60)}\""},""" +
            """"action_id":${actionId?.let { "\"$it\"" } ?: "null"},"pre_update":{"version":"$pre"},"post_update":{"version":"$post"}},"summary":{}}"""
    private val POSTS get() = seen.filter { it.startsWith("POST") }

    @Test
    fun theMainFlowCheckConfirmStartDropReceiptSuccess() {
        get(CHECK, updateAvailable)
        get(WORK, fixture("update_active_work"))
        val statusCalls = AtomicInteger()
        on("GET", STATUS) {
            when (statusCalls.incrementAndGet()) {
                1 -> json(idle)                                  // /update begins: nothing running yet
                2, 3 -> json(running())                           // the update runs
                in 4..9 -> MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START) // the gateway restarts
                else -> json(idle)                                // back: the new dashboard knows no process
            }
        }
        on("POST", START) { json(fixture("update_started_from_source")) }
        on("GET", RECEIPT) { json(receipt("success", Instant.now().plusSeconds(1), pre = "0.23.6", post = "1.0.0", actionId = "0123456789abcdef0123456789abcdef")) }

        val t = tracker()
        t.begin(sink, ownSessionId = null, ownRunning = false)
        val ask = awaitConfirm(t)
        assertEquals("1.0.0", ask.version)
        assertEquals(1, ask.workCount)
        assertEquals(listOf("Kiro App 0.9.11: /update – Hermes aus der App aktualisieren"), ask.workTitles)
        assertTrue("nothing is started before the answer", POSTS.isEmpty())
        t.confirm()
        awaitIdle(t)

        assertEquals(listOf("POST $START"), POSTS)
        assertEquals(
            listOf("Update läuft … Hermes startet am Ende neu." to false, "Hermes aktualisiert: v0.23.6 → v1.0.0." to false),
            lines.map { it.second to it.third },
        )
        assertTrue("the drop is silent: no error line", lines.none { it.third })
        assertTrue("only the start is a POST", seen.filterNot { it.startsWith("POST") }.all { it.startsWith("GET ") })
    }

    @Test
    fun cancellingTheDialogSendsNothing() {
        get(CHECK, updateAvailable)
        get(WORK, """{"active_work":[],"count":0}""")
        get(STATUS, idle)
        on("POST", START) { json(fixture("update_started_from_source")) }
        val t = tracker()
        t.begin(sink, null, false)
        val ask = awaitConfirm(t)
        assertEquals(0, ask.workCount)
        t.cancel()
        awaitIdle(t)
        assertTrue(POSTS.isEmpty())
        assertTrue(lines.isEmpty())
    }

    @Test
    fun aCurrentHermesGetsNoDialogAndNoWorkRequest() {
        get(CHECK, """{"install_method":"git","current_version":"1.0.0+394.gde69cdd.dirty","behind":0,"update_available":false,"can_apply":true,"message":"You're on the latest version."}""")
        get(STATUS, idle)
        runToEnd(tracker())
        assertEquals(listOf("Hermes ist aktuell (Version 1.0.0)." to false), lines.map { it.second to it.third })
        assertTrue(seen.none { it.contains("active-work") } && POSTS.isEmpty())
    }

    @Test
    fun a404MeansTheServerOffersNoUpdateThroughTheApp() {
        get(STATUS, idle)
        get(CHECK, """{"detail":"Not Found"}""", 404)
        runToEnd(tracker())
        assertEquals(listOf("Dieser Server bietet kein Update über die App an." to true), lines.map { it.second to it.third })
        assertTrue(POSTS.isEmpty())
    }

    @Test
    fun a401And403AreTheSameAs404() {
        for (code in listOf(401, 403)) {
            lines.clear()
            get(STATUS, idle)
            get(CHECK, """{"error":"unauthenticated"}""", code)
            runToEnd(tracker())
            assertEquals("HTTP $code", "Dieser Server bietet kein Update über die App an.", lines.single().second)
        }
    }

    @Test
    fun aFailedCheckAndANetworkErrorSayTheCheckFailed() {
        get(STATUS, idle)
        get(CHECK, """{"behind":null,"update_available":false,"can_apply":true,"message":"Couldn't reach the update source — try again later."}""")
        runToEnd(tracker())
        assertEquals("Update-Prüfung fehlgeschlagen.", lines.single().second)

        lines.clear()
        get(CHECK, "boom", 500)
        runToEnd(tracker())
        assertEquals("Update-Prüfung fehlgeschlagen.", lines.single().second)

        lines.clear()
        on("GET", CHECK) { MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START) }
        runToEnd(tracker())
        assertEquals("Update-Prüfung fehlgeschlagen.", lines.single().second)
        assertTrue(POSTS.isEmpty())
    }

    @Test
    fun anUpdateThatCannotBeAppliedThroughTheAppSaysSoWithTheServersReason() {
        get(STATUS, idle)
        get(CHECK, """{"install_method":"docker","current_version":"1.0.0","behind":null,"update_available":false,"can_apply":false,"message":"Hermes is installed as a container image.\nPull a new image."}""")
        runToEnd(tracker())
        assertEquals("Update über die App nicht möglich. Hermes is installed as a container image. Pull a new image.", lines.single().second)

        lines.clear()
        get(CHECK, """{"install_method":"nix","current_version":"1.0.0","behind":5,"update_available":true,"can_apply":false,"message":null}""")
        runToEnd(tracker())
        assertEquals("Update über die App nicht möglich.", lines.single().second)
        assertTrue(lines.single().third && POSTS.isEmpty())
    }

    @Test
    fun theServersRefusalIsShownShortAndNothingIsFollowed() {
        get(CHECK, updateAvailable)
        get(WORK, """{"active_work":[],"count":0}""")
        get(STATUS, idle)
        on("POST", START) { json(fixture("update_refused_from_source")) }
        val t = tracker()
        t.begin(sink, null, false)
        awaitConfirm(t)
        t.confirm()
        awaitIdle(t)
        assertEquals(listOf("Update abgelehnt. Updates laufen auf diesem Server außerhalb von Hermes." to true), lines.map { it.second to it.third })
        assertEquals("status was asked once, before the dialog; nothing follows the refusal", 1, seen.count { it == "GET $STATUS" })
    }

    @Test
    fun aRefusalWithACommandNamesIt() {
        get(CHECK, updateAvailable)
        get(WORK, """{"active_work":[],"count":0}""")
        get(STATUS, idle)
        on("POST", START) { json("""{"ok":false,"pid":null,"name":"hermes-update","error":"apt_update_required","message":"Hermes is managed by Termux APT; run `pkg upgrade hermes-agent`.","update_command":"pkg upgrade hermes-agent"}""") }
        val t = tracker()
        t.begin(sink, null, false)
        awaitConfirm(t)
        t.confirm()
        awaitIdle(t)
        assertEquals("Update abgelehnt. Hermes ist hier als Paket oder Container installiert. Auf dem Server: pkg upgrade hermes-agent", lines.single().second)
    }

    @Test
    fun anotherUpdateHoldingTheLockEndsAsAlreadyRunning() {
        // POST is ok:true (the process was spawned), then `hermes update` prints "Another Hermes update is already running" and exits 2 without a receipt.
        get(CHECK, updateAvailable)
        get(WORK, """{"active_work":[],"count":0}""")
        val calls = AtomicInteger()
        on("GET", STATUS) { if (calls.incrementAndGet() == 1) json(idle) else json("""{"name":"hermes-update","running":false,"exit_code":2,"pid":42,"lines":["✗ Another Hermes update is already running (started 1m 3s ago)."]}""") }
        on("POST", START) { json(fixture("update_started_from_source")) }
        get(RECEIPT, receipt("success", Instant.now().minusSeconds(86_400))) // yesterday's update: not this run's
        val t = tracker()
        t.begin(sink, null, false)
        awaitConfirm(t)
        t.confirm()
        awaitIdle(t)
        assertEquals(listOf("Update läuft … Hermes startet am Ende neu." to false, "Es läuft schon ein Update." to true), lines.map { it.second to it.third })
    }

    @Test
    fun anOldReceiptNeverCountsAsThisRunsResult() {
        get(CHECK, updateAvailable)
        get(WORK, """{"active_work":[],"count":0}""")
        get(STATUS, idle)
        on("POST", START) { json(fixture("update_started_from_source").replace("0123456789abcdef0123456789abcdef", "ffffffffffffffffffffffffffffffff")) }
        get(RECEIPT, receipt("success", Instant.now().minusSeconds(86_400))) // success, but yesterday's
        val t = tracker(maxWatchMs = 400)
        t.begin(sink, null, false)
        awaitConfirm(t)
        t.confirm()
        awaitIdle(t)
        assertEquals("Update-Status unbekannt – später mit /update prüfen.", lines.last().second)
        assertTrue(lines.none { it.second.startsWith("Hermes aktualisiert") })
    }

    @Test
    fun aReceiptOfThisActionCountsEvenWhenTheClocksDisagree() {
        get(CHECK, updateAvailable)
        get(WORK, """{"active_work":[],"count":0}""")
        get(STATUS, idle)
        on("POST", START) { json(fixture("update_started_from_source")) }
        // the server's clock is an hour behind the phone's: only the action id ties the receipt to this run
        get(RECEIPT, receipt("success", Instant.now().minusSeconds(3_600), actionId = "0123456789abcdef0123456789abcdef"))
        val t = tracker()
        t.begin(sink, null, false)
        awaitConfirm(t)
        t.confirm()
        awaitIdle(t)
        assertEquals("Hermes aktualisiert: v1.0.0 → v1.0.1.", lines.last().second)
    }

    @Test
    fun aFailedOrPartialOutcomeIsNamed() {
        for (outcome in listOf("failed", "partial", "refused")) {
            lines.clear()
            get(CHECK, updateAvailable)
            get(WORK, """{"active_work":[],"count":0}""")
            get(STATUS, idle)
            on("POST", START) { json(fixture("update_started_from_source")) }
            get(RECEIPT, receipt(outcome, Instant.now().plusSeconds(1)))
            val t = tracker()
            t.begin(sink, null, false)
            awaitConfirm(t)
            t.confirm()
            awaitIdle(t)
            assertEquals("Update fehlgeschlagen ($outcome).", lines.last().second)
            assertTrue(lines.last().third)
        }
    }

    @Test
    fun aReceiptThatIsStillRunningIsWaitedFor() {
        get(CHECK, updateAvailable)
        get(WORK, """{"active_work":[],"count":0}""")
        get(STATUS, idle)
        on("POST", START) { json(fixture("update_started_from_source")) }
        val started = Instant.now().plusSeconds(1)
        val calls = AtomicInteger()
        on("GET", RECEIPT) { json(if (calls.incrementAndGet() < 4) receipt("running", started) else receipt("success", started)) }
        val t = tracker()
        t.begin(sink, null, false)
        awaitConfirm(t)
        t.confirm()
        awaitIdle(t)
        assertTrue(calls.get() >= 4)
        assertEquals("Hermes aktualisiert: v1.0.0 → v1.0.1.", lines.last().second)
    }

    @Test
    fun anUpdateThatRunsAlreadyIsFollowedWithoutADialog() {
        // started 90 s ago, finished 30 s ago: before /update was typed, but inside the clock skew
        get(RECEIPT, receipt("success", Instant.now().minusSeconds(90), pre = "1.0.0", post = "1.0.1"))
        // the process ends after two polls
        val calls = AtomicInteger()
        on("GET", STATUS) { if (calls.incrementAndGet() <= 2) json(running()) else json(idle) }
        val t = tracker()
        t.begin(sink, null, false)
        awaitIdle(t)
        assertEquals("Es läuft gerade ein Update.", lines.first().second)
        assertTrue("no check, no question, no start", seen.none { it.contains("update/check") || it.contains("active-work") } && POSTS.isEmpty())
        // its receipt finished 30 s ago, inside the 60 s skew: counted
        assertEquals("Hermes aktualisiert: v1.0.0 → v1.0.1.", lines.last().second)
    }

    @Test
    fun anAlreadyRunningStartAnswerIsFollowedToo() {
        get(CHECK, updateAvailable)
        get(WORK, """{"active_work":[],"count":0}""")
        get(STATUS, idle)
        on("POST", START) { json(fixture("update_already_running_from_source")) }
        get(RECEIPT, receipt("success", Instant.now().plusSeconds(1), actionId = "0123456789abcdef0123456789abcdef"))
        val t = tracker()
        t.begin(sink, null, false)
        awaitConfirm(t)
        t.confirm()
        awaitIdle(t)
        assertEquals(listOf("Es läuft gerade ein Update.", "Hermes aktualisiert: v1.0.0 → v1.0.1."), lines.map { it.second })
    }

    @Test
    fun theOwnChatCountsOnlyWhileItIsAnswering() {
        val work = """{"active_work":[
            {"kind":"managed","title":"Mein Gespräch","profile":"default","session_id":"s-own"},
            {"kind":"managed","title":"Anderes A","profile":"forge","session_id":"s-a"},
            {"kind":"cron","title":null,"profile":"willie","session_id":null},
            {"kind":"managed","title":"Anderes C","profile":"forge","session_id":"s-c"},
            {"kind":"managed","title":"Anderes D","profile":"forge","session_id":"s-d"}],"count":5}"""
        get(CHECK, updateAvailable)
        get(WORK, work)
        get(STATUS, idle)

        val idleOwn = tracker()
        idleOwn.begin(sink, "s-own", ownRunning = false)
        val a = awaitConfirm(idleOwn)
        assertEquals(4, a.workCount)
        assertEquals(listOf("Anderes A", "willie", "Anderes C"), a.workTitles) // at most three
        idleOwn.cancel()
        awaitIdle(idleOwn)

        val busyOwn = tracker()
        busyOwn.begin(sink, "s-own", ownRunning = true)
        val b = awaitConfirm(busyOwn)
        assertEquals(5, b.workCount)
        assertEquals("Mein Gespräch", b.workTitles.first())
        busyOwn.cancel()
        awaitIdle(busyOwn)
    }

    @Test
    fun aFailingWorkListStillAsksTheQuestion() {
        get(CHECK, updateAvailable)
        get(WORK, "boom", 500)
        get(STATUS, idle)
        val t = tracker()
        t.begin(sink, null, false)
        assertEquals(0, awaitConfirm(t).workCount)
        t.cancel()
        awaitIdle(t)
    }

    @Test
    fun aSecondCallWhileTheQuestionIsOpenIsIgnoredAndWhileFollowingItJustSays() {
        get(CHECK, updateAvailable)
        get(WORK, """{"active_work":[],"count":0}""")
        get(STATUS, idle)
        on("POST", START) { json(fixture("update_started_from_source")) }
        get(RECEIPT, """{"detail":"No update receipt found"}""", 404)
        val t = tracker(maxWatchMs = 2_000)
        t.begin(sink, null, false)
        awaitConfirm(t)
        t.begin(sink, null, false)
        assertTrue(lines.isEmpty())
        t.confirm()
        runBlocking { withTimeout(10_000) { t.state.first { it == HermesUpdateUi.Watching } } }
        val job = t.current
        t.begin(sink, null, false)
        assertEquals("Es läuft gerade ein Update.", lines.last().second)
        assertTrue("still the same run", job === t.current)
        assertEquals(1, POSTS.size)
        t.close()
        runBlocking { withTimeout(10_000) { job?.join() } }
    }

    @Test
    fun theStartIsTheOnlyPostAndTheBodyIsEmptyJson() = runBlocking {
        var body: String? = null
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                seen += "${request.method} ${request.path}"
                if (request.method == "POST") body = request.body.readUtf8()
                return json(fixture("update_started_from_source"))
            }
        }
        val r = HttpHermesUpdate(GatewayHttp(server.url("/"), OkHttpClient())).start()
        assertEquals("{}", body)
        assertNotNull(r)
        assertEquals(listOf("POST $START"), seen.toList())
    }
}

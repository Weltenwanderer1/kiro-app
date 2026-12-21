package app.kiro.protocol

import kotlinx.coroutines.CompletableDeferred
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
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 0.14 voice picker. Hermes' routes (`GET/PUT api/config`, `GET api/audio/elevenlabs/voices`) and Microsoft's public Edge list are
 * answered by a MockWebServer that records every request; nothing here talks to a real server. The "read only the `tts` block" and
 * "the PUT body is the minimal block" rules are asserted over what was recorded.
 */
class VoicePickerTest {
    private class Seen(val method: String, val path: String, val query: String?, val body: String)

    private lateinit var server: MockWebServer
    private val seen = CopyOnWriteArrayList<Seen>()
    private val routes = HashMap<String, (Seen) -> MockResponse>()
    private lateinit var scope: CoroutineScope

    @Before
    fun setUp() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.requestUrl!!.encodedPath.trimStart('/')
                val s = Seen(request.method!!, path, request.requestUrl!!.query, request.body.readUtf8())
                seen += s
                return routes["${s.method} ${s.path}"]?.invoke(s) ?: MockResponse().setResponseCode(404).setBody("""{"detail":"Not Found"}""")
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
    private fun obj(s: String) = GatewayJson.parseToJsonElement(s) as JsonObject
    private fun http() = GatewayHttp(server.url("/"), OkHttpClient())

    /** A config answer with a plain-text secret in another block: the app must neither need nor keep it. */
    private fun config(provider: String?, block: String) = """{"model":{"default":"x"},"auth":{"api_key":"sk-not-a-real-key"},"tts":{${provider?.let { "\"provider\":\"$it\"," } ?: ""}$block}}"""

    private val edgeFixture = """[
        {"Name":"Microsoft Server Speech Text to Speech Voice (de-AT, JonasNeural)","ShortName":"de-AT-JonasNeural","Gender":"Male","Locale":"de-AT","FriendlyName":"Microsoft Jonas Online (Natural) - German (Austria)"},
        {"Name":"x","ShortName":"de-AT-IngridNeural","Gender":"Female","Locale":"de-AT","FriendlyName":"Microsoft Ingrid Online (Natural) - German (Austria)"},
        {"Name":"x","ShortName":"de-DE-KatjaNeural","Gender":"Female","Locale":"de-DE","FriendlyName":"Microsoft Katja Online (Natural) - German (Germany)"},
        {"Name":"x","ShortName":"en-US-AvaNeural","Gender":"Female","Locale":"en-US","FriendlyName":"Microsoft Ava Online (Natural) - English (United States)"},
        {"Name":"x","ShortName":"es-ES-ElviraNeural","Gender":"Female","Locale":"es-ES","FriendlyName":"Microsoft Elvira Online (Natural) - Spanish (Spain)"},
        {"Name":"broken","Gender":"Female"},
        "not an object",
        {"Name":"x","ShortName":"bad voice\"; drop","Gender":"Male","Locale":"de-DE"}
    ]"""

    // ---- reading the tts block -------------------------------------------------------------------------------------------------

    @Test
    fun readsEdgeAndElevenLabsAndKeepsOtherProvidersReadOnly() {
        val edge = TtsConfig.parse(obj(config("edge", """"edge":{"voice":"de-AT-JonasNeural"}""")))
        assertEquals(TtsSetting("edge", "de-AT-JonasNeural"), edge)
        assertTrue(edge.editable)
        assertEquals("voice", edge.voiceKey)

        val eleven = TtsConfig.parse(obj(config("elevenlabs", """"elevenlabs":{"voice_id":"abc123XYZ","model_id":"m"}""")))
        assertEquals(TtsSetting("elevenlabs", "abc123XYZ"), eleven)
        assertEquals("voice_id", eleven.voiceKey)

        val openai = TtsConfig.parse(obj(config("openai", """"openai":{"voice":"alloy"}""")))
        assertEquals(TtsSetting("openai", "alloy"), openai)
        assertFalse(openai.editable)
        assertNull(openai.voiceKey)
    }

    @Test
    fun noTtsBlockMeansTheServersDefaultProviderWithoutAVoice() {
        assertEquals(TtsSetting("edge", ""), TtsConfig.parse(obj("""{"model":{"default":"x"}}""")))
        assertEquals(TtsSetting("edge", ""), TtsConfig.parse(obj("""{"tts":{"provider":""}}""")))
        assertEquals(TtsSetting("edge", ""), TtsConfig.parse(obj("""{"tts":{"provider":"edge","edge":{}}}""")))
    }

    @Test
    fun anUnknownLookingProviderNeverBecomesPartOfARequest() {
        val s = TtsConfig.parse(obj("""{"tts":{"provider":"Bad Provider!","other":{"voice":"leak"}}}"""))
        assertEquals("other", s.provider)
        assertEquals("", s.voice)
        assertFalse(s.editable)
        assertNull(TtsConfig.body("other", "de-AT-JonasNeural"))
        assertNull(TtsConfig.body("openai", "alloy"))
    }

    // ---- the one body --------------------------------------------------------------------------------------------------------

    @Test
    fun theBodyIsExactlyTheMinimalBlock() {
        assertEquals("""{"config":{"tts":{"edge":{"voice":"de-AT-JonasNeural"}}}}""", TtsConfig.body("edge", "de-AT-JonasNeural"))
        assertEquals("""{"config":{"tts":{"elevenlabs":{"voice_id":"abc123XYZ"}}}}""", TtsConfig.body("elevenlabs", "abc123XYZ"))
    }

    @Test
    fun aValueThatIsNotAPlainVoiceIdIsNeverSent() {
        for (bad in listOf("", " ", "a b", "x\"y", "x\ny", "-lead", "a/../b", "\${VAR}", "x".repeat(101))) {
            assertNull("'$bad'", TtsConfig.body("edge", bad))
        }
        assertNotNull(TtsConfig.body("edge", "de-DE-FlorianMultilingualNeural"))
    }

    // ---- the controller against the mock server -----------------------------------------------------------------------------

    private fun controller(
        gate: WriteGate = WriteGate.OPEN,
        active: () -> Boolean = { true },
        edge: EdgeVoiceSource = EdgeVoiceSource { EdgeVoices.parse(edgeFixture) },
        sampler: VoiceSampler? = null,
    ) = VoiceController(scope, HttpVoiceBackend(http()), edge, gate, active, sampler)

    private suspend fun VoiceController.until(what: String, test: (VoiceController.State) -> Boolean): VoiceController.State =
        try { withTimeout(5_000) { state.first(test) } } catch (e: Exception) { throw AssertionError("timed out: $what; state=${state.value}") }

    private fun serveConfig(profile: String, current: () -> String, provider: String = "edge", key: String = "voice") {
        routes["GET api/config"] = { s -> if (s.query == "profile=$profile") json(config(provider, """"$provider":{"$key":"${current()}"}""")) else json("{}", 404) }
    }

    @Test
    fun loadReadsTheTtsBlockOfEveryAgentByProfile() = runBlocking {
        routes["GET api/config"] = { s ->
            when (s.query) {
                "profile=default" -> json(config("edge", """"edge":{"voice":"de-AT-JonasNeural"}"""))
                "profile=forge" -> json(config("elevenlabs", """"elevenlabs":{"voice_id":"abc123XYZ"}"""))
                else -> json("{}", 404)
            }
        }
        val c = controller()
        c.load(listOf("default", "forge", "ghost"))
        val s = c.until("rows") { !it.loading }
        assertEquals(TtsSetting("edge", "de-AT-JonasNeural"), s.rows[0].tts)
        assertEquals(TtsSetting("elevenlabs", "abc123XYZ"), s.rows[1].tts)
        assertEquals(AdminProblem.Kind.NOT_OFFERED, s.rows[2].problem?.kind)
        assertTrue(seen.all { it.method == "GET" && it.path == "api/config" && it.body.isEmpty() })
    }

    @Test
    fun choosingAVoiceSendsOnlyTheMinimalBodyAndShowsTheReadBack() = runBlocking {
        var stored = "de-AT-JonasNeural"
        serveConfig("default", { stored })
        // The server's word wins: it stores something else than what was sent, and that is what the row must show.
        routes["PUT api/config"] = { s -> stored = "de-DE-KatjaNeural"; assertEquals("profile=default", s.query); json("""{"ok":true}""") }
        val c = controller()
        c.load(listOf("default"))
        c.until("loaded") { !it.loading && it.rows[0].tts != null }
        c.openPicker("default")
        val picker = c.until("list") { it.picker?.voices != null }.picker!!
        assertTrue(picker.voices!!.any { it.id == "de-DE-KatjaNeural" })
        seen.clear()
        c.pick("de-DE-KatjaNeural")
        val s = c.until("saved") { it.outcome is VoiceController.Outcome.Saved }
        assertNull(s.picker)
        assertEquals("de-DE-KatjaNeural", s.rows[0].tts?.voice)
        assertEquals(listOf("PUT", "GET"), seen.map { it.method })
        assertEquals("""{"config":{"tts":{"edge":{"voice":"de-DE-KatjaNeural"}}}}""", seen[0].body)
        assertEquals("api/config", seen[0].path)
        assertEquals("profile=default", seen[0].query)
        assertEquals("profile=default", seen[1].query)
    }

    @Test
    fun elevenLabsWritesVoiceIdFromTheServersList() = runBlocking {
        var stored = "abc123XYZ"
        serveConfig("default", { stored }, provider = "elevenlabs", key = "voice_id")
        routes["GET api/audio/elevenlabs/voices"] = { s ->
            assertEquals("profile=default", s.query)
            json("""{"available":true,"voices":[{"voice_id":"abc123XYZ","name":"Rachel","label":"Rachel (calm)"},{"voice_id":"zzz999","name":"Adam"},{"name":"no id"}]}""")
        }
        routes["PUT api/config"] = { s -> stored = "zzz999"; json("""{"ok":true}""") }
        val c = controller()
        c.load(listOf("default"))
        c.until("loaded") { it.rows[0].tts != null }
        c.openPicker("default")
        val picker = c.until("list") { it.picker?.voices != null }.picker!!
        assertEquals(listOf("Rachel (calm)", "Adam"), picker.voices!!.map { it.label })
        seen.clear()
        c.pick("zzz999")
        c.until("saved") { it.outcome is VoiceController.Outcome.Saved }
        assertEquals("""{"config":{"tts":{"elevenlabs":{"voice_id":"zzz999"}}}}""", seen[0].body)
    }

    @Test
    fun elevenLabsWithoutAKeyIsSaidAndOffersNoVoices() = runBlocking {
        serveConfig("default", { "abc123XYZ" }, provider = "elevenlabs", key = "voice_id")
        routes["GET api/audio/elevenlabs/voices"] = { json("""{"available":false,"voices":[]}""") }
        val c = controller()
        c.load(listOf("default"))
        c.until("loaded") { it.rows[0].tts != null }
        c.openPicker("default")
        val p = c.until("answer") { it.picker?.loading == false }.picker!!
        assertTrue(p.noKey)
        assertNull(p.voices)
    }

    @Test
    fun otherProvidersOnlyShowTheirVoice() = runBlocking {
        serveConfig("default", { "alloy" }, provider = "openai")
        val c = controller()
        c.load(listOf("default"))
        val s = c.until("loaded") { it.rows[0].tts != null }
        assertEquals(TtsSetting("openai", "alloy"), s.rows[0].tts)
        c.openPicker("default")
        assertNull(c.state.value.picker)
        c.pick("echo")
        assertTrue(seen.none { it.method == "PUT" })
    }

    @Test
    fun aLockedOrManagedConfigAnswers409AndNothingChanges() = runBlocking {
        serveConfig("default", { "de-AT-JonasNeural" })
        routes["PUT api/config"] = { json("""{"detail":"Config is managed"}""", 409) }
        val c = controller()
        c.load(listOf("default"))
        c.until("loaded") { it.rows[0].tts != null }
        c.openPicker("default")
        c.until("list") { it.picker?.voices != null }
        c.pick("de-DE-KatjaNeural")
        val s = c.until("outcome") { it.outcome != null && !it.working }
        assertTrue(s.outcome is VoiceController.Outcome.Managed)
        assertEquals("de-AT-JonasNeural", s.rows[0].tts?.voice)
        assertNotNull("the picker stays open", s.picker)
        assertEquals(1, seen.count { it.method == "PUT" })
        assertEquals(1, seen.count { it.method == "GET" && it.path == "api/config" }) // no read-back after a refusal
    }

    @Test
    fun otherFailuresAreGenericAndSignedOutIsSaid() = runBlocking {
        serveConfig("default", { "de-AT-JonasNeural" })
        routes["PUT api/config"] = { json("""{"detail":"boom"}""", 500) }
        val c = controller()
        c.load(listOf("default"))
        c.until("loaded") { it.rows[0].tts != null }
        c.openPicker("default")
        c.until("list") { it.picker?.voices != null }
        c.pick("de-DE-KatjaNeural")
        val failed = c.until("outcome") { it.outcome != null && !it.working }.outcome as VoiceController.Outcome.Failed
        assertEquals(AdminProblem.Kind.SERVER, failed.problem.kind)
        routes["PUT api/config"] = { json("""{"detail":"nope"}""", 401) }
        c.pick("de-AT-IngridNeural")
        val denied = c.until("outcome 2") { (it.outcome as? VoiceController.Outcome.Failed)?.problem?.kind == AdminProblem.Kind.NOT_OFFERED }
        assertEquals("de-AT-JonasNeural", denied.rows[0].tts?.voice)
    }

    @Test
    fun theWriteLockStopsTheRequest() = runBlocking {
        serveConfig("default", { "de-AT-JonasNeural" })
        val c = controller(gate = WriteGate { false })
        c.load(listOf("default"))
        c.until("loaded") { it.rows[0].tts != null }
        c.openPicker("default")
        c.until("list") { it.picker?.voices != null }
        c.pick("de-DE-KatjaNeural")
        c.until("locked") { it.outcome is VoiceController.Outcome.Locked }
        assertTrue(seen.none { it.method == "PUT" })
    }

    @Test
    fun aServerSwitchWhileTheLockWaitsSendsNothing() = runBlocking {
        serveConfig("default", { "de-AT-JonasNeural" })
        var active = true
        val gateOpened = CompletableDeferred<Unit>()
        val c = controller(gate = WriteGate { gateOpened.await(); true }, active = { active })
        c.load(listOf("default"))
        c.until("loaded") { it.rows[0].tts != null }
        c.openPicker("default")
        c.until("list") { it.picker?.voices != null }
        c.pick("de-DE-KatjaNeural")
        c.until("working") { it.working }
        active = false // the user switched server while the fingerprint prompt was up
        gateOpened.complete(Unit)
        val s = c.until("settled") { !it.working }
        assertNull(s.outcome)
        assertTrue(seen.none { it.method == "PUT" })
        assertEquals("de-AT-JonasNeural", s.rows[0].tts?.voice)
    }

    @Test
    fun onlyAVoiceOfTheListOrTheCurrentOneCanBeChosen() = runBlocking {
        serveConfig("default", { "de-DE-FlorianMultilingualNeural" })
        val c = controller()
        c.load(listOf("default"))
        c.until("loaded") { it.rows[0].tts != null }
        c.openPicker("default")
        c.until("list") { it.picker?.voices != null }
        c.pick("en-US-NotInTheListNeural")
        assertTrue(c.state.value.outcome is VoiceController.Outcome.Failed)
        c.pick("x\"; drop")
        assertTrue(seen.none { it.method == "PUT" })
        // The current voice is not in Microsoft's list but stays choosable: no write, the picker just closes.
        c.pick("de-DE-FlorianMultilingualNeural")
        val s = c.state.value
        assertNull(s.picker)
        assertEquals(false, (s.outcome as VoiceController.Outcome.Saved).changed)
        assertTrue(seen.none { it.method == "PUT" })
    }

    @Test
    fun theSampleIsPlayedForTheAgentOnceAtATime() = runBlocking {
        val played = CopyOnWriteArrayList<Pair<String, String>>()
        val release = CompletableDeferred<Boolean>()
        val c = controller(sampler = VoiceSampler { p, t -> played += p to t; release.await() })
        c.listen("forge", "Hello Alex")
        c.until("listening") { it.listening == "forge" }
        c.listen("default", "second tap") // ignored while one plays
        release.complete(true)
        val s = c.until("done") { it.listening == null }
        assertFalse(s.listenFailed)
        assertEquals(listOf("forge" to "Hello Alex"), played.toList())
        val failing = controller(sampler = VoiceSampler { _, _ -> false })
        failing.listen("forge", "x")
        assertTrue(failing.until("failed") { it.listenFailed }.listening == null)
    }

    // ---- Edge list ---------------------------------------------------------------------------------------------------------

    @Test
    fun edgeListIsParsedDefensively() {
        val list = EdgeVoices.parse(edgeFixture)
        assertEquals(listOf("de-AT-IngridNeural", "de-AT-JonasNeural", "de-DE-KatjaNeural", "en-US-AvaNeural", "es-ES-ElviraNeural"), list.map { it.id })
        val jonas = list.first { it.id == "de-AT-JonasNeural" }
        assertEquals("Jonas", jonas.label)
        assertEquals("de-AT", jonas.locale)
        assertEquals(VoiceChoice.Gender.MALE, jonas.gender)
        assertEquals("Florian Multilingual", EdgeVoices.plainName("de-DE-FlorianMultilingualNeural"))
        assertEquals("Katja", EdgeVoices.plainName("de-DE-KatjaNeural"))
        assertTrue(runCatching { EdgeVoices.parse("""{"not":"an array"}""") }.exceptionOrNull() is IOException)
        assertTrue(runCatching { EdgeVoices.parse("<html>") }.exceptionOrNull() is IOException)
    }

    @Test
    fun aDeeplyNestedAnswerIsAnIoExceptionNeverAStackOverflow() {
        // 1 MB of brackets is under MAX_BYTES; run on a small stack so an unguarded parser would overflow for sure.
        for (bomb in listOf("[".repeat(1_000_000), "{\"a\":".repeat(200_000), "[".repeat(EdgeVoices.MAX_DEPTH + 1) + "]".repeat(EdgeVoices.MAX_DEPTH + 1))) {
            var failure: Throwable? = null
            val t = Thread(null, { failure = runCatching { EdgeVoices.parse(bomb) }.exceptionOrNull() }, "bomb", 256 * 1024)
            t.start()
            t.join(10_000)
            assertFalse("parse must not hang", t.isAlive)
            assertTrue("was $failure", failure is IOException)
            assertEquals("voice list is not JSON", failure!!.message)
        }
        // Brackets inside a string are no nesting; ordinary depth still parses.
        val ok = EdgeVoices.parse("""[{"ShortName":"de-AT-JonasNeural","FriendlyName":"[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[","Locale":"de-AT","Gender":"Male"}]""")
        assertEquals(listOf("de-AT-JonasNeural"), ok.map { it.id })
    }

    @Test
    fun aHugeWhitespaceFriendlyNameIsReadInUnderASecond() {
        val evil = "Microsoft " + " ".repeat(2_000_000) + "x"
        val body = """[{"ShortName":"de-AT-JonasNeural","FriendlyName":"$evil","Locale":"de-AT","Gender":"Male"}]"""
        val start = System.nanoTime()
        val list = EdgeVoices.parse(body)
        val ms = (System.nanoTime() - start) / 1_000_000
        assertTrue("took $ms ms", ms < 1_000)
        assertEquals("Jonas", list.single().label) // no usable friendly name: the plain name stands in
        // The normal shapes still resolve.
        fun label(friendly: String) = EdgeVoices.parse("""[{"ShortName":"de-DE-KatjaNeural","FriendlyName":"$friendly"}]""").single().label
        assertEquals("Katja", label("Microsoft Katja Online (Natural) - German (Germany)"))
        assertEquals("Florian Multilingual", label("Microsoft Florian Multilingual Online (Natural) - German (Germany)"))
        assertEquals("Katja", label("Microsoft Online"))
        assertEquals("Katja", label("Microsoft Katja Onlinefoo"))
    }

    @Test
    fun theListIsNarrowedToTheAppLanguageUnlessAllLanguagesIsOn() {
        val list = EdgeVoices.parse(edgeFixture)
        assertEquals(listOf("de-AT-IngridNeural", "de-AT-JonasNeural", "de-DE-KatjaNeural"), EdgeVoices.shown(list, "", "de", allLanguages = false).map { it.id })
        assertEquals(5, EdgeVoices.shown(list, "", "de", allLanguages = true).size)
        assertEquals(listOf("es-ES-ElviraNeural"), EdgeVoices.shown(list, "", "es", allLanguages = false).map { it.id })
    }

    @Test
    fun theCurrentVoiceIsAlwaysShownFirstEvenWhenTheListLacksIt() {
        val list = EdgeVoices.parse(edgeFixture)
        val missing = EdgeVoices.shown(list, "de-DE-FlorianMultilingualNeural", "de", allLanguages = false)
        assertEquals("de-DE-FlorianMultilingualNeural", missing.first().id)
        assertEquals("Florian Multilingual", missing.first().label)
        assertEquals(4, missing.size)
        // A current voice of another language than the filter stays too, once.
        val other = EdgeVoices.shown(list, "en-US-AvaNeural", "de", allLanguages = false)
        assertEquals(listOf("en-US-AvaNeural"), other.filter { it.id == "en-US-AvaNeural" }.map { it.id })
        assertEquals("en-US-AvaNeural", other.first().id)
        assertEquals(1, EdgeVoices.shown(emptyList(), "de-AT-JonasNeural", "de", allLanguages = false).size)
    }

    @Test
    fun searchMatchesNameIdAndLocale() {
        val list = EdgeVoices.parse(edgeFixture)
        assertEquals(listOf("de-AT-JonasNeural"), list.filter { it.matches("jon") }.map { it.id })
        assertEquals(2, list.count { it.matches("de-AT") })
        assertEquals(5, list.count { it.matches("  ") })
    }

    private fun edgeList(now: () -> Long = System::currentTimeMillis, ttl: Long = EdgeVoiceList.DAY_MS) =
        EdgeVoiceList(OkHttpClient(), server.url("/voices/list"), ttl, now, requireHttps = false)

    @Test
    fun theEdgeListIsFetchedWithAPlainGetAndCachedForADay() = runBlocking {
        var calls = 0
        routes["GET voices/list"] = { calls++; json(edgeFixture) }
        var clock = 1_000L
        val list = edgeList({ clock })
        assertEquals(5, list.voices().size)
        assertEquals(5, list.voices().size)
        assertEquals(1, calls)
        clock += EdgeVoiceList.DAY_MS + 1
        list.voices()
        assertEquals(2, calls)
        assertTrue(seen.all { it.method == "GET" && it.body.isEmpty() })
    }

    @Test
    fun anEdgeFetchFailureIsAnErrorNotAFallbackList() = runBlocking {
        routes["GET voices/list"] = { MockResponse().setResponseCode(503) }
        val list = edgeList()
        assertTrue(runCatching { list.voices() }.exceptionOrNull() is IOException)
        routes["GET voices/list"] = { json("""[]""") }
        assertTrue("an empty list is no list", runCatching { list.voices() }.exceptionOrNull() is IOException)
        routes["GET voices/list"] = { MockResponse().setResponseCode(302).setHeader("Location", "http://127.0.0.1:1/") }
        assertTrue("redirects are not followed", runCatching { list.voices() }.exceptionOrNull() is IOException)
        assertEquals(3, seen.size)
    }

    @Test
    fun theEdgeListNeedsHttpsInTheApp() = runBlocking {
        val list = EdgeVoiceList(OkHttpClient(), server.url("/voices/list"))
        assertTrue(runCatching { list.voices() }.exceptionOrNull() is IOException)
        assertEquals(0, seen.size)
    }

    @Test
    fun anOversizedEdgeAnswerIsRefused() = runBlocking {
        routes["GET voices/list"] = { json("[" + "0,".repeat((EdgeVoices.MAX_BYTES / 2 + 10).toInt()) + "0]") }
        assertTrue(runCatching { edgeList().voices() }.exceptionOrNull() is IOException)
    }

    @Test
    fun theAppsEdgeClientHasATimeLimit() {
        assertEquals(15_000, EdgeVoiceList.newClient().callTimeoutMillis)
    }

    @Test
    fun aSlowEdgeAnswerRunsIntoTheTimeLimitAndTheNextTryStillWorks() = runBlocking {
        // A body dripped at 20 bytes/s against a 700 ms call limit: the same mechanism as the app's 15 s, just faster.
        routes["GET voices/list"] = { json(edgeFixture).throttleBody(20, 1, java.util.concurrent.TimeUnit.SECONDS) }
        val quick = OkHttpClient.Builder().callTimeout(700, java.util.concurrent.TimeUnit.MILLISECONDS).build()
        val list = EdgeVoiceList(quick, server.url("/voices/list"), requireHttps = false)
        val start = System.nanoTime()
        assertTrue(runCatching { list.voices() }.exceptionOrNull() is IOException)
        assertTrue("took ${(System.nanoTime() - start) / 1_000_000} ms", (System.nanoTime() - start) / 1_000_000 < 5_000)
        // The failure left no stuck lock and no cached answer.
        routes["GET voices/list"] = { json(edgeFixture) }
        assertEquals(5, list.voices().size)
    }

    @Test
    fun anEdgeAnswerOfTheWrongShapeIsAnIoExceptionFromTheList() = runBlocking {
        routes["GET voices/list"] = { json("[".repeat(500_000)) }
        assertTrue(runCatching { edgeList().voices() }.exceptionOrNull() is IOException)
    }

    @Test
    fun tappingTheCurrentVoiceIsUnchangedEvenWhenItsNameIsNotAPlainId() = runBlocking {
        val odd = "some voice with spaces"
        serveConfig("default", { odd })
        val c = controller()
        c.load(listOf("default"))
        c.until("loaded") { it.rows[0].tts != null }
        c.openPicker("default")
        c.until("list") { it.picker?.voices != null }
        c.pick(odd)
        val s = c.until("done") { it.outcome != null }
        val saved = s.outcome as VoiceController.Outcome.Saved
        assertFalse(saved.changed)
        assertTrue(seen.none { it.method == "PUT" })
    }

    @Test
    fun anEdgeFailureInThePickerKeepsTheCurrentVoiceAndOffersARetry() = runBlocking {
        serveConfig("default", { "de-AT-JonasNeural" })
        var fail = true
        val c = controller(edge = EdgeVoiceSource { if (fail) throw IOException("down") else EdgeVoices.parse(edgeFixture) })
        c.load(listOf("default"))
        c.until("loaded") { it.rows[0].tts != null }
        c.openPicker("default")
        val p = c.until("failed") { it.picker?.loading == false }.picker!!
        assertTrue(p.listUnreachable)
        assertNull("no built-in list stands in", p.voices)
        fail = false
        c.retryPicker()
        val ok = c.until("retry") { it.picker?.voices != null }.picker!!
        assertFalse(ok.listUnreachable)
        assertEquals(5, ok.voices!!.size)
    }
}

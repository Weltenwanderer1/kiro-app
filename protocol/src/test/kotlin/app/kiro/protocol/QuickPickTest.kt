package app.kiro.protocol

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/**
 * 0.13 quick picker: recent models from confirmed turns only, the server's recommendation (skips recents and frontier tiers, gives up
 * on empty / 404 / timeout), the "New" badge, and which providers the chat offers after the update ("Offer in chat").
 */
@OptIn(ExperimentalCoroutinesApi::class)
class QuickPickTest {
    private val claude = "claude-subscription-directsdk-experimental"
    private val sonnet = ModelOption(claude, "claude-sonnet-5-5[1m]")
    private val haiku = ModelOption(claude, "claude-haiku-5-5[1m]")
    private val opus = ModelOption(claude, "claude-opus-5-5[1m]")
    private val deepseek = ModelOption("mistral", "deepseek-v4-1-flash-1017")
    private val large = ModelOption("mistral", "mistral-large-4")
    private val small = ModelOption("mistral", "mistral-small-latest")

    /** What `model.options` gives now (every authenticated provider), narrowed like an existing owner's server: Claude and Mistral. */
    private fun catalog(): ModelCatalog {
        val all = AdminModels.catalog(Fixtures.resultOf("13_model", "model.options"))
        return ChatOffer(ChatOffer.Base.ALLOW_LIST).filter(all)
    }

    private fun sel(o: ModelOption) = ModelSelection(o.id, o.provider, null)

    // ---- recent models ------------------------------------------------------------------------------------------------------

    @Test
    fun recentsAreNewestFirstDeduplicatedCappedAtSixAndShowAtMostThreeOfferedOnes() = runBlocking {
        val store = MemoryQuickPickStore()
        val q = QuickPicker("default", store)
        val c = catalog()
        // Fresh install, no history: the agent's default is the first "Recent" entry.
        assertEquals(listOf(sonnet), q.recentEntries(c).map { it.option })

        for (o in listOf(sonnet, haiku, deepseek, large, small, opus, haiku)) q.recordTurn(sel(o), c)
        q.recordTurn(ModelSelection(deepseek.id, "custom:mistral", "low"), c) // the session reports the alias: same entry
        assertEquals(listOf(deepseek, haiku, opus, small, large, sonnet), q.recents())

        // A model the server no longer offers is skipped, the rest fills up to three.
        val without = c.copy(groups = c.groups.map { g -> if (g.slug == claude) g.copy(main = g.main.filterNot { it.id == haiku.id }) else g })
        assertEquals(listOf(deepseek, opus, small), q.recentEntries(without).map { it.option })
        assertTrue(q.recentEntries(without).all { it.role == QuickEntry.Role.RECENT })
        assertEquals("Mistral-API", q.recentEntries(without).first().providerTitle.de())

        // Only the model is known (no provider in the session's info): the catalogue names the provider.
        val other = QuickPicker("willie", store)
        other.recordTurn(ModelSelection(large.id, null, null), c)
        assertEquals(listOf(large), other.recents())
        assertEquals(listOf(deepseek, haiku, opus, small, large, sonnet), q.recents()) // another agent, another list
    }

    @Test
    fun aPickAloneRecordsNothingOnlyATurnThatRanDoesAndNeitherAFailedNorAReplayedOne() = runTest {
        val backend = TurnBackend()
        val events = MutableSharedFlow<IncomingFrame.Event>(extraBufferCapacity = 64)
        val store = MemoryQuickPickStore()
        val q = QuickPicker("default", store)
        lateinit var controller: ChatController
        controller = ChatController(
            "default", backend, backgroundScope, events, MutableStateFlow<ConnectionState>(ConnectionState.Connected(1)),
            onTurnDone = { s -> q.recordTurn(s, controller.catalog.value.catalog) },
        )
        controller.attach(); runCurrent()
        controller.open(null)

        controller.pickModel(deepseek) // a new chat: held until the first message
        assertEquals(deepseek.id, controller.state.value.pending?.model)
        assertEquals(emptyList<ModelOption>(), q.recents())

        controller.send("hello")
        runCurrent()
        // The pick went out as a session.mutate before the prompt, and nothing else was written (no default model).
        assertEquals(listOf("create", "mutate:model", "submit"), backend.log)
        assertEquals(emptyList<ModelOption>(), q.recents())

        events.emit(ev("message.complete", """{"text":"hi","status":"error"}""", seq = 2)); runCurrent()
        assertEquals("a failed turn does not count", emptyList<ModelOption>(), q.recents())
        events.emit(ev("message.complete", """{"text":"hi"}""", seq = 3)); runCurrent()
        assertEquals(listOf(deepseek), q.recents())
        events.emit(ev("message.complete", """{"text":"hi"}""", seq = 3)); runCurrent() // a replayed duplicate
        q.recordTurn(sel(sonnet), null)
        events.emit(ev("message.complete", """{"text":"hi"}""", seq = 3)); runCurrent()
        assertEquals(listOf(sonnet, deepseek), q.recents())
    }

    // ---- recommendation -----------------------------------------------------------------------------------------------------

    @Test
    fun newestSuggestionsDoNotChangeHistoryOrPromoteAFreeRecommendationToPaid() = runBlocking {
        val c = ModelCatalog.parse(GatewayJson.parseToJsonElement(
            """{"provider":"mistral","model":"nova-1","providers":[
            {"slug":"mistral","authenticated":true,"models":["nova-1","nova-2","ray-1","ray-2","beam-1:free","beam-2"]}]}""",
        ) as JsonObject)
        val q = QuickPicker("default", MemoryQuickPickStore(), recommend = { "ray-1" })
        q.recordTurn(ModelSelection("nova-1", "mistral", null), c)
        q.refresh(c)
        assertEquals("nova-2", q.state.value.recent.single().option.id)
        assertEquals("ray-2", q.state.value.recommended?.option?.id)
        assertEquals("nova-1", q.recents().single().id)
        assertEquals("nova-1", c.default?.id)

        val free = QuickPicker("default", MemoryQuickPickStore(), recommend = { "beam-1:free" })
        free.refresh(c)
        assertNull(free.state.value.recommended)
    }

    @Test
    fun recommendationSkipsRecentsAndFrontierTiersAndAsksProvidersInOrderOnceIn12Hours() = runBlocking {
        val store = MemoryQuickPickStore()
        var now = 1_000_000L
        val asked = mutableListOf<String>()
        val answers = mutableMapOf(claude to opus.id, "mistral" to deepseek.id)
        val q = QuickPicker("default", store, recommend = { p -> asked += p; answers[p] }, clock = { now })
        val c = catalog()
        q.recordTurn(sel(haiku), c)

        q.refresh(c)
        // Claude's answer is a frontier tier (the app's own safety net), so Mistral's DeepSeek is the fourth entry.
        assertEquals(listOf(claude, "mistral"), asked)
        assertEquals(listOf(haiku), q.state.value.recent.map { it.option })
        assertEquals(deepseek, q.state.value.recommended?.option)
        assertEquals(QuickEntry.Role.RECOMMENDED, q.state.value.recommended?.role)
        assertEquals("Mistral-API", q.state.value.recommended?.providerTitle.de())

        // Cached: no new request for 12 h. Once DeepSeek is a recent model it is not recommended again.
        q.recordTurn(sel(deepseek), c)
        q.refresh(c)
        assertEquals(listOf(claude, "mistral"), asked)
        assertNull(q.state.value.recommended)

        // After 12 h the server is asked again.
        answers[claude] = sonnet.id
        now += QuickPicker.CACHE_MS
        q.refresh(c)
        assertEquals(listOf(claude, "mistral", claude), asked)
        assertEquals(sonnet, q.state.value.recommended?.option)
    }

    @Test
    fun aRecommendationNotInTheOfferedCatalogueOrEmptyIsNoEntry() = runBlocking {
        val c = catalog()
        val q = QuickPicker("default", MemoryQuickPickStore(), recommend = { p -> if (p == claude) "" else "codestral-x" })
        q.refresh(c)
        assertNull(q.state.value.recommended)
        assertEquals(listOf(sonnet), q.state.value.recent.map { it.option })
        assertTrue(isFrontierTier("claude-opus-5-5[1m]") && isFrontierTier("anthropic/claude-fable-5") && isFrontierTier("claude-opus-4:thinking"))
        assertFalse(isFrontierTier("claude-sonnet-5-5[1m]") || isFrontierTier("qwopus3.6-27b-coder") || isFrontierTier("mistral-large-4"))
    }

    @Test
    fun theRouteIsAReadOnlyGetAnd404ErrorsAndTimeoutsGiveNoEntryWithoutBlocking() = runBlocking {
        val server = MockWebServer()
        val seen = CopyOnWriteArrayList<String>()
        var mode = "ok"
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                seen += "${request.method} ${request.requestUrl!!.encodedPath}?${request.requestUrl!!.query}"
                return when (mode) {
                    "ok" -> MockResponse().setHeader("Content-Type", "application/json").setBody("""{"provider":"mistral","model":"mistral-large-4","free_tier":null}""")
                    "404" -> MockResponse().setResponseCode(404).setBody("""{"detail":"Not Found"}""")
                    "500" -> MockResponse().setResponseCode(500).setBody("{}")
                    else -> MockResponse().setHeader("Content-Type", "application/json").setBody("""{"model":"mistral-large-4"}""").setHeadersDelay(3, TimeUnit.SECONDS)
                }
            }
        }
        server.start()
        try {
            val admin = HttpServerAdmin(GatewayHttp(server.url("/"), OkHttpClient()))
            assertEquals("mistral-large-4", admin.recommendedDefault("willie", "mistral"))
            assertEquals("GET /api/model/recommended-default?provider=mistral&profile=willie", seen.single())

            val c = catalog().copy(groups = catalog().groups.filter { it.slug == "mistral" })
            for (m in listOf("404", "500", "slow")) {
                mode = m
                val q = QuickPicker("default", MemoryQuickPickStore(), recommend = { p -> admin.recommendedDefault("default", p) }, timeoutMs = 500)
                val started = System.nanoTime()
                q.refresh(c)
                val ms = (System.nanoTime() - started) / 1_000_000
                assertNull("$m: no fourth entry", q.state.value.recommended)
                assertTrue("$m: took $ms ms", ms < 2_500)
            }
            assertTrue("only GETs", seen.all { it.startsWith("GET /api/model/recommended-default?") })
        } finally {
            server.shutdown()
        }
    }

    // ---- "New" badge ------------------------------------------------------------------------------------------------------

    @Test
    fun theFirstRecommendationIsTheBaselineAChangedOneIsNewUntilUsedOrFor14Days() = runBlocking {
        val store = MemoryQuickPickStore()
        var now = 5_000_000L
        val answers = mutableMapOf(claude to haiku.id, "mistral" to "")
        val q = QuickPicker("default", store, recommend = { p -> answers[p] }, clock = { now })
        val c = catalog()

        q.refresh(c)
        assertEquals(haiku, q.state.value.recommended?.option)
        assertFalse("baseline", q.state.value.recommended!!.isNew)

        // The server's curation changed: a model never recommended before here carries "New".
        answers[claude] = sonnet.id
        now += QuickPicker.CACHE_MS
        q.recordTurn(sel(haiku), c) // (the default would otherwise be the recent entry and hide Sonnet)
        q.refresh(c)
        assertEquals(sonnet, q.state.value.recommended?.option)
        assertTrue(q.state.value.recommended!!.isNew)
        q.refresh(c)
        assertTrue("still new on the next visit", q.state.value.recommended!!.isNew)

        // 14 days later it is no longer new.
        now += QuickPicker.NEW_MS
        q.refresh(c)
        assertEquals(sonnet, q.state.value.recommended?.option)
        assertFalse(q.state.value.recommended!!.isNew)

        // Another new one, used once: the badge is gone (and the model is a recent entry now).
        answers[claude] = ""
        answers["mistral"] = large.id
        now += QuickPicker.CACHE_MS
        q.refresh(c)
        assertTrue(q.state.value.recommended!!.isNew)
        q.recordTurn(sel(large), c)
        assertNull(store.read("quick_reco_new_default"))
    }

    // ---- which providers the chat offers ------------------------------------------------------------------------------------

    @Test
    fun chatRetainsTheFullServerCatalogSeparatelyWhenTheOfferChangesOrRefreshFails() = runTest {
        val wire = GatewayJson.parseToJsonElement("""{"provider":"mistral","model":"m","providers":[
            {"slug":"mistral","authenticated":true,"models":["m"]},
            {"slug":"other","authenticated":true,"models":["x","y"]},
            {"slug":"empty","authenticated":true,"models":[]},
            {"slug":"signed-out","authenticated":false,"models":["z"]}]}""") as JsonObject
        val full = AdminModels.catalog(wire, includeAuthenticatedEmpty = true)
        assertEquals(listOf("mistral", "other", "empty"), full.groups.map { it.slug })
        var fail = false
        val backend = TurnBackend {
            if (fail) throw NotConnectedException()
            full
        }
        var offer = ChatOffer(ChatOffer.Base.ALLOW_LIST)
        val controller = ChatController(
            "default", backend, backgroundScope, MutableSharedFlow(), MutableStateFlow(ConnectionState.Connected(1)),
            offer = { offer.filter(it) },
        )
        controller.loadCatalog()
        assertEquals(listOf("mistral"), controller.catalog.value.catalog?.groups?.map { it.slug })
        assertEquals(full, controller.catalog.value.fullCatalog)

        offer = ChatOffer.DEFAULT
        controller.reapplyOffer()
        assertEquals(listOf("mistral", "other"), controller.catalog.value.catalog?.groups?.map { it.slug })
        assertEquals(full, controller.catalog.value.fullCatalog)
        assertEquals(listOf("model.options"), backend.log)

        fail = true
        controller.loadCatalog(force = true)
        assertEquals(full, controller.catalog.value.fullCatalog)
        assertEquals(listOf("mistral", "other"), controller.catalog.value.catalog?.groups?.map { it.slug })
        assertTrue(controller.catalog.value.error != null)
        assertFalse(controller.catalog.value.loading)
    }

    @Test
    fun anExistingServerWithAnAllowListedProviderKeepsExactlyTheOldAllowList() {
        val all = AdminModels.catalog(Fixtures.resultOf("13_model", "model.options"))
        // The recording's server also has stale logins (Codex, Nous, OpenRouter, ...) that report authenticated:true.
        assertTrue(all.groups.size > 2)
        val store = MemoryQuickPickStore()
        ChatOffer.save(store, ChatOffer(ChatOffer.Base.PENDING))
        val offer = ChatOffer.settle(store, all)
        assertEquals(ChatOffer.Base.ALLOW_LIST, offer.base)
        assertEquals(listOf(claude, "mistral"), offer.filter(all).groups.map { it.slug })
        // Decided once: a later catalogue without Claude (a login that lapsed) does not open the door to the others.
        val noClaude = all.copy(groups = all.groups.filterNot { it.slug == claude })
        assertEquals(listOf("mistral"), ChatOffer.settle(store, noClaude).filter(noClaude).groups.map { it.slug })
    }

    @Test
    fun aServerWithoutAnyAllowListedProviderAndEveryNewServerOfferAllAuthenticatedProviders() {
        val all = AdminModels.catalog(Fixtures.resultOf("13_model", "model.options"))
        val foreign = all.copy(groups = all.groups.filterNot { it.slug in ModelCatalog.ALLOWED_PROVIDERS })
        val existing = MemoryQuickPickStore().also { ChatOffer.save(it, ChatOffer(ChatOffer.Base.PENDING)) }
        assertEquals(foreign.groups.map { it.slug }, ChatOffer.settle(existing, foreign).filter(foreign).groups.map { it.slug })
        assertEquals(ChatOffer.Base.ALL, ChatOffer.load(existing).base)

        val fresh = MemoryQuickPickStore() // nothing stored: a server added from 0.13 on
        assertEquals(all.groups.map { it.slug }, ChatOffer.settle(fresh, all).filter(all).groups.map { it.slug })
        assertEquals(listOf(claude, "mistral"), all.groups.take(2).map { it.slug }) // allow-listed providers stay on top

        // A switch turned off (and on again) survives a round trip through the store.
        val off = ChatOffer.DEFAULT.with("openrouter", false)
        ChatOffer.save(fresh, off)
        assertFalse(ChatOffer.load(fresh).allows("openrouter"))
        assertTrue(ChatOffer.load(fresh).with("openrouter", true).allows("openrouter"))
    }

    // ---- fakes --------------------------------------------------------------------------------------------------------------

    private fun ev(type: String, payload: String, seq: Long) =
        Frames.parse(
            """{"jsonrpc":"2.0","method":"event","params":{"type":"$type","session_id":"local-1","seq":$seq,"execution_generation":1,"replay_epoch":"e1","admission_id":"adm","payload":$payload}}""",
        ) as IncomingFrame.Event

    private class TurnBackend(private val options: () -> ModelCatalog = { ModelCatalog(null, null, emptyList()) }) : ChatBackend {
        val log = mutableListOf<String>()
        override suspend fun createSession(profile: String): SessionSnapshot {
            log += "create"
            return SessionSnapshot("local-1", "local-1", false, 1, 0, "e1", "sub1", emptyList(), emptyList(), 0, revision = 1,
                selection = ModelSelection("claude-sonnet-5-5[1m]", "claude-subscription-directsdk-experimental", "high"))
        }
        override suspend fun resumeSession(profile: String, sessionId: String) = createSession(profile)
        override suspend fun listSessions(profile: String, limit: Int) = emptyList<SessionRow>()
        override suspend fun transcript(profile: String, sessionId: String, limit: Int, cursor: String?) = TranscriptPage(emptyList(), null, true)
        override suspend fun detach(sessionId: String, subscriptionId: String) = Unit
        override suspend fun submit(profile: String, sessionId: String, text: String, submissionId: String, images: List<StagedImage>, voice: VoiceTurn?, queued: Boolean): Admission {
            log += "submit"; return Admission("adm", "started", 1)
        }
        override suspend fun interrupt(profile: String, sessionId: String, generation: Long) = Unit
        override suspend fun steer(profile: String, sessionId: String, generation: Long, text: String) = "queued"
        override suspend fun answerClarify(profile: String, sessionId: String, p: ChatItem.Prompt, answer: String) = Unit
        override suspend fun answerApproval(profile: String, sessionId: String, p: ChatItem.Prompt, choice: String) = Unit
        override suspend fun attachImage(profile: String, sessionId: String, base64: String, filename: String) = StagedImage(filename, "/x", "image/png")
        override suspend fun attachFile(profile: String, sessionId: String, dataUrl: String, name: String) = StagedFile(name, "/x", "@file:/x")
        override suspend fun eventsSince(profile: String, sessionId: String, lastSeq: Long, epoch: String?) = ReplayResult(emptyList(), false, false)
        override suspend fun modelOptions(profile: String): ModelCatalog {
            log += "model.options"
            return options()
        }
        override suspend fun mutate(profile: String, sessionId: String, operation: String, payload: JsonObject, revision: Long, generation: Long, requestId: String): MutateResult {
            log += "mutate:$operation"
            return MutateResult(revision + 1, generation, operation, payload.str("model"), payload.str("provider"), payload.str("effort"))
        }
    }
}

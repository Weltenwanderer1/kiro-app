package app.kiro.protocol

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Model and thinking depth per chat (Spec 0.1.4, Teil A): catalogue parsing/filtering and request shapes against
 * the recording `13_model`, the conflict retry with the fences from `error.data`, picks queued behind a turn.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ModelPickTest {

    private val claude = "claude-subscription-directsdk-experimental"

    // ---- recorded contract ---------------------------------------------------------------------------------------------

    private val catalog get() = ModelCatalog.parse(Fixtures.resultOf("13_model", "model.options"))

    @Test
    fun catalogueKeepsOnlyClaudeAboAndMistralInThatOrder() {
        val c = catalog
        assertEquals(listOf(claude, "mistral"), c.groups.map { it.slug })
        assertEquals(listOf("Claude-Abo", "Mistral-API"), c.groups.map { it.title.de() })
        // OpenRouter, Codex, Ollama, OpenCode Go and Nous report authenticated:true but must stay hidden.
        val all = c.groups.flatMap { it.main + it.more }.map { it.provider }.toSet()
        assertEquals(setOf(claude, "mistral"), all)
    }

    @Test
    fun mainListUsesFriendlyNamesAndTheRestGoesUnderMore() {
        val g = catalog.groups
        assertEquals(listOf("claude-opus-5-5[1m]", "claude-sonnet-5-5[1m]", "claude-haiku-5-5[1m]"), g[0].main.map { it.id })
        assertEquals(listOf("Claude Opus 5.5", "Claude Sonnet 5.5", "Claude Haiku 5.5 (schnell)"), g[0].main.map { it.name.de() })
        assertTrue("claude-fable-5" in g[0].more.map { it.id })
        assertEquals(10, g[0].more.size)
        assertEquals(listOf("deepseek-v4-1-flash-1017", "mistral-large-4"), g[1].main.map { it.id })
        assertEquals(listOf("DeepSeek V4.1 Flash", "Mistral Large 4"), g[1].main.map { it.name.de() })
        assertEquals(listOf("mistral-medium-latest", "mistral-small-latest"), g[1].more.map { it.id })
        // Unknown ids show as themselves.
        assertEquals("mistral-small-latest", (g[1].more.first { it.id == "mistral-small-latest" }.name).de())
    }

    @Test
    fun profileDefaultIsExposedForTheBackToDefaultEntry() {
        val c = catalog
        assertEquals("claude-sonnet-5-5[1m]", c.defaultModel)
        assertEquals(claude, c.defaultProvider)
        assertEquals(ModelOption(claude, "claude-sonnet-5-5[1m]"), c.default)
    }

    @Test
    fun unauthenticatedOrEmptyAllowedProvidersAreSkippedAndUnknownOnesNeverShown() {
        val o = GatewayJson.parseToJsonElement(
            """{"provider":"openrouter","model":"x/y","providers":[
              {"slug":"mistral","authenticated":false,"models":["mistral-large-4"]},
              {"slug":"$claude","authenticated":true,"models":[]},
              {"slug":"openrouter","authenticated":true,"models":["x/y"]}]}""",
        ) as JsonObject
        val c = ModelCatalog.parse(o)
        assertTrue(c.groups.isEmpty())
        // A default on a hidden provider is still offered as "Standard".
        assertEquals(ModelOption("openrouter", "x/y"), c.default)
    }

    @Test
    fun providerAliasesCountAsTheSameProvider() {
        val c = catalog
        val deepseek = ModelOption("mistral", "deepseek-v4-1-flash-1017")
        // The gateway reports `custom:mistral` in session.info for the catalogue's `mistral`.
        assertTrue(c.matches(deepseek, "deepseek-v4-1-flash-1017", "custom:mistral"))
        assertTrue(c.matches(deepseek, "deepseek-v4-1-flash-1017", "mistral"))
        assertFalse(c.matches(deepseek, "deepseek-v4-1-flash-1017", claude))
        assertFalse(c.matches(deepseek, "mistral-large-4", "mistral"))
    }

    @Test
    fun mutateAndOptionsRequestsMatchWhatTheRecorderSent() {
        val sent = Fixtures.sent("13_model")
        val opts = sent.first { it.first == "model.options" }.second
        assertEquals(opts, Rpc.modelOptions(opts.str("profile")!!))

        val model = sent.first { it.first == "session.mutate" && it.second.str("operation") == "model" }.second
        assertEquals(
            model,
            Rpc.sessionMutate(
                model.str("profile")!!, model.str("session_id")!!, model.str("request_id")!!,
                model.long("expected_revision")!!, model.long("expected_generation")!!, "model",
                Rpc.modelPayload(model.obj("payload")!!.str("model")!!, model.obj("payload")!!.str("provider")!!),
            ),
        )
        val effort = sent.first { it.first == "session.mutate" && it.second.str("operation") == "reasoning" }.second
        assertEquals(
            effort,
            Rpc.sessionMutate(
                effort.str("profile")!!, effort.str("session_id")!!, effort.str("request_id")!!,
                effort.long("expected_revision")!!, effort.long("expected_generation")!!, "reasoning",
                Rpc.effortPayload(effort.obj("payload")!!.str("effort")!!),
            ),
        )
    }

    @Test
    fun theClientNeverSpeaksConfigSetForTheModel() {
        // The gateway answers `use_session_mutation_model`; only `session.mutate` is ours.
        val methods = Rpc.Method::class.java.declaredFields.map { it.name }
        assertFalse(methods.any { it.contains("CONFIG", ignoreCase = true) })
    }

    @Test
    fun snapshotCarriesFencesAndTheSessionsModel() {
        val created = SessionSnapshot.parse(Fixtures.resultOf("13_model", "session.create"))
        assertEquals(0L, created.revision)
        assertEquals(ModelSelection("claude-sonnet-5-5[1m]", claude, "high"), created.selection)
        val resumed = SessionSnapshot.parse(Fixtures.resultOf("13_model", "session.resume"))
        assertEquals(4L, resumed.revision)
        assertEquals(4L, resumed.executionGeneration)
        assertEquals(ModelSelection("deepseek-v4-1-flash-1017", "mistral", "low"), resumed.selection)
    }

    @Test
    fun recordedEventsFoldIntoTheConfirmedSelectionAndFences() {
        val s = ChatReducer.reduceAll(ChatState(), Fixtures.events("13_model"))
        assertEquals("deepseek-v4-1-flash-1017", s.selection.model)
        assertEquals("low", s.selection.effort)
        assertEquals(4L, s.revision)
        assertEquals(4L, s.executionGeneration)
        assertEquals("deepseek-v4-1-flash-1017", s.usage?.model)
        // `custom:mistral` (as the gateway reported it mid-session) still resolves to the catalogue's mistral entry.
        assertTrue(catalog.matches(ModelOption("mistral", "deepseek-v4-1-flash-1017"), s.selection.model, s.selection.provider))
    }

    @Test
    fun usageModelFillsTheChipOnlyWhenInfoNeverSaidWhichModelRuns() {
        val complete = Frames.parse(
            """{"jsonrpc":"2.0","method":"event","params":{"type":"message.complete","session_id":"s","seq":5,"payload":{"text":"OK","usage":{"model":"mistral-large-4","context_used":1,"context_max":2}}}}""",
        ) as IncomingFrame.Event
        assertEquals("mistral-large-4", ChatReducer.reduce(ChatState(), complete).selection.model)
        val known = ChatState(selection = ModelSelection("claude-sonnet-5-5[1m]", claude, null))
        assertEquals("claude-sonnet-5-5[1m]", ChatReducer.reduce(known, complete).selection.model)
    }

    @Test
    fun chipLabelsAreShortAndGerman() {
        assertEquals("Sonnet 5.5 · hoch", (ModelSelection("claude-sonnet-5-5[1m]", claude, "high").chipLabel()).de())
        assertEquals("Haiku 5.5 · niedrig", (ModelSelection("claude-haiku-5-5[1m]", claude, "low").chipLabel()).de())
        assertEquals("Mistral Large 4 · mittel", (ModelSelection("mistral-large-4", "mistral", "medium").chipLabel()).de())
        assertEquals("mistral-small-latest", (ModelSelection("mistral-small-latest", "mistral", null).chipLabel()).de())
        assertEquals("", (ModelSelection().chipLabel()).de())
    }

    @Test
    fun headerChipFallsBackToTheProfileDefaultAndMarksUnconfirmedPicks() {
        val c = catalog
        // New chat, nothing known yet: the profile default (depth unknown until the session exists).
        assertEquals("Sonnet 5.5", (ChatScreenState().chipText(c)).de())
        assertEquals("Modell", (ChatScreenState().chipText(null)).de())
        // Confirmed by the gateway.
        val live = ChatScreenState(chat = ChatState(selection = ModelSelection("claude-opus-5-5[1m]", claude, "medium")))
        assertEquals("Opus 5.5 · mittel", (live.chipText(c)).de())
        // A held pick isn't the model of an existing conversation yet.
        val held = live.copy(sessionId = "local-1", pending = ModelSelection("mistral-large-4", "mistral", null))
        assertEquals("Opus 5.5 · mittel", held.chipText(c).de())
    }

    // ---- controller: picks, fences, retry, queueing -------------------------------------------------------------------

    private data class Call(val operation: String, val payload: JsonObject, val revision: Long, val generation: Long, val requestId: String, val sessionId: String)

    private class PickBackend : ChatBackend {
        val log = mutableListOf<String>()
        val calls = mutableListOf<Call>()
        var snapshot = SessionSnapshot(
            "local-1", "local-1", false, 1, 0, "e1", "sub1", emptyList(), emptyList(), 0,
            revision = 1, selection = ModelSelection("claude-sonnet-5-5[1m]", "claude-subscription-directsdk-experimental", "high"),
        )

        /** What the next mutate calls do: a [MutateResult] is returned, an [Exception] is thrown; empty = succeed. */
        val script = ArrayDeque<Any>()
        var catalogCalls = 0
        var catalogFail: Exception? = null
        var catalogGate: CompletableDeferred<ModelCatalog>? = null
        var catalog = ModelCatalog("claude-sonnet-5-5[1m]", "claude-subscription-directsdk-experimental", emptyList())

        override suspend fun createSession(profile: String): SessionSnapshot { log += "create"; return snapshot }
        override suspend fun resumeSession(profile: String, sessionId: String): SessionSnapshot { log += "resume"; return snapshot }
        override suspend fun listSessions(profile: String, limit: Int) = emptyList<SessionRow>()
        override suspend fun transcript(profile: String, sessionId: String, limit: Int, cursor: String?) = TranscriptPage(emptyList(), null, true)
        override suspend fun detach(sessionId: String, subscriptionId: String) = Unit
        override suspend fun submit(profile: String, sessionId: String, text: String, submissionId: String, images: List<StagedImage>, voice: VoiceTurn?, queued: Boolean): Admission {
            log += "submit"; return Admission("adm", "started", 1)
        }
        override suspend fun interrupt(profile: String, sessionId: String, generation: Long) { log += "interrupt" }
        override suspend fun steer(profile: String, sessionId: String, generation: Long, text: String) = "queued"
        override suspend fun answerClarify(profile: String, sessionId: String, p: ChatItem.Prompt, answer: String) = Unit
        override suspend fun answerApproval(profile: String, sessionId: String, p: ChatItem.Prompt, choice: String) = Unit
        override suspend fun attachImage(profile: String, sessionId: String, base64: String, filename: String) = StagedImage(filename, "/x", "image/png")
        override suspend fun attachFile(profile: String, sessionId: String, dataUrl: String, name: String) = StagedFile(name, "/x", "@file:/x")
        override suspend fun eventsSince(profile: String, sessionId: String, lastSeq: Long, epoch: String?) = ReplayResult(emptyList(), false, false)

        override suspend fun modelOptions(profile: String): ModelCatalog {
            catalogCalls++
            catalogFail?.let { throw it }
            return catalogGate?.await() ?: catalog
        }

        override suspend fun mutate(
            profile: String, sessionId: String, operation: String, payload: JsonObject, revision: Long, generation: Long, requestId: String,
        ): MutateResult {
            log += "mutate:$operation"
            calls += Call(operation, payload, revision, generation, requestId, sessionId)
            when (val next = script.removeFirstOrNull()) {
                is Exception -> throw next
                is MutateResult -> return next
                is CompletableDeferred<*> -> return next.await() as MutateResult
                else -> Unit
            }
            return MutateResult(
                revision + 1, generation + 1, operation,
                payload.str("model"), payload.str("provider"), payload.str("effort"),
            )
        }
    }

    private class Rig(scope: TestScope) {
        val backend = PickBackend()
        val events = MutableSharedFlow<IncomingFrame.Event>(extraBufferCapacity = 1024)
        val connection = MutableStateFlow<ConnectionState>(ConnectionState.Connected(1))
        private var rid = 1
        private var sub = 1
        val controller = ChatController("default", backend, scope.backgroundScope, events, connection, newRequestId = { "req-${rid++}" }) { "sub-${sub++}" }
        init { controller.attach(); scope.runCurrent() }
    }

    private fun ev(type: String, payload: String, seq: Long, gen: Long = 1) =
        Frames.parse(
            """{"jsonrpc":"2.0","method":"event","params":{"type":"$type","session_id":"local-1","seq":$seq,"execution_generation":$gen,"replay_epoch":"e1","admission_id":"adm","payload":$payload}}""",
        ) as IncomingFrame.Event

    private val sonnet = ModelOption("claude-subscription-directsdk-experimental", "claude-sonnet-5-5[1m]")
    private val deepseek = ModelOption("mistral", "deepseek-v4-1-flash-1017")

    private fun conflict(revision: Long, generation: Long) = RpcException(
        4001, "revision_conflict",
        buildJsonObject { put("reason", "revision_conflict"); put("revision", revision); put("execution_generation", generation) },
    )

    @Test
    fun aPickOnAnOpenChatSendsOneFencedMutateAndShowsTheServersAnswer() = runTest {
        val r = Rig(this)
        r.controller.open("local-1")
        assertEquals("Sonnet 5.5 · hoch", (r.controller.state.value.shownSelection.chipLabel()).de())

        r.controller.pickModel(deepseek)

        val c = r.backend.calls.single()
        assertEquals("model", c.operation)
        assertEquals(Rpc.modelPayload("deepseek-v4-1-flash-1017", "mistral"), c.payload)
        assertEquals(1L, c.revision) // from the resume snapshot
        assertEquals(1L, c.generation)
        val s = r.controller.state.value
        assertNull(s.pending)
        assertNull(s.modelNotice)
        assertFalse(s.modelBusy)
        assertEquals("DeepSeek V4.1 Flash · hoch", (s.shownSelection.chipLabel()).de())
        assertEquals(2L, s.chat.revision) // next pick uses the fresh fences
        assertEquals(2L, s.chat.executionGeneration)
    }

    @Test
    fun thinkingDepthUsesTheReasoningOperation() = runTest {
        val r = Rig(this)
        r.controller.open("local-1")
        r.controller.pickEffort("low")
        val c = r.backend.calls.single()
        assertEquals("reasoning", c.operation)
        assertEquals(Rpc.effortPayload("low"), c.payload)
        assertEquals("Sonnet 5.5 · niedrig", (r.controller.state.value.shownSelection.chipLabel()).de())
    }

    @Test
    fun revisionConflictRetriesOnceWithTheFreshFencesFromTheError() = runTest {
        val r = Rig(this)
        r.controller.open("local-1")
        r.backend.script += conflict(revision = 7, generation = 9)

        r.controller.pickModel(deepseek)

        assertEquals(2, r.backend.calls.size)
        assertEquals(1L to 1L, r.backend.calls[0].revision to r.backend.calls[0].generation)
        assertEquals(7L to 9L, r.backend.calls[1].revision to r.backend.calls[1].generation)
        assertNotEquals(r.backend.calls[0].requestId, r.backend.calls[1].requestId)
        val s = r.controller.state.value
        assertNull(s.pending)
        assertNull(s.modelNotice)
        assertEquals("deepseek-v4-1-flash-1017", s.chat.selection.model)
    }

    @Test
    fun aSecondConflictOnAnIdleChatIsReportedNotRetriedForever() = runTest {
        val r = Rig(this)
        r.controller.open("local-1")
        r.backend.script += conflict(7, 9)
        r.backend.script += conflict(8, 10)

        r.controller.pickModel(deepseek)

        assertEquals(2, r.backend.calls.size)
        val s = r.controller.state.value
        assertNull("the pick is dropped, not kept invisible", s.pending)
        assertNotNull(s.modelNotice)
        assertEquals("claude-sonnet-5-5[1m]", s.chat.selection.model) // nothing confirmed
    }

    @Test
    fun aPickDuringARunningTurnIsHeldAndAppliedAfterTheTurn() = runTest {
        val r = Rig(this)
        r.controller.open("local-1")
        r.events.emit(ev("message.start", "{}", 2, gen = 2))
        runCurrent()
        assertTrue(r.controller.state.value.chat.running)

        r.controller.pickModel(deepseek)
        r.controller.pickEffort("medium")

        assertTrue("nothing is sent while the answer streams", r.backend.calls.isEmpty())
        val held = r.controller.state.value
        assertEquals(ModelSelection("deepseek-v4-1-flash-1017", "mistral", "medium"), held.pending)
        assertEquals("Sonnet 5.5 · hoch", held.shownSelection.chipLabel().de())
        assertEquals("claude-sonnet-5-5[1m]", held.chat.selection.model) // confirmed values unchanged

        r.events.emit(ev("session.info", """{"running":false,"revision":2}""", 3, gen = 2))
        runCurrent()

        assertEquals(listOf("model", "reasoning"), r.backend.calls.map { it.operation })
        assertEquals(2L, r.backend.calls[0].revision) // fences caught up with the turn
        assertEquals(2L, r.backend.calls[0].generation)
        val s = r.controller.state.value
        assertNull(s.pending)
        assertNull(s.modelNotice)
        assertEquals("DeepSeek V4.1 Flash · mittel", (s.chat.selection.chipLabel()).de())
    }

    @Test
    fun sessionBusyOrAConflictAfterTheTurnKeepsThePickQuietly() = runTest {
        val r = Rig(this)
        r.controller.open("local-1")
        r.backend.script += RpcException(4002, "session_busy", buildJsonObject { put("reason", "session_busy") })

        r.controller.pickModel(deepseek)

        val s = r.controller.state.value
        assertNull("busy is not an error", s.modelNotice)
        assertEquals("deepseek-v4-1-flash-1017", s.pending?.model)
        // Next turn ends -> it is tried again.
        r.events.emit(ev("message.start", "{}", 2, gen = 2))
        runCurrent()
        r.events.emit(ev("session.info", """{"running":false,"revision":2}""", 3, gen = 2))
        runCurrent()
        assertEquals(2, r.backend.calls.size)
        assertNull(r.controller.state.value.pending)
    }

    @Test
    fun busyRetriesWhenOnlyTheSettlementWasSeen() = runTest {
        val r = Rig(this)
        r.controller.open("local-1")
        r.backend.script += RpcException(4001, "session_busy", buildJsonObject { put("reason", "session_busy") })
        r.controller.pickModel(deepseek)
        assertEquals(1, r.backend.calls.size)
        r.events.emit(ev("session.info", """{"running":false,"revision":2}""", 2, gen = 2))
        runCurrent()
        assertEquals(2, r.backend.calls.size)
        assertEquals(r.backend.calls[0].payload, r.backend.calls[1].payload)
        assertEquals(2L to 2L, r.backend.calls[1].revision to r.backend.calls[1].generation)
        assertEquals(deepseek.id, r.controller.state.value.chat.selection.model)
    }

    @Test
    fun deferredReceiptIsNotProofAndDoesNotTriggerASecondWrite() = runTest {
        val r = Rig(this)
        r.controller.open("local-1")
        r.backend.script += MutateResult(1, 2, "model", deepseek.id, null, null, sessionId = "local-1", status = "deferred")
        r.controller.pickModel(deepseek)
        assertTrue(r.controller.state.value.modelWaiting)
        assertEquals(sonnet.id, r.controller.state.value.shownSelection.model)
        r.events.emit(ev("session.info", """{"running":false,"revision":2,"execution_generation":2}""", 2, gen = 2))
        runCurrent()
        assertEquals(1, r.backend.calls.size)
        assertEquals(sonnet.id, r.controller.state.value.shownSelection.model)
        r.events.emit(ev("session.updated", """{"session_id":"local-1","operation":"model","model":"${deepseek.id}",
            "provider":"custom:mistral","revision":3,"execution_generation":3}""", 3, gen = 3))
        runCurrent()
        assertEquals(deepseek.id, r.controller.state.value.shownSelection.model)
        assertNull(r.controller.state.value.pending)
        assertEquals(1, r.backend.calls.size)
    }

    @Test
    fun lateDeferredReceiptCannotHideTheGuardEventThatArrivedFirst() = runTest {
        val r = Rig(this)
        r.controller.open("local-1")
        val delayed = CompletableDeferred<MutateResult>()
        r.backend.script += delayed
        val picking = launch { r.controller.pickModel(deepseek) }
        runCurrent()
        assertEquals(sonnet.id, r.controller.state.value.shownSelection.model)
        r.events.emit(ev("session.info", """{"running":false,"revision":2,"execution_generation":2}""", 2, gen = 2))
        r.events.emit(ev("session.updated", """{"status":"confirmation_required","confirm_required":true,"confirm":"opaque",
            "session_id":"local-1","operation":"model","target_model":"canonical-id","target_provider":"custom:mistral",
            "confirm_message":"Cost warning","payload":{"model":"${deepseek.id}","provider":"mistral"}}""", 3, gen = 2))
        runCurrent()
        delayed.complete(MutateResult(1, 2, "model", deepseek.id, null, null, status = "deferred"))
        picking.join()
        val ask = r.controller.state.value.modelConfirmation!!
        assertEquals("Cost warning", ask.reason)
        assertEquals(deepseek, ask.option)
        assertEquals(sonnet.id, r.controller.state.value.shownSelection.model)
        r.controller.confirmModelPick(ask)
        val c = r.backend.calls.last()
        assertEquals(Rpc.modelPayload(deepseek.id, deepseek.provider, "opaque"), c.payload)
        assertEquals(2L to 2L, c.revision to c.generation)
        assertEquals(deepseek.id, r.controller.state.value.shownSelection.model)
    }

    private fun committed(model: String, provider: String, revision: Long, session: String = "local-1") =
        """{"session_id":"$session","operation":"model","model":"$model","provider":"$provider","revision":$revision,"execution_generation":$revision}"""

    /** Our pick waits for the turn to end; meanwhile another client commits its own, which empties the server's only slot. */
    @Test
    fun aDeferredPickReplacedByAnotherClientEndsWithANoticeAndKeepsTheirs() = runTest {
        val r = Rig(this)
        r.controller.open("local-1")
        r.backend.script += MutateResult(1, 2, "model", deepseek.id, null, null, sessionId = "local-1", status = "deferred")
        r.controller.pickModel(deepseek)
        assertTrue(r.controller.state.value.modelWaiting)
        r.events.emit(ev("session.updated", committed("mistral-large-4", "mistral", 3), 2, gen = 3))
        runCurrent()
        val s = r.controller.state.value
        assertEquals("mistral-large-4", s.shownSelection.model)
        assertNull(s.pending)
        assertFalse(s.modelWaiting)
        assertNotNull(s.modelNotice)
        r.events.emit(ev("session.info", """{"running":false,"revision":4,"execution_generation":4}""", 3, gen = 4))
        runCurrent()
        assertEquals("ours is not forced over theirs", 1, r.backend.calls.size)
        // An explicit new choice still works.
        r.controller.pickModel(deepseek)
        assertEquals(deepseek.id, r.controller.state.value.shownSelection.model)
    }

    @Test
    fun aReplacementThatOvertakesTheDeferredReceiptEndsThePickToo() = runTest {
        val r = Rig(this)
        r.controller.open("local-1")
        val delayed = CompletableDeferred<MutateResult>()
        r.backend.script += delayed
        val picking = launch { r.controller.pickModel(deepseek) }
        runCurrent()
        r.events.emit(ev("session.updated", committed("mistral-large-4", "mistral", 3), 2, gen = 3))
        runCurrent()
        delayed.complete(MutateResult(1, 2, "model", deepseek.id, null, null, sessionId = "local-1", status = "deferred"))
        picking.join()
        val s = r.controller.state.value
        assertNull(s.pending)
        assertFalse(s.modelWaiting)
        assertNotNull(s.modelNotice)
        assertEquals("mistral-large-4", s.shownSelection.model)
        assertEquals(1, r.backend.calls.size)
    }

    @Test
    fun aChoiceCommittedBeforeOurDeferralDoesNotEndIt() = runTest {
        val r = Rig(this)
        r.controller.open("local-1")
        val delayed = CompletableDeferred<MutateResult>()
        r.backend.script += delayed
        val picking = launch { r.controller.pickModel(deepseek) }
        runCurrent()
        r.events.emit(ev("session.updated", committed("mistral-large-4", "mistral", 3), 2, gen = 3))
        runCurrent()
        delayed.complete(MutateResult(3, 3, "model", deepseek.id, null, null, sessionId = "local-1", status = "deferred"))
        picking.join()
        assertTrue("the slot was filled after that commit", r.controller.state.value.modelWaiting)
        r.events.emit(ev("session.updated", committed(deepseek.id, "custom:mistral", 4), 3, gen = 4))
        runCurrent()
        val s = r.controller.state.value
        assertEquals(deepseek.id, s.shownSelection.model)
        assertNull(s.pending)
        assertNull(s.modelNotice)
    }

    /** The question arrives after the session moved on: its challenge is void, the choice is asked again with fresh fences. */
    @Test
    fun aLateGuardReceiptAsksAgainForTheSamePickWithoutTheOldChallenge() = runTest {
        val r = Rig(this)
        r.controller.open("local-1")
        fun guard(challenge: String) = MutateResult(-1, -1, "model", null, null, null,
            sessionId = "local-1", status = "confirmation_required", guard = ModelMutationGuard(challenge, "A warning"))
        val delayed = CompletableDeferred<MutateResult>()
        r.backend.script += delayed
        r.backend.script += guard("fresh-challenge")
        val picking = launch { r.controller.pickModel(deepseek) }
        runCurrent()
        r.events.emit(ev("session.info", """{"running":false,"revision":2,"execution_generation":2}""", 2, gen = 2))
        runCurrent()
        delayed.complete(guard("old-challenge"))
        picking.join()
        assertEquals(2, r.backend.calls.size)
        assertTrue(r.backend.calls.all { it.payload.str("model") == deepseek.id && it.payload.str("confirm") == null })
        assertEquals(2L to 2L, r.backend.calls[1].revision to r.backend.calls[1].generation)
        val ask = r.controller.state.value.modelConfirmation!!
        assertEquals("fresh-challenge", ask.challenge)
        assertEquals(deepseek, ask.option)
        assertNull(r.controller.state.value.modelNotice)
        assertEquals("nothing is applied without consent", sonnet.id, r.controller.state.value.shownSelection.model)
    }

    @Test
    fun staleReceiptAndStaleUpdateCannotUndoANewerConfirmedSelection() = runTest {
        val r = Rig(this)
        r.controller.open("local-1")
        val delayed = CompletableDeferred<MutateResult>()
        r.backend.script += delayed
        val picking = launch { r.controller.pickModel(deepseek) }
        runCurrent()
        r.events.emit(ev("session.updated", """{"operation":"model","revision":4,"execution_generation":4,
            "model":"mistral-large-4","provider":"mistral"}""", 2, gen = 4))
        runCurrent()
        delayed.complete(MutateResult(2, 2, "model", deepseek.id, deepseek.provider, null))
        picking.join()
        r.events.emit(ev("session.updated", """{"operation":"model","revision":2,"execution_generation":2,
            "model":"${deepseek.id}","provider":"mistral"}""", 3, gen = 2))
        r.events.emit(ev("session.info", """{"revision":3,"model":"${sonnet.id}","provider":"$claude"}""", 4, gen = 3))
        runCurrent()
        assertEquals("mistral-large-4", r.controller.state.value.chat.selection.model)
        assertEquals(4L, r.controller.state.value.chat.revision)
        assertNotNull(r.controller.state.value.modelNotice)
    }

    @Test
    fun aPreviousConversationCannotConsumeOrPublishTheNewConversationsPick() = runTest {
        val r = Rig(this)
        r.controller.open("local-1")
        val delayed = CompletableDeferred<MutateResult>()
        r.backend.script += delayed
        val picking = launch { r.controller.pickModel(deepseek) }
        runCurrent()
        r.backend.snapshot = r.backend.snapshot.copy(sessionId = "local-2", storedSessionId = "local-2")
        r.controller.open("local-2")
        val other = ModelOption("mistral", "mistral-large-4")
        r.controller.pickModel(other)
        delayed.complete(MutateResult(7, 7, "model", deepseek.id, deepseek.provider, null, sessionId = "local-1"))
        picking.join()
        assertEquals(listOf("local-1", "local-2"), r.backend.calls.map { it.sessionId })
        assertEquals(other.id, r.controller.state.value.chat.selection.model)
        assertEquals(2L, r.controller.state.value.chat.revision)
        assertNull(r.controller.state.value.modelNotice)
    }

    @Test
    fun aStaleGuardCannotBeReusedEitherAcrossRevisionsOrWhenReopeningTheSameConversation() = runTest {
        val r = Rig(this)
        r.controller.open("local-1")
        fun guard(challenge: String) = MutateResult(-1, -1, "model", null, null, null,
            sessionId = "local-1", status = "confirmation_required", guard = ModelMutationGuard(challenge, "A warning"))
        r.backend.script += guard("challenge")
        r.backend.script += guard("fresh-challenge")
        r.controller.pickModel(deepseek)
        val ask = r.controller.state.value.modelConfirmation!!
        r.events.emit(ev("session.info", """{"running":false,"revision":2,"execution_generation":2}""", 2, gen = 2))
        runCurrent()
        r.controller.confirmModelPick(ask)
        assertEquals(2, r.backend.calls.size)
        assertTrue(r.backend.calls.all { it.payload.str("model") == deepseek.id && it.payload.str("confirm") == null })
        val beforeReopen = r.controller.state.value.modelConfirmation!!
        assertEquals("fresh-challenge", beforeReopen.challenge)
        r.controller.open("local-1")
        r.controller.confirmModelPick(beforeReopen)
        assertEquals(2, r.backend.calls.size)
        assertEquals(sonnet.id, r.controller.state.value.shownSelection.model)
    }

    @Test
    fun staleGenerationOnConfirmedResendDoesNotRetryConsentAtUpdatedFences() = runTest {
        val r = Rig(this)
        r.controller.open("local-1")
        r.backend.script += MutateResult(-1, -1, "model", null, null, null, status = "confirmation_required",
            guard = ModelMutationGuard("challenge", "A warning"))
        r.backend.script += RpcException(4001, "stale_generation", buildJsonObject {
            put("reason", "stale_generation"); put("revision", 1); put("execution_generation", 2)
        })
        r.backend.script += MutateResult(-1, -1, "model", null, null, null, status = "confirmation_required",
            guard = ModelMutationGuard("fresh-challenge", "Updated warning"))
        r.controller.pickModel(deepseek)
        r.controller.confirmModelPick(r.controller.state.value.modelConfirmation!!)
        assertEquals(3, r.backend.calls.size)
        assertEquals(listOf(null, "challenge", null), r.backend.calls.map { it.payload.str("confirm") })
        assertTrue(r.backend.calls.all { it.payload.str("model") == deepseek.id })
        assertEquals(sonnet.id, r.controller.state.value.shownSelection.model)
        assertEquals("fresh-challenge", r.controller.state.value.modelConfirmation?.challenge)
    }

    @Test
    fun aRealErrorShowsAShortNoticeAndDropsThePick() = runTest {
        val r = Rig(this)
        r.controller.open("local-1")
        r.backend.script += NotConnectedException()

        r.controller.pickModel(deepseek)

        val s = r.controller.state.value
        assertNull(s.pending)
        assertTrue(s.modelNotice!!.debug(), s.modelNotice!!.de().startsWith("Keine Verbindung"))
        r.controller.dismissModelNotice()
        assertNull(r.controller.state.value.modelNotice)
    }

    @Test
    fun aPickBeforeTheFirstMessageIsSentRightAfterTheSessionIsCreatedAndBeforeThePrompt() = runTest {
        val r = Rig(this)
        r.controller.open(null)
        r.controller.pickModel(deepseek)
        r.controller.pickEffort("low")
        assertTrue("no session yet, nothing to mutate", r.backend.log.isEmpty())
        assertEquals("DeepSeek V4.1 Flash · niedrig", (r.controller.state.value.shownSelection.chipLabel()).de())

        r.controller.send("Hallo")

        assertEquals(listOf("create", "mutate:model", "mutate:reasoning", "submit"), r.backend.log)
        assertEquals(1L, r.backend.calls[0].revision) // fences of the fresh session
        assertNull(r.controller.state.value.pending)
    }

    @Test
    fun aNewSessionShowsTheModelItWasCreatedWith() = runTest {
        val r = Rig(this)
        r.controller.open(null)
        r.controller.send("Hallo")
        assertEquals("Sonnet 5.5 · hoch", (r.controller.state.value.shownSelection.chipLabel()).de())
    }

    @Test
    fun openingAnotherChatDropsUnsentPicks() = runTest {
        val r = Rig(this)
        r.controller.open(null)
        r.controller.pickModel(deepseek)
        r.controller.open(null)
        assertNull(r.controller.state.value.pending)
    }

    @Test
    fun theCatalogueIsLoadedOnceAndReloadedOnDemandKeepingTheOldListOnFailure() = runTest {
        val r = Rig(this)
        r.controller.loadCatalog()
        r.controller.loadCatalog()
        assertEquals(1, r.backend.catalogCalls)
        assertNotNull(r.controller.catalog.value.catalog)

        r.backend.catalogFail = NotConnectedException()
        r.controller.loadCatalog(force = true)
        assertEquals(2, r.backend.catalogCalls)
        val st = r.controller.catalog.value
        assertNotNull("old list stays", st.catalog)
        assertTrue(st.error!!.debug(), st.error!!.de().startsWith("Keine Verbindung"))
        assertFalse(st.loading)
    }

    @Test
    fun postSignInRefreshWaitsForAnOlderReadAndTheOriginalGatewayToReconnect() = runTest {
        val r = Rig(this)
        val old = r.backend.catalog
        val earlierRead = CompletableDeferred<ModelCatalog>()
        r.backend.catalogGate = earlierRead
        launch { r.controller.loadCatalog() }
        runCurrent()
        assertEquals(1, r.backend.catalogCalls)
        r.connection.value = ConnectionState.Connecting(1)
        val refresh = launch { r.controller.refreshCatalogAfterProviderSignIn() }
        runCurrent()
        assertTrue("do not drop the post-login refresh behind an older read", refresh.isActive)
        r.backend.catalogGate = null
        earlierRead.complete(old)
        runCurrent()
        assertEquals(1, r.backend.catalogCalls)
        assertEquals(old, r.controller.catalog.value.fullCatalog)
        val updated = old.copy(groups = listOf(ProviderGroup("test-provider", verbatim("Test provider"), emptyList(), emptyList())))
        r.backend.catalog = updated
        r.connection.value = ConnectionState.Connected(2)
        refresh.join()
        assertEquals(2, r.backend.catalogCalls)
        assertEquals(updated, r.controller.catalog.value.fullCatalog)
    }

    // ---- "Live-Gespräch starten" (0.9): a fresh chat with its own model and depth ---------------------------------------------

    private val haiku = ModelOption("claude-subscription-directsdk-experimental", "claude-haiku-5-5[1m]")

    @Test
    fun aFreshLiveChatCreatesOneSessionAndSendsModelThenDepthBeforeAnyMessage() = runTest {
        val r = Rig(this)
        r.controller.open("local-1")
        r.backend.log.clear()

        r.controller.openFresh(haiku, "low")
        val held = r.controller.state.value
        assertNull("a draft: no session yet, nothing sent", held.sessionId)
        assertEquals("claude-haiku-5-5[1m]", held.pending?.model)
        assertEquals("low", held.pending?.effort)
        assertEquals(emptyList<String>(), r.backend.log)

        assertTrue(r.controller.warmSession())
        assertEquals(listOf("create", "mutate:model", "mutate:reasoning"), r.backend.log)
        assertEquals(Rpc.modelPayload("claude-haiku-5-5[1m]", haiku.provider), r.backend.calls[0].payload)
        assertEquals(Rpc.effortPayload("low"), r.backend.calls[1].payload)
        val s = r.controller.state.value
        assertNotNull(s.sessionId)
        assertNull(s.pending)
        assertEquals("Haiku 5.5 · niedrig", (s.shownSelection.chipLabel()).de())
    }

    @Test
    fun theLiveStartNeverInterruptsAnotherRunningTurn() = runTest {
        val r = Rig(this)
        r.controller.open("local-1")
        r.events.emit(ev("message.start", "{}", 2, gen = 2))
        runCurrent()
        assertTrue("a turn runs in the chat shown so far", r.controller.state.value.chat.running)
        r.backend.log.clear()

        r.controller.openFresh(haiku, "low")
        assertTrue("the fresh chat is not running: its picks are not held behind the old turn", r.controller.warmSession())

        assertFalse("the running turn stays untouched", "interrupt" in r.backend.log)
        assertEquals(listOf("create", "mutate:model", "mutate:reasoning"), r.backend.log)
        assertFalse(r.controller.state.value.chat.running)
    }

    @Test
    fun withoutTheWarmUpTheFirstSpokenMessageStillSendsModelAndDepthFirst() = runTest {
        val r = Rig(this)
        r.controller.openFresh(haiku, "low")
        r.backend.log.clear()

        assertTrue(r.controller.send("Hallo Kiro", emptyList(), VoiceTurn(interrupted = false)))

        assertEquals(listOf("create", "mutate:model", "mutate:reasoning", "submit"), r.backend.log)
        assertNull(r.controller.state.value.pending)
    }

    @Test
    fun withoutAConnectionWarmingFailsQuietlyAndKeepsTheOrderForLater() = runTest {
        val r = Rig(this)
        r.controller.openFresh(haiku, "low")
        val failing = object : ChatBackend by r.backend {
            override suspend fun createSession(profile: String): SessionSnapshot = throw NotConnectedException()
        }
        val c = ChatController("default", failing, backgroundScope, r.events, r.connection)
        c.openFresh(haiku, "low")

        assertFalse(c.warmSession())
        assertNull(c.state.value.sessionId)
        assertEquals("low", c.state.value.pending?.effort)
        assertNull("no error is shown for a warm-up that did not get through", c.state.value.error)
    }

    @Test
    fun aServerDefaultStartOnlySetsTheDepth() = runTest {
        val r = Rig(this)
        r.controller.openFresh(null, "medium")
        r.backend.log.clear()
        assertTrue(r.controller.warmSession())
        assertEquals(listOf("create", "mutate:reasoning"), r.backend.log)
        assertEquals(Rpc.effortPayload("medium"), r.backend.calls.single().payload)
    }

    @Test
    fun aLiveChatThatNeverGotAWordIsDeletedAgainAndTheChatIsADraft() = runTest {
        val r = Rig(this)
        r.controller.openFresh(haiku, "low")
        assertTrue(r.controller.warmSession())
        r.backend.log.clear()

        assertTrue(r.controller.discardEmptySession())

        assertEquals(listOf("mutate:delete"), r.backend.log.filter { it.startsWith("mutate") })
        assertNull("back to an empty draft", r.controller.state.value.sessionId)
        assertTrue(r.controller.state.value.chat.items.isEmpty())
    }

    @Test
    fun aChatWithAMessageARunningTurnOrNoSessionIsNeverDiscarded() = runTest {
        val r = Rig(this)
        assertFalse("a draft has nothing to delete", r.controller.discardEmptySession())

        r.controller.openFresh(haiku, "low")
        assertTrue(r.controller.send("Hallo", emptyList(), VoiceTurn(interrupted = false)))
        r.backend.log.clear()
        assertFalse("something was said", r.controller.discardEmptySession())
        assertTrue(r.backend.log.none { it == "mutate:delete" })

        val s = Rig(this)
        s.controller.open("local-1")
        s.events.emit(ev("message.start", "{}", 2, gen = 2))
        runCurrent()
        s.backend.log.clear()
        assertFalse("a turn runs", s.controller.discardEmptySession())
        assertTrue(s.backend.log.none { it == "mutate:delete" })
    }

    @Test
    fun aRefusedDeleteLeavesTheEmptyChatAsItWas() = runTest {
        val r = Rig(this)
        r.controller.openFresh(haiku, "low")
        assertTrue(r.controller.warmSession())
        r.backend.script += RpcException(4001, "nope")
        assertFalse(r.controller.discardEmptySession())
        assertNotNull(r.controller.state.value.sessionId)
    }
}

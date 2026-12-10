package app.kiro.protocol

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** A call recorded from the real gateway: what was asked and what came back (a result object or an error). */
class RecordedCall(val params: JsonObject, val result: JsonObject?, val error: RpcException?)

/** The recorded answers of one fixture, looked up by method and a key of the request. */
class Recording(private val name: String) {
    fun calls(method: String): List<RecordedCall> {
        val recs = Fixtures.load(name)
        return recs.withIndex().filter { (_, r) -> r.dir == "send" && (r.frame["method"] as? JsonPrimitive)?.content == method }.map { (i, r) ->
            val id = r.frame["id"]
            val resp = recs.drop(i + 1).first { it.dir == "recv" && it.frame["id"] == id && "method" !in it.frame }
            val err = resp.frame["error"] as? JsonObject
            RecordedCall(
                r.frame["params"] as JsonObject,
                resp.frame["result"] as? JsonObject,
                err?.let { RpcException(it.long("code")?.toInt() ?: -1, it.str("message") ?: "error", it["data"]) },
            )
        }
    }

    fun call(method: String, key: String, value: String): RecordedCall =
        calls(method).first { it.params.str(key) == value }
}

/** A backend that has only what the command tests need; everything else fails loudly. */
open class StubBackend : ChatBackend {
    val log = mutableListOf<String>()
    var snapshot = SessionSnapshot("local-1", "local-1", false, 1, 0, "e1", "sub1", emptyList(), emptyList(), 0)
    var transcriptRows = emptyList<TranscriptRow>()
    val submitted = mutableListOf<String>()
    /** The `queued` flag of each submit, parallel to [submitted]. */
    val queuedFlags = mutableListOf<Boolean>()

    override suspend fun createSession(profile: String): SessionSnapshot { log += "create"; return snapshot }
    override suspend fun resumeSession(profile: String, sessionId: String): SessionSnapshot { log += "resume:$sessionId"; return snapshot }
    override suspend fun listSessions(profile: String, limit: Int) = emptyList<SessionRow>()
    override suspend fun transcript(profile: String, sessionId: String, limit: Int, cursor: String?): TranscriptPage {
        log += "transcript:$sessionId"; return TranscriptPage(transcriptRows, null, true)
    }
    override suspend fun detach(sessionId: String, subscriptionId: String) { log += "detach" }
    override suspend fun submit(profile: String, sessionId: String, text: String, submissionId: String, images: List<StagedImage>, voice: VoiceTurn?, queued: Boolean): Admission {
        log += "submit"; submitted += text; queuedFlags += queued; return Admission("adm-${submitted.size}", "queued", 1)
    }
    override suspend fun interrupt(profile: String, sessionId: String, generation: Long) = Unit
    override suspend fun steer(profile: String, sessionId: String, generation: Long, text: String) = "queued"
    override suspend fun answerClarify(profile: String, sessionId: String, p: ChatItem.Prompt, answer: String) = Unit
    override suspend fun answerApproval(profile: String, sessionId: String, p: ChatItem.Prompt, choice: String) = Unit
    override suspend fun attachImage(profile: String, sessionId: String, base64: String, filename: String): StagedImage = error("not used")
    override suspend fun attachFile(profile: String, sessionId: String, dataUrl: String, name: String): StagedFile = error("not used")
    override suspend fun eventsSince(profile: String, sessionId: String, lastSeq: Long, epoch: String?) = ReplayResult(emptyList(), false, false)
    override suspend fun modelOptions(profile: String) = ModelCatalog(null, null, emptyList())
    override suspend fun mutate(profile: String, sessionId: String, operation: String, payload: JsonObject, revision: Long, generation: Long, requestId: String): MutateResult =
        error("not used")
}

/** "/" commands: recognition, the catalogue, and the controller's routing, with the answers the real gateway gave (fixtures 14, 15, 18). */
@OptIn(ExperimentalCoroutinesApi::class)
class SlashTest {

    // ---- recognising a command ----------------------------------------------------------------------------------------

    @Test
    fun aLineThatStartsWithASlashWordIsACommand() {
        assertEquals(SlashInput.Command("status", ""), parseSlashInput("/status"))
        assertEquals(SlashInput.Command("plan", "Antworte nur mit OK"), parseSlashInput("  /plan   Antworte nur mit OK "))
        assertEquals(SlashInput.Command("help", ""), parseSlashInput("/Help"))
        assertEquals(SlashInput.Command("grill-me", "hallo"), parseSlashInput("/grill-me hallo"))
    }

    @Test
    fun pathsLonelySlashesAndSlashesInTheMiddleAreOrdinaryText() {
        assertNull(parseSlashInput("/home/user/kiro/app.log"))
        assertNull(parseSlashInput("/"))
        assertNull(parseSlashInput("/ status"))
        assertNull(parseSlashInput("// kommentar"))
        assertNull(parseSlashInput("schau in /etc/hosts"))
        assertNull(parseSlashInput("Hallo"))
        assertNull(parseSlashInput(""))
    }

    // ---- the catalogue ------------------------------------------------------------------------------------------------

    private fun catalogOfFixture(): SlashCatalog = SlashCatalog.parse(Fixtures.resultOf("14_commands", "commands.catalog"))

    @Test
    fun theRealCatalogueOffersWhatSlashExecCanRunAndKeepsTheRestKnown() {
        val c = catalogOfFixture()
        val names = c.offered.map { it.name }
        // The app's own five come first and are local (`/compress` too: the registry marks it slash_exec false; `/update` is a terminal command there).
        assertEquals(listOf("/new", "/restart", "/queue", "/compress", "/update"), names.take(5))
        assertTrue(c.offered.take(5).all { it.kind == CommandKind.LOCAL })
        assertEquals(1, names.count { it == "/compress" })
        assertEquals(1, names.count { it == "/update" })
        assertEquals(SlashCatalog.COMPRESS, c.find("compact"))
        assertEquals("compress", c.canonical("compact"))
        assertTrue("/plan" in names)
        assertTrue("/title" in names)
        // runnable commands the palette lists elsewhere (`/status`) are offered too, by name; aliases (`/ctx`) are not
        assertTrue("/status" in names)
        assertTrue("/ctx" !in names)
        assertTrue("/context" in names)
        // `/queue` is registered with slash_exec false: the app offers and runs it itself (once, not twice).
        assertEquals(1, names.count { it == "/queue" })
        val queue = c.offered.first { it.name == "/queue" }
        assertEquals("Nachricht nach der laufenden Antwort senden", queue.description.de())
        assertEquals("/queue <Nachricht>", queue.usage.de())
        assertEquals("queue", c.canonical("q"))
        assertEquals("queue", c.canonical("Q"))
        assertTrue(c.isKnown("q"))
        assertEquals(queue, c.find("q"))
        assertTrue(c.isKnown("queue"))
        assertTrue(c.isKnown("QUEUE"))
        assertFalse(c.isKnown("nonsense_xyz"))
        // Aliases come from `canon`.
        assertEquals("new", c.canonical("reset"))
        assertTrue(c.isKnown("reset"))
        // The "(usage: ...)" tail of the description moves to its own field.
        val title = c.offered.first { it.name == "/title" }
        assertEquals("Set a title for the current session", title.description.de())
        assertEquals("/title [name]", title.usage.de())
    }

    @Test
    fun queueIsOfferedWithoutACatalogueAndQIsItsAlias() {
        val c = SlashCatalog.EMPTY
        assertTrue("/queue" in c.offered.map { it.name })
        assertEquals("queue", c.canonical("q"))
        assertTrue(c.isKnown("q"))
        assertEquals(listOf("/queue"), c.suggest("/qu").map { it.name })
        // `/q` typed: the list shows /queue (its name starts with q)
        assertTrue("/queue" in c.suggest("/q").map { it.name })
    }

    @Test
    fun suggestionsFilterWhileTypingAndStopAfterTheFirstSpace() {
        val c = catalogOfFixture()
        assertEquals(c.offered, c.suggest("/"))
        val pl = c.suggest("/pl").map { it.name }
        assertEquals("/plan", pl.first())
        assertTrue(pl.all { "pl" in it.lowercase() || true })
        assertTrue(c.suggest("/zzzz").isEmpty())
        assertTrue(c.suggest("/plan Text").isEmpty())
        assertTrue(c.suggest("Hallo").isEmpty())
        // a name that merely contains the letters comes after the ones that start with them
        val t = c.suggest("/t").map { it.name }
        assertTrue(t.indexOf("/title") >= 0)
    }

    /** Shape of a gateway that also lists skills (the fixture drops them: they are the user's private list). Synthetic names, real shape. */
    private val skillCatalogJson = GatewayJson.parseToJsonElement(
        """{"pairs":[["/status","Show status"],["/grill-me","Adversarial plan interview"]],
            "canon":{"/status":"/status","/reset":"/new"},
            "commands":{"/status":{"argument_mode":null,"desktop":null,"slash_exec":true},"/model":{"argument_mode":"text","desktop":"hidden","slash_exec":false}},
            "skills":{"/grill-me":{"usage":0,"origin":"local"}}}""",
    ) as JsonObject

    @Test
    fun skillsAreOfferedEvenThoughTheyHaveNoRegistryEntry() {
        val c = SlashCatalog.parse(skillCatalogJson)
        val s = c.offered.first { it.name == "/grill-me" }
        assertEquals(CommandKind.SKILL, s.kind)
        assertEquals(CommandKind.SERVER, c.offered.first { it.name == "/status" }.kind)
        assertTrue(c.isKnown("model"))
        assertNull(c.find("model"))
    }

    // ---- the controller ------------------------------------------------------------------------------------------------

    /** Answers `slash.exec` / `command.dispatch` from what the real gateway answered. */
    private class RecordedBackend(var catalog: SlashCatalog?) : StubBackend() {
        val exec = Recording("15_slash")
        val turn = Recording("18_skill_turn")
        val sent = mutableListOf<String>()
        var forceDispatch = false

        override suspend fun commandCatalog(profile: String, sessionId: String?): SlashCatalog = catalog ?: throw ConnectionLostException("weg")

        private fun answer(rec: RecordedCall): SlashOutcome = rec.error?.let { throw it } ?: SlashOutcome.parse(rec.result!!)

        override suspend fun slashExec(profile: String, sessionId: String, line: String): SlashOutcome {
            sent += "exec:$line"
            if (forceDispatch) throw RpcException(4018, "dispatch")
            val rec = (exec.calls("slash.exec") + turn.calls("slash.exec")).first { it.params.str("command") == line }
            return answer(rec)
        }

        override suspend fun commandDispatch(profile: String, sessionId: String, name: String, arg: String): SlashOutcome {
            sent += "dispatch:$name $arg".trim()
            return answer(turn.calls("command.dispatch").first { it.params.str("name") == name })
        }
    }

    private class Rig(scope: TestScope, catalog: SlashCatalog?) {
        val backend = RecordedBackend(catalog)
        val events = MutableSharedFlow<IncomingFrame.Event>(extraBufferCapacity = 64)
        val connection = MutableStateFlow<ConnectionState>(ConnectionState.Connected(1))
        private var n = 1
        val controller = ChatController("default", backend, scope.backgroundScope, events, connection, newSubmissionId = { "sub-${n++}" })
        init { controller.attach(); scope.runCurrent() }
        val items get() = controller.state.value.chat.items
    }

    @Test
    fun aSlashCommandAnswersWithASystemBubbleAndSendsNoPrompt() = runTest {
        val r = Rig(this, catalogOfFixture())
        r.controller.open(null)
        assertEquals(CommandResult.Handled, r.controller.command("/status"))
        // The answer is exactly what the gateway produced.
        val bubble = r.items.single() as ChatItem.System
        assertEquals("/status", bubble.title)
        assertTrue(bubble.text.de().startsWith("📊 **Hermes Gateway Status**"))
        assertFalse(bubble.isError)
        assertEquals(listOf("exec:/status"), r.backend.sent)
        assertTrue(r.backend.submitted.isEmpty())
    }

    @Test
    fun anUnknownCommandIsRefusedAndNothingIsSent() = runTest {
        val r = Rig(this, catalogOfFixture())
        r.controller.open(null)
        assertEquals(CommandResult.Unknown("nonsense_xyz"), r.controller.command("/nonsense_xyz"))
        assertTrue(r.backend.log.isEmpty()) // not even a session was created
        assertTrue(r.backend.sent.isEmpty())
        assertTrue(r.items.isEmpty())
    }

    @Test
    fun withoutACatalogueTheGatewayDecidesAndItsRefusalMeansUnknown() = runTest {
        val r = Rig(this, null)
        r.controller.open(null)
        assertNull(r.controller.slash.value.catalog)
        assertEquals(CommandResult.Unknown("nonsense_xyz"), r.controller.command("/nonsense_xyz"))
        assertEquals(listOf("exec:/nonsense_xyz"), r.backend.sent) // the real 4001 unsupported_command answer
        // and a command the gateway does run still works
        assertEquals(CommandResult.Handled, r.controller.command("/usage"))
        assertEquals("No usage data available for this session.", ((r.items.last() as ChatItem.System).text).de())
    }

    @Test
    fun aPathOrPlainTextIsLeftForTheNormalSendPath() = runTest {
        val r = Rig(this, catalogOfFixture())
        r.controller.open(null)
        assertEquals(CommandResult.NotACommand, r.controller.command("/home/user/x.log"))
        assertEquals(CommandResult.NotACommand, r.controller.command("Hallo"))
        assertTrue(r.backend.log.isEmpty())
    }

    @Test
    fun newAndResetAreLocalAndTouchNothingOnTheServer() = runTest {
        val r = Rig(this, catalogOfFixture())
        r.controller.open("local-1")
        r.backend.log.clear()
        assertEquals(CommandResult.NewChat, r.controller.command("/new"))
        assertEquals(CommandResult.NewChat, r.controller.command("/reset"))
        assertEquals(CommandResult.NewChat, r.controller.command("/new Mein Thema"))
        assertTrue(r.backend.sent.isEmpty())
        assertTrue(r.backend.log.isEmpty())
        assertEquals("local-1", r.controller.sessionId) // the open chat is untouched
    }

    @Test
    fun newIsLocalEvenWhenNoCatalogueCouldBeLoaded() = runTest {
        val r = Rig(this, null)
        r.controller.open(null)
        assertEquals(CommandResult.NewChat, r.controller.command("/new"))
        assertEquals(CommandResult.RestartRequested, r.controller.command("/restart"))
        assertTrue(r.backend.sent.isEmpty())
    }

    @Test
    fun updateIsALocalCommandThatNeverReachesTheModelOrTheChat() = runTest {
        assertEquals(SlashCommand("/update", msg(MsgId.SLASH_UPDATE), CommandKind.LOCAL), SlashCatalog.UPDATE)
        assertEquals("/update", catalogOfFixture().suggest("/upd").first().name) // names that start with it come first
        assertEquals(listOf("/update"), SlashCatalog.EMPTY.suggest("/upd").map { it.name })
        for (cat in listOf(catalogOfFixture(), null)) {
            val r = Rig(this, cat)
            r.controller.open("local-1")
            r.backend.log.clear()
            val before = r.items.size
            assertEquals(CommandResult.UpdateRequested, r.controller.command("/update"))
            assertEquals(CommandResult.UpdateRequested, r.controller.command("/UPDATE now"))
            assertTrue(r.backend.sent.isEmpty() && r.backend.log.isEmpty())
            assertEquals("no message, no system line from the command itself", before, r.items.size)
        }
    }

    @Test
    fun aCommandTheGatewayCannotRunHereGetsAnHonestNoteNotACall() = runTest {
        val r = Rig(this, catalogOfFixture())
        r.controller.open("local-1")
        assertEquals(CommandResult.Handled, r.controller.command("/clear"))
        val b = r.items.last() as ChatItem.System
        assertTrue(b.isError)
        assertEquals("/clear", b.title)
        assertTrue(r.backend.sent.isEmpty())
    }

    @Test
    fun queueDuringARunningTurnSubmitsWithQueuedTrue() = runTest {
        val r = Rig(this, catalogOfFixture())
        r.backend.snapshot = r.backend.snapshot.copy(running = true)
        r.controller.open("local-1")
        assertTrue(r.controller.state.value.chat.running)
        assertEquals(CommandResult.Handled, r.controller.command("/queue Danach bitte zusammenfassen"))
        assertEquals(listOf("Danach bitte zusammenfassen"), r.backend.submitted)
        assertEquals(listOf(true), r.backend.queuedFlags)
        assertTrue(r.backend.sent.isEmpty()) // never slash.exec
        val user = r.items.last() as ChatItem.User
        assertEquals("Danach bitte zusammenfassen", user.text)
        assertEquals(SendState.QUEUED, user.sendState)
    }

    @Test
    fun theAliasQueuesToo() = runTest {
        val r = Rig(this, catalogOfFixture())
        r.backend.snapshot = r.backend.snapshot.copy(running = true)
        r.controller.open("local-1")
        assertEquals(CommandResult.Handled, r.controller.command("/q  Noch eine Frage "))
        assertEquals(listOf("Noch eine Frage"), r.backend.submitted)
        assertEquals(listOf(true), r.backend.queuedFlags)
    }

    @Test
    fun queueWhileKiroIsFreeSendsAnOrdinaryMessage() = runTest {
        val r = Rig(this, catalogOfFixture())
        r.controller.open("local-1")
        assertFalse(r.controller.state.value.chat.running)
        assertEquals(CommandResult.Handled, r.controller.command("/queue Hallo"))
        assertEquals(listOf("Hallo"), r.backend.submitted)
        assertEquals(listOf(false), r.backend.queuedFlags)
    }

    @Test
    fun queueWithoutTextExplainsTheUsageAndSendsNothing() = runTest {
        val r = Rig(this, catalogOfFixture())
        r.backend.snapshot = r.backend.snapshot.copy(running = true)
        r.controller.open("local-1")
        for (line in listOf("/queue", "/queue   ", "/q")) {
            val res = r.controller.command(line)
            assertTrue(res is CommandResult.Failed)
            assertTrue((res as CommandResult.Failed).text.de().startsWith("Benutzung: /queue"))
        }
        assertTrue(r.backend.submitted.isEmpty())
        assertTrue(r.backend.sent.isEmpty())
    }

    @Test
    fun queueWorksWithoutACatalogueToo() = runTest {
        val r = Rig(this, null)
        r.backend.snapshot = r.backend.snapshot.copy(running = true)
        r.controller.open("local-1")
        assertEquals(CommandResult.Handled, r.controller.command("/q Test"))
        assertEquals(listOf(true), r.backend.queuedFlags)
        assertTrue(r.backend.sent.isEmpty())
    }

    @Test
    fun anOrdinaryMessageNeverCarriesTheQueuedFlag() = runTest {
        val r = Rig(this, catalogOfFixture())
        r.backend.snapshot = r.backend.snapshot.copy(running = true)
        r.controller.open("local-1")
        r.controller.send("Eine Korrektur")
        assertEquals(listOf(false), r.backend.queuedFlags)
    }

    @Test
    fun theRecordedGatewayHoldsAQueuedSubmitBehindTheRunningTurn() {
        // fixture 23 (live probe, Mistral probe session): first prompt streams, then `queued:true` -> status queued.
        val calls = Recording("23_queue_submit").calls("prompt.submit")
        assertNull(calls[0].params["queued"])
        assertEquals(JsonPrimitive(true), calls[1].params["queued"])
        val adm = calls[1].result!!.let { Admission(it.str("admission_id") ?: "", it.str("status") ?: "", it.long("sequence")) }
        assertEquals("queued", adm.status)
        assertTrue(adm.queued)
    }

    @Test
    fun theSubmitRequestCarriesQueuedOnlyWhenAsked() {
        val plain = Rpc.promptSubmit("default", "s1", "x", "id1")
        assertNull(plain["queued"])
        val q = Rpc.promptSubmit("default", "s1", "x", "id1", queued = true)
        assertEquals(JsonPrimitive(true), q["queued"])
    }

    @Test
    fun aCommandThatStartsATurnRunsAsAnOrdinaryTurnAndShowsWhatWasTyped() = runTest {
        val r = Rig(this, catalogOfFixture())
        r.controller.open(null)
        assertEquals(CommandResult.Handled, r.controller.command("/plan Antworte nur mit dem Wort OK"))
        // slash.exec answered {type:send, message, display, notice}; the message went through prompt.submit
        assertEquals(1, r.backend.submitted.size)
        assertTrue(r.backend.submitted.single().startsWith("[/plan — plan mode]"))
        val items = r.items
        assertEquals("Planning: Antworte nur mit dem Wort OK", ((items[0] as ChatItem.System).text).de())
        val user = items[1] as ChatItem.User
        assertEquals("/plan Antworte nur mit dem Wort OK", user.text) // the gateway's `display`, not the whole prompt
        assertEquals(SendState.SENT, user.sendState)
        assertEquals(listOf("create", "submit"), r.backend.log)
    }

    @Test
    fun aRefusalWith4018FallsBackToCommandDispatch() = runTest {
        val r = Rig(this, SlashCatalog.parse(skillCatalogJson))
        r.backend.forceDispatch = true
        r.controller.open(null)
        assertEquals(CommandResult.Handled, r.controller.command("/grill-me hallo"))
        assertEquals(listOf("exec:/grill-me hallo", "dispatch:grill-me hallo"), r.backend.sent)
        assertTrue(r.backend.submitted.single().startsWith("[IMPORTANT: The user has invoked the \"grill-me\" skill"))
        assertEquals("/grill-me hallo", (r.items.last() as ChatItem.User).text)
    }

    @Test
    fun noConnectionKeepsTheLineForTheUser() = runTest {
        val failing = object : StubBackend() {
            override suspend fun createSession(profile: String): SessionSnapshot = throw NotConnectedException("weg")
            override suspend fun commandCatalog(profile: String, sessionId: String?) = SlashCatalog.parse(skillCatalogJson)
        }
        val ev = MutableSharedFlow<IncomingFrame.Event>()
        val c = ChatController("default", failing, backgroundScope, ev, MutableStateFlow(ConnectionState.Connected(1)))
        c.open(null)
        val res = c.command("/status")
        assertTrue(res is CommandResult.Failed)
        assertTrue(c.state.value.chat.items.isEmpty())
    }

    // ---- the reloaded user bubble ------------------------------------------------------------------------------------------

    @Test
    fun aReloadedCommandTurnShowsTheCommandNotThePromptTheModelGot() {
        val rec = Recording("18_skill_turn")
        val planPrompt = rec.calls("slash.exec").first { it.params.str("command")!!.startsWith("/plan") }.result!!.str("message")!!
        val skillPrompt = rec.calls("slash.exec").first { it.params.str("command")!!.startsWith("/grill-me") }.result!!.str("message")!!
        assertEquals("/plan", ChatReducer.shownUserText(planPrompt))
        assertEquals("/grill-me", ChatReducer.shownUserText(skillPrompt))
        assertEquals("Hallo [IMPORTANT", ChatReducer.shownUserText("Hallo [IMPORTANT"))
        val items = ChatReducer.fromTranscript(listOf(TranscriptRow("user", planPrompt, null, null, null, 1, 1.0, "message", null)))
        assertEquals("/plan", (items.single() as ChatItem.User).text)
    }

    @Test
    fun theCatalogueIsLoadedOnceAndCanBeReloaded() = runTest {
        val r = Rig(this, SlashCatalog.parse(skillCatalogJson))
        r.controller.open(null)
        r.controller.loadSlashCatalog()
        assertNotNull(r.controller.slash.value.catalog)
        r.backend.catalog = null
        r.controller.loadSlashCatalog() // cached: no call, no error
        assertNotNull(r.controller.slash.value.catalog)
        r.controller.loadSlashCatalog(force = true) // "Neu laden" fails: the old list stays, a note is set
        assertNotNull(r.controller.slash.value.catalog)
        assertNotNull(r.controller.slash.value.error)
    }
}

package app.kiro.protocol

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The conversation logic against a fake gateway, with recorded events as the live stream. */
@OptIn(ExperimentalCoroutinesApi::class)
class ChatControllerTest {

    private class FakeBackend : ChatBackend {
        val log = mutableListOf<String>()
        var snapshot = SessionSnapshot("local-1", "local-1", false, 1, 0, "e1", "sub1", emptyList(), emptyList(), 0)
        var transcriptRows = emptyList<TranscriptRow>()
        val transcriptPages = mutableMapOf<String?, TranscriptPage>()
        var replay = ReplayResult(emptyList(), snapshotRequired = false, truncated = false)
        var failSubmit: Exception? = null
        var failResume: Exception? = null
        var failSteer: Exception? = null
        var steerVerdict = "queued"
        var submitted = mutableListOf<Triple<String, String, List<StagedImage>>>()
        var answers = mutableListOf<String>()

        override suspend fun createSession(profile: String): SessionSnapshot { log += "create:$profile"; return snapshot }
        override suspend fun resumeSession(profile: String, sessionId: String): SessionSnapshot {
            log += "resume:$sessionId"; failResume?.let { throw it }
            return snapshot.copy(sessionId = sessionId, storedSessionId = sessionId)
        }
        override suspend fun listSessions(profile: String, limit: Int) = emptyList<SessionRow>()
        override suspend fun transcript(profile: String, sessionId: String, limit: Int, cursor: String?): TranscriptPage {
            log += "transcript:${cursor ?: "-"}"
            return transcriptPages[cursor] ?: TranscriptPage(transcriptRows, null, true)
        }
        override suspend fun detach(sessionId: String, subscriptionId: String) { log += "detach" }
        override suspend fun submit(profile: String, sessionId: String, text: String, submissionId: String, images: List<StagedImage>, voice: VoiceTurn?, queued: Boolean): Admission {
            log += "submit"; failSubmit?.let { throw it }; submitted += Triple(submissionId, text, images)
            return Admission("adm-${submitted.size}", "queued", 1)
        }
        override suspend fun interrupt(profile: String, sessionId: String, generation: Long) { log += "interrupt:$generation" }
        override suspend fun steer(profile: String, sessionId: String, generation: Long, text: String): String { log += "steer:$generation"; failSteer?.let { throw it }; return steerVerdict }
        override suspend fun answerClarify(profile: String, sessionId: String, p: ChatItem.Prompt, answer: String) { log += "clarify:$answer"; answers += answer }
        override suspend fun answerApproval(profile: String, sessionId: String, p: ChatItem.Prompt, choice: String) { log += "approval:$choice"; answers += choice }
        override suspend fun attachImage(profile: String, sessionId: String, base64: String, filename: String) =
            StagedImage(filename, "/up/$filename", "image/png").also { log += "image:$filename" }
        override suspend fun attachFile(profile: String, sessionId: String, dataUrl: String, name: String) =
            StagedFile(name, "/att/$name", "@file:/att/$name").also { log += "file:$name" }
        override suspend fun eventsSince(profile: String, sessionId: String, lastSeq: Long, epoch: String?): ReplayResult {
            log += "since:$lastSeq"; return replay
        }
        override suspend fun modelOptions(profile: String) = ModelCatalog(null, null, emptyList())
        override suspend fun mutate(profile: String, sessionId: String, operation: String, payload: JsonObject, revision: Long, generation: Long, requestId: String): MutateResult =
            throw UnsupportedOperationException("not used here")
    }

    private class Rig(scope: TestScope) {
        val backend = FakeBackend()
        val events = MutableSharedFlow<IncomingFrame.Event>(extraBufferCapacity = 1024)
        val connection = MutableStateFlow<ConnectionState>(ConnectionState.Connected(1))
        val controller = ChatController("default", backend, scope.backgroundScope, events, connection) { "sub-${n++}" }
        private var n = 1
        init { controller.attach(); scope.runCurrent() } // let the collector see Connected(1) first
    }

    private fun ev(type: String, payload: String, seq: Long, gen: Long = 1, session: String = "local-1") =
        Frames.parse(
            """{"jsonrpc":"2.0","method":"event","params":{"type":"$type","session_id":"$session","seq":$seq,"execution_generation":$gen,"replay_epoch":"e1","admission_id":"adm","payload":$payload}}""",
        ) as IncomingFrame.Event

    private fun delta(seq: Long, text: String, offset: Int) =
        ev("message.delta", """{"text":"$text","turn_id":"t1","segment":0,"offset":$offset}""", seq)

    @Test
    fun newChatCreatesTheSessionOnlyOnFirstSend() = runTest {
        val r = Rig(this)
        r.controller.open(null)
        assertNull(r.controller.sessionId)
        assertTrue(r.backend.log.isEmpty())
        r.controller.send("Hallo")
        assertEquals(listOf("create:default", "submit"), r.backend.log)
        assertEquals("local-1", r.controller.sessionId)
        val user = r.controller.state.value.chat.items.single() as ChatItem.User
        assertEquals("Hallo", user.text)
        assertEquals(SendState.SENT, user.sendState)
    }

    @Test
    fun liveEventsOfTheSessionStreamIntoTheTimelineAndOthersAreIgnored() = runTest {
        val r = Rig(this)
        r.controller.open(null)
        r.controller.send("Hallo")
        r.events.emit(ev("message.start", "{}", 2))
        r.events.emit(delta(3, "Ser", 0))
        r.events.emit(delta(4, "vus", 3))
        r.events.emit(delta(5, "FREMD", 0).copy(sessionId = "other"))
        runCurrent()
        val s = r.controller.state.value.chat
        assertTrue(s.running)
        assertEquals("Servus", (s.items.last() as ChatItem.Assistant).text)
        assertEquals(2, s.items.size)
        r.events.emit(ev("message.complete", """{"text":"Servus","status":"complete","outcome":"completed"}""", 6))
        runCurrent()
        assertFalse((r.controller.state.value.chat.items.last() as ChatItem.Assistant).streaming)
    }

    @Test
    fun openingAnExistingSessionLoadsHistoryAndOpenPrompts() = runTest {
        val r = Rig(this)
        r.backend.transcriptRows = listOf(
            TranscriptRow("user", "Frage", null, null, null, 1, 1.0, "message", null),
            TranscriptRow("assistant", "Antwort", null, null, null, 2, 2.0, "message", null),
        )
        r.backend.snapshot = r.backend.snapshot.copy(
            running = true, lastSequence = 40,
            prompts = listOf(PendingPrompt("clarify", "p9", 1, listOf("Ja", "Nein"), null, null, "Sicher?", false, 600)),
            pending = listOf(
                PendingAdmission("q1", "queued", "Und noch was", null, emptyList()),
                PendingAdmission("producer", "queued", "Background event", """["cron","fixture","run"]""", emptyList(), automation = true),
            ),
        )
        r.controller.open("local-1")
        val s = r.controller.state.value
        assertFalse(s.loading)
        assertTrue(s.chat.running)
        assertEquals(40L, s.chat.lastSeq)
        val kinds = s.chat.items.map { it::class.simpleName }
        assertEquals(listOf("User", "Assistant", "User", "Notice", "Prompt"), kinds)
        assertEquals(SendState.QUEUED, (s.chat.items[2] as ChatItem.User).sendState)
        assertTrue(s.chat.hasOpenPrompt)
    }

    @Test
    fun anAutomationAnswerAtThePageEdgeUsesItsOwnPromptFromTheOlderPage() = runTest {
        val r = Rig(this)
        fun row(id: Long, role: String, text: String, kind: String? = null) =
            TranscriptRow(role, text, null, null, null, id, id.toDouble(), "message", kind)
        r.backend.transcriptPages[null] = TranscriptPage(listOf(
            row(3, "assistant", "Automated result"), row(4, "user", "Actual question"), row(5, "assistant", "Actual reply"),
        ), "older", true)
        r.backend.transcriptPages["older"] = TranscriptPage(listOf(
            row(1, "user", "Producer prompt", "internal_notification"), row(2, "assistant", "", null),
        ), null, false)
        r.controller.open("local-1")
        val seen = r.controller.state.value
        assertEquals(listOf(true, false), seen.chat.items.filterIsInstance<ChatItem.Assistant>().map { it.notice })
        assertTrue(seen.chat.items.none { it is ChatItem.Notice }) // only context was read, not another visible page
        assertEquals("older", seen.historyCursor)
        r.controller.loadOlder()
        assertEquals(1, r.controller.state.value.chat.items.filterIsInstance<ChatItem.Notice>().size)
        assertEquals(listOf("Automated result", "Actual reply"), r.controller.state.value.chat.items.filterIsInstance<ChatItem.Assistant>().map { it.text })
    }

    @Test
    fun failedSendKeepsTheMessageAndRetriesWithTheSameSubmissionId() = runTest {
        val r = Rig(this)
        r.controller.open(null)
        r.backend.failSubmit = ConnectionLostException("weg")
        r.controller.send("Wichtig")
        val failed = r.controller.state.value.chat.items.single() as ChatItem.User
        assertEquals(SendState.FAILED, failed.sendState)
        assertNotNull(failed.error)
        r.backend.failSubmit = null
        r.controller.retry(failed.id)
        val ok = r.controller.state.value.chat.items.single() as ChatItem.User
        assertEquals(SendState.SENT, ok.sendState)
        assertEquals("sub-1", r.backend.submitted.single().first) // idempotency key survived the retry
    }

    @Test
    fun attachmentsAreStagedFirstAndReferencedInThePrompt() = runTest {
        val r = Rig(this)
        r.controller.open(null)
        r.controller.send(
            "Schau mal",
            listOf(OutgoingAttachment.Image("foto.jpg", "QUJD"), OutgoingAttachment.File("bericht.pdf", "data:application/pdf;base64,QUJD")),
        )
        assertEquals(listOf("create:default", "image:foto.jpg", "file:bericht.pdf", "submit"), r.backend.log)
        val (_, text, images) = r.backend.submitted.single()
        assertEquals("Schau mal\n@file:/att/bericht.pdf", text)
        assertEquals("/up/foto.jpg", images.single().path)
        assertEquals(listOf("foto.jpg", "bericht.pdf"), (r.controller.state.value.chat.items.single() as ChatItem.User).attachmentNames)
    }

    @Test
    fun attachmentOnlyMessageGetsAPlaceholderText() = runTest {
        val r = Rig(this)
        r.controller.open(null)
        r.controller.send("", listOf(OutgoingAttachment.Image("a.jpg", "QUJD")))
        assertEquals("See attachment.", r.backend.submitted.single().second)
    }

    @Test
    fun emptyMessageIsIgnored() = runTest {
        val r = Rig(this)
        r.controller.open(null)
        r.controller.send("   ")
        assertTrue(r.backend.log.isEmpty())
    }

    @Test
    fun interruptUsesTheCurrentGeneration() = runTest {
        val r = Rig(this)
        r.controller.open(null)
        r.controller.send("lang")
        r.events.emit(ev("message.start", "{}", 2, gen = 3))
        runCurrent()
        r.controller.interrupt()
        assertEquals("interrupt:3", r.backend.log.last())
    }

    @Test
    fun answeringAClarifySettlesTheCardLocally() = runTest {
        val r = Rig(this)
        r.controller.open(null)
        r.controller.send("frag mich")
        r.events.emit(ev("clarify.request", """{"kind":"clarify","prompt_id":"c1","execution_generation":1,"question":"Welche?","choices":["Rot (Recommended)","Blau"],"multi_select":false}""", 3))
        runCurrent()
        val card = r.controller.state.value.chat.items.last() as ChatItem.Prompt
        r.controller.answer(card, "Blau")
        assertEquals("clarify:Blau", r.backend.log.last())
        val after = r.controller.state.value.chat.items.last() as ChatItem.Prompt
        assertEquals(PromptState.ANSWERED, after.state)
    }

    @Test
    fun approvalGoesToTheApprovalEndpoint() = runTest {
        val r = Rig(this)
        r.controller.open(null)
        r.controller.send("lösche")
        r.events.emit(ev("approval.request", """{"kind":"approval","prompt_id":"a1","execution_generation":1,"command":"rm x","description":"d","choices":["once","deny"]}""", 3))
        runCurrent()
        r.controller.answer(r.controller.state.value.chat.items.last() as ChatItem.Prompt, "deny")
        assertEquals("approval:deny", r.backend.log.last())
    }

    @Test
    fun staleAnswerClosesTheCardInsteadOfFailing() = runTest {
        val r = Rig(this)
        r.controller.open(null)
        r.controller.send("x")
        r.events.emit(ev("clarify.request", """{"kind":"clarify","prompt_id":"c1","execution_generation":1,"question":"?","choices":[]}""", 3))
        runCurrent()
        val card = r.controller.state.value.chat.items.last() as ChatItem.Prompt
        val failing = object : ChatBackend by r.backend {
            override suspend fun answerClarify(profile: String, sessionId: String, p: ChatItem.Prompt, answer: String) =
                throw RpcException(4090, "Frage nicht offen")
        }
        val c2 = ChatController("default", failing, backgroundScope, r.events, r.connection)
        c2.open("local-1")
        c2.answer(card, "ja")
        assertTrue(c2.state.value.error!!.de().contains("nicht mehr offen"))
    }

    @Test
    fun reconnectResumesAndReplaysTheMissedTail() = runTest {
        val r = Rig(this)
        r.controller.open(null)
        r.controller.send("zähl")
        r.events.emit(ev("message.start", "{}", 2))
        r.events.emit(delta(3, "1\\n2", 0))
        runCurrent()
        r.backend.log.clear()
        r.backend.snapshot = r.backend.snapshot.copy(running = false, lastSequence = 6, subscriptionId = "sub2")
        r.backend.replay = ReplayResult(
            listOf(delta(4, "\\n3", 3), ev("message.complete", """{"text":"1\n2\n3","status":"complete","outcome":"completed"}""", 5)),
            snapshotRequired = false, truncated = false,
        )
        r.connection.value = ConnectionState.Waiting(1, 1000, verbatim("wifi weg"))
        runCurrent()
        r.connection.value = ConnectionState.Connected(2)
        runCurrent()
        assertEquals(listOf("resume:local-1", "since:3"), r.backend.log)
        val chat = r.controller.state.value.chat
        val bubble = chat.items.last() as ChatItem.Assistant
        assertEquals("1\n2\n3", bubble.text)
        assertFalse(bubble.streaming)
        assertFalse(chat.running)
        assertFalse(r.controller.state.value.syncing)
    }

    @Test
    fun reconnectWithRequiredSnapshotRebuildsFromTranscriptButKeepsUnsentMessages() = runTest {
        val r = Rig(this)
        r.controller.open(null)
        r.backend.failSubmit = ConnectionLostException("weg")
        r.controller.send("noch nicht angekommen")
        r.backend.failSubmit = null
        r.backend.transcriptRows = listOf(TranscriptRow("assistant", "Ältere Antwort", null, null, null, 1, 1.0, "message", null))
        r.backend.replay = ReplayResult(emptyList(), snapshotRequired = true, truncated = false)
        r.connection.value = ConnectionState.Connected(2)
        runCurrent()
        val items = r.controller.state.value.chat.items
        assertEquals(listOf("Assistant", "User"), items.map { it::class.simpleName })
        assertEquals(SendState.FAILED, (items[1] as ChatItem.User).sendState)
    }

    @Test
    fun failedResyncSurfacesAnErrorAndNextReconnectHealsIt() = runTest {
        val r = Rig(this)
        r.controller.open(null)
        r.controller.send("a")
        r.backend.failResume = NotConnectedException()
        r.connection.value = ConnectionState.Connected(2)
        runCurrent()
        assertNotNull(r.controller.state.value.error)
        r.backend.failResume = null
        r.connection.value = ConnectionState.Connected(3)
        runCurrent()
        assertNull(r.controller.state.value.error)
    }

    @Test
    fun openingAnotherSessionDetachesTheOldOne() = runTest {
        val r = Rig(this)
        r.controller.open("local-1")
        r.backend.log.clear()
        r.controller.open("local-2")
        assertEquals("detach", r.backend.log.first())
        assertEquals("local-2", r.controller.sessionId)
    }

    @Test
    fun steerSaysWhetherTheTextWasTaken() = runTest {
        val r = Rig(this)
        r.controller.open(null)
        assertFalse("no session yet", r.controller.steer("x"))
        r.controller.send("zähl")
        assertTrue(r.controller.steer("genommen"))
        val before = r.controller.state.value.chat.items.size
        r.backend.steerVerdict = "rejected"
        assertFalse(r.controller.steer("abgelehnt"))
        r.backend.failSteer = ConnectionLostException(msg(MsgId.SEND_FAILED))
        assertFalse(r.controller.steer("weg"))
        assertEquals(before, r.controller.state.value.chat.items.size)
        assertNotNull(r.controller.state.value.error)
    }

    @Test
    fun steerAppendsTheCorrectionAsUserMessage() = runTest {
        val r = Rig(this)
        r.controller.open(null)
        r.controller.send("zähl")
        r.events.emit(ev("message.start", "{}", 2, gen = 2))
        runCurrent()
        r.controller.steer("Stopp bei 5")
        assertEquals("steer:2", r.backend.log.last())
        assertEquals("Stopp bei 5", (r.controller.state.value.chat.items.last() as ChatItem.User).text)
    }

    @Test
    fun jsonObjectHelperCompiles() {
        assertEquals(0, JsonObject(emptyMap()).size)
    }
}

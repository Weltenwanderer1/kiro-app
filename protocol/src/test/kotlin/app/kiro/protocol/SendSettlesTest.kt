package app.kiro.protocol

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 0.12: a message must never stay on "Wird gesendet …" once it has arrived (or has not): cancelled caller, late answer of
 * `prompt.submit`, rebuild while it is on its way, a turn that began first, the session that changed its stored id, a deadline.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SendSettlesTest {

    private class Backend : ChatBackend {
        /** The answer of `prompt.submit` is held back until the test completes it (or fails it). */
        var gate: CompletableDeferred<Admission>? = null
        var snapshot = SessionSnapshot("local-1", "stored-1", false, 1, 0, "e1", "sub1", emptyList(), emptyList(), 0)
        var rows = emptyList<TranscriptRow>()
        var replay = ReplayResult(emptyList(), snapshotRequired = true, truncated = false)
        val submitted = mutableListOf<String>() // submission ids, one entry per call

        override suspend fun createSession(profile: String) = snapshot
        override suspend fun resumeSession(profile: String, sessionId: String) = snapshot
        override suspend fun listSessions(profile: String, limit: Int) = emptyList<SessionRow>()
        override suspend fun transcript(profile: String, sessionId: String, limit: Int, cursor: String?) = TranscriptPage(rows, null, true)
        override suspend fun detach(sessionId: String, subscriptionId: String) {}
        override suspend fun submit(profile: String, sessionId: String, text: String, submissionId: String, images: List<StagedImage>, voice: VoiceTurn?, queued: Boolean): Admission {
            submitted += submissionId
            return gate?.await() ?: Admission("adm", "streaming", 1)
        }
        override suspend fun interrupt(profile: String, sessionId: String, generation: Long) {}
        override suspend fun steer(profile: String, sessionId: String, generation: Long, text: String) = "queued"
        override suspend fun answerClarify(profile: String, sessionId: String, p: ChatItem.Prompt, answer: String) {}
        override suspend fun answerApproval(profile: String, sessionId: String, p: ChatItem.Prompt, choice: String) {}
        override suspend fun attachImage(profile: String, sessionId: String, base64: String, filename: String) = StagedImage(filename, "/up/$filename", "image/png")
        override suspend fun attachFile(profile: String, sessionId: String, dataUrl: String, name: String) = StagedFile(name, "/att/$name", "@file:/att/$name")
        override suspend fun eventsSince(profile: String, sessionId: String, lastSeq: Long, epoch: String?) = replay
        override suspend fun modelOptions(profile: String) = ModelCatalog(null, null, emptyList())
        override suspend fun mutate(profile: String, sessionId: String, operation: String, payload: JsonObject, revision: Long, generation: Long, requestId: String): MutateResult =
            throw UnsupportedOperationException()
    }

    private class Rig(test: TestScope, scope: CoroutineScope = test.backgroundScope, deadlineMs: Long = 300_000) {
        val backend = Backend()
        val events = MutableSharedFlow<IncomingFrame.Event>(extraBufferCapacity = 64)
        val connection = MutableStateFlow<ConnectionState>(ConnectionState.Connected(1))
        private var n = 1
        val controller = ChatController(
            "default", backend, scope, events, connection,
            newSubmissionId = { "sub-${n++}" }, sendDeadlineMs = deadlineMs,
        )
        init { controller.attach(); test.runCurrent() }
        val items get() = controller.state.value.chat.items
        val users get() = items.filterIsInstance<ChatItem.User>()
    }

    private fun ev(type: String, seq: Long) = Frames.parse(
        """{"jsonrpc":"2.0","method":"event","params":{"type":"$type","session_id":"local-1","seq":$seq,"execution_generation":2,"replay_epoch":"e1","admission_id":"adm","payload":{}}}""",
    ) as IncomingFrame.Event

    private fun serverUser(text: String, id: Long = 7) = TranscriptRow("user", text, null, null, null, id, id.toDouble(), "message", null)

    @Test
    fun aCallerThatIsCancelledMidSendDoesNotTakeTheMessageWithIt() = runTest {
        val r = Rig(this)
        r.controller.open(null)
        r.backend.gate = CompletableDeferred()
        val caller = launch { r.controller.send("Tuts noch?") }
        runCurrent()
        assertEquals(SendState.SENDING, r.users.single().sendState)
        caller.cancel() // the screen went away (recreated activity, navigation, switch of contact)
        runCurrent()
        assertEquals(SendState.SENDING, r.users.single().sendState) // still on its way, not abandoned
        r.backend.gate!!.complete(Admission("adm-1", "streaming", 1))
        runCurrent()
        assertEquals(SendState.SENT, r.users.single().sendState)
        assertEquals(listOf("sub-1"), r.backend.submitted)
    }

    @Test
    fun aDeliveryThatIsCancelledForGoodLeavesRetryNotAStuckBubble() = runTest {
        val own = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val r = Rig(this, scope = own)
        r.controller.open(null)
        r.backend.gate = CompletableDeferred()
        val caller = launch { runCatching { r.controller.send("Tuts noch?") } }
        runCurrent()
        assertEquals(SendState.SENDING, r.users.single().sendState)
        own.cancel() // the controller's own scope ends (sign-out, server switch)
        runCurrent()
        caller.cancel()
        val u = r.users.single()
        assertEquals(SendState.FAILED, u.sendState)
        assertNotNull(u.error)
    }

    @Test
    fun theTurnStartingOnAnIdleChatProvesArrivalWhileTheAnswerIsStillMissing() = runTest {
        val r = Rig(this)
        r.controller.open(null)
        r.backend.gate = CompletableDeferred()
        launch { r.controller.send("Tuts noch?") }
        runCurrent()
        assertEquals(SendState.SENDING, r.users.single().sendState)
        r.events.emit(ev("message.start", 2))
        runCurrent()
        assertEquals(SendState.SENT, r.users.single().sendState) // no more "Wird gesendet …" next to the answer
        // The late answer changes nothing visible and does not double the message.
        r.backend.gate!!.complete(Admission("adm-1", "streaming", 1))
        runCurrent()
        assertEquals(1, r.users.size)
        assertEquals(SendState.SENT, r.users.single().sendState)
    }

    @Test
    fun aSubmitThatFailsAfterTheTurnStartedDoesNotMakeItFailedOrQueuedAgain() = runTest {
        val r = Rig(this)
        r.controller.open(null)
        r.backend.gate = CompletableDeferred()
        launch { r.controller.send("Tuts noch?") }
        runCurrent()
        r.events.emit(ev("message.start", 2))
        runCurrent()
        r.backend.gate!!.completeExceptionally(ConnectionLostException("weg"))
        runCurrent()
        assertEquals(SendState.SENT, r.users.single().sendState)
        assertNull(r.users.single().error)
    }

    @Test
    fun aTurnThatWasAlreadyRunningDoesNotSettleTheNewMessage() = runTest {
        val r = Rig(this)
        r.controller.open("local-1")
        r.events.emit(ev("message.start", 2)) // someone else's turn is running
        runCurrent()
        r.backend.gate = CompletableDeferred()
        launch { r.controller.send("noch eine") }
        runCurrent()
        r.events.emit(ev("message.start", 3)) // still running: this proves nothing about our message
        runCurrent()
        assertEquals(SendState.SENDING, r.users.single().sendState)
        r.backend.gate!!.complete(Admission("adm-1", "queued", 1))
        runCurrent()
        assertEquals(SendState.QUEUED, r.users.single().sendState)
    }

    @Test
    fun aRebuildWhileSendingShowsTheServerCopyOnceAndNoLocalDouble() = runTest {
        val r = Rig(this)
        r.controller.open(null)
        r.backend.gate = CompletableDeferred()
        launch { r.controller.send("Tuts noch?") }
        runCurrent()
        r.backend.rows = listOf(serverUser("Tuts noch?"))
        r.controller.reload() // "Neu laden"
        runCurrent()
        val u = r.users
        assertEquals(1, u.size)
        assertEquals("h:u:7", u.single().id)
        r.backend.gate!!.complete(Admission("adm-1", "streaming", 1)) // the late answer finds nothing to change
        runCurrent()
        assertEquals(1, r.users.size)
        assertEquals(SendState.SENT, r.users.single().sendState)
    }

    @Test
    fun aRebuildWhileSendingKeepsTheBubbleWhenTheServerHasNoCopyYet() = runTest {
        val r = Rig(this)
        r.controller.open(null)
        r.backend.gate = CompletableDeferred()
        launch { r.controller.send("Tuts noch?") }
        runCurrent()
        r.backend.rows = listOf(serverUser("etwas ganz anderes"))
        r.controller.reload()
        runCurrent()
        assertEquals(listOf("etwas ganz anderes", "Tuts noch?"), r.users.map { it.text })
        assertEquals(SendState.SENDING, r.users.last().sendState) // its delivery is still running
        r.backend.gate!!.complete(Admission("adm-1", "streaming", 1))
        runCurrent()
        assertEquals(SendState.SENT, r.users.last().sendState)
    }

    @Test
    fun theSameSentenceSentTwiceStaysTwoMessagesAfterARebuild() = runTest {
        val r = Rig(this)
        r.controller.open(null)
        r.controller.send("ok") // delivered, shown as SENT
        r.backend.gate = CompletableDeferred()
        launch { r.controller.send("ok") }
        runCurrent()
        r.backend.rows = listOf(serverUser("ok", 7)) // only the first one is stored (so far)
        r.controller.reload()
        runCurrent()
        assertEquals(2, r.users.size)
        assertEquals(listOf(SendState.SENT, SendState.SENDING), r.users.map { it.sendState })
        r.backend.rows = listOf(serverUser("ok", 7), serverUser("ok", 8)) // now both
        r.controller.reload()
        runCurrent()
        assertEquals(listOf("h:u:7", "h:u:8"), r.users.map { it.id })
    }

    @Test
    fun aSessionThatChangedItsStoredIdWhileSendingResolvesOnTheNextSync() = runTest {
        // Context compression rotates the stored session under the same open chat; the app finds the message in the new copy.
        val r = Rig(this)
        r.controller.open("local-1")
        r.backend.gate = CompletableDeferred()
        launch { r.controller.send("Tuts noch?") }
        runCurrent()
        r.backend.snapshot = r.backend.snapshot.copy(storedSessionId = "stored-2", running = true, lastSequence = 9)
        r.backend.rows = listOf(serverUser("Alter Verlauf", 1), serverUser("Tuts noch?", 12))
        r.connection.value = ConnectionState.Connected(2) // the link was renewed meanwhile (as at 07:36)
        runCurrent()
        assertEquals(listOf("Alter Verlauf", "Tuts noch?"), r.users.map { it.text })
        assertTrue(r.users.none { it.sendState == SendState.SENDING })
        r.backend.gate!!.complete(Admission("adm-1", "streaming", 1))
        runCurrent()
        assertEquals(2, r.users.size)
    }

    @Test
    fun anAnswerThatNeverComesEndsAsNotSentWithRetryAfterTheDeadline() = runTest {
        val r = Rig(this, deadlineMs = 5_000)
        r.controller.open(null)
        r.backend.gate = CompletableDeferred() // never completed
        val caller = launch { r.controller.send("Tuts noch?") }
        runCurrent()
        assertEquals(SendState.SENDING, r.users.single().sendState)
        advanceTimeBy(4_000); runCurrent()
        assertEquals(SendState.SENDING, r.users.single().sendState)
        advanceTimeBy(1_500); runCurrent()
        val u = r.users.single()
        assertEquals(SendState.FAILED, u.sendState)
        assertNotNull(u.error)
        assertTrue(caller.isCompleted)
        // Retry with the same submission id once the server answers.
        r.backend.gate = null
        r.controller.retry(u.id)
        assertEquals(SendState.SENT, r.users.single().sendState)
        assertEquals(listOf("sub-1", "sub-1"), r.backend.submitted)
    }
}

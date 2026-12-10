package app.kiro.protocol

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The offline queue (0.5): order, stop at an error, the 12-hour line, no slash commands, no double sending, sign-out. */
@OptIn(ExperimentalCoroutinesApi::class)
class OutboxTest {

    private class Sent(val sessionId: String, val submissionId: String, val text: String)

    private class FakeBackend : ChatBackend {
        val log = mutableListOf<String>()
        val sent = mutableListOf<Sent>()
        var created = 0
        /** Throws for the next submit calls, one entry each (null = let it through). */
        val submitFailures = ArrayDeque<Exception?>()

        private fun snap(id: String, sub: String) = SessionSnapshot(id, id, false, 1, 0, "e1", sub, emptyList(), emptyList(), 0)

        override suspend fun createSession(profile: String): SessionSnapshot { created++; log += "create"; return snap("new-$created", "sub-new-$created") }
        override suspend fun resumeSession(profile: String, sessionId: String): SessionSnapshot { log += "resume:$sessionId"; return snap(sessionId, "sub-$sessionId") }
        override suspend fun listSessions(profile: String, limit: Int) = emptyList<SessionRow>()
        override suspend fun transcript(profile: String, sessionId: String, limit: Int, cursor: String?) = TranscriptPage(emptyList(), null, true)
        override suspend fun detach(sessionId: String, subscriptionId: String) { log += "detach:$sessionId" }
        override suspend fun submit(profile: String, sessionId: String, text: String, submissionId: String, images: List<StagedImage>, voice: VoiceTurn?, queued: Boolean): Admission {
            log += "submit:$text"
            submitFailures.removeFirstOrNull()?.let { throw it }
            sent += Sent(sessionId, submissionId, text)
            return Admission("adm-${sent.size}", "accepted", 1)
        }
        override suspend fun interrupt(profile: String, sessionId: String, generation: Long) = Unit
        override suspend fun steer(profile: String, sessionId: String, generation: Long, text: String) = "queued"
        override suspend fun answerClarify(profile: String, sessionId: String, p: ChatItem.Prompt, answer: String) = Unit
        override suspend fun answerApproval(profile: String, sessionId: String, p: ChatItem.Prompt, choice: String) = Unit
        /** Simulates the heap running out while an image goes over the wire. */
        var oomOnImage = false
        override suspend fun attachImage(profile: String, sessionId: String, base64: String, filename: String): StagedImage {
            if (oomOnImage) throw OutOfMemoryError("test")
            log += "image:$filename"
            return StagedImage(filename, "/up/$filename", "image/jpeg")
        }
        override suspend fun attachFile(profile: String, sessionId: String, dataUrl: String, name: String) =
            StagedFile(name, "/att/$name", "@file:/att/$name").also { log += "file:$name" }
        override suspend fun eventsSince(profile: String, sessionId: String, lastSeq: Long, epoch: String?) = ReplayResult(emptyList(), snapshotRequired = true, truncated = false)
        override suspend fun modelOptions(profile: String) = ModelCatalog(null, null, emptyList())
        override suspend fun mutate(profile: String, sessionId: String, operation: String, payload: JsonObject, revision: Long, generation: Long, requestId: String): MutateResult =
            throw UnsupportedOperationException()
    }

    /** Files "on disk": the bytes are kept as the attachments themselves. */
    private class FakeFiles : OutboxFiles {
        val stored = mutableMapOf<String, List<OutgoingAttachment>>()
        var failStash = false
        var failLoad = false
        var oomLoad = false
        var onLoad: (QueuedAttachment) -> Unit = {}
        override suspend fun stash(messageId: String, attachments: List<OutgoingAttachment>): List<QueuedAttachment> {
            if (failStash) throw java.io.IOException("voll")
            stored[messageId] = attachments
            return attachments.mapIndexed { i, a -> QueuedAttachment(a.displayName, a is OutgoingAttachment.Image, "x/y", "$messageId/$i", "key") }
        }
        override suspend fun load(a: QueuedAttachment): OutgoingAttachment {
            if (failLoad) throw java.io.IOException("weg")
            if (oomLoad) throw OutOfMemoryError("test")
            onLoad(a)
            val (id, i) = a.path.split("/")
            return stored.getValue(id)[i.toInt()]
        }
        override fun delete(messageId: String) { stored.remove(messageId) }
        override fun deleteAll() = stored.clear()
    }

    /** Storage whose writes are visible at once (the production one writes on a background thread). */
    private class MemStorage : OutboxStorage {
        var saved: List<QueuedMessage> = emptyList()
        var saves = 0
        override fun save(items: List<QueuedMessage>) { saved = items; saves++ }
    }

    private val sameThread = java.util.concurrent.Executor { it.run() }

    private inner class Rig(
        scope: TestScope, connected: Boolean, stored: List<QueuedMessage> = emptyList(), val storage: MemStorage = MemStorage(),
        val scheduled: ScheduledStore? = null,
    ) {
        val delivered = mutableListOf<QueuedMessage>()
        val backend = FakeBackend()
        val files = FakeFiles()
        val events = MutableSharedFlow<IncomingFrame.Event>(extraBufferCapacity = 64)
        val connection = MutableStateFlow<ConnectionState>(if (connected) ConnectionState.Connected(1) else ConnectionState.Waiting(1, 1000, verbatim("weg")))
        var now = 1_000_000_000L
        val outbox = Outbox(storage, sameThread).also { it.load(stored) }
        val sentNotices = mutableListOf<Int>()
        private var n = 0
        val controller = ChatController(
            "default", backend, scope.backgroundScope, events, connection,
            outbox = outbox, outboxFiles = files, clock = { now }, onQueueSent = { sentNotices += it },
            newSubmissionId = { "m${++n}" }, scheduled = scheduled, onDelivered = { delivered += it },
        )

        init { controller.attach(); scope.runCurrent() }

        fun goOnline(link: Int = 2, scope: TestScope) { connection.value = ConnectionState.Connected(link); scope.runCurrent() }
        fun goOffline() { connection.value = ConnectionState.Waiting(1, 1000, verbatim("weg")) }
        fun texts() = backend.sent.map { it.text }
    }

    private fun queued(id: String, text: String, at: Long, session: String? = "s1", status: QueueStatus = QueueStatus.WAITING) =
        QueuedMessage(id, "default", session, text, emptyList(), at, status)

    @Test
    fun offlineMessageIsKeptNotSentAndShownAsQueued() = runTest {
        val r = Rig(this, connected = false)
        r.controller.open("s1")
        assertTrue(r.controller.send("Hallo"))
        runCurrent()
        assertTrue("nothing goes to the gateway", r.backend.sent.isEmpty())
        val q = r.controller.queued.value.single()
        assertEquals("Hallo", q.text)
        assertEquals("s1", q.sessionId)
        assertEquals("m1", q.id)
        assertEquals("one bubble only: no red 'not sent' bubble", emptyList<String>(), r.controller.state.value.chat.items.map { it.id })
        assertEquals(listOf(q), r.storage.saved)
    }

    @Test
    fun attachmentsAreStashedFirstAndGoOutWithTheMessage() = runTest {
        val r = Rig(this, connected = false)
        r.controller.open("s1")
        r.controller.send("Foto", listOf(OutgoingAttachment.Image("a.jpg", "QUJD"), OutgoingAttachment.File("b.pdf", "data:application/pdf;base64,QUJD")))
        runCurrent()
        assertEquals(listOf("a.jpg", "b.pdf"), r.controller.queued.value.single().attachments.map { it.displayName })
        r.goOnline(scope = this)
        assertEquals("Foto\n@file:/att/b.pdf", r.backend.sent.single().text)
        assertTrue(r.backend.log.containsAll(listOf("image:a.jpg", "file:b.pdf")))
        assertTrue("files of a sent message are removed", r.files.stored.isEmpty())
    }

    @Test
    fun queuedMessagesGoOutInOrderWhenTheConnectionIsBack() = runTest {
        val r = Rig(this, connected = false)
        r.controller.open("s1")
        r.controller.send("eins"); r.controller.send("zwei"); r.controller.send("drei")
        runCurrent()
        assertEquals(3, r.controller.queued.value.size)
        r.goOnline(scope = this)
        assertEquals(listOf("eins", "zwei", "drei"), r.texts())
        assertTrue(r.outbox.items.value.isEmpty())
        assertTrue(r.controller.queued.value.isEmpty())
        assertEquals(listOf("m1", "m2", "m3"), r.backend.sent.map { it.submissionId })
        assertEquals(listOf(3), r.sentNotices)
        assertEquals(listOf("eins", "zwei", "drei"), r.controller.state.value.chat.items.filterIsInstance<ChatItem.User>().map { it.text })
    }

    @Test
    fun aNewMessageDoesNotOvertakeOnesThatStillWait() = runTest {
        val r = Rig(this, connected = true)
        r.controller.open("s1")
        r.outbox.add(queued("old", "alt", r.now - 1000))
        r.controller.send("neu") // online, but "alt" is still in the queue
        runCurrent()
        assertEquals(listOf("alt", "neu"), r.texts())
    }

    @Test
    fun anErrorStopsTheConversationAndNothingOvertakesUntilItIsThrough() = runTest {
        val r = Rig(this, connected = false)
        r.controller.open("s1")
        r.controller.send("eins"); r.controller.send("zwei")
        runCurrent()
        r.backend.submitFailures += RpcException(5000, "kaputt")
        r.goOnline(scope = this)
        assertTrue("zwei must not be sent before eins", r.backend.sent.isEmpty())
        assertEquals(listOf("submit:eins"), r.backend.log.filter { it.startsWith("submit") })
        assertEquals(listOf("eins", "zwei"), r.outbox.items.value.map { it.text })
        assertEquals(true, r.outbox.items.value.first().error?.de()?.isNotBlank())
        // the retry after the backoff (5 s) sends both, in order
        advanceTimeBy(5_001); runCurrent()
        assertEquals(listOf("eins", "zwei"), r.texts())
        assertTrue(r.outbox.items.value.isEmpty())
    }

    @Test
    fun anErrorInOneChatDoesNotHoldBackAnother() = runTest {
        val r = Rig(this, connected = true)
        r.controller.open("s1")
        r.outbox.add(queued("a", "kaputt-chat", r.now, session = "s2"))
        r.outbox.add(queued("b", "guter-chat", r.now, session = "s1"))
        r.backend.submitFailures += RpcException(5000, "kaputt") // first attempt: s2
        r.controller.attach() // no-op (already attached); kick through a reconnect instead
        r.goOnline(link = 2, scope = this)
        assertEquals(listOf("guter-chat"), r.texts())
        assertEquals(listOf("a"), r.outbox.items.value.map { it.id })
    }

    @Test
    fun aConnectionLossDuringTheSendKeepsTheMessageWithTheSameSubmissionId() = runTest {
        val r = Rig(this, connected = true)
        r.controller.open("s1")
        // the connection breaks on the way, and the first retry fails as well
        r.backend.submitFailures += ConnectionLostException("weg")
        r.backend.submitFailures += ConnectionLostException("immer noch weg")
        assertTrue(r.controller.send("wichtig"))
        runCurrent()
        assertTrue(r.backend.sent.isEmpty())
        assertTrue("the half-sent bubble is gone, the queue shows it", r.controller.state.value.chat.items.isEmpty())
        assertEquals("m1", r.controller.queued.value.single().id)
        advanceTimeBy(5_001); runCurrent() // backoff over, the gateway answers now
        assertEquals("m1", r.backend.sent.single().submissionId)
        assertEquals(listOf("wichtig"), r.texts())
    }

    @Test
    fun aServerRefusalIsNotQueuedButShownAsFailedLikeBefore() = runTest {
        val r = Rig(this, connected = true)
        r.controller.open("s1")
        r.backend.submitFailures += RpcException(4001, "abgelehnt")
        assertFalse(r.controller.send("nope"))
        assertEquals(SendState.FAILED, (r.controller.state.value.chat.items.single() as ChatItem.User).sendState)
        assertTrue(r.outbox.items.value.isEmpty())
    }

    @Test
    fun messagesOlderThanTwelveHoursAreNotSentWithoutAsking() = runTest {
        val r = Rig(this, connected = false)
        r.controller.open("s1")
        r.controller.send("alt")
        runCurrent()
        r.now += Outbox.MAX_AUTO_AGE_MS + 1
        r.controller.send("frisch") // created now, but behind the old one
        runCurrent()
        r.goOnline(scope = this)
        assertTrue("nothing is sent behind an old message", r.backend.sent.isEmpty())
        val items = r.controller.queued.value
        assertEquals(QueueStatus.ASK, items.first { it.text == "alt" }.status)
        // "Senden": the old one goes, then the fresh one behind it
        r.controller.sendQueuedNow(items.first { it.text == "alt" }.id)
        runCurrent()
        assertEquals(listOf("alt", "frisch"), r.texts())
    }

    @Test
    fun exactlyTwelveHoursStillGoesOutByItself() = runTest {
        val r = Rig(this, connected = false)
        r.controller.open("s1")
        r.controller.send("grenze")
        runCurrent()
        r.now += Outbox.MAX_AUTO_AGE_MS
        r.goOnline(scope = this)
        assertEquals(listOf("grenze"), r.texts())
    }

    @Test
    fun discardingAnAskedMessageReleasesTheOnesBehindIt() = runTest {
        val r = Rig(this, connected = true)
        r.controller.open("s1")
        r.outbox.add(queued("alt", "alt", r.now - Outbox.MAX_AUTO_AGE_MS - 5))
        r.outbox.add(queued("neu", "neu", r.now))
        r.goOffline(); r.goOnline(link = 2, scope = this)
        assertTrue(r.backend.sent.isEmpty())
        r.controller.discardQueued("alt")
        r.controller.sendQueuedNow("neu")
        runCurrent()
        assertEquals(listOf("neu"), r.texts())
    }

    @Test
    fun slashCommandsAreNeverQueued() = runTest {
        val r = Rig(this, connected = false)
        r.controller.open("s1")
        val before = r.backend.log.size
        val res = r.controller.command("/status")
        assertEquals(CommandResult.Failed(msg(MsgId.COMMANDS_ONLINE_ONLY)), res)
        assertTrue(r.outbox.items.value.isEmpty())
        assertEquals("not even a catalogue request goes out", before, r.backend.log.size)
        // the app's own /new still works offline, /reset is its alias
        assertEquals(CommandResult.NewChat, r.controller.command("/new"))
        assertEquals(CommandResult.NewChat, r.controller.command("/reset"))
        // a line that is not a command is an ordinary message and queues
        assertEquals(CommandResult.NotACommand, r.controller.command("/ 5 km"))
    }

    @Test
    fun aSentMessageIsGoneFromTheStoredQueueSoARestartDoesNotSendItAgain() = runTest {
        val storage = MemStorage()
        val r = Rig(this, connected = false, storage = storage)
        r.controller.open("s1")
        r.controller.send("einmal")
        runCurrent()
        assertEquals(listOf("einmal"), storage.saved.map { it.text })
        r.goOnline(scope = this)
        assertEquals(listOf("einmal"), r.texts())
        assertTrue("stored queue is empty after the send", storage.saved.isEmpty())
        // "restart": a new queue loaded from what was stored
        val again = Rig(this, connected = true, stored = storage.saved)
        again.controller.open("s1")
        again.goOffline(); again.goOnline(link = 2, scope = this)
        assertTrue(again.backend.sent.isEmpty())
    }

    @Test
    fun aMessageThatWasSentButNotYetRemovedGoesOutAgainWithTheSameId() = runTest {
        // the process died between "gateway accepted" and "queue written": the id is the gateway's idempotency key
        val pending = QueuedMessage("m1", "default", "s1", "doppelt?", emptyList(), 1_000_000_000L - 1000)
        val r = Rig(this, connected = true, stored = listOf(pending))
        r.controller.open("s1")
        r.goOffline(); r.goOnline(link = 2, scope = this)
        assertEquals("m1", r.backend.sent.single().submissionId)
    }

    @Test
    fun aQueueLoadedFromStorageKeepsItsOrderBehindWhatWasQueuedBeforeTheLoad() {
        val storage = MemStorage()
        val ob = Outbox(storage, sameThread)
        ob.add(queued("neu", "neu", 2))
        assertEquals("nothing is written before load", 0, storage.saves)
        ob.load(listOf(queued("alt", "alt", 1)))
        assertEquals(listOf("alt", "neu"), ob.items.value.map { it.id })
        assertEquals(listOf("alt", "neu"), storage.saved.map { it.id })
    }

    @Test
    fun signOutEmptiesTheQueueAndTheStoredCopy() {
        val storage = MemStorage()
        val ob = Outbox(storage, sameThread).also { it.load(emptyList()) }
        ob.add(queued("a", "a", 1)); ob.add(queued("b", "b", 2))
        val dropped = ob.clear()
        assertEquals(listOf("a", "b"), dropped.map { it.id })
        assertTrue(ob.items.value.isEmpty())
        assertTrue(storage.saved.isEmpty())
    }

    @Test
    fun aNewChatQueuedOfflineCreatesOneSessionAndKeepsTheOrder() = runTest {
        val r = Rig(this, connected = false)
        r.controller.open(null)
        r.controller.send("erste"); r.controller.send("zweite")
        runCurrent()
        assertEquals(listOf(null, null), r.outbox.items.value.map { it.sessionId })
        r.goOnline(scope = this)
        assertEquals(1, r.backend.created)
        assertEquals(listOf("erste", "zweite"), r.texts())
        assertEquals(setOf("new-1"), r.backend.sent.map { it.sessionId }.toSet())
        assertEquals("new-1", r.controller.sessionId)
    }

    @Test
    fun aMessageQueuedForAChatThatIsNotOpenAnymoreGoesToThatChat() = runTest {
        val r = Rig(this, connected = false)
        r.controller.open("s1")
        r.controller.send("fuer s1")
        runCurrent()
        r.controller.open("s2") // the user switched chats while offline
        runCurrent()
        assertTrue("the queue of s1 is not shown in s2", r.controller.queued.value.isEmpty())
        r.goOnline(scope = this)
        assertEquals("s1", r.backend.sent.single().sessionId)
        assertTrue(r.backend.log.contains("resume:s1"))
        assertTrue(r.backend.log.contains("detach:s1"))
        assertTrue(r.controller.state.value.chat.items.isEmpty())
    }

    @Test
    fun aFileThatCannotBeStashedKeepsTheOldRedBubble() = runTest {
        val r = Rig(this, connected = false)
        r.controller.open("s1")
        r.files.failStash = true
        r.backend.submitFailures += NotConnectedException() // and the direct try finds no connection either
        assertFalse(r.controller.send("Foto", listOf(OutgoingAttachment.Image("a.jpg", "QUJD"))))
        assertTrue(r.outbox.items.value.isEmpty())
        assertEquals(SendState.FAILED, (r.controller.state.value.chat.items.single() as ChatItem.User).sendState)
    }

    @Test
    fun anUnreadableAttachmentStopsOnlyItsConversationWithAClearReason() = runTest {
        val r = Rig(this, connected = false)
        r.controller.open("s1")
        r.controller.send("Foto", listOf(OutgoingAttachment.Image("a.jpg", "QUJD")))
        runCurrent()
        r.files.failLoad = true
        r.goOnline(scope = this)
        assertTrue(r.backend.sent.isEmpty())
        assertEquals(true, r.outbox.items.value.single().error?.de()?.contains("Anhang"))
    }

    @Test
    fun queuedFilesAreReadAndUploadedOneByOne() = runTest {
        val r = Rig(this, connected = false)
        r.controller.open("s1")
        r.controller.send("Fotos", listOf(OutgoingAttachment.Image("a.jpg", "QUJD"), OutgoingAttachment.Image("b.jpg", "QUJD"), OutgoingAttachment.Image("c.jpg", "QUJD")))
        runCurrent()
        r.files.onLoad = { r.backend.log += "load:${it.displayName}" }
        r.goOnline(scope = this)
        val io = r.backend.log.filter { it.startsWith("load:") || it.startsWith("image:") }
        assertEquals(listOf("load:a.jpg", "image:a.jpg", "load:b.jpg", "image:b.jpg", "load:c.jpg", "image:c.jpg"), io)
        assertEquals(listOf("Fotos"), r.texts())
    }

    @Test
    fun outOfMemoryWhileSendingFromTheQueueIsAMessageNotACrash() = runTest {
        val r = Rig(this, connected = false)
        r.controller.open("s1")
        r.controller.send("Fotos", listOf(OutgoingAttachment.Image("a.jpg", "QUJD")))
        runCurrent()
        r.files.oomLoad = true
        r.goOnline(scope = this)
        assertTrue(r.backend.sent.isEmpty())
        val q = r.outbox.items.value.single()
        assertEquals(TOO_MANY_IMAGES, q.error)
        assertEquals("the message stays in the queue", "Fotos", q.text)
    }

    @Test
    fun outOfMemoryWhileSendingIsAFailedBubbleNotACrash() = runTest {
        val r = Rig(this, connected = true)
        r.controller.open("s1")
        r.backend.oomOnImage = true
        assertFalse(r.controller.send("Foto", listOf(OutgoingAttachment.Image("a.jpg", "QUJD"))))
        val bubble = r.controller.state.value.chat.items.single() as ChatItem.User
        assertEquals(SendState.FAILED, bubble.sendState)
        assertEquals(TOO_MANY_IMAGES, bubble.error)
        // "Erneut senden" works once memory is back.
        r.backend.oomOnImage = false
        r.controller.retry(bubble.id)
        assertEquals(listOf("Foto"), r.texts())
    }

    @Test
    fun voiceTurnsAreNeverQueued() = runTest {
        val r = Rig(this, connected = false)
        r.controller.open("s1")
        r.backend.submitFailures += NotConnectedException()
        assertFalse(r.controller.send("gesprochen", voice = VoiceTurn(interrupted = false)))
        assertTrue(r.outbox.items.value.isEmpty())
    }

    // ---- 0.9.4: scheduled messages arrive in the queue as FORCED messages with their planned time ----

    private fun due(id: String, text: String, plannedFor: Long, session: String? = "s1") =
        QueuedMessage(id, "default", session, text, emptyList(), plannedFor, QueueStatus.FORCED, scheduledForMs = plannedFor)

    @Test
    fun aScheduledMessageThatIsDueWhileOfflineGoesOutWhenTheConnectionIsBackAndIsMarkedLate() = runTest {
        val r = Rig(this, connected = false)
        r.controller.open("s1")
        r.outbox.add(due("t1", "Erinnerung", plannedFor = r.now - 40 * 60_000L))
        r.goOnline(scope = this)
        assertEquals(listOf("Erinnerung"), r.texts())
        assertEquals("the planned id is the gateway's id: a second try cannot run it twice", "t1", r.backend.sent.single().submissionId)
        assertEquals(listOf("t1"), r.delivered.map { it.id })
        assertEquals(r.now - 40 * 60_000L, r.delivered.single().scheduledForMs)
        val bubble = r.controller.state.value.chat.items.filterIsInstance<ChatItem.User>().single()
        assertEquals(true, bubble.note?.de()?.contains("verspätet"))
        assertTrue(r.outbox.items.value.isEmpty())
    }

    @Test
    fun aScheduledMessageThatWaitedLongerThanTwelveHoursIsNotHeldBackForItsAge() = runTest {
        // The ordinary queue asks "Noch senden?" after 12 hours; a planned message waited because the user wanted it to.
        val r = Rig(this, connected = false)
        r.controller.open("s1")
        r.outbox.add(due("t1", "Geburtstag", plannedFor = r.now - Outbox.MAX_AUTO_AGE_MS - 60_000L))
        r.goOnline(scope = this)
        assertEquals(listOf("Geburtstag"), r.texts())
    }

    @Test
    fun aScheduledMessageOnTimeHasNoLateNote() = runTest {
        val r = Rig(this, connected = true)
        r.controller.open("s1")
        r.outbox.add(due("t1", "pünktlich", plannedFor = r.now - 20_000L))
        r.goOffline(); r.goOnline(link = 2, scope = this)
        val note = r.controller.state.value.chat.items.filterIsInstance<ChatItem.User>().single().note
        assertEquals(true, note?.de()?.startsWith("Geplante Nachricht gesendet"))
        assertEquals(false, note?.de()?.contains("verspätet"))
    }

    @Test
    fun aScheduledMessageForAChatThatIsNotOpenGoesToThatChat() = runTest {
        val r = Rig(this, connected = false)
        r.controller.open("s2")
        r.outbox.add(due("t1", "für s1", plannedFor = r.now - 1_000L, session = "s1"))
        r.goOnline(scope = this)
        assertEquals("s1", r.backend.sent.single().sessionId)
        assertEquals(listOf("t1"), r.delivered.map { it.id })
    }

    @Test
    fun anOrdinaryQueuedMessageDoesNotCallTheScheduleHookAsAScheduledOne() = runTest {
        val r = Rig(this, connected = false)
        r.controller.open("s1")
        r.controller.send("gewöhnlich")
        runCurrent()
        r.goOnline(scope = this)
        assertEquals(null, r.delivered.single().scheduledForMs)
        assertEquals(null, r.controller.state.value.chat.items.filterIsInstance<ChatItem.User>().single().note)
    }

    @Test
    fun aHookThatThrowsDoesNotStopTheDelivery() = runTest {
        val backend = FakeBackend()
        val events = MutableSharedFlow<IncomingFrame.Event>(extraBufferCapacity = 64)
        val connection = MutableStateFlow<ConnectionState>(ConnectionState.Connected(1))
        val outbox = Outbox(MemStorage(), sameThread).also { it.load(emptyList()) }
        val c = ChatController(
            "default", backend, backgroundScope, events, connection, outbox = outbox, outboxFiles = FakeFiles(),
            clock = { 1_000_000_000L }, onDelivered = { error("Benachrichtigung kaputt") },
        )
        c.attach(); runCurrent(); c.open("s1")
        outbox.add(due("t1", "geht trotzdem", 999_999_000L))
        connection.value = ConnectionState.Connected(2); runCurrent()
        assertEquals(listOf("geht trotzdem"), backend.sent.map { it.text })
        assertTrue(outbox.items.value.isEmpty())
    }

    @Test
    fun anEmptyNewChatIsKeptWhileAMessageIsPlannedForIt() = runTest {
        val store = ScheduledStore({ }, sameThread).also { it.load(ScheduledState()) }
        val r = Rig(this, connected = true, scheduled = store)
        r.controller.open(null)
        runCurrent()
        val sid = r.controller.scheduleTarget()
        assertEquals("new-1", sid)
        assertEquals("a second call gives the same chat", sid, r.controller.scheduleTarget())
        assertEquals(1, r.backend.created)
        store.add(ScheduledMessage("t1", "default", sid, "später", emptyList(), r.now + 60_000L, r.now))
        // The chat has no content, but a message is planned for it: it is not thrown away (the fake backend would throw on "delete").
        assertFalse(r.controller.discardEmptySession())
        assertEquals(sid, r.controller.sessionId)
    }

    @Test
    fun theNewChatOfAPlannedMessageIsBoundWhenItIsCreatedLater() = runTest {
        val store = ScheduledStore({ }, sameThread).also { it.load(ScheduledState()) }
        val r = Rig(this, connected = false, scheduled = store)
        r.controller.open(null)
        store.add(ScheduledMessage("t1", "default", null, "später", emptyList(), r.now + 60_000L, r.now))
        r.goOnline(scope = this)
        r.controller.send("jetzt") // creates the chat on the server
        runCurrent()
        assertEquals("new-1", store.find("t1")?.sessionId)
    }

    @Test
    fun noConnectionMeansNoSessionYetAndThePlanGoesIntoANewChatLater() = runTest {
        val r = Rig(this, connected = false)
        r.controller.open(null)
        runCurrent()
        assertNull(r.controller.scheduleTarget())
        assertEquals(0, r.backend.created)
    }

    @Test
    fun aChatShownForReadingNeverShowsOrTakesQueuedMessages() = runTest {
        val r = Rig(this, connected = false)
        r.outbox.add(queued("a", "a", r.now, session = null))
        r.controller.open(null)
        runCurrent()
        assertEquals(1, r.controller.queued.value.size)
        r.controller.openReadOnly(SessionRow("tg-1", "Titel", "telegram", 1.0, 1.0, 1, false, "p", null))
        runCurrent()
        assertTrue(r.controller.queued.value.isEmpty())
        assertFalse(r.controller.send("kein Schreiben"))
        assertNull(r.outbox.items.value.firstOrNull { it.text == "kein Schreiben" })
    }
}

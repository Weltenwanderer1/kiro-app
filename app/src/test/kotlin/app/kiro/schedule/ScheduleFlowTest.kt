package app.kiro.schedule

import app.kiro.protocol.MsgId
import app.kiro.protocol.UiText
import app.kiro.protocol.verbatim
import app.kiro.i18n.text
import app.kiro.data.SecureBox
import app.kiro.outbox.EncryptedOutboxStorage
import app.kiro.protocol.Admission
import app.kiro.protocol.ChatBackend
import app.kiro.protocol.ChatController
import app.kiro.protocol.ChatItem
import app.kiro.protocol.ConnectionState
import app.kiro.protocol.IncomingFrame
import app.kiro.protocol.ModelCatalog
import app.kiro.protocol.Outbox
import app.kiro.protocol.OutboxFiles
import app.kiro.protocol.OutgoingAttachment
import app.kiro.protocol.QueuedAttachment
import app.kiro.protocol.QueuedMessage
import app.kiro.protocol.ReplayResult
import app.kiro.protocol.ScheduledState
import app.kiro.protocol.ScheduledStore
import app.kiro.protocol.SchedulePolicy
import app.kiro.protocol.SessionRow
import app.kiro.protocol.SessionSnapshot
import app.kiro.protocol.TranscriptPage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.util.Base64
import java.util.concurrent.Executor

/**
 * The main line of "Senden planen" (0.9.4), with the real pieces (list, file, queue, controller) and only the gateway and Android faked:
 * plan -> it is due -> it arrives in the right session, also when the phone was offline or restarted in between.
 * Not a device test: the alarm itself, Doze and the boot receiver are Android's and are not exercised here.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ScheduleFlowTest {
    private class FakeBox : SecureBox {
        override fun seal(plain: String) = "S1." + Base64.getEncoder().encodeToString(plain.reversed().toByteArray())
        override fun open(blob: String): String? =
            if (!blob.startsWith("S1.")) null else String(Base64.getDecoder().decode(blob.removePrefix("S1."))).reversed()
    }

    private class Sent(val sessionId: String, val submissionId: String, val text: String)

    /** The gateway: records what is submitted; everything else answers with the least that the controller needs. */
    private class Gateway {
        val sent = mutableListOf<Sent>()
        var created = 0
        val backend: ChatBackend = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(ChatBackend::class.java)) { _, m, a ->
            fun snap(id: String) = SessionSnapshot(id, id, false, 1, 0, "e1", "sub-$id", emptyList(), emptyList(), 0)
            when (m.name) {
                "createSession" -> snap("new-${++created}")
                "resumeSession" -> snap(a[1] as String)
                "listSessions" -> emptyList<SessionRow>()
                "transcript" -> TranscriptPage(emptyList(), null, true)
                "detach", "interrupt", "answerClarify", "answerApproval" -> Unit
                "submit" -> {
                    sent += Sent(a[1] as String, a[3] as String, a[2] as String)
                    Admission("adm-${sent.size}", "accepted", 1)
                }
                "eventsSince" -> ReplayResult(emptyList(), snapshotRequired = true, truncated = false)
                "modelOptions" -> ModelCatalog(null, null, emptyList())
                "equals" -> a[0] === this
                "hashCode" -> 1
                "toString" -> "Gateway"
                else -> throw UnsupportedOperationException(m.name)
            }
        } as ChatBackend
    }

    private class NoFiles : OutboxFiles {
        override suspend fun stash(messageId: String, attachments: List<OutgoingAttachment>) = emptyList<QueuedAttachment>()
        override suspend fun load(a: QueuedAttachment): OutgoingAttachment = throw UnsupportedOperationException()
        override fun delete(messageId: String) = Unit
        override fun deleteAll() = Unit
    }

    private class RecordingBackend : ScheduleBackend {
        val armed = mutableListOf<Long?>()
        override fun canScheduleExact() = true
        override fun arm(atMs: Long?) { armed += atMs }
        override fun requestDelivery() = Unit
    }

    private val sameThread = Executor { it.run() }
    private val box = FakeBox()
    private lateinit var dir: File

    @Before fun setUp() { dir = Files.createTempDirectory("schedule-flow").toFile() }
    @After fun tearDown() { dir.deleteRecursively() }

    /** One "run of the app": everything is read from the files in [dir], like after a start. */
    private inner class App(val scope: TestScope, var now: Long, connected: Boolean, val gateway: Gateway = Gateway()) {
        val outboxStorage = EncryptedOutboxStorage(File(dir, "outbox.bin"), box)
        val scheduledStorage = EncryptedScheduledStorage(File(dir, "scheduled.bin"), box)
        val outbox = Outbox(outboxStorage, sameThread).also { it.load(outboxStorage.load()) }
        val store = ScheduledStore(scheduledStorage, sameThread).also { it.load(scheduledStorage.load()) }
        val alarm = RecordingBackend()
        val scheduler = MessageScheduler(store, outbox, NoFiles(), { alarm }, { now }, { "plan-${System.nanoTime()}" }, Dispatchers.Unconfined, syncTimeoutMs = 500)
        val connection = MutableStateFlow<ConnectionState>(if (connected) ConnectionState.Connected(1) else ConnectionState.Waiting(1, 1000, verbatim("weg")))
        val delivered = mutableListOf<QueuedMessage>()
        val events = MutableSharedFlow<IncomingFrame.Event>(extraBufferCapacity = 64)
        val controller = ChatController(
            "default", gateway.backend, scope.backgroundScope, events, connection,
            outbox = outbox, outboxFiles = NoFiles(), clock = { now }, scheduled = store, onDelivered = { delivered += it },
        )

        init { controller.attach(); scope.runCurrent() }

        fun online(link: Int = 2) { connection.value = ConnectionState.Connected(link); scope.runCurrent() }
        fun offline() { connection.value = ConnectionState.Waiting(1, 1000, verbatim("weg")) }
        fun userBubbles() = controller.state.value.chat.items.filterIsInstance<ChatItem.User>()
    }

    @Test fun planThenDueArrivesInTheSessionItWasPlannedIn() = runTest {
        val app = App(this, now = 1_000_000_000L, connected = true)
        app.controller.open("s1")
        runCurrent()
        val session = app.controller.scheduleTarget()
        assertEquals("s1", session)
        val due = app.now + 30 * 60_000L
        assertTrue(app.scheduler.schedule("default", session, "Guten Morgen, Kiro", emptyList(), due) is MessageScheduler.Result.Done)

        // The user goes on with another chat; the plan must not follow them.
        app.controller.open("s2")
        runCurrent()
        assertTrue("nothing goes out before its time", app.gateway.sent.isEmpty())
        assertEquals(due, app.alarm.armed.last())

        app.now = due + 1_500 // the alarm rings
        assertEquals(1, app.scheduler.fireDue().size)
        app.controller.kickOutbox(); runCurrent()

        val sent = app.gateway.sent.single()
        assertEquals("s1", sent.sessionId)
        assertEquals("Guten Morgen, Kiro", sent.text)
        assertTrue(app.outbox.items.value.isEmpty())
        assertTrue(app.store.items.value.isEmpty())
        val outcome = app.delivered.single()
        assertEquals(due, outcome.scheduledForMs)
        assertFalse("1.5 seconds after the time is on time", SchedulePolicy.isLate(due, app.now))
        assertEquals("the alarm is cancelled when nothing is left", null, app.alarm.armed.last())
    }

    @Test fun duringAnOfflineMomentTheMessageWaitsAndGoesOutLateWhenTheConnectionIsBack() = runTest {
        val app = App(this, now = 1_000_000_000L, connected = true)
        app.controller.open("s1"); runCurrent()
        val due = app.now + 10 * 60_000L
        app.scheduler.schedule("default", "s1", "Zahnarzt-Termin", emptyList(), due)
        app.offline()
        app.now = due + 1_000
        app.scheduler.fireDue()
        app.controller.kickOutbox(); runCurrent()
        assertTrue("no connection: nothing lost, nothing sent", app.gateway.sent.isEmpty())
        assertEquals("it waits in the queue, not on the schedule", listOf("Zahnarzt-Termin"), app.outbox.items.value.map { it.text })

        app.now = due + 45 * 60_000L // the phone finds a network 45 minutes late
        app.online(link = 2)
        val sent = app.gateway.sent.single()
        assertEquals("s1", sent.sessionId)
        val d = app.delivered.single()
        assertTrue("45 minutes late is late", SchedulePolicy.isLate(d.scheduledForMs!!, app.now))
        assertEquals(MsgId.SCHEDULED_SENT_LATE, (app.userBubbles().single().note as? UiText.Msg)?.id)
    }

    @Test fun aRestartBetweenPlanningAndTheTimeLosesNothing() = runTest {
        val first = App(this, now = 1_000_000_000L, connected = true)
        first.controller.open("s1"); runCurrent()
        val due = first.now + 3_600_000L
        first.scheduler.schedule("default", "s1", "Überlebt den Neustart", emptyList(), due)

        // "Phone restarts": a new app run reads everything back from the files.
        val second = App(this, now = due + 5_000, connected = true)
        assertEquals(listOf("Überlebt den Neustart"), second.store.items.value.map { it.text })
        second.controller.open("s1"); runCurrent()
        assertEquals("the first thing after the start: look at what is due", 1, second.scheduler.fireDue().size)
        second.controller.kickOutbox(); runCurrent()
        assertEquals("s1", second.gateway.sent.single().sessionId)
    }

    @Test fun aRestartAfterTheMoveButBeforeTheSendKeepsItInTheQueueAndSendsItOnce() = runTest {
        val first = App(this, now = 1_000_000_000L, connected = false)
        first.controller.open("s1"); runCurrent()
        val due = first.now + 1_000
        first.scheduler.schedule("default", "s1", "Nur einmal", emptyList(), due)
        first.now = due + 10
        first.scheduler.fireDue() // in the queue now; no connection
        val id = first.outbox.items.value.single().id

        val second = App(this, now = due + 60_000, connected = false)
        assertTrue("it left the schedule", second.store.items.value.isEmpty())
        assertEquals(listOf(id), second.outbox.items.value.map { it.id })
        second.controller.open("s1"); runCurrent()
        second.online() // the connection comes up: the queue sends by itself
        assertEquals(listOf(id), second.gateway.sent.map { it.submissionId })
        assertEquals("the planned id is the gateway's id: a repeat is recognised there", 1, second.gateway.sent.size)
        assertTrue(second.outbox.items.value.isEmpty())
    }

    @Test fun deletedBeforeItsTimeNothingGoesOut() = runTest {
        val app = App(this, now = 1_000_000_000L, connected = true)
        app.controller.open("s1"); runCurrent()
        val due = app.now + 60_000
        app.scheduler.schedule("default", "s1", "Doch nicht", emptyList(), due)
        val id = app.store.items.value.single().id
        assertTrue(app.scheduler.delete(id))
        app.now = due + 1_000
        assertTrue(app.scheduler.fireDue().isEmpty())
        app.controller.kickOutbox(); runCurrent()
        assertTrue(app.gateway.sent.isEmpty())
        assertEquals(null, app.alarm.armed.last())
        assertEquals("not on disk either", ScheduledState(), EncryptedScheduledStorage(File(dir, "scheduled.bin"), box).load())
    }

    @Test fun anAgentsPlanGoesToThatAgentsChatNotToTheOneOnScreen() = runTest {
        val app = App(this, now = 1_000_000_000L, connected = true)
        app.controller.open("s7"); runCurrent()
        app.scheduler.schedule("default", "s1", "Für s1", emptyList(), app.now + 1_000)
        app.now += 2_000
        app.scheduler.fireDue()
        app.controller.kickOutbox(); runCurrent()
        assertEquals("s1", app.gateway.sent.single().sessionId)
        assertTrue("the chat on screen did not get a bubble of a message for another chat", app.userBubbles().isEmpty())
    }
}

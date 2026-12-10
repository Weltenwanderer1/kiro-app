package app.kiro.schedule

import app.kiro.protocol.verbatim
import org.robolectric.annotation.Config
import org.robolectric.RobolectricTestRunner
import org.junit.runner.RunWith
import app.kiro.data.SecureBox
import app.kiro.protocol.Outbox
import app.kiro.protocol.OutboxFiles
import app.kiro.protocol.OutboxStorage
import app.kiro.protocol.OutgoingAttachment
import app.kiro.protocol.QueueStatus
import app.kiro.protocol.QueuedAttachment
import app.kiro.protocol.QueuedMessage
import app.kiro.protocol.ScheduledMessage
import app.kiro.protocol.ScheduledOutcome
import app.kiro.protocol.ScheduledState
import app.kiro.protocol.ScheduledStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.Base64
import java.util.concurrent.Executor

/** Scheduled messages (0.9.4) without Android: what is kept on disk and what the scheduler does with the list, the queue and the alarm. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ScheduleTest {
    private class FakeBox : SecureBox {
        var broken = false
        override fun seal(plain: String) = "S1." + Base64.getEncoder().encodeToString(plain.reversed().toByteArray())
        override fun open(blob: String): String? =
            if (broken || !blob.startsWith("S1.")) null else String(Base64.getDecoder().decode(blob.removePrefix("S1."))).reversed()
    }

    private class FakeFiles : OutboxFiles {
        val stored = mutableMapOf<String, List<OutgoingAttachment>>()
        var failStash = false
        override suspend fun stash(messageId: String, attachments: List<OutgoingAttachment>): List<QueuedAttachment> {
            if (failStash) throw java.io.IOException("voll")
            stored[messageId] = attachments
            return attachments.mapIndexed { i, a -> QueuedAttachment(a.displayName, a is OutgoingAttachment.Image, "x/y", "$messageId/$i", "key") }
        }
        override suspend fun load(a: QueuedAttachment): OutgoingAttachment = throw UnsupportedOperationException()
        override fun delete(messageId: String) { stored.remove(messageId) }
        override fun deleteAll() = stored.clear()
    }

    private class Backend(var exact: Boolean = true) : ScheduleBackend {
        val armed = mutableListOf<Long?>()
        var deliveries = 0
        override fun canScheduleExact() = exact
        override fun arm(atMs: Long?) { armed += atMs }
        override fun requestDelivery() { deliveries++ }
    }

    private val sameThread = Executor { it.run() }
    private lateinit var dir: File
    private val box = FakeBox()

    @Before fun setUp() { dir = Files.createTempDirectory("schedule-test").toFile() }
    @After fun tearDown() { dir.deleteRecursively() }

    private fun m(id: String, due: Long, text: String = id, session: String? = "s1", files: List<QueuedAttachment> = emptyList()) =
        ScheduledMessage(id, "default", session, text, files, due, 1_700_000_000_000)

    // ---- on disk ----

    @Test fun theScheduleFileRoundTripsAndNeverHoldsPlainText() {
        val file = File(dir, "scheduled.bin")
        val storage = EncryptedScheduledStorage(file, box)
        val state = ScheduledState(
            items = listOf(
                m("a", 2_000, "Geheimer Text mit Umlauten äöü", files = listOf(QueuedAttachment("bild.jpg", true, "image/jpeg", "a/0.enc", "KEY"))),
                m("b", 3_000, "zweite", session = null),
            ),
            sent = listOf(ScheduledOutcome("x", "default", "s1", "Vorschau", 1_000, 1_020, late = true)),
        )
        storage.save(state)
        assertEquals(state, storage.load())
        assertFalse("text must not be readable in the file", file.readText().contains("Geheimer"))
        assertFalse(file.readText().contains("bild.jpg"))
        assertFalse(file.readText().contains("Vorschau"))
    }

    @Test fun nothingPlannedAndNothingSentLeavesNoFile() {
        val file = File(dir, "scheduled.bin")
        val storage = EncryptedScheduledStorage(file, box)
        storage.save(ScheduledState(items = listOf(m("a", 1))))
        assertTrue(file.exists())
        storage.save(ScheduledState())
        assertFalse(file.exists())
        assertEquals(ScheduledState(), storage.load())
    }

    @Test fun aFileThatCannotBeReadIsSetAsideNotOverwrittenAndNotACrash() {
        val file = File(dir, "scheduled.bin")
        val storage = EncryptedScheduledStorage(file, box)
        storage.save(ScheduledState(items = listOf(m("a", 1, "wichtig"))))
        box.broken = true // the key is gone after a restore
        assertEquals(ScheduledState(), storage.load())
        assertTrue("the unreadable file is kept next to it", File(dir, "scheduled.bin.unreadable").exists())
        // the next change writes a new file; the old copy stays
        box.broken = false
        storage.save(ScheduledState(items = listOf(m("b", 2))))
        assertEquals(listOf("b"), storage.load().items.map { it.id })
        assertTrue(File(dir, "scheduled.bin.unreadable").exists())
    }

    @Test fun garbageInsideAValidSealIsAnEmptyListNotACrash() {
        val file = File(dir, "scheduled.bin")
        file.writeText(box.seal("das ist kein json"))
        assertEquals(ScheduledState(), EncryptedScheduledStorage(file, box).load())
    }

    @Test fun anEntryWithoutIdOrTimeIsLeftOutAndTheRestSurvives() {
        val file = File(dir, "scheduled.bin")
        file.writeText(box.seal("""{"v":1,"items":[{"profile":"default","text":"ohne id","due":5},{"id":"ok","profile":"default","text":"gut","due":7,"at":1,"files":[]},{"id":"x","profile":"default","text":"ohne zeit"}]}"""))
        assertEquals(listOf("ok"), EncryptedScheduledStorage(file, box).load().items.map { it.id })
    }

    @Test fun theScheduledTimeOfAQueuedMessageSurvivesTheQueueFile() {
        val file = File(dir, "outbox.bin")
        val storage = app.kiro.outbox.EncryptedOutboxStorage(file, box)
        val q = QueuedMessage("a", "default", "s1", "x", emptyList(), 1, QueueStatus.FORCED, scheduledForMs = 1_234_567L)
        val plain = QueuedMessage("b", "default", "s1", "y", emptyList(), 2)
        storage.save(listOf(q, plain))
        val back = storage.load()
        assertEquals(1_234_567L, back[0].scheduledForMs)
        assertNull("an ordinary queued message stays ordinary", back[1].scheduledForMs)
        assertEquals(QueueStatus.FORCED, back[0].status)
    }

    // ---- the scheduler ----

    private inner class Rig(var now: Long = 1_000_000L, val backend: Backend = Backend(), outboxLoaded: Boolean = true) {
        val files = FakeFiles()
        val saved = mutableListOf<List<QueuedMessage>>()
        val outbox = Outbox(OutboxStorage { saved += it }, sameThread).also { if (outboxLoaded) it.load(emptyList()) }
        val storage = EncryptedScheduledStorage(File(dir, "s-${System.nanoTime()}.bin"), box)
        val store = ScheduledStore(storage, sameThread).also { it.load(ScheduledState()) }
        private var n = 0
        val scheduler = MessageScheduler(store, outbox, files, { backend }, { now }, { "t${++n}" }, Dispatchers.Unconfined, syncTimeoutMs = 300)
    }

    @Test fun planningPutsTheMessageOnTheListSetsTheAlarmAndSaysWhetherItIsExact() = runBlocking {
        val r = Rig()
        val res = r.scheduler.schedule("default", "s1", "  Hallo später ", emptyList(), r.now + 60_000)
        res as MessageScheduler.Result.Done
        assertTrue(res.exact)
        assertEquals("Hallo später", r.store.items.value.single().text)
        assertEquals("s1", r.store.items.value.single().sessionId)
        assertEquals(listOf<Long?>(r.now + 60_000), r.backend.armed)
        assertTrue("it is not in the queue before its time", r.outbox.items.value.isEmpty())
        assertEquals("and on disk", listOf("t1"), r.storage.load().items.map { it.id })
    }

    @Test fun withoutTheExactAlarmPermissionTheAnswerSaysAboutNotExactly() = runBlocking {
        val r = Rig(backend = Backend(exact = false))
        val res = r.scheduler.schedule("default", "s1", "x", emptyList(), r.now + 60_000) as MessageScheduler.Result.Done
        assertFalse(res.exact)
        assertEquals("it is planned all the same", 1, r.store.items.value.size)
    }

    @Test fun aTimeInThePastIsRefusedAndNothingIsKept() = runBlocking {
        val r = Rig()
        assertEquals(MessageScheduler.Result.Past, r.scheduler.schedule("default", "s1", "x", emptyList(), r.now))
        assertEquals(MessageScheduler.Result.Past, r.scheduler.schedule("default", "s1", "x", emptyList(), r.now - 5))
        assertTrue(r.store.items.value.isEmpty())
        assertTrue(r.backend.armed.isEmpty())
    }

    @Test fun anEmptyMessageIsRefused() = runBlocking {
        val r = Rig()
        assertTrue(r.scheduler.schedule("default", "s1", "   ", emptyList(), r.now + 1000) is MessageScheduler.Result.Failed)
        assertTrue(r.store.items.value.isEmpty())
    }

    @Test fun filesAreSecuredWithTheMessageAndAFailureKeepsNothing() = runBlocking {
        val r = Rig()
        val files = listOf(OutgoingAttachment.Image("a.jpg", "QUJD"))
        r.scheduler.schedule("default", "s1", "Foto", files, r.now + 1000)
        assertEquals(listOf("a.jpg"), r.store.items.value.single().attachments.map { it.displayName })
        assertEquals(setOf("t1"), r.files.stored.keys)
        r.files.failStash = true
        assertTrue(r.scheduler.schedule("default", "s1", "Foto 2", files, r.now + 2000) is MessageScheduler.Result.Failed)
        assertEquals(1, r.store.items.value.size)
    }

    @Test fun theAlarmAlwaysPointsAtTheNextMessageAndIsCancelledWhenNothingIsLeft() = runBlocking {
        val r = Rig()
        r.scheduler.schedule("default", "s1", "spät", emptyList(), r.now + 9_000)
        r.scheduler.schedule("default", "s1", "früh", emptyList(), r.now + 3_000)
        assertEquals(listOf<Long?>(r.now + 9_000, r.now + 3_000), r.backend.armed)
        assertTrue(r.scheduler.delete("t2"))
        assertEquals(r.now + 9_000, r.backend.armed.last())
        assertTrue(r.scheduler.delete("t1"))
        assertNull("nothing planned: no alarm", r.backend.armed.last())
    }

    @Test fun changingTheTimeMovesTheAlarmAndRefusesThePast() = runBlocking {
        val r = Rig()
        r.scheduler.schedule("default", "s1", "x", emptyList(), r.now + 5_000)
        assertTrue(r.scheduler.reschedule("t1", r.now + 20_000) is MessageScheduler.Result.Done)
        assertEquals(r.now + 20_000, r.store.find("t1")?.dueAtMs)
        assertEquals(r.now + 20_000, r.backend.armed.last())
        assertEquals(MessageScheduler.Result.Past, r.scheduler.reschedule("t1", r.now - 1))
        assertEquals("the old time stays", r.now + 20_000, r.store.find("t1")?.dueAtMs)
        assertTrue(r.scheduler.reschedule("weg", r.now + 1000) is MessageScheduler.Result.Failed)
    }

    @Test fun deletingBeforeTheTimeRemovesTheMessageAndItsFilesAndItNeverGoesOut() = runBlocking {
        val r = Rig()
        r.scheduler.schedule("default", "s1", "Foto", listOf(OutgoingAttachment.Image("a.jpg", "QUJD")), r.now + 1_000)
        assertTrue(r.scheduler.delete("t1"))
        assertFalse("a second delete finds nothing", r.scheduler.delete("t1"))
        assertTrue(r.files.stored.isEmpty())
        r.now += 5_000
        assertTrue(r.scheduler.fireDue().isEmpty())
        assertTrue(r.outbox.items.value.isEmpty())
    }

    @Test fun whatIsDueMovesIntoTheQueueForcedWithItsPlannedTimeAndKeepsItsChatAndOrder() = runBlocking {
        val r = Rig()
        r.scheduler.schedule("default", "s2", "zweite", emptyList(), r.now + 2_000)
        r.scheduler.schedule("default", "s1", "erste", emptyList(), r.now + 1_000)
        r.scheduler.schedule("default", "s1", "später", emptyList(), r.now + 99_000)
        r.now += 2_500
        val moved = r.scheduler.fireDue()
        assertEquals(listOf("erste", "zweite"), moved.map { it.text })
        val q = r.outbox.items.value
        assertEquals(listOf("erste", "zweite"), q.map { it.text })
        assertEquals(listOf("s1", "s2"), q.map { it.sessionId })
        assertTrue(q.all { it.status == QueueStatus.FORCED })
        assertEquals(listOf<Long?>(1_000_000L + 1_000, 1_000_000L + 2_000), q.map { it.scheduledForMs })
        assertEquals("the id is the gateway's id", listOf("t2", "t1"), q.map { it.id })
        assertEquals("only the future one is left", listOf("später"), r.store.items.value.map { it.text })
        assertEquals("and the queue is on disk before the list gave them up", listOf("erste", "zweite"), r.saved.last().map { it.text })
    }

    @Test fun nothingDueMeansNothingMoves() = runBlocking {
        val r = Rig()
        r.scheduler.schedule("default", "s1", "x", emptyList(), r.now + 60_000)
        assertTrue(r.scheduler.fireDue().isEmpty())
        assertTrue(r.outbox.items.value.isEmpty())
        assertEquals(1, r.store.items.value.size)
    }

    @Test fun aQueueThatIsNotReadableYetKeepsEverythingOnTheListForTheNextTry() = runBlocking {
        val r = Rig(outboxLoaded = false)
        r.scheduler.schedule("default", "s1", "x", emptyList(), r.now + 1_000)
        r.now += 2_000
        assertTrue("the move is not confirmed, so nothing is dropped", r.scheduler.fireDue().isEmpty())
        assertEquals(listOf("x"), r.store.items.value.map { it.text })
        r.outbox.load(emptyList()) // the queue is read now; the next try goes through
        assertEquals(listOf("x"), r.scheduler.fireDue().map { it.text })
        assertTrue(r.store.items.value.isEmpty())
        assertEquals(listOf("x"), r.outbox.items.value.map { it.text })
    }

    @Test fun aMessageThatIsInBothPlacesAfterACrashIsNotDuplicated() = runBlocking {
        // The process died after the queue was written but before the list was: on the next start it is in both.
        val r = Rig()
        r.scheduler.schedule("default", "s1", "einmal", emptyList(), r.now + 1_000)
        r.outbox.add(QueuedMessage("t1", "default", "s1", "einmal", emptyList(), r.now, QueueStatus.FORCED, scheduledForMs = r.now + 1_000))
        r.now += 2_000
        r.scheduler.fireDue()
        assertEquals(listOf("t1"), r.outbox.items.value.map { it.id })
        assertTrue(r.store.items.value.isEmpty())
    }

    @Test fun sendNowGoesIntoTheQueueAsAnOrdinaryForcedMessage() = runBlocking {
        val r = Rig()
        r.scheduler.schedule("default", "s1", "gleich", emptyList(), r.now + 600_000)
        assertTrue(r.scheduler.sendNow("t1"))
        val q = r.outbox.items.value.single()
        assertEquals("gleich", q.text)
        assertEquals(QueueStatus.FORCED, q.status)
        assertNull("not marked as planned: it is not late, it is now", q.scheduledForMs)
        assertTrue(r.store.items.value.isEmpty())
        assertNull("no alarm for it any more", r.backend.armed.last())
        assertFalse(r.scheduler.sendNow("t1"))
    }

    @Test fun editTakesTheMessageOffTheListAndKeepsItsFilesUntilTheyAreReleased() = runBlocking {
        val r = Rig()
        r.scheduler.schedule("default", "s1", "Foto", listOf(OutgoingAttachment.Image("a.jpg", "QUJD")), r.now + 1_000)
        val taken = r.scheduler.take("t1")
        assertEquals("Foto", taken?.text)
        assertTrue(r.store.items.value.isEmpty())
        assertEquals("the files are still there to be restored", setOf("t1"), r.files.stored.keys)
        r.scheduler.releaseFiles("t1")
        assertTrue(r.files.stored.isEmpty())
        assertNull(r.scheduler.take("t1"))
    }

    @Test fun anOverdueMessageThatCouldNotMoveIsTriedAgainInHalfAMinuteNotInALoop() = runBlocking {
        val r = Rig()
        r.scheduler.schedule("default", "s1", "x", emptyList(), r.now + 1_000)
        r.now += 5_000
        r.scheduler.rearm()
        assertEquals(r.now + MessageScheduler.RETRY_MS, r.backend.armed.last())
    }

    @Test fun signOutEmptiesTheListDeletesTheFilesAndCancelsTheAlarm() = runBlocking {
        val r = Rig()
        r.scheduler.schedule("default", "s1", "Foto", listOf(OutgoingAttachment.Image("a.jpg", "QUJD")), r.now + 1_000)
        assertEquals(listOf("t1"), r.scheduler.clearAll().map { it.id })
        assertTrue(r.store.items.value.isEmpty())
        assertTrue(r.files.stored.isEmpty())
        assertNull(r.backend.armed.last())
    }

    @Test fun hasUndeliveredSeesOnlyScheduledMessagesThatWaitWithoutAnError() = runBlocking {
        val r = Rig()
        assertFalse(r.scheduler.hasUndelivered())
        r.outbox.add(QueuedMessage("o", "default", "s1", "gewöhnlich", emptyList(), 1))
        assertFalse(r.scheduler.hasUndelivered())
        r.outbox.add(QueuedMessage("p", "default", "s1", "geplant", emptyList(), 1, QueueStatus.FORCED, scheduledForMs = 5))
        assertTrue(r.scheduler.hasUndelivered())
        r.outbox.update("p") { it.copy(error = verbatim("abgelehnt")) }
        assertFalse("a refused one does not keep the worker busy", r.scheduler.hasUndelivered())
    }
}

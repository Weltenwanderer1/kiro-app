package app.kiro

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import app.kiro.attach.DraftAttachment
import app.kiro.attach.Prepared
import app.kiro.data.Settings
import app.kiro.protocol.ChatBackend
import app.kiro.protocol.ConnectionState
import app.kiro.protocol.IncomingFrame
import app.kiro.protocol.Outbox
import app.kiro.protocol.OutboxFiles
import app.kiro.protocol.OutgoingAttachment
import app.kiro.protocol.QueuedAttachment
import app.kiro.protocol.QueuedMessage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy

/** "Bearbeiten" of a queued message: back into the composer with its files, out of the queue. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class OutboxHubTest {
    private val backend = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(ChatBackend::class.java)) { _, m, _ -> throw UnsupportedOperationException(m.name) } as ChatBackend

    private class Files : OutboxFiles {
        val deleted = mutableListOf<String>()
        override suspend fun stash(messageId: String, attachments: List<OutgoingAttachment>) = emptyList<QueuedAttachment>()
        override suspend fun load(a: QueuedAttachment): OutgoingAttachment = throw UnsupportedOperationException()
        override fun delete(messageId: String) { deleted += messageId }
        override fun deleteAll() = Unit
    }

    @Test fun editTakesTheMessageOutOfTheQueueAndIntoTheComposer() = runTest(UnconfinedTestDispatcher()) {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val outbox = Outbox({ }, { it.run() }).also { it.load(emptyList()) }
        val files = Files()
        val a = QueuedAttachment("plan.pdf", false, "application/pdf", "m1/0.enc", "k")
        val broken = QueuedAttachment("kaputt.pdf", false, "application/pdf", "m1/1.enc", "k")
        outbox.add(QueuedMessage("m1", "default", "s1", "Mein Text", listOf(a, broken), 1L))
        val hub = ChatHub(
            backend, MutableSharedFlow<IncomingFrame.Event>(), MutableStateFlow<ConnectionState>(ConnectionState.Idle), backgroundScope, Settings(ctx),
            outbox = outbox, outboxFiles = files,
            restoreFile = { q -> if (q === broken) error("weg") else DraftAttachment("d1", "/x/${q.displayName}", q.displayName, q.mime) },
        )
        hub.setDraftText("default", "Schon da")
        hub.editQueued("default", "m1")
        val d = hub.draft("default").value
        assertEquals("Schon da\nMein Text", d.text)
        assertEquals("a file that cannot be restored does not cost the text", listOf("plan.pdf"), d.attachments.map { it.displayName })
        assertTrue(outbox.items.value.isEmpty())
        assertEquals(listOf("m1"), files.deleted)
    }

    @Test fun editOfAMessageThatIsGoneChangesNothing() = runTest(UnconfinedTestDispatcher()) {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val hub = ChatHub(backend, MutableSharedFlow(), MutableStateFlow<ConnectionState>(ConnectionState.Idle), backgroundScope, Settings(ctx), outbox = Outbox({ }, { it.run() }), outboxFiles = Files())
        hub.editQueued("default", "gibt-es-nicht")
        assertEquals(Draft(), hub.draft("default").value)
    }

    // ---- 0.14.3: text is never lost on the way out of the composer ----

    private val photo = DraftAttachment("p1", "/x/a.jpg", "a.jpg", "image/jpeg")

    private fun hubOn(scope: kotlinx.coroutines.CoroutineScope, outbox: Outbox) = ChatHub(
        backend, MutableSharedFlow(), MutableStateFlow<ConnectionState>(ConnectionState.Idle), scope,
        Settings(ApplicationProvider.getApplicationContext<Context>()), outbox = outbox, outboxFiles = Files(),
    )

    @Test fun aDraftWhosePhotosCannotBePreparedComesBackInFrontOfWhatWasWrittenSince() = runTest(UnconfinedTestDispatcher()) {
        val hub = hubOn(backgroundScope, Outbox({ }, { it.run() }).also { it.load(emptyList()) })
        hub.setDraftText("default", "Look")
        hub.addAttachment("default", photo)
        val gate = CompletableDeferred<Prepared>()
        var why: String? = null
        hub.sendDraft("default", { gate.await() }, { error("not sent, nothing to clean up") }) { why = it }
        assertEquals(Draft(), hub.draft("default").value)
        hub.setDraftText("default", "next")
        gate.complete(Prepared.Failed("unreadable"))
        assertEquals(Draft("Look\nnext", listOf(photo)), hub.draft("default").value)
        assertEquals("unreadable", why)
    }

    @Test fun aDraftIsBackWhenTheHubEndsWhileItsPhotosArePrepared() = runTest(UnconfinedTestDispatcher()) {
        val own = kotlinx.coroutines.CoroutineScope(UnconfinedTestDispatcher(testScheduler) + kotlinx.coroutines.SupervisorJob())
        val hub = hubOn(own, Outbox({ }, { it.run() }).also { it.load(emptyList()) })
        hub.setDraftText("default", "Look")
        hub.addAttachment("default", photo)
        hub.sendDraft("default", { CompletableDeferred<Prepared>().await() }, { }) { }
        own.cancel()
        assertEquals(Draft("Look", listOf(photo)), hub.draft("default").value)
    }

    @Test fun aPreparedDraftIsSentAndItsStagedFilesAreCleaned() = runTest(UnconfinedTestDispatcher()) {
        val outbox = Outbox({ }, { it.run() }).also { it.load(emptyList()) }
        val hub = hubOn(backgroundScope, outbox) // offline: a sent message is in the queue
        hub.setDraftText("default", "Look")
        hub.addAttachment("default", photo)
        val cleaned = mutableListOf<String>()
        hub.sendDraft("default", { Prepared.Ok(emptyList()) }, { cleaned += it.id }) { error("no failure: $it") }
        assertEquals("Look", outbox.items.value.single().text)
        assertEquals(listOf("p1"), cleaned)
        assertEquals(Draft(), hub.draft("default").value)
    }

    @Test fun aCorrectionThatIsNotTakenIsBackInTheComposer() = runTest(UnconfinedTestDispatcher()) {
        val hub = hubOn(backgroundScope, Outbox({ }, { it.run() }).also { it.load(emptyList()) })
        hub.setDraftText("default", "Stop at 5")
        hub.steerDraft("default") // no session: nobody can take it
        assertEquals("Stop at 5", hub.draft("default").value.text)
    }
}

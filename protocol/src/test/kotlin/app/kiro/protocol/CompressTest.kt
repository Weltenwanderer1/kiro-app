package app.kiro.protocol

import kotlinx.coroutines.ExperimentalCoroutinesApi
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
import org.junit.Assert.assertTrue
import org.junit.Test

/** `/compress` (0.9.5): `session.mutate` `compress`, with the answers the real gateway gave (fixture 25). */
@OptIn(ExperimentalCoroutinesApi::class)
class CompressTest {
    private val fixture = Recording("25_session_compress").calls("session.mutate").filter { it.params.str("operation") == "compress" }
    private val preview = fixture[0]
    private val withFocus = fixture[1]
    private val plain = fixture[2]

    private fun result(call: RecordedCall) = CompressResult.parse(call.result!!)

    // ---- catalogue and request --------------------------------------------------------------------------------------------

    @Test
    fun compressIsOfferedWithoutACatalogueAndCompactIsItsAlias() {
        val c = SlashCatalog.EMPTY
        assertTrue("/compress" in c.offered.map { it.name })
        assertEquals("compress", c.canonical("compact"))
        assertTrue(c.isKnown("compact"))
        assertEquals(SlashCatalog.COMPRESS, c.find("COMPACT"))
    }

    @Test
    fun payloadIsEmptyWithoutAnArgumentAndCarriesTheRawTextAsFocus() {
        assertEquals(plain.params.obj("payload"), Rpc.compressPayload(""))
        assertEquals(plain.params.obj("payload"), Rpc.compressPayload("   "))
        assertEquals(withFocus.params.obj("payload"), Rpc.compressPayload("Passwort"))
        assertEquals(preview.params.obj("payload"), Rpc.compressPayload("--preview"))
        assertEquals("here 4 Rezepte", Rpc.compressPayload(" here 4 Rezepte ").str("focus"))
    }

    // ---- texts ------------------------------------------------------------------------------------------------------------

    @Test
    fun theRealAnswersBecomeShortGermanLines() {
        assertEquals("Komprimiert: 16 → 6 Nachrichten, ca. 77k → 29k Tokens", (result(withFocus).text()).de())
        assertEquals("Komprimiert: 6 → 2 Nachrichten, ca. 29k → 971 Tokens", (result(plain).text()).de())
        assertEquals("Vorschau, nichts geändert: 16 von 16 Nachrichten würden komprimiert (ca. 77k Tokens im Kontext)", (result(preview).text()).de())
    }

    @Test
    fun tooShortAbortedAndRefusedSayWhatHappened() {
        fun summary(noop: Boolean = false, aborted: Boolean = false, grow: Boolean = false) = buildJsonObject {
            put("operation", "compress")
            put("summary", buildJsonObject { put("noop", noop); put("aborted", aborted); put("refused_would_grow", grow) })
        }
        assertEquals("Nichts zu komprimieren, das Gespräch ist noch kurz", (CompressResult.parse(summary(noop = true)).text()).de())
        assertEquals(CompressResult.Noop, CompressResult.parse(buildJsonObject { put("status", "noop") }))
        assertTrue(CompressResult.parse(summary(aborted = true)).text().de().startsWith("Komprimieren abgebrochen"))
        assertTrue(CompressResult.parse(summary(grow = true)).text().de().startsWith("Nicht komprimiert"))
        // a shape we do not know still gives a plain line, never a crash
        assertEquals("Komprimiert", (CompressResult.parse(JsonObject(emptyMap())).text()).de())
    }

    // ---- the controller ---------------------------------------------------------------------------------------------------

    private class CompressBackend : StubBackend() {
        class Call(val payload: JsonObject, val revision: Long, val generation: Long)
        val calls = mutableListOf<Call>()
        val script = ArrayDeque<Any>()
        override suspend fun mutate(profile: String, sessionId: String, operation: String, payload: JsonObject, revision: Long, generation: Long, requestId: String): MutateResult {
            assertEquals("compress", operation)
            calls += Call(payload, revision, generation)
            when (val next = script.removeFirstOrNull()) {
                is Exception -> throw next
                is MutateResult -> return next
                else -> error("no scripted answer")
            }
        }
    }

    private class Rig(scope: TestScope) {
        val backend = CompressBackend()
        val events = MutableSharedFlow<IncomingFrame.Event>(extraBufferCapacity = 64)
        val connection = MutableStateFlow<ConnectionState>(ConnectionState.Connected(1))
        private var n = 1
        val controller = ChatController("default", backend, scope.backgroundScope, events, connection, newSubmissionId = { "sub-${n++}" })
        init { controller.attach(); scope.runCurrent() }
        val items get() = controller.state.value.chat.items
        fun answer(call: RecordedCall) = backend.script.add(
            MutateResult(call.result!!.long("revision") ?: 0, call.result.long("execution_generation") ?: 0, "compress", null, null, null, CompressResult.parse(call.result)),
        )
    }

    @Test
    fun commandCompressRunsTheMutateWithoutFocusAndShowsOneLine() = runTest {
        val r = Rig(this)
        r.controller.open("local-1")
        r.answer(plain)
        assertEquals(CommandResult.Handled, r.controller.command("/compress"))
        assertEquals(1, r.backend.calls.size)
        assertEquals(JsonObject(emptyMap()), r.backend.calls[0].payload)
        val line = r.items.last() as ChatItem.System
        assertEquals("Komprimiert: 6 → 2 Nachrichten, ca. 29k → 971 Tokens", line.text.de())
        assertFalse(line.isError)
        assertTrue(r.backend.submitted.isEmpty()) // never a prompt
        assertEquals("local-1", r.controller.sessionId) // same chat afterwards
        assertEquals(11L, r.controller.state.value.chat.revision) // the new fence is taken over
    }

    @Test
    fun theAliasPassesTheTopicOnAsFocus() = runTest {
        val r = Rig(this)
        r.controller.open("local-1")
        r.answer(withFocus)
        assertEquals(CommandResult.Handled, r.controller.command("/compact Passwort"))
        assertEquals("Passwort", r.backend.calls.single().payload.str("focus"))
        assertEquals("Komprimiert: 16 → 6 Nachrichten, ca. 77k → 29k Tokens", ((r.items.last() as ChatItem.System).text).de())
    }

    @Test
    fun previewShowsTheLinesAndChangesNothing() = runTest {
        val r = Rig(this)
        r.controller.open("local-1")
        r.answer(preview)
        assertEquals(CommandResult.Handled, r.controller.command("/compress --preview"))
        assertEquals("--preview", r.backend.calls.single().payload.str("focus"))
        assertTrue((r.items.last() as ChatItem.System).text.de().startsWith("Vorschau, nichts geändert"))
    }

    @Test
    fun whileKiroAnswersNothingIsSentAndTheLineGoesBackToTheComposer() = runTest {
        val r = Rig(this)
        r.backend.snapshot = r.backend.snapshot.copy(running = true)
        r.controller.open("local-1")
        assertEquals(CommandResult.Failed(msg(MsgId.COMPRESS_BUSY)), r.controller.command("/compress"))
        assertEquals(CommandResult.Failed(msg(MsgId.COMPRESS_BUSY)), r.controller.compress())
        assertTrue(r.backend.calls.isEmpty())
        assertTrue(r.items.isEmpty())
    }

    @Test
    fun aChatWithoutASessionHasNothingToCompress() = runTest {
        val r = Rig(this)
        r.controller.open(null)
        assertEquals(CommandResult.Handled, r.controller.compress())
        assertEquals("Nichts zu komprimieren, das Gespräch ist noch kurz", ((r.items.single() as ChatItem.System).text).de())
        assertTrue(r.backend.calls.isEmpty())
        assertTrue(r.backend.log.none { it == "create" }) // no session just to say that
    }

    @Test
    fun anErrorIsAnUnderstandableLineNeverInternalError() = runTest {
        val r = Rig(this)
        r.controller.open("local-1")
        r.backend.script.add(RpcException(5000, "internal error", null))
        assertEquals(CommandResult.Handled, r.controller.command("/compress"))
        val a = r.items.last() as ChatItem.System
        assertTrue(a.isError)
        assertFalse(a.text.de().contains("internal error", ignoreCase = true))
        assertTrue(a.text.de().startsWith("Komprimieren fehlgeschlagen"))

        r.backend.script.add(RpcException(4001, "--aggressive is not supported here", null))
        r.controller.command("/compress --aggressive")
        assertEquals("Komprimieren nicht möglich: --aggressive is not supported here", ((r.items.last() as ChatItem.System).text).de())

        r.backend.script.add(NotConnectedException("offline"))
        r.controller.compress()
        assertEquals("Keine Verbindung – Komprimieren fehlgeschlagen", ((r.items.last() as ChatItem.System).text).de())
    }
}

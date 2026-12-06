package app.kiro.protocol

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The "Gespräche" list, the Telegram read-only view and the server restart (fixtures 16, 20, 21 from the real gateway). */
@OptIn(ExperimentalCoroutinesApi::class)
class SessionBrowserTest {

    private fun rowsOf(fixture: String, nth: Int = 0): Pair<List<SessionRow>, String?> {
        val r = Recording(fixture).calls("session.list")[nth].result!!
        return r.arr("sessions")!!.map { SessionRow.parse(it as JsonObject) } to r.str("next_cursor")
    }

    private fun row(id: String, source: String?, at: Double, title: String = "T $id") = SessionRow(id, title, source, at, at, 3, false, "vorschau", "antwort")

    /** Serves pages from a list; records the cursors it was asked with and the mutations. */
    private class PagedBackend(val pages: List<List<SessionRow>>, val live: List<SessionRow> = emptyList()) : StubBackend() {
        val asked = mutableListOf<String?>()
        var liveCalls = 0
        var failLive: Exception? = null
        val mutations = mutableListOf<String>()
        var conflictOnce: RpcException? = null
        var failList: Exception? = null

        override suspend fun listSessionsPage(profile: String, limit: Int, cursor: String?): SessionPage {
            failList?.let { throw it }
            asked += cursor
            val i = cursor?.removePrefix("c")?.toInt() ?: 0
            return SessionPage(pages[i], if (i + 1 < pages.size) "c${i + 1}" else null)
        }

        override suspend fun listLiveSessions(profile: String, limit: Int): List<SessionRow> {
            liveCalls++
            failLive?.let { throw it }
            return live
        }

        override suspend fun mutate(profile: String, sessionId: String, operation: String, payload: JsonObject, revision: Long, generation: Long, requestId: String): MutateResult {
            mutations += "$operation:$sessionId:$revision/$generation"
            conflictOnce?.let { conflictOnce = null; throw it }
            return MutateResult(revision + 1, generation, operation, null, null, null)
        }
    }

    // ---- the real list -------------------------------------------------------------------------------------------------

    @Test
    fun theRealListParsesWithOriginsAndTheServerPagesIt() {
        val (rows, cursor) = rowsOf("20_sessions_paging")
        assertEquals(30, rows.size)
        assertNotNull(cursor) // `next_cursor` is the server's paging
        val sources = rows.map { it.source }.toSet()
        assertTrue("telegram" in sources && "cron" in sources && "local" in sources)
        val tg = rows.first { it.isTelegram }
        assertEquals("Telegram", tg.originLabel)
        assertFalse(tg.isOwn)
        assertEquals("Automatisch", rows.first { it.isAutomatic }.originLabel)
        assertEquals("App", rows.first { it.source == "local" }.originLabel)
        assertTrue(rows.first { it.source == "local" }.isOwn)
    }

    @Test
    fun cronRunsAreHiddenUntilTheSwitchIsOn() = runTest {
        val (page1, _) = rowsOf("20_sessions_paging", 0)
        val b = SessionBrowser("default", PagedBackend(listOf(page1)))
        b.refresh()
        val s = b.state.value
        assertTrue(s.loaded)
        assertTrue(s.rows.any { it.isAutomatic })
        assertTrue(s.visible.none { it.isAutomatic })
        b.setShowAutomatic(true)
        assertTrue(b.state.value.visible.any { it.isAutomatic })
        assertEquals(page1.size, b.state.value.visible.size)
    }

    @Test
    fun newestComesFirstAndTelegramStaysInTheList() = runTest {
        val b = SessionBrowser("default", PagedBackend(listOf(listOf(row("a", "local", 10.0), row("b", "telegram", 30.0), row("c", "gui", 20.0)))))
        b.refresh()
        assertEquals(listOf("b", "c", "a"), b.state.value.visible.map { it.id })
    }

    // ---- open (live) sessions ------------------------------------------------------------------------------------------

    @Test
    fun theRealLiveListParsesAndTheRequestIsLivePickerWithoutCursor() {
        val (live, cursor) = rowsOf("22_sessions_live", 0)
        assertEquals(4, live.size)
        assertNull(cursor) // the live feed has no paging
        assertTrue(live.count { it.source == "local" && it.isOwn } == 3)
        assertTrue(live.all { it.id.isNotBlank() })
        val p = Rpc.sessionListLive("default", 50)
        assertEquals("live", (p["scope"] as kotlinx.serialization.json.JsonPrimitive).content)
        assertEquals("true", (p["picker"] as kotlinx.serialization.json.JsonPrimitive).content)
        assertEquals("50", (p["limit"] as kotlinx.serialization.json.JsonPrimitive).content)
        assertFalse(p.containsKey("cursor"))
    }

    @Test
    fun openChatsAreMergedWithTheStoredPageEachOnceAndTheLiveRowWins() = runTest {
        val stored = listOf(row("s1", "local", 50.0), row("shared", "telegram", 40.0, title = "alt"), row("s2", "cron", 30.0))
        val live = listOf(row("open1", "local", 90.0), row("shared", "telegram", 45.0, title = "neu"))
        val b = SessionBrowser("default", PagedBackend(listOf(stored), live))
        b.refresh()
        val s = b.state.value
        assertEquals(listOf("open1", "s1", "shared", "s2"), s.rows.map { it.id }) // sorted by sortKey: 90, 50, 45 (live), 30
        assertEquals("neu", s.rows.first { it.id == "shared" }.title)
        assertEquals(s.rows.size, s.rows.map { it.id }.toSet().size)
        assertNull(s.error)
        assertTrue(s.rows.first { it.id == "open1" }.isOwn) // rename/delete rules apply to live local rows too
    }

    @Test
    fun loadMoreNeverBringsAnOpenChatBackAsADuplicate() = runTest {
        val p1 = (1..14).map { row("a$it", "local", 100.0 - it) }
        val p2 = listOf(row("open1", "local", 10.0, title = "stale"), row("b1", "local", 5.0))
        val be = PagedBackend(listOf(p1, p2), live = listOf(row("open1", "local", 200.0, title = "frisch")))
        val b = SessionBrowser("default", be)
        b.refresh()
        assertEquals(15, b.state.value.rows.size)
        b.loadMore()
        assertEquals(1, be.liveCalls) // paging stays stored-only
        assertEquals(listOf<String?>(null, "c1"), be.asked)
        val ids = b.state.value.rows.map { it.id }
        assertEquals(16, ids.size)
        assertEquals(1, ids.count { it == "open1" })
        assertEquals("frisch", b.state.value.rows.first { it.id == "open1" }.title)
        assertFalse(b.state.value.hasMore)
    }

    @Test
    fun aFailingLiveCallStillShowsTheStoredListWithoutAnError() = runTest {
        val be = PagedBackend(listOf(listOf(row("a", "local", 2.0), row("b", "local", 1.0))))
        be.failLive = RpcException(-32601, "unknown scope")
        val b = SessionBrowser("default", be)
        b.refresh()
        assertEquals(listOf("a", "b"), b.state.value.rows.map { it.id })
        assertNull(b.state.value.error)
        assertTrue(b.state.value.loaded)
        be.failLive = ConnectionLostException("weg")
        b.refresh()
        assertEquals(2, b.state.value.rows.size)
        assertNull(b.state.value.error)
    }

    @Test
    fun aChangeElsewhereReloadsTheOpenChatsToo() = runTest {
        val be = PagedBackend(listOf(listOf(row("a", "local", 1.0))), live = listOf(row("open1", "local", 9.0)))
        val b = SessionBrowser("default", be)
        b.refresh()
        assertEquals(1, be.liveCalls)
        b.changedElsewhere()
        assertEquals(2, be.liveCalls)
    }

    // ---- paging --------------------------------------------------------------------------------------------------------

    @Test
    fun loadMoreContinuesWithTheCursorAndDoesNotDuplicate() = runTest {
        val p1 = (1..14).map { row("a$it", "local", 100.0 - it) }
        val p2 = listOf(row("a14", "local", 86.0)) + (1..5).map { row("b$it", "local", 50.0 - it) }
        val be = PagedBackend(listOf(p1, p2))
        val b = SessionBrowser("default", be)
        b.refresh()
        assertEquals(14, b.state.value.rows.size)
        assertTrue(b.state.value.hasMore)
        assertEquals(listOf<String?>(null), be.asked)
        b.loadMore()
        assertEquals(listOf<String?>(null, "c1"), be.asked)
        assertEquals(19, b.state.value.rows.size) // a14 once
        assertFalse(b.state.value.hasMore)
        b.loadMore() // nothing more: no call
        assertEquals(2, be.asked.size)
    }

    @Test
    fun aPageThatIsMostlyCronRunsPullsInTheNextOneToFillTheScreen() = runTest {
        val cron = (1..30).map { row("c$it", "cron", 1000.0 - it) }
        val mine = (1..15).map { row("m$it", "local", 100.0 - it) }
        val be = PagedBackend(listOf(cron, mine))
        val b = SessionBrowser("default", be)
        b.refresh()
        assertEquals(listOf<String?>(null, "c1"), be.asked)
        assertEquals(15, b.state.value.visible.size)
    }

    @Test
    fun aFailedLoadKeepsTheOldListAndSaysWhy() = runTest {
        val be = PagedBackend(listOf(listOf(row("a", "local", 1.0))))
        val b = SessionBrowser("default", be)
        b.refresh()
        be.failList = ConnectionLostException("weg")
        b.refresh()
        assertEquals(1, b.state.value.rows.size)
        assertTrue(b.state.value.error!!.startsWith("Keine Verbindung"))
        assertFalse(b.state.value.loading)
        b.dismissError()
        assertNull(b.state.value.error)
    }

    // ---- rename and delete ---------------------------------------------------------------------------------------------

    private fun recordedConflict(): RpcException {
        val c = Recording("21_mutate_fence").calls("session.mutate").first { it.error != null }
        return c.error!!
    }

    @Test
    fun deletingAChatRetriesOnceWithTheFencesTheGatewayReports() = runTest {
        val be = PagedBackend(listOf(listOf(row("mine", "local", 5.0), row("other", "local", 4.0))))
        val b = SessionBrowser("default", be, newRequestId = { "r" })
        b.refresh()
        val conflict = recordedConflict() // the real revision_conflict answer: data {revision:1, execution_generation:0}
        assertEquals("revision_conflict", conflict.reason)
        be.conflictOnce = conflict
        assertTrue(b.delete(b.state.value.rows.first { it.id == "mine" }))
        assertEquals(listOf("delete:mine:0/0", "delete:mine:1/0"), be.mutations)
        assertEquals(listOf("other"), b.state.value.rows.map { it.id })
    }

    @Test
    fun aSecondConflictOrAnotherErrorLeavesTheChatAndSaysSo() = runTest {
        val be = PagedBackend(listOf(listOf(row("mine", "local", 5.0))))
        val b = SessionBrowser("default", be)
        b.refresh()
        be.conflictOnce = RpcException(4001, "busy", null)
        assertFalse(b.delete(b.state.value.rows.single()))
        assertEquals(1, b.state.value.rows.size)
        assertTrue(b.state.value.error!!.startsWith("Löschen fehlgeschlagen"))
    }

    @Test
    fun telegramAndAutomaticChatsAreNeverDeletedOrRenamedFromHere() = runTest {
        val be = PagedBackend(listOf(listOf(row("tg", "telegram", 5.0), row("cr", "cron", 4.0))))
        val b = SessionBrowser("default", be)
        b.refresh()
        b.setShowAutomatic(true)
        for (r in b.state.value.rows) {
            assertFalse(b.delete(r))
            assertFalse(b.rename(r, "Neu"))
        }
        assertTrue(be.mutations.isEmpty())
        assertEquals(2, b.state.value.rows.size)
    }

    @Test
    fun renameTrimsAndUpdatesTheRow() = runTest {
        val be = PagedBackend(listOf(listOf(row("mine", "gui", 5.0, "alt"))))
        val b = SessionBrowser("default", be)
        b.refresh()
        assertFalse(b.rename(b.state.value.rows.single(), "   "))
        assertTrue(be.mutations.isEmpty())
        assertTrue(b.rename(b.state.value.rows.single(), "  Urlaub planen "))
        assertEquals("Urlaub planen", b.state.value.rows.single().title)
        assertEquals(listOf("rename:mine:0/0"), be.mutations)
    }

    // ---- opening a chat from the list ----------------------------------------------------------------------------------

    private class OpenRig(scope: kotlinx.coroutines.test.TestScope) {
        val backend = StubBackend()
        val events = MutableSharedFlow<IncomingFrame.Event>(extraBufferCapacity = 16)
        val connection = MutableStateFlow<ConnectionState>(ConnectionState.Connected(1))
        val controller = ChatController("default", backend, scope.backgroundScope, events, connection)
        init { controller.attach(); scope.runCurrent() }
    }

    @Test
    fun tappingAnAppChatResumesItAndKeepsItsModelAndRevision() = runTest {
        val r = OpenRig(this)
        r.backend.snapshot = r.backend.snapshot.copy(
            revision = 7, executionGeneration = 3,
            selection = ModelSelection("mistral-small-latest", "mistral", null),
        )
        r.controller.open("local-1")
        assertEquals(listOf("resume:local-1", "transcript:local-1"), r.backend.log)
        val chat = r.controller.state.value.chat
        assertEquals(7L, chat.revision)
        assertEquals("mistral-small-latest", chat.selection.model)
        assertNull(r.controller.state.value.readOnly)
    }

    @Test
    fun aTelegramChatOpensForReadingOnlyAndIsNeverResumed() = runTest {
        val r = OpenRig(this)
        r.backend.transcriptRows = listOf(TranscriptRow("user", "Hallo", null, null, null, 1, 1.0, "message", null), TranscriptRow("assistant", "Servus", null, null, null, 2, 2.0, "message", null))
        val tg = row("tg-1", "telegram", 9.0, "Einkaufsliste")
        r.controller.openReadOnly(tg)
        assertEquals(listOf("transcript:tg-1"), r.backend.log) // no session.resume: that would mount it on the Telegram lane
        val s = r.controller.state.value
        assertEquals(ReadOnlyChat("tg-1", "Einkaufsliste", "Telegram"), s.readOnly)
        assertNull(s.sessionId)
        assertEquals(2, s.chat.items.size)
        // nothing can be sent into it
        assertFalse(r.controller.send("Ich schreibe trotzdem"))
        assertTrue(r.backend.submitted.isEmpty())
        assertEquals(CommandResult.Failed("Dieses Gespräch ist nur zum Lesen – erst „Hier weitermachen“."), r.controller.command("/status"))
    }

    @Test
    fun continueHereOpensANewAppChatWithAShortReference() = runTest {
        val r = OpenRig(this)
        r.controller.openReadOnly(row("tg-1", "telegram", 9.0, "Einkaufsliste"))
        val ref = r.controller.continueFromReadOnly()
        assertEquals("Weiter von Telegram-Chat „Einkaufsliste“: ", ref)
        val s = r.controller.state.value
        assertNull(s.readOnly)
        assertNull(s.sessionId) // a draft: the session is created with the first message
        assertTrue(s.chat.items.isEmpty())
        assertEquals(listOf("transcript:tg-1"), r.backend.log) // still no resume, no create
        assertNull(r.controller.continueFromReadOnly())
    }

    // ---- /restart ------------------------------------------------------------------------------------------------------

    @Test
    fun restartAsksOnceThenWaitsForTheConnectionToComeBackOnANewLink() = runTest {
        val conn = MutableStateFlow<ConnectionState>(ConnectionState.Connected(1))
        var calls = 0
        val t = RestartTracker(backgroundScope, conn, { calls++ }, timeoutMs = 60_000)
        assertEquals(RestartState.Idle, t.state.value)
        t.start()
        runCurrent()
        t.start() // a second tap while it runs does nothing
        runCurrent()
        assertEquals(1, calls)
        assertEquals(RestartState.Restarting, t.state.value)
        // the expected drop: still "Server startet neu", no failure
        conn.value = ConnectionState.Waiting(1, 1000, "weg")
        runCurrent()
        assertEquals(RestartState.Restarting, t.state.value)
        conn.value = ConnectionState.Connecting(2)
        runCurrent()
        assertEquals(RestartState.Restarting, t.state.value)
        conn.value = ConnectionState.Connected(2)
        runCurrent()
        assertEquals(RestartState.Idle, t.state.value)
    }

    @Test
    fun restartRefusedByTheServerShowsOneShortNote() = runTest {
        val conn = MutableStateFlow<ConnectionState>(ConnectionState.Connected(1))
        val t = RestartTracker(backgroundScope, conn, { throw ServerUnreachableException("Dieser Server bietet den Neustart von der App aus nicht an") })
        t.start()
        runCurrent()
        assertEquals(RestartState.Failed("Dieser Server bietet den Neustart von der App aus nicht an"), t.state.value)
        t.dismiss()
        assertEquals(RestartState.Idle, t.state.value)
    }

    @Test
    fun restartThatNeverComesBackEndsInAFailureNotInSilence() = runTest {
        val conn = MutableStateFlow<ConnectionState>(ConnectionState.Connected(1))
        val t = RestartTracker(backgroundScope, conn, { }, timeoutMs = 30_000)
        t.start()
        runCurrent()
        conn.value = ConnectionState.Waiting(1, 1000, "weg")
        advanceTimeBy(31_000)
        runCurrent()
        assertTrue(t.state.value is RestartState.Failed)
    }
}

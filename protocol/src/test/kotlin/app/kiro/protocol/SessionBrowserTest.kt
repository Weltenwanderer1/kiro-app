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
        val payloads = mutableListOf<JsonObject>()
        var conflictOnce: RpcException? = null
        var failList: Exception? = null

        /** Every stored conversation the gateway knows, also those the app list never loads; `query` matches by title substring. */
        var everything = listOf<SessionRow>()
        var searchPageSize = 200
        var failSearch: Exception? = null
        var searches = mutableListOf<String>()
        var openTitles = mapOf<String, SessionRow>()
        var failByTitle: Exception? = null

        /** Thrown by every `mutate`; [beforeFailing] runs first (a conflicting session appearing in between = the race). */
        var mutateError: Exception? = null
        var beforeFailing: () -> Unit = {}

        override suspend fun searchSessionsPage(profile: String, text: String, limit: Int, cursor: String?): SessionPage {
            searches += text
            failSearch?.let { throw it }
            val all = everything.filter { it.title.contains(text, ignoreCase = true) }
            val from = cursor?.toInt() ?: 0
            val page = all.drop(from).take(searchPageSize)
            return SessionPage(page, if (from + page.size < all.size) (from + page.size).toString() else null)
        }

        override suspend fun sessionByTitle(profile: String, title: String): SessionRow? {
            failByTitle?.let { throw it }
            return openTitles[title]
        }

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
            payloads += payload
            mutateError?.let { beforeFailing(); throw it }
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
        assertEquals("Telegram", tg.originLabel.de())
        assertFalse(tg.isOwn)
        assertEquals("Automatisch", (rows.first { it.isAutomatic }.originLabel).de())
        assertEquals("App", (rows.first { it.source == "local" }.originLabel).de())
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
        assertTrue(b.state.value.error!!.de().startsWith("Keine Verbindung"))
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
        assertTrue(b.state.value.error!!.de().startsWith("Löschen fehlgeschlagen"))
    }

    @Test
    fun telegramAndAutomaticChatsAreNeverDeletedOrRenamedFromHere() = runTest {
        val be = PagedBackend(listOf(listOf(row("tg", "telegram", 5.0), row("cr", "cron", 4.0))))
        val b = SessionBrowser("default", be)
        b.refresh()
        b.setShowAutomatic(true)
        for (r in b.state.value.rows) {
            assertFalse(b.delete(r))
            assertFalse(b.rename(r, "Neu").ok)
        }
        assertTrue(be.mutations.isEmpty())
        assertEquals(2, b.state.value.rows.size)
    }

    @Test
    fun renameTrimsAndUpdatesTheRow() = runTest {
        val be = PagedBackend(listOf(listOf(row("mine", "gui", 5.0, "alt"))))
        val b = SessionBrowser("default", be)
        b.refresh()
        assertEquals(RenameResult.Ignored, b.rename(b.state.value.rows.single(), "   "))
        assertTrue(be.mutations.isEmpty())
        assertEquals(RenameResult.Renamed, b.rename(b.state.value.rows.single(), "  Urlaub planen "))
        assertEquals("Urlaub planen", b.state.value.rows.single().title)
        assertEquals(listOf("rename:mine:0/0"), be.mutations)
    }

    // ---- rename into a title that is already in use (0.8.2) --------------------------------------------------------------

    private fun renameRig(vararg others: SessionRow, mine: SessionRow = row("mine", "gui", 50.0, "alt")): Pair<SessionBrowser, PagedBackend> {
        val be = PagedBackend(listOf(listOf(mine)))
        be.everything = listOf(mine) + others
        return SessionBrowser("default", be, newRequestId = { "r" }) to be
    }

    @Test
    fun aTitleOfAnInvisibleChatIsTakenAndTheAppSuggestsNumberTwo() = runTest {
        // A Telegram chat the app list has not loaded (the real case: "Kiro App" held by another source).
        val (b, be) = renameRig(row("tg", "telegram", 1.0, "Kiro App"))
        b.refresh()
        val r = b.rename(b.state.value.rows.single(), "Kiro App")
        assertEquals(RenameResult.Taken("Kiro App #2"), r)
        assertTrue("nothing is sent to the server", be.mutations.isEmpty())
        assertNull(b.state.value.error)
        assertEquals("alt", b.state.value.rows.single().title)
    }

    @Test
    fun numberTwoTakenToo_suggestsNumberThree() = runTest {
        val (b, be) = renameRig(row("a", "telegram", 1.0, "Kiro App"), row("b", "cron", 2.0, "Kiro App #2"), row("c", "local", 3.0, "Kiro App #4"))
        b.refresh()
        assertEquals(RenameResult.Taken("Kiro App #3"), b.rename(b.state.value.rows.single(), "Kiro App"))
        assertTrue(be.mutations.isEmpty())
        // The number the user typed counts up: "#2" is taken, so "#3" (and "#4" is taken, so the next wish from "#3" is "#5").
        assertEquals(RenameResult.Taken("Kiro App #3"), b.rename(b.state.value.rows.single(), "Kiro App #2"))
        assertEquals(RenameResult.Taken("Kiro App #5"), b.rename(b.state.value.rows.single(), "Kiro App #4"))
        assertEquals("the suggestion searches for the title without the number", "Kiro App", be.searches.last())
    }

    @Test
    fun aFreeTitleIsRenamedNormallyAndNothingElseIsAsked() = runTest {
        val (b, be) = renameRig(row("tg", "telegram", 1.0, "Kiro App"))
        b.refresh()
        assertEquals(RenameResult.Renamed, b.rename(b.state.value.rows.single(), "  Kiro   App #2 "))
        assertEquals("Kiro App #2", b.state.value.rows.single().title) // spaces collapsed the way the gateway stores them
        assertEquals(listOf("rename:mine:0/0"), be.mutations)
        assertNull(b.state.value.error)
    }

    @Test
    fun theCheckIsCaseSensitiveAndIgnoresSpacingLikeTheServer() = runTest {
        val (b, be) = renameRig(row("tg", "telegram", 1.0, "Kiro App"))
        b.refresh()
        assertEquals(RenameResult.Renamed, b.rename(b.state.value.rows.single(), "kiro app")) // the unique index compares exact text
        be.mutations.clear()
        assertEquals(RenameResult.Taken("Kiro App #2"), b.rename(b.state.value.rows.single(), "  Kiro \u200b  App\n"))
        assertTrue(be.mutations.isEmpty())
        assertEquals("Kiro App", SessionBrowser.normalizeTitle(" Kiro\u00a0 \t App\u0007 "))
    }

    @Test
    fun anOpenChatWithThatTitleCounts() = runTest {
        val (b, be) = renameRig()
        be.openTitles = mapOf("Gerade offen" to row("live1", "gui", 99.0, "Gerade offen"), "Gerade offen #2" to row("live2", "gui", 98.0, "Gerade offen #2"))
        b.refresh()
        assertEquals(RenameResult.Taken("Gerade offen #3"), b.rename(b.state.value.rows.single(), "Gerade offen"))
        assertTrue(be.mutations.isEmpty())
    }

    @Test
    fun aChatOfTheLoadedListCountsEvenWhenTheServerSearchSeesNothing() = runTest {
        val be = PagedBackend(listOf(listOf(row("mine", "gui", 5.0, "alt"), row("x", "local", 4.0, "Im Speicher"))))
        val b = SessionBrowser("default", be, newRequestId = { "r" })
        b.refresh()
        assertEquals(RenameResult.Taken("Im Speicher #2"), b.rename(b.state.value.rows.first { it.id == "mine" }, "Im Speicher"))
    }

    @Test
    fun theChatKeepsItsOwnTitleAndItsOwnRowIsNoConflict() = runTest {
        val (b, be) = renameRig(mine = row("mine", "gui", 5.0, "Urlaub"))
        b.refresh()
        assertEquals(RenameResult.Renamed, b.rename(b.state.value.rows.single(), "Urlaub"))
        assertEquals(listOf("rename:mine:0/0"), be.mutations)
    }

    @Test
    fun theSearchLooksThroughAllPages() = runTest {
        val filler = (1..450).map { row("f$it", "cron", it.toDouble(), "Bericht $it") }
        val (b, be) = renameRig(*filler.toTypedArray(), row("late", "telegram", 0.0, "Bericht 450x"), row("last", "cron", 0.0, "Bericht"))
        b.refresh()
        be.searchPageSize = 200
        assertEquals(RenameResult.Taken("Bericht #2"), b.rename(b.state.value.rows.single(), "Bericht"))
        assertTrue("the holder sits on the third page", be.searches.size >= 3)
    }

    @Test
    fun aFailedCheckDoesNotBlockTheRename() = runTest {
        val (b, be) = renameRig(row("tg", "telegram", 1.0, "Kiro App"))
        b.refresh()
        be.failSearch = ConnectionLostException("weg")
        be.failByTitle = RpcException(4001, "not_found", null)
        assertEquals(RenameResult.Renamed, b.rename(b.state.value.rows.single(), "Neu"))
        assertEquals(listOf("rename:mine:0/0"), be.mutations)
    }

    @Test
    fun aRaceAfterTheCheckStillEndsInTheTakenMessageNotInternalError() = runTest {
        val (b, be) = renameRig()
        b.refresh()
        be.mutateError = recordedInternalError() // the gateway's real answer to a taken title
        be.beforeFailing = { be.everything = be.everything + row("tg", "telegram", 1.0, "Kiro App") } // somebody took it after the check
        val r = b.rename(b.state.value.rows.single(), "Kiro App")
        assertEquals(RenameResult.Taken("Kiro App #2"), r)
        assertNull("no error banner for a taken name", b.state.value.error)
        assertEquals("alt", b.state.value.rows.single().title)
        assertEquals(listOf("rename:mine:0/0"), be.mutations)
    }

    @Test
    fun anInternalErrorWithoutAVisibleHolderIsNeverShownAsInternalError() = runTest {
        val be = PagedBackend(listOf(listOf(row("mine", "gui", 5.0, "alt"))))
        be.mutateError = recordedInternalError()
        val b2 = SessionBrowser("default", be)
        b2.refresh()
        assertEquals(RenameResult.Failed, b2.rename(b2.state.value.rows.single(), "Kiro App"))
        val msg = b2.state.value.error!!.de()
        assertTrue(msg, msg.startsWith("Umbenennen fehlgeschlagen"))
        assertFalse(msg, msg.contains("internal error", ignoreCase = true))
        assertEquals("alt", b2.state.value.rows.single().title)
    }

    @Test
    fun otherServerErrorsStayReadable() = runTest {
        val be = PagedBackend(listOf(listOf(row("mine", "gui", 5.0, "alt"))))
        val b = SessionBrowser("default", be)
        b.refresh()
        be.mutateError = RpcException(4001, "busy", null)
        assertEquals(RenameResult.Failed, b.rename(b.state.value.rows.single(), "Neu"))
        assertEquals("Umbenennen fehlgeschlagen: busy", b.state.value.error!!.de())
        b.dismissError()
        be.mutateError = ConnectionLostException("weg")
        assertEquals(RenameResult.Failed, b.rename(b.state.value.rows.single(), "Neu"))
        assertTrue(b.state.value.error!!.de().startsWith("Keine Verbindung"))
        b.dismissError()
        be.mutateError = RpcException(-32603, "internal error", null)
        assertEquals(RenameResult.Failed, b.rename(b.state.value.rows.single(), "Neu"))
        assertFalse(b.state.value.error!!.de().contains("internal error", ignoreCase = true))
        b.dismissError()
        be.mutateError = RpcException(4001, "invalid_params", null)
        b.rename(b.state.value.rows.single(), "Neu") // a non-internal error is passed on as before
        assertEquals("Umbenennen fehlgeschlagen: invalid_params", b.state.value.error.de())
    }

    @Test
    fun deletingWithAnInternalErrorAlsoSaysSomethingReadable() = runTest {
        val be = PagedBackend(listOf(listOf(row("mine", "gui", 5.0))))
        val b = SessionBrowser("default", be)
        b.refresh()
        be.mutateError = RpcException(-32603, "internal error", null)
        assertFalse(b.delete(b.state.value.rows.single()))
        assertEquals("Löschen fehlgeschlagen: Der Server meldet einen Fehler", b.state.value.error!!.de())
        assertEquals(1, b.state.value.rows.size)
    }

    @Test
    fun suggestionsStayWithinTheTitleLimit() = runTest {
        val long = "x".repeat(SessionBrowser.MAX_TITLE)
        val (b, _) = renameRig(row("o", "telegram", 1.0, long))
        b.refresh()
        val r = b.rename(b.state.value.rows.single(), long) as RenameResult.Taken
        assertEquals(SessionBrowser.MAX_TITLE, r.suggestion.length)
        assertTrue(r.suggestion.endsWith(" #2"))
    }

    // ---- the real gateway answers (fixture 24) and the requests -------------------------------------------------------------

    private fun recordedInternalError(): RpcException =
        Recording("24_title_taken").calls("session.mutate").first { it.error?.code == -32603 }.error!!

    @Test
    fun theGatewaysAnswerToATakenTitleIsABareInternalError() {
        val e = recordedInternalError()
        assertEquals("internal error", e.message)
        assertNull("no reason, no data: the app cannot read 'taken' from it", e.data)
    }

    @Test
    fun theTitleLookupRowsOfTheRealGatewayParseAndTheEmptyAnswerMeansNone() {
        val calls = Recording("24_title_taken").calls("session.list")
        val found = calls.first { it.params.str("title") == "Kiro-App Probe Titel" }.result!!.arr("sessions")!!.map { SessionRow.parse(it as JsonObject) }
        assertEquals(1, found.size)
        assertEquals("Kiro-App Probe Titel", found.single().title)
        assertEquals("gui", found.single().source)
        assertTrue(calls.first { it.params.str("title") == "kiro-app probe titel" }.result!!.arr("sessions")!!.isEmpty()) // case matters
        // The gateway refuses the lookup together with scope/picker, so the request has neither.
        val rejected = calls.first { it.params.str("scope") == "stored" && it.params.str("title") != null }
        assertEquals("invalid_params", rejected.error!!.message)
        val p = Rpc.sessionByTitle("default", "Kiro App")
        assertFalse(p.containsKey("scope") || p.containsKey("picker"))
        assertEquals("Kiro App", p.str("title"))
    }

    @Test
    fun theQueryRequestIsStoredWithHiddenRowsAndTheCursor() {
        val p = Rpc.sessionListQuery("default", "Kiro App", 200, "c1")
        assertEquals("stored", p.str("scope"))
        assertEquals("Kiro App", p.str("query"))
        assertEquals("true", (p["include_hidden"] as kotlinx.serialization.json.JsonPrimitive).content)
        assertEquals("200", (p["limit"] as kotlinx.serialization.json.JsonPrimitive).content)
        assertEquals("c1", p.str("cursor"))
        assertFalse(p.containsKey("title"))
        assertFalse(Rpc.sessionListQuery("default", "x", 10).containsKey("cursor"))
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
        assertEquals(ReadOnlyChat("tg-1", verbatim("Einkaufsliste"), verbatim("Telegram")), s.readOnly)
        assertNull(s.sessionId)
        assertEquals(2, s.chat.items.size)
        // nothing can be sent into it
        assertFalse(r.controller.send("Ich schreibe trotzdem"))
        assertTrue(r.backend.submitted.isEmpty())
        assertEquals(CommandResult.Failed(msg(MsgId.CHAT_READ_ONLY)), r.controller.command("/status"))
    }

    @Test
    fun continueHereOpensANewAppChatWithAShortReference() = runTest {
        val r = OpenRig(this)
        r.controller.openReadOnly(row("tg-1", "telegram", 9.0, "Einkaufsliste"))
        val ref = r.controller.continueFromReadOnly()
        assertEquals("Weiter von Telegram-Chat „Einkaufsliste“: ", ref!!.de())
        val s = r.controller.state.value
        assertNull(s.readOnly)
        assertNull(s.sessionId) // a draft: the session is created with the first message
        assertTrue(s.chat.items.isEmpty())
        assertEquals(listOf("transcript:tg-1"), r.backend.log) // still no resume, no create
        assertNull(r.controller.continueFromReadOnly())
    }

    // ---- 0.9.5: pinning and conversations the server stopped listing --------------------------------------------------------

    /** Remembers what the browser writes; [loads] counts reads (the file is read once per browser). */
    private class FakeSeen(var rows: List<SeenSession> = emptyList()) : SeenSessionStorage {
        var saves = 0
        var loads = 0
        override fun load(profile: String): List<SeenSession> { loads++; return rows }
        override fun save(profile: String, rows: List<SeenSession>) { saves++; this.rows = rows }
    }

    private val day = 24L * 60 * 60 * 1000
    private fun pinnedRow(id: String, at: Double, source: String? = "local") = row(id, source, at).copy(pinned = true)

    @Test
    fun theListRowCarriesPinnedAndAnOldServerMeansNotPinned() {
        // the live-probed picker row of 08.12.: `pinned` is a plain boolean next to the usual fields
        val probed = kotlinx.serialization.json.Json.parseToJsonElement(
            """{"session_id":"20261208_000001_ab12cd","title":"Wichtig","source":"local","started_at":1.0,"last_active_at":2.0,"message_count":4,"running":false,"picker":true,"pinned":true}""",
        ) as JsonObject
        assertTrue(SessionRow.parse(probed).pinned)
        assertFalse(SessionRow.parse(kotlinx.serialization.json.JsonObject(probed.filterKeys { it != "pinned" })).pinned)
        // the recorded lists (before the field was used) all say false
        assertTrue(rowsOf("20_sessions_paging").first.none { it.pinned })
    }

    @Test
    fun pinnedRowsComeFirstThenTheNewestActivity() = runTest {
        val be = PagedBackend(listOf(listOf(row("new", "local", 9.0), pinnedRow("old-pin", 1.0), row("mid", "local", 5.0), pinnedRow("new-pin", 3.0))))
        val b = SessionBrowser("default", be)
        b.refresh()
        assertEquals(listOf("new-pin", "old-pin", "new", "mid"), b.state.value.rows.map { it.id })
    }

    @Test
    fun pinningSendsSidebarWithTheFenceRetryAndMovesTheRowToTheTop() = runTest {
        val be = PagedBackend(listOf(listOf(row("a", "local", 9.0), row("b", "local", 5.0))))
        val b = SessionBrowser("default", be, newRequestId = { "r" })
        b.refresh()
        be.conflictOnce = recordedConflict() // data {revision:1, execution_generation:0}
        assertTrue(b.setPinned(b.state.value.rows.first { it.id == "b" }, true))
        assertEquals(listOf("sidebar:b:0/0", "sidebar:b:1/0"), be.mutations)
        assertEquals("""{"pinned":true}""", be.payloads.last().toString())
        assertEquals(listOf("b", "a"), b.state.value.rows.map { it.id })
        assertTrue(b.state.value.rows.first().pinned)
        // and back
        assertTrue(b.setPinned(b.state.value.rows.first(), false))
        assertEquals("""{"pinned":false}""", be.payloads.last().toString())
        assertEquals(listOf("a", "b"), b.state.value.rows.map { it.id })
    }

    @Test
    fun anyRowCanBePinnedTelegramAndAutomaticToo() = runTest {
        val be = PagedBackend(listOf(listOf(row("tg", "telegram", 5.0), row("cr", "cron", 4.0))))
        val b = SessionBrowser("default", be)
        b.refresh()
        b.setShowAutomatic(true)
        assertTrue(b.setPinned(b.state.value.rows.first { it.id == "cr" }, true))
        assertEquals(listOf("cr", "tg"), b.state.value.rows.map { it.id })
    }

    @Test
    fun aRefusedPinChangesNothingAndSaysSo() = runTest {
        val be = PagedBackend(listOf(listOf(row("a", "local", 9.0))))
        val b = SessionBrowser("default", be)
        b.refresh()
        be.mutateError = RpcException(-32603, "internal error", null)
        assertFalse(b.setPinned(b.state.value.rows.single(), true))
        assertFalse(b.state.value.rows.single().pinned)
        assertTrue(b.state.value.error!!.de().startsWith("Anpinnen fehlgeschlagen"))
        assertFalse(b.setPinned(b.state.value.rows.single().copy(pinned = true), false))
        assertTrue(b.state.value.error!!.de().startsWith("Lösen fehlgeschlagen"))
    }

    @Test
    fun theCronFilterNeverHidesAPinnedRun() = runTest {
        val be = PagedBackend(listOf(listOf(row("c1", "cron", 9.0), pinnedRow("c2", 3.0, "cron"), row("m", "local", 5.0))))
        val b = SessionBrowser("default", be)
        b.refresh()
        assertEquals(listOf("c2", "m"), b.state.value.visible.map { it.id }) // pinned cron run stays, the other one is hidden
        b.setShowAutomatic(true)
        assertEquals(listOf("c2", "c1", "m"), b.state.value.visible.map { it.id })
    }

    @Test
    fun aConversationTheServerStopsListingStaysForFourteenDays() = runTest {
        var now = 1_000_000_000_000L
        val seen = FakeSeen()
        val be = PagedBackend(listOf(listOf(row("a", "local", 9.0), row("gone", "local", 5.0))))
        val b = SessionBrowser("default", be, seen = seen, clock = { now })
        b.refresh()
        // the gateway no longer lists it (neither live nor stored) - the app still shows it, without any content
        val be2 = PagedBackend(listOf(listOf(row("a", "local", 10.0))))
        val b2 = SessionBrowser("default", be2, seen = seen, clock = { now + 13 * day })
        b2.refresh()
        assertEquals(listOf("a", "gone"), b2.state.value.rows.map { it.id })
        val ghost = b2.state.value.rows.last()
        assertEquals("T gone", ghost.title)
        assertEquals(5.0, ghost.sortKey, 0.0)
        assertNull(ghost.preview)
        assertNull(ghost.lastReply)
        assertEquals("local", ghost.source)
        // after the 14 days it is dropped, also from the file
        val b3 = SessionBrowser("default", PagedBackend(listOf(listOf(row("a", "local", 10.0)))), seen = seen, clock = { now + 15 * day })
        b3.refresh()
        assertEquals(listOf("a"), b3.state.value.rows.map { it.id })
        assertEquals(listOf("a"), seen.rows.map { it.id })
    }

    @Test
    fun aPinnedConversationIsNeverDroppedByAgeOrByAMissingFeed() = runTest {
        var now = 1_000_000_000_000L
        val seen = FakeSeen()
        SessionBrowser("default", PagedBackend(listOf(listOf(row("a", "local", 9.0), pinnedRow("pin", 2.0)))), seen = seen, clock = { now }).refresh()
        val b = SessionBrowser("default", PagedBackend(listOf(listOf(row("a", "local", 9.0)))), seen = seen, clock = { now + 90 * day })
        b.refresh()
        assertEquals(listOf("pin", "a"), b.state.value.rows.map { it.id }) // on top, as before
        assertTrue(b.state.value.rows.first().pinned)
    }

    @Test
    fun theRememberedRowsAreReadOnceAndWrittenWithoutAnyContent() = runTest {
        val seen = FakeSeen()
        val be = PagedBackend(listOf(listOf(row("a", "local", 9.0).copy(lastReply = "geheim", preview = "auch geheim"), row("cr", "cron", 8.0))))
        val b = SessionBrowser("default", be, seen = seen)
        b.refresh()
        b.refresh()
        assertEquals(1, seen.loads)
        assertEquals(listOf("a"), seen.rows.map { it.id }) // automatic runs are not remembered (unless pinned)
        val written = seen.rows.single()
        assertEquals(SeenSession("a", "T a", "local", 9.0, false, written.seenAtMs), written) // id, title, source, activity, pin, time: nothing else
    }

    @Test
    fun aRowBeyondTheLoadedPagesIsNotMistakenForAMissingOne() = runTest {
        val seen = FakeSeen(listOf(SeenSession("deep", "Alt", "local", 1.0, false, System.currentTimeMillis())))
        // a full screen on page one (no automatic paging on), then an older page
        val first = (0 until SessionBrowser.MIN_VISIBLE).map { row("r$it", "local", 100.0 - it) }
        val be = PagedBackend(listOf(first, listOf(row("deep", "local", 1.0))))
        val b = SessionBrowser("default", be, seen = seen)
        b.refresh()
        // there is a second page: "deep" is older than what is loaded, so it is just not loaded yet
        assertEquals(first.map { it.id }, b.state.value.rows.map { it.id })
        b.loadMore()
        assertEquals(first.map { it.id } + "deep", b.state.value.rows.map { it.id })
        assertEquals("T deep", b.state.value.rows.last().title) // the server's row replaced the remembered one
    }

    @Test
    fun notFoundOnOpeningMakesTheConversationVanishForGood() = runTest {
        val seen = FakeSeen()
        SessionBrowser("default", PagedBackend(listOf(listOf(row("a", "local", 9.0), row("gone", "local", 5.0)))), seen = seen).refresh()
        val b = SessionBrowser("default", PagedBackend(listOf(listOf(row("a", "local", 9.0)))), seen = seen)
        b.refresh()
        assertEquals(listOf("a", "gone"), b.state.value.rows.map { it.id })
        // the controller opens it by id; the gateway's real answer for an unknown id is 4007 "session not found"
        val backend = object : StubBackend() {
            override suspend fun resumeSession(profile: String, sessionId: String): SessionSnapshot = throw RpcException(4007, "session not found", null)
        }
        val missing = mutableListOf<String>()
        val c = ChatController("default", backend, backgroundScope, MutableSharedFlow(extraBufferCapacity = 4), MutableStateFlow<ConnectionState>(ConnectionState.Connected(1)), onNotFound = { missing += it })
        c.attach(); runCurrent()
        c.open("gone")
        assertEquals(listOf("gone"), missing)
        b.forget("gone")
        assertEquals(listOf("a"), b.state.value.rows.map { it.id })
        assertEquals(listOf("a"), seen.rows.map { it.id })
        b.refresh() // and it does not come back
        assertEquals(listOf("a"), b.state.value.rows.map { it.id })
    }

    @Test
    fun anotherOpenFailureIsNotMistakenForNotFound() = runTest {
        val backend = object : StubBackend() {
            override suspend fun resumeSession(profile: String, sessionId: String): SessionSnapshot = throw RpcException(-32603, "internal error", null)
        }
        val missing = mutableListOf<String>()
        val c = ChatController("default", backend, backgroundScope, MutableSharedFlow(extraBufferCapacity = 4), MutableStateFlow<ConnectionState>(ConnectionState.Connected(1)), onNotFound = { missing += it })
        c.attach(); runCurrent()
        c.open("x")
        assertTrue(missing.isEmpty())
    }

    @Test
    fun deletingInTheAppForgetsTheRowAndNotFoundOnDeleteCountsAsDeleted() = runTest {
        val seen = FakeSeen()
        val rows = listOf(row("mine", "local", 5.0), row("ghost", "local", 4.0), row("keep", "local", 3.0))
        SessionBrowser("default", PagedBackend(listOf(rows)), seen = seen).refresh()
        val be = PagedBackend(listOf(listOf(row("keep", "local", 3.0))))
        val b = SessionBrowser("default", be, seen = seen)
        b.refresh()
        assertEquals(listOf("mine", "ghost", "keep"), b.state.value.rows.map { it.id }) // both missing ones are still shown
        assertTrue(b.delete(b.state.value.rows.first { it.id == "mine" }))
        be.mutateError = RpcException(4007, "session not found", null) // the server has already dropped "ghost"
        assertTrue(b.delete(b.state.value.rows.first { it.id == "ghost" }))
        assertNull(b.state.value.error)
        assertEquals(listOf("keep"), b.state.value.rows.map { it.id })
        assertEquals(listOf("keep"), seen.rows.map { it.id })
    }

    @Test
    fun pinStateIsRememberedToo() = runTest {
        val seen = FakeSeen()
        val b = SessionBrowser("default", PagedBackend(listOf(listOf(row("a", "local", 9.0)))), seen = seen)
        b.refresh()
        assertTrue(b.setPinned(b.state.value.rows.single(), true))
        assertTrue(seen.rows.single().pinned)
        // the server stops listing it: it stays, pinned, on top
        val b2 = SessionBrowser("default", PagedBackend(listOf(listOf(row("z", "local", 99.0)))), seen = seen)
        b2.refresh()
        assertEquals(listOf("a", "z"), b2.state.value.rows.map { it.id })
        assertTrue(b2.state.value.rows.first().pinned)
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
        conn.value = ConnectionState.Waiting(1, 1000, verbatim("weg"))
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
        val t = RestartTracker(backgroundScope, conn, { throw ServerUnreachableException(msg(MsgId.RESTART_NOT_OFFERED)) })
        t.start()
        runCurrent()
        assertEquals(RestartState.Failed(msg(MsgId.RESTART_NOT_OFFERED)), t.state.value)
        t.dismiss()
        assertEquals(RestartState.Idle, t.state.value)
    }

    @Test
    fun restartThatNeverComesBackEndsInAFailureNotInSilence() = runTest {
        val conn = MutableStateFlow<ConnectionState>(ConnectionState.Connected(1))
        val t = RestartTracker(backgroundScope, conn, { }, timeoutMs = 30_000)
        t.start()
        runCurrent()
        conn.value = ConnectionState.Waiting(1, 1000, verbatim("weg"))
        advanceTimeBy(31_000)
        runCurrent()
        assertTrue(t.state.value is RestartState.Failed)
    }
}

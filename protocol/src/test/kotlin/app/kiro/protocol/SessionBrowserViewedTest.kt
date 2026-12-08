package app.kiro.protocol

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 0.9.6: „zuletzt angesehen“ lives with the remembered rows of 0.9.5 (time stamps only) and feeds the bell „Heute erledigt“. */
@OptIn(ExperimentalCoroutinesApi::class)
class SessionBrowserViewedTest {
    private fun row(id: String, source: String? = "local", at: Double = 1000.0) = SessionRow(id, "T $id", source, at, at, 3, false, "vorschau", "antwort")

    private class Backend(var rows: List<SessionRow>) : StubBackend() {
        var failList = false
        override suspend fun listSessionsPage(profile: String, limit: Int, cursor: String?): SessionPage {
            if (failList) throw NotConnectedException()
            return SessionPage(rows, null)
        }
        override suspend fun listLiveSessions(profile: String, limit: Int): List<SessionRow> = emptyList()
    }

    private class FakeSeen(var rows: List<SeenSession> = emptyList()) : SeenSessionStorage {
        override fun load(profile: String): List<SeenSession> = rows
        override fun save(profile: String, rows: List<SeenSession>) { this.rows = rows }
    }

    @Test
    fun aViewedTimeIsKeptAcrossReloadsAndAppStartsAndOnlyMovesForward() = runTest {
        val store = FakeSeen()
        val be = Backend(listOf(row("a"), row("b")))
        val b = SessionBrowser("default", be, seen = store, clock = { 5_000L })
        b.refresh()
        b.markViewed("a", 7_000L)
        b.markViewed("a", 6_000L) // an older time never moves it back
        assertEquals(mapOf("a" to 7_000L), b.viewed.value)
        b.refresh() // the row is listed again: the time stays
        assertEquals(mapOf("a" to 7_000L), b.viewed.value)
        // a new browser (app start) reads it from the storage
        val again = SessionBrowser("default", be, seen = store, clock = { 9_000L })
        again.refresh()
        assertEquals(mapOf("a" to 7_000L), again.viewed.value)
        // only time stamps and list metadata were written: no reply, no preview
        assertEquals(setOf("a", "b"), store.rows.map { it.id }.toSet())
    }

    @Test
    fun aConversationTheListDoesNotKnowYetKeepsItsViewedTimeButNeverShowsAsARow() = runTest {
        val store = FakeSeen()
        val be = Backend(emptyList())
        val b = SessionBrowser("default", be, seen = store, clock = { 5_000L })
        b.markViewed("new-chat", 6_000L)
        b.refresh()
        assertEquals(6_000L, b.viewed.value["new-chat"])
        assertTrue(b.state.value.rows.isEmpty())
        // when the list has it, it is a normal row with the time kept
        be.rows = listOf(row("new-chat"))
        b.refresh()
        assertEquals(listOf("new-chat"), b.state.value.rows.map { it.id })
        assertEquals(6_000L, b.viewed.value["new-chat"])
        assertFalse(store.rows.single().viewOnly)
    }

    @Test
    fun forgettingAConversationDropsItsViewedTime() = runTest {
        val b = SessionBrowser("default", Backend(listOf(row("a"))), seen = FakeSeen(), clock = { 5_000L })
        b.refresh()
        b.markViewed("a", 6_000L)
        b.forget("a")
        assertNull(b.viewed.value["a"])
    }

    @Test
    fun aQuietRefreshThatFailsSaysNothingAndKeepsTheList() = runTest {
        val be = Backend(listOf(row("a")))
        val b = SessionBrowser("default", be)
        b.refresh()
        be.failList = true
        b.refresh(quiet = true)
        assertNull(b.state.value.error)
        assertEquals(listOf("a"), b.state.value.rows.map { it.id })
        b.refresh() // the list's own refresh still reports it
        assertTrue(b.state.value.error != null)
    }

    @Test
    fun changedElsewhereOnAListNobodyOpenedLoadsOnlyWhenForced() = runTest {
        val b = SessionBrowser("default", Backend(listOf(row("a"))))
        b.changedElsewhere()
        assertFalse(b.state.value.loaded)
        b.changedElsewhere(force = true)
        assertTrue(b.state.value.loaded)
        assertNull(b.state.value.error)
    }
}

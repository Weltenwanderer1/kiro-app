package app.kiro.protocol

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 0.13.1: the top bar's "Hermes update available" icon: what it shows, when it asks the server, and that it never asks per tap. */
class HermesUpdateHintTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private var now = 1_000_000L

    @After fun tearDown() = scope.cancel()

    /** Answers the check only; every other route fails the test (the icon must never start or inspect anything). */
    private class FakeRoutes(var answer: () -> HermesUpdateCheck) : HermesUpdateBackend {
        var checks = 0
        override suspend fun check(): HermesUpdateCheck { checks++; return answer() }
        override suspend fun activeWork(): List<HermesActiveWork> = throw AssertionError("active-work")
        override suspend fun status(): HermesUpdateStatus = throw AssertionError("status")
        override suspend fun start(): HermesUpdateStart = throw AssertionError("the hint must never start an update")
        override suspend fun receipt(): HermesUpdateReceipt? = throw AssertionError("receipt")
    }

    private fun check(available: Boolean) = HermesUpdateCheck("git", "1.0.0+1.gabc", if (available) 3 else 0, available, true, null)
    private fun hint(routes: HermesUpdateBackend, store: QuickPickStore) = HermesUpdateHint(scope, routes, store, clock = { now })

    @Test
    fun anAvailableUpdateShowsTheIconAndIsRememberedForThisServer() {
        val store = MemoryQuickPickStore()
        val routes = FakeRoutes { check(true) }
        val h = hint(routes, store)
        assertFalse(h.available.value)
        h.refresh()
        assertTrue(h.available.value)
        assertEquals("$now|1", store.read(HermesUpdateHint.KEY))
        // The next start of the app shows the remembered answer at once, without asking.
        val again = hint(routes, store)
        assertTrue(again.available.value)
        again.refresh()
        assertEquals(1, routes.checks)
    }

    @Test
    fun currentNotOfferedAndErrorsShowNothing() {
        val current = hint(FakeRoutes { check(false) }, MemoryQuickPickStore()).apply { refresh() }
        assertFalse(current.available.value)

        // 404/401/403: no icon, and remembered like an answer (not asked again on every connect).
        val notOfferedStore = MemoryQuickPickStore()
        val notOffered = FakeRoutes { throw HermesUpdateNotOffered() }
        hint(notOffered, notOfferedStore).apply { refresh(); refresh(); assertFalse(available.value) }
        assertEquals(1, notOffered.checks)
        assertEquals("$now|0", notOfferedStore.read(HermesUpdateHint.KEY))

        // No connection after an earlier "available": the icon goes, nothing is remembered, the next connect asks again.
        val store = MemoryQuickPickStore().apply { write(HermesUpdateHint.KEY, "${now - 7 * 3_600_000L}|1") }
        val flaky = FakeRoutes { throw ServerUnreachableException(verbatim("offline")) }
        val h = hint(flaky, store)
        assertTrue(h.available.value)
        h.refresh()
        assertFalse(h.available.value)
        assertNull(store.read(HermesUpdateHint.KEY))
        h.refresh()
        assertEquals(2, flaky.checks)
    }

    @Test
    fun asksAtMostEverySixHoursPerServer() {
        val one = MemoryQuickPickStore()
        val two = MemoryQuickPickStore()
        val routes = FakeRoutes { check(false) }
        val h1 = hint(routes, one)
        h1.refresh()
        now += 5 * 3_600_000L
        h1.refresh()
        assertEquals(1, routes.checks)
        // Another server has its own slot: asked although server one was asked a moment ago.
        val h2 = hint(routes, two)
        h2.refresh()
        assertEquals(2, routes.checks)
        // Past six hours server one is asked again, and now it has an update.
        now += 3_600_000L
        routes.answer = { check(true) }
        h1.refresh()
        assertEquals(3, routes.checks)
        assertTrue(h1.available.value)
        assertFalse(h2.available.value)
        // A time in the future (the phone's clock was set back) is no reason to wait.
        now -= 24 * 3_600_000L
        h1.refresh()
        assertEquals(4, routes.checks)
    }

    @Test
    fun afterAnUpdateRunTheServerIsAskedAgainAndTheIconHidesWhileARunIsUnderWay() = runBlocking {
        val routes = FakeRoutes { check(true) }
        val h = hint(routes, MemoryQuickPickStore())
        val tracker = MutableStateFlow<HermesUpdateUi>(HermesUpdateUi.Idle)
        h.follow(tracker)
        h.refresh()
        assertTrue(h.shown(tracker).first())

        // The question is open: no icon (no second start). Cancelled: no new check, the icon is back.
        tracker.value = HermesUpdateUi.Checking
        assertFalse(h.shown(tracker).first())
        tracker.value = HermesUpdateUi.Confirm("1.0.0", 0, emptyList())
        assertFalse(h.shown(tracker).first())
        tracker.value = HermesUpdateUi.Idle
        assertEquals(1, routes.checks)
        assertTrue(h.shown(tracker).first())

        // Confirmed and followed to its end: asked again at once (inside the six hours), the server is current now.
        routes.answer = { check(false) }
        tracker.value = HermesUpdateUi.Confirm("1.0.0", 0, emptyList())
        tracker.value = HermesUpdateUi.Starting
        tracker.value = HermesUpdateUi.Watching
        assertFalse(h.shown(tracker).first())
        tracker.value = HermesUpdateUi.Idle
        assertEquals(2, routes.checks)
        assertFalse(h.available.value)
        assertFalse(h.shown(tracker).first())
    }
}

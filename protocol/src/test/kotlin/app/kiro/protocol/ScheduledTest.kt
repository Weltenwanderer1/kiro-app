package app.kiro.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset

/** "Senden planen" (0.9.4): the rules for the time, the words, and the list that is kept. */
class ScheduledTest {
    private val vienna = ZoneId.of("Europe/Vienna")
    private fun at(y: Int, mo: Int, d: Int, h: Int, mi: Int, s: Int = 0, zone: ZoneId = vienna) =
        LocalDateTime.of(y, mo, d, h, mi, s).atZone(zone).toInstant().toEpochMilli()

    private val sameThread = java.util.concurrent.Executor { it.run() }

    private class Mem : ScheduledStorage {
        var saved = ScheduledState()
        var saves = 0
        override fun save(state: ScheduledState) { saved = state; saves++ }
    }

    private fun msg(id: String, due: Long, profile: String = "default", session: String? = "s1", text: String = id) =
        ScheduledMessage(id, profile, session, text, emptyList(), due, 0L)

    // ---- time rules ----

    @Test
    fun aTimeInThePastOrRightNowIsRefused() {
        val now = at(2026, 12, 8, 14, 7)
        assertFalse(SchedulePolicy.isAllowed(now - 1, now))
        assertFalse(SchedulePolicy.isAllowed(now, now))
        assertTrue(SchedulePolicy.isAllowed(now + 1, now))
    }

    @Test
    fun quickOptionsMidDayOfferAllFourInOrder() {
        val now = at(2026, 12, 8, 6, 30, 42)
        val o = SchedulePolicy.quickOptions(now, vienna)
        assertEquals(
            listOf(SchedulePolicy.Quick.IN_ONE_HOUR, SchedulePolicy.Quick.TODAY_MORNING, SchedulePolicy.Quick.TODAY_EVENING, SchedulePolicy.Quick.TOMORROW_MORNING),
            o.map { it.kind },
        )
        assertEquals("in 1 hour, on a whole minute", at(2026, 12, 8, 7, 30), o[0].atMs)
        assertEquals(at(2026, 12, 8, 8, 0), o[1].atMs)
        assertEquals(at(2026, 12, 8, 20, 0), o[2].atMs)
        assertEquals(at(2026, 12, 9, 8, 0), o[3].atMs)
        assertTrue("all of them are in the future", o.all { it.atMs > now })
    }

    @Test
    fun quickOptionsAtNightDropTheOnesThatAreOver() {
        val now = at(2026, 12, 8, 21, 15)
        val o = SchedulePolicy.quickOptions(now, vienna)
        assertEquals(listOf(SchedulePolicy.Quick.IN_ONE_HOUR, SchedulePolicy.Quick.TOMORROW_MORNING), o.map { it.kind })
    }

    @Test
    fun quickOptionsJustBeforeTheEveningStillOfferTheEvening() {
        val now = at(2026, 12, 8, 19, 59, 59)
        assertTrue(SchedulePolicy.quickOptions(now, vienna).any { it.kind == SchedulePolicy.Quick.TODAY_EVENING })
        val exactly = at(2026, 12, 8, 20, 0)
        assertFalse("20:00 sharp is not in the future any more", SchedulePolicy.quickOptions(exactly, vienna).any { it.kind == SchedulePolicy.Quick.TODAY_EVENING })
    }

    @Test
    fun tomorrowMorningIsEightOClockLocalAlsoAcrossTheSpringShift() {
        // 2026-03-29, 02:00 -> 03:00 in Vienna: "morgen 8:00" stays 08:00 on the wall clock, 23 hours later.
        val now = at(2026, 3, 28, 21, 0)
        val tomorrow = SchedulePolicy.quickOptions(now, vienna).first { it.kind == SchedulePolicy.Quick.TOMORROW_MORNING }
        assertEquals(at(2026, 3, 29, 8, 0), tomorrow.atMs)
        assertEquals("08:00", ScheduleText.clock(tomorrow.atMs, vienna))
        assertEquals("21:00 -> 08:00 is 11 hours on the wall clock, 10 real ones on the night the clock jumps", 10 * 3_600_000L, tomorrow.atMs - now)
    }

    @Test
    fun tomorrowMorningIsEightOClockLocalAlsoAcrossTheAutumnShift() {
        // 2026-10-25, 03:00 -> 02:00: the day is 25 hours long.
        val now = at(2026, 10, 24, 21, 0)
        val tomorrow = SchedulePolicy.quickOptions(now, vienna).first { it.kind == SchedulePolicy.Quick.TOMORROW_MORNING }
        assertEquals(at(2026, 10, 25, 8, 0), tomorrow.atMs)
        assertEquals("08:00", ScheduleText.clock(tomorrow.atMs, vienna))
    }

    @Test
    fun combineGivesThePickedDayAndClockTimeInTheLocalZone() {
        // The date picker hands over midnight UTC of the picked day, whatever the phone's zone is.
        val pickedDay = LocalDateTime.of(2026, 12, 24, 0, 0).toInstant(ZoneOffset.UTC).toEpochMilli()
        assertEquals(at(2026, 12, 24, 18, 30), SchedulePolicy.combine(pickedDay, 18, 30, vienna))
        val newYork = ZoneId.of("America/New_York")
        assertEquals("the same pick in another zone is the same wall clock", at(2026, 12, 24, 18, 30, zone = newYork), SchedulePolicy.combine(pickedDay, 18, 30, newYork))
    }

    @Test
    fun aClockTimeThatDoesNotExistBecauseOfTheSpringShiftMovesForwardNotBack() {
        val pickedDay = LocalDateTime.of(2026, 3, 29, 0, 0).toInstant(ZoneOffset.UTC).toEpochMilli()
        val t = SchedulePolicy.combine(pickedDay, 2, 30, vienna)
        assertEquals("03:30", ScheduleText.clock(t, vienna))
    }

    @Test
    fun lateMeansMoreThanFiveMinutesAfterThePlannedTime() {
        val due = at(2026, 12, 8, 20, 0)
        assertFalse("an inexact alarm a few minutes off is no delay", SchedulePolicy.isLate(due, due + 5 * 60_000L))
        assertTrue(SchedulePolicy.isLate(due, due + 5 * 60_000L + 1))
        assertFalse(SchedulePolicy.isLate(due, due))
    }

    // ---- words ----

    @Test
    fun whenLabelSaysTodayTomorrowOrTheDate() {
        val now = at(2026, 12, 8, 14, 0)
        assertEquals("heute 20:00", (ScheduleText.whenLabel(at(2026, 12, 8, 20, 0), now, vienna)).de())
        assertEquals("morgen 08:00", (ScheduleText.whenLabel(at(2026, 12, 9, 8, 0), now, vienna)).de())
        assertEquals("Do, 24.12. 18:30", (ScheduleText.whenLabel(at(2026, 12, 24, 18, 30), now, vienna)).de())
        assertEquals("with the year when it is not this one", "Fr, 1.1.2027 09:05", (ScheduleText.whenLabel(at(2027, 1, 1, 9, 5), now, vienna)).de())
    }

    @Test
    fun sentNoteSaysLateAndWhen() {
        val due = at(2026, 12, 8, 20, 0)
        assertEquals("Geplante Nachricht gesendet (heute 20:00)", ScheduleText.sentNote(due, due + 20_000, late = false, zone = vienna).de())
        val late = ScheduleText.sentNote(due, due + 3 * 3_600_000L, late = true, zone = vienna).de()
        assertTrue(late, late.startsWith("Geplante Nachricht verspätet gesendet"))
        assertTrue(late, late.contains("23:00"))
    }

    @Test
    fun waitingLineNamesThePlannedTime() {
        val now = at(2026, 12, 8, 14, 0)
        assertEquals("geplant für morgen 08:00", (ScheduleText.waiting(msg("a", at(2026, 12, 9, 8, 0)), now, vienna)).de())
    }

    // ---- the list ----

    @Test
    fun theListIsSortedBySoonestAndAnIdIsOnlyAddedOnce() {
        val store = ScheduledStore(Mem(), sameThread).also { it.load(ScheduledState()) }
        assertTrue(store.add(msg("late", 300)))
        assertTrue(store.add(msg("soon", 100)))
        assertTrue(store.add(msg("mid", 200)))
        assertFalse("the same id is not planned twice", store.add(msg("mid", 999)))
        assertEquals(listOf("soon", "mid", "late"), store.items.value.map { it.id })
        assertEquals(100L, store.nextDueAt())
        assertEquals(listOf("soon", "mid"), store.due(250).map { it.id })
        assertEquals("a message due exactly now is due", listOf("soon"), store.due(100).map { it.id })
    }

    @Test
    fun changingTheTimeReordersTheList() {
        val store = ScheduledStore(Mem(), sameThread).also { it.load(ScheduledState()) }
        store.add(msg("a", 100)); store.add(msg("b", 200))
        store.update("a") { it.copy(dueAtMs = 500) }
        assertEquals(listOf("b", "a"), store.items.value.map { it.id })
        assertEquals(200L, store.nextDueAt())
    }

    @Test
    fun removingGivesTheMessageBackOnceAndNullAfterwards() {
        val store = ScheduledStore(Mem(), sameThread).also { it.load(ScheduledState()) }
        store.add(msg("a", 100))
        assertEquals("a", store.remove("a")?.id)
        assertNull("a second remove finds nothing: a message that just went out cannot be deleted again", store.remove("a"))
        assertNull(store.nextDueAt())
    }

    @Test
    fun everyChangeIsWrittenAndNothingBeforeTheLoad() {
        val mem = Mem()
        val store = ScheduledStore(mem, sameThread)
        store.add(msg("early", 100))
        assertEquals("nothing is written before the stored list was read", 0, mem.saves)
        store.load(ScheduledState(items = listOf(msg("stored", 50))))
        assertEquals("what was stored is not replaced by what came first", listOf("stored", "early"), mem.saved.items.map { it.id })
        store.remove("early")
        assertEquals(listOf("stored"), mem.saved.items.map { it.id })
    }

    @Test
    fun theLoadedFlagTellsTheAlarmWhenItMayLookAtWhatIsDue() {
        val store = ScheduledStore(Mem(), sameThread)
        assertFalse(store.loaded.value)
        store.load(ScheduledState())
        assertTrue(store.loaded.value)
    }

    @Test
    fun countInLooksAtOneChatOfOneAgent() {
        val store = ScheduledStore(Mem(), sameThread).also { it.load(ScheduledState()) }
        store.add(msg("a", 1, "default", "s1")); store.add(msg("b", 2, "default", "s2")); store.add(msg("c", 3, "other", "s1")); store.add(msg("d", 4, "default", null))
        assertEquals(1, store.countIn("default", "s1"))
        assertEquals(1, store.countIn("default", DRAFT_CONVERSATION))
        assertEquals(0, store.countIn("other", "s2"))
    }

    @Test
    fun aNewChatIsBoundToItsFirstSessionForThatAgentOnly() {
        val store = ScheduledStore(Mem(), sameThread).also { it.load(ScheduledState()) }
        store.add(msg("a", 1, "default", null)); store.add(msg("b", 2, "other", null)); store.add(msg("c", 3, "default", "s1"))
        store.bindDraft("default", "new-1")
        assertEquals("new-1", store.find("a")?.sessionId)
        assertNull(store.find("b")?.sessionId)
        assertEquals("s1", store.find("c")?.sessionId)
    }

    @Test
    fun theListOfSentMessagesKeepsTheLastTwentyNewestFirstAndIsNotWrittenToTheListOfPlans() {
        val mem = Mem()
        val store = ScheduledStore(mem, sameThread).also { it.load(ScheduledState()) }
        for (i in 1..25) store.recordSent(ScheduledOutcome("m$i", "default", "s1", "Text $i", i * 100L, i * 100L + 10, false))
        assertEquals(20, store.sent.value.size)
        assertEquals("m25", store.sent.value.first().id)
        assertEquals("m6", store.sent.value.last().id)
        assertEquals(20, mem.saved.sent.size)
        assertTrue(mem.saved.items.isEmpty())
    }

    @Test
    fun signOutDropsEverythingAndSaysWhatWasDropped() {
        val mem = Mem()
        val store = ScheduledStore(mem, sameThread).also { it.load(ScheduledState()) }
        store.add(msg("a", 1)); store.add(msg("b", 2))
        store.recordSent(ScheduledOutcome("x", "default", "s1", "x", 1, 2, false))
        assertEquals(listOf("a", "b"), store.clear().map { it.id })
        assertTrue(store.items.value.isEmpty())
        assertTrue(store.sent.value.isEmpty())
        assertEquals(ScheduledState(), mem.saved)
    }
}

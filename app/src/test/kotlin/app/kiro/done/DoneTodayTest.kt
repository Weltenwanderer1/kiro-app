package app.kiro.done

import app.kiro.protocol.SessionRow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

/** Which conversations are „Heute erledigt“: plain logic with a fixed clock in Europe/Vienna. */
class DoneTodayTest {
    private val zone = ZoneId.of("Europe/Vienna")
    private fun at(iso: String) = ZonedDateTime.parse("$iso[Europe/Vienna]").toInstant().toEpochMilli()
    private val now = at("2026-12-08T15:00:00+01:00")

    private fun row(
        id: String, source: String? = "local", doneAt: String? = "2026-12-08T10:00:00+01:00", running: Boolean = false, reply: String? = "Fertig, die Datei liegt im Ordner.\nMehr Text",
    ) = SessionRow(id, "Titel $id", source, null, doneAt?.let { at(it) / 1000.0 }, 4, running, "frage", reply)

    private fun compute(
        rows: List<SessionRow>, viewed: Map<String, Long> = emptyMap(), notes: List<DoneNote> = emptyList(), clock: Long = now, viewing: Pair<String, String>? = null,
    ) = DoneToday.entries(mapOf("default" to rows), mapOf("default" to viewed), notes, clock, zone, viewing)

    @Test fun aFinishedOwnConversationOfTodayCountsAndShowsTheFirstLineOfTheReply() {
        val l = compute(listOf(row("a")))
        assertEquals(listOf("a"), l.entries.map { it.sessionId })
        assertEquals("Fertig, die Datei liegt im Ordner.", l.entries.single().firstLine)
        assertEquals("Titel a", l.entries.single().title)
        assertTrue(l.entries.single().isNew)
        assertEquals(1, l.unseen)
    }

    @Test fun guiAndPlainSourcesCountToo() {
        assertEquals(setOf("g", "n"), compute(listOf(row("g", "gui"), row("n", null))).entries.map { it.sessionId }.toSet())
    }

    @Test fun runningNoReplyAndNoActivityDoNotCount() {
        val l = compute(listOf(row("running", running = true), row("none", reply = null), row("blank", reply = "  \n"), row("noTime", doneAt = null)))
        assertTrue(l.entries.isEmpty())
        assertEquals(0, l.unseen)
    }

    @Test fun telegramCronAndTerminalDoNotCount() {
        val l = compute(listOf(row("t", "telegram"), row("c", "cron"), row("cli", "cli")))
        // terminal chats are not the app's own either (no rename, no resume from here): only local/gui count
        assertTrue(l.entries.isEmpty())
    }

    @Test fun yesterdayAndTheMidnightEdgeAreOutAndTheFirstSecondOfTodayIsIn() {
        val l = compute(listOf(row("late-yesterday", doneAt = "2026-12-07T23:59:59+01:00"), row("midnight", doneAt = "2026-12-08T00:00:00+01:00")))
        assertEquals(listOf("midnight"), l.entries.map { it.sessionId })
    }

    @Test fun atMidnightTheListIsEmpty() {
        val rows = listOf(row("a"), row("b", doneAt = "2026-12-08T23:30:00+01:00"))
        assertEquals(2, compute(rows, clock = at("2026-12-08T23:59:59+01:00")).entries.size)
        val after = compute(rows, clock = at("2026-12-09T00:00:00+01:00"))
        assertTrue(after.entries.isEmpty())
        assertEquals(0, after.unseen)
        assertEquals(at("2026-12-09T00:00:00+01:00"), DoneToday.nextMidnight(now, zone))
    }

    @Test fun theMidnightFollowsTheLocalClockAcrossTheSummerTimeChange() {
        // 2026-03-29 is the 23-hour day in Vienna: the day starts at 00:00+01:00 and ends at 00:00+02:00
        val noon = at("2026-03-29T12:00:00+02:00")
        assertEquals(at("2026-03-29T00:00:00+01:00"), DoneToday.startOfDay(noon, zone))
        assertEquals(at("2026-03-30T00:00:00+02:00"), DoneToday.nextMidnight(noon, zone))
    }

    @Test fun aConversationLookedAtSinceItsAnswerStaysAsSeenAndDoesNotCountForTheBadge() {
        val done = at("2026-12-08T10:00:00+01:00")
        val l = compute(listOf(row("seen"), row("new", doneAt = "2026-12-08T12:00:00+01:00")), viewed = mapOf("seen" to done + 1, "new" to done + 1))
        assertEquals(listOf("new", "seen"), l.entries.map { it.sessionId }) // new ones on top
        assertEquals(listOf(true, false), l.entries.map { it.isNew })
        assertEquals(1, l.unseen)
    }

    @Test fun aReplyAfterTheLastLookIsNewAgain() {
        val l = compute(listOf(row("a", doneAt = "2026-12-08T13:00:00+01:00")), viewed = mapOf("a" to at("2026-12-08T12:00:00+01:00")))
        assertEquals(1, l.unseen)
    }

    @Test fun theConversationOnScreenIsSeenEvenWhenThePhoneClockIsBehind() {
        val l = compute(listOf(row("a")), viewed = emptyMap(), viewing = "default" to "a")
        assertEquals(1, l.entries.size)
        assertFalse(l.entries.single().isNew)
        assertEquals(0, l.unseen)
    }

    @Test fun aTurnNotedWhileTheAppRanShowsAtOnceAndTheListRowTakesOverLater() {
        val note = DoneNote("default", "n", "Neu angelegt", "Erledigt.", at("2026-12-08T14:59:00+01:00"))
        val early = compute(emptyList(), notes = listOf(note))
        assertEquals("Neu angelegt", early.entries.single().title)
        assertEquals(1, early.unseen)
        // the list has it now (same conversation, slightly later activity): one entry, with the row's title and reply
        val later = compute(listOf(row("n", doneAt = "2026-12-08T14:59:01+01:00", reply = "Fertig mit Titel")), notes = listOf(note))
        assertEquals(1, later.entries.size)
        assertEquals("Fertig mit Titel", later.entries.single().firstLine)
        assertEquals("Titel n", later.entries.single().title)
        // a note of yesterday is gone at midnight like everything else
        assertTrue(compute(emptyList(), notes = listOf(note), clock = at("2026-12-09T00:00:01+01:00")).entries.isEmpty())
    }

    @Test fun aNewTurnThatStartedAfterTheNoteTakesTheNoteOut() {
        val note = DoneNote("default", "n", "Titel", "Erledigt.", at("2026-12-08T14:00:00+01:00"))
        val l = compute(listOf(row("n", doneAt = "2026-12-08T14:30:00+01:00", running = true)), notes = listOf(note))
        assertTrue(l.entries.isEmpty())
    }

    @Test fun everyAgentsRowsCountAndAreNamedByProfile() {
        val l = DoneToday.entries(
            mapOf("default" to listOf(row("k")), "willie" to listOf(row("w"))), emptyMap(), emptyList(), now, zone,
        )
        assertEquals(setOf("default:k", "willie:w"), l.entries.map { it.key }.toSet())
    }
}

package app.kiro.done

import app.kiro.protocol.verbatim
import app.kiro.protocol.ChatItem
import app.kiro.protocol.ChatScreenState
import app.kiro.protocol.ChatState
import app.kiro.protocol.ReadOnlyChat
import app.kiro.protocol.SessionRow
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.ZoneId
import java.time.ZonedDateTime

/** The bell's wiring: seen live = never in the bell, finished elsewhere = in the bell at once. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@OptIn(ExperimentalCoroutinesApi::class)
class DoneBellTest {
    private val zone = ZoneId.of("Europe/Vienna")
    private fun at(iso: String) = ZonedDateTime.parse("$iso[Europe/Vienna]").toInstant().toEpochMilli()
    private var now = at("2026-12-08T15:00:00+01:00")

    private fun row(id: String, doneAt: String, source: String? = "local") = SessionRow(id, "Titel $id", source, null, at(doneAt) / 1000.0, 4, false, "frage", "Erledigt.\nRest")

    private class Rig(val bell: DoneBell, val rows: MutableStateFlow<List<SessionRow>>, val viewed: MutableStateFlow<Map<String, Long>>, val marks: MutableList<Triple<String, String, Long>>)

    private fun TestScope.rig(): Rig {
        val rows = MutableStateFlow(emptyList<SessionRow>())
        val viewed = MutableStateFlow(emptyMap<String, Long>())
        val marks = mutableListOf<Triple<String, String, Long>>()
        val bell = DoneBell(
            backgroundScope, listOf("default", "willie"),
            rows = { p -> if (p == "default") rows else MutableStateFlow(emptyList()) },
            viewed = { p -> if (p == "default") viewed else MutableStateFlow(emptyMap()) },
            markViewed = { p, id, atMs -> marks += Triple(p, id, atMs); viewed.update { it + (id to maxOf(atMs, it[id] ?: 0L)) } },
            reload = { },
            clock = { now }, zone = { zone }, midnightTicker = false,
        )
        return Rig(bell, rows, viewed, marks)
    }

    @Test fun aTurnFinishedWhileAnotherConversationIsOpenIsInTheBellAtOnceWithAHint() = runTest(UnconfinedTestDispatcher()) {
        val r = rig()
        r.bell.setForeground(true)
        r.bell.viewing("default", "other")
        val hints = mutableListOf<DoneNotice>()
        backgroundScope.launch { r.bell.notices.collect { hints += it } }
        r.bell.turnFinished("default", "work", "Datei sortieren", "**Fertig.** Alles sortiert.")
        assertEquals(1, r.bell.unseen.value)
        assertEquals("Fertig. Alles sortiert.", r.bell.list.value.entries.single().firstLine)
        assertEquals(listOf(DoneNotice("default", "work", "Datei sortieren")), hints)
        // the same turn reported a second time (chat + background tracker) is one
        r.bell.turnFinished("default", "work", null, "**Fertig.** Alles sortiert.")
        assertEquals(1, r.bell.list.value.entries.size)
        assertEquals(1, hints.size)
    }

    @Test fun inTheBackgroundTheBellFillsButNoHintComes() = runTest(UnconfinedTestDispatcher()) {
        val r = rig()
        r.bell.setForeground(false)
        val hints = mutableListOf<DoneNotice>()
        backgroundScope.launch { r.bell.notices.collect { hints += it } }
        r.bell.turnFinished("default", "work", "T", "Fertig")
        assertEquals(1, r.bell.unseen.value)
        assertTrue(hints.isEmpty())
    }

    @Test fun aTurnFinishedWhileWatchingItNeverLandsInTheBell() = runTest(UnconfinedTestDispatcher()) {
        val r = rig()
        r.bell.setForeground(true)
        r.bell.viewing("default", "work")
        val hints = mutableListOf<DoneNotice>()
        backgroundScope.launch { r.bell.notices.collect { hints += it } }
        r.bell.turnFinished("default", "work", "T", "Fertig")
        assertEquals(0, r.bell.unseen.value)
        assertTrue(r.bell.list.value.entries.isEmpty())
        assertTrue(hints.isEmpty())
        // the list then knows the answer (server clock a little ahead of the phone): still seen, and written as seen
        r.rows.value = listOf(row("work", "2026-12-08T15:00:05+01:00"))
        assertEquals(0, r.bell.unseen.value)
        assertTrue(r.marks.any { it.second == "work" && it.third >= at("2026-12-08T15:00:05+01:00") })
        // leaving it: the answer that was seen stays seen
        r.bell.viewing(null, null)
        assertEquals(0, r.bell.unseen.value)
    }

    @Test fun anAnswerThatArrivedWhileAwayIsNewUntilTheCardIsTapped() = runTest(UnconfinedTestDispatcher()) {
        val r = rig()
        r.viewed.value = mapOf("a" to at("2026-12-08T09:00:00+01:00"))
        r.rows.value = listOf(row("a", "2026-12-08T10:00:00+01:00"), row("old", "2026-12-07T10:00:00+01:00"), row("tg", "2026-12-08T10:00:00+01:00", "telegram"))
        assertEquals(1, r.bell.unseen.value)
        r.bell.opened(r.bell.list.value.entries.single())
        assertEquals(0, r.bell.unseen.value)
        assertEquals(1, r.bell.list.value.entries.size) // stays, dimmed, until midnight
    }

    @Test fun anEndedTurnInTheOpenChatOfAnotherAgentIsFoundFromTheChatState() = runTest(UnconfinedTestDispatcher()) {
        val r = rig()
        r.bell.setForeground(true)
        val chat = MutableStateFlow(ChatScreenState(chat = ChatState(running = true), sessionId = "s1"))
        r.bell.watch("willie", chat)
        chat.value = chat.value.copy(chat = ChatState(items = listOf(ChatItem.Assistant("m", "Ist erledigt.", false)), completedReply = "Ist erledigt."))
        assertEquals(1, r.bell.unseen.value)
        assertEquals("willie", r.bell.list.value.entries.single().profile)
    }

    @Test fun anAutomationTurnDoesNotAddToTheBell() = runTest(UnconfinedTestDispatcher()) {
        val r = rig()
        val chat = MutableStateFlow(ChatScreenState(chat = ChatState(running = true, noticeTurn = true), sessionId = "s1"))
        r.bell.watch("willie", chat)
        chat.value = chat.value.copy(chat = ChatState(items = listOf(ChatItem.Assistant("m", "Internal result", false, notice = true)), noticeTurn = true))
        assertEquals(0, r.bell.unseen.value)
    }

    @Test fun aChatOnlyReadHereAndASessionlessChatAreNeverReported() = runTest(UnconfinedTestDispatcher()) {
        val r = rig()
        val tg = MutableStateFlow(ChatScreenState(chat = ChatState(running = true), sessionId = "tg", readOnly = ReadOnlyChat("tg", verbatim("T"), verbatim("Telegram"))))
        r.bell.watch("default", tg)
        tg.value = tg.value.copy(chat = ChatState(items = listOf(ChatItem.Assistant("m", "Hallo", false)), running = false))
        val fresh = MutableStateFlow(ChatScreenState(chat = ChatState(running = true), sessionId = null))
        r.bell.watch("willie", fresh)
        fresh.value = fresh.value.copy(chat = ChatState(items = listOf(ChatItem.Assistant("m", "Hallo", false)), running = false))
        assertEquals(0, r.bell.unseen.value)
    }
}

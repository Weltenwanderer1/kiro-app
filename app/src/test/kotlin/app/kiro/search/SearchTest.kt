package app.kiro.search

import app.kiro.protocol.ChatBackend
import app.kiro.protocol.SessionPage
import app.kiro.protocol.SessionRow
import app.kiro.protocol.TranscriptPage
import app.kiro.protocol.TranscriptRow
import app.kiro.push.InboxItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SearchTextTest {
    private fun m(text: String, q: String) = SearchText.matches(text, SearchText.tokens(q))

    @Test fun `case does not matter`() {
        assertTrue(m("Der Einkaufszettel", "einkaufs"))
        assertTrue(m("der einkaufszettel", "EINKAUFS"))
    }

    @Test fun `umlauts both ways`() {
        assertTrue("fuer finds für", m("Das ist für dich", "fuer"))
        assertTrue("für finds fuer", m("Das ist fuer dich", "für"))
        assertTrue("Mueller finds Müller", m("Herr Müller kommt", "mueller"))
        assertTrue("Müller finds Mueller", m("Herr Mueller kommt", "Müller"))
        assertTrue("oe finds ö", m("Schöne Grüße", "schoene gruesse"))
        assertTrue("ae finds ä", m("Käse", "kaese"))
        assertTrue("ss finds ß", m("Straße", "strasse"))
        assertTrue("ß finds ss", m("Strasse", "straße"))
        assertTrue("a finds ä on a keyboard without umlauts", m("Käse", "kase"))
        assertTrue("u finds ü", m("für", "fur"))
        assertTrue("é is e", m("Café", "cafe"))
    }

    @Test fun `every word must be there, in any order`() {
        assertTrue(m("Termin beim Zahnarzt morgen", "zahnarzt termin"))
        assertFalse(m("Termin beim Zahnarzt morgen", "zahnarzt übermorgen"))
    }

    @Test fun `empty or blank query matches nothing`() {
        assertFalse(m("irgendwas", ""))
        assertFalse(m("irgendwas", "   "))
        assertTrue(SearchText.tokens("  ").isEmpty())
        assertEquals(listOf("a", "b"), SearchText.tokens(" a  b a "))
    }

    @Test fun `regex characters in the query are plain text`() {
        assertTrue(m("kosten (ca. 5 €) + mehr", "(ca."))
        assertFalse(m("kosten", ".*"))
        assertTrue(m("a+b", "a+b"))
    }

    @Test fun `ranges point into the original text, also where ä became ae`() {
        val text = "Schöne Grüße aus Wien"
        val r = SearchText.ranges(text, SearchText.tokens("gruesse"))
        assertEquals(1, r.size)
        assertEquals("Grüße", text.substring(r[0].first, r[0].last + 1))
        val r2 = SearchText.ranges("Käse und Kase", SearchText.tokens("kase"))
        assertEquals(listOf("Käse", "Kase"), r2.map { "Käse und Kase".substring(it.first, it.last + 1) })
    }

    @Test fun `ranges of several words are merged and sorted`() {
        val text = "abc abc"
        assertEquals(listOf(0..2, 4..6), SearchText.ranges(text, SearchText.tokens("abc")))
        assertEquals(listOf(0..6), SearchText.ranges("abcabcd", SearchText.tokens("abc bcd")))
    }

    @Test fun `snippet around the match, one line, marked`() {
        val long = "Anfang ".repeat(30) + "der Zahnarzt ruft an " + "Ende ".repeat(30)
        val s = SearchText.snippet(long, SearchText.tokens("zahnarzt"), max = 80)
        assertTrue(s.text.length <= 80 + 2)
        assertTrue(s.text.startsWith("…") && s.text.endsWith("…"))
        assertFalse(s.text.contains('\n'))
        val hit = s.ranges.single()
        assertEquals("Zahnarzt", s.text.substring(hit.first, hit.last + 1))
    }

    @Test fun `a short text is kept whole and newlines become spaces`() {
        val s = SearchText.snippet("Zeile eins\nZeile zwei", SearchText.tokens("zwei"))
        assertEquals("Zeile eins Zeile zwei", s.text)
        assertEquals("zwei", s.text.substring(s.ranges.single().first, s.ranges.single().last + 1))
    }
}

/** Everything the search does not use fails loudly. */
abstract class UnusedBackend : ChatBackend {
    override suspend fun createSession(profile: String) = throw UnsupportedOperationException()
    override suspend fun resumeSession(profile: String, sessionId: String) = throw UnsupportedOperationException()
    override suspend fun listSessions(profile: String, limit: Int): List<SessionRow> = throw UnsupportedOperationException()
    override suspend fun transcript(profile: String, sessionId: String, limit: Int, cursor: String?): TranscriptPage = throw UnsupportedOperationException()
    override suspend fun detach(sessionId: String, subscriptionId: String) = throw UnsupportedOperationException()
    override suspend fun submit(profile: String, sessionId: String, text: String, submissionId: String, images: List<app.kiro.protocol.StagedImage>, voice: app.kiro.protocol.VoiceTurn?, queued: Boolean) = throw UnsupportedOperationException()
    override suspend fun interrupt(profile: String, sessionId: String, generation: Long) = throw UnsupportedOperationException()
    override suspend fun steer(profile: String, sessionId: String, generation: Long, text: String) = throw UnsupportedOperationException()
    override suspend fun answerClarify(profile: String, sessionId: String, p: app.kiro.protocol.ChatItem.Prompt, answer: String) = throw UnsupportedOperationException()
    override suspend fun answerApproval(profile: String, sessionId: String, p: app.kiro.protocol.ChatItem.Prompt, choice: String) = throw UnsupportedOperationException()
    override suspend fun attachImage(profile: String, sessionId: String, base64: String, filename: String) = throw UnsupportedOperationException()
    override suspend fun attachFile(profile: String, sessionId: String, dataUrl: String, name: String) = throw UnsupportedOperationException()
    override suspend fun eventsSince(profile: String, sessionId: String, lastSeq: Long, epoch: String?) = throw UnsupportedOperationException()
    override suspend fun modelOptions(profile: String) = throw UnsupportedOperationException()
    override suspend fun mutate(profile: String, sessionId: String, operation: String, payload: kotlinx.serialization.json.JsonObject, revision: Long, generation: Long, requestId: String) = throw UnsupportedOperationException()
}

class SearchIndexTest {
    private fun row(id: String, title: String, at: Double, source: String? = null, msgs: Int = 4) =
        SessionRow(id, title, source, at - 10, at, msgs, false, null, null)

    private fun msg(role: String, text: String, ts: Double = 1.0, kind: String = "message") =
        TranscriptRow(role, text, null, null, null, null, ts, kind, null)

    private class Backend(
        val sessions: Map<String, List<SessionRow>>,
        val transcripts: Map<String, List<TranscriptRow>>,
        val failFor: Set<String> = emptySet(),
    ) : UnusedBackend() {
        val transcriptCalls = mutableListOf<String>()
        override suspend fun listSessionsPage(profile: String, limit: Int, cursor: String?) = SessionPage(sessions[profile].orEmpty(), null)
        override suspend fun listSessions(profile: String, limit: Int) = sessions[profile].orEmpty()
        override suspend fun transcript(profile: String, sessionId: String, limit: Int, cursor: String?): TranscriptPage {
            transcriptCalls += "$profile/$sessionId"
            if (sessionId in failFor) throw java.io.IOException("down")
            return TranscriptPage(transcripts[sessionId].orEmpty(), null, true)
        }
    }

    private fun index(b: ChatBackend, perContact: Int = 30) = SearchIndex(b, listOf("batman", "default"), perContact = perContact, io = Dispatchers.Unconfined)

    private val sessions = mapOf(
        "batman" to listOf(row("b1", "Urlaub planen", 300.0), row("b2", "Müller Rechnung", 200.0), row("b3", "Cron-Lauf", 100.0, source = "cron")),
        "default" to listOf(row("d1", "Rezepte", 250.0)),
    )
    private val transcripts = mapOf(
        "b1" to listOf(msg("user", "Wir fliegen im Juli nach Wien", 290.0), msg("assistant", "Gute Idee, ich suche Flüge", 291.0), msg("tool", "Wien Wien Wien", 292.0), msg("user", "<private>", 293.0)),
        "b2" to listOf(msg("user", "Die Rechnung von Herrn Mueller ist offen", 190.0)),
        "b3" to listOf(msg("assistant", "Morgenbrief Wien Wetter", 90.0)),
        "d1" to listOf(msg("user", "Kaesespaetzle ohne Wien", 240.0), msg("user", "System", 1.0, kind = "tool_call")),
    )

    @Test fun `titles, contents and the local reports are found - newest first`() = runBlocking {
        val ix = index(Backend(sessions, transcripts))
        ix.load()
        val inbox = listOf(InboxItem("i1", 280, "Abendbericht", "Wien morgen sonnig", 3, tags = listOf("bericht")))
        val hits = ix.search("wien", inbox)
        assertTrue(ix.progress.value.finished)
        assertEquals(
            "batman user 290, inbox 280, default 240 (the assistant message has no Wien)",
            listOf(HitKind.SESSION_TEXT, HitKind.INBOX, HitKind.SESSION_TEXT),
            hits.map { it.kind },
        )
        assertEquals(listOf(290.0, 280.0, 240.0), hits.map { it.timeSec })
        assertEquals("b1", hits[0].row!!.id)
        assertEquals("batman", hits[0].profile)
        assertEquals("Wir fliegen im Juli nach Wien", hits[0].needle)
        assertEquals("user", hits[0].role)
    }

    @Test fun `title hit with umlauts`() = runBlocking {
        val ix = index(Backend(sessions, transcripts)); ix.load()
        val hits = ix.search("mueller", emptyList())
        val kinds = hits.map { it.kind }
        assertTrue(HitKind.SESSION_TITLE in kinds)
        assertTrue("the message with Mueller as well", HitKind.SESSION_TEXT in kinds)
        assertEquals("b2", hits.first { it.kind == HitKind.SESSION_TITLE }.row!!.id)
    }

    @Test fun `tool rows, private rows and non-message rows are not searched`() = runBlocking {
        val ix = index(Backend(sessions, transcripts)); ix.load()
        assertTrue(ix.search("private", emptyList()).isEmpty())
        assertTrue("tool call row", ix.search("system", emptyList()).none { it.kind == HitKind.SESSION_TEXT })
        assertEquals("the tool message with Wien Wien Wien is not a hit", 2, ix.search("wien", emptyList()).count { it.kind == HitKind.SESSION_TEXT })
    }

    @Test fun `automatic cron runs are not loaded, only their title can match`() = runBlocking {
        val b = Backend(sessions, transcripts)
        val ix = index(b); ix.load()
        assertFalse("b3 (cron) was not fetched", b.transcriptCalls.any { it.endsWith("/b3") })
        assertTrue(ix.search("morgenbrief", emptyList()).isEmpty())
        assertEquals(1, ix.search("cron-lauf", emptyList()).size)
    }

    @Test fun `only the newest conversations per contact are loaded`() = runBlocking {
        val many = (1..50).map { row("s$it", "Chat $it", it.toDouble()) }
        val b = Backend(mapOf("batman" to many), emptyMap())
        val ix = index(b, perContact = 30); ix.load()
        assertEquals(30, b.transcriptCalls.size)
        assertTrue("s50 is the newest", "batman/s50" in b.transcriptCalls)
        assertFalse("s20 is too old", "batman/s20" in b.transcriptCalls)
        assertEquals("titles of all 50 are searched", 1, ix.search("chat 20", emptyList()).size)
    }

    @Test fun `a conversation that cannot be read marks the result incomplete and does not stop the others`() = runBlocking {
        val ix = index(Backend(sessions, transcripts, failFor = setOf("b1"))); ix.load()
        assertTrue(ix.progress.value.incomplete)
        assertTrue(ix.search("kaesespaetzle", emptyList()).isNotEmpty())
    }

    @Test fun `a contact that cannot be listed marks incomplete`() = runBlocking {
        val b = object : ChatBackend by Backend(sessions, transcripts) {
            override suspend fun listSessionsPage(profile: String, limit: Int, cursor: String?): SessionPage =
                if (profile == "batman") throw java.io.IOException("down") else SessionPage(sessions[profile].orEmpty(), null)
        }
        val ix = index(b); ix.load()
        assertTrue(ix.progress.value.incomplete)
        assertEquals(1, ix.search("rezepte", emptyList()).size)
    }

    @Test fun `open conversations are searched too and a failing live call changes nothing`() = runBlocking {
        val open = row("open1", "Offenes Gespräch Kaffeemaschine", 400.0, source = "local")
        val withLive = object : ChatBackend by Backend(sessions, transcripts) {
            override suspend fun listLiveSessions(profile: String, limit: Int) = if (profile == "default") listOf(open) else emptyList()
        }
        val ix = index(withLive); ix.load()
        assertEquals(1, ix.search("kaffeemaschine", emptyList()).size)
        assertFalse(ix.progress.value.incomplete)

        val failing = object : ChatBackend by Backend(sessions, transcripts) {
            override suspend fun listLiveSessions(profile: String, limit: Int): List<SessionRow> = throw java.io.IOException("old server")
        }
        val ix2 = index(failing); ix2.load()
        assertFalse(ix2.progress.value.incomplete)
        assertEquals(1, ix2.search("rezepte", emptyList()).size)
    }

    @Test fun `a second load keeps what did not change`() = runBlocking {
        val b = Backend(sessions, transcripts)
        val ix = index(b); ix.load()
        val first = b.transcriptCalls.size
        ix.load()
        assertEquals("unchanged conversations are not read again", first, b.transcriptCalls.size)
    }

    @Test fun `too short or empty queries return nothing`() = runBlocking {
        val ix = index(Backend(sessions, transcripts)); ix.load()
        assertTrue(ix.search("", emptyList()).isEmpty())
        assertTrue(ix.search("w", emptyList()).isEmpty())
        assertTrue(ix.search("   ", emptyList()).isEmpty())
    }

    @Test fun `per conversation at most three hits and the result list is capped`() = runBlocking {
        val spam = (1..10).map { msg("user", "wien nummer $it", it.toDouble()) }
        val ix = index(Backend(mapOf("batman" to listOf(row("x", "X", 50.0))), mapOf("x" to spam))); ix.load()
        assertEquals(3, ix.search("wien", emptyList()).size)
        val inbox = (1..300).map { InboxItem("i$it", it.toLong(), "T", "wien $it", 3) }
        assertEquals(SearchIndex.MAX_HITS, ix.search("wien", inbox).size)
    }

    @Test fun `cancelling the load stops it and throws nothing else`() {
        val b = object : ChatBackend by Backend(sessions, transcripts) {
            override suspend fun transcript(profile: String, sessionId: String, limit: Int, cursor: String?): TranscriptPage {
                kotlinx.coroutines.delay(10_000); return TranscriptPage(emptyList(), null, true)
            }
        }
        val ix = index(b)
        val t = kotlin.concurrent.thread { runBlocking { try { kotlinx.coroutines.withTimeout(300) { ix.load() }; } catch (e: CancellationException) { /* expected */ } } }
        t.join(5_000)
        assertFalse("the load ended", t.isAlive)
    }

    @Test fun `nothing is found before the index exists, never an error`() {
        val ix = index(Backend(sessions, transcripts))
        assertTrue(ix.search("wien", emptyList()).isEmpty())
        assertNull(ix.search("wien", emptyList()).firstOrNull())
    }
}

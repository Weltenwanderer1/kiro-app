package app.kiro.protocol

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Contract tests: our parsers and reducer against frames recorded from a real Hermes 0.23.5 gateway
 * (`spike/fixtures/canonical`), and our request builders against the requests the recorder actually sent.
 * If a gateway update changes the wire, these fail before the app does.
 */
class ContractTest {

    // ---- every recorded frame parses ----------------------------------------------------------------------

    @Test
    fun everyRecordedFrameParsesIntoAKnownShape() {
        var total = 0
        for (name in Fixtures.names()) {
            for (rec in Fixtures.load(name).filter { it.dir == "recv" }) {
                val f = Frames.parse(rec.raw)
                assertFalse("$name: unparsed ${rec.raw.take(120)}", f is IncomingFrame.Unparsed)
                total++
            }
        }
        assertTrue("fixtures present", total > 500)
    }

    @Test
    fun gatewayNeverAsksTheClientAnythingOnTheCanonicalWire() {
        // clarify/approval are EVENTS here; if the gateway starts sending server requests the app must learn it.
        for (name in Fixtures.names()) {
            val reqs = Fixtures.incoming(name).filterIsInstance<IncomingFrame.ServerRequest>()
            assertTrue("$name: ${reqs.map { it.method }}", reqs.isEmpty())
        }
    }

    @Test
    fun handshakeStartsWithGatewayReadyAndCapabilitiesAreAccepted() {
        val first = Fixtures.events("01_connect").first()
        assertEquals("gateway.ready", first.type)
        assertEquals(true, first.payload.bool("session_authority"))
        val caps = Fixtures.resultOf("01_connect", "client.capabilities")
        assertTrue("approval" in caps.strings("server_requests"))
    }

    @Test
    fun ticketDialNegotiatesTheGatewaySubprotocol() {
        val meta = Fixtures.meta("01b_ticket_dial").toString()
        assertTrue(meta, meta.contains(WsLink.SUBPROTOCOL))
    }

    // ---- request builders == what the recorder sent ----------------------------------------------------------

    private fun sentParams(fixture: String, method: String) = Fixtures.sent(fixture).first { it.first == method }.second

    @Test
    fun requestBuildersMatchTheRecordedRequests() {
        val create = sentParams("02_turn_default", "session.create")
        val ours = Rpc.sessionCreate("default", "0.1.0")
        // The recorder also sent a title, which the app deliberately does not (get-or-create key).
        assertEquals(create.filterKeys { it != "title" }, ours)

        val sub = sentParams("02_turn_default", "prompt.submit")
        assertEquals(
            sub,
            Rpc.promptSubmit(
                sub.str("profile")!!, sub.str("session_id")!!, sub.str("text")!!, sub.str("submission_id")!!,
            ),
        )

        val clar = sentParams("03_clarify", "clarify.respond")
        assertEquals(
            clar,
            Rpc.clarifyRespond(
                clar.str("profile")!!, clar.str("session_id")!!, clar.long("execution_generation")!!,
                clar.str("prompt_id")!!, clar.str("answer")!!,
            ),
        )

        val appr = sentParams("04_approval_deny", "approval.respond")
        assertEquals(
            appr,
            Rpc.approvalRespond(
                appr.str("profile")!!, appr.str("session_id")!!, appr.long("execution_generation")!!,
                appr.str("prompt_id")!!, appr.str("choice")!!,
            ),
        )

        val intr = sentParams("05_interrupt", "session.interrupt")
        assertEquals(intr, Rpc.interrupt(intr.str("profile")!!, intr.str("session_id")!!, intr.long("execution_generation")!!))

        val steer = sentParams("05c_steer", "session.steer")
        assertEquals(
            steer,
            Rpc.steer(steer.str("profile")!!, steer.str("session_id")!!, steer.long("execution_generation")!!, steer.str("text")!!),
        )

        val list = sentParams("06_sessions", "session.list")
        assertEquals(list, Rpc.sessionList(list.str("profile")!!, list.long("limit")!!.toInt()))

        val resume = sentParams("06_sessions", "session.resume")
        assertEquals(resume, Rpc.sessionResume(resume.str("profile")!!, resume.str("session_id")!!))

        val tr = sentParams("06_sessions", "session.transcript")
        assertEquals(tr, Rpc.transcript(tr.str("profile")!!, tr.str("session_id")!!, tr.long("limit")!!.toInt(), null))

        val det = sentParams("06_sessions", "session.detach")
        assertEquals(det.filterKeys { it != "profile" }, Rpc.detach(det.str("session_id")!!, det.str("subscription_id")!!))

        val img = sentParams("07_attach", "image.attach_bytes")
        assertEquals(
            img,
            Rpc.imageAttachBytes(img.str("profile")!!, img.str("session_id")!!, img.str("content_base64")!!, img.str("filename")!!),
        )
        val file = sentParams("07_attach", "file.attach")
        assertEquals(file, Rpc.fileAttach(file.str("profile")!!, file.str("session_id")!!, file.str("data_url")!!, file.str("name")!!))

        val since = sentParams("11_reconnect_fast", "session.events.since")
        assertEquals(
            since,
            Rpc.eventsSince(since.str("profile")!!, since.str("session_id")!!, since.long("last_sequence")!!, since.str("replay_epoch")),
        )
    }

    @Test
    fun createRequestAnnouncesAMobileClientAndNeverSendsATitle() {
        val p = Rpc.sessionCreate("willie", "0.1.0")
        assertEquals("mobile", p.obj("client")!!.str("kind"))
        assertEquals("kiro-app", p.obj("client")!!.str("name"))
        assertNull(p["title"])
    }

    @Test
    fun imageSubmitCarriesAttachmentsAsPathAndMime() {
        val p = Rpc.promptSubmit("default", "s", "Schau", "id", listOf(StagedImage("a.png", "/x/a.png", "image/png")))
        val a = (p["attachments"] as JsonArray).single() as JsonObject
        assertEquals("/x/a.png", a.str("path"))
        assertEquals("image/png", a.str("mime"))
    }

    // ---- responses ------------------------------------------------------------------------------------------------

    @Test
    fun createSnapshotParses() {
        val snap = SessionSnapshot.parse(Fixtures.resultOf("02_turn_default", "session.create"))
        assertTrue(snap.sessionId.startsWith("local-"))
        assertEquals(snap.sessionId, snap.storedSessionId)
        assertFalse(snap.running)
        assertNotNull(snap.replayEpoch)
        assertNotNull(snap.subscriptionId)
    }

    @Test
    fun submitAnswerParsesAndBusySubmitIsQueued() {
        val first = Fixtures.resultOf("05b_busy_submit", "prompt.submit")
        assertEquals("queued", first.str("status")) // first call returned queued too (turn starts right after)
        val recs = Fixtures.load("05b_busy_submit")
        val answers = recs.filter { it.dir == "recv" && it.frame["result"]?.let { r -> (r as? JsonObject)?.str("admission_id") } != null }
        assertEquals(2, answers.size)
        val second = Admission(
            (answers[1].frame["result"] as JsonObject).str("admission_id")!!, "queued", null,
        )
        assertTrue(second.queued)
    }

    @Test
    fun sessionListRowsParseWithTitleFallback() {
        val rows = Fixtures.resultOf("06_sessions", "session.list").arr("sessions")!!.map { SessionRow.parse(it as JsonObject) }
        assertTrue(rows.isNotEmpty())
        assertTrue(rows.all { it.id.isNotBlank() })
        assertTrue(rows.all { it.displayTitle.de().isNotBlank() })
        val noTitle = SessionRow("x", "", null, null, null, 0, false, "Wie wird das Wetter?", null)
        assertEquals("Wie wird das Wetter?", noTitle.displayTitle.de())
        assertEquals("Neues Gespräch", (SessionRow("x", "", null, null, null, 0, false, null, null).displayTitle).de())
    }

    @Test
    fun transcriptRowsMapToChatItems() {
        val rows = Fixtures.resultOf("06_sessions", "session.transcript").arr("rows")!!.map { TranscriptRow.parse(it as JsonObject) }
        val items = ChatReducer.fromTranscript(rows.sortedBy { it.timestamp })
        assertTrue(items.first() is ChatItem.User)
        assertTrue(items.last() is ChatItem.Assistant)
        assertTrue(items.any { it is ChatItem.Tool })
    }

    @Test
    fun attachAnswersParse() {
        val img = Fixtures.resultOf("07_attach", "image.attach_bytes")
        assertEquals(true, img.bool("attached"))
        assertTrue(img.str("path")!!.endsWith(".png"))
        assertEquals("image/png", img.str("mime"))
        val file = Fixtures.resultOf("07_attach", "file.attach")
        assertTrue(file.str("ref_text")!!.startsWith("@file:"))
    }

    // ---- reducer over recorded turns ---------------------------------------------------------------------------------

    private fun fold(name: String): ChatState = ChatReducer.reduceAll(ChatState(), Fixtures.events(name))

    @Test
    fun plainTurnStreamsIntoOneFinishedAssistantBubble() {
        for (name in listOf("02_turn_default", "02_turn_willie", "02_turn_batman")) {
            val s = fold(name)
            val bubbles = s.items.filterIsInstance<ChatItem.Assistant>()
            assertEquals(name, 1, bubbles.size)
            assertFalse(name, bubbles[0].streaming)
            assertTrue(name, bubbles[0].text.isNotBlank())
            assertFalse(name, s.running)
            val complete = Fixtures.events(name).last { it.type == "message.complete" }
            assertEquals(name, complete.payload.str("text")!!.trim(), bubbles[0].text.trim())
        }
    }

    @Test
    fun toolActivityBecomesChipsThatFinish() {
        val s = fold("02_turn_willie")
        val tools = s.items.filterIsInstance<ChatItem.Tool>()
        assertEquals(1, tools.size)
        assertEquals("skill_view", tools[0].name)
        assertEquals(ToolState.DONE, tools[0].state)
    }

    @Test
    fun clarifyBecomesAnOpenCardThenSettles() {
        val events = Fixtures.events("03_clarify")
        val req = events.first { it.type == "clarify.request" }
        val mid = ChatReducer.reduceAll(ChatState(), events.takeWhile { it !== events.first { e -> e.type == "clarify.settled" } })
        val card = mid.items.filterIsInstance<ChatItem.Prompt>().single()
        assertEquals("clarify", card.kind)
        assertEquals(PromptState.OPEN, card.state)
        assertEquals(listOf("Rot (Recommended)", "Blau"), card.choices)
        assertEquals(req.payload.str("prompt_id"), card.id.removePrefix("p:"))
        assertEquals(1L, card.generation)
        assertTrue(mid.hasOpenPrompt)

        val end = ChatReducer.reduceAll(ChatState(), events)
        assertEquals(PromptState.SETTLED, end.items.filterIsInstance<ChatItem.Prompt>().single().state)
        assertFalse(end.hasOpenPrompt)
        assertFalse(end.running)
    }

    @Test
    fun answeringLocallyMarksTheCardAnswered() {
        val events = Fixtures.events("03_clarify")
        val mid = ChatReducer.reduceAll(ChatState(), events.takeWhile { it.type != "clarify.settled" })
        val card = mid.items.filterIsInstance<ChatItem.Prompt>().single()
        val s = ChatReducer.settlePrompt(mid, card.id.removePrefix("p:"), "Blau")
        val answered = s.items.filterIsInstance<ChatItem.Prompt>().single()
        assertEquals(PromptState.ANSWERED, answered.state)
        assertEquals("Blau", answered.answer)
        // the server's later `settled` must not overwrite the answer
        val after = ChatReducer.reduceAll(s, events.dropWhile { it.type != "clarify.settled" })
        assertEquals("Blau", after.items.filterIsInstance<ChatItem.Prompt>().single().answer)
    }

    @Test
    fun approvalCardCarriesCommandAndTheServersChoices() {
        val events = Fixtures.events("04_approval_deny")
        val req = events.first { it.type == "approval.request" }
        val s = ChatReducer.reduceAll(ChatState(), events.takeWhile { it.type != "approval.settled" })
        val card = s.items.filterIsInstance<ChatItem.Prompt>().single()
        assertTrue(card.isApproval)
        assertEquals(req.payload.strings("choices"), card.choices)
        assertTrue("deny" in card.choices && "once" in card.choices)
        assertTrue(card.detail!!.contains(req.payload.str("command")!!))
    }

    @Test
    fun interruptEndsTheTurnWithANotice() {
        val s = fold("05_interrupt")
        assertFalse(s.running)
        val bubble = s.items.filterIsInstance<ChatItem.Assistant>().single()
        assertFalse(bubble.streaming)
        assertEquals("interrupted", bubble.status)
        assertTrue(s.items.any { it is ChatItem.Notice })
        assertTrue(bubble.text.startsWith("1\n2\n3"))
    }

    @Test
    fun steerProducesTwoBubblesAndTheSecondKeepsItsOwnText() {
        val s = fold("05c_steer")
        val bubbles = s.items.filterIsInstance<ChatItem.Assistant>()
        assertEquals(2, bubbles.size)
        assertTrue(bubbles.none { it.streaming })
        assertTrue(bubbles[0].text.startsWith("1\n2\n3"))
        assertTrue(bubbles[1].text.endsWith("Fertig."))
        assertFalse(s.running)
    }

    @Test
    fun queuedPromptRunsAsItsOwnGeneration() {
        val s = fold("05b_busy_submit")
        val bubbles = s.items.filterIsInstance<ChatItem.Assistant>()
        assertEquals(2, bubbles.size)
        assertEquals("fertig", bubbles[1].text)
        assertEquals(2L, s.executionGeneration)
        assertFalse(s.running)
    }

    @Test
    fun replayedEventsAreIdempotent() {
        val events = Fixtures.events("05c_steer")
        val once = ChatReducer.reduceAll(ChatState(), events)
        val twice = ChatReducer.reduceAll(once, events) // same seqs again, as after a reconnect
        assertEquals(once, twice)
        // and a partial overlap (events.since with an older cursor)
        val partial = ChatReducer.reduceAll(ChatReducer.reduceAll(ChatState(), events.take(40)), events.drop(20))
        assertEquals(once.items, partial.items)
    }

    @Test
    fun midTurnDisconnectIsHealedByEventsSince() {
        val all = Fixtures.events("11c_reconnect_midturn")
        val replayed = Fixtures.resultOf("11c_reconnect_midturn", "session.events.since").arr("events")!!
            .map { Frames.parse("""{"method":"event","params":$it}""") as IncomingFrame.Event }
        assertTrue("replay carried the missing tail", replayed.any { it.type == "message.complete" })
        // The first socket saw only the events before the drop...
        val firstSocketSeen = all.filter { e -> replayed.none { it.seq == e.seq && e.seq != null } }
        val partial = ChatReducer.reduceAll(ChatState(), firstSocketSeen)
        val healed = ChatReducer.reduceAll(partial, replayed)
        val bubble = healed.items.filterIsInstance<ChatItem.Assistant>().single()
        assertFalse(bubble.streaming)
        assertTrue(bubble.text.endsWith("60"))
        assertFalse(healed.running)
    }

    @Test
    fun resumeSnapshotWithoutPromptsSettlesStaleCards() {
        val events = Fixtures.events("03_clarify")
        val mid = ChatReducer.reduceAll(ChatState(), events.takeWhile { it.type != "clarify.settled" })
        val snap = SessionSnapshot.parse(Fixtures.resultOf("11_reconnect_fast", "session.resume"))
        val s = ChatReducer.applySnapshot(mid, snap)
        assertEquals(PromptState.SETTLED, s.items.filterIsInstance<ChatItem.Prompt>().single().state)
    }

    @Test
    fun deltaWithOverlapIsAuthoritativeAndGapsDoNotDropText() {
        fun delta(seq: Long, text: String, offset: Long) = IncomingFrame.Event(
            "message.delta", "s", buildJsonObject { put("text", text); put("turn_id", "t"); put("segment", 0); put("offset", offset) },
            seq, 1, "a", "e",
        )
        val s = ChatReducer.reduceAll(ChatState(), listOf(delta(1, "Hall", 0), delta(2, "llo Welt", 2)))
        assertEquals("Hallo Welt", s.items.filterIsInstance<ChatItem.Assistant>().single().text)
        val gap = ChatReducer.reduceAll(ChatState(), listOf(delta(1, "ab", 0), delta(2, "ef", 4)))
        assertEquals("abef", gap.items.filterIsInstance<ChatItem.Assistant>().single().text)
    }

    @Test
    fun eventsWithoutSeqAreIgnoredByTheReducerButParsed() {
        val ev = Frames.parse("""{"jsonrpc":"2.0","method":"event","params":{"type":"sessions.changed","session_id":"","payload":{}}}""")
        assertTrue(ev is IncomingFrame.Event)
        val s = ChatReducer.reduce(ChatState(), ev as IncomingFrame.Event)
        assertEquals(ChatState(), s)
    }

    // ---- frames ---------------------------------------------------------------------------------------------------------

    @Test
    fun responsesAndErrorsParse() {
        val ok = Frames.parse("""{"jsonrpc":"2.0","id":7,"result":{"a":1}}""") as IncomingFrame.Response
        assertEquals(7L, ok.id)
        assertNull(ok.error)
        val err = Frames.parse(
            """{"jsonrpc":"2.0","id":8,"error":{"code":4001,"message":"nope","data":{"reason":"stale_generation"}}}""",
        ) as IncomingFrame.Response
        assertEquals("stale_generation", err.error!!.reason)
        assertEquals(4001, err.error!!.code)
        assertTrue(Frames.parse("not json") is IncomingFrame.Unparsed)
        assertTrue(Frames.parse("[1,2]") is IncomingFrame.Unparsed)
    }

    @Test
    fun serverRequestsAreRecognisedAndAnsweredWithMethodNotFound() {
        val f = Frames.parse("""{"jsonrpc":"2.0","id":"abc","method":"approval.request","params":{}}""") as IncomingFrame.ServerRequest
        assertEquals("approval.request", f.method)
        val reply = GatewayJson.parseToJsonElement(Frames.methodNotFound(f.id)) as JsonObject
        assertEquals(JsonPrimitive("abc"), reply["id"])
        assertEquals(-32601L, reply.obj("error")!!.long("code"))
        assertTrue(reply["result"] == null || reply["result"] is JsonNull)
    }
}

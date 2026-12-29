package app.kiro.protocol

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 0.14.4: the server's own messages are notices the reader can hide, and they are never mistaken for the user's words. */
class ServerNoticesTest {
    private fun row(text: String, kind: String? = null) =
        TranscriptRow("user", text, null, null, null, 1, 1.0, "message", kind)

    private fun event(type: String, payload: JsonObject) =
        IncomingFrame.Event(type, "s1", payload, seq = 1, executionGeneration = 1, admissionId = null, replayEpoch = null)

    private val finished = "[IMPORTANT: Background process proc_b601d5f1f0ca completed normally (exit code 0).\n" +
        "Command: hermes -p notes chat -Q --oneshot --query-file \"C:/Users/x/report.md\"\n" +
        "Output: …]"

    @Test fun theGatewaySaysWhichRowsItWroteItself() {
        for (kind in listOf("internal_notification", "process_complete", "async_delegation_complete")) {
            assertTrue(kind, ChatReducer.isServerNotice(row(finished, kind)))
        }
    }

    @Test fun anOlderSessionWithoutAKindIsRecognisedByItsOpening() {
        assertTrue(ChatReducer.isServerNotice(row(finished)))
        assertTrue(ChatReducer.isServerNotice(row("Cronjob Response: Wetterbericht")))
        assertTrue(ChatReducer.isServerNotice(row("[kanban] Task t_1 completed.")))
        assertTrue(ChatReducer.isServerNotice(row("A background subagent you dispatched earlier has finished. Summary: …")))
        assertTrue(ChatReducer.isServerNotice(row("  [System: The active model for this chat has changed to X]")))
    }

    @Test fun wordsAPersonWroteAreNotNotices() {
        assertFalse(ChatReducer.isServerNotice(row("Was schreibt der Server da?")))
        assertFalse(ChatReducer.isServerNotice(row("Hintergrundprozess bitte stoppen")))
        assertFalse(ChatReducer.isServerNotice(row("Ich schreib [kanban] in den Text")))
        assertFalse(ChatReducer.isServerNotice(row(finished).copy(role = "assistant")))
    }

    @Test fun aNoticeShowsItsTitleNotTheHeader() {
        assertEquals(
            "Background process proc_b601d5f1f0ca completed normally (exit code 0).\n" +
                "Command: hermes -p notes chat -Q --oneshot --query-file \"C:/Users/x/report.md\"",
            ChatReducer.noticeText(finished),
        )
        assertEquals("Cronjob Response: Wetterbericht", ChatReducer.noticeText("Cronjob Response: Wetterbericht"))
        assertEquals("nichts danach", ChatReducer.noticeText("[IMPORTANT: nichts danach"))
    }

    @Test fun aReloadedNoticeIsItsOwnRowAndHiddenUnlessAsked() {
        val items = ChatReducer.fromTranscript(listOf(row(finished, "process_complete"), row("Bitte den Bericht prüfen.")))
        assertTrue(items[0] is ChatItem.Notice)
        assertTrue(items[1] is ChatItem.User)
        // Hiding is done by the chat screen; the reducer keeps both rows so the setting can bring the notice back.
        assertEquals(2, items.size)
        assertTrue(items[0].id.startsWith("h:n:"))
    }

    @Test fun aTurnTheServerStartedHasANoticeAnswerToo() {
        val payload = JsonObject(
            mapOf(
                "messages" to kotlinx.serialization.json.JsonArray(
                    listOf(JsonObject(mapOf("role" to JsonPrimitive("user"), "text" to JsonPrimitive(finished)))),
                ),
            ),
        )
        val ev = event("message.start", payload)
        val state = ChatReducer.reduce(ChatState(), ev)
        assertTrue("the turn is a notice turn", state.noticeTurn)
        val own = event("message.start", JsonObject(mapOf("messages" to kotlinx.serialization.json.JsonArray(
            listOf(JsonObject(mapOf("role" to JsonPrimitive("user"), "text" to JsonPrimitive("Wie geht es dir?")))),
        ))))
        assertFalse("the user's own message is not", ChatReducer.reduce(ChatState(), own).noticeTurn)
    }

    @Test fun typedAutomationIsQuietAcrossReplayEvenWhenOnlyTheFinalTextArrives() {
        val payload = JsonObject(mapOf("display_kind" to JsonPrimitive("process_complete"), "display_text" to JsonPrimitive("Process finished")))
        val start = event("message.start", payload)
        val end = event("message.complete", JsonObject(mapOf("text" to JsonPrimitive("Background response")))).copy(seq = 2)
        val replay = ChatReducer.reduceAll(ChatState(), listOf(start, end, end))
        assertTrue(replay.items.filterIsInstance<ChatItem.Assistant>().single().notice)
    }

    @Test fun resumeOfAnActiveAutomationRemainsQuietWhenTheStartFrameWasMissed() {
        val snapshot = SessionSnapshot.parse(GatewayJson.parseToJsonElement(
            """{"session_id":"local-1","running":true,"execution_generation":3,"pending":[
                {"admission_id":"producer","status":"started","automation":true,"input_id":"[\"kanban-wake\",\"fixture\",\"1\"]"},
                {"admission_id":"steer","status":"started","automation":false,"steering":true},
                {"admission_id":"queued","status":"queued","automation":false}]}""",
        ) as JsonObject)
        val resumed = ChatReducer.applySnapshot(ChatState(), snapshot)
        assertTrue(resumed.noticeTurn)
        val terminal = event("message.complete", JsonObject(mapOf("text" to JsonPrimitive("Background response")))).copy(executionGeneration = 3)
        val settled = ChatReducer.applySnapshot(ChatReducer.reduce(resumed, terminal), snapshot.copy(running = false, pending = emptyList()))
        assertTrue(settled.items.filterIsInstance<ChatItem.Assistant>().single().notice)
        assertTrue(settled.noticeTurn)
        assertNull(settled.completedReply)
        val human = ChatReducer.applySnapshot(settled, snapshot.copy(executionGeneration = 4, pending = listOf(snapshot.pending.first().copy(automation = false))))
        assertFalse(human.noticeTurn)
    }

    @Test fun producerWithoutAStartCardIsClassifiedByTheRunningAdmissionButInternalApiInputIsNot() {
        val emptyStart = event("message.start", JsonObject(emptyMap()))
        fun info(inputId: String) = event("session.info", GatewayJson.parseToJsonElement(
            """{"running":true,"pending":[{"admission_id":"fixture","status":"started","automation":true,"input_id":$inputId}]}""",
        ) as JsonObject).copy(seq = 2)
        val producer = info(""""[\"cron\",\"fixture\",\"run\"]"""")
        val api = info(""""api-request-1"""")
        val running = ChatReducer.reduce(ChatState(), emptyStart)
        val classified = ChatReducer.reduce(running, producer)
        assertTrue(classified.noticeTurn)
        val delta = event("message.delta", JsonObject(mapOf("turn_id" to JsonPrimitive("turn"), "text" to JsonPrimitive("Producer reply")))).copy(seq = 3)
        assertTrue(ChatReducer.reduce(classified, delta).items.filterIsInstance<ChatItem.Assistant>().single().notice)
        assertFalse(ChatReducer.reduce(running, api).noticeTurn)
        val humanStart = emptyStart.copy(payload = JsonObject(mapOf("user_text" to JsonPrimitive("Human message in a batch"))))
        assertFalse(ChatReducer.reduceAll(ChatState(), listOf(humanStart, producer)).noticeTurn)
    }

    @Test fun publicHumanPromptIsNotSubjectToLegacyMarkerMatching() {
        val start = event("message.start", JsonObject(mapOf("user_text" to JsonPrimitive(finished))))
        assertFalse(ChatReducer.reduce(ChatState(), start).noticeTurn)
    }

    @Test fun backgroundPromptsAndFailedTurnsStayVisible() {
        val start = event("message.start", JsonObject(mapOf("display_kind" to JsonPrimitive("process_complete"))))
        val clarify = event("clarify.request", JsonObject(mapOf("prompt_id" to JsonPrimitive("q"), "kind" to JsonPrimitive("clarify"), "question" to JsonPrimitive("Which file?")))).copy(seq = 2)
        val approve = event("approval.request", JsonObject(mapOf("prompt_id" to JsonPrimitive("a"), "kind" to JsonPrimitive("approval"), "command" to JsonPrimitive("edit report")))).copy(seq = 3)
        val end = event("message.complete", JsonObject(mapOf("status" to JsonPrimitive("error"), "text" to JsonPrimitive("Something failed")))).copy(seq = 4)
        val items = ChatReducer.reduceAll(ChatState(), listOf(start, clarify, approve, end)).items
        assertEquals(2, items.filterIsInstance<ChatItem.Prompt>().size)
        assertFalse(items.filterIsInstance<ChatItem.Assistant>().single().notice)
    }

    @Test fun aNewHumanStartDoesNotRewriteAnUnsettledNoticeBubble() {
        val first = event("message.start", JsonObject(mapOf("display_kind" to JsonPrimitive("process_complete"))))
        val delta = event("message.delta", JsonObject(mapOf("turn_id" to JsonPrimitive("automation"), "text" to JsonPrimitive("Internal response")))).copy(seq = 2)
        val next = event("message.start", JsonObject(mapOf("user_text" to JsonPrimitive("Actual question")))).copy(seq = 3, executionGeneration = 2)
        val end = event("message.complete", JsonObject(mapOf("text" to JsonPrimitive("Actual reply")))).copy(seq = 4, executionGeneration = 2)
        val answers = ChatReducer.reduceAll(ChatState(), listOf(first, delta, next, end)).items.filterIsInstance<ChatItem.Assistant>()
        assertEquals(listOf("Internal response", "Actual reply"), answers.map { it.text })
        assertEquals(listOf(true, false), answers.map { it.notice })
    }

    @Test fun aFailedTranscriptBoundaryRemainsVisibleAfterANotice() {
        val failed = row("The turn could not finish", "failed_turn").copy(role = "assistant")
        val items = ChatReducer.fromTranscript(listOf(row(finished), failed))
        val error = items.filterIsInstance<ChatItem.Assistant>().single()
        assertEquals("error", error.status)
        assertFalse(error.notice)
    }

    @Test fun anEmptyOrProducerCompletionDoesNotRepeatThePreviousHumanReply() {
        val old = ChatState(items = listOf(ChatItem.Assistant("old", "Old reply", false)), completedReply = "Old reply")
        val start = event("message.start", JsonObject(mapOf("display_kind" to JsonPrimitive("process_complete"))))
        val complete = event("message.complete", JsonObject(emptyMap())).copy(seq = 2)
        val notice = ChatReducer.reduceAll(old, listOf(start, complete))
        assertEquals(null, notice.completedReply)
        val next = start.copy(seq = 3, payload = JsonObject(mapOf("user_text" to JsonPrimitive("What happened?"))))
        val reply = complete.copy(seq = 4, payload = JsonObject(mapOf("text" to JsonPrimitive("Actual reply"))))
        assertEquals("Actual reply", ChatReducer.reduceAll(notice, listOf(next, reply)).completedReply)
    }

    @Test fun aModelSwitchMarkerIsNotASeparateTurn() {
        val human = row("What is the status?")
        val marker = row("[System: The active model for this chat has changed to X]", "model_switch")
        val answer = row("Here is the status").copy(role = "assistant")
        val items = ChatReducer.fromTranscript(listOf(human, marker, answer))
        assertEquals(1, items.filterIsInstance<ChatItem.Notice>().size)
        assertFalse(items.filterIsInstance<ChatItem.Assistant>().single().notice)
    }

    @Test fun transcriptAssociatesAssistantSegmentsWithTheirOwnUserTurn() {
        val a = row("Reply").copy(role = "assistant")
        val tool = row("").copy(role = "tool")
        val human = TranscriptRow.parse(GatewayJson.parseToJsonElement(
            """{"role":"user","text":"Cronjob Response: my own heading","display_kind":"internal_notification","display_metadata":{"presentation":"user"}}""",
        ) as JsonObject)
        val notice = TranscriptRow.parse(GatewayJson.parseToJsonElement(
            """{"role":"user","text":"Background event","display_metadata":{"presentation":"notice"}}""",
        ) as JsonObject)
        val items = ChatReducer.fromTranscript(listOf(notice, a, tool, a, human, a, row(finished), a, row(""), a))
        assertEquals(listOf(true, true, false, true, false), items.filterIsInstance<ChatItem.Assistant>().map { it.notice })
        assertEquals(human.text, items.filterIsInstance<ChatItem.User>().single().text)
    }
}

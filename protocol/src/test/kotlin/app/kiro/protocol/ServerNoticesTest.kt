package app.kiro.protocol

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
}

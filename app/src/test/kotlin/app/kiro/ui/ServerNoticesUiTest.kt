package app.kiro.ui

import app.kiro.protocol.ChatItem
import app.kiro.protocol.verbatim
import org.junit.Assert.assertEquals
import org.junit.Test

/** 0.14.4: the server's notices ("[IMPORTANT: Background process … finished]") can stay hidden; nothing else disappears. */
class ServerNoticesUiTest {
    private val items = listOf(
        ChatItem.User("u1", "Bitte den Bericht prüfen."),
        ChatItem.Notice("n1", verbatim("Command: hermes -p notes chat --oneshot …")),
        ChatItem.Assistant("a1", "Der Bericht ist da.", streaming = false, notice = true),
        ChatItem.Assistant("a2", "Hier ist die Antwort.", streaming = false),
        ChatItem.System("s1", null, verbatim("Verbindung verloren"), true),
    )

    private fun ids(showNotices: Boolean) = groupRows(items, showTools = false, showNotices = showNotices).map { (it as Row_.One).item.id }

    @Test fun offHidesTheServersOwnRowsAndTheAnswersToThem() {
        assertEquals(listOf("u1", "a2", "s1"), ids(showNotices = false))
    }

    @Test fun onShowsEverythingInOrder() {
        assertEquals(listOf("u1", "n1", "a1", "a2", "s1"), ids(showNotices = true))
    }
}

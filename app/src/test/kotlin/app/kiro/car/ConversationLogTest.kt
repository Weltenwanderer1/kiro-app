package app.kiro.car

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ConversationLogTest {
    private var now = 1_000_000L
    private fun log(maxLines: Int = 6) = ConversationLog(clock = { now }, maxLines = maxLines, maxAgeMs = 60_000L)

    @Test fun `lines come back oldest first and per contact`() {
        val l = log()
        l.add("default", CarLine.Who.AGENT, "eins")
        l.add("willie", CarLine.Who.AGENT, "andere")
        l.add("default", CarLine.Who.USER, "zwei")
        assertEquals(listOf("eins", "zwei"), l.lines("default").map { it.text })
        assertEquals(listOf("andere"), l.lines("willie").map { it.text })
        assertTrue(l.lines("batman").isEmpty())
    }

    @Test fun `only the newest lines are kept`() {
        val l = log(maxLines = 3)
        repeat(5) { l.add("default", CarLine.Who.AGENT, "n$it") }
        assertEquals(listOf("n2", "n3", "n4"), l.lines("default").map { it.text })
    }

    @Test fun `old lines expire`() {
        val l = log()
        l.add("default", CarLine.Who.AGENT, "alt")
        now += 61_000
        l.add("default", CarLine.Who.AGENT, "neu")
        assertEquals(listOf("neu"), l.lines("default").map { it.text })
    }

    @Test fun `clear drops one contact or all`() {
        val l = log()
        l.add("default", CarLine.Who.AGENT, "a"); l.add("willie", CarLine.Who.AGENT, "b")
        l.clear("default")
        assertTrue(l.lines("default").isEmpty())
        assertEquals(1, l.lines("willie").size)
        l.clearAll()
        assertTrue(l.lines("willie").isEmpty())
    }
}

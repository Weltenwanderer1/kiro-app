package app.kiro.push

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The stream address from the settings (0.10): the old form for an upgraded install, the "ntfy server URL" for everyone else. */
class NtfySettingsTest {
    @Test fun `the old form is unchanged - gateway host, port, both topics`() {
        val old = NtfyEndpoint.url("http://100.64.0.1:9120", 2586, "abc")
        assertEquals("http://100.64.0.1:2586/kiro,kiro-act/json?since=abc", old.toString())
        val now = NtfyEndpoint.streamUrl("http://100.64.0.1:9120", "", 2586, listOf("kiro", "kiro-act"), "abc")
        assertEquals(old, now)
    }

    @Test fun `an https gateway keeps its scheme and gets the push port`() {
        assertEquals("https://my-server.my-tailnet.ts.net:2586/t1/json", NtfyEndpoint.streamUrl("https://my-server.my-tailnet.ts.net", "", 2586, listOf("t1"))!!.toString())
    }

    @Test fun `an own ntfy url wins and keeps its path, so a reverse proxy works`() {
        assertEquals("https://ntfy.example.org/t1,t2/json", NtfyEndpoint.streamUrl("http://100.64.0.1:9120", "https://ntfy.example.org", 2586, listOf("t1", "t2"))!!.toString())
        assertEquals("https://example.org/ntfy/t1/json?since=5", NtfyEndpoint.streamUrl("https://x", "https://example.org/ntfy/", 1, listOf("t1"), "5")!!.toString())
        assertEquals("http://192.168.1.9:8080/t1/json", NtfyEndpoint.streamUrl("https://x", "192.168.1.9:8080", 1, listOf("t1"))!!.toString())
    }

    @Test fun `no topic or no usable address is no stream`() {
        assertNull(NtfyEndpoint.streamUrl("https://x", "https://ntfy.example.org", 2586, emptyList()))
        assertNull(NtfyEndpoint.streamUrl("", "", 2586, listOf("t1")))
        assertNull(NtfyEndpoint.streamUrl("https://x", "", 0, listOf("t1")))
        assertNull(NtfyEndpoint.streamUrl("https://x", "ht!tp://", 2586, listOf("t1")))
    }

    @Test fun `topics are cleaned`() {
        assertEquals("abc_1-X", NtfyEndpoint.cleanTopic(" abc_1-X "))
        assertEquals("", NtfyEndpoint.cleanTopic("a/b"))
        assertEquals("", NtfyEndpoint.cleanTopic("a,b"))
        assertEquals("", NtfyEndpoint.cleanTopic("x".repeat(65)))
        assertEquals("", NtfyEndpoint.cleanTopic(null))
        assertEquals(listOf("a", "b", "c"), NtfyEndpoint.parseTopics("a, b;c a"))
        assertEquals(5, NtfyEndpoint.parseTopics("a b c d e f g").size)
    }
}

package app.kiro

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 0.10: no personal data in the APK. The source of the app must not hold an address of the Tailscale range (a literal
 * from `100.64.0.0` to `100.127.255.255`), no built-in server, and no clear-text exception for one host. A server for an install
 * from before 0.10 has its address stored by its sign-in; no server address is built in or injected at build time.
 */
class NoPersonalDataTest {
    private val main: File = listOf("src/main", "app/src/main").map(::File).first { it.isDirectory }

    private val tailscaleLiteral = Regex("""(?<![0-9.])100\.(6[4-9]|[7-9][0-9]|1[01][0-9]|12[0-7])\.[0-9]{1,3}\.[0-9]{1,3}(?![0-9])""")

    private fun sources(): List<File> = main.walkTopDown().filter { it.isFile && it.extension in setOf("kt", "xml", "kts", "java", "json", "txt", "md", "properties") }.toList()

    @Test fun `no address of the Tailscale range anywhere in app src main`() {
        val files = sources()
        assertTrue("the scan found the sources", files.size > 100)
        val hits = files.flatMap { f -> f.readLines().mapIndexedNotNull { i, line -> if (tailscaleLiteral.containsMatchIn(line)) "${f.relativeTo(main)}:${i + 1}" else null } }
        assertEquals("a 100.64.0.0/10 address literal in the app sources", emptyList<String>(), hits)
    }

    @Test fun `the scan itself recognises the whole range and nothing around it`() {
        for (s in listOf("100.64.0.0", "100.64.0.1", "100.100.100.100", "100.127.255.255", "x=\"http://100.99.1.2:9120\"")) assertTrue(s, tailscaleLiteral.containsMatchIn(s))
        for (s in listOf("100.63.255.255", "100.128.0.0", "1100.64.0.1", "100.64.0.1234", "9.100.64.0.1", "100.6.0.1")) assertFalse(s, tailscaleLiteral.containsMatchIn(s))
    }

    @Test fun `the network security config has no host of its own`() {
        val text = File(main, "res/xml/network_security_config.xml").readText()
        assertFalse("no domain-config: the clear-text rule lives in the interceptor", "<domain" in text)
        assertFalse(tailscaleLiteral.containsMatchIn(text))
    }

    @Test fun `no built-in server address`() {
        val settings = File(main, "kotlin/app/kiro/data/Settings.kt").readText()
        assertFalse("DEFAULT_SERVER is gone", "DEFAULT_SERVER" in settings)
        val all = sources().filter { it.extension == "kt" }.joinToString("\n") { it.readText() }
        assertFalse("DEFAULT_SERVER is gone", "DEFAULT_SERVER" in all)
    }

    @Test fun `no legacy-server mechanism is left in the build`() {
        val gradle = File(main.parentFile.parentFile, "build.gradle.kts").readText()
        assertFalse("kiro.legacyServer" in gradle)
        assertFalse("LEGACY_SERVER" in gradle)
        assertFalse(tailscaleLiteral.containsMatchIn(gradle))
        val all = sources().filter { it.extension == "kt" }.joinToString("\n") { it.readText() }
        assertFalse("LEGACY_SERVER" in all)
    }
}

package app.kiro.protocol

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.security.MessageDigest

/**
 * Live probe of the model pick against the real gateway (Spec 0.1.4, acceptance 3). It runs the app's own code
 * (`WsLink`, `GatewayApi`, `ChatController`) and uses Mistral models only (the Claude quota stays untouched).
 *
 * Off by default: it needs `KIRO_LIVE_PROBE=<base url>` and the dashboard session token (env or `~/.hermes/.env`;
 * read at run time, never printed or stored). Results go to the file named by `KIRO_LIVE_OUT` (default
 * `build/live-model-probe.txt`). Leaves one chat per run in the profile's history, titled by its first message.
 */
class LiveModelProbe {

    private fun token(): String {
        System.getenv("HERMES_DASHBOARD_SESSION_TOKEN")?.takeIf { it.isNotBlank() }?.let { return it }
        val env = File(System.getProperty("user.home"), ".hermes/.env")
        return env.readLines().firstOrNull { it.startsWith("HERMES_DASHBOARD_SESSION_TOKEN=") }
            ?.substringAfter('=')?.trim()?.trim('"', '\'') ?: error("no session token")
    }

    private fun md5(f: File): String =
        MessageDigest.getInstance("MD5").digest(f.readBytes()).joinToString("") { "%02x".format(it) }

    @Test
    fun pickModelThenTurnAnswersWithThePickedModelAndConfigStaysUntouched() = runBlocking {
        val base = System.getenv("KIRO_LIVE_PROBE")
        assumeTrue("set KIRO_LIVE_PROBE=<base url> to run against the real gateway", !base.isNullOrBlank())
        val out = File(System.getenv("KIRO_LIVE_OUT") ?: "build/live-model-probe.txt").also { it.parentFile?.mkdirs() }
        val lines = mutableListOf<String>()
        fun note(s: String) { lines += s; out.writeText(lines.joinToString("\n") + "\n") }

        val config = File(System.getProperty("user.home"), ".hermes/config.yaml")
        val before = md5(config)
        note("config.yaml md5 before: $before")

        val tok = token()
        val http = GatewayHttp(
            base!!,
            OkHttpClient.Builder().addInterceptor { c -> c.proceed(c.request().newBuilder().header("X-Hermes-Session-Token", tok).build()) }.build(),
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val client = GatewayClient({ WsLink.open(http) }, scope)
            val api = GatewayApi(client, "0.1.4-probe")
            client.start()
            assertTrue("gateway reachable", client.awaitConnected(20_000))
            val c = ChatController("default", api, scope, client.events, client.state)
            c.attach()

            // catalogue + filter
            c.loadCatalog()
            val cat = c.catalog.value.catalog
            assertNotNull(c.catalog.value.error?.debug(), cat)
            note("catalogue: default=${cat!!.defaultModel}@${cat.defaultProvider}; groups=${cat.groups.map { "${it.slug}(${it.main.size}+${it.more.size})" }}")
            assertEquals(listOf("claude-subscription-directsdk-experimental", "mistral"), cat.groups.map { it.slug })
            val mistral = cat.groups.first { it.slug == "mistral" }
            val deepseek = (mistral.main + mistral.more).first { it.id == "deepseek-v4-1-flash-1017" }
            val small = (mistral.main + mistral.more).first { it.id == "mistral-small-latest" }

            fun answers() = c.state.value.chat.items.count { it is ChatItem.Assistant }

            // A turn is over when a new answer bubble exists, nothing streams and the gateway says idle again
            // (right after `send` returns the turn may not have started yet, so "not running" alone proves nothing).
            suspend fun waitIdle(label: String, answersBefore: Int) = withTimeout(120_000) {
                while (true) {
                    val s = c.state.value
                    val streaming = s.chat.items.any { it is ChatItem.Assistant && it.streaming }
                    if (answers() > answersBefore && !streaming && !s.chat.running && s.chat.usage?.model != null) break
                    delay(200)
                }
                note("  $label: done, usage.model=${c.state.value.chat.usage?.model}")
            }

            // A. new chat: pick before the first message (held), then send -> create, mutate, submit
            c.open(null)
            c.pickModel(deepseek)
            c.pickEffort("low")
            assertEquals("held until the session exists", "deepseek-v4-1-flash-1017", c.state.value.pending?.model)
            c.send("Kiro-App Probe (Modellwahl, 0.1.4): antworte nur mit: OK")
            waitIdle("A (draft pick -> turn)", 0)
            val a = c.state.value
            note("A: confirmed=${a.chat.selection} chip='${a.chipText(cat)}' rev=${a.chat.revision} gen=${a.chat.executionGeneration} notice=${a.modelNotice}")
            assertNull(a.modelNotice)
            assertEquals("deepseek-v4-1-flash-1017", a.chat.usage?.model)
            assertEquals("low", a.chat.selection.effort)
            val sid = a.sessionId!!
            val resumed = api.resumeSession("default", sid)
            note("A: resume says ${resumed.selection} rev=${resumed.revision}")
            assertEquals("deepseek-v4-1-flash-1017", resumed.selection.model)

            // B. idle pick on the open chat -> next turn answers with the new model
            c.pickModel(small)
            val b0 = c.state.value
            note("B: after pick confirmed=${b0.chat.selection} pending=${b0.pending} notice=${b0.modelNotice}")
            assertNull(b0.pending)
            assertEquals("mistral-small-latest", b0.chat.selection.model)
            val nB = answers()
            c.send("Antworte nur mit: OK")
            waitIdle("B (idle pick -> turn)", nB)
            assertEquals("mistral-small-latest", c.state.value.chat.usage?.model)

            // C. pick while an answer streams -> held, applied after the turn, next turn uses it
            val nC = answers()
            c.send("Zähl langsam von eins bis zwanzig, jede Zahl in eine eigene Zeile.")
            withTimeout(60_000) { while (!c.state.value.chat.running) delay(50) }
            c.pickModel(deepseek)
            val held = c.state.value
            note("C: mid-turn pick pending=${held.pending?.model} running=${held.chat.running} calls so far: nothing sent while running")
            assertEquals("deepseek-v4-1-flash-1017", held.pending?.model)
            waitIdle("C (turn)", nC)
            withTimeout(30_000) { while (c.state.value.pending != null) delay(100) }
            val c1 = c.state.value
            note("C: after turn confirmed=${c1.chat.selection} pending=${c1.pending} notice=${c1.modelNotice}")
            assertNull(c1.modelNotice)
            assertEquals("deepseek-v4-1-flash-1017", c1.chat.selection.model)
            val nD = answers()
            c.send("Antworte nur mit: OK")
            waitIdle("C2 (turn after held pick)", nD)
            assertEquals("deepseek-v4-1-flash-1017", c.state.value.chat.usage?.model)
            val finalResume = api.resumeSession("default", sid)
            note("final resume says ${finalResume.selection} rev=${finalResume.revision}")
            assertEquals("deepseek-v4-1-flash-1017", finalResume.selection.model)
            c.detachController()
            client.stop()
        } finally {
            scope.cancel()
            val after = md5(config)
            note("config.yaml md5 after:  $after")
            assertEquals("config.yaml must stay untouched", before, after)
        }
    }
}

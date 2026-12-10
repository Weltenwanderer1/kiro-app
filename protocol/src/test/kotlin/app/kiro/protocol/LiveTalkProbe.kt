package app.kiro.protocol

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.security.MessageDigest

/**
 * Live probe of "Live-Gespräch starten" (0.9) against the real gateway, with the app's own code: a fresh session of the
 * profile gets the live model (Claude Haiku) and depth (none = thinking off) through `session.mutate`, and the gateway's session status
 * (`session.resume`) says so. NO turn is sent (the Claude quota stays untouched). The probe session is deleted at the end
 * and the deletion is read back; `config.yaml` must not change.
 *
 * Off by default: needs `KIRO_LIVE_PROBE=<base url>` and the dashboard session token (env or `~/.hermes/.env`, read at run
 * time, never printed). Results go to `KIRO_LIVE_OUT` (default `build/live-talk-probe.txt`).
 */
class LiveTalkProbe {
    private fun token(): String {
        System.getenv("HERMES_DASHBOARD_SESSION_TOKEN")?.takeIf { it.isNotBlank() }?.let { return it }
        val env = File(System.getProperty("user.home"), ".hermes/.env")
        return env.readLines().firstOrNull { it.startsWith("HERMES_DASHBOARD_SESSION_TOKEN=") }
            ?.substringAfter('=')?.trim()?.trim('"', '\'') ?: error("no session token")
    }

    private fun md5(f: File): String = MessageDigest.getInstance("MD5").digest(f.readBytes()).joinToString("") { "%02x".format(it) }

    @Test
    fun aFreshLiveSessionReallyRunsOnHaikuWithThinkingOffAndIsDeletedAfterwards() = runBlocking {
        val base = System.getenv("KIRO_LIVE_PROBE")
        assumeTrue("set KIRO_LIVE_PROBE=<base url> to run against the real gateway", !base.isNullOrBlank())
        val out = File(System.getenv("KIRO_LIVE_OUT") ?: "build/live-talk-probe.txt").also { it.parentFile?.mkdirs() }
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
        var probeId: String? = null
        var api: GatewayApi? = null
        try {
            val client = GatewayClient({ WsLink.open(http) }, scope)
            api = GatewayApi(client, "0.9-live-probe")
            client.start()
            assertTrue("gateway reachable", client.awaitConnected(20_000))
            val c = ChatController("default", api, scope, client.events, client.state)
            c.attach()

            // 1. What the app does on the tap: catalogue -> resolve (default Haiku/low) -> fresh chat -> session in the background
            c.loadCatalog()
            val cat = c.catalog.value.catalog
            assertNotNull(c.catalog.value.error?.debug(), cat)
            note("catalogue: default=${cat!!.defaultModel}@${cat.defaultProvider}; claude models=${cat.groups.first().let { it.main + it.more }.map { it.id }}")
            val live = LiveModel.resolve(cat, LiveModelChoice())
            note("resolved: option=${live.option} effort=${live.effort} notice=${live.notice}")
            assertEquals("claude-haiku-5-5[1m]", live.option?.id)
            assertNull(live.notice)

            c.openFresh(live.option, live.effort)
            assertNull("a draft before the warm-up", c.state.value.sessionId)
            val t0 = System.nanoTime()
            assertTrue("warm-up got through", c.warmSession())
            note("warm-up (session.create + model mutate + reasoning mutate) took ${(System.nanoTime() - t0) / 1_000_000} ms")
            val s = c.state.value
            probeId = s.sessionId
            assertNotNull(probeId)
            note("created session=$probeId confirmed=${s.chat.selection} pending=${s.pending} notice=${s.modelNotice}")
            assertEquals("claude-haiku-5-5[1m]", s.chat.selection.model)
            assertEquals("none", s.chat.selection.effort)
            assertNull(s.pending)
            assertNull(s.modelNotice)

            // 2. The gateway's own status of that session (what any other client would see)
            val snap = api.resumeSession("default", probeId!!)
            note("gateway session status (session.resume): ${snap.selection} rev=${snap.revision} running=${snap.running}")
            assertEquals("claude-haiku-5-5[1m]", snap.selection.model)
            assertTrue(snap.selection.provider.orEmpty(), cat.sameProvider(LiveModel.DEFAULT_PROVIDER, snap.selection.provider.orEmpty()))
            assertEquals("none", snap.selection.effort)
            assertFalse(snap.running)
            snap.subscriptionId?.let { runCatching { api.detach(probeId!!, it) } }

            // 3. Without a spoken word the session would stay open as an empty "Neues Gespräch": the app deletes it when the talk ends
            val listedBefore = runCatching { api.listLiveSessions("default", 60).any { it.id == probeId } }.getOrNull()
            note("before the talk ends: in live list=$listedBefore")
            assertTrue("discardEmptySession deleted it while attached", c.discardEmptySession())
            val gone = api.listSessions("default", 60).none { it.id == probeId } && api.listLiveSessions("default", 60).none { it.id == probeId }
            note("discardEmptySession: deleted $probeId; gone from stored and live list: $gone; controller is a draft again: ${c.state.value.sessionId == null}")
            assertTrue("probe session deleted", gone)
            assertNull(c.state.value.sessionId)
            probeId = null
            c.detachController()
            client.stop()
        } finally {
            // Safety net: never leave the probe session behind, even if an assertion failed above.
            val left = probeId
            if (left != null && api != null) runCatching {
                val snap = api.resumeSession("default", left)
                api.mutate("default", left, "delete", JsonObject(emptyMap()), snap.revision, snap.executionGeneration, "probe-del-final")
                note("cleanup: deleted $left after a failure")
            }
            scope.cancel()
            val after = md5(config)
            note("config.yaml md5 after:  $after")
            assertEquals("config.yaml must stay untouched", before, after)
        }
    }
}

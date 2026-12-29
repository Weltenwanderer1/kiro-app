package app.kiro.protocol

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.TimeUnit

class ProviderOAuthHttpTest {
    private val profile = "research & ops"
    private val id = "fixture-session_1"

    @Test fun `device catalog start pending approval and cancel use the authenticated scoped dashboard`(): Unit = runBlocking {
        MockWebServer().use { server ->
            val backend = backend(server)
            server.answer("""{"providers":[{"id":"codex","name":"Codex","flow":"device_code",
                "status":{"logged_in":false,"account_email":"fixture@example.org","token_preview":"private-fixture"}}]}""")
            val provider = backend.catalog(profile).single()
            assertTrue(provider.canStart)
            assertFalse(provider.toString().contains("private-fixture"))
            assertFalse(provider.toString().contains("fixture@example.org"))
            server.expect("GET", "")
            server.answer("""{"session_id":"$id","flow":"device_code","verification_url":"https://accounts.example.org/device?user_code=FIXTURE",
                "user_code":"FIXTURE","expires_in":120,"poll_interval":5}""")
            val start = backend.start(profile, provider)
            assertEquals("FIXTURE", start.challenge?.deviceCode?.reveal())
            assertFalse(start.toString().contains("FIXTURE"))
            assertFalse(start.toString().contains(id))
            assertEquals("{}", server.expect("POST", "/codex/start"))
            for (status in listOf(OAuthOutcome.Pending, OAuthOutcome.Approved)) {
                server.answer("""{"session_id":"$id","status":"${status.name.lowercase()}","access_token":"must-not-escape"}""")
                assertEquals(status, backend.poll(start))
                server.expect("GET", "/codex/poll/$id")
            }
            server.answer("""{"ok":true,"session_id":"$id"}""")
            assertTrue(backend.cancel(start))
            server.expect("DELETE", "/sessions/$id")
            server.answer("""{"ok":false,"message":"session not found"}""")
            assertFalse("the server no longer knows it: no proof of a cancellation", backend.cancel(start))
            server.expect("DELETE", "/sessions/$id")
        }
    }

    @Test fun `PKCE sends an opaque callback only to the same scoped submit route and requires approved`() = runBlocking {
        MockWebServer().use { server ->
            val backend = backend(server)
            val provider = OAuthProvider("grok", "Grok", OAuthFlow.Pkce, OAuthAccount.SignedOut)
            server.answer("""{"session_id":"$id","flow":"pkce","auth_url":"https://accounts.example.org/connect?state=fixture",
                "expires_in":600,"poll_interval":2}""")
            val start = backend.start(profile, provider)
            assertTrue(start.challenge?.needsCallback == true)
            server.expect("POST", "/grok/start")
            server.answer("""{"ok":true,"status":"pending","error_message":"confidential"}""")
            val callback = "http://localhost:9000/callback?code=ephemeral-fixture&state=state"
            assertEquals(OAuthOutcome.Failed, backend.submit(start, Secret(callback)))
            val body = GatewayJson.parseToJsonElement(server.expect("POST", "/grok/submit")) as kotlinx.serialization.json.JsonObject
            assertEquals(setOf("session_id", "code"), body.keys)
            assertEquals(callback, body.str("code"))
            assertEquals(id, body.str("session_id"))
            server.answer("""{"ok":true,"status":"approved","account_email":"ignored@example.org"}""")
            assertEquals(OAuthOutcome.Approved, backend.submit(start, Secret(callback)))
        }
    }

    @Test fun `OAuth errors do not redirect, echo replies or accept a foreign receipt`() = runBlocking {
        MockWebServer().use { server -> MockWebServer().use { other ->
            val backend = backend(server)
            server.enqueue(MockResponse().setResponseCode(307).addHeader("Location", other.url("/leak")))
            assertEquals(OAuthOutcome.Failed, runCatching { backend.catalog(profile) }.exceptionOrNull().let { (it as OAuthException).outcome })
            assertNull(other.takeRequest(100, TimeUnit.MILLISECONDS))
            server.answer("""{"session_id":"$id","flow":"pkce","auth_url":"https://accounts.example.org/connect","expires_in":600,"poll_interval":2}""")
            val start = backend.start(profile, OAuthProvider("grok", "Grok", OAuthFlow.Pkce, OAuthAccount.SignedOut))
            server.answer("""{"session_id":"other-session","status":"approved"}""")
            assertEquals(OAuthOutcome.Failed, backend.poll(start))
            server.enqueue(MockResponse().setResponseCode(403).setBody("{\"detail\":\"secret-fixture@example.org\"}"))
            val error = runCatching { backend.submit(start, Secret("fixture")) }.exceptionOrNull() as OAuthException
            assertEquals(OAuthOutcome.NotOffered, error.outcome)
            assertFalse(error.toString().contains("secret-fixture"))
            assertNull(error.cause)
        } }
    }

    @Test fun `unsafe browser URLs and flows without safe mobile sign-in are rejected`() = runBlocking {
        val safe = "https://accounts.example.org/device?state=fixture%2Babc"
        assertEquals(safe, oauthBrowserUrl(safe)?.reveal())
        for (url in listOf("http://accounts.example.org", "https://user@accounts.example.org/a", "intent://accounts.example.org",
            "https://localhost/a", "https://127.1/a", "https://0x7f.0x1/a", "https://[::1]/a", "https://a.example.org:444/a", "https://node.tailnet.ts.net/a",
            "https://accounts.example.org/a\\evil", "https://accounts.example.org/#secret", "https://accounts.example.org\n/a")) {
            assertNull(url, oauthBrowserUrl(url))
        }
        MockWebServer().use { server ->
            val backend = backend(server)
            val unsupported = listOf(
                OAuthProvider("external", "External", OAuthFlow.External, OAuthAccount.SignedOut),
                OAuthProvider("nous", "Nous", OAuthFlow.Device, OAuthAccount.SignedOut),
                OAuthProvider("minimax-oauth", "MiniMax", OAuthFlow.Device, OAuthAccount.SignedOut),
                OAuthProvider("pkce", "Already connected", OAuthFlow.Pkce, OAuthAccount.Connected),
                OAuthProvider("..", "Invalid", OAuthFlow.Pkce, OAuthAccount.SignedOut),
            )
            for (provider in unsupported) {
                assertEquals(OAuthOutcome.NotOffered, (runCatching { backend.start(profile, provider) }.exceptionOrNull() as OAuthException).outcome)
            }
            assertEquals(0, server.requestCount)
        }
    }

    @Test fun `a provider that would take over the active one is listed with its status but cannot be started`(): Unit = runBlocking {
        MockWebServer().use { server ->
            server.answer("""{"providers":[
                {"id":"openai-codex","name":"Codex","flow":"device_code","status":{"logged_in":true}},
                {"id":"minimax-oauth","name":"MiniMax","flow":"device_code","status":{"logged_in":false}},
                {"id":"xai-oauth","name":"Grok","flow":"device_code","status":{"logged_in":false}}]}""")
            val rows = backend(server).catalog(profile).associateBy { it.id }
            val minimax = rows.getValue("minimax-oauth")
            assertEquals(OAuthAccount.SignedOut, minimax.account)
            assertTrue(minimax.changesSetup)
            assertFalse(minimax.canStart)
            assertTrue(rows.getValue("xai-oauth").canStart)
        }
    }

    @Test fun `oversized and excessively nested replies fail closed`(): Unit = runBlocking {
        MockWebServer().use { server ->
            val backend = backend(server)
            for (json in listOf("{\"providers\":[],\"unused\":\"${"x".repeat(256 * 1024)}\"}",
                "{\"providers\":[],\"unused\":${"[".repeat(128)}0${"]".repeat(128)}}")) {
                server.answer(json)
                val error = runCatching { backend.catalog(profile) }.exceptionOrNull() as OAuthException
                assertEquals(OAuthOutcome.Failed, error.outcome)
                assertNull(error.cause)
            }
        }
    }

    @Test fun `a different origin or login cannot use a PKCE attempt`(): Unit = runBlocking {
        MockWebServer().use { first -> MockWebServer().use { second ->
            val real = backend(first)
            val foreign = backend(second)
            first.answer("""{"session_id":"$id","flow":"pkce","auth_url":"https://accounts.example.org/connect","expires_in":120}""")
            val attempt = real.start(profile, OAuthProvider("grok", "Grok", OAuthFlow.Pkce, OAuthAccount.SignedOut))
            val calls = listOf<suspend () -> Any>(
                { foreign.poll(attempt) }, { foreign.submit(attempt, Secret("opaque")) }, { foreign.cancel(attempt) },
                { backend(first).cancel(attempt) },
            )
            calls.forEach { call ->
                assertEquals(OAuthOutcome.NotOffered, (runCatching { call() }.exceptionOrNull() as OAuthException).outcome)
            }
            assertEquals(1, first.requestCount)
            assertEquals(0, second.requestCount)
        } }
    }

    private fun backend(server: MockWebServer): HttpProviderOAuth {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            chain.proceed(chain.request().newBuilder().header("Cookie", "fixture=kiro").build())
        }.build()
        return HttpProviderOAuth(GatewayHttp(server.url("/"), client))
    }

    private fun MockWebServer.answer(json: String) { enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody(json)) }

    private fun MockWebServer.expect(method: String, path: String): String {
        val request = takeRequest(3, TimeUnit.SECONDS) ?: error("Missing request for $method $path")
        assertEquals(method, request.method)
        assertEquals("fixture=kiro", request.getHeader("Cookie"))
        assertEquals(profile, request.requestUrl?.queryParameter("profile"))
        assertEquals("/api/providers/oauth$path", request.requestUrl?.encodedPath)
        return request.body.readUtf8()
    }
}

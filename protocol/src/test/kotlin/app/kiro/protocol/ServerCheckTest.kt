package app.kiro.protocol

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Collections
import java.util.concurrent.TimeUnit

/** The setup screen's "Test connection" (0.10), against a scripted server: what it finds, and what it must never do. */
class ServerCheckTest {
    private val server = MockWebServer()
    private val seen = Collections.synchronizedList(mutableListOf<String>())
    private var routes: (RecordedRequest) -> MockResponse = { MockResponse().setResponseCode(404) }

    @Before fun setUp() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                seen += request.method + " " + request.path!!.substringBefore('?')
                return routes(request)
            }
        }
        server.start()
    }

    @After fun tearDown() = server.shutdown()

    private fun json(body: String, code: Int = 200) = MockResponse().setResponseCode(code).setHeader("Content-Type", "application/json").setBody(body)

    private val providers = """{"providers":[{"name":"basic","display_name":"Username & Password","supports_password":true}]}"""

    private fun hermes(login: Int = 200, ticket: Int = 200): (RecordedRequest) -> MockResponse = { r ->
        when (r.path!!.substringBefore('?')) {
            "/api/auth/providers" -> json(providers)
            "/auth/password-login" -> if (login == 200) json("""{"ok":true}""").addHeader("Set-Cookie", "hermes_session_at=abc; Path=/; HttpOnly") else json("""{"error":"bad"}""", login)
            "/api/auth/ws-ticket" -> if (ticket == 200) json("""{"ticket":"tk","ttl_seconds":30}""") else json("{}", ticket)
            "/auth/logout" -> json("{}")
            else -> json("{}", 404)
        }
    }

    private fun http() = GatewayHttp(server.url("/").toString().trimEnd('/'), OkHttpClient())
    private fun check(user: String = "alex", pw: String = "secret-pw") = runBlocking { http().checkServer(user, pw) }

    @Test
    fun aHermesServerWithAGoodLoginIsOkAndTheTestSessionIsEnded() {
        routes = hermes()
        assertEquals(ServerCheck.Ok, check())
        assertEquals(listOf("GET /api/auth/providers", "GET /api/auth/providers", "POST /auth/password-login", "POST /api/auth/ws-ticket", "POST /auth/logout"), seen.toList())
    }

    @Test
    fun withoutALoginOnlyThePublicQuestionIsAsked() {
        routes = hermes()
        assertEquals(ServerCheck.FoundNoLogin, check(user = "", pw = ""))
        assertEquals(listOf("GET /api/auth/providers"), seen.toList())
    }

    @Test
    fun aWrongPasswordIsBadLoginAndNoTicketIsAsked() {
        routes = hermes(login = 401)
        val r = check()
        assertTrue(r.toString(), r is ServerCheck.BadLogin)
        assertFalse(seen.any { it.contains("ws-ticket") })
    }

    @Test
    fun tooManyAttemptsIsBadLoginToo() {
        routes = hermes(login = 429)
        assertTrue(check() is ServerCheck.BadLogin)
    }

    @Test
    fun aClosedPortIsUnreachable() {
        val closed = MockWebServer().also { it.start() }
        val url = closed.url("/").toString().trimEnd('/')
        closed.shutdown()
        val r = runBlocking { GatewayHttp(url, OkHttpClient.Builder().connectTimeout(2, TimeUnit.SECONDS).build()).checkServer("a", "b") }
        assertTrue(r.toString(), r is ServerCheck.Unreachable)
        assertFalse((r as ServerCheck.Unreachable).vpnRequired)
    }

    @Test
    fun aServerThatNeverAnswersIsUnreachable() {
        routes = { MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE) }
        val c = OkHttpClient.Builder().readTimeout(1, TimeUnit.SECONDS).callTimeout(2, TimeUnit.SECONDS).build()
        val r = runBlocking { GatewayHttp(server.url("/").toString().trimEnd('/'), c).checkServer("a", "b") }
        assertTrue(r.toString(), r is ServerCheck.Unreachable)
    }

    @Test
    fun aWebPageThatIsNotHermesIsSaidSo() {
        routes = { MockResponse().setHeader("Content-Type", "text/html").setBody("<html><body>Welcome to nginx</body></html>") }
        assertEquals(ServerCheck.NotHermes, check())
    }

    @Test
    fun anotherServiceThatSpeaksJsonButIsNotHermesIsSaidSo() {
        routes = { json("""{"status":"ok"}""") }
        assertEquals(ServerCheck.NotHermes, check())
    }

    @Test
    fun aServerErrorOnTheFirstQuestionIsNotHermes() {
        routes = { json("{}", 502) }
        assertEquals(ServerCheck.NotHermes, check())
    }

    @Test
    fun aDashboardWithoutTheWebAppIsTooOld() {
        // No `api/auth/providers` (the web app's route), but the dashboard's own status answers with a version.
        routes = { r -> if (r.path!!.startsWith("/api/status")) json("""{"version":"0.19.0","gateway_running":true}""") else json("{}", 404) }
        assertEquals(ServerCheck.TooOld, check())
    }

    @Test
    fun aServerWithoutTheTicketRouteIsTooOldToo() {
        routes = hermes(ticket = 404)
        assertEquals(ServerCheck.TooOld, check())
    }

    @Test
    fun aServerThatOffersNoPasswordLoginIsSaidSo() {
        routes = { json("""{"providers":[{"name":"sso","supports_password":false}]}""") }
        assertEquals(ServerCheck.NoPasswordLogin, check())
    }

    @Test
    fun aRefusedTicketIsAFailureNotAnOk() {
        routes = hermes(ticket = 500)
        val r = check()
        assertFalse(r.toString(), r == ServerCheck.Ok)
    }

    @Test
    fun theTypedClearTextRefusalBecomesItsOwnResult() {
        val refusing = OkHttpClient.Builder().addInterceptor { throw CleartextRefusedException("203.0.113.9") }.build()
        val r = runBlocking { GatewayHttp("http://203.0.113.9:9120", refusing).checkServer("a", "b") }
        assertTrue(r.toString(), r is ServerCheck.Unreachable && r.cleartextRefused)
    }
}

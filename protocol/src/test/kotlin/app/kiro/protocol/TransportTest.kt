package app.kiro.protocol

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Answers a client close like a well-behaved server so MockWebServer can shut down. */
open class ClosingListener : WebSocketListener() {
    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
        webSocket.close(code, reason)
    }
}

/** The real OkHttp transport against a local MockWebServer that speaks the recorded handshake. */
class TransportTest {
    private lateinit var server: MockWebServer
    private lateinit var http: GatewayHttp
    private val jar = MemoryJar()

    private class MemoryJar : CookieJar {
        val store = mutableListOf<Cookie>()
        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
            store.removeAll { old -> cookies.any { it.name == old.name } }
            store += cookies
        }

        override fun loadForRequest(url: HttpUrl) = store.filter { it.matches(url) }
    }

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        http = GatewayHttp(server.url("/"), OkHttpClient.Builder().cookieJar(jar).build())
    }

    @After
    fun tearDown() = server.shutdown()

    private fun json(body: String, code: Int = 200) =
        MockResponse().setResponseCode(code).setHeader("Content-Type", "application/json").setBody(body)

    @Test
    fun loginPicksThePasswordProviderPostsCredentialsAndKeepsCookies() = runBlocking {
        server.enqueue(json("""{"providers":[{"name":"basic","display_name":"Basic","supports_password":true}]}"""))
        server.enqueue(json("""{"ok":true,"next":"/"}""").addHeader("Set-Cookie", "hermes_session_at=abc; Path=/; HttpOnly"))
        http.login("alex", "pw")
        val providers = server.takeRequest()
        assertEquals("/api/auth/providers", providers.path)
        val login = server.takeRequest()
        assertEquals("/auth/password-login", login.path)
        val sent = GatewayJson.parseToJsonElement(login.body.readUtf8()) as JsonObject
        assertEquals("basic", sent.str("provider"))
        assertEquals("alex", sent.str("username"))
        assertEquals("pw", sent.str("password"))
        assertEquals(listOf("hermes_session_at"), jar.store.map { it.name })
    }

    @Test
    fun wrongPasswordIsAnAuthErrorWithGermanText() = runBlocking {
        server.enqueue(json("""{"providers":[{"name":"basic","supports_password":true}]}"""))
        server.enqueue(json("""{"detail":"Invalid credentials"}""", 401))
        val e = runCatching { http.login("a", "b") }.exceptionOrNull()
        assertTrue(e is AuthException)
        assertEquals("Benutzername oder Passwort falsch", (e as AuthException).text.de())
    }

    @Test
    fun rateLimitIsFlagged() = runBlocking {
        server.enqueue(json("""{"providers":[{"name":"basic","supports_password":true}]}"""))
        server.enqueue(json("{}", 429))
        val e = runCatching { http.login("a", "b") }.exceptionOrNull() as AuthException
        assertTrue(e.rateLimited)
    }

    @Test
    fun ticketAndExpiredSession() = runBlocking {
        server.enqueue(json("""{"ticket":"t-123","ttl_seconds":30}"""))
        assertEquals("t-123", http.mintTicket())
        assertEquals("POST", server.takeRequest().method)
        server.enqueue(json("{}", 401))
        assertTrue(runCatching { http.mintTicket() }.exceptionOrNull() is AuthException)
    }

    @Test
    fun serverDownIsNotAnAuthError() = runBlocking {
        server.shutdown()
        val e = runCatching { http.mintTicket() }.exceptionOrNull()
        assertTrue(e.toString(), e is ServerUnreachableException)
    }

    @Test
    fun downloadSendsThePathAsQueryAndStreamsTheBody() = runBlocking {
        server.enqueue(MockResponse().setHeader("Content-Type", "text/plain").setBody("hallo aus kiro-app\n"))
        http.download("/tmp/a b/x.txt").use {
            assertEquals("hallo aus kiro-app\n", it.stream.readBytes().decodeToString())
        }
        assertEquals("/api/fs/download?path=%2Ftmp%2Fa%20b%2Fx.txt", server.takeRequest().path)
    }

    /** A socket that behaves like the gateway: gateway.ready, then JSON-RPC answers. */
    private fun scriptGateway(onRpc: (WebSocket, String, Long, JsonObject) -> Unit) {
        server.enqueue(json("""{"ticket":"tk","ttl_seconds":30}"""))
        server.enqueue(
            MockResponse().withWebSocketUpgrade(
                object : ClosingListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        webSocket.send(
                            """{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","session_id":"","payload":{"replay_epoch":"e1"}}}""",
                        )
                    }

                    override fun onMessage(webSocket: WebSocket, text: String) {
                        val f = GatewayJson.parseToJsonElement(text) as JsonObject
                        onRpc(webSocket, f.str("method")!!, f.long("id")!!, f.obj("params")!!)
                    }
                },
            ),
        )
    }

    @Test
    fun dialUsesTheTicketSubprotocolAndCompletesTheHandshake() = runBlocking {
        scriptGateway { ws, method, id, _ ->
            if (method == "client.capabilities") ws.send("""{"jsonrpc":"2.0","id":$id,"result":{"server_requests":["approval"]}}""")
        }
        val link = withTimeout(10_000) { WsLink.open(http) }
        server.takeRequest() // ticket POST
        val upgrade = server.takeRequest()
        assertEquals("/api/ws", upgrade.path)
        assertEquals("hermes-gateway-v1, hermes-gateway-ticket.tk", upgrade.getHeader("Sec-WebSocket-Protocol"))
        assertNull("no Origin header: the gate treats Origin-less ticket dials as native clients", upgrade.getHeader("Origin"))
        link.close()
    }

    @Test
    fun callsAreCorrelatedByIdAndErrorsBecomeRpcExceptions() = runBlocking {
        scriptGateway { ws, method, id, params ->
            when (method) {
                "client.capabilities" -> ws.send("""{"jsonrpc":"2.0","id":$id,"result":{}}""")
                "session.create" -> ws.send(
                    """{"jsonrpc":"2.0","id":$id,"result":{"session_id":"local-1","stored_session_id":"local-1","running":false}}""",
                )
                "prompt.submit" -> ws.send(
                    """{"jsonrpc":"2.0","id":$id,"error":{"code":4090,"message":"stale","data":{"reason":"stale_generation"}}}""",
                )
            }
        }
        val link = withTimeout(10_000) { WsLink.open(http) }
        val snap = SessionSnapshot.parse(link.call("session.create", Rpc.sessionCreate("default", "0.1.0")) as JsonObject)
        assertEquals("local-1", snap.sessionId)
        val err = runCatching { link.call("prompt.submit", buildJsonObject { put("x", 1) }) }.exceptionOrNull()
        assertTrue(err is RpcException)
        assertEquals("stale_generation", (err as RpcException).reason)
        link.close()
    }

    @Test
    fun avatarUsesTheAuthenticatedSocketAndTheBackendProfileName() = runBlocking {
        val seen = kotlinx.coroutines.CompletableDeferred<JsonObject>()
        scriptGateway { ws, method, id, params ->
            when (method) {
                "client.capabilities" -> ws.send("""{"jsonrpc":"2.0","id":$id,"result":{}}""")
                "profiles.get_asset" -> {
                    seen.complete(params)
                    ws.send("""{"jsonrpc":"2.0","id":$id,"result":{"found":true,"mime":"image/png","size":8,"data":"data:image/png;base64,iVBORw0KGgo="}}""")
                }
            }
        }
        val client = GatewayClient({ WsLink.open(http) }, this)
        client.start()
        try {
            assertTrue(client.awaitConnected(5_000))
            val asset = ServerProfiles.avatar(client, "agent_test")
            assertEquals("image/png", asset?.mime)
            assertEquals(8, asset?.bytes?.size)
            assertEquals("""{"name":"agent_test","asset":"avatar"}""", seen.await().toString())
            assertEquals("POST", server.takeRequest().method)
            assertEquals("hermes-gateway-v1, hermes-gateway-ticket.tk", server.takeRequest().getHeader("Sec-WebSocket-Protocol"))
            assertEquals("only the ticket and socket upgrade were sent", 2, server.requestCount)
        } finally {
            client.stop()
        }
    }

    @Test
    fun eventsArriveOnTheChannelAndServerCloseEndsTheLink() = runBlocking {
        scriptGateway { ws, method, id, _ ->
            when (method) {
                "client.capabilities" -> {
                    ws.send("""{"jsonrpc":"2.0","id":$id,"result":{}}""")
                    ws.send(
                        """{"jsonrpc":"2.0","method":"event","params":{"type":"message.delta","session_id":"s","seq":1,"payload":{"text":"hi","turn_id":"t","offset":0}}}""",
                    )
                    ws.close(1001, "going away")
                }
            }
        }
        val link = withTimeout(10_000) { WsLink.open(http) }
        withTimeout(10_000) {
            val got = mutableListOf<String>()
            for (e in link.events) got += e.type
            assertTrue(got.toString(), "message.delta" in got)
        }
        val why = withTimeout(10_000) { link.closed.await() }
        assertTrue(why is ConnectionLostException)
        val after = runCatching { link.call("x", JsonObject(emptyMap())) }.exceptionOrNull()
        assertTrue(after is NotConnectedException)
    }

    @Test
    fun pendingCallsFailWhenTheSocketDies() = runBlocking {
        scriptGateway { ws, method, id, _ ->
            if (method == "client.capabilities") ws.send("""{"jsonrpc":"2.0","id":$id,"result":{}}""")
            if (method == "session.create") ws.cancel() // dies mid-call, never answers
        }
        val link = withTimeout(10_000) { WsLink.open(http) }
        val e = withTimeout(10_000) { runCatching { link.call("session.create", JsonObject(emptyMap())) }.exceptionOrNull() }
        assertTrue(e.toString(), e is ConnectionLostException)
    }

    @Test
    fun handshakeTimesOutWhenTheServerNeverSaysReady() = runBlocking {
        server.enqueue(json("""{"ticket":"tk","ttl_seconds":30}"""))
        server.enqueue(MockResponse().withWebSocketUpgrade(ClosingListener()))
        val e = runCatching { WsLink.open(http, readyTimeoutMs = 300) }.exceptionOrNull()
        assertTrue(e.toString(), e is ConnectionLostException)
    }

    @Test
    fun rejectedUpgradeWith403IsAnAuthError() = runBlocking {
        server.enqueue(json("""{"ticket":"tk","ttl_seconds":30}"""))
        server.enqueue(MockResponse().setResponseCode(403))
        val e = runCatching { WsLink.open(http, readyTimeoutMs = 3_000) }.exceptionOrNull()
        assertTrue(e.toString(), e is AuthException)
    }
}

package app.kiro.protocol

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.FilterInputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.Socket
import javax.net.SocketFactory

/**
 * Android kills the app when the main thread touches a socket (NetworkOnMainThreadException) — the JVM and
 * Robolectric do not. This socket refuses every read on the thread that called into [GatewayHttp], which plays
 * the main thread here (runBlocking resumes coroutines on the calling thread, just like Dispatchers.Main).
 */
class MainThreadNetworkTest {
    private val server = MockWebServer()
    private lateinit var caller: Thread
    private lateinit var http: GatewayHttp

    private inner class GuardedSocket : Socket() {
        override fun getInputStream(): InputStream = object : FilterInputStream(super.getInputStream()) {
            private fun check() {
                if (Thread.currentThread() === caller) throw AssertionError("socket read on the caller (main) thread")
            }
            override fun read(): Int { check(); return super.read() }
            override fun read(b: ByteArray, off: Int, len: Int): Int { check(); return super.read(b, off, len) }
        }
    }

    private inner class GuardedFactory : SocketFactory() {
        override fun createSocket(): Socket = GuardedSocket()
        override fun createSocket(host: String?, port: Int) = throw UnsupportedOperationException()
        override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int) = throw UnsupportedOperationException()
        override fun createSocket(host: InetAddress?, port: Int) = throw UnsupportedOperationException()
        override fun createSocket(address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int) = throw UnsupportedOperationException()
    }

    @Before fun setUp() {
        server.start()
        caller = Thread.currentThread()
        http = GatewayHttp(server.url("/"), OkHttpClient.Builder().socketFactory(GuardedFactory()).build())
    }

    @After fun tearDown() = server.shutdown()

    private fun json(body: String, code: Int = 200) =
        MockResponse().setResponseCode(code).setHeader("Content-Type", "application/json").setBody(body)

    @Test
    fun loginReadsEveryBodyOffTheCallerThread() = runBlocking {
        server.enqueue(json("""{"providers":[{"name":"basic","supports_password":true}]}"""))
        server.enqueue(json("""{"ok":true}"""))
        http.login("admin", "pw")
        assertEquals(2, server.requestCount)
    }

    @Test
    fun transcribeAndTheSpeakStreamStayOffTheCallerThread() = runBlocking {
        server.enqueue(json("""{"ok":true,"transcript":"hallo kiro"}"""))
        assertEquals("hallo kiro", http.transcribe(ByteArray(2_000)))

        server.enqueue(json("""{"ticket":"tk","ttl_seconds":30}"""))
        server.enqueue(
            MockResponse().withWebSocketUpgrade(
                object : ClosingListener() {
                    override fun onMessage(webSocket: okhttp3.WebSocket, text: String) {
                        webSocket.send("""{"type":"start","sample_rate":24000,"channels":1}""")
                        webSocket.send(okio.ByteString.of(1, 2, 3, 4))
                        webSocket.send("""{"type":"end"}""")
                    }
                },
            ),
        )
        val c = WsSpeakConnection.open(http)
        assertTrue(c.sendText("Hallo. "))
        val got = kotlinx.coroutines.withTimeout(10_000) {
            val l = mutableListOf<SpeakEvent>()
            for (e in c.events) l += e
            l
        }
        assertTrue(got.toString(), got.last() === SpeakEvent.End && got.any { it is SpeakEvent.Audio })
    }

    @Test
    fun failedLoginWithBodyAlsoStaysOffTheCallerThread() = runBlocking {
        server.enqueue(json("""{"providers":[{"name":"basic","supports_password":true}]}"""))
        server.enqueue(json("""{"detail":"Invalid credentials"}""", 401))
        val e = runCatching { http.login("admin", "falsch") }.exceptionOrNull()
        assertTrue(e.toString(), e is AuthException)
    }

    @Test
    fun probeTicketLogoutAndDownloadStayOffTheCallerThread() = runBlocking {
        server.enqueue(json("""{"user":"admin"}"""))
        server.enqueue(json("""{"ticket":"tk","ttl_seconds":30}"""))
        server.enqueue(json("""{"ok":true}"""))
        server.enqueue(MockResponse().setResponseCode(404).setBody("nicht da"))
        assertTrue(http.isSignedIn())
        assertEquals("tk", http.mintTicket())
        http.logout()
        val e = runCatching { http.download("/x/y.pdf") }.exceptionOrNull()
        assertTrue(e.toString(), e is ServerUnreachableException)
    }
}

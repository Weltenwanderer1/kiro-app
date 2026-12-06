package app.kiro.protocol

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.ByteString.Companion.toByteString
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Spoken turns and the speech transport (speak-stream, transcribe) against a local MockWebServer. */
@OptIn(ExperimentalCoroutinesApi::class)
class VoiceProtocolTest {
    private lateinit var server: MockWebServer
    private lateinit var http: GatewayHttp

    @Before fun setUp() {
        server = MockWebServer().also { it.start() }
        http = GatewayHttp(server.url("/"), OkHttpClient.Builder().cookieJar(object : CookieJar {
            override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) = Unit
            override fun loadForRequest(url: HttpUrl): List<Cookie> = emptyList()
        }).build())
    }

    @After fun tearDown() = server.shutdown()

    private fun json(body: String, code: Int = 200) =
        MockResponse().setResponseCode(code).setHeader("Content-Type", "application/json").setBody(body)

    private val pcmA = ByteArray(480) { (it % 7).toByte() }
    private val pcmB = ByteArray(240) { 9 }

    /** Scripts one speech socket: [onFrame] answers the client's JSON frames. */
    private fun scriptSpeak(onFrame: (WebSocket, JsonObject) -> Unit, onOpen: (WebSocket) -> Unit = {}) {
        server.enqueue(json("""{"ticket":"tk-speak","ttl_seconds":30}"""))
        server.enqueue(
            MockResponse().withWebSocketUpgrade(object : ClosingListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) = onOpen(webSocket)
                override fun onMessage(webSocket: WebSocket, text: String) = onFrame(webSocket, GatewayJson.parseToJsonElement(text) as JsonObject)
            }),
        )
    }

    private suspend fun drain(c: SpeakConnection, until: (SpeakEvent) -> Boolean = { it is SpeakEvent.End }): List<SpeakEvent> = withTimeout(10_000) {
        val got = mutableListOf<SpeakEvent>()
        for (e in c.events) { got += e; if (until(e)) break }
        got
    }

    // ---- speak-stream ------------------------------------------------------------------------------------------------------

    @Test
    fun dialsWithBothSubprotocolsAndStreamsStartPcmEnd() = runBlocking {
        val received = mutableListOf<String>()
        scriptSpeak(onFrame = { ws, f ->
            received += f.toString()
            if (f.bool("done") == true) {
                ws.send("""{"type":"start","sample_rate":24000,"channels":1}""")
                ws.send(pcmA.toByteString())
                ws.send(pcmB.toByteString())
                ws.send("""{"type":"end"}""")
            }
        })
        val c = WsSpeakConnection.open(http)
        assertTrue(c.sendText("Servus. "))
        assertTrue(c.sendText("Wie geht's?"))
        assertTrue(c.done())
        val events = drain(c)
        assertEquals(SpeakEvent.Start(24_000, 1), events[0])
        assertTrue(events[1] is SpeakEvent.Audio && (events[1] as SpeakEvent.Audio).pcm.contentEquals(pcmA))
        assertTrue(events[2] is SpeakEvent.Audio && (events[2] as SpeakEvent.Audio).pcm.contentEquals(pcmB))
        assertEquals(SpeakEvent.End, events[3])
        assertEquals(listOf("""{"text":"Servus. "}""", """{"text":"Wie geht's?"}""", """{"done":true}"""), received)

        server.takeRequest() // ticket POST
        val upgrade = server.takeRequest()
        assertEquals("/api/audio/speak-stream", upgrade.path)
        assertEquals("hermes-gateway-v1, hermes-gateway-ticket.tk-speak", upgrade.getHeader("Sec-WebSocket-Protocol"))
        assertNull("no Origin header", upgrade.getHeader("Origin"))
        c.close()
    }

    @Test
    fun stopSendsTheBargeInFrameAndSilencesTheEventStream() = runBlocking {
        val frames = java.util.concurrent.LinkedBlockingQueue<String>()
        scriptSpeak(onFrame = { _, f -> frames.put(f.toString()) })
        val c = WsSpeakConnection.open(http)
        c.sendText("Ein langer Satz, der nie fertig gesprochen wird. ")
        assertEquals("""{"text":"Ein langer Satz, der nie fertig gesprochen wird. "}""", frames.poll(5, java.util.concurrent.TimeUnit.SECONDS))
        c.stop()
        assertEquals("""{"stop":true}""", frames.poll(5, java.util.concurrent.TimeUnit.SECONDS))
        // the stream ends without a Failed event: a deliberate stop is not an error
        assertEquals(emptyList<SpeakEvent>(), withTimeout(5_000) { c.events.let { ch -> val l = mutableListOf<SpeakEvent>(); for (e in ch) l += e; l } })
        assertFalse(c.sendText("zu spät"))
    }

    @Test
    fun serverRefusalIs403AndBecomesAnAuthFailure() = runBlocking {
        server.enqueue(json("""{"ticket":"tk","ttl_seconds":30}"""))
        server.enqueue(MockResponse().setResponseCode(403))
        val c = WsSpeakConnection.open(http)
        val failed = drain(c) { it is SpeakEvent.Failed }.last() as SpeakEvent.Failed
        assertTrue(failed.error.toString(), failed.error is AuthException)
    }

    @Test
    fun aSocketThatDiesMidSpeechReportsFailedAfterTheAudioItDelivered() = runBlocking {
        scriptSpeak(onFrame = { ws, f ->
            if (f.str("text") != null) {
                ws.send("""{"type":"start","sample_rate":24000,"channels":1}""")
                ws.send(pcmA.toByteString())
                ws.close(1011, "synthese kaputt") // graceful, so the frames above are flushed first
            }
        })
        val c = WsSpeakConnection.open(http)
        c.sendText("Hallo. ")
        val events = drain(c) { it is SpeakEvent.Failed }
        assertTrue(events.toString(), events.first() is SpeakEvent.Start)
        assertTrue(events.toString(), events.any { it is SpeakEvent.Audio })
        assertTrue((events.last() as SpeakEvent.Failed).error is ConnectionLostException)
    }

    @Test
    fun fallbackFrameIsReportedAndEndsTheStream() = runBlocking {
        scriptSpeak(onFrame = { ws, f -> if (f.bool("done") == true) ws.send("""{"type":"fallback"}""") })
        val c = WsSpeakConnection.open(http)
        c.done()
        assertEquals(listOf<SpeakEvent>(SpeakEvent.Fallback), drain(c) { it is SpeakEvent.Fallback })
    }

    @Test
    fun garbageFramesAreIgnoredNotFatal() = runBlocking {
        scriptSpeak(onFrame = { ws, f ->
            if (f.bool("done") == true) {
                ws.send("das ist kein json")
                ws.send("[1,2,3]")
                ws.send("""{"type":"start","sample_rate":24000,"channels":1}""")
                ws.send("""{"type":"end"}""")
            }
        })
        val c = WsSpeakConnection.open(http)
        c.done()
        assertEquals(listOf(SpeakEvent.Start(24_000, 1), SpeakEvent.End), drain(c))
    }

    // ---- transcribe --------------------------------------------------------------------------------------------------------

    @Test
    fun transcribePostsTheWavAsDataUrlAndReturnsTheTranscript() = runBlocking {
        server.enqueue(json("""{"ok":true,"transcript":"  Wie wird das Wetter morgen?  ","provider":"local"}"""))
        val wav = ByteArray(100) { it.toByte() }
        assertEquals("Wie wird das Wetter morgen?", http.transcribe(wav))
        val req = server.takeRequest()
        assertEquals("/api/audio/transcribe", req.path)
        assertEquals("POST", req.method)
        val body = GatewayJson.parseToJsonElement(req.body.readUtf8()) as JsonObject
        val url = body.str("data_url")!!
        assertTrue(url.startsWith("data:audio/wav;base64,"))
        assertTrue(java.util.Base64.getDecoder().decode(url.substringAfter(',')).contentEquals(wav))
    }

    @Test
    fun transcribeMapsSilenceAndErrors() = runBlocking {
        server.enqueue(json("""{"ok":true,"transcript":"","provider":"local"}"""))
        assertEquals("", http.transcribe(ByteArray(10)))
        server.enqueue(json("""{"detail":"Transcription failed"}""", 400))
        assertTrue(runCatching { http.transcribe(ByteArray(10)) }.exceptionOrNull() is ServerUnreachableException)
        server.enqueue(json("{}", 401))
        assertTrue(runCatching { http.transcribe(ByteArray(10)) }.exceptionOrNull() is AuthException)
    }

    // ---- prompt.submit for a spoken turn -----------------------------------------------------------------------------------

    @Test
    fun promptSubmitCarriesVoiceTurnAndInterruptedOnlyWhenSet() {
        val plain = Rpc.promptSubmit("default", "s1", "Hallo", "sub1")
        assertNull(plain["voice_turn"]); assertNull(plain["interrupted"])
        val spoken = Rpc.promptSubmit("default", "s1", "Hallo", "sub1", voice = VoiceTurn())
        assertEquals(true, spoken.bool("voice_turn")); assertNull(spoken["interrupted"])
        val cut = Rpc.promptSubmit("default", "s1", "Hallo", "sub1", voice = VoiceTurn(interrupted = true))
        assertEquals(true, cut.bool("voice_turn")); assertEquals(true, cut.bool("interrupted"))
    }

    @Test
    fun controllerSendsSpokenTurnsWithTheFlagAndReportsTheOutcome() = runTest {
        val sent = mutableListOf<VoiceTurn?>()
        var fail = false
        val backend = object : ChatBackend by StubBackend() {
            override suspend fun submit(profile: String, sessionId: String, text: String, submissionId: String, images: List<StagedImage>, voice: VoiceTurn?, queued: Boolean): Admission {
                if (fail) throw ConnectionLostException("weg")
                sent += voice
                return Admission("a", "streaming", 1)
            }
        }
        val c = ChatController("default", backend, backgroundScope, MutableSharedFlow(extraBufferCapacity = 8), MutableStateFlow<ConnectionState>(ConnectionState.Connected(1)))
        c.open(null)
        assertTrue(c.send("Wie spät ist es", voice = VoiceTurn()))
        assertTrue(c.send("Nein, anders", voice = VoiceTurn(interrupted = true)))
        assertTrue(c.send("Getippt"))
        assertEquals(listOf<VoiceTurn?>(VoiceTurn(), VoiceTurn(true), null), sent)
        fail = true
        assertFalse(c.send("Das klappt nicht", voice = VoiceTurn()))
        val failed = c.state.value.chat.items.last() as ChatItem.User
        assertEquals(SendState.FAILED, failed.sendState)
        // a retry keeps the spoken flag
        fail = false
        c.retry(failed.id)
        assertEquals(VoiceTurn(), sent.last())
        runCurrent()
    }

    /** Minimal backend for the controller: a session that exists, nothing else. */
    private class StubBackend : ChatBackend {
        override suspend fun createSession(profile: String) = SessionSnapshot("local-1", "local-1", false, 1, 0, "e1", "sub1", emptyList(), emptyList(), 0)
        override suspend fun resumeSession(profile: String, sessionId: String) = createSession(profile)
        override suspend fun listSessions(profile: String, limit: Int) = emptyList<SessionRow>()
        override suspend fun transcript(profile: String, sessionId: String, limit: Int, cursor: String?) = TranscriptPage(emptyList(), null, true)
        override suspend fun detach(sessionId: String, subscriptionId: String) = Unit
        override suspend fun submit(profile: String, sessionId: String, text: String, submissionId: String, images: List<StagedImage>, voice: VoiceTurn?, queued: Boolean) = Admission("a", "streaming", 1)
        override suspend fun interrupt(profile: String, sessionId: String, generation: Long) = Unit
        override suspend fun steer(profile: String, sessionId: String, generation: Long, text: String) = "queued"
        override suspend fun answerClarify(profile: String, sessionId: String, p: ChatItem.Prompt, answer: String) = Unit
        override suspend fun answerApproval(profile: String, sessionId: String, p: ChatItem.Prompt, choice: String) = Unit
        override suspend fun attachImage(profile: String, sessionId: String, base64: String, filename: String) = StagedImage(filename, "/x", "image/png")
        override suspend fun attachFile(profile: String, sessionId: String, dataUrl: String, name: String) = StagedFile(name, "/x", "@file:/x")
        override suspend fun eventsSince(profile: String, sessionId: String, lastSeq: Long, epoch: String?) = ReplayResult(emptyList(), false, false)
        override suspend fun modelOptions(profile: String) = ModelCatalog(null, null, emptyList())
        override suspend fun mutate(profile: String, sessionId: String, operation: String, payload: JsonObject, revision: Long, generation: Long, requestId: String): MutateResult =
            throw UnsupportedOperationException()
    }
}

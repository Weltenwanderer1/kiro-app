package app.kiro

import android.app.KeyguardManager
import android.content.Context
import android.hardware.biometrics.BiometricManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.printToString
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ApplicationProvider
import app.kiro.data.Settings
import app.kiro.protocol.ChatOffer
import app.kiro.protocol.GatewayJson
import app.kiro.protocol.obj
import app.kiro.protocol.str
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowBiometricManager
import org.robolectric.shadows.ShadowNetworkCapabilities
import org.robolectric.util.ReflectionHelpers
import java.util.Collections

/**
 * Model choice per chat, end to end: the real activity against a scripted gateway. The chip shows the model out of the
 * session's `info`, the sheet starts with the saved offer, and browsing the entire catalog is read-only.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "de-w411dp-h891dp-xxhdpi") // phone-sized: a lazy list only composes the rows that fit
class ModelPickFlowTest {
    private val server = MockWebServer()
    private val crashes = Collections.synchronizedList(mutableListOf<Throwable>())
    private val rpc = Collections.synchronizedList(mutableListOf<String>())
    private val http = Collections.synchronizedList(mutableListOf<String>())
    private val turns = Collections.synchronizedList(mutableListOf<Pair<String, String>>())
    @Volatile private var guard = false
    @Volatile private var running = false
    @Volatile private var socket: WebSocket? = null
    @Volatile private var serverModel = "claude-sonnet-5-5[1m]"
    @Volatile private var revision = 1L
    @Volatile private var generation = 1L
    private val guardReason = "This model has a higher cost for the conversation’s existing context."
    private val challenge = "a".repeat(64)
    private val target = "deepseek-v4-1-flash-1017"

    init {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        val caps = ShadowNetworkCapabilities.newInstance()
        shadowOf(caps).addTransportType(NetworkCapabilities.TRANSPORT_VPN)
        shadowOf(cm).setNetworkCapabilities(cm.activeNetwork, caps)
        Thread.setDefaultUncaughtExceptionHandler { _, e -> crashes.add(e) }
        // Kiro reopens the chat it had open last: an existing session, so the chip comes from its `info`.
        Settings(ctx).as0912Owner().apply {
            setLastSession("default", "segment-1") // resume resolves this listed segment to its owner local-1
            lockEnabled = false // delivering the foreground callback below would otherwise raise the fingerprint lock
        }
        // 0.13: an owner from before the update. The first start of 0.13 marked the server; with Claude signed in it keeps exactly
        // the old allow-list, so the other signed-in providers stay out of the chat.
        ctx.getSharedPreferences("kiro_settings", Context.MODE_PRIVATE).edit()
            .putString(app.kiro.protocol.ChatOffer.KEY, app.kiro.protocol.ChatOffer(app.kiro.protocol.ChatOffer.Base.PENDING).encode()).commit()
    }

    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    private val claude = "claude-subscription-directsdk-experimental"
    private val manyModels = (1..275).joinToString(",") { "\"test/model-$it\"" }

    private val catalogJson = """{"provider":"$claude","model":"claude-sonnet-5-5[1m]","providers":[
        {"slug":"openrouter","name":"OpenRouter","authenticated":true,"models":[$manyModels]},
        {"slug":"$claude","name":"Claude Subscription DirectSDK (Experimental)","authenticated":true,"is_current":true,
         "models":["claude-sonnet-5-5[1m]","claude-opus-5-5[1m]","claude-haiku-5-5[1m]","claude-fable-5"]},
        {"slug":"opencode-go","name":"OpenCode Go","authenticated":true,"models":["glm-5"]},
        {"slug":"empty-provider","name":"Empty provider","authenticated":true,"models":[]},
        {"slug":"signed-out","name":"Signed-out provider","authenticated":false,"models":["not-offered"]},
        {"slug":"mistral","name":"mistral","authenticated":true,"aliases":["custom:mistral","mistral"],
         "models":["deepseek-v4-1-flash-1017","mistral-large-4","mistral-small-latest"]}]}"""

    private fun resumeJson() = """{"session_id":"local-1","stored_session_id":"local-1","messages":[],"message_count":2,"running":$running,
        "authority_epoch":1,"replay_epoch":"e1","last_sequence":0,"subscription_id":"sub1","revision":$revision,"execution_generation":$generation,
        "pending":[],"prompts":[],"info":{"provider":"$claude","model":"$serverModel","reasoning_effort":"high"}}"""
    private val history = """{"rows":[{"id":11,"role":"assistant","content":"Earlier answer","timestamp":2},
        {"id":10,"role":"user","content":"Earlier question","timestamp":1}],"reset":false}"""

    @Before fun setUp() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path!!.substringBefore('?')
                http += "${request.method} $path"
                return when (path) {
                    "/api/auth/providers" -> json("""{"providers":[{"name":"basic","display_name":"Username & Password","supports_password":true}]}""")
                    "/auth/password-login" -> json("""{"ok":true}""")
                        .addHeader("Set-Cookie", "hermes_session_at=abc; Path=/; HttpOnly; SameSite=Lax; Max-Age=43200")
                        .addHeader("Set-Cookie", "hermes_session_rt=def; Path=/; HttpOnly; SameSite=Lax; Max-Age=2592000")
                    "/api/auth/me" -> json("""{"user":"admin"}""")
                    "/api/auth/ws-ticket" -> json("""{"ticket":"tk","ttl_seconds":30}""")
                    "/api/providers/oauth" -> json("""{"providers":[{"id":"fixture","name":"Test provider","flow":"pkce","status":{"logged_in":false}}]}""")
                    "/api/providers/oauth/fixture/start" -> json("""{"session_id":"fixture-ticket","flow":"pkce","auth_url":"https://accounts.example.org/authorize","poll_interval":3,"expires_in":120}""")
                    "/api/providers/oauth/fixture/poll/fixture-ticket" -> json("""{"session_id":"fixture-ticket","status":"pending"}""")
                    "/api/providers/oauth/sessions/fixture-ticket" -> json("""{"ok":true,"session_id":"fixture-ticket"}""")
                    "/api/ws" -> MockResponse().withWebSocketUpgrade(gateway())
                    else -> json("{}")
                }
            }
        }
        server.start()
    }

    private fun gateway() = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            socket = webSocket
            webSocket.send("""{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","session_id":"","payload":{"replay_epoch":"e1"}}}""")
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            val id = Regex("\"id\":(\\d+)").find(text)?.groupValues?.get(1) ?: return
            val method = Regex("\"method\":\"([^\"]+)\"").find(text)?.groupValues?.get(1)
            rpc += text
            val result = when (method) {
                "client.capabilities" -> """{"server_requests":["approval","clarify"]}"""
                "session.list" -> """{"sessions":[]}"""
                "model.options" -> catalogJson
                "session.resume" -> resumeJson()
                "session.transcript" -> history
                "prompt.submit" -> {
                    val sid = params(text).str("session_id") ?: ""
                    turns += sid to serverModel
                    generation++
                    """{"admission_id":"a1","status":"streaming","sequence":1}"""
                }
                "session.mutate" -> {
                    val op = Regex("\"operation\":\"([^\"]+)\"").find(text)!!.groupValues[1]
                    if (guard && op == "model" && "\"confirm\":\"$challenge\"" !in text) {
                        val refused = """{"session_id":"local-1","operation":"model","status":"confirmation_required",
                            "confirm_required":true,"confirm":"$challenge","target_model":"deepseek-v4-1-flash-1017",
                            "target_provider":"mistral","confirm_message":"$guardReason",
                            "warnings":[{"kind":"cost","title":"Cost","message":"$guardReason"}]}"""
                        webSocket.send("""{"jsonrpc":"2.0","id":$id,"result":$refused}""")
                        return
                    }
                    val req = params(text)
                    if (req.str("session_id") != "local-1" || req.str("expected_revision") != revision.toString() ||
                        req.str("expected_generation") != generation.toString()) {
                        webSocket.send("""{"jsonrpc":"2.0","id":$id,"error":{"code":4001,"message":"revision_conflict",
                            "data":{"reason":"revision_conflict","revision":$revision,"execution_generation":$generation}}}""")
                        return
                    }
                    revision++
                    generation++
                    val tail = if (op == "model") {
                        val m = Regex("\"model\":\"([^\"]+)\"").find(text)!!.groupValues[1]
                        val p = Regex("\"provider\":\"([^\"]+)\"").find(text)!!.groupValues[1]
                        serverModel = m
                        ""","model":"$m","provider":"${if (p == "mistral") "custom:mistral" else p}""""
                    } else {
                        val e = Regex("\"effort\":\"([^\"]+)\"").find(text)!!.groupValues[1]
                        ""","effort":"$e""""
                    }
                    """{"session_id":"local-1","revision":$revision,"execution_generation":$generation,"operation":"$op"$tail}"""
                }
                else -> "{}"
            }
            webSocket.send("""{"jsonrpc":"2.0","id":$id,"result":$result}""")
            if (method == "prompt.submit") {
                event(webSocket, "message.start", 11, "{}")
                event(webSocket, "message.complete", 12, """{"text":"Next reply","usage":{"model":"$serverModel","context_used":20,"context_max":200}}""")
                event(webSocket, "session.info", 13, """{"running":false,"revision":${++revision}}""")
            }
        }
    }

    private fun event(ws: WebSocket, type: String, seq: Int, payload: String) = ws.send(
        """{"jsonrpc":"2.0","method":"event","params":{"type":"$type","session_id":"local-1","seq":$seq,
            "replay_epoch":"e1","execution_generation":$generation,"admission_id":"a1","payload":$payload}}""",
    )

    @After fun tearDown() = server.shutdown()

    private fun json(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)

    private fun shown(text: String) = compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()

    private fun waitFor(what: String, timeoutMs: Long = 15_000, cond: () -> Boolean) {
        try {
            compose.waitUntil(timeoutMs) { shadowOf(android.os.Looper.getMainLooper()).idle(); crashes.isNotEmpty() || cond() }
        } catch (e: androidx.compose.ui.test.ComposeTimeoutException) {
            throw AssertionError(
                "timeout waiting for $what; login still shown=${shown("Anmelden")}, http requests=${server.requestCount}, " +
                    "rpc so far: ${rpc.map { it.take(90) }}\nUI: ${runCatching { compose.onRoot().printToString(1800) }.getOrElse { it.toString() }}",
                e,
            )
        }
        assertTrue("crashed: ${crashes.joinToString { it.stackTraceToString() }}", crashes.isEmpty())
    }

    private fun mutates() = synchronized(rpc) { rpc.filter { "\"method\":\"session.mutate\"" in it } }
    private fun params(frame: String) = (GatewayJson.parseToJsonElement(frame) as JsonObject).obj("params")!!

    private fun assertNoConfigWrites() {
        assertTrue("config.set must never be used", synchronized(rpc) { rpc.none { "config.set" in it } })
        assertTrue("chat must never use REST config/model writes", synchronized(http) {
            http.none { !it.startsWith("GET ") && ("/api/config" in it || "/api/model" in it) }
        })
    }

    private fun signIn() {
        compose.onNodeWithText("Server").performTextReplacement(server.url("/").toString().trimEnd('/'))
        compose.onNodeWithText("Benutzername").performTextReplacement("admin")
        compose.onNodeWithText("Passwort").performTextReplacement("geheim")
        compose.onNodeWithText("Anmelden").performClick()

        waitFor("login to finish") { !shown("Anmelden") }
        // Robolectric never delivers ProcessLifecycleOwner's ON_START, so the app would believe it is in the background
        // and not open the socket; deliver the callback by hand.
        compose.runOnUiThread { (compose.activity.application as KiroApplication).container.onForeground() }
        // Let the socket handshake settle (real threads; the compose clock does not wait for them).
        repeat(20) { Thread.sleep(100); compose.waitForIdle() }

        waitFor("chip from info") { shown("Sonnet 5.5 · hoch") }
        waitFor("nonempty transcript") { shown("Earlier answer") }
    }

    private fun openModelSheet() {
        signIn()
        compose.onNodeWithText("Sonnet 5.5 · hoch").performClick()
        waitFor("sheet") { shown("Mistral-API") }
    }

    private fun list() = compose.onNode(hasScrollToIndexAction() and SemanticsMatcher("model sheet list") {
        it.config.getOrNull(SemanticsProperties.IndexForKey)?.invoke("intro") == 0
    })
    private fun scrollTo(text: String) = list().performScrollToNode(hasText(text))
    private fun pickDeepSeek() {
        compose.onNodeWithText("Mistral-API").performClick()
        scrollTo("DeepSeek V4.1 Flash")
        compose.onNodeWithText("DeepSeek V4.1 Flash").performClick()
    }

    @Test
    fun providerSignInReturnsToTheSameAttemptAfterBrowserTripAndAppUnlock() {
        Shadow.extract<ShadowBiometricManager>(compose.activity.getSystemService(BiometricManager::class.java)).setCanAuthenticate(true)
        shadowOf(compose.activity.getSystemService(KeyguardManager::class.java)).setIsDeviceSecure(true)
        signIn()
        val container = (compose.activity.application as KiroApplication).container
        val activity = compose.activity
        fun label(id: Int) = activity.getString(id)
        compose.onNodeWithContentDescription(label(R.string.home_menu)).performClick()
        compose.onNodeWithText(label(R.string.home_menu_settings)).performClick()
        compose.onNodeWithText(label(R.string.oauth_title)).performScrollTo().performClick()
        waitFor("provider catalog") { shown("Test provider") }
        compose.onNodeWithText("Test provider").performScrollTo().performClick()
        waitFor("browser challenge") { shown(label(R.string.oauth_callback_label)) }
        val attempt = container.session.value!!.providerSignIn.state.value.challenge
        compose.onNodeWithText(label(R.string.oauth_open_browser)).performScrollTo().performClick()
        assertEquals("https://accounts.example.org/authorize", shadowOf(activity).nextStartedActivity.dataString)

        compose.runOnIdle {
            container.settings.lockEnabled = true
            container.onBackground()
            // AppLock uses wall time, not the Compose/playback clock.
            ReflectionHelpers.setField(container.lock, "backgroundedAt", System.currentTimeMillis() - 31_000)
            container.onForeground()
            assertTrue("The app must be locked before recomposition", container.lock.locked.value)
        }
        waitFor("app locked") { shown(label(R.string.lock_locked)) }
        assertFalse(shown(label(R.string.oauth_callback_label)))
        compose.runOnIdle { container.lock.unlock() }
        compose.onNodeWithText(label(R.string.oauth_callback_label)).assertExists()
        assertTrue(attempt === container.session.value!!.providerSignIn.state.value.challenge)
        assertEquals(1, http.count { it == "POST /api/providers/oauth/fixture/start" })
        assertNoConfigWrites()
    }

    @Test
    fun chipShowsTheSessionsModelTheSheetStartsWithTheSavedOfferAndAPickSendsMutate() {
        openModelSheet()
        assertTrue(shown("Claude-Abo"))
        assertTrue(shown("Standard für Kiro"))
        for (hidden in listOf("Claude Opus 5.5", "DeepSeek V4.1 Flash", "OpenRouter", "OpenCode Go")) {
            compose.onNodeWithText(hidden).assertDoesNotExist()
        }
        compose.onNodeWithText("Mistral-API").performClick()
        scrollTo("DeepSeek V4.1 Flash")

        // 3. pick: one fenced session.mutate with the fences of the resumed session, never config.set
        compose.onNodeWithText("DeepSeek V4.1 Flash").performClick()
        waitFor("mutate sent") { mutates().isNotEmpty() }
        val m = mutates().single()
        assertTrue(m, "\"operation\":\"model\"" in m)
        assertTrue(m, "\"model\":\"deepseek-v4-1-flash-1017\"" in m && "\"provider\":\"mistral\"" in m)
        assertTrue(m, "\"expected_revision\":1" in m && "\"expected_generation\":1" in m)
        assertTrue(m, "\"request_id\":\"" in m)
        waitFor("chip follows the confirmation") { shown("DeepSeek V4.1 Flash · hoch") }
        compose.onNodeWithText("DeepSeek V4.1 Flash").assertIsSelected()

        // The next mutate carries the fresh fences from the first answer.
        scrollTo("Niedrig")
        compose.onNodeWithText("Niedrig").performClick()
        waitFor("reasoning mutate") { mutates().size == 2 }
        val e = mutates()[1]
        assertTrue(e, "\"operation\":\"reasoning\"" in e && "\"effort\":\"low\"" in e)
        assertTrue(e, "\"expected_revision\":2" in e && "\"expected_generation\":2" in e)
        waitFor("chip depth") { shown("DeepSeek V4.1 Flash · niedrig") }

        assertEquals(target, serverModel)
        val container = (compose.activity.application as KiroApplication).container
        val controller = container.session.value!!.hub.controller("default")
        container.scope.launch { controller.send("Next question") }
        waitFor("following turn on the mounted conversation") { turns.isNotEmpty() && controller.state.value.chat.usage?.model == target }
        assertEquals(listOf("local-1" to target), turns.toList())
        assertTrue(controller.state.value.chat.items.any { it is app.kiro.protocol.ChatItem.Assistant && it.text == "Earlier answer" })
        assertTrue(controller.state.value.chat.items.any { it is app.kiro.protocol.ChatItem.Assistant && it.text == "Next reply" })
        assertNoConfigWrites()
        assertEquals(emptyList<Throwable>(), crashes.toList())
    }

    @Test
    fun aGuardedPickAsksWithTheServerReasonWithoutPaintingTheUnacceptedModel() {
        guard = true
        openModelSheet()
        pickDeepSeek()
        waitFor("guarded mutation") { mutates().size == 1 }
        waitFor("server guard reason", 5_000) { shown(guardReason) }
        assertTrue(shown("Sonnet 5.5 · hoch"))
        assertFalse(shown("DeepSeek V4.1 Flash · hoch"))
        compose.onNodeWithText("Abbrechen").performClick()
        waitFor("guard dismissed") { !shown(guardReason) }
        assertEquals(1, mutates().size)
        assertEquals("claude-sonnet-5-5[1m]", serverModel)
        assertNoConfigWrites()
    }

    @Test
    fun confirmingAGuardReturnsTheExactChallengeForTheSameTargetAndConversation() {
        guard = true
        openModelSheet()
        pickDeepSeek()
        waitFor("server guard reason") { shown(guardReason) }
        assertTrue(shown("Sonnet 5.5 · hoch"))
        compose.onNodeWithText("Modell wechseln").performClick()
        waitFor("accepted chip after consent") { shown("DeepSeek V4.1 Flash · hoch") }
        val (ask, confirm) = mutates().map(::params)
        assertEquals(2, mutates().size)
        assertEquals("local-1", ask.str("session_id"))
        assertEquals(ask.filterKeys { it != "request_id" && it != "payload" }, confirm.filterKeys { it != "request_id" && it != "payload" })
        assertTrue(ask.str("request_id") != confirm.str("request_id"))
        assertEquals(ask.obj("payload")!!.toMap(), confirm.obj("payload")!!.filterKeys { it != "confirm" })
        assertEquals(challenge, confirm.obj("payload")!!.str("confirm"))
        assertEquals(target, serverModel)
        assertNoConfigWrites()
    }

    @Test
    fun aRunningConversationKeepsTheOldChipAndAppliesTheQueuedChoiceAfterSettlement() {
        running = true
        openModelSheet()
        pickDeepSeek()
        waitFor("waiting on the old model") { shown("Sonnet 5.5 · hoch · Wechsel ausstehend") }
        assertTrue(mutates().isEmpty())
        assertFalse(shown("DeepSeek V4.1 Flash · hoch"))
        running = false
        revision = 2L
        generation = 2L
        event(socket!!, "session.info", 10, """{"running":false,"revision":2,"execution_generation":2}""")
        waitFor("accepted chip after settlement") { shown("DeepSeek V4.1 Flash · hoch") }
        val mutation = params(mutates().single())
        assertEquals("2", mutation.str("expected_revision"))
        assertEquals("2", mutation.str("expected_generation"))
        assertEquals(target, serverModel)
        assertNoConfigWrites()
    }

    @Test
    fun fullCatalogCanReachTheLastServerModelWithoutChangingTheOffer() {
        openModelSheet()
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val prefs = ctx.getSharedPreferences("kiro_settings", Context.MODE_PRIVATE)
        val storedOffer = prefs.getString(ChatOffer.KEY, null)
        assertEquals(ChatOffer.Base.ALLOW_LIST, ChatOffer.decode(storedOffer).base)

        val toggle = compose.onNodeWithText("Alle Anbieter anzeigen")
        toggle.assertIsOff().performClick().assertIsOn()
        scrollTo("OpenRouter")
        val provider = compose.onNodeWithText("OpenRouter")
        provider.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Eingeklappt"))
        compose.onNodeWithText("test/model-1").assertDoesNotExist()
        provider.performClick()
        provider.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Ausgeklappt"))
        list().performScrollToKey("model:${"openrouter".length}:openrouter:test/model-275")
        compose.onNodeWithText("test/model-275").assertIsDisplayed().assertHasClickAction()
        assertFalse("an unauthenticated provider is not in the list", hasListKey("provider:signed-out"))

        list().performScrollToKey("provider:empty-provider")
        compose.onNodeWithText("Empty provider").performClick()
        scrollTo("Keine Modelle für diesen Anbieter gemeldet.")
        compose.onNodeWithText("Keine Modelle für diesen Anbieter gemeldet.").assertIsDisplayed()

        list().performScrollToIndex(0)
        toggle.performClick().assertIsOff()
        assertFalse("turning off the full view restores the offer", hasListKey("provider:openrouter"))
        assertEquals(storedOffer, prefs.getString(ChatOffer.KEY, null))
        assertTrue("browsing never changes a model", mutates().isEmpty())
    }

    private fun hasListKey(key: String) = list().fetchSemanticsNode().config[SemanticsProperties.IndexForKey](key) >= 0
}

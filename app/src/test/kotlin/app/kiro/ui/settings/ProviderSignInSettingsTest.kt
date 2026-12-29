package app.kiro.ui.settings

import android.content.Context
import android.content.Intent
import android.os.Looper
import android.view.View
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.test.core.app.ApplicationProvider
import app.kiro.Contact
import app.kiro.R
import app.kiro.data.PersistentCookieJar
import app.kiro.data.SecureBox
import app.kiro.protocol.GatewayHttp
import app.kiro.protocol.HttpProviderOAuth
import app.kiro.protocol.OAuthException
import app.kiro.protocol.ProviderSignIn
import app.kiro.protocol.WriteGate
import app.kiro.ui.KiroTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import okhttp3.Cookie
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "en-w411dp-h1050dp-xxhdpi")
class ProviderSignInSettingsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val server = MockWebServer()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val requests = CopyOnWriteArrayList<RecordedRequest>()
    private val refreshes = mutableListOf<String>()
    private val callback = "http://localhost:9696/callback?code=ephemeral-fixture"
    @Volatile private var approved = false

    @After fun tearDown() { scope.cancel(); server.shutdown() }

    @Test fun browserAndPkceSubmissionStayInTheChosenProfileAndNoDefaultModelIsWritten() {
        screen(OAuthScenario.Pkce)
        tap(R.string.oauth_title)
        awaitText("Browser provider")
        compose.onNodeWithText("Test worker").performClick()
        await { requests.any { it.requestUrl?.queryParameter("profile") == "worker" } && shown("Browser provider") }
        compose.onNodeWithText("Browser provider").performScrollTo().performClick()
        awaitText(s(R.string.oauth_callback_label))
        val window = compose.activity.window
        assertNotEquals(0, window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE)
        assertEquals(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS, window.decorView.importantForAutofill)
        assertEquals(View.IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS, window.decorView.importantForContentCapture)
        tap(R.string.oauth_open_browser)
        val intent = shadowOf(compose.activity).nextStartedActivity
        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertTrue(intent.hasCategory(Intent.CATEGORY_BROWSABLE))
        assertEquals(true, intent.selector?.hasCategory(Intent.CATEGORY_APP_BROWSER))
        assertEquals("https://accounts.example.org/authorize?state=synthetic", intent.dataString)
        assertNull(intent.extras)
        val entry = compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.Password), useUnmergedTree = true)
        entry.performScrollTo().performTextInput(callback)
        val layout = mutableListOf<TextLayoutResult>()
        entry.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layout) }
        assertTrue(layout.isNotEmpty())
        assertFalse(layout.single().layoutInput.text.text.contains(callback))
        val semantics = entry.fetchSemanticsNode().config
        assertFalse(semantics[SemanticsProperties.EditableText].text.contains(callback))
        assertFalse(semantics[SemanticsProperties.InputText].text.contains(callback))
        assertEquals("•", semantics[SemanticsProperties.FillableData].textValue.toString())
        assertFalse(semantics.contains(SemanticsActions.CopyText))
        assertFalse(semantics.contains(SemanticsActions.CutText))
        tap(R.string.oauth_submit)
        awaitText(s(R.string.oauth_approved))
        awaitText(s(R.string.oauth_connected))
        assertEquals(listOf("worker"), refreshes)
        assertFalse(shown("discard@example.org"))
        val writes = requests.filter { it.method == "POST" || it.method == "DELETE" }
        assertEquals(listOf("/api/providers/oauth/fixture/start", "/api/providers/oauth/fixture/submit"), writes.map { it.requestUrl?.encodedPath })
        assertTrue(writes.all { it.requestUrl?.queryParameter("profile") == "worker" && it.getHeader("Cookie") == "hermes_session_at=fixture" })
        assertTrue(writes.last().body.clone().readUtf8().contains(callback))
        assertFalse(context.getSharedPreferences("oauth-test", Context.MODE_PRIVATE).all.values.any { it.toString().contains(callback) })
    }

    @Test fun unsupportedProvidersAreNotActionsAndBackCancelsOnlyTheDeviceSession() {
        screen(OAuthScenario.Device)
        tap(R.string.oauth_title)
        awaitText(s(R.string.oauth_external))
        assertTrue(shown("Desktop provider"))
        assertTrue(shown(s(R.string.oauth_changes_setup)))
        assertTrue(requests.none { it.method == "POST" })
        compose.onNodeWithText("Browser provider").performScrollTo().performClick()
        awaitText("FIXTURE-KEY")
        compose.onNodeWithContentDescription(s(R.string.ui_back)).performClick()
        await { requests.any { it.method == "DELETE" } }
        assertEquals("/api/providers/oauth/sessions/synthetic-attempt", requests.single { it.method == "DELETE" }.requestUrl?.encodedPath)
        assertEquals("default", requests.single { it.method == "DELETE" }.requestUrl?.queryParameter("profile"))
        assertFalse(shown("FIXTURE-KEY"))
        assertEquals(0, compose.activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE)
        assertTrue(refreshes.isEmpty())
    }

    @Test fun discardedLoginCannotSendRequestsWithCookiesFromANewLoginInTheSameSlot(): Unit = runBlocking {
        val base = server.url("/")
        val jar = cookieJar()
        fun oauth() = HttpProviderOAuth(GatewayHttp(base, OkHttpClient.Builder().cookieJar(jar.forCurrentLogin()).build()))
        fun saveLogin(value: String) = jar.saveFromResponse(base, listOf(
            Cookie.Builder().hostOnlyDomain(base.host).path("/").name("hermes_session_at").value(value).build(),
        ))
        saveLogin("first-fixture")
        val previous = oauth()
        server.enqueue(MockResponse().setBody("""{"providers":[]}"""))
        assertTrue(previous.catalog("default").isEmpty())
        assertEquals("hermes_session_at=first-fixture", server.takeRequest(1, TimeUnit.SECONDS)?.getHeader("Cookie"))
        jar.clear()
        saveLogin("second-fixture")
        server.enqueue(MockResponse().setBody("""{"providers":[]}"""))
        assertTrue(runCatching { previous.catalog("default") }.exceptionOrNull() is OAuthException)
        assertNull(server.takeRequest(150, TimeUnit.MILLISECONDS))
        assertTrue(oauth().catalog("default").isEmpty())
        assertEquals("hermes_session_at=second-fixture", server.takeRequest(1, TimeUnit.SECONDS)?.getHeader("Cookie"))
    }

    private enum class OAuthScenario { Device, Pkce }

    private fun screen(scenario: OAuthScenario) {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests += request
                if (request.getHeader("Cookie") != "hermes_session_at=fixture") return MockResponse().setResponseCode(401)
                val body = when (request.requestUrl?.encodedPath) {
                    "/api/providers/oauth" -> """{"providers":[{"id":"fixture","name":"Browser provider","flow":"${if (scenario == OAuthScenario.Pkce) "pkce" else "device_code"}","status":{"logged_in":$approved,"account_email":"discard@example.org"}},
                        {"id":"cli-fixture","name":"Desktop provider","flow":"external","status":{"logged_in":false}},
                        {"id":"nous","name":"Nous Portal","flow":"device_code","status":{"logged_in":false}}]}"""
                    "/api/providers/oauth/fixture/start" -> if (scenario == OAuthScenario.Pkce) {
                        """{"session_id":"synthetic-attempt","flow":"pkce","auth_url":"https://accounts.example.org/authorize?state=synthetic","poll_interval":10,"expires_in":120}"""
                    } else {
                        """{"session_id":"synthetic-attempt","flow":"device_code","verification_url":"https://accounts.example.org/device","user_code":"FIXTURE-KEY","poll_interval":10,"expires_in":120}"""
                    }
                    "/api/providers/oauth/fixture/submit" -> {
                        approved = request.body.clone().readUtf8().contains(callback)
                        """{"ok":$approved,"status":"${if (approved) "approved" else "error"}","account_email":"discard@example.org"}"""
                    }
                    "/api/providers/oauth/fixture/poll/synthetic-attempt" -> """{"session_id":"synthetic-attempt","status":"pending"}"""
                    "/api/providers/oauth/sessions/synthetic-attempt" -> """{"ok":true,"session_id":"synthetic-attempt"}"""
                    else -> return MockResponse().setResponseCode(404)
                }
                return MockResponse().setHeader("Content-Type", "application/json").setBody(body)
            }
        }
        val base = server.url("/")
        val jar = cookieJar()
        jar.saveFromResponse(base, listOf(Cookie.Builder().hostOnlyDomain(base.host).path("/").name("hermes_session_at").value("fixture").build()))
        val backend = HttpProviderOAuth(GatewayHttp(base, OkHttpClient.Builder().cookieJar(jar.forCurrentLogin()).build()))
        val controller = ProviderSignIn(scope, backend, android.os.SystemClock::elapsedRealtime) { refreshes += it }
        val agents = listOf(Contact("default", "Test default", 0, Color.Blue), Contact("worker", "Test worker", 0, Color.Red))
        compose.setContent {
            KiroTheme {
                SettingsScreen("example.org", "fixture-user", false, false, "0", {}, {}, {},
                    providerSignIn = ProviderSignInUi(controller, "Example", agents, "default", WriteGate.OPEN) { false })
            }
        }
    }

    private fun cookieJar() = PersistentCookieJar(context.getSharedPreferences("oauth-test", Context.MODE_PRIVATE), object : SecureBox {
        override fun seal(plain: String) = plain
        override fun open(blob: String) = blob
    }).also { it.clear() }

    private fun s(id: Int) = compose.activity.getString(id)
    private fun tap(id: Int) { compose.onNodeWithText(s(id)).performScrollTo().performClick() }
    private fun awaitText(text: String) = await { shown(text) }
    private fun shown(text: String) = compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
    private fun await(test: () -> Boolean) {
        compose.waitUntil(7_500) {
            shadowOf(Looper.getMainLooper()).idle()
            compose.waitForIdle()
            test()
        }
    }
}

package app.kiro

import android.app.Application
import app.kiro.attach.AttachmentReader
import app.kiro.data.KeystoreSecureBox
import app.kiro.data.PersistentCookieJar
import app.kiro.data.SecureBox
import app.kiro.data.Settings
import app.kiro.lock.AppLock
import app.kiro.media.MediaCache
import app.kiro.net.NetworkWatcher
import app.kiro.net.SystemVpnState
import app.kiro.net.VpnGuardInterceptor
import app.kiro.net.VpnState
import app.kiro.voice.AndroidVoice
import app.kiro.voice.VoiceKit
import app.kiro.protocol.AuthException
import app.kiro.protocol.ChatBackend
import app.kiro.protocol.ConnectionState
import app.kiro.protocol.GatewayApi
import app.kiro.protocol.GatewayClient
import app.kiro.protocol.GatewayHttp
import app.kiro.protocol.ServerUnreachableException
import app.kiro.protocol.VpnRequiredException
import app.kiro.protocol.isVpnRequired
import app.kiro.protocol.WsLink
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

sealed interface AuthState {
    data object Checking : AuthState
    data class SignedOut(val message: String? = null) : AuthState
    data object SignedIn : AuthState
}

/** Why a sign-in did not work. [vpnRequired] makes the login screen offer to open Tailscale. */
data class LoginFailure(val message: String, val vpnRequired: Boolean = false)

/** Everything that exists only while signed in to one server. */
class AppSession(
    val baseUrl: String,
    val http: GatewayHttp,
    val client: GatewayClient,
    val api: ChatBackend,
    val hub: ChatHub,
    val scope: CoroutineScope,
)

/**
 * Manual dependency wiring (small app, no DI framework). Lives for the whole process; the gateway socket is
 * held only while the app is visible, since a phone kills background sockets anyway and turns keep running on
 * the server.
 */
class AppContainer(
    val app: Application,
    box: SecureBox = KeystoreSecureBox(),
    val vpn: VpnState = SystemVpnState(app),
) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    val settings = Settings(app)
    val cookieJar = PersistentCookieJar(app.getSharedPreferences("kiro_session", android.content.Context.MODE_PRIVATE), box)
    val okHttp: OkHttpClient = OkHttpClient.Builder()
        .cookieJar(cookieJar)
        // Before the cookie jar and before any socket: no VPN, no clear-text request (see VpnGuardInterceptor).
        .addInterceptor(VpnGuardInterceptor(vpn))
        .addNetworkInterceptor(VpnGuardInterceptor(vpn))
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .pingInterval(20, TimeUnit.SECONDS) // detects a half-dead socket after a network change
        .build()

    /** Microphone and speaker of the talk mode; tests swap in fakes. */
    var voiceFactory: (AppSession, CoroutineScope) -> VoiceKit =
        { s, sc -> AndroidVoice.kit(app, s, sc) }

    val attachments = AttachmentReader(app)
    val lock = AppLock(enabled = { settings.lockEnabled })

    private val _auth = MutableStateFlow<AuthState>(AuthState.Checking)
    val auth: StateFlow<AuthState> = _auth.asStateFlow()

    private val _session = MutableStateFlow<AppSession?>(null)
    val session: StateFlow<AppSession?> = _session.asStateFlow()

    val media = MediaCache(app) { _session.value?.http }

    private var foreground = false
    private var stopJob: Job? = null
    private var watchJob: Job? = null
    private val network = NetworkWatcher(app) { switched ->
        _session.value?.client?.let { if (switched) { it.reconnect(); it.nudge() } else it.nudge() }
    }

    init {
        if (cookieJar.hasSession()) {
            _auth.value = AuthState.SignedIn
            openSession(settings.serverUrl)
            scope.launch { verifySession() }
        } else {
            _auth.value = AuthState.SignedOut()
        }
    }

    private fun openSession(url: String) {
        _session.value?.let { closeSession(it) }
        val http = GatewayHttp(url, okHttp)
        // Own scope per sign-in, so signing out cancels every collector that belongs to it.
        val sessionScope = CoroutineScope(SupervisorJob(scope.coroutineContext[Job]) + Dispatchers.Main.immediate)
        val client = GatewayClient({ WsLink.open(http) }, sessionScope)
        val api = GatewayApi(client, BuildConfig.VERSION_NAME)
        val hub = ChatHub(api, client.events, client.state, sessionScope, settings)
        val s = AppSession(url, http, client, api, hub, sessionScope)
        _session.value = s
        hub.start()
        // A refresh token that expired or was revoked ends in AuthRequired: go back to the login screen.
        watchJob?.cancel()
        watchJob = scope.launch {
            client.state.collect { st ->
                if (st is ConnectionState.AuthRequired && _auth.value == AuthState.SignedIn) signOutLocal(st.reason)
            }
        }
        if (foreground) {
            client.start()
            network.start()
        }
    }

    private fun closeSession(s: AppSession) {
        watchJob?.cancel()
        s.client.stop()
        s.hub.reset()
        s.scope.cancel()
        network.stop()
    }

    /** Checks the saved cookies once at start; offline is fine (we stay signed in and retry on connect). */
    private suspend fun verifySession() {
        val s = _session.value ?: return
        try {
            if (!s.http.isSignedIn()) signOutLocal("Anmeldung abgelaufen – bitte neu anmelden")
        } catch (e: ServerUnreachableException) {
            // keep the session; the connection banner explains
        } catch (e: AuthException) {
            signOutLocal("Anmeldung abgelaufen – bitte neu anmelden")
        }
    }

    /** Returns what the login screen should show, or null on success. */
    suspend fun login(urlInput: String, user: String, password: String): LoginFailure? {
        val url = Settings.normalizeServerUrl(urlInput) ?: return LoginFailure("Die Server-Adresse ist ungültig")
        if (user.isBlank() || password.isEmpty()) return LoginFailure("Benutzername und Passwort eingeben")
        // Clear text only over a VPN: ask before the password is even handed to the HTTP layer.
        if (url.startsWith("http://") && !vpn.isActive()) return LoginFailure(VpnRequiredException.VPN_REQUIRED_TEXT, vpnRequired = true)
        cookieJar.clear()
        val http = GatewayHttp(url, okHttp)
        return try {
            http.login(user.trim(), password)
            settings.serverUrl = url
            settings.username = user.trim()
            openSession(url)
            _auth.value = AuthState.SignedIn
            null
        } catch (e: AuthException) {
            LoginFailure(e.message ?: "Anmeldung fehlgeschlagen")
        } catch (e: ServerUnreachableException) {
            LoginFailure(e.message ?: "Server nicht erreichbar", vpnRequired = e.isVpnRequired())
        }
    }

    fun logout() {
        val s = _session.value
        scope.launch {
            runCatching { s?.http?.logout() }
            signOutLocal(null)
        }
    }

    private fun signOutLocal(message: String?) {
        _session.value?.let { closeSession(it) }
        _session.value = null
        cookieJar.clear()
        clearCaches()
        _auth.value = AuthState.SignedOut(message)
    }

    /** Downloaded media, staged outgoing files and camera shots: nothing of the old account stays behind. */
    private fun clearCaches() {
        media.clear()
        attachments.clearAll()
        java.io.File(app.cacheDir, "camera").deleteRecursively()
    }

    fun onForeground() {
        foreground = true
        stopJob?.cancel()
        lock.onForegrounded()
        _session.value?.let {
            it.client.start()
            it.client.nudge()
            network.start()
        }
    }

    fun onBackground() {
        foreground = false
        lock.onBackgrounded()
        stopJob?.cancel()
        // Short app switches keep the socket; after a while a phone would kill it anyway, so close cleanly.
        stopJob = scope.launch {
            delay(45_000)
            if (!foreground) {
                _session.value?.client?.stop()
                network.stop()
            }
        }
    }
}

package app.kiro

import app.kiro.i18n.text
import app.kiro.i18n.Lang
import android.app.Application
import app.kiro.actions.ActionEngine
import app.kiro.actions.AndroidActionNotifier
import app.kiro.actions.AndroidPhone
import app.kiro.actions.PrefsActionLedger
import app.kiro.attach.AttachmentReader
import app.kiro.car.CarConversation
import app.kiro.data.KeystoreSecureBox
import app.kiro.data.PersistentCookieJar
import app.kiro.data.SecureBox
import app.kiro.data.Settings
import app.kiro.lock.AppLock
import app.kiro.media.MediaCache
import app.kiro.net.NetworkWatcher
import app.kiro.net.SystemVpnState
import app.kiro.net.addNetworkGuards
import app.kiro.net.VpnState
import app.kiro.outbox.EncryptedOutboxFiles
import app.kiro.outbox.EncryptedOutboxStorage
import app.kiro.protocol.uiText
import app.kiro.protocol.verbatim
import app.kiro.protocol.Outbox
import app.kiro.protocol.QueuedMessage
import app.kiro.protocol.ScheduleText
import app.kiro.protocol.SchedulePolicy
import app.kiro.protocol.ScheduledOutcome
import app.kiro.protocol.ScheduledStore
import app.kiro.schedule.AndroidScheduleBackend
import app.kiro.schedule.EncryptedScheduledStorage
import app.kiro.data.EncryptedSeenSessionStorage
import app.kiro.schedule.MessageScheduler
import app.kiro.schedule.ScheduleBackend
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.withContext
import app.kiro.voice.TalkIntent
import app.kiro.widget.KiroWidget
import app.kiro.push.AndroidNotifier
import app.kiro.push.FileInboxStorage
import app.kiro.push.Inbox
import app.kiro.push.PrefsPushState
import app.kiro.push.PushChannels
import app.kiro.push.PushController
import app.kiro.push.PushNotifier
import app.kiro.push.PushService
import app.kiro.push.TurnSnapshot
import app.kiro.push.TurnTracker
import app.kiro.voice.AndroidChime
import app.kiro.voice.AndroidHeyKiroNotifier
import app.kiro.voice.AndroidServiceLink
import app.kiro.voice.AndroidVoice
import app.kiro.voice.AudioModeWatch
import app.kiro.voice.ControllerVoiceChat
import app.kiro.voice.ConversationHost
import app.kiro.voice.DeviceState
import app.kiro.voice.EndReason
import app.kiro.voice.AndroidHeadsetButtons
import app.kiro.voice.GatewayHold
import app.kiro.voice.HeadsetButtons
import app.kiro.voice.Origin
import app.kiro.voice.AudioRecordSource
import app.kiro.voice.ServiceLink
import app.kiro.voice.SpokenRestart
import app.kiro.protocol.VoiceTurn
import app.kiro.voice.VoiceChannels
import app.kiro.voice.LocalSpeechDeps
import app.kiro.voice.VoiceKit
import app.kiro.voice.VoiceLatencyLog
import app.kiro.voice.local.ModelDownloader
import app.kiro.voice.local.ModelStore
import app.kiro.voice.local.OkHttpModelFetcher
import app.kiro.voice.local.SpeechModelManager
import app.kiro.dist.DistEndpoint
import app.kiro.dist.DistHttp
import app.kiro.dist.forDist
import app.kiro.heute.EncryptedHeuteStorage
import app.kiro.heute.HeuteRepository
import app.kiro.update.AndroidApkInspector
import app.kiro.update.AndroidApkInstaller
import app.kiro.update.GitHubReleases
import app.kiro.update.UpdateManager
import app.kiro.update.forGitHub
import app.kiro.net.InMemoryCookieJar
import app.kiro.protocol.CleartextRefusedException
import app.kiro.protocol.HostAddress
import app.kiro.protocol.ServerCheck
import app.kiro.protocol.ServerProfile
import app.kiro.protocol.ServerProfiles
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import app.kiro.wake.AudioWakeProbe
import app.kiro.wake.WakeTester
import app.kiro.wake.AudioWakeListener
import app.kiro.wake.SherpaKeywordEngine
import app.kiro.wake.WakeController
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import app.kiro.protocol.AuthException
import app.kiro.protocol.ChatBackend
import app.kiro.protocol.ChatItem
import app.kiro.protocol.ChatScreenState
import app.kiro.protocol.ConnectionState
import app.kiro.protocol.PromptState
import app.kiro.protocol.HermesUpdateTracker
import app.kiro.protocol.HttpHermesUpdate
import app.kiro.protocol.RestartTracker
import app.kiro.protocol.ServerRestarter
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
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

sealed interface AuthState {
    data object Checking : AuthState
    data class SignedOut(val message: String? = null) : AuthState
    data object SignedIn : AuthState
}

/** Why a sign-in did not work. [vpnRequired] makes the login screen offer to open Tailscale. */
data class LoginFailure(val message: String, val vpnRequired: Boolean = false, val cleartextRefused: Boolean = false)

/** Everything that exists only while signed in to one server. */
class AppSession(
    val baseUrl: String,
    val http: GatewayHttp,
    val client: GatewayClient,
    val api: ChatBackend,
    val hub: ChatHub,
    val scope: CoroutineScope,
    /** `/restart`: asks the server once and follows the expected connection drop. */
    val restart: RestartTracker,
    /** `/update`: Hermes updates itself on the server (dashboard routes), followed until the receipt says how it ended. */
    val update: HermesUpdateTracker,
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

    /** The agents of the app (see [AgentDirectory]): what the server last listed (or its cached copy), the assistant's name from the settings. */
    private fun installAgents(server: List<ServerProfile> = ServerProfiles.decode(settings.agentsCache)) =
        Contacts.install(AgentDirectory.contacts(server, settings.assistantName, settings.agentsAll))

    init {
        installAgents()
    }
    val cookieJar = PersistentCookieJar(app.getSharedPreferences("kiro_session", android.content.Context.MODE_PRIVATE), box)
    val okHttp: OkHttpClient = OkHttpClient.Builder()
        .cookieJar(cookieJar)
        // Before the cookie jar and before any socket: no clear text to a public address, and none over Tailscale without the VPN
        // (see CleartextGuardInterceptor, VpnGuardInterceptor).
        .addNetworkGuards(vpn)
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .pingInterval(20, TimeUnit.SECONDS) // detects a half-dead socket after a network change
        .build()

    /** Microphone and speaker of the talk mode; tests swap in fakes. */
    var voiceFactory: (AppSession, CoroutineScope) -> VoiceKit =
        { s, sc -> AndroidVoice.kit(app, s, sc, LocalSpeechDeps(settings, speechStore, voiceLatency, onModelMissing = { m -> scope.launch { speechModels.ensure(m) } })) }

    // ---- speech recognition on the phone (0.9): the model is downloaded on request, never part of the APK ----
    val speechStore = ModelStore(java.io.File(app.filesDir, "stt"))
    val speechModels = SpeechModelManager(scope, speechStore, ModelDownloader(speechStore, OkHttpModelFetcher()))

    /** Where the time of a spoken turn goes (in memory; the settings show the last turns). */
    val voiceLatency = VoiceLatencyLog(sink = { android.util.Log.i("KiroVoice", it) })

    val attachments = AttachmentReader(app)
    val lock = AppLock(enabled = { settings.lockEnabled })

    // ---- conversation outside the screen (0.6): the talk mode and "Hey Kiro" are one conversation, owned here ----
    @Volatile private var foreground = false

    /** The app is on screen right now (0.9.9: decides whether a live conversation's status pops up). */
    val appVisible: Boolean get() = foreground

    /** The microphone foreground service; tests swap it out. */
    var serviceLink: ServiceLink = AndroidServiceLink(app)

    private val serviceProxy = object : ServiceLink {
        override fun ensureRunning() = serviceLink.ensureRunning()
        override val foreground: Boolean get() = serviceLink.foreground
    }

    private val chime = AndroidChime()

    /** The headset's button during a conversation (0.7); tests swap it out. */
    var headsetButtons: HeadsetButtons = AndroidHeadsetButtons(app)
    private val headsetProxy = object : HeadsetButtons {
        override fun open(onPress: () -> Unit) = headsetButtons.open(onPress)
        override fun close() = headsetButtons.close()
    }

    /** The phone's lock screen is up; the assistant button asks this (tests swap it out). */
    var deviceLocked: () -> Boolean = { DeviceState.locked(app) }
    private val heyKiroNotifier = AndroidHeyKiroNotifier(app)
    private var gatewayHolds = 0

    /** While a conversation runs the gateway connection stays, whatever the screen does (the app would let it go after 45 s). */
    private val gatewayHold = object : GatewayHold {
        override fun hold() {
            gatewayHolds++
            stopJob?.cancel()
            _session.value?.let { it.client.start(); it.client.nudge(); network.start() }
        }

        override fun release() {
            gatewayHolds = (gatewayHolds - 1).coerceAtLeast(0)
            if (!foreground) scheduleGatewayRelease()
        }
    }

    private fun micAllowed() = androidx.core.content.ContextCompat.checkSelfPermission(app, android.Manifest.permission.RECORD_AUDIO) ==
        android.content.pm.PackageManager.PERMISSION_GRANTED

    val talk = ConversationHost(
        scope = scope,
        ready = { _session.value != null },
        kit = { sc -> voiceFactory(_session.value!!, sc) },
        chat = { profile -> ControllerVoiceChat(_session.value!!.hub.controller(profile), { DeviceState.locked(app) || lock.needsUnlock() }) },
        awaitConnected = { ms -> _session.value?.let { s -> withTimeoutOrNull(ms) { s.client.state.first { it is ConnectionState.Connected } } != null } ?: false },
        // "Hey Kiro" starts the live conversation exactly like the live button (0.9.7): a new chat with the live model and depth
        // of the settings, and the empty one is removed again at the end. No activity involved: this runs with the screen off.
        openLive = { profile -> _session.value?.hub?.startLive(profile) ?: Unit },
        closeLive = { profile -> _session.value?.hub?.closeLive(profile) },
        handsFree = { settings.talkHandsFree },
        bargeIn = { settings.talkBargeIn },
        micAllowed = ::micAllowed,
        service = serviceProxy,
        gateway = gatewayHold,
        chime = chime,
        focus = AudioModeWatch(app),
        notifier = heyKiroNotifier,
        headset = headsetProxy,
        onFalseStart = { settings.wakeFalseStarts = settings.wakeFalseStarts + 1 },
        onChange = { wake.refresh() },
        latency = voiceLatency,
    )

    /** What the activation word starts (0.9.7): the live conversation with Kiro, headless. False: refused (see [ConversationHost.begin]). */
    fun beginWakeConversation(): Boolean = talk.begin(Contacts.all.first().profile, Origin.WAKE)

    /** "Hey Kiro": the keyword listener. Off until the user switches it on. */
    val wake: WakeController = WakeController(
        scope = scope,
        config = settings,
        signedIn = { _auth.value == AuthState.SignedIn && _session.value != null },
        visible = { foreground },
        charging = { DeviceState.charging(app) },
        locked = { DeviceState.locked(app) },
        appLocked = { lock.needsUnlock() },
        conversationActive = { talk.active },
        micAllowed = ::micAllowed,
        listener = AudioWakeListener(engine = { t -> SherpaKeywordEngine.create(app, t) }, source = { AudioRecordSource() }),
        service = serviceProxy,
        chime = chime,
        notifier = heyKiroNotifier,
        converse = { _ -> beginWakeConversation() },
    )

    /** The "Testen" of "Hey Kiro" (0.7): own microphone loop while the sheet is on screen; the listener steps aside meanwhile. */
    val wakeTester = WakeTester(
        probe = AudioWakeProbe(engine = { t -> SherpaKeywordEngine.create(app, t) }, source = { AudioRecordSource() }),
        onActive = { wake.setTesting(it) },
    )

    // ---- the home server's static side (0.7): updates and the "Heute" card, port 8766 next to the gateway ----
    private val dist = DistHttp(okHttp.forDist())
    private fun distBase() = DistEndpoint.base(settings.serverUrl)

    // The owner's own server first (port 8766, only when it answers); otherwise the GitHub release of the app (0.10).
    private val gitHub = GitHubReleases()
    private val gitHubHttp = DistHttp(okHttp.forGitHub())
    val updates = UpdateManager(
        scope = scope, http = { dist }, base = ::distBase, prefs = settings,
        inspector = AndroidApkInspector(app), installer = AndroidApkInstaller(app),
        dir = java.io.File(app.cacheDir, "update"), visible = { foreground },
        github = gitHub, githubHttp = { gitHubHttp },
    )
    val heute = HeuteRepository(
        scope = scope, http = { dist }, base = ::distBase,
        storage = EncryptedHeuteStorage(java.io.File(app.filesDir, "heute.bin"), box),
    )

    private val _auth = MutableStateFlow<AuthState>(AuthState.Checking)
    val auth: StateFlow<AuthState> = _auth.asStateFlow()

    private val _session = MutableStateFlow<AppSession?>(null)
    val session: StateFlow<AppSession?> = _session.asStateFlow()

    val media = MediaCache(app) { _session.value?.http }

    // ---- push (0.3): ntfy stream, inbox, "Kiro ist fertig" ----
    val pushState = PrefsPushState(app.getSharedPreferences("kiro_push", android.content.Context.MODE_PRIVATE))
    private val inboxStorage = FileInboxStorage(java.io.File(app.filesDir, "inbox.json"))
    val inbox = Inbox(inboxStorage)
    /** Kiro's replies as conversation notifications (0.9.3): what Android Auto reads aloud and lets the user answer by voice. */
    val car = CarConversation(app)
    val notifier: PushNotifier = AndroidNotifier(app, car)

    // ---- phone actions (0.4): the `kiro-act` topic of the same stream ----

    /** The app is on screen and not behind its own fingerprint lock: then Kiro's actions may run in front of the user. */
    val visibleToUser: Boolean get() = foreground && !lock.locked.value
    val actions = ActionEngine(
        enabled = { settings.actionsEnabled }, direct = { settings.actionsDirect },
        ledger = PrefsActionLedger(app.getSharedPreferences("kiro_actions", android.content.Context.MODE_PRIVATE)),
        inbox = inbox, notifier = AndroidActionNotifier(app), phone = AndroidPhone(app), visible = { visibleToUser },
        // A locked phone approves nothing: the buttons of a notification want the unlock anyway, this is the second lock.
        // The app's own fingerprint lock counts the same (also after its grace time in the background).
        locked = { DeviceState.locked(app) || lock.needsUnlock() },
    )

    // ---- offline queue (0.5): written messages wait here while there is no connection ----
    private val outboxStorage = EncryptedOutboxStorage(java.io.File(app.filesDir, "outbox.bin"), box)
    val outbox = Outbox(outboxStorage)
    val outboxFiles = EncryptedOutboxFiles(java.io.File(app.filesDir, "outbox"), box, java.io.File(app.cacheDir, "outgoing"))

    // ---- scheduled messages (0.9.4): "Senden planen" on the send button; due ones move into the queue above ----
    private val scheduledStorage = EncryptedScheduledStorage(java.io.File(app.filesDir, "scheduled.bin"), box)
    val scheduled = ScheduledStore(scheduledStorage)

    /** 0.9.5: the rows "Gespräche" has seen (metadata only), so a conversation the gateway stops listing stays in the list. */
    private val seenSessions = EncryptedSeenSessionStorage(java.io.File(app.filesDir, "seen-sessions"), box)

    /** The alarm and the WorkManager jobs; tests swap in a recorder. */
    var scheduleBackend: ScheduleBackend = AndroidScheduleBackend(app)
    val scheduler = MessageScheduler(scheduled, outbox, outboxFiles, backend = { scheduleBackend })

    /** One line per scheduled message that went out while the app was open ("Geplante Nachricht gesendet" / "… verspätet gesendet"). */
    private val _scheduledNotices = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val scheduledNotices: SharedFlow<String> = _scheduledNotices.asSharedFlow()
    private var scheduledSentInPass = java.util.concurrent.atomic.AtomicInteger(0)

    val push = PushController(app, settings, pushState, inbox, notifier, vpn, CoroutineScope(SupervisorJob() + Dispatchers.IO), actions = actions::handle)

    /** Watches the running turns while the app is in the background; only with push switched on (the service keeps the process alive). */
    val turns = TurnTracker(
        onDone = { profile, done ->
            notifier.turnDone(profile, done)
            // 0.9.6: the bell „Heute erledigt“ gets the finished turn at once, without waiting for the next load of the list.
            _session.value?.hub?.bell?.turnFinished(profile, done.sessionId, null, done.text)
        },
        onNeedsYou = notifier::needsYou,
        armingEnabled = { settings.pushEnabled },
    )

    /** Starts the push service; tests swap it out. A refusal by Android is not an error: the next app start tries again. */
    var pushStarter: () -> Unit = { PushService.start(app) }

    /** Stops the push service (explicit sign-out); tests swap it out. */
    var pushStopper: () -> Unit = { PushService.stop(app) }

    /** Push runs only while signed in and switched on: after a sign-out the phone no longer shows anything from Kiro. */
    val pushWanted: Boolean get() = settings.pushEnabled && _auth.value == AuthState.SignedIn

    private var stopJob: Job? = null
    private var watchJob: Job? = null
    private var turnJob: Job? = null
    private var holdJob: Job? = null
    private val network = NetworkWatcher(app) { switched ->
        _session.value?.client?.let { if (switched) { it.reconnect(); it.nudge() } else it.nudge() }
    }

    init {
        // A process that a notification action started (no activity, so no foreground event ever comes) is a background process.
        turns.setForeground(false)
        // Channels exist from the first start on, so a "fertig" notice works even if Android refused the service.
        runCatching { PushChannels.create(app) }
        runCatching { VoiceChannels.create(app) }
        // A language switch renames what Android keeps and shows outside of our screens: the notification channels (renamed in
        // place, the user's settings stay), the launcher shortcut and the widget.
        Lang.addListener {
            runCatching { PushChannels.create(app) }
            runCatching { VoiceChannels.create(app) }
            runCatching { TalkIntent.publishShortcut(app) }
            runCatching { KiroWidget.refresh(app) }
        }
        // The inbox file is read off the main thread; messages that arrive before that stay (see Inbox.load).
        scope.launch(Dispatchers.IO) {
            inbox.load(inboxStorage.load())
            // The widget shows only the number of unread messages; it follows the inbox, there is no timer.
            // Started after the load, so the start-up 0 never replaces the real count on the home screen.
            inbox.unread.collect { n -> KiroWidget.refresh(app, n) }
        }
        scope.launch(Dispatchers.IO) { outbox.load(outboxStorage.load()) }
        // Scheduled messages: read, then look at once whether one came due while the app was not running (a lost alarm, a reboot).
        scope.launch(Dispatchers.IO) {
            scheduled.load(scheduledStorage.load())
            withContext(Dispatchers.Main) { runCatching { scheduleTick(waitMs = 0, deliver = false) } }
        }
        updates.cleanup()
        heute.loadSaved()
        speechModels.refresh()
        // A background turn keeps the gateway connection open, then lets go again.
        scope.launch {
            turns.holding.collect { holding ->
                holdJob?.cancel()
                if (holding) {
                    holdJob = scope.launch { delay(turns.maxHoldMs); turns.expire() }
                } else if (!foreground) {
                    scheduleGatewayRelease()
                }
            }
        }
        // No server stored (a fresh install, or a build without a legacy server and a session of nobody): the setup screen.
        if (cookieJar.hasSession() && settings.serverUrl.isNotBlank()) {
            _auth.value = AuthState.SignedIn
            openSession(settings.serverUrl)
            scope.launch { verifySession() }
        } else {
            _auth.value = AuthState.SignedOut()
        }
    }

    private fun openSession(url: String) {
        _session.value?.let { closeSession(it) }
        installAgents()
        val http = GatewayHttp(url, okHttp)
        // Own scope per sign-in, so signing out cancels every collector that belongs to it.
        val sessionScope = CoroutineScope(SupervisorJob(scope.coroutineContext[Job]) + Dispatchers.Main.immediate)
        val client = GatewayClient({ WsLink.open(http) }, sessionScope)
        val api = GatewayApi(client, BuildConfig.VERSION_NAME)
        val hub = ChatHub(
            api, client.events, client.state, sessionScope, settings,
            outbox = outbox, outboxFiles = outboxFiles, restoreFile = outboxFiles::restore, onQueueSent = ::queueSent,
            scheduled = scheduled, onDelivered = ::queuedDelivered, seen = seenSessions,
        )
        val restart = RestartTracker(sessionScope, client.state, ServerRestarter { http.restartGateway() })
        val update = HermesUpdateTracker(sessionScope, HttpHermesUpdate(http))
        val s = AppSession(url, http, client, api, hub, sessionScope, restart, update)
        _session.value = s
        hub.bell.setForeground(foreground)
        hub.start()
        turnJob?.cancel()
        turnJob = sessionScope.launch {
            val flows = hub.controllers.map { (profile, c) -> c.state.map { snapshotOf(profile, it) }.distinctUntilChanged() }
            combine(flows) { it.toList() }.collect { turns.update(it) }
        }
        // A refresh token that expired or was revoked ends in AuthRequired: go back to the login screen.
        watchJob?.cancel()
        watchJob = scope.launch {
            client.state.collect { st ->
                if (st is ConnectionState.AuthRequired && _auth.value == AuthState.SignedIn) signOutLocal(st.reason.text())
            }
        }
        if (foreground) {
            client.start()
            network.start()
        }
        if (settings.agentsAll) sessionScope.launch { refreshAgents(client, api) }
    }

    /**
     * 0.10: the agents are the server's (`profiles.list`). Asked once the link is up; offline or an old server leaves the cached
     * list as it is. A changed list is kept and the session is opened again, since the hub holds one controller per agent.
     */
    private suspend fun refreshAgents(client: GatewayClient, api: GatewayApi) {
        client.state.first { it is ConnectionState.Connected }
        val fresh = try {
            api.serverProfiles()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            return
        }
        if (fresh.isEmpty()) return
        val encoded = ServerProfiles.encode(fresh)
        if (encoded == settings.agentsCache) return
        val before = Contacts.all.map { it.profile }
        settings.agentsCache = encoded
        installAgents(fresh)
        // Same agents, other names or descriptions: the screens follow the list by themselves. Other agents: a new hub.
        if (Contacts.all.map { it.profile } != before) _session.value?.let { openSession(it.baseUrl) }
    }

    /** The settings changed the assistant's name or the "all agents" switch: the list is built again, the session reopened if the agents differ. */
    fun agentsSettingsChanged() {
        val before = Contacts.all.map { it.profile }
        Contacts.install(AgentDirectory.contacts(ServerProfiles.decode(settings.agentsCache), settings.assistantName, settings.agentsAll))
        if (Contacts.all.map { it.profile } != before) _session.value?.let { openSession(it.baseUrl) }
    }

    private fun closeSession(s: AppSession) {
        talk.end(EndReason.SIGN_OUT) // a conversation belongs to the session it was started in
        watchJob?.cancel()
        turnJob?.cancel()
        turns.update(emptyList())
        s.client.stop()
        s.hub.reset()
        s.scope.cancel()
        network.stop()
    }

    /** Checks the saved cookies once at start; offline is fine (we stay signed in and retry on connect). */
    private suspend fun verifySession() {
        val s = _session.value ?: return
        try {
            if (!s.http.isSignedIn()) signOutLocal(Lang.s(R.string.container_session_expired))
        } catch (e: ServerUnreachableException) {
            // keep the session; the connection banner explains
        } catch (e: AuthException) {
            signOutLocal(Lang.s(R.string.container_session_expired))
        }
    }

    /** Returns what the login screen should show, or null on success. */
    suspend fun login(urlInput: String, user: String, password: String): LoginFailure? {
        val url = Settings.normalizeServerUrl(urlInput) ?: return LoginFailure(Lang.s(R.string.container_bad_server_address))
        // Another account or server than the one that wrote the queued messages: they must never go out under the new one.
        if (settings.username.isNotBlank() && (settings.username != user.trim() || settings.serverUrl != url)) clearOutbox()
        if (user.isBlank() || password.isEmpty()) return LoginFailure(Lang.s(R.string.container_enter_credentials))
        // Ask before the password is even handed to the HTTP layer: clear text only to private addresses, and over Tailscale only with the VPN.
        clearTextFailure(url)?.let { return it }
        cookieJar.clear()
        val http = GatewayHttp(url, okHttp)
        return try {
            http.login(user.trim(), password)
            // Another server: its agents are not the old server's.
            if (settings.serverUrl != url) settings.agentsCache = null
            settings.serverUrl = url
            settings.username = user.trim()
            openSession(url)
            _auth.value = AuthState.SignedIn
            if (pushWanted) pushStarter()
            wake.refresh()
            null
        } catch (e: AuthException) {
            LoginFailure(e.uiText(verbatim(Lang.s(R.string.container_login_failed))).text())
        } catch (e: ServerUnreachableException) {
            LoginFailure(e.uiText(verbatim(Lang.s(R.string.container_server_unreachable))).text(), vpnRequired = e.isVpnRequired())
        }
    }

    /** Why plain HTTP to [url] must not even be tried (null: fine, or HTTPS). */
    private fun clearTextFailure(url: String): LoginFailure? {
        val u = url.toHttpUrlOrNull() ?: return null
        if (u.isHttps) return null
        if (!HostAddress.clearTextAllowed(u.host)) return LoginFailure(CleartextRefusedException.TEXT.text(), cleartextRefused = true)
        if (HostAddress.vpnRequiredForClearText(u.host) && !vpn.isActive()) return LoginFailure(VpnRequiredException.TEXT.text(), vpnRequired = true)
        return null
    }

    /**
     * The setup screen's "Test connection": reaches the server without signing the app in (own cookie jar, ended again). A password
     * is optional: without one only "is this Hermes" is answered. The password is not kept anywhere.
     */
    suspend fun testConnection(urlInput: String, user: String, password: String): ServerCheck {
        val url = Settings.normalizeServerUrl(urlInput) ?: return ServerCheck.Failed(verbatim(Lang.s(R.string.container_bad_server_address)))
        clearTextFailure(url)?.let { f ->
            return ServerCheck.Unreachable(verbatim(f.message), vpnRequired = f.vpnRequired, cleartextRefused = f.cleartextRefused)
        }
        val client = okHttp.newBuilder().cookieJar(InMemoryCookieJar()).build()
        return GatewayHttp(url, client).checkServer(user.trim(), password)
    }

    fun logout() {
        val s = _session.value
        scope.launch {
            runCatching { s?.http?.logout() }
            signOutLocal(null)
            clearPush()
            clearOutbox()
        }
    }

    /** Explicit sign-out: the queued messages and their files go with it (an expired session keeps them for the same account). */
    private fun clearOutbox() {
        outbox.clear()
        runCatching { scheduler.clearAll() } // the planned messages are the old account's as well; the alarm goes with them
        scope.launch(Dispatchers.IO) { runCatching { outboxFiles.deleteAll() } }
        scope.launch(Dispatchers.IO) { runCatching { seenSessions.clearAll() } } // the remembered conversation titles are the old account's too
    }

    /** The offline queue sent [n] messages; a notice only when nobody was looking at the app. Scheduled ones have their own notice. */
    private fun queueSent(n: Int) {
        val plain = n - scheduledSentInPass.getAndSet(0)
        if (!foreground && plain > 0) runCatching { notifier.queueSent(plain) }
    }

    /**
     * A queued message went out. One that came from the schedule is recorded ("Zuletzt gesendet"), marked late when it was more than
     * [SchedulePolicy.LATE_AFTER_MS] after its time, and said: as a line in the open app, as a notification when nobody is looking.
     */
    private fun queuedDelivered(m: QueuedMessage) {
        val due = m.scheduledForMs ?: return
        val now = System.currentTimeMillis()
        val late = SchedulePolicy.isLate(due, now)
        scheduledSentInPass.incrementAndGet()
        scheduled.recordSent(ScheduledOutcome(m.id, m.profile, m.sessionId, m.text.take(80), due, now, late))
        if (foreground) _scheduledNotices.tryEmit(ScheduleText.sentNote(due, now, late).text())
        else runCatching { notifier.scheduledSent(m.profile, due, now, late) }
    }

    // ---- scheduled messages: what an alarm, the safety net, a reboot or the app start does ----

    /**
     * Moves what is due into the queue, points the alarm at the next message, and delivers what came due: the receiver of the alarm
     * waits [waitMs] for the connection here, then hands over to the delivery worker. True when nothing is left to deliver.
     */
    suspend fun scheduleTick(waitMs: Long, deliver: Boolean = true): Boolean {
        withTimeoutOrNull(LOAD_WAIT_MS) { scheduled.loaded.first { it } }
        if (!scheduled.loaded.value) return false
        val moved = scheduler.fireDue()
        if (moved.isNotEmpty() || scheduled.items.value.isNotEmpty()) scheduler.rearm()
        // The app start and "app comes to the front" only move: the open app's own queue sends by itself as soon as it is connected.
        if (!deliver) return true
        withContext(Dispatchers.IO) { outbox.awaitLoaded(LOAD_WAIT_MS) }
        if (!scheduler.hasUndelivered()) return true
        val done = deliverScheduled(waitMs)
        if (!done) scheduleBackend.requestDelivery()
        return done
    }

    /**
     * Gets the scheduled messages that are in the queue to the gateway: holds the connection, waits up to [waitMs] for it, hands the queue
     * over. False while something is still on its way (the caller tries again later); true when nothing is left that could go out now.
     * What cannot go out at all (not signed in, refused by the server) is said as a notification: nothing is lost silently.
     */
    suspend fun deliverScheduled(waitMs: Long): Boolean {
        withContext(Dispatchers.IO) { outbox.awaitLoaded(LOAD_WAIT_MS) }
        if (!scheduler.hasUndelivered()) return true
        val s = _session.value
        if (_auth.value is AuthState.Checking) return false // not decided yet: the caller tries again
        if (s == null || _auth.value != AuthState.SignedIn) {
            reportStuck(signedIn = false)
            return true // only a new sign-in helps; the messages wait in the queue and go out then
        }
        gatewayHold.hold()
        try {
            withTimeoutOrNull(waitMs) {
                s.client.state.first { it is ConnectionState.Connected }
                s.hub.controllers.values.forEach { it.kickOutbox() }
                outbox.items.first { !scheduler.hasUndelivered() }
            }
        } finally {
            gatewayHold.release()
        }
        return if (scheduler.hasUndelivered()) false else reportStuck()
    }

    /** Messages of the schedule that the server refused (they keep their error text in the queue): said once as a notification. Always true: nothing more to do. */
    private fun reportStuck(signedIn: Boolean = true): Boolean {
        outbox.items.value.filter { it.scheduledForMs != null && (it.error != null || !signedIn) }.forEach { m ->
            val why = if (!signedIn) Lang.s(R.string.container_sched_not_signed_in) else (m.error ?: Lang.s(R.string.container_send_failed))
            runCatching { notifier.scheduledStuck(m.profile, m.id, Lang.s(R.string.container_sched_waits, why)) }
        }
        return true
    }

    /**
     * Explicit sign-out only (an expired session keeps the inbox, the same account signs in again): stop the stream and
     * the service, drop the inbox, the cursor and every notification already posted. Back on the login screen no
     * further message shows up.
     */
    private fun clearPush() {
        runCatching { push.stop() }
        runCatching { pushStopper() }
        runCatching { androidx.core.app.NotificationManagerCompat.from(app).cancelAll() }
        inbox.clear()
        runCatching { actions.clear() }
        runCatching { car.log.clearAll() }
        scope.launch(Dispatchers.IO) { runCatching { pushState.reset() } }
    }

    private fun signOutLocal(message: String?) {
        _session.value?.let { closeSession(it) }
        _session.value = null
        cookieJar.clear()
        clearCaches()
        wakeTester.stop()
        heute.clear() // calendar and tasks are not for the login screen, nor for the next account
        _auth.value = AuthState.SignedOut(message)
        wake.refresh() // nobody signed in: "Hey Kiro" goes quiet and the microphone service ends
    }

    /** Downloaded media, staged outgoing files and camera shots: nothing of the old account stays behind. */
    private fun clearCaches() {
        media.clear()
        attachments.clearAll()
        java.io.File(app.cacheDir, "camera").deleteRecursively()
    }

    fun onForeground() {
        foreground = true
        _session.value?.hub?.bell?.let { it.setForeground(true); it.refresh() } // the bell „Heute erledigt“ loads the lists again
        runCatching { actions.sweepExpired() }
        runCatching { car.markAllRead() } // the user sees the chat now: what was announced is read
        scope.launch { runCatching { scheduleTick(waitMs = 0, deliver = false) } } // a message that came due while the app was away goes into the queue
        talk.setBackground(false)
        // The microphone service may only be started while the app is visible: this is the moment (also after a reboot).
        runCatching { wake.refresh() }
        turns.setForeground(true)
        if (pushWanted) pushStarter()
        stopJob?.cancel()
        lock.onForegrounded()
        if (_auth.value == AuthState.SignedIn) {
            updates.checkOnOpen() // at most every 6 h, quiet when the server does not answer
            heute.refresh()
        }
        _session.value?.let {
            it.client.start()
            it.client.nudge()
            network.start()
        }
    }

    fun onBackground() {
        foreground = false
        _session.value?.hub?.bell?.setForeground(false)
        runCatching { actions.onBackgrounded() }
        lock.onBackgrounded()
        wakeTester.stop() // the test listens only while the screen is on
        runCatching { wake.refresh() } // an open keyboard no longer holds the keyword listener back once the app is gone
        turns.setForeground(false)
        talk.setBackground(true)
        stopJob?.cancel()
        // Short app switches keep the socket; after a while a phone would kill it anyway, so close cleanly.
        // Not while a turn is being watched for "Kiro ist fertig" or a conversation is running: then the socket stays.
        stopJob = scope.launch {
            delay(45_000)
            if (!foreground && !turns.holding.value && gatewayHolds == 0) stopGateway()
        }
    }

    /** How long a reply from a notification waits for the connection (tests shorten it). */
    var replyConnectMs: Long = REPLY_CONNECT_MS

    /**
     * The reply typed or spoken into a notification (Android Auto, 0.9.3), no screen involved. It goes into the session the notification
     * belongs to ([sessionId]; the chat of that contact is switched to it if another one is open), as a spoken turn, so the answer is
     * short and sayable. The turn is watched like one that was running when the app left, so Kiro's answer comes back as the next
     * message of the same notification. Whatever goes wrong is said as a message in that conversation, never dropped silently.
     */
    suspend fun replyFromNotification(profile: String, sessionId: String?, text: String): Boolean {
        val clean = text.trim()
        if (clean.isEmpty()) return false
        val s = _session.value
        if (s == null || _auth.value != AuthState.SignedIn) {
            car.failed(profile, sessionId, Lang.s(R.string.container_car_not_signed_in))
            return false
        }
        // Same rule as the spoken conversation: a locked phone or app lock sends nothing that sounds like a restart of the server.
        if ((DeviceState.locked(app) || lock.needsUnlock()) && SpokenRestart.matches(clean)) {
            car.failed(profile, sessionId, Lang.s(R.string.container_car_locked))
            return false
        }
        // Shows what was said at once and ends the spinner of the reply field. With the app in front the chat shows it all live,
        // and an old notification must not linger: then it just goes away.
        if (foreground) car.markRead(profile) else car.userSaid(profile, sessionId, clean)
        if (pushWanted) runCatching { pushStarter() } // keeps the process alive until the answer is there
        gatewayHold.hold()
        try {
            val connected = withTimeoutOrNull(replyConnectMs) { s.client.state.first { it is ConnectionState.Connected } } != null
            if (!connected) {
                car.failed(profile, sessionId, Lang.s(R.string.container_car_no_connection))
                return false
            }
            val chat = s.hub.controller(profile)
            if (sessionId != null && chat.sessionId != sessionId) chat.open(sessionId)
            turns.watch(profile) // before the send: the old reply is the baseline the new one is compared with
            val sent = chat.send(clean, emptyList(), VoiceTurn())
            if (!sent) {
                turns.unwatch(profile)
                car.failed(profile, sessionId, Lang.s(R.string.container_car_not_delivered))
            } else if (!foreground && !settings.pushEnabled) {
                // Without the push service nothing keeps the app alive or watches the turn: Kiro answers, but the car will not hear it.
                car.notice(profile, sessionId, Lang.s(R.string.container_car_push_off))
            }
            return sent
        } finally {
            gatewayHold.release()
        }
    }

    private fun scheduleGatewayRelease() {
        stopJob?.cancel()
        stopJob = scope.launch {
            delay(HOLD_RELEASE_MS)
            if (!foreground && !turns.holding.value && gatewayHolds == 0) stopGateway()
        }
    }

    private fun stopGateway() {
        _session.value?.client?.stop()
        network.stop()
    }

    private fun snapshotOf(profile: String, s: ChatScreenState): TurnSnapshot {
        val running = s.chat.running
        val prompts = s.chat.items.filterIsInstance<ChatItem.Prompt>().filter { it.state == PromptState.OPEN }.map { it.id }.toSet()
        val reply = if (running) null else s.chat.items.lastOrNull { it is ChatItem.Assistant && it.text.isNotBlank() }?.let { (it as ChatItem.Assistant).text }
        return TurnSnapshot(profile, running, prompts, reply, s.sessionId)
    }

    private companion object {
        /** How long the schedule waits for the stored lists to be read (the disk is fast; a start by the alarm is faster). */
        const val LOAD_WAIT_MS = 8_000L

        /** After a watched turn is over, how long the socket stays so the last events are in. */
        const val HOLD_RELEASE_MS = 5_000L

        /** How long a reply from a notification waits for the connection before it says that it did not work. */
        const val REPLY_CONNECT_MS = 15_000L
    }
}

package app.kiro

import app.kiro.i18n.text
import app.kiro.i18n.Lang
import android.app.Application
import app.kiro.actions.ActionEngine
import app.kiro.actions.ActionHub
import app.kiro.actions.AndroidActionNotifier
import app.kiro.actions.AndroidPhone
import app.kiro.attach.AttachmentReader
import app.kiro.car.CarConversation
import app.kiro.data.KeystoreSecureBox
import app.kiro.data.ServerIds
import app.kiro.data.ServerInfo
import app.kiro.data.SecureBox
import app.kiro.data.Settings
import app.kiro.lock.AppLock
import app.kiro.media.MediaCache
import app.kiro.net.NetworkWatcher
import app.kiro.net.SystemVpnState
import app.kiro.net.addNetworkGuards
import app.kiro.net.VpnState
import app.kiro.protocol.uiText
import app.kiro.protocol.verbatim
import app.kiro.protocol.Outbox
import app.kiro.protocol.HttpServerAdmin
import app.kiro.protocol.HttpProviderOAuth
import app.kiro.protocol.ProviderSignIn
import app.kiro.protocol.QueuedMessage
import app.kiro.protocol.ScheduleText
import app.kiro.protocol.SchedulePolicy
import app.kiro.protocol.ScheduledOutcome
import app.kiro.protocol.ScheduledStore
import app.kiro.schedule.AndroidScheduleBackend
import app.kiro.schedule.MessageScheduler
import app.kiro.schedule.ScheduleBackend
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.withContext
import app.kiro.voice.TalkIntent
import app.kiro.widget.KiroWidget
import app.kiro.push.AndroidNotifier
import app.kiro.push.NotificationFactory
import app.kiro.push.NtfyEndpoint
import app.kiro.push.PushHub
import app.kiro.push.PushChannels
import app.kiro.push.PushController
import app.kiro.push.PushNotifier
import app.kiro.push.PushService
import app.kiro.push.ServerNotifications
import app.kiro.push.toTurnSnapshot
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
import app.kiro.update.AndroidQuietDownloadNetwork
import app.kiro.update.GitHubReleases
import app.kiro.update.AndroidQuietInstaller
import app.kiro.update.QuietInstallJob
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
import app.kiro.protocol.ConnectionState
import app.kiro.media.AgentAvatars
import app.kiro.protocol.HermesUpdateHint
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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
    /** 0.11: the server this session belongs to (see [app.kiro.data.ServerIds]). */
    val serverId: String,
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
    /** 0.13.1: the top bar's "Hermes update available" icon of this server (last check, cached per server for 6 h). */
    val updateHint: HermesUpdateHint,
    val providerSignIn: ProviderSignIn,
) {
    val avatars = AgentAvatars(scope, client)
}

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
        Contacts.install(AgentDirectory.contacts(server, AgentDirectory.defaultAgentName(server).ifBlank { settings.assistantName }, settings.agentsAll))

    init {
        installAgents()
    }
    private val secureBox = box

    // ---- 0.11: several servers. Everything that belongs to one server lives in its own [ServerData]; the members below that look like
    // 0.10's single ones (cookieJar, inbox, outbox, ...) are those of the ACTIVE server. ----
    private val serverData = HashMap<String, ServerData>()

    /** Ids of servers whose first sign-in is under way: they are not on the list yet, but their data may be opened. */
    private val reserved = HashSet<String>()

    /** The id is a server of this phone (on the list, or being added right now). Late intents and callbacks of a removed server are not. */
    @Synchronized
    private fun known(id: String): Boolean = id in reserved || id in settings.serverIds()

    /**
     * What the phone stores for one server (opened on first use; the first server's files are those of 0.10). An id that is not a server
     * (removed, or never there) gets a detached object that is never remembered: nothing is created for it, so a late callback cannot bring
     * the data of a removed server back. Callers that would write for such an id ask [known] first.
     */
    @Synchronized
    fun dataOf(id: String): ServerData {
        serverData[id]?.let { return it }
        val d = ServerData(id, app, secureBox, baseHttp)
        // Remembered: servers of the list and the one being added; and, while no server is set up, the slot the setup screen stands on.
        if (known(id) || (id == activeId && settings.serverIds().isEmpty())) serverData[id] = d
        return d
    }

    /** The id of the active server: the one whose agents, conversations and bell are on screen. */
    val activeId: String get() = settings.activeId
    private val activeData: ServerData get() = dataOf(activeId)
    val cookieJar: app.kiro.data.PersistentCookieJar get() = activeData.cookieJar

    /** The HTTP client of the active server (its own cookie jar; the pool and the guards are shared by all). */
    val okHttp: OkHttpClient get() = activeData.okHttp

    private val _servers = MutableStateFlow<List<ServerInfo>>(emptyList())

    /** The servers as the servers screen and the quick switch show them. */
    val servers: StateFlow<List<ServerInfo>> = _servers.asStateFlow()

    private val _activeServer = MutableStateFlow(settings.activeId)

    /** The id of the active server as a flow (the screens follow a switch). */
    val activeServer: StateFlow<String> = _activeServer.asStateFlow()

    private fun refreshServers() {
        _servers.value = settings.serverIds().map { settings.serverInfo(it, signedIn = isSignedIn(it)) }
        _activeServer.value = settings.activeId
    }

    /** The server has a login (for the active one: the session state, for the others: a valid cookie). */
    private fun isSignedIn(id: String): Boolean =
        if (id == activeId) _auth.value == AuthState.SignedIn else dataOf(id).cookieJar.hasSession() && settings.server(id).serverUrl.isNotBlank()

    private val baseHttp: OkHttpClient = OkHttpClient.Builder()
        // Before any socket: no clear text to a public address, and none over Tailscale without the VPN
        // (see CleartextGuardInterceptor, VpnGuardInterceptor). The cookie jar is added per server ([ServerData.okHttp]).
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

    /** An update ended the app: Android opens the microphone for "Hey Kiro" only from the screen, so the user has to come back once (0.16). */
    fun onUpdated() {
        if (wakeNeedsReopen() && !foreground) heyKiroNotifier.reopen()
    }

    private fun wakeNeedsReopen() = settings.wakeEnabled && _auth.value == AuthState.SignedIn && micAllowed()

    fun updateNeedsWakeWarning() = wakeNeedsReopen() && !heyKiroNotifier.canReopen()

    fun wakeServiceResumed() {
        if (!wakeNeedsReopen() || serviceProxy.foreground) heyKiroNotifier.clearReopen()
    }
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
    private val dist = DistHttp(baseHttp.forDist())

    /** The own update source (0.11): only the server with "Updates from this server" on; otherwise GitHub alone. */
    private fun distBase() = DistEndpoint.base(settings.updatesServerUrl)

    /** The "Heute" card comes from the same static side (port 8766): only while that server is the active one. */
    private fun heuteBase() = if (settings.updatesServerId == activeId) DistEndpoint.base(settings.serverUrl) else null

    // The owner's own server first (port 8766, only when it answers); otherwise the GitHub release of the app (0.10).
    private val gitHub = GitHubReleases()
    private val gitHubHttp = DistHttp(baseHttp.forGitHub())
    val updates = UpdateManager(
        scope = scope, http = { dist }, base = ::distBase, prefs = settings,
        inspector = AndroidApkInspector(app), installer = AndroidApkInstaller(app),
        dir = java.io.File(app.cacheDir, "update"), visible = { foreground },
        github = gitHub, githubHttp = { gitHubHttp },
        quiet = AndroidQuietInstaller(app),
        quietNetwork = { AndroidQuietDownloadNetwork.current(app) },
        onQuietReady = { if (!foreground) QuietInstallJob.plan(app) }, // on screen: leaving the app plans it
        sourceVersion = { "${settings.updatesSourceRevision}:${settings.updatesServerId.orEmpty()}" },
        manualAllowed = { foreground && canUpdateFromScreen() },
        wakeNoticeSafe = { !updateNeedsWakeWarning() },
    )

    private fun canUpdateFromScreen() = when (_auth.value) {
        AuthState.Checking -> false
        is AuthState.SignedOut -> true
        AuthState.SignedIn -> !lock.needsUnlock()
    }

    fun setAutoAppUpdates(on: Boolean) {
        settings.autoInstall = on
        updates.autoInstallChanged()
        if (!on) QuietInstallJob.cancel(app)
    }

    val onScreen: Boolean get() = foreground

    /** Ending the app now would interrupt something: it is on screen, a conversation runs, or an answer is being waited for (0.16). */
    fun inUse(): Boolean = foreground || talk.active || turns.holding.value || gatewayHolds > 0
    val heute = HeuteRepository(
        scope = scope, http = { dist }, base = ::heuteBase,
        storage = EncryptedHeuteStorage(java.io.File(app.filesDir, "heute.bin"), box),
    )

    private val _auth = MutableStateFlow<AuthState>(AuthState.Checking)
    val auth: StateFlow<AuthState> = _auth.asStateFlow()

    private val _session = MutableStateFlow<AppSession?>(null)
    val session: StateFlow<AppSession?> = _session.asStateFlow()

    val media = MediaCache(app) { _session.value?.http }

    // ---- push (0.3): ntfy stream, inbox, "Kiro ist fertig". 0.11: one stream and one inbox per server ----
    val pushState get() = activeData.pushState
    val inbox get() = activeData.inbox

    /** Kiro's replies as conversation notifications (0.9.3): what Android Auto reads aloud and lets the user answer by voice. */
    val car = CarConversation(app)
    val notifier: PushNotifier = AndroidNotifier(app, car)

    // ---- phone actions (0.4): the `kiro-act` topic of the same stream. 0.11: an engine, a ledger and a switch per server ----

    /** The app is on screen and not behind its own fingerprint lock: then Kiro's actions may run in front of the user. */
    val visibleToUser: Boolean get() = foreground && !lock.locked.value
    val actions = ActionHub(
        scope = scope,
        create = { id ->
            ActionEngine(
                enabled = { settings.server(id).actionsEnabled }, direct = { settings.actionsDirect },
                ledger = dataOf(id).ledger,
                inbox = dataOf(id).inbox, notifier = AndroidActionNotifier(app, id), phone = AndroidPhone(app), visible = { visibleToUser },
                // A locked phone approves nothing: the buttons of a notification want the unlock anyway, this is the second lock.
                // The app's own fingerprint lock counts the same (also after its grace time in the background).
                locked = { DeviceState.locked(app) || lock.needsUnlock() },
                // A server without the permission is not heard at all (0.11): no entry, no notification, only a line in the local log.
                dropWhenDisabled = true,
                onDropped = { android.util.Log.i("Kiro", "phone action from server $id dropped: phone actions are off for it") },
            )
        },
        activeId = ::activeId,
        exists = { id -> id in settings.serverIds() },
    )

    // ---- offline queue (0.5): written messages wait here while there is no connection ----
    val outbox get() = activeData.outbox
    val outboxFiles get() = activeData.outboxFiles

    // ---- scheduled messages (0.9.4): "Senden planen" on the send button; due ones move into the queue above ----
    val scheduled get() = activeData.scheduled

    /** The alarm and the WorkManager jobs; tests swap in a recorder. */
    var scheduleBackend: ScheduleBackend = AndroidScheduleBackend(app)

    private val schedulers = HashMap<String, MessageScheduler>()
    private val armTimes = HashMap<String, Long?>()

    /** There is ONE alarm: it points at the soonest message of any server. Each server's scheduler arms through this. */
    private inner class ServerAlarm(private val id: String) : ScheduleBackend {
        override fun canScheduleExact() = scheduleBackend.canScheduleExact()
        override fun arm(atMs: Long?) {
            val soonest = synchronized(armTimes) { armTimes[id] = atMs; armTimes.values.filterNotNull().minOrNull() }
            scheduleBackend.arm(soonest)
        }
        override fun requestDelivery() = scheduleBackend.requestDelivery()
    }

    /** The scheduler of one server (its own list and queue; the messages of a server never move into another's queue). */
    @Synchronized
    fun schedulerOf(id: String): MessageScheduler = schedulers[id] ?: dataOf(id).let { d ->
        MessageScheduler(d.scheduled, d.outbox, d.outboxFiles, backend = { ServerAlarm(id) }).also { if (known(id)) schedulers[id] = it }
    }

    val scheduler: MessageScheduler get() = schedulerOf(activeId)

    /** One line per scheduled message that went out while the app was open ("Geplante Nachricht gesendet" / "… verspätet gesendet"). */
    private val _scheduledNotices = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val scheduledNotices: SharedFlow<String> = _scheduledNotices.asSharedFlow()
    private var scheduledSentInPass = java.util.concurrent.atomic.AtomicInteger(0)

    private val pushScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** The ntfy streams, one per server with push on that is signed in (identical streams are opened once). */
    val push = PushHub(
        scope = pushScope,
        ids = { settings.serverIds() },
        wanted = { id -> settings.server(id).pushEnabled && isSignedIn(id) },
        streamKey = { id -> streamKeyOf(id) },
        build = { id ->
            val d = dataOf(id)
            PushController(app, settings.server(id), d.pushState, d.inbox, notifier, vpn, pushScope, actions = { m -> actions.handle(m, id) })
        },
        activeId = ::activeId,
    )

    /** What a server's stream would read; two servers with the same value share one stream. Null: nothing to read. */
    private fun streamKeyOf(id: String): String? {
        val s = settings.server(id)
        return NtfyEndpoint.streamUrl(s.serverUrl, s.ntfyUrl, s.pushPort, PushController.topicsOf(s))?.toString()
    }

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
    val pushWanted: Boolean get() = settings.serverIds().any { settings.server(it).pushEnabled && isSignedIn(it) }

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
        NotificationFactory.activeServer = { activeId }
        // The stored lists of every server are read off the main thread; what arrives before that stays (see Inbox.load).
        for (id in settings.serverIds()) loadServer(id)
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
        // No server stored (a fresh install): the setup screen.
        if (cookieJar.hasSession() && settings.serverUrl.isNotBlank()) {
            _auth.value = AuthState.SignedIn
            openSession(settings.serverUrl)
            scope.launch { verifySession() }
        } else {
            _auth.value = AuthState.SignedOut()
        }
        refreshServers()
    }

    private var widgetJob: Job? = null

    /** The widget shows the unread messages of the active server's inbox. */
    private fun followWidget() {
        widgetJob?.cancel()
        widgetJob = scope.launch(Dispatchers.IO) { activeData.inbox.unread.collect { n -> KiroWidget.refresh(app, n) } }
    }

    private fun loadServer(id: String) {
        dataOf(id).load(
            scope,
            // The widget follows the inbox once it is loaded, so the start-up 0 never replaces the real count on the home screen.
            afterInbox = { if (id == activeId) followWidget() },
            // Scheduled messages: read, then look at once whether one came due while the app was not running (a lost alarm, a reboot).
            afterScheduled = { withContext(Dispatchers.Main) { runCatching { scheduleTick(waitMs = 0, deliver = false) } } },
        )
    }

    private fun openSession(url: String) {
        _session.value?.let { closeSession(it) }
        installAgents()
        val id = activeId
        val d = dataOf(id)
        val http = GatewayHttp(url, d.okHttp)
        // Own scope per sign-in, so signing out cancels every collector that belongs to it.
        val sessionScope = CoroutineScope(SupervisorJob(scope.coroutineContext[Job]) + Dispatchers.Main.immediate)
        val client = GatewayClient({ WsLink.open(http) }, sessionScope)
        val api = GatewayApi(client, BuildConfig.VERSION_NAME)
        val hub = ChatHub(
            api, client.events, client.state, sessionScope, settings.server(id),
            outbox = d.outbox, outboxFiles = d.outboxFiles, restoreFile = d.outboxFiles::restore, onQueueSent = ::queueSent,
            scheduled = d.scheduled, onDelivered = { m -> queuedDelivered(id, m) }, seen = d.seenSessions, draftBook = d.drafts,
            // 0.13: the quick picker's state and "Offer in chat" are this server's; the recommendation is read from this server only.
            quickStore = settings.server(id), recommend = HttpServerAdmin(http)::recommendedDefault,
        )
        val restart = RestartTracker(sessionScope, client.state, ServerRestarter { http.restartGateway() })
        val updateRoutes = HttpHermesUpdate(http)
        val update = HermesUpdateTracker(sessionScope, updateRoutes)
        // 0.13.1: the icon asks this server's (non-forced) update check once connected, at most every 6 h, and again after a run.
        val updateHint = HermesUpdateHint(sessionScope, updateRoutes, settings.server(id))
        updateHint.follow(update.state)
        sessionScope.launch {
            client.state.map { it is ConnectionState.Connected }.distinctUntilChanged().collect { if (it) updateHint.refresh() }
        }
        val oauthHttp = GatewayHttp(http.baseUrl, d.okHttp.newBuilder().cookieJar(d.cookieJar.forCurrentLogin()).build())
        val providerSignIn = ProviderSignIn(
            scope, HttpProviderOAuth(oauthHttp), android.os.SystemClock::elapsedRealtime,
            canWrite = { _session.value?.client === client && _auth.value == AuthState.SignedIn && !lock.needsUnlock() },
        ) { profile ->
            sessionScope.launch { hub.controllers[profile]?.refreshCatalogAfterProviderSignIn() }
        }
        val s = AppSession(id, url, http, client, api, hub, sessionScope, restart, update, updateHint, providerSignIn)
        _session.value = s
        hub.bell.setForeground(foreground)
        hub.start()
        turnJob?.cancel()
        turnJob = sessionScope.launch {
            val flows = hub.controllers.map { (profile, c) -> c.state.map { it.toTurnSnapshot(profile) }.distinctUntilChanged() }
            combine(flows) { it.toList() }.collect { turns.update(it) }
        }
        // A refresh token that expired or was revoked ends in AuthRequired: go back to the login screen.
        watchJob?.cancel()
        watchJob = scope.launch {
            client.state.collect { st ->
                // Only the session on screen may end the sign-in (a session of a server that was left says nothing about the active one).
                if (st is ConnectionState.AuthRequired && _auth.value == AuthState.SignedIn && _session.value === s) signOutLocal(st.reason.text())
            }
        }
        if (foreground) {
            client.start()
            network.start()
        }
        sessionScope.launch { refreshAgents(client, api) }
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
        val s = _session.value?.takeIf { it.client === client } ?: return // never use the roster of a connection that was left
        s.avatars.updateRoster(fresh)
        if (!settings.agentsAll) return // legacy roster keeps its existing names and membership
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
        val cached = ServerProfiles.decode(settings.agentsCache)
        Contacts.install(AgentDirectory.contacts(cached, AgentDirectory.defaultAgentName(cached).ifBlank { settings.assistantName }, settings.agentsAll))
        if (Contacts.all.map { it.profile } != before) _session.value?.let { openSession(it.baseUrl) }
    }

    private fun closeSession(s: AppSession) {
        s.providerSignIn.close()
        s.avatars.close()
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
            if (!s.http.isSignedIn()) expireSession(s)
        } catch (e: ServerUnreachableException) {
            // keep the session; the connection banner explains
        } catch (e: AuthException) {
            expireSession(s)
        }
    }

    /**
     * The check of [s] found the login expired. This runs after a network call, and the owner may have switched servers meanwhile:
     * then [s] belongs to a server that is no longer on screen, and the active server must not be signed out because of it.
     * (The old server is checked again when it is entered.)
     */
    private fun expireSession(s: AppSession) {
        if (_session.value?.serverId != s.serverId || activeId != s.serverId) return
        signOutLocal(Lang.s(R.string.container_session_expired))
    }

    /**
     * Returns what the login screen should show, or null on success. A server on the list keeps its address and user: the sign-in of a
     * signed-out server only takes the password, and another address or user is refused (0.11: that is a different server, which comes
     * through "Add server" with its own settings, so it cannot inherit the phone actions, update source or push topics of this one).
     * With no server on the list this is the first setup: a new server with a new id.
     */
    suspend fun login(urlInput: String, user: String, password: String): LoginFailure? {
        val url = Settings.normalizeServerUrl(urlInput) ?: return LoginFailure(Lang.s(R.string.container_bad_server_address))
        if (user.isBlank() || password.isEmpty()) return LoginFailure(Lang.s(R.string.container_enter_credentials))
        val id = activeId
        if (id !in settings.serverIds()) return addServer(urlInput, user, password) // the first setup (or the one after the last was removed)
        val stored = settings.server(id)
        if (stored.serverUrl != url || stored.username != user.trim()) return LoginFailure(Lang.s(R.string.login_identity_locked))
        // Ask before the password is even handed to the HTTP layer: clear text only to private addresses, and over Tailscale only with the VPN.
        clearTextFailure(url)?.let { return it }
        val d = dataOf(id)
        d.cookieJar.clear()
        val http = GatewayHttp(url, d.okHttp)
        return try {
            http.login(user.trim(), password)
            // The answer came after a network call: the owner may have switched or removed the server meanwhile. Then this sign-in is only
            // kept for its own server (its cookies are in its own jar) and the screen is left alone.
            if (id != activeId || id !in settings.serverIds()) {
                if (id !in settings.serverIds()) d.cookieJar.clear()
                refreshServers()
                return null
            }
            openSession(url)
            _auth.value = AuthState.SignedIn
            refreshServers()
            if (d.inbox.items.value.isEmpty()) loadServer(id)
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
        val id = activeId
        val cancelSignIn = s?.providerSignIn?.close()
        scope.launch {
            withTimeoutOrNull(4_000) { cancelSignIn?.join() }
            runCatching { s?.http?.logout() }
            // After the network call: if the owner switched servers meanwhile, the one on screen stays signed in; only [id] is signed out.
            if (activeId == id) {
                signOutLocal(null)
                clearPush(id)
                clearOutbox(id)
            } else {
                signOutInactive(id)
            }
        }
    }

    /** Explicit sign-out: the queued messages and their files go with it (an expired session keeps them for the same account). */
    private fun clearOutbox(id: String = activeId) {
        val d = dataOf(id)
        d.outbox.clear()
        runCatching { schedulerOf(id).clearAll() } // the planned messages are the old account's as well; the alarm goes with them
        scope.launch(Dispatchers.IO) { runCatching { d.drafts.clear() } } // and what was half written
        scope.launch(Dispatchers.IO) { runCatching { d.outboxFiles.deleteAll() } }
        scope.launch(Dispatchers.IO) { runCatching { d.seenSessions.clearAll() } } // the remembered conversation titles are the old account's too
    }

    // ---- 0.11: the servers screen ----

    /** The server's own name; blank = the host name again. */
    fun renameServer(id: String, label: String) {
        if (id !in settings.serverIds()) return
        val s = settings.server(id)
        if (label.isBlank()) { app.getSharedPreferences("kiro_settings", android.content.Context.MODE_PRIVATE).edit().remove(ServerIds.key("server_label", id)).apply() }
        else s.label = label
        refreshServers()
    }

    /** "Phone actions allowed" of one server. */
    fun setPhoneActions(id: String, on: Boolean) {
        if (id !in settings.serverIds()) return
        settings.server(id).actionsEnabled = on
        if (!on) {
            // What this server already asked for must not stay runnable: its questions and its action notifications are taken back.
            runCatching { actions.withdraw(id) }
            runCatching { ServerNotifications.cancelOf(app, id, onlyActions = true) }
        }
        refreshServers()
    }

    /** "Updates from this server": the own update source of the home server; at most one server has it. */
    fun setUpdatesFrom(id: String, on: Boolean) {
        if (id !in settings.serverIds()) return
        settings.setUpdatesFrom(id, on)
        updates.sourceChanged()
        refreshServers()
        heute.clear()
        if (_auth.value == AuthState.SignedIn) heute.refresh()
    }

    /** How many messages would be lost by removing the server: the planned and the unsent ones. */
    fun waitingFor(id: String): Int = dataOf(id).waitingCount()

    /**
     * Makes [id] the active server: the connection to the old one is closed, the new one is opened, and the screens show the new one's
     * agents and its last conversation. Nothing is signed out; both keep their data. False when there is no such server.
     */
    fun switchServer(id: String): Boolean {
        if (id == activeId || id !in settings.serverIds()) return false
        leaveActive()
        settings.setActive(id)
        enterActive()
        return true
    }

    /** The active server is left (not signed out): its connection and everything that belongs to the open session go. */
    private fun leaveActive() {
        _session.value?.let { closeSession(it) }
        _session.value = null
        clearCaches()
        wakeTester.stop()
        heute.clear()
        runCatching { car.markAllRead() } // announcements of the old server's chats must not be answered into the new one
    }

    /** The (new) active server is entered: its agents, its login (or the sign-in screen), its connection. */
    private fun enterActive() {
        installAgents()
        if (cookieJar.hasSession() && settings.serverUrl.isNotBlank()) {
            _auth.value = AuthState.SignedIn
            openSession(settings.serverUrl)
            scope.launch { verifySession() }
            heute.refresh()
        } else {
            _auth.value = AuthState.SignedOut()
        }
        refreshServers()
        followWidget()
        runCatching { push.activeChanged() }
        runCatching { wake.refresh() }
        if (pushWanted) runCatching { pushStarter() }
    }

    /**
     * Sets up another server and makes it the active one. Null on success; the login failure otherwise (and nothing is stored). The
     * new server starts with "Phone actions allowed" off and without the own update source.
     */
    suspend fun addServer(urlInput: String, user: String, password: String): LoginFailure? {
        if (settings.serverIds().size >= ServerIds.MAX) return LoginFailure(Lang.s(R.string.servers_limit_reached))
        val url = Settings.normalizeServerUrl(urlInput) ?: return LoginFailure(Lang.s(R.string.container_bad_server_address))
        if (user.isBlank() || password.isEmpty()) return LoginFailure(Lang.s(R.string.container_enter_credentials))
        if (settings.serverIds().any { settings.server(it).serverUrl == url && settings.server(it).username == user.trim() }) {
            return LoginFailure(Lang.s(R.string.servers_already_added))
        }
        clearTextFailure(url)?.let { return it }
        val id = settings.nextServerId() // a number never used before (see Settings.nextServerId)
        synchronized(this) { reserved += id }
        val d = dataOf(id)
        d.cookieJar.clear()
        var added = false
        return try {
            GatewayHttp(url, d.okHttp).login(user.trim(), password)
            leaveActive()
            settings.addServer(id, url, user.trim())
            added = true
            settings.setActive(id)
            loadServer(id)
            enterActive()
            null
        } catch (e: AuthException) {
            LoginFailure(e.uiText(verbatim(Lang.s(R.string.container_login_failed))).text())
        } catch (e: ServerUnreachableException) {
            LoginFailure(e.uiText(verbatim(Lang.s(R.string.container_server_unreachable))).text(), vpnRequired = e.isVpnRequired())
        } finally {
            synchronized(this) { reserved -= id }
            if (!added) { d.cookieJar.clear(); synchronized(this) { serverData.remove(id) } }
        }
    }

    /** "Sign out" of one server: login, queue, planned messages, inbox and push state of that server go; the server stays in the list. */
    fun signOutServer(id: String) {
        if (id !in settings.serverIds()) return
        if (id == activeId) { logout(); return }
        signOutInactive(id)
    }

    /** The sign-out of a server that is not on screen: its login, lists and push cursor go, and so do its notifications; the screen is untouched. */
    private fun signOutInactive(id: String) {
        if (id !in settings.serverIds()) return
        runCatching { schedulerOf(id).clearAll() }
        dataOf(id).wipeData(scope)
        runCatching { push.drop(id) }
        runCatching { actions.clear(id) }
        cancelNotificationsOf(id)
        refreshServers()
        if (!pushWanted) runCatching { pushStopper() }
    }

    /** What a server has in the notification shade (and the car conversation) is taken back; other servers' notifications stay. */
    private fun cancelNotificationsOf(id: String) {
        runCatching { ServerNotifications.cancelOf(app, id) }
        runCatching { car.dropServer(id) }
    }

    /**
     * "Remove": everything of the server is deleted from the phone (login, caches, planned and unsent messages, inbox, push cursor, ledger);
     * its stream is closed. Another server is untouched. Removing the active server switches to the next one; removing the last one leads to the setup.
     */
    fun removeServer(id: String): Boolean {
        if (id !in settings.serverIds()) return false
        val wasActive = id == activeId
        if (wasActive) leaveActive()
        val d = dataOf(id) // before the id leaves the list: this is the object that holds its cookies and lists
        runCatching { schedulerOf(id).clearAll() }
        settings.removeServer(id)
        updates.sourceChanged()
        runCatching { push.drop(id) }
        runCatching { actions.remove(id) }
        cancelNotificationsOf(id)
        d.forget()
        synchronized(this) { serverData.remove(id); schedulers.remove(id) }
        synchronized(armTimes) { armTimes.remove(id) }
        if (wasActive) {
            if (settings.serverIds().isEmpty()) {
                installAgents()
                _auth.value = AuthState.SignedOut()
                refreshServers()
                followWidget()
                runCatching { wake.refresh() }
            } else enterActive()
        } else refreshServers()
        if (!pushWanted) runCatching { pushStopper() }
        return true
    }

    /** The offline queue sent [n] messages; a notice only when nobody was looking at the app. Scheduled ones have their own notice. */
    private fun queueSent(n: Int) {
        val plain = n - scheduledSentInPass.getAndSet(0)
        if (!foreground && plain > 0) runCatching { notifier.queueSent(plain) }
    }

    /**
     * A queued message of server [id] went out. One that came from the schedule is recorded ("Zuletzt gesendet"), marked late when it was more
     * than [SchedulePolicy.LATE_AFTER_MS] after its time, and said: as a line in the open app, as a notification when nobody is looking.
     */
    private fun queuedDelivered(id: String, m: QueuedMessage) {
        if (!known(id)) return // the server was removed while the message was on its way: nothing is written for it any more
        val due = m.scheduledForMs ?: return
        val now = System.currentTimeMillis()
        val late = SchedulePolicy.isLate(due, now)
        scheduledSentInPass.incrementAndGet()
        dataOf(id).scheduled.recordSent(ScheduledOutcome(m.id, m.profile, m.sessionId, m.text.take(80), due, now, late))
        if (foreground) _scheduledNotices.tryEmit(ScheduleText.sentNote(due, now, late).text())
        else runCatching { notifier.scheduledSentFor(id, m.profile, due, now, late) }
    }

    // ---- scheduled messages: what an alarm, the safety net, a reboot or the app start does ----

    /**
     * Moves what is due into the queue (of every server: a message always stays with the server it was written for), points the alarm at
     * the next message, and delivers what came due: the receiver of the alarm waits [waitMs] for the connection here, then hands over
     * to the delivery worker. True when nothing is left to deliver.
     */
    suspend fun scheduleTick(waitMs: Long, deliver: Boolean = true): Boolean {
        val ids = settings.serverIds()
        withTimeoutOrNull(LOAD_WAIT_MS) { ids.forEach { dataOf(it).scheduled.loaded.first { it } } }
        if (ids.any { !dataOf(it).scheduled.loaded.value }) return false
        for (id in ids) {
            val sched = schedulerOf(id)
            val moved = sched.fireDue()
            if (moved.isNotEmpty() || dataOf(id).scheduled.items.value.isNotEmpty()) sched.rearm()
        }
        // The app start and "app comes to the front" only move: the open app's own queue sends by itself as soon as it is connected.
        if (!deliver) return true
        return deliverScheduled(waitMs, requestLater = true)
    }

    /**
     * Gets the scheduled messages that are in the queues to their gateways: for the active server over its open connection (held, waited
     * for up to [waitMs]), for every other server over a short connection of its own. False while something is still on its way (the caller
     * tries again later); true when nothing is left that could go out now. What cannot go out at all (not signed in, refused by the
     * server) is said as a notification: nothing is lost silently.
     */
    suspend fun deliverScheduled(waitMs: Long, requestLater: Boolean = false): Boolean {
        val ids = settings.serverIds()
        withContext(Dispatchers.IO) { ids.forEach { dataOf(it).outbox.awaitLoaded(LOAD_WAIT_MS) } }
        var done = true
        // The active server first: its connection is the one that is open anyway.
        for (id in ids.sortedBy { if (it == activeId) 0 else 1 }) {
            if (!schedulerOf(id).hasUndelivered()) continue
            if (!deliverScheduledFor(id, waitMs)) done = false
        }
        if (!done && requestLater) scheduleBackend.requestDelivery()
        return done
    }

    private suspend fun deliverScheduledFor(id: String, waitMs: Long): Boolean =
        if (id == activeId) deliverViaSession(id, waitMs) else deliverViaShortConnection(id, waitMs)

    private suspend fun deliverViaSession(id: String, waitMs: Long): Boolean {
        val d = dataOf(id)
        val sched = schedulerOf(id)
        val s = _session.value?.takeIf { it.serverId == id } // only this server's own session: never another server's
        if (_auth.value is AuthState.Checking) return false // not decided yet: the caller tries again
        if (s == null || _auth.value != AuthState.SignedIn) {
            reportStuck(id, signedIn = false)
            return true // only a new sign-in helps; the messages wait in the queue and go out then
        }
        gatewayHold.hold()
        try {
            withTimeoutOrNull(waitMs) {
                s.client.state.first { it is ConnectionState.Connected }
                s.hub.controllers.values.forEach { it.kickOutbox() }
                d.outbox.items.first { !sched.hasUndelivered() }
            }
        } finally {
            gatewayHold.release()
        }
        return if (sched.hasUndelivered()) false else reportStuck(id)
    }

    /**
     * 0.11: the queue of a server that is not the active one. A connection to THAT server is opened just for this (its own cookies, its own
     * queue), the queue is handed over, and the connection is closed again. Never another server's: the hub here is built from this
     * server's data only.
     */
    private suspend fun deliverViaShortConnection(id: String, waitMs: Long): Boolean {
        val d = dataOf(id)
        val sched = schedulerOf(id)
        val url = settings.server(id).serverUrl
        if (url.isBlank() || !d.cookieJar.hasSession()) {
            reportStuck(id, signedIn = false)
            return true
        }
        val sc = CoroutineScope(SupervisorJob(scope.coroutineContext[Job]) + Dispatchers.Main.immediate)
        val http = GatewayHttp(url, d.okHttp)
        val client = GatewayClient({ WsLink.open(http) }, sc)
        val api = GatewayApi(client, BuildConfig.VERSION_NAME)
        val profiles = d.outbox.items.value.map { it.profile }.distinct()
        val hub = ChatHub(
            api, client.events, client.state, sc, settings.server(id),
            outbox = d.outbox, outboxFiles = d.outboxFiles, restoreFile = d.outboxFiles::restore, onQueueSent = ::queueSent,
            scheduled = d.scheduled, onDelivered = { m -> queuedDelivered(id, m) }, seen = d.seenSessions, profiles = profiles, draftBook = d.drafts,
        )
        var authFailed = false
        try {
            hub.controllers.values.forEach { it.attach() }
            client.start()
            withTimeoutOrNull(waitMs) {
                val st = client.state.first { it is ConnectionState.Connected || it is ConnectionState.AuthRequired }
                if (st is ConnectionState.AuthRequired) { authFailed = true; return@withTimeoutOrNull }
                hub.controllers.values.forEach { it.kickOutbox() }
                d.outbox.items.first { !sched.hasUndelivered() }
            }
        } finally {
            client.stop()
            hub.reset()
            sc.cancel()
        }
        if (authFailed) { reportStuck(id, signedIn = false); return true }
        return if (sched.hasUndelivered()) false else reportStuck(id)
    }

    /** Messages of the schedule that the server refused (they keep their error text in the queue): said once as a notification. Always true: nothing more to do. */
    private fun reportStuck(id: String, signedIn: Boolean = true): Boolean {
        if (!known(id)) return true
        dataOf(id).outbox.items.value.filter { it.scheduledForMs != null && (it.error != null || !signedIn) }.forEach { m ->
            val why = if (!signedIn) Lang.s(R.string.container_sched_not_signed_in) else (m.error ?: Lang.s(R.string.container_send_failed))
            runCatching { notifier.scheduledStuckFor(id, m.profile, m.id, Lang.s(R.string.container_sched_waits, why)) }
        }
        return true
    }

    /**
     * Explicit sign-out only (an expired session keeps the inbox, the same account signs in again): stop the stream and
     * the service, drop the inbox, the cursor and every notification already posted. Back on the login screen no
     * further message shows up.
     */
    private fun clearPush(id: String) {
        runCatching { push.drop(id) }
        if (!pushWanted) runCatching { pushStopper() } // another server with push on keeps the service
        cancelNotificationsOf(id) // only this server's: the questions and replies of the others stay
        dataOf(id).inbox.clear()
        runCatching { actions.clear(id) }
        scope.launch(Dispatchers.IO) { runCatching { dataOf(id).pushState.reset() } }
    }

    private fun signOutLocal(message: String?) {
        _session.value?.let { closeSession(it) }
        _session.value = null
        cookieJar.clear()
        clearCaches()
        wakeTester.stop()
        heute.clear() // calendar and tasks are not for the login screen, nor for the next account
        _auth.value = AuthState.SignedOut(message)
        refreshServers()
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
        QuietInstallJob.cancel(app)
        _session.value?.hub?.bell?.let { it.setForeground(true); it.refresh() } // the bell „Heute erledigt“ loads the lists again
        runCatching { actions.sweepExpired() }
        runCatching { car.markAllRead() } // the user sees the chat now: what was announced is read
        scope.launch { runCatching { scheduleTick(waitMs = 0, deliver = false) } } // a message that came due while the app was away goes into the queue
        talk.setBackground(false)
        // The microphone service may only be started while the app is visible: this is the moment (also after a reboot).
        runCatching { wake.refresh() }
        wakeServiceResumed()
        turns.setForeground(true)
        if (pushWanted) pushStarter()
        stopJob?.cancel()
        lock.onForegrounded()
        updates.checkOnOpen() // also on the setup screen; at every process start, then throttled
        if (_auth.value == AuthState.SignedIn) {
            _session.value?.updateHint?.refresh() // 0.13.1: the Hermes update icon, likewise at most every 6 h per server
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
        if (updates.quietlyReady()) QuietInstallJob.plan(app)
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

    private val notificationReplies = Mutex()

    /** How long a reply from a notification waits for the connection (tests shorten it). */
    var replyConnectMs: Long = REPLY_CONNECT_MS

    /**
     * The reply typed or spoken into a notification (Android Auto, 0.9.3), no screen involved. It goes into the session the notification
     * belongs to ([sessionId]; the chat of that contact is switched to it if another one is open), as a spoken turn, so the answer is
     * short and sayable. The turn is watched like one that was running when the app left, so Kiro's answer comes back as the next
     * message of the same notification. Whatever goes wrong is said as a message in that conversation, never dropped silently.
     */
    suspend fun replyFromNotification(profile: String, sessionId: String?, text: String, server: String? = null): Boolean {
        val clean = text.trim()
        if (clean.isEmpty()) return false
        // 0.11: the notification names its server; the answer goes there, never to the one that happens to be active.
        if (server != null && server !in settings.serverIds()) return false // a notification of a server that is gone is not answered
        if (server != null && server != activeId && !switchServer(server)) return false
        val s = _session.value
        if (s == null || _auth.value != AuthState.SignedIn) {
            car.failed(profile, sessionId, Lang.s(R.string.container_car_not_signed_in))
            return false
        }
        // Without its conversation the reply would land in whatever chat is open now.
        if (sessionId == null) {
            car.failed(profile, null, Lang.s(R.string.container_car_not_delivered))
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
            // One at a time: a second reply must not switch the chat between opening it here and sending into it.
            val sent = notificationReplies.withLock {
                if (chat.sessionId != sessionId) chat.open(sessionId)
                turns.watch(profile) // before the send: the old reply is the baseline the new one is compared with
                chat.send(clean, emptyList(), VoiceTurn())
            }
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

    private companion object {
        /** How long the schedule waits for the stored lists to be read (the disk is fast; a start by the alarm is faster). */
        const val LOAD_WAIT_MS = 8_000L

        /** After a watched turn is over, how long the socket stays so the last events are in. */
        const val HOLD_RELEASE_MS = 5_000L

        /** How long a reply from a notification waits for the connection before it says that it did not work. */
        const val REPLY_CONNECT_MS = 15_000L
    }
}

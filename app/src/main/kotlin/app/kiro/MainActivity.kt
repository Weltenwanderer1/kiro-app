package app.kiro

import app.kiro.i18n.text
import androidx.compose.ui.res.stringResource
import app.kiro.R
import app.kiro.i18n.Lang
import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Settings as AndroidSettings
import androidx.compose.material3.SnackbarResult
import androidx.core.content.ContextCompat
import app.kiro.ui.TalkMode
import app.kiro.actions.ActionText
import app.kiro.actions.AndroidPhone
import app.kiro.search.HitKind
import app.kiro.search.SearchIndex
import app.kiro.ui.settings.AssistSettingsUi
import app.kiro.ui.settings.AgentSettingsUi
import app.kiro.data.Settings
import app.kiro.ui.ExactAlarmDialog
import app.kiro.ui.HermesUpdateDialog
import app.kiro.ui.ScheduleSheet
import app.kiro.ui.ScheduledScreen
import app.kiro.ui.settings.ScheduledSettingsUi
import app.kiro.ui.SearchScreen
import app.kiro.ui.UpdateDialog
import app.kiro.ui.UpdateProgressDialog
import app.kiro.ui.UpdateUi
import app.kiro.ui.WakeTestSheet
import app.kiro.update.UpdateState
import app.kiro.voice.AssistIntent as AssistIntents
import app.kiro.wake.WakeFix
import app.kiro.voice.AssistAction
import app.kiro.voice.AssistIntent
import app.kiro.voice.AssistPolicy
import app.kiro.voice.TalkIntent
import app.kiro.widget.WriteIntent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDrawerState
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.core.content.FileProvider
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.kiro.attach.AttachmentPolicy
import app.kiro.attach.AttachmentTooLarge
import app.kiro.lock.BiometricGate
import app.kiro.protocol.ChatItem
import app.kiro.protocol.CommandResult
import app.kiro.protocol.parseSlashInput
import app.kiro.protocol.HermesUpdateUi
import app.kiro.protocol.RestartState
import app.kiro.protocol.ConnectionState
import app.kiro.protocol.chipText
import app.kiro.ui.settings.LiveModelSettingsUi
import app.kiro.ui.ChatActions
import app.kiro.ui.ChatScreen
import app.kiro.ui.ConnectionBanner
import app.kiro.ui.Format
import app.kiro.ui.DoneHint
import app.kiro.ui.DoneScreen
import app.kiro.ui.InboxScreen
import app.kiro.ui.settings.PushSettingsUi
import app.kiro.ui.ActionAskDialog
import app.kiro.ui.settings.ActionSettingsUi
import app.kiro.ui.settings.ChatDisplaySettingsUi
import app.kiro.ui.settings.WakeSettingsUi
import app.kiro.ui.settings.SpeechSettingsUi
import app.kiro.ui.KeyboardMicrophoneYield
import app.kiro.voice.local.AutoDownload
import app.kiro.voice.local.SpeechMode
import app.kiro.voice.local.SpeechModels
import app.kiro.wake.WakeStatusText
import app.kiro.push.PushService
import app.kiro.push.PushStatusText
import androidx.core.app.NotificationManagerCompat
import app.kiro.ui.ContactBar
import app.kiro.ui.KiroColors
import app.kiro.ui.KiroTheme
import app.kiro.ui.LockScreen
import app.kiro.ui.LoginScreen
import app.kiro.ui.ModelSheet
import app.kiro.ui.ChatListActions
import app.kiro.ui.ChatListPanel
import app.kiro.ui.settings.SettingsScreen
import app.kiro.ui.settings.SettingsDest
import app.kiro.ui.settings.ModelsPageUi
import app.kiro.ui.settings.KeysPageUi
import app.kiro.ui.settings.ProviderSignInUi
import app.kiro.ui.ProvideAgentAvatars
import app.kiro.protocol.HttpServerAdmin
import app.kiro.ui.QuickPickUi
import app.kiro.protocol.ModelsController
import app.kiro.protocol.KeysController
import app.kiro.protocol.OAuthOutcome
import app.kiro.protocol.VoiceController
import app.kiro.protocol.HttpVoiceBackend
import app.kiro.protocol.EdgeVoiceList
import app.kiro.protocol.WsSpeakConnection
import app.kiro.ui.settings.VoiceChoiceUi
import app.kiro.voice.SpeakerVoiceSampler
import app.kiro.voice.StreamingSpeaker
import app.kiro.voice.AudioTrackOut
import app.kiro.voice.SpeechLanguage
import app.kiro.lock.WriteUnlock
import app.kiro.ui.findActivity
import app.kiro.ui.settings.ServersEntry
import app.kiro.ui.ServersScreen
import app.kiro.ui.ServersUi
import kotlinx.coroutines.launch
import java.io.File
import java.util.UUID

class MainActivity : FragmentActivity() {
    /** The chosen app language (0.9.12) for this activity's resources; the system's own choice on its own for 13+. */
    override fun attachBaseContext(newBase: android.content.Context) = super.attachBaseContext(app.kiro.i18n.Lang.wrap(newBase))

    private var requestedProfile by mutableStateOf<String?>(null)

    /** Shortcut / quick-settings tile asked for the talk mode; stays pending behind the app lock until it can start. */
    private var requestedTalk by mutableStateOf(false)

    /** Widget "Schreiben": the Kiro chat with the keyboard up; pending behind the app lock like the talk mode. */
    private var requestedWrite by mutableStateOf(false)

    /** A tapped push notification: the message to show in the inbox ("" = just the inbox). Pending behind the app lock like the others. */
    private var requestedInbox by mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Black status and navigation bars with light icons, like X "Lights out".
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.BLACK),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.BLACK),
        )
        val container = (application as KiroApplication).container
        // 0.11: a tapped notification names its server; the app is on that server before the agent and the message are looked up.
        if (savedInstanceState == null) switchToServerOf(container, intent)
        requestedProfile = Contacts.sanitize(intent?.getStringExtra(EXTRA_PROFILE))
        // Only a fresh start counts: a rotation re-delivers the old intent and must not reopen the microphone.
        if (savedInstanceState == null && wantsTalk(intent)) requestedTalk = true
        if (savedInstanceState == null && WriteIntent.isWrite(intent)) requestedWrite = true
        if (savedInstanceState == null) requestedInbox = intent?.getStringExtra(EXTRA_INBOX)
        TalkIntent.publishShortcut(applicationContext)
        setContent {
            KiroTheme {
                Box(Modifier.fillMaxSize().background(KiroColors.Ground)) {
                    AppRoot(
                        container, this@MainActivity, requestedProfile, requestedTalk, { requestedTalk = false },
                        requestedInbox, { requestedInbox = null },
                        requestedWrite = requestedWrite, onWriteHandled = { requestedWrite = false },
                    ) { requestedProfile = null }
                    CrashReportDialog()
                    KeyboardMicrophoneYield { open -> container.wake.setKeyboardOpen(open) }
                }
            }
        }
    }

    override fun onStop() {
        super.onStop()
        // A request that could not start (lock, login) must not open the microphone later without a fresh tap.
        requestedTalk = false
        requestedWrite = false
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    /** What an intent asks for: a contact (notification-style extra) and/or the talk mode (shortcut, tile). */
    internal fun handleIntent(intent: Intent) {
        switchToServerOf((application as KiroApplication).container, intent)
        requestedProfile = Contacts.sanitize(intent.getStringExtra(EXTRA_PROFILE))
        if (wantsTalk(intent)) requestedTalk = true
        if (WriteIntent.isWrite(intent)) requestedWrite = true
        intent.getStringExtra(EXTRA_INBOX)?.let { requestedInbox = it }
    }

    /**
     * The talk mode is asked for by the shortcut / tile / widget (they wait behind the app lock, the user tapped them on a
     * screen that is on) and by the assistant key or a headset (0.7). The latter two are different: the key also works with the
     * phone locked, so a locked phone or an app lock that would ask means "only unlock" - nothing starts by itself afterwards.
     */
    private fun wantsTalk(intent: Intent?): Boolean {
        if (TalkIntent.isTalk(intent)) return true
        if (!AssistIntent.isAssist(intent)) return false
        val c = (application as KiroApplication).container
        return AssistPolicy.decide(phoneLocked = c.deviceLocked(), appNeedsUnlock = c.lock.needsUnlock()) == AssistAction.TALK
    }

    /** 0.11: the server a notification belongs to becomes the active one (nothing happens for none, the active one, or one that is gone). */
    private fun switchToServerOf(container: AppContainer, intent: Intent?) {
        val server = intent?.getStringExtra(EXTRA_SERVER)?.takeIf { it.isNotBlank() } ?: return
        if (server != container.activeId) container.switchServer(server)
    }

    companion object {
        const val EXTRA_PROFILE = "app.kiro.PROFILE"
        const val EXTRA_INBOX = "app.kiro.INBOX"

        /** 0.11: the server a notification belongs to; the app switches to it before it shows the message or the chat. */
        const val EXTRA_SERVER = "app.kiro.SERVER"

        /** Tap on a push notification: open the app (fingerprint lock first) on that message in the inbox. */
        fun inboxIntent(context: Context, messageId: String, server: String = "") =
            Intent(context, MainActivity::class.java).putExtra(EXTRA_INBOX, messageId).putExtra(EXTRA_SERVER, server).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)

        fun intentFor(context: Context, profile: String, server: String = "") =
            Intent(context, MainActivity::class.java).putExtra(EXTRA_PROFILE, profile).putExtra(EXTRA_SERVER, server).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
    }
}

@Composable
fun AppRoot(
    container: AppContainer,
    activity: FragmentActivity,
    requestedProfile: String?,
    requestedTalk: Boolean,
    onTalkHandled: () -> Unit,
    requestedInbox: String?,
    onInboxHandled: () -> Unit,
    requestedWrite: Boolean = false,
    onWriteHandled: () -> Unit = {},
    onRequestHandled: () -> Unit,
) {
    val auth by container.auth.collectAsStateWithLifecycle()
    val locked by container.lock.locked.collectAsStateWithLifecycle()
    val session by container.session.collectAsStateWithLifecycle()
    val servers by container.servers.collectAsStateWithLifecycle()
    // The app lock temporarily unmounts HomeRoot. An Activity teardown is different: abandon even
    // a sign-in page that is already hidden behind the lock. The dashboard owns the expiry fallback.
    val oauthOwner = session?.providerSignIn
    DisposableEffect(oauthOwner) { onDispose { oauthOwner?.leave() } }
    when (val a = auth) {
        AuthState.Checking -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator(color = KiroColors.Accent) }
        is AuthState.SignedOut -> {
            var addingFromLogin by remember { mutableStateOf(false) }
            // 0.11: a server that is set up keeps its address and user (only the password is typed); another one comes through "Add server".
            val existing = container.settings.serverUrl.isNotBlank()
            if (addingFromLogin) {
                LoginScreen(
                    initialServer = "", initialUser = "", notice = null, setup = true, addMode = true, onCancel = { addingFromLogin = false },
                    onTest = { server, user, pw -> container.testConnection(server, user, pw) },
                ) { server, user, pw -> container.addServer(server, user, pw) }
            } else key(container.activeId) { LoginScreen(
                initialServer = container.settings.serverUrl,
                initialUser = container.settings.username,
                notice = a.message,
                // No server stored: a fresh install. The address field starts empty.
                setup = !existing,
                onTest = { server, user, pw -> container.testConnection(server, user, pw) },
                otherServers = servers.filter { it.id != container.activeId },
                onSwitch = { container.switchServer(it) },
                lockIdentity = existing,
                onAddServer = { addingFromLogin = true },
            ) { server, user, pw -> container.login(server, user, pw) } }
        }
        AuthState.SignedIn -> {
            val canLock = remember { BiometricGate.available(activity) }
            if (locked && container.settings.lockEnabled && !canLock) container.lock.unlock() // never lock out a phone without a screen lock
            if (locked && container.settings.lockEnabled && canLock) {
                var hint by remember { mutableStateOf<String?>(null) }
                fun ask() = BiometricGate.prompt(activity, onSuccess = { container.lock.unlock() }, onFail = { hint = it })
                LaunchedEffect(Unit) { ask() }
                LockScreen(onUnlock = { ask() }, hint = hint)
            } else {
                // Keyed by server: a switch builds the screen anew (its own agent, conversation, bell), nothing of the other one stays on it.
                session?.let { s -> key(s.serverId) {
                    ProvideAgentAvatars(s.avatars) {
                        HomeRoot(container, s, requestedProfile, requestedTalk, onTalkHandled, requestedInbox, onInboxHandled, requestedWrite, onWriteHandled, onRequestHandled)
                    }
                } }
            }
        }
    }
}

@Composable
private fun HomeRoot(
    container: AppContainer,
    session: AppSession,
    requestedProfile: String?,
    requestedTalk: Boolean,
    onTalkHandled: () -> Unit,
    requestedInbox: String?,
    onInboxHandled: () -> Unit,
    requestedWrite: Boolean,
    onWriteHandled: () -> Unit,
    onRequestHandled: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val hub = session.hub
    var selected by rememberSaveable { mutableStateOf(container.settings.selectedContact) }
    // Not saveable on purpose: after process death or rotation the microphone never reopens without a fresh tap.
    var talking by remember { mutableStateOf(false) }
    // The agent whose "Live-Gespräch" button started the talk (0.9): when the talk is over without a word, its empty new chat is removed again.
    var liveProfile by remember { mutableStateOf<String?>(null) }
    fun endLive() { liveProfile?.let { hub.closeLive(it) }; liveProfile = null }
    val snackbar = remember { SnackbarHostState() }

    // A conversation that is already running (the activation word started it, or it carried on while the screen was off) gets its window.
    val hostState by container.talk.state.collectAsStateWithLifecycle()
    LaunchedEffect(hostState.active) {
        if (hostState.active) {
            hostState.profile?.let { selected = it }
            talking = true
        }
    }

    // Talk mode: the microphone permission is asked for at the first tap, with an explanation when it is refused.
    val askMic = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) talking = true else { endLive(); scope.launch { micRefused(context, snackbar) } }
    }
    fun startTalk() {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) talking = true
        else askMic.launch(Manifest.permission.RECORD_AUDIO)
    }
    // "Hey Kiro": switching it on needs the microphone permission, asked at that moment with the reason.
    var wakeOn by remember { mutableStateOf(container.settings.wakeEnabled) }
    val askMicForWake = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) { wakeOn = true; container.wake.enable() } else { wakeOn = false; scope.launch { micRefusedForWake(context, snackbar) } }
    }
    // The test of "Hey Kiro" needs the microphone as well; a refusal is explained like everywhere else.
    val askMicForWakeTest = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) container.wakeTester.start() else scope.launch { micRefusedForWake(context, snackbar) }
    }
    // Push: the notification permission is asked for once (Android 13+). A refusal is explained, never fatal.
    val askNotifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (!granted) scope.launch { snackbar.showSnackbar(Lang.s(R.string.main_notifications_refused)) }
    }
    LaunchedEffect(Unit) {
        val needs = Build.VERSION.SDK_INT >= 33 && container.settings.pushEnabled && !container.settings.notificationPermissionAsked &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        if (needs) {
            container.settings.notificationPermissionAsked = true
            askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    // Inbox "Mitteilungen": opened from the bell, or by a tapped push notification (then on that message).
    val servers by container.servers.collectAsStateWithLifecycle()
    var showServers by remember { mutableStateOf(false) }
    var addingServer by remember { mutableStateOf(false) }
    val inboxItems by container.inbox.items.collectAsStateWithLifecycle()
    val unread by container.inbox.unread.collectAsStateWithLifecycle()
    var showInbox by remember { mutableStateOf(false) }
    var inboxFocus by remember { mutableStateOf<String?>(null) }
    // The bell (0.9.6): „Heute erledigt“. The inbox above now holds the reports and opens from the bell's bottom row (or a tapped notification).
    var showBell by remember { mutableStateOf(false) }
    val bell = hub.bell
    val done by bell.list.collectAsStateWithLifecycle()
    var doneHint by remember { mutableStateOf<app.kiro.done.DoneNotice?>(null) }
    LaunchedEffect(requestedInbox) {
        if (requestedInbox != null) {
            inboxFocus = requestedInbox.takeIf { it.isNotBlank() }
            showInbox = true
            onInboxHandled()
        }
    }

    // Search (0.7): the index lives as long as this session (memory only); it loads when the search opens, and stops when it closes.
    var showSearch by remember { mutableStateOf(false) }
    val searchIndex = remember(session) { SearchIndex(session.api, Contacts.all.map { it.profile }) }
    val searchProgress by searchIndex.progress.collectAsStateWithLifecycle()
    LaunchedEffect(showSearch) { if (showSearch) searchIndex.load() }
    var findText by remember { mutableStateOf<String?>(null) }
    var findSession by remember { mutableStateOf<String?>(null) }

    // "Heute" (0.7): the container still fetches the data when the app opens; since 0.8.1 the card is not shown in the chat (HeuteCard.kt stays, unused).
    // Tool chips in the chat (0.7.2, default off): kept here so an open chat redraws at once when the switch is flipped.
    var showToolCalls by remember { mutableStateOf(container.settings.showToolCalls) }
    var showServerNotices by remember { mutableStateOf(container.settings.showServerNotices) }

    // Updates (0.7): a newer version found at app start is offered once per start; the settings keep the button.
    val updateState by container.updates.state.collectAsStateWithLifecycle()
    val lastUpdateCheck by container.updates.lastCheckAtMs.collectAsStateWithLifecycle()
    var updateDeferred by rememberSaveable { mutableStateOf(false) }
    var autoInstall by remember { mutableStateOf(container.settings.autoInstall) }
    val updateRefused by container.updates.refusedCode.collectAsStateWithLifecycle()
    // 0.16: after an update that nobody had to confirm, say once what is running now.
    LaunchedEffect(Unit) {
        if (container.updates.takeQuietlyUpdated()) snackbar.showSnackbar(Lang.s(R.string.update_auto_done, BuildConfig.VERSION_NAME))
    }

    // "Hey Kiro" test (0.7): the sheet owns the microphone while it is open (and only while the app is on screen).
    var showWakeTest by remember { mutableStateOf(false) }
    val wakeTest by container.wakeTester.state.collectAsStateWithLifecycle()

    // Phone actions (0.4): the little confirmation of what Kiro just did, and the question for the ones that need a yes.
    val askedActions by container.actions.asks.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) {
        container.actions.notices.collect { n ->
            val r = snackbar.showSnackbar(n.text, actionLabel = if (n.openDndSettings) Lang.s(R.string.home_menu_settings) else null)
            if (r == SnackbarResult.ActionPerformed && n.openDndSettings) openDndAccessSettings(context)
        }
    }
    askedActions.firstOrNull()?.let { ask ->
        ActionAskDialog(
            question = ActionText.ask(ask.action),
            onRun = { container.actions.approve(ask.inboxId) },
            onDecline = { container.actions.decline(ask.inboxId) },
        )
    }

    LaunchedEffect(requestedProfile) {
        if (requestedProfile != null) {
            selected = requestedProfile
            onRequestHandled()
        }
    }
    // Shortcut / tile: always the Kiro chat, straight into the talk mode.
    LaunchedEffect(requestedTalk) {
        if (requestedTalk) {
            selected = Contacts.all.first().profile
            onTalkHandled()
            startTalk()
        }
    }
    // Widget "Schreiben": the Kiro chat, composer in focus, keyboard up. A chat that is only read (Telegram) cannot be typed into: a fresh one opens.
    var focusRequest by remember { mutableIntStateOf(0) }
    LaunchedEffect(requestedWrite) {
        if (requestedWrite) {
            val kiro = Contacts.all.first().profile
            selected = kiro
            onWriteHandled()
            if (hub.controller(kiro).state.value.readOnly != null) hub.openSession(kiro, null)
            focusRequest++
        }
    }
    LaunchedEffect(selected) {
        container.settings.selectedContact = selected
        hub.ensureOpen(selected)
    }

    val contact = Contacts.byProfile(selected)
    val controller = hub.controller(selected)
    val screen by controller.state.collectAsStateWithLifecycle()
    val queued by controller.queued.collectAsStateWithLifecycle()
    val draft by hub.draft(selected).collectAsStateWithLifecycle()

    // ---- "Senden planen" (0.9.4): hold the send button ----
    val scheduledAll by container.scheduled.items.collectAsStateWithLifecycle()
    val scheduledSent by container.scheduled.sent.collectAsStateWithLifecycle()
    val scheduledHere = remember(scheduledAll, selected, screen.sessionId) {
        scheduledAll.filter { it.profile == selected && it.conversation == app.kiro.protocol.conversationKey(screen.sessionId) }
    }
    var scheduleSheet by remember { mutableStateOf(false) }
    var rescheduleId by remember { mutableStateOf<String?>(null) }
    var showScheduled by remember { mutableStateOf(false) }
    var askExact by remember { mutableStateOf(false) }
    var exactAllowed by remember { mutableStateOf(container.scheduleBackend.canScheduleExact()) }
    androidx.lifecycle.compose.LifecycleEventEffect(androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
        exactAllowed = container.scheduleBackend.canScheduleExact()
        container.scheduler.rearm() // the permission may have changed while the app was away: the next alarm is set again, exact or not
    }
    LaunchedEffect(Unit) { container.scheduledNotices.collect { snackbar.showSnackbar(it) } }

    /** Plans the draft of the open chat for [at]; the draft is only cleared once the message is safely on the list. */
    fun planDraft(at: Long) {
        val d = draft
        val profile = selected
        if (d.text.isBlank() && d.attachments.isEmpty()) return
        scope.launch {
            if (d.attachments.isEmpty() && Regex("^/[A-Za-z]").containsMatchIn(d.text.trimStart())) {
                snackbar.showSnackbar(app.kiro.protocol.ScheduleText.COMMAND.text())
                return@launch
            }
            // One budget for all photos, one after the other, off the main thread; an OutOfMemoryError ends here as a message (the draft stays).
            val out = when (val p = container.attachments.prepare(d.attachments)) {
                is app.kiro.attach.Prepared.Ok -> p.items
                is app.kiro.attach.Prepared.Failed -> {
                    snackbar.showSnackbar(p.text)
                    return@launch
                }
            }
            val sid = hub.controller(profile).scheduleTarget()
            when (val r = container.scheduler.schedule(profile, sid, d.text, out, at)) {
                is app.kiro.schedule.MessageScheduler.Result.Done -> {
                    hub.clearDraft(profile)
                    d.attachments.forEach { container.attachments.cleanup(it) }
                    scheduleSheet = false
                    snackbar.showSnackbar(app.kiro.protocol.ScheduleText.waiting(r.message, System.currentTimeMillis()).text().replaceFirstChar { it.uppercase() })
                    // Android 12+: the exact minute needs the user's permission. Asked once, ever; the overview keeps the way back.
                    if (!r.exact && Build.VERSION.SDK_INT >= 31 && !container.settings.exactAlarmAsked) {
                        container.settings.exactAlarmAsked = true
                        askExact = true
                    }
                }
                is app.kiro.schedule.MessageScheduler.Result.Past -> snackbar.showSnackbar(app.kiro.protocol.ScheduleText.PAST.text())
                is app.kiro.schedule.MessageScheduler.Result.Failed -> snackbar.showSnackbar(r.text)
            }
        }
    }

    fun reschedule(id: String, at: Long) {
        when (val r = container.scheduler.reschedule(id, at)) {
            is app.kiro.schedule.MessageScheduler.Result.Done -> {
                rescheduleId = null
                scope.launch { snackbar.showSnackbar(app.kiro.protocol.ScheduleText.waiting(r.message, System.currentTimeMillis()).text().replaceFirstChar { it.uppercase() }) }
            }
            is app.kiro.schedule.MessageScheduler.Result.Past -> scope.launch { snackbar.showSnackbar(app.kiro.protocol.ScheduleText.PAST.text()) }
            is app.kiro.schedule.MessageScheduler.Result.Failed -> { rescheduleId = null; scope.launch { snackbar.showSnackbar(r.text) } }
        }
    }

    fun editScheduled(m: app.kiro.protocol.ScheduledMessage) {
        val taken = container.scheduler.take(m.id) ?: return
        hub.editScheduled(taken.profile, taken) { container.scheduler.releaseFiles(taken.id) }
    }

    fun sendScheduledNow(id: String) {
        val m = container.scheduled.find(id) ?: return
        scope.launch {
            if (container.scheduler.sendNow(id)) hub.controller(m.profile).kickOutbox()
        }
    }

    fun deleteScheduled(id: String) {
        scope.launch {
            if (container.scheduler.delete(id)) {
                val r = snackbar.showSnackbar(Lang.s(R.string.main_scheduled_deleted), duration = androidx.compose.material3.SnackbarDuration.Short)
                if (r == SnackbarResult.ActionPerformed) Unit
            } else {
                snackbar.showSnackbar(Lang.s(R.string.main_scheduled_gone))
            }
        }
    }
    val connection by session.client.state.collectAsStateWithLifecycle()
    val busyStates = Contacts.all.map { hub.controller(it.profile).state.collectAsStateWithLifecycle() }
    val busy = Contacts.all.filterIndexed { i, _ -> busyStates[i].value.chat.running }.map { it.profile }.toSet()
    // Top bar shows one agent (0.9): an agent whose turn ended while another was on screen keeps a hint until it is opened.
    var unseen by remember { mutableStateOf(emptySet<String>()) }
    var lastBusy by remember { mutableStateOf(busy) }
    LaunchedEffect(busy, selected) {
        unseen = AgentAttention.next(unseen, lastBusy, busy, selected)
        lastBusy = busy
    }

    // "Live-Gespräch starten" (0.9): a NEW chat of the agent on screen with the live model and depth of the settings (this session
    // only), then the talk mode. A turn that runs in the chat shown so far is not interrupted. The model list comes from the server;
    // a model that is gone there falls back to the server default and says so.
    fun startLive() {
        if (talking) return
        val profile = selected
        scope.launch {
            val live = hub.startLive(profile) // the same start "Hey Kiro" uses (ChatHub.startLive)
            liveProfile = profile
            startTalk()
            live.notice?.let { snackbar.showSnackbar(it.text()) }
        }
    }

    var showSettings by remember { mutableStateOf(session.providerSignIn.state.value.profile != null) }

    // The bell: what is on screen counts as seen; a short hint when a turn ends while another conversation is open; lists load on open.
    val resumed by androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsStateWithLifecycle(minActiveState = androidx.lifecycle.Lifecycle.State.CREATED)
    val chatVisible = resumed.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED) && !showBell && !showInbox && !showSettings && !showSearch && !showScheduled
    LaunchedEffect(chatVisible, selected, screen.sessionId, screen.readOnly) {
        bell.viewing(if (chatVisible && screen.readOnly == null) selected else null, screen.sessionId)
    }
    androidx.compose.runtime.DisposableEffect(bell) { onDispose { bell.viewing(null, null) } } // behind the lock screen nothing is looked at
    LaunchedEffect(Unit) { bell.refresh() }
    LaunchedEffect(showBell) { if (showBell) bell.refresh() }
    LaunchedEffect(Unit) { bell.notices.collect { doneHint = it } }
    var confirmRestart by remember { mutableStateOf(false) }
    val drawer = rememberDrawerState(DrawerValue.Closed)
    val listState by hub.sessions(selected).collectAsStateWithLifecycle()
    val restartState by session.restart.state.collectAsStateWithLifecycle()
    // The passive update action: this server's last check said so and no `/update` run is under way.
    val hermesUpdateShown by remember(session) { session.updateHint.shown(session.update.state) }.collectAsStateWithLifecycle(false)
    val slashState by controller.slash.collectAsStateWithLifecycle()
    // The list is fetched when the drawer opens (never in the background): the newest chats are what the user came for.
    LaunchedEffect(drawer.currentValue, selected) { if (drawer.currentValue == DrawerValue.Open) hub.refreshSessions(selected) }
    LaunchedEffect(restartState) {
        (restartState as? RestartState.Failed)?.let { snackbar.showSnackbar(it.text.text()); session.restart.dismiss() }
    }
    var showModel by remember(controller, screen.conversationToken) { mutableStateOf(false) }
    val modelConfirmation = screen.modelConfirmation

    // Model catalogue: once per app start as soon as there is a connection (the chip of a new chat needs the profile default).
    val catalogState by controller.catalog.collectAsStateWithLifecycle()
    val connected = connection is ConnectionState.Connected
    LaunchedEffect(selected, connected) { if (connected) { controller.loadCatalog(); controller.loadSlashCatalog() } }
    LaunchedEffect(controller, screen.conversationToken, screen.modelNotice) {
        screen.modelNotice?.let {
            showModel = false // A snackbar behind the modal sheet isn't visible.
            snackbar.showSnackbar(it.text())
            controller.dismissModelNotice()
        }
    }

    // 0.13 quick picker: only in an empty new chat (no session, nothing sent, queued or planned yet), never in the live mode. A pick is
    // the same per-session pick as in the model sheet; the agent's default model is never changed from here.
    val quickPicker = hub.quick(selected)
    val quickState by quickPicker.state.collectAsStateWithLifecycle()
    val quickCatalog = catalogState.catalog
    val emptyNewChat = screen.sessionId == null && screen.readOnly == null && !screen.loading && screen.chat.items.isEmpty() &&
        queued.isEmpty() && scheduledHere.isEmpty() && !talking
    LaunchedEffect(quickPicker, emptyNewChat, quickCatalog) { if (emptyNewChat) quickPicker.refresh(quickCatalog) }
    val quickUi = if (emptyNewChat && quickCatalog != null) {
        QuickPickUi(quickState, quickCatalog, screen.shownSelection, onPick = { o -> scope.launch { controller.pickModel(o) } }, onMore = { showModel = true })
    } else null

    fun stageAll(uris: List<Uri>) {
        scope.launch {
            // Each file on its own: one broken or too large file never stops the others (up to 10 photos per message).
            // One notice at the end instead of one toast per file.
            val problems = mutableListOf<String>()
            for (u in uris) {
                try {
                    hub.addAttachment(selected, container.attachments.stage(u))
                } catch (e: AttachmentTooLarge) {
                    problems += e.message ?: Lang.s(R.string.main_file_too_large)
                } catch (e: Exception) {
                    problems += Lang.s(R.string.main_file_unreadable)
                }
            }
            when {
                problems.size == 1 -> Toast.makeText(context, problems[0], Toast.LENGTH_LONG).show()
                problems.size > 1 -> Toast.makeText(context, Lang.s(R.string.main_files_failed, problems.size, uris.size), Toast.LENGTH_LONG).show()
            }
        }
    }

    // Up to 10 photos at once (the server's limit per message), fewer where the system picker allows less (AndroidX throws above its limit).
    val photoLimit = remember { AttachmentPolicy.photoPickerLimit(AttachmentPolicy.systemPhotoPickerMax()) }
    val pickImage = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(photoLimit)) { uris -> stageAll(uris) }
    val pickFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris -> stageAll(uris) }
    var cameraFile by remember { mutableStateOf<File?>(null) }
    val camera = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        val f = cameraFile
        cameraFile = null
        if (ok && f != null && f.length() > 0) hub.addAttachment(selected, container.attachments.adopt(f, "image/jpeg")) else f?.delete()
    }

    // Compressing runs a summary model on the server (seconds to a minute): say so meanwhile, then the result is a line in the chat.
    suspend fun <T> compressHint(block: suspend () -> T): T {
        val hint = scope.launch { snackbar.showSnackbar(Lang.s(R.string.main_compressing)) }
        try {
            return block()
        } finally {
            hint.cancel()
            snackbar.currentSnackbarData?.dismiss()
        }
    }

    // `/update` and the top bar's update action: check, question and update run in the session's tracker; its lines come back as
    // local system lines of this chat.
    fun startHermesUpdate() {
        session.update.begin({ title, line, isError -> controller.note(title, line, isError) }, screen.sessionId, screen.chat.running)
    }

    fun send() {
        val d = draft
        val text = d.text
        val profile = selected // the agent may be another one by the time an answer comes
        if (text.isBlank() && d.attachments.isEmpty()) return
        // A line that starts with "/<word>" is a command (not for messages with attachments: those are always messages).
        val command = if (d.attachments.isEmpty()) parseSlashInput(text) else null
        if (command == null) {
            hub.sendDraft(profile, container.attachments::prepare, container.attachments::cleanup) { why -> scope.launch { snackbar.showSnackbar(why) } }
            return
        }
        hub.clearDraft(profile)
        scope.launch {
            val compressing = command.name == "compress" || command.name == "compact"
            when (val r = if (compressing) compressHint { controller.command(text) } else controller.command(text)) {
                CommandResult.NotACommand -> controller.send(text) // cannot happen: the line was parsed as a command above
                CommandResult.Handled -> Unit
                CommandResult.NewChat -> hub.openSession(profile, null)
                CommandResult.RestartRequested -> confirmRestart = true
                CommandResult.UpdateRequested -> startHermesUpdate()
                is CommandResult.Prefill -> hub.setDraftText(profile, r.text)
                is CommandResult.Unknown -> {
                    hub.setDraftText(profile, text) // nothing was sent: the line stays for editing
                    snackbar.showSnackbar(Lang.s(R.string.main_unknown_command, r.name))
                }
                is CommandResult.Failed -> {
                    hub.setDraftText(profile, text)
                    snackbar.showSnackbar(r.text.text())
                }
            }
        }
    }

    val actions = ChatActions(
        onSend = ::send,
        onStop = { scope.launch { controller.interrupt() } },
        onSteer = { hub.steerDraft(selected) },
        onDraftText = { hub.setDraftText(selected, it) },
        onPickImage = { pickImage.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) },
        onPickFile = { pickFile.launch(arrayOf("*/*")) },
        onCamera = {
            val dir = File(context.cacheDir, "camera").apply { mkdirs() }
            val f = File(dir, "foto_${UUID.randomUUID().toString().take(8)}.jpg")
            cameraFile = f
            camera.launch(FileProvider.getUriForFile(context, "${context.packageName}.files", f))
        },
        onRemoveAttachment = { id ->
            draft.attachments.firstOrNull { it.id == id }?.let { container.attachments.cleanup(it) }
            hub.removeAttachment(selected, id)
        },
        onAnswer = { p: ChatItem.Prompt, a: String -> scope.launch { controller.answer(p, a) } },
        onRetry = { id -> scope.launch { controller.retry(id) } },
        onReload = { scope.launch { controller.reload() } },
        onLoadOlder = { scope.launch { controller.loadOlder() } },
        onDismissError = controller::dismissError,
        onOpenModel = { showModel = true },
        onMic = ::startTalk,
        onReloadCommands = { scope.launch { controller.loadSlashCatalog(force = true) } },
        onContinueHere = { hub.continueHere(selected) },
        onQueuedSendNow = { id -> controller.sendQueuedNow(id) },
        onQueuedEdit = { id -> hub.editQueued(selected, id) },
        onQueuedDiscard = { id -> controller.discardQueued(id) },
        onSchedule = { if (draft.text.isNotBlank() || draft.attachments.isNotEmpty()) scheduleSheet = true },
        onScheduledChangeTime = { id -> rescheduleId = id },
        onScheduledSendNow = ::sendScheduledNow,
        onScheduledEdit = { id -> container.scheduled.find(id)?.let(::editScheduled) },
        onScheduledDelete = ::deleteScheduled,
    )

    val chatList = ChatListActions(
        onNew = { scope.launch { drawer.close() }; hub.openSession(selected, null) },
        onOpen = { row -> scope.launch { drawer.close() }; hub.openRow(selected, row) },
        onLoadMore = { scope.launch { hub.browser(selected).loadMore() } },
        onShowAutomatic = hub.browser(selected)::setShowAutomatic,
        onRename = { row, title -> hub.browser(selected).rename(row, title) },
        onDelete = { row -> hub.deleteRow(selected, row) },
        onPin = { row, pinned -> scope.launch { hub.browser(selected).setPinned(row, pinned) } },
        onDismissError = hub.browser(selected)::dismissError,
        onSearch = { scope.launch { drawer.close() }; showSearch = true },
    )

    val keyboard = LocalSoftwareKeyboardController.current
    val openHistory: () -> Unit = {
        keyboard?.hide()
        scope.launch { drawer.open() }
    }
    val historySwipeEnabled = drawer.isClosed && drawer.targetValue == DrawerValue.Closed &&
        !talking && !showBell && !showInbox && !showSettings && !showSearch && !showScheduled && !showServers && !addingServer && !showModel
    // The chat body owns the opening gesture. Once open, Material still handles dismiss gestures and Back.
    ModalNavigationDrawer(
        drawerState = drawer,
        gesturesEnabled = drawer.isOpen && !talking,
        drawerContent = {
            ModalDrawerSheet(
                drawerState = drawer,
                drawerContainerColor = KiroColors.Ground,
                modifier = Modifier.border(androidx.compose.ui.unit.Dp.Hairline, KiroColors.Outline, androidx.compose.foundation.shape.RoundedCornerShape(topEnd = 16.dp, bottomEnd = 16.dp)),
            ) {
                ChatListPanel(contact, listState, screen.sessionId ?: screen.readOnly?.sourceId, chatList)
            }
        },
    ) {
    Box(Modifier.fillMaxSize()) {
        // 0.8.1: the chat fills the whole area; the contact bar (with the connection banner) and the composer are glass bars
        // inside it, over the list. The "Heute" card is no longer drawn here (code, data and the morning brief are untouched).
        ChatScreen(
            contact, screen, draft, container.media, actions, Modifier.fillMaxSize(),
            modelChip = screen.chipText(catalogState.catalog).text().let {
                if (screen.modelWaiting) stringResource(R.string.model_mutation_waiting, it) else it
            }, commands = slashState, queued = queued, scheduled = scheduledHere, focusRequest = focusRequest,
            findText = findText, findSession = findSession, onFindDone = { findText = null; findSession = null },
            showToolCalls = showToolCalls,
            showServerNotices = showServerNotices,
            onOpenHistory = openHistory.takeIf { historySwipeEnabled },
            topBar = {
                ContactBar(
                    selected = selected, busy = busy, onSelect = { selected = it },
                    serverLabel = servers.firstOrNull { it.id == session.serverId }?.label,
                    onServerTap = { showServers = true },
                    onChats = openHistory,
                    onNewChat = { hub.openSession(selected, null) },
                    onReload = { scope.launch { controller.reload() } },
                    onSettings = { showSettings = true },
                    unread = done.unseen, onInbox = { showBell = true },
                    unseen = unseen, onLive = ::startLive,
                    scheduledCount = scheduledAll.size, onScheduled = { showScheduled = true },
                    hermesUpdate = hermesUpdateShown, onHermesUpdate = ::startHermesUpdate,
                    onCompress = {
                        scope.launch {
                            val r = compressHint { controller.compress() }
                            if (r is CommandResult.Failed) snackbar.showSnackbar(r.text.text())
                        }
                    },
                )

                ConnectionBanner(connection, { session.client.nudge() }, restarting = restartState is RestartState.Requesting || restartState is RestartState.Restarting)
            },
            snackbarHost = { SnackbarHost(snackbar) },
            quickPick = quickUi,
        )
        if (showBell) {
            DoneScreen(
                list = done, reports = inboxItems.size, reportsUnread = unread,
                onOpen = { e ->
                    bell.opened(e)
                    showBell = false
                    selected = e.profile
                    hub.openSession(e.profile, e.sessionId)
                },
                onReports = { inboxFocus = null; showInbox = true },
                onBack = { showBell = false },
            )
        }
        if (showInbox) {
            InboxScreen(
                items = inboxItems, unread = unread, focusId = inboxFocus,
                onRead = container.inbox::markRead, onDelete = container.inbox::delete, onAllRead = container.inbox::markAllRead,
                onBack = { showInbox = false; inboxFocus = null },
                onSearch = { showSearch = true },
                serverLabels = if (servers.size > 1) servers.associate { it.id to it.label } else emptyMap(),
            )
        }
        if (showServers) {
            ServersScreen(
                ServersUi(
                    servers = servers, activeId = session.serverId,
                    onSwitch = { id -> showServers = false; container.switchServer(id) },
                    onRename = container::renameServer, onSignOut = { id -> showServers = false; container.signOutServer(id) },
                    onRemove = { id -> showServers = false; container.removeServer(id) },
                    onPhoneActions = container::setPhoneActions, onUpdates = container::setUpdatesFrom,
                    onAdd = { showServers = false; addingServer = true }, waitingFor = container::waitingFor,
                ),
                onBack = { showServers = false },
            )
        }
        if (addingServer) {
            Box(Modifier.fillMaxSize().background(KiroColors.Ground)) {
                LoginScreen(
                    initialServer = "", initialUser = "", notice = null, setup = true, addMode = true, onCancel = { addingServer = false },
                    onTest = { server, user, pw -> container.testConnection(server, user, pw) },
                ) { server, user, pw -> container.addServer(server, user, pw) }
            }
        }
        if (showScheduled) {
            ScheduledScreen(
                items = scheduledAll, sent = scheduledSent, exactAllowed = exactAllowed, now = System.currentTimeMillis(),
                onBack = { showScheduled = false },
                onChangeTime = { id -> rescheduleId = id },
                onSendNow = ::sendScheduledNow,
                onEdit = { m -> showScheduled = false; selected = m.profile; editScheduled(m) },
                onDelete = ::deleteScheduled,
                onOpenChat = { m ->
                    showScheduled = false
                    selected = m.profile
                    m.sessionId?.let { hub.openSession(m.profile, it) }
                },
                onExactSettings = {
                    runCatching { context.startActivity(app.kiro.schedule.AndroidScheduleBackend.exactAlarmSettingsIntent(context)) }
                        .onFailure { scope.launch { snackbar.showSnackbar(Lang.s(R.string.main_settings_unavailable)) } }
                },
            )
        }
        if (showSearch) {
            SearchScreen(
                progress = searchProgress,
                search = { q -> searchIndex.search(q, inboxItems) },
                onBack = { showSearch = false },
                onOpen = { hit ->
                    showSearch = false
                    if (hit.kind == HitKind.INBOX) {
                        inboxFocus = hit.inboxId; showInbox = true
                    } else if (hit.row != null && hit.profile != null) {
                        showInbox = false
                        selected = hit.profile
                        findText = hit.needle; findSession = hit.row.id
                        hub.openRow(hit.profile, hit.row)
                    }
                },
            )
        }
        DoneHint(
            doneHint, modifier = Modifier.align(Alignment.TopCenter),
            onTap = { n -> doneHint = null; showBell = false; showInbox = false; selected = n.profile; hub.openSession(n.profile, n.sessionId) },
            onGone = { doneHint = null },
        )
        if (talking) {
            TalkMode(container, session, contact) { notice ->
                talking = false
                // The window reports "ended" once too early when the conversation has only just begun (it reads the host state of
                // before the tap). The conversation itself then still runs and the window comes back: that is not the end.
                if (!container.talk.active) endLive()
                if (notice != null) scope.launch { snackbar.showSnackbar(notice) }
            }
        }
    }
    }

    // Asked only when the update does not take care of itself (0.16). A loaded file that Android did not install yet is offered too.
    val offered = when (val u = updateState) {
        is UpdateState.Available -> u.info
        is UpdateState.Ready -> u.info
        else -> null
    }
    val asks = remember(offered, autoInstall, updateRefused) { offered != null && !container.updates.handledQuietly(offered) }
    if (offered != null && asks && !updateDeferred && !showSettings && !talking) {
        UpdateDialog(
            offered, BuildConfig.VERSION_NAME, onInstall = { updateDeferred = true; container.updates.downloadAndInstall() },
            onLater = { updateDeferred = true }, loaded = updateState is UpdateState.Ready,
        )
    }

    val quietly = (updateState as? UpdateState.Downloading)?.quiet == true || (updateState as? UpdateState.Verifying)?.quiet == true
    if (!showSettings && !quietly && (updateState is UpdateState.Downloading || updateState is UpdateState.Verifying)) {
        UpdateProgressDialog(updateState, onCancel = { container.updates.cancel() })
    }
    // A failed download or a file that did not pass the checks: said once, here (the settings show it inline).
    LaunchedEffect(updateState) {
        (updateState as? UpdateState.Failed)?.let { if (!showSettings) snackbar.showSnackbar(it.message) }
    }

    if (showWakeTest) {
        WakeTestSheet(
            state = wakeTest, current = container.settings.wakeThreshold,
            onStart = {
                if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) container.wakeTester.start()
                else askMicForWakeTest.launch(Manifest.permission.RECORD_AUDIO)
            },
            onStop = { container.wakeTester.stop() },
            onUse = { t -> container.settings.wakeThreshold = t; container.wake.settingsChanged() },
            onDismiss = { container.wakeTester.stop(); showWakeTest = false },
        )
    }

    if (scheduleSheet) {
        ScheduleSheet(
            title = stringResource(R.string.main_schedule_to, contact.name),
            preview = draft.text.ifBlank { draft.attachments.joinToString { it.displayName } },
            onPick = { at -> planDraft(at) },
            onDismiss = { scheduleSheet = false },
        )
    }
    rescheduleId?.let { id ->
        val m = container.scheduled.find(id)
        if (m == null) rescheduleId = null
        else ScheduleSheet(
            title = stringResource(R.string.sched_change_time), preview = m.text.ifBlank { m.attachments.joinToString { it.displayName } },
            initialAtMs = m.dueAtMs,
            onPick = { at -> reschedule(id, at) },
            onDismiss = { rescheduleId = null },
        )
    }
    if (askExact) {
        ExactAlarmDialog(
            onAllow = {
                askExact = false
                runCatching { context.startActivity(app.kiro.schedule.AndroidScheduleBackend.exactAlarmSettingsIntent(context)) }
            },
            onWithout = { askExact = false },
        )
    }

    val updateUi by session.update.state.collectAsStateWithLifecycle()
    (updateUi as? HermesUpdateUi.Confirm)?.let { ask ->
        HermesUpdateDialog(ask, onUpdate = { session.update.confirm() }, onCancel = { session.update.cancel() })
    }

    if (confirmRestart) {
        AlertDialog(
            onDismissRequest = { confirmRestart = false },
            title = { Text(stringResource(R.string.main_restart_title)) },
            text = { Text(stringResource(R.string.main_restart_text)) },
            confirmButton = { TextButton(onClick = { confirmRestart = false; session.restart.start() }) { Text(stringResource(R.string.main_restart_confirm), color = KiroColors.Danger) } },
            dismissButton = { TextButton(onClick = { confirmRestart = false }) { Text(stringResource(R.string.ui_cancel)) } },
        )
    }

    if (showModel && modelConfirmation == null) {
        ModelSheet(
            contact = contact, catalogState = catalogState, selection = screen.shownSelection, pendingNote = screen.modelWaiting,
            onPickModel = { o -> scope.launch { controller.pickModel(o) } },
            onPickEffort = { e -> scope.launch { controller.pickEffort(e) } },
            onRefresh = { scope.launch { controller.loadCatalog(force = true) } },
            onDismiss = { showModel = false },
        )
    }

    if (modelConfirmation != null) {
        val decline = { controller.declineModelPick(modelConfirmation) }
        AlertDialog(
            onDismissRequest = decline,
            title = { Text(stringResource(R.string.model_mutation_confirm_title, modelConfirmation.option.name.text())) },
            text = { Text(modelConfirmation.reason, Modifier.verticalScroll(rememberScrollState())) },
            confirmButton = {
                TextButton(onClick = { scope.launch { controller.confirmModelPick(modelConfirmation) } }) {
                    Text(stringResource(R.string.model_mutation_confirm))
                }
            },
            dismissButton = { TextButton(onClick = decline) { Text(stringResource(R.string.ui_cancel)) } },
        )
    }

    if (showSettings) {
        var lockOn by remember { mutableStateOf(container.settings.lockEnabled) }
        var pushOn by remember { mutableStateOf(container.settings.pushEnabled) }
        var pushPort by remember { mutableStateOf(container.settings.pushPort) }
        var ntfyUrl by remember { mutableStateOf(container.settings.ntfyUrl) }
        var pushTopic by remember { mutableStateOf(container.settings.pushTopic) }
        var pushActionTopic by remember { mutableStateOf(container.settings.pushActionTopic) }
        var assistantName by remember { mutableStateOf(container.settings.assistantName) }
        var agentsAll by remember { mutableStateOf(container.settings.agentsAll) }
        var actionsOn by remember { mutableStateOf(container.settings.actionsEnabled) }
        var actionsDirect by remember { mutableStateOf(container.settings.actionsDirect) }
        var speechMode by remember { mutableStateOf(container.settings.speechMode) }
        var speechModelId by remember { mutableStateOf(container.settings.speechModelId) }
        var speechSilence by remember { mutableStateOf(container.settings.speechSilenceMs) }
        var liveChoice by remember { mutableStateOf(container.settings.liveChoice()) }
        val speechStates by container.speechModels.states.collectAsStateWithLifecycle()
        val latencyLines by container.voiceLatency.lines.collectAsStateWithLifecycle()
        var wakeMode by remember { mutableStateOf(container.settings.wakeMode) }
        var wakeLocked by remember { mutableStateOf(container.settings.wakeWhenLocked) }
        var wakeThreshold by remember { mutableStateOf(container.settings.wakeThreshold) }
        val wakeState by container.wake.state.collectAsStateWithLifecycle()
        val falseStarts = container.settings.wakeFalseStarts
        val dndAccess = remember { AndroidPhone(context).dndAccessGranted() }
        val pushStatus by container.push.status.collectAsStateWithLifecycle()
        val notificationsAllowed = remember { NotificationManagerCompat.from(context).areNotificationsEnabled() }
        val wakeDiag = notificationsAllowed
        val lastMessage = remember(inboxItems) { container.pushState.lastMessageAtMs()?.let { Format.whenShort(it / 1000.0) } }
        // 0.12: the models and API keys pages. They belong to this visit and to the active server: a new visit, or another server (which
        // builds the whole screen anew), starts them again; nothing of them is stored. The scope ends with the visit.
        val adminScope = rememberCoroutineScope()
        val adminBackend = remember(session.serverId) { HttpServerAdmin(session.http) }
        val writeUnlock = remember(session.serverId) { WriteUnlock(context.findActivity() as FragmentActivity, lockEnabled = { container.settings.lockEnabled }) }
        val serverLabel = servers.firstOrNull { it.id == session.serverId }?.label.orEmpty().ifBlank { session.baseUrl }
        val modelsCtl = remember(adminBackend) { ModelsController(adminScope, adminBackend, writeUnlock.gate) }
        val keysCtl = remember(adminBackend) { KeysController(adminScope, adminBackend, writeUnlock.gate) }
        // 0.14: the voice of each agent. Same rules as the models page: one server (this session's), thrown away with the visit, the write
        // asks the lock first, and a server switch while it waits sends nothing (`stillActive`). The Edge list is fetched by the phone itself
        // and kept in memory only; the sample goes through the agent's own speak-stream (`?profile=`).
        val edgeVoices = remember { EdgeVoiceList() }
        val voiceCtl = remember(session.serverId) {
            VoiceController(
                adminScope, HttpVoiceBackend(session.http), edgeVoices, writeUnlock.gate, stillActive = { container.activeId == session.serverId },
                sampler = SpeakerVoiceSampler { profile -> StreamingSpeaker(adminScope, { WsSpeakConnection.open(session.http, profile) }, { AudioTrackOut(context.applicationContext) }) },
            )
        }
        var chatOffer by remember(session.serverId) { mutableStateOf(hub.chatOffer()) }
        val settingsAgents = Contacts.all
        androidx.compose.runtime.LaunchedEffect(voiceCtl, connected, settingsAgents.map { it.profile }) {
            if (connected) voiceCtl.load(settingsAgents.map { it.profile })
        }
        androidx.compose.runtime.LaunchedEffect(modelsCtl, connected, settingsAgents.map { it.profile }) {
            if (connected) modelsCtl.load(settingsAgents.map { it.profile })
        }
        androidx.compose.runtime.LaunchedEffect(keysCtl, connected) { if (connected) keysCtl.load() }
        val providerSignIn = session.providerSignIn
        val oauth by providerSignIn.state.collectAsStateWithLifecycle()
        LaunchedEffect(providerSignIn, oauth.outcome, connected) {
            if (connected && oauth.outcome == OAuthOutcome.Approved) {
                modelsCtl.load(settingsAgents.map { it.profile })
                keysCtl.load()
            }
        }
        Box(Modifier.fillMaxSize().background(KiroColors.Ground)) {
        SettingsScreen(
            online = connected,
            startAt = if (oauth.profile != null) SettingsDest.ProviderSignIn else SettingsDest.Main,
            models = ModelsPageUi(serverLabel, settingsAgents, modelsCtl, chatOffer = chatOffer, onChatOffer = { o -> hub.setChatOffer(o); chatOffer = o }),
            keys = KeysPageUi(serverLabel, settingsAgents, keysCtl),
            providerSignIn = ProviderSignInUi(providerSignIn, serverLabel, settingsAgents, selected, writeUnlock.freshGate,
                temporarilyLocked = { container.lock.locked.value }),
            voiceChoice = VoiceChoiceUi(settingsAgents, voiceCtl, SpeechLanguage.code(), stringResource(R.string.st_tts_sample)),
            serverUrl = session.baseUrl, username = container.settings.username, lockEnabled = lockOn,
            lockAvailable = remember { BiometricGate.available(context) }, version = BuildConfig.VERSION_NAME,
            onLockChange = { lockOn = it; container.settings.lockEnabled = it; container.lock.settingChanged() },
            onLogout = { showSettings = false; container.logout() },
            onDismiss = { showSettings = false },
            servers = ServersEntry(servers.firstOrNull { it.id == session.serverId }?.label.orEmpty(), servers.size) { showSettings = false; showServers = true },
            chat = ChatDisplaySettingsUi(showToolCalls, { on -> showToolCalls = on; container.settings.showToolCalls = on }, showServerNotices, { on -> showServerNotices = on; container.settings.showServerNotices = on }),
            scheduled = ScheduledSettingsUi(scheduledAll.size, exactAllowed) { showSettings = false; showScheduled = true },
            speech = SpeechSettingsUi(
                mode = speechMode, modelId = speechModelId, silenceMs = speechSilence, states = speechStates, latencyLines = latencyLines,
                onMode = { m ->
                    speechMode = m; container.settings.speechMode = m
                    // Picking "Lokal" is the wish for the model: it comes down at once (also after an earlier stop).
                    if (m == SpeechMode.LOCAL) { container.settings.speechAutoDownload = true; container.speechModels.ensure(SpeechModels.byId(speechModelId) ?: SpeechModels.default) }
                },
                onModel = { m -> speechModelId = m.id; container.settings.speechModelId = m.id },
                onSilence = { ms -> speechSilence = ms; container.settings.speechSilenceMs = ms },
                onDownload = { m -> speechModelId = m.id; container.settings.speechModelId = m.id; container.settings.speechAutoDownload = true; container.speechModels.download(m) },
                onModelMissing = { m -> if (AutoDownload.wanted(container.settings.speechMode, container.settings.speechAutoDownload)) container.speechModels.ensure(m) },
                // A stop or a delete is the user's word: nothing comes down by itself until "Laden" or "Lokal" is picked again.
                onCancel = { container.settings.speechAutoDownload = false; container.speechModels.cancelDownload() },
                onDelete = { m -> container.settings.speechAutoDownload = false; container.speechModels.delete(m) },
                onClearLatency = { container.voiceLatency.clear() },
            ),
            liveModel = LiveModelSettingsUi(
                catalogState = catalogState, choice = liveChoice,
                onPickModel = { o -> container.settings.setLiveModel(o); liveChoice = container.settings.liveChoice() },
                onPickEffort = { e -> container.settings.liveEffort = e; liveChoice = container.settings.liveChoice() },
                onRefresh = { scope.launch { controller.loadCatalog(force = true) } },
            ),
            agents = AgentSettingsUi(
                assistantName = assistantName, showAll = agentsAll,
                onAssistantName = { n -> container.settings.assistantName = n; assistantName = container.settings.assistantName; container.agentsSettingsChanged() },
                onShowAll = { on -> agentsAll = on; container.settings.agentsAll = on; container.agentsSettingsChanged() },
            ),
            push = PushSettingsUi(
                enabled = pushOn, port = pushPort,
                ntfyUrl = ntfyUrl, topic = pushTopic, actionTopic = pushActionTopic,
                onNtfyUrl = { u ->
                    // Blank = the server's own host with the port; anything else must be a usable address (https, or plain http to a private one).
                    val clean = if (u.isBlank()) "" else Settings.normalizeServerUrl(u).orEmpty()
                    ntfyUrl = clean; container.settings.ntfyUrl = clean; container.push.restart()
                },
                onTopic = { t -> container.settings.pushTopic = t; pushTopic = container.settings.pushTopic; container.push.restart() },
                onActionTopic = { t -> container.settings.pushActionTopic = t; pushActionTopic = container.settings.pushActionTopic; container.push.restart() },
                statusLine = PushStatusText.settingsLine(pushStatus, pushOn, lastMessage),
                notificationsAllowed = notificationsAllowed,
                onEnabled = { on ->
                    pushOn = on
                    container.settings.pushEnabled = on
                    if (on) PushService.start(context) else PushService.stop(context)
                },
                onPort = { p ->
                    pushPort = p
                    container.settings.pushPort = p
                    container.push.restart()
                },
                onOpenBatterySettings = { openBatterySettings(context) },
                onOpenNotificationSettings = { openNotificationSettings(context) },
            ),
            actions = ActionSettingsUi(
                enabled = actionsOn, direct = actionsDirect, dndAccess = dndAccess, pushOff = !pushOn,
                onEnabled = { actionsOn = it; container.setPhoneActions(session.serverId, it) },
                onDirect = { actionsDirect = it; container.settings.actionsDirect = it },
                onOpenDndSettings = { openDndAccessSettings(context) },
            ),
            wake = WakeSettingsUi(
                enabled = wakeOn, mode = wakeMode, whenLocked = wakeLocked, threshold = wakeThreshold,
                statusLine = WakeStatusText.settingsLine(wakeState, wakeOn), falseStarts = falseStarts,
                onEnabled = { on ->
                    if (!on) { wakeOn = false; container.wake.turnOff() }
                    else if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                        wakeOn = true; container.wake.enable()
                    } else {
                        wakeOn = true
                        askMicForWake.launch(Manifest.permission.RECORD_AUDIO)
                    }
                },
                onMode = { wakeMode = it; container.settings.wakeMode = it; container.wake.settingsChanged() },
                onWhenLocked = { wakeLocked = it; container.settings.wakeWhenLocked = it },
                onThreshold = { wakeThreshold = it; container.settings.wakeThreshold = it; container.wake.settingsChanged() },
                onOpenBatterySettings = { openBatterySettings(context) },
                diagnosis = container.wake.diagnose(notificationsAllowed),
                onFix = { fix ->
                    when (fix) {
                        WakeFix.MIC_PERMISSION -> openAppDetails(context)
                        WakeFix.NOTIFICATIONS -> openNotificationSettings(context)
                        WakeFix.RETRY -> container.wake.enable()
                        WakeFix.RESUME -> container.wake.enable()
                        WakeFix.ALWAYS_MODE -> { wakeMode = app.kiro.wake.WakeMode.ALWAYS; container.settings.wakeMode = wakeMode; container.wake.settingsChanged() }
                    }
                },
                onTest = {
                    if (container.talk.active) scope.launch { snackbar.showSnackbar(Lang.s(R.string.main_test_later)) }
                    else { showSettings = false; showWakeTest = true }
                },
            ),
            assist = AssistSettingsUi(onOpenAssistantSettings = { openFirst(context, AssistIntents.settingsIntents(context), Lang.s(R.string.main_settings_unavailable)) }),
            updates = UpdateUi(
                installed = BuildConfig.VERSION_NAME, state = updateState, lastCheckAtMs = lastUpdateCheck,
                onCheck = { updateDeferred = false; container.updates.checkNow() },
                onInstall = { updateDeferred = true; container.updates.let { u -> if (updateState is UpdateState.Ready) u.install() else u.downloadAndInstall() } },
                onCancel = { container.updates.cancel() },
                autoInstall = autoInstall,
                onAutoInstall = { on -> autoInstall = on; container.settings.autoInstall = on; container.updates.autoInstallChanged() },
            ),
        )
        }
    }
}

/** App info: the page with "Berechtigungen" (microphone). */
private fun openAppDetails(context: Context) {
    openFirst(context, listOf(Intent(AndroidSettings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))), Lang.s(R.string.main_settings_unavailable))
}

/** The page where the user allows "Nicht stören" for Kiro; the app info if the phone has no such page. */
private fun openDndAccessSettings(context: Context) {
    val tries = listOf(
        Intent(AndroidSettings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS),
        Intent(AndroidSettings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}")),
    )
    openFirst(context, tries, Lang.s(R.string.main_settings_unavailable))
}

/** App info (Akku → "Nicht eingeschränkt"); the list of battery-optimised apps if the device has no such page. */
private fun openBatterySettings(context: Context) {
    val tries = listOf(
        Intent(AndroidSettings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}")),
        Intent(AndroidSettings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
    )
    openFirst(context, tries, Lang.s(R.string.main_battery_settings_unavailable))
}

private fun openNotificationSettings(context: Context) {
    val tries = listOf(
        Intent(AndroidSettings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(AndroidSettings.EXTRA_APP_PACKAGE, context.packageName),
        Intent(AndroidSettings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}")),
    )
    openFirst(context, tries, Lang.s(R.string.main_settings_unavailable))
}

/** No resolveActivity pre-check (package visibility makes it lie): try in order, report only if all fail. */
private fun openFirst(context: Context, intents: List<Intent>, failure: String) {
    for (i in intents) {
        try {
            context.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return
        } catch (e: Exception) {
            // next one
        }
    }
    Toast.makeText(context, failure, Toast.LENGTH_LONG).show()
}

/** "Hey Kiro" needs the microphone: the switch stays off after a refusal. */
private suspend fun micRefusedForWake(context: Context, snackbar: SnackbarHostState) {
    val r = snackbar.showSnackbar(
        Lang.s(R.string.main_mic_wake_refused),
        actionLabel = Lang.s(R.string.home_menu_settings),
        duration = androidx.compose.material3.SnackbarDuration.Long,
    )
    if (r == SnackbarResult.ActionPerformed) openFirst(context, listOf(Intent(AndroidSettings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))), Lang.s(R.string.main_settings_unavailable))
}

/** The microphone permission was refused: say why it is needed, and offer the Android settings (a second refusal is silent). */
private suspend fun micRefused(context: Context, snackbar: SnackbarHostState) {
    val r = snackbar.showSnackbar(
        Lang.s(R.string.main_mic_refused),
        actionLabel = Lang.s(R.string.home_menu_settings),
        duration = androidx.compose.material3.SnackbarDuration.Long,
    )
    if (r == SnackbarResult.ActionPerformed) {
        try {
            context.startActivity(
                Intent(AndroidSettings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        } catch (e: Exception) {
            Toast.makeText(context, Lang.s(R.string.main_settings_unavailable), Toast.LENGTH_LONG).show()
        }
    }
}

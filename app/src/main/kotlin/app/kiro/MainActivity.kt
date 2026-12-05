package app.kiro

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Settings as AndroidSettings
import androidx.compose.material3.SnackbarResult
import androidx.core.content.ContextCompat
import app.kiro.ui.TalkMode
import app.kiro.voice.TalkIntent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.FileProvider
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.kiro.attach.AttachmentTooLarge
import app.kiro.lock.BiometricGate
import app.kiro.protocol.ChatItem
import app.kiro.protocol.ConnectionState
import app.kiro.protocol.chipText
import app.kiro.ui.ChatActions
import app.kiro.ui.ChatScreen
import app.kiro.ui.ConnectionBanner
import app.kiro.ui.ContactBar
import app.kiro.ui.KiroColors
import app.kiro.ui.KiroTheme
import app.kiro.ui.LockScreen
import app.kiro.ui.LoginScreen
import app.kiro.ui.ModelSheet
import app.kiro.ui.SessionsSheet
import app.kiro.ui.SettingsSheet
import kotlinx.coroutines.launch
import java.io.File
import java.util.UUID

class MainActivity : FragmentActivity() {
    private var requestedProfile by mutableStateOf<String?>(null)

    /** Shortcut / quick-settings tile asked for the talk mode; stays pending behind the app lock until it can start. */
    private var requestedTalk by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        requestedProfile = Contacts.sanitize(intent?.getStringExtra(EXTRA_PROFILE))
        // Only a fresh start counts: a rotation re-delivers the old intent and must not reopen the microphone.
        if (savedInstanceState == null && TalkIntent.isTalk(intent)) requestedTalk = true
        val container = (application as KiroApplication).container
        TalkIntent.publishShortcut(applicationContext)
        setContent {
            KiroTheme {
                Box(Modifier.fillMaxSize().background(KiroColors.Ground)) {
                    AppRoot(container, this@MainActivity, requestedProfile, requestedTalk, { requestedTalk = false }) { requestedProfile = null }
                    CrashReportDialog()
                }
            }
        }
    }

    override fun onStop() {
        super.onStop()
        // A request that could not start (lock, login) must not open the microphone later without a fresh tap.
        requestedTalk = false
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    /** What an intent asks for: a contact (notification-style extra) and/or the talk mode (shortcut, tile). */
    internal fun handleIntent(intent: Intent) {
        requestedProfile = Contacts.sanitize(intent.getStringExtra(EXTRA_PROFILE))
        if (TalkIntent.isTalk(intent)) requestedTalk = true
    }

    companion object {
        const val EXTRA_PROFILE = "app.kiro.PROFILE"

        fun intentFor(context: Context, profile: String) =
            Intent(context, MainActivity::class.java).putExtra(EXTRA_PROFILE, profile).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
    }
}

@Composable
fun AppRoot(
    container: AppContainer,
    activity: FragmentActivity,
    requestedProfile: String?,
    requestedTalk: Boolean,
    onTalkHandled: () -> Unit,
    onRequestHandled: () -> Unit,
) {
    val auth by container.auth.collectAsStateWithLifecycle()
    val locked by container.lock.locked.collectAsStateWithLifecycle()
    val session by container.session.collectAsStateWithLifecycle()
    when (val a = auth) {
        AuthState.Checking -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator(color = KiroColors.Orange) }
        is AuthState.SignedOut -> LoginScreen(
            initialServer = container.settings.serverUrl,
            initialUser = container.settings.username,
            notice = a.message,
        ) { server, user, pw -> container.login(server, user, pw) }
        AuthState.SignedIn -> {
            val canLock = remember { BiometricGate.available(activity) }
            if (locked && container.settings.lockEnabled && !canLock) container.lock.unlock() // never lock out a phone without a screen lock
            if (locked && container.settings.lockEnabled && canLock) {
                var hint by remember { mutableStateOf<String?>(null) }
                fun ask() = BiometricGate.prompt(activity, onSuccess = { container.lock.unlock() }, onFail = { hint = it })
                LaunchedEffect(Unit) { ask() }
                LockScreen(onUnlock = { ask() }, hint = hint)
            } else {
                session?.let { HomeRoot(container, it, requestedProfile, requestedTalk, onTalkHandled, onRequestHandled) }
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
    onRequestHandled: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val hub = session.hub
    var selected by rememberSaveable { mutableStateOf(container.settings.selectedContact) }
    // Not saveable on purpose: after process death or rotation the microphone never reopens without a fresh tap.
    var talking by remember { mutableStateOf(false) }
    val snackbar = remember { SnackbarHostState() }

    // Talk mode: the microphone permission is asked for at the first tap, with an explanation when it is refused.
    val askMic = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) talking = true else scope.launch { micRefused(context, snackbar) }
    }
    fun startTalk() {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) talking = true
        else askMic.launch(Manifest.permission.RECORD_AUDIO)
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
    LaunchedEffect(selected) {
        container.settings.selectedContact = selected
        hub.ensureOpen(selected)
    }

    val contact = Contacts.byProfile(selected)
    val controller = hub.controller(selected)
    val screen by controller.state.collectAsStateWithLifecycle()
    val draft by hub.draft(selected).collectAsStateWithLifecycle()
    val connection by session.client.state.collectAsStateWithLifecycle()
    val busyStates = Contacts.all.map { hub.controller(it.profile).state.collectAsStateWithLifecycle() }
    val busy = Contacts.all.filterIndexed { i, _ -> busyStates[i].value.chat.running }.map { it.profile }.toSet()

    var showHistory by remember { mutableStateOf(false) }
    var showSettings by remember { mutableStateOf(false) }
    var showModel by remember { mutableStateOf(false) }

    // Model catalogue: once per app start as soon as there is a connection (the chip of a new chat needs the profile default).
    val catalogState by controller.catalog.collectAsStateWithLifecycle()
    val connected = connection is ConnectionState.Connected
    LaunchedEffect(selected, connected) { if (connected) controller.loadCatalog() }
    LaunchedEffect(screen.modelNotice) {
        screen.modelNotice?.let { snackbar.showSnackbar(it); controller.dismissModelNotice() }
    }

    fun stageAll(uris: List<Uri>) {
        scope.launch {
            for (u in uris) {
                try {
                    hub.addAttachment(selected, container.attachments.stage(u))
                } catch (e: AttachmentTooLarge) {
                    Toast.makeText(context, e.message, Toast.LENGTH_LONG).show()
                } catch (e: Exception) {
                    Toast.makeText(context, "Datei konnte nicht gelesen werden", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    val pickImage = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(5)) { uris -> stageAll(uris) }
    val pickFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris -> stageAll(uris) }
    var cameraFile by remember { mutableStateOf<File?>(null) }
    val camera = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        val f = cameraFile
        cameraFile = null
        if (ok && f != null && f.length() > 0) hub.addAttachment(selected, container.attachments.adopt(f, "image/jpeg")) else f?.delete()
    }

    fun send() {
        val d = draft
        val text = d.text
        if (text.isBlank() && d.attachments.isEmpty()) return
        hub.clearDraft(selected)
        scope.launch {
            val out = try {
                d.attachments.map { container.attachments.toOutgoing(it) }
            } catch (e: Exception) {
                Toast.makeText(context, "Anhang konnte nicht vorbereitet werden", Toast.LENGTH_LONG).show()
                hub.setDraftText(selected, text)
                d.attachments.forEach { hub.addAttachment(selected, it) }
                return@launch
            }
            controller.send(text, out)
            d.attachments.forEach { container.attachments.cleanup(it) }
        }
    }

    val actions = ChatActions(
        onSend = ::send,
        onStop = { scope.launch { controller.interrupt() } },
        onSteer = {
            val t = draft.text
            hub.setDraftText(selected, "")
            scope.launch { controller.steer(t) }
        },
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
    )

    Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize()) {
            ContactBar(
                selected = selected, busy = busy, onSelect = { selected = it },
                onHistory = { showHistory = true },
                onNewChat = { hub.openSession(selected, null) },
                onReload = { scope.launch { controller.reload() } },
                onSettings = { showSettings = true },
            )
            ConnectionBanner(connection) { session.client.nudge() }
            ChatScreen(contact, screen, draft, container.media, actions, Modifier.weight(1f), modelChip = screen.chipText(catalogState.catalog))
        }
        SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(bottom = 76.dp))
        if (talking) {
            TalkMode(container, session, contact) { notice ->
                talking = false
                if (notice != null) scope.launch { snackbar.showSnackbar(notice) }
            }
        }
    }

    if (showModel) {
        ModelSheet(
            contact = contact, catalogState = catalogState, selection = screen.shownSelection, pendingNote = screen.pending != null,
            onPickModel = { o -> scope.launch { controller.pickModel(o) } },
            onPickEffort = { e -> scope.launch { controller.pickEffort(e) } },
            onRefresh = { scope.launch { controller.loadCatalog(force = true) } },
            onDismiss = { showModel = false },
        )
    }

    if (showHistory) {
        SessionsSheet(
            contact = contact, rows = hub.sessions(selected).collectAsStateWithLifecycle().value, currentId = screen.sessionId,
            onRefresh = { hub.refreshSessions(selected) },
            onOpen = { id -> showHistory = false; hub.openSession(selected, id) },
            onNew = { showHistory = false; hub.openSession(selected, null) },
            onDismiss = { showHistory = false },
        )
    }
    if (showSettings) {
        var lockOn by remember { mutableStateOf(container.settings.lockEnabled) }
        SettingsSheet(
            serverUrl = session.baseUrl, username = container.settings.username, lockEnabled = lockOn,
            lockAvailable = remember { BiometricGate.available(context) }, version = BuildConfig.VERSION_NAME,
            onLockChange = { lockOn = it; container.settings.lockEnabled = it; container.lock.settingChanged() },
            onLogout = { showSettings = false; container.logout() },
            onDismiss = { showSettings = false },
        )
    }
}

/** The microphone permission was refused: say why it is needed, and offer the Android settings (a second refusal is silent). */
private suspend fun micRefused(context: Context, snackbar: SnackbarHostState) {
    val r = snackbar.showSnackbar(
        "Zum Sprechen braucht Kiro das Mikrofon. Es ist nur offen, solange der Gesprächsmodus zu sehen ist.",
        actionLabel = "Einstellungen",
        duration = androidx.compose.material3.SnackbarDuration.Long,
    )
    if (r == SnackbarResult.ActionPerformed) {
        try {
            context.startActivity(
                Intent(AndroidSettings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        } catch (e: Exception) {
            Toast.makeText(context, "Die Einstellungen lassen sich nicht öffnen", Toast.LENGTH_LONG).show()
        }
    }
}

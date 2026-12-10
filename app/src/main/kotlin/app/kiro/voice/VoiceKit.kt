package app.kiro.voice

import android.content.Context
import android.content.Intent
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import app.kiro.AppSession
import app.kiro.MainActivity
import app.kiro.R
import app.kiro.i18n.Lang
import app.kiro.protocol.ChatController
import app.kiro.protocol.ChatScreenState
import app.kiro.protocol.VoiceTurn
import app.kiro.protocol.WsSpeakConnection
import app.kiro.data.Settings
import app.kiro.voice.local.EnergySpeechDetector
import app.kiro.voice.local.AutoDownload
import app.kiro.voice.local.FailoverListener
import app.kiro.voice.local.ListenerChoice
import app.kiro.voice.local.ListenerKind
import app.kiro.voice.local.LocalAsr
import app.kiro.voice.local.LocalListener
import app.kiro.voice.local.ModelStore
import app.kiro.voice.local.SherpaDecoder
import app.kiro.voice.local.SherpaSpeechDetector
import app.kiro.voice.local.SpeechMode
import app.kiro.voice.local.SpeechModel
import app.kiro.voice.local.SpeechModels
import app.kiro.voice.local.UtteranceEndpointer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow

/** The two device-facing halves of the talk mode for one signed-in session. */
class VoiceKit(val listener: VoiceListener, val speaker: Speaker, val bargeDetector: BargeDetector? = null)

/** What the talk mode needs from the app to listen with the model on the phone (0.9). Null deps: the old order, as before. */
class LocalSpeechDeps(
    val settings: Settings,
    val store: ModelStore,
    val latency: VoiceLatencyLog,
    /** Called when a talk starts with local recognition wanted but the model missing: the app starts the download (this talk uses Android's recognizer). */
    val onModelMissing: (SpeechModel) -> Unit = {},
)

/** Builds the real thing; tests replace [app.kiro.AppContainer.voiceFactory] with fakes. */
object AndroidVoice {
    fun kit(context: Context, session: AppSession, scope: CoroutineScope, deps: LocalSpeechDeps? = null): VoiceKit {
        val app = context.applicationContext
        val androidAvailable = OnDeviceListener.available(app)
        val silence = { UtteranceEndpointer.clampSilence(deps?.settings?.speechSilenceMs ?: UtteranceEndpointer.DEFAULT_SILENCE_MS) }
        fun server(): VoiceListener = RecordingListener(
            scope, { wav -> session.http.transcribe(wav) }, { AudioRecordSource() },
            endpointer = { Endpointer(silenceMs = silence()) },
        )
        fun android(): VoiceListener = if (androidAvailable) OnDeviceListener(app, silenceMs = silence) else server()

        val model = deps?.let { SpeechModels.byId(it.settings.speechModelId) }
        val localReady = model != null && deps.store.isReady(model)
        val mode = deps?.settings?.speechMode ?: SpeechMode.LOCAL
        val kind = ListenerChoice.choose(mode, localReady, androidAvailable)
        if (deps != null && model != null && AutoDownload.atTalkStart(mode, deps.settings.speechAutoDownload, modelKnown = true, localReady = localReady)) runCatching { deps.onModelMissing(model) }
        val listener: VoiceListener = when (kind) {
            ListenerKind.LOCAL -> FailoverListener(
                LocalListener(
                    scope, LocalAsr({ SherpaDecoder.create(model!!, deps!!.store) }), { AudioRecordSource() },
                    detector = { SherpaSpeechDetector.create(app.assets) ?: EnergySpeechDetector() },
                    silenceMs = silence,
                    onTiming = { t -> deps!!.latency.local(t) },
                ),
                fallback = { android() },
            )
            ListenerKind.ANDROID -> android()
            ListenerKind.SERVER_RECORDING -> server()
        }
        val speaker = StreamingSpeaker(scope, { WsSpeakConnection.open(session.http) }, { AudioTrackOut(app) })
        return VoiceKit(listener, speaker, AndroidBargeDetector())
    }
}

/**
 * The chat of one contact as the talk mode sees it: spoken turns go in with `voice_turn`, nothing else changes.
 * [locked]: the phone is locked or the app's fingerprint lock would ask (a conversation by "Hey Kiro" with "Auch bei
 * gesperrtem Handy", or one that runs on after the screen went off). Then nothing that sounds like a restart of the server
 * may go out: see [SpokenRestart]. Everything else passes (voice has no login: that is said openly in the settings).
 */
class ControllerVoiceChat(private val controller: ChatController, locked: () -> Boolean = { false }) : VoiceChat by LockGuardedChat(object : VoiceChat {
    override val state: StateFlow<ChatScreenState> get() = controller.state
    override suspend fun sendVoice(text: String, interrupted: Boolean): Boolean =
        controller.send(text, emptyList(), VoiceTurn(interrupted = interrupted))

    override suspend fun interrupt() = controller.interrupt()
}, locked)

/**
 * Refuses a spoken line that is, or sounds like, a (re)start of the server while the device or the app is locked; everything
 * else passes. The recognizer never writes a leading "/", it writes the words ("slash restart", "Neustart"), so the check
 * is on the normalized words, see [SpokenRestart.matches]. A refused line returns false, nothing is sent.
 */
class LockGuardedChat(private val inner: VoiceChat, private val locked: () -> Boolean) : VoiceChat by inner {
    override suspend fun sendVoice(text: String, interrupted: Boolean): Boolean {
        if (locked() && SpokenRestart.matches(text)) return false
        return inner.sendVoice(text, interrupted)
    }
}

/** Recognises "restart"-like speech (English, German, Spanish) after normalizing: lower case, no accents or punctuation, single spaces. */
object SpokenRestart {
    fun normalize(text: String): String =
        java.text.Normalizer.normalize(text.lowercase(java.util.Locale.ROOT), java.text.Normalizer.Form.NFD)
            .replace(Regex("\\p{M}+"), "")
            .replace("ß", "ss")
            .replace(Regex("[^a-z0-9/ ]+"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()

    /**
     * A line that starts with "/" (a command typed or spoken as such), or contains "restart" / "neustart" / "neu start..."
     * ("neu starten", "neu gestartet"), or names the gateway together with "neu" or "start". Deliberately broad: on a locked
     * device a refused sentence costs one repeat after unlocking, a restart by a stranger costs the server.
     */
    fun matches(text: String): Boolean {
        val n = normalize(text)
        if (n.isEmpty()) return false
        if (n.startsWith("/")) return true
        if ("restart" in n || "neustart" in n || "neu start" in n || "neu gestart" in n) return true
        // Spanish (0.9.12): "reinicia el servidor", "reiniciar", "reinicio" (accents are gone after normalizing).
        if ("reinici" in n) return true
        // "starte das gateway neu", "starte den server neu", "gateway neu starten": the verb may stand before its object.
        val restartVerb = Regex("\\bstart(e|et|en)?\\b").containsMatchIn(n) && Regex("\\bneu\\b").containsMatchIn(n)
        if (restartVerb && Regex("\\b(gateway|server|system|dich|kiro|hermes)\\b").containsMatchIn(n)) return true
        return false
    }
}

/** Entry from the launcher shortcut and the quick-settings tile: the Kiro chat, straight into the talk mode. */
object TalkIntent {
    const val ACTION = "app.kiro.action.TALK"

    fun create(context: Context): Intent =
        Intent(context, MainActivity::class.java).setAction(ACTION).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)

    fun isTalk(intent: Intent?): Boolean = intent?.action == ACTION

    /**
     * Long press on the launcher icon → "Talk to Kiro". Dynamic, so the package is right for debug builds too. The labels are
     * resolved here with the app language, so this can be called again after a language switch (`Lang.addListener`).
     */
    fun publishShortcut(context: Context) {
        try {
            val info = ShortcutInfoCompat.Builder(context, "talk")
                .setShortLabel(Lang.s(R.string.shortcut_talk_short))
                .setLongLabel(Lang.s(R.string.shortcut_talk_long))
                .setIcon(IconCompat.createWithResource(context, R.drawable.ic_shortcut_talk))
                .setIntent(create(context))
                .build()
            ShortcutManagerCompat.setDynamicShortcuts(context, listOf(info))
        } catch (t: Throwable) {
            // a missing shortcut is not worth a crash
        }
    }
}

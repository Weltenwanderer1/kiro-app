package app.kiro.voice

import android.content.Context
import android.content.Intent
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import app.kiro.AppSession
import app.kiro.MainActivity
import app.kiro.R
import app.kiro.protocol.ChatController
import app.kiro.protocol.ChatScreenState
import app.kiro.protocol.VoiceTurn
import app.kiro.protocol.WsSpeakConnection
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow

/** The two device-facing halves of the talk mode for one signed-in session. */
class VoiceKit(val listener: VoiceListener, val speaker: Speaker, val bargeDetector: BargeDetector? = null)

/** Builds the real thing; tests replace [app.kiro.AppContainer.voiceFactory] with fakes. */
object AndroidVoice {
    fun kit(context: Context, session: AppSession, scope: CoroutineScope): VoiceKit {
        val app = context.applicationContext
        val listener: VoiceListener =
            if (OnDeviceListener.available(app)) OnDeviceListener(app)
            else RecordingListener(scope, { wav -> session.http.transcribe(wav) }, { AudioRecordSource() })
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

/** Recognises "restart"-like speech after normalizing: lower case, no accents or punctuation, single spaces. */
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

    /** Long press on the launcher icon → "Mit Kiro sprechen". Dynamic, so the package is right for debug builds too. */
    fun publishShortcut(context: Context) {
        try {
            val info = ShortcutInfoCompat.Builder(context, "talk")
                .setShortLabel(context.getString(R.string.shortcut_talk_short))
                .setLongLabel(context.getString(R.string.shortcut_talk_long))
                .setIcon(IconCompat.createWithResource(context, R.drawable.ic_shortcut_talk))
                .setIntent(create(context))
                .build()
            ShortcutManagerCompat.setDynamicShortcuts(context, listOf(info))
        } catch (t: Throwable) {
            // a missing shortcut is not worth a crash
        }
    }
}

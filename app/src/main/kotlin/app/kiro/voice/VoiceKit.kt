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
 * [locked]: the phone is locked (a conversation by "Hey Kiro" with "Auch bei gesperrtem Handy"). Then no spoken line may
 * be a command: whatever the recognizer heard that starts with "/" (such as `/restart`) is refused until the phone is unlocked.
 */
class ControllerVoiceChat(private val controller: ChatController, locked: () -> Boolean = { false }) : VoiceChat by LockGuardedChat(object : VoiceChat {
    override val state: StateFlow<ChatScreenState> get() = controller.state
    override suspend fun sendVoice(text: String, interrupted: Boolean): Boolean =
        controller.send(text, emptyList(), VoiceTurn(interrupted = interrupted))

    override suspend fun interrupt() = controller.interrupt()
}, locked)

/** Refuses spoken slash commands (such as `/restart`) while the phone is locked; everything else passes. */
class LockGuardedChat(private val inner: VoiceChat, private val locked: () -> Boolean) : VoiceChat by inner {
    override suspend fun sendVoice(text: String, interrupted: Boolean): Boolean {
        if (text.trimStart().startsWith("/") && locked()) return false
        return inner.sendVoice(text, interrupted)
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

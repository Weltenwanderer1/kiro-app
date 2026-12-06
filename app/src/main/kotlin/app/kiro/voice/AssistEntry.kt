package app.kiro.voice

import android.content.Context
import android.content.Intent
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.Settings as AndroidSettings
import android.view.KeyEvent

/**
 * Kiro as "Digitaler Assistent" (0.7). Android sends `ACTION_ASSIST` for the side key (long press, when the phone's side key is
 * set to "Digitaler Assistent") and `ACTION_VOICE_COMMAND` for a long press on a Bluetooth headset. [app.kiro.MainActivity]
 * answers both with an intent filter; no `VoiceInteractionService` is needed for that (see docs/KWS-0.6.md, "Assistent-Taste").
 */
object AssistIntent {
    fun isAssist(intent: Intent?): Boolean = intent?.action == Intent.ACTION_ASSIST || intent?.action == Intent.ACTION_VOICE_COMMAND

    /** The Android pages to choose the assistant, most specific first; the caller tries them in order. */
    fun settingsIntents(context: Context): List<Intent> = listOf(
        Intent(AndroidSettings.ACTION_VOICE_INPUT_SETTINGS),
        Intent(AndroidSettings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS),
        Intent(AndroidSettings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}")),
    )
}

enum class AssistAction {
    /** Open the app in the talk mode. */
    TALK,

    /** Only unlock: the phone or the app lock asks first, and nothing starts by itself afterwards. */
    UNLOCK_ONLY,
}

/**
 * The same rule as "Hey Kiro" without "Auch bei gesperrtem Handy": a locked phone or an app lock that would ask means the
 * button only brings the unlock, never a conversation. The button has no setting that loosens this: it needs the screen anyway
 * (the activity is not shown over the lock screen), so nobody gets to talk to Kiro without unlocking.
 */
object AssistPolicy {
    fun decide(phoneLocked: Boolean, appNeedsUnlock: Boolean): AssistAction =
        if (phoneLocked || appNeedsUnlock) AssistAction.UNLOCK_ONLY else AssistAction.TALK
}

/** What a media button of a headset means while a conversation runs. */
object HeadsetKeys {
    /** A fresh press (not a held key, not the release) of a button that is "the" button of a headset. */
    fun isPress(keyCode: Int, action: Int, repeat: Int): Boolean =
        action == KeyEvent.ACTION_DOWN && repeat == 0 && keyCode in PLAY_KEYS

    /** The buttons we swallow while listening (also their release), so the music app does not start. */
    fun isOurs(keyCode: Int): Boolean = keyCode in PLAY_KEYS

    private val PLAY_KEYS = setOf(KeyEvent.KEYCODE_HEADSETHOOK, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE)
}

/** The headset's button during a conversation: a short press does what a tap on the talk screen does (interrupt / listen again). */
interface HeadsetButtons {
    /** Starts to hear the button; [onPress] runs on the main thread. Idempotent. */
    fun open(onPress: () -> Unit)
    fun close()
}

/**
 * A [MediaSession] that is active only while a conversation runs, so the headset button reaches Kiro and not a music app. It needs
 * no permission. Every callback is guarded: nothing a headset sends may crash the app.
 */
class AndroidHeadsetButtons(private val context: Context) : HeadsetButtons {
    private var session: MediaSession? = null

    override fun open(onPress: () -> Unit) {
        if (session != null) return
        try {
            val s = MediaSession(context.applicationContext, "kiro-voice")
            s.setCallback(object : MediaSession.Callback() {
                override fun onMediaButtonEvent(mediaButtonIntent: Intent): Boolean = try {
                    @Suppress("DEPRECATION")
                    val e = mediaButtonIntent.getParcelableExtra<KeyEvent>(Intent.EXTRA_KEY_EVENT)
                    if (e == null || !HeadsetKeys.isOurs(e.keyCode)) false
                    else {
                        if (HeadsetKeys.isPress(e.keyCode, e.action, e.repeatCount)) runCatching(onPress)
                        true
                    }
                } catch (t: Throwable) {
                    false
                }
            }, Handler(Looper.getMainLooper()))
            // A "playing" state is what makes the system send the button to this session and not to the last music app.
            s.setPlaybackState(
                PlaybackState.Builder().setActions(PlaybackState.ACTION_PLAY_PAUSE).setState(PlaybackState.STATE_PLAYING, 0L, 1f).build(),
            )
            s.isActive = true
            session = s
        } catch (t: Throwable) {
            session = null
        }
    }

    override fun close() {
        val s = session ?: return
        session = null
        runCatching { s.isActive = false }
        runCatching { s.release() }
    }
}

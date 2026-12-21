package app.kiro.voice

import app.kiro.protocol.VoiceSampler
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/**
 * 0.14 "Listen": speaks one fixed sentence through the ordinary speak-stream path of the agent ([speakerFor] builds the speaker
 * for a profile, like the talk mode does), so the owner hears exactly what a voice reply of that agent sounds like. Resolves true
 * when the sentence played to the end, false when the speaker failed; cancelling the caller silences it. Never throws.
 */
class SpeakerVoiceSampler(private val speakerFor: (String) -> Speaker) : VoiceSampler {
    override suspend fun play(profile: String, text: String): Boolean = suspendCancellableCoroutine { cont ->
        var session: SpeakerSession? = null
        fun settle(ok: Boolean) {
            if (cont.isActive) cont.resume(ok)
        }
        try {
            session = speakerFor(profile).open { e ->
                when (e) {
                    SpeakerEvent.Finished -> settle(true)
                    is SpeakerEvent.Failed -> settle(false)
                    SpeakerEvent.Started -> Unit
                }
            }
            session.feed(text)
            session.end()
        } catch (t: Throwable) {
            runCatching { session?.cancel() }
            settle(false)
        }
        cont.invokeOnCancellation { runCatching { session?.cancel() } }
    }
}

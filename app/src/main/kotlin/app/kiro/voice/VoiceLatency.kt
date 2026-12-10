package app.kiro.voice

import app.kiro.R
import app.kiro.i18n.Lang
import app.kiro.voice.local.LocalTiming
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * The stages of one spoken turn, in ms between consecutive milestones (null = that milestone did not happen, e.g. no sound).
 * The timings only; no text and no audio are kept.
 *
 *  1. [recognizeMs]   end of speech (recognizer says "Recognizing") → transcript ready
 *  2. [submitMs]      transcript → `prompt.submit` accepted by the gateway
 *  3. [firstTokenMs]  accepted → first text of the answer arrives
 *  4. [firstSentenceMs] first text → first sentence handed to the speech stream
 *  5. [firstSoundMs]  sentence handed over → first sound plays
 */
data class TurnTiming(
    val recognizeMs: Long?,
    val submitMs: Long?,
    val firstTokenMs: Long?,
    val firstSentenceMs: Long?,
    val firstSoundMs: Long?,
    val totalMs: Long?,
) {
    /** One line for the debug view and the log. */
    fun line(): String {
        fun f(label: String, v: Long?) = "$label ${v?.let { "$it ms" } ?: "–"}"
        return listOf(
            f(Lang.s(R.string.talk_latency_recognize), recognizeMs), f(Lang.s(R.string.talk_latency_send), submitMs),
            f(Lang.s(R.string.talk_latency_first_token), firstTokenMs), f(Lang.s(R.string.talk_latency_first_sentence), firstSentenceMs),
            f(Lang.s(R.string.talk_latency_first_sound), firstSoundMs), f(Lang.s(R.string.talk_latency_total), totalMs),
        ).joinToString(" · ")
    }
}

/** Collects the milestones of one turn. Each milestone counts once (the first time); [clock] is milliseconds. */
class VoiceTurnTrace(private val clock: () -> Long) {
    private var tEnd: Long? = null
    private var tHeard: Long? = null
    private var tSubmitted: Long? = null
    private var tToken: Long? = null
    private var tSentence: Long? = null
    private var tSound: Long? = null
    private var published = false

    fun speechEnded() { if (tEnd == null) tEnd = clock() }
    fun heard() { if (tHeard == null) tHeard = clock() }
    fun submitted() { if (tSubmitted == null) tSubmitted = clock() }
    fun firstToken() { if (tToken == null) tToken = clock() }
    fun firstSentence() { if (tSentence == null) tSentence = clock() }
    fun firstSound() { if (tSound == null) tSound = clock() }

    val hasSound: Boolean get() = tSound != null

    /** True exactly once: the caller that gets it publishes the timing. */
    fun claimPublish(): Boolean { if (published) return false; published = true; return true }

    fun timing(): TurnTiming {
        fun d(a: Long?, b: Long?) = if (a != null && b != null) (b - a).coerceAtLeast(0) else null
        val start = tEnd ?: tHeard
        val last = tSound ?: tSentence ?: tToken ?: tSubmitted
        return TurnTiming(
            recognizeMs = d(tEnd, tHeard),
            submitMs = d(tHeard, tSubmitted),
            firstTokenMs = d(tSubmitted, tToken),
            firstSentenceMs = d(tToken, tSentence),
            firstSoundMs = d(tSentence, tSound),
            totalMs = d(start, last),
        )
    }
}

/**
 * The last turns' timings and what the local recognizer cost, in memory only (gone with the process). The settings show it as
 * "Antwortzeiten", [sink] also writes each line to the log.
 */
class VoiceLatencyLog(private val keep: Int = 12, private val sink: (String) -> Unit = {}) {
    private val _lines = MutableStateFlow<List<String>>(emptyList())
    val lines: StateFlow<List<String>> = _lines.asStateFlow()

    fun add(line: String) {
        _lines.update { (it + line).takeLast(keep) }
        try { sink(line) } catch (t: Throwable) { }
    }

    fun turn(t: TurnTiming) = add(t.line())

    /** The local recognizer: how long the audio was, how long the user paused before it ended, how long loading and decoding took. */
    fun local(t: LocalTiming) =
        add(Lang.s(R.string.talk_latency_local, t.audioMs, t.silenceWaitMs, t.loadWaitMs, t.decodeMs, t.chars))

    fun clear() { _lines.value = emptyList() }
}

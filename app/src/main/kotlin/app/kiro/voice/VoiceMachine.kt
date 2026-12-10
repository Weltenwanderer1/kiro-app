package app.kiro.voice

import app.kiro.i18n.AppLanguage
import app.kiro.i18n.Lang

/** Where the talk mode currently is. The big button and the status text follow from it. */
enum class Phase {
    /** Not started yet. */
    IDLE,

    /** The microphone is open: "Ich höre …". */
    LISTENING,

    /** The text was sent, the answer is on its way: "Denkt nach …". */
    THINKING,

    /** The answer is being read out: "Spricht …". */
    SPEAKING,

    /** Nothing happens until the user taps: "Tippen zum Weitersprechen". The microphone is closed. */
    PAUSED,

    /** Over. The microphone is free; [VoiceUi.notice] may say why. */
    ENDED,
}

data class VoiceUi(
    val phase: Phase = Phase.IDLE,
    /** Live text of what is being said (or "…" while a recognizer without partial results hears speech). */
    val partial: String = "",
    /** The utterance is over and the recognizer is still working it out. */
    val recognizing: Boolean = false,
    /** After the answer, listen again by itself. */
    val handsFree: Boolean = true,
    /** Talking over Kiro's reading interrupts it (the "Reinreden unterbricht" switch). */
    val bargeIn: Boolean = true,
    /** Short German sentence for the user (problem or hint); null when all is well. */
    val notice: String? = null,
    /** Listening rounds in a row in which nothing was heard. */
    val silentRounds: Int = 0,
    /** The user cut the last answer off: the next spoken turn tells the model. */
    val interruptedNext: Boolean = false,
    /** The last text that went out, shown while the answer is awaited. */
    val sent: String = "",
    /** The German offline language pack is missing and can be downloaded. */
    val modelOffer: Boolean = false,
    /**
     * The app is not on screen (home, screen off, locked): nobody can tap. Silence then does not pause the mode (it keeps
     * listening until the host's two-minute timer ends it) and a failure ends it with a notice instead of waiting for a tap.
     */
    val background: Boolean = false,
)

sealed interface VoiceEvent {
    /** Opens the conversation: start listening. */
    data object Begin : VoiceEvent

    /** The big button. */
    data object Tap : VoiceEvent

    /** "Beenden", app in the background, screen off. */
    data object End : VoiceEvent
    data class SetHandsFree(val on: Boolean) : VoiceEvent
    data class SetBargeIn(val on: Boolean) : VoiceEvent

    /** The app went to the background / came back to the screen (see [VoiceUi.background]). */
    data class SetBackground(val on: Boolean) : VoiceEvent

    /** Two minutes without anyone speaking while nobody looks at the app: the host ends the conversation. */
    data object IdleTimeout : VoiceEvent

    /** The detector heard the user talk over the reading. Only means something while SPEAKING. */
    data object BargeIn : VoiceEvent

    // ---- from the recognizer ---------------------------------------------------------------------------------------------
    data class Partial(val text: String) : VoiceEvent
    data object Recognizing : VoiceEvent
    data class Heard(val text: String) : VoiceEvent
    data object NoSpeech : VoiceEvent

    /**
     * [fatal]: listening cannot work at all (no permission, no microphone) - the conversation ends.
     * [unavailable]: this recognizer cannot work (model missing or broken) but another could; only [FailoverListener] sees it.
     */
    data class ListenFailed(val message: String, val fatal: Boolean, val unavailable: Boolean = false) : VoiceEvent
    data class ModelOffer(val available: Boolean) : VoiceEvent
    data object AcceptOffer : VoiceEvent

    // ---- from the turn --------------------------------------------------------------------------------------------------
    data class SubmitFailed(val message: String) : VoiceEvent
    data object SpeechStarted : VoiceEvent

    /** The answer is complete and (if there was speech) played to the end. [notice] reports a problem on the way. */
    data class ReplyFinished(val notice: String? = null) : VoiceEvent

    /** Just a message for the user, no phase change. */
    data class Notice(val text: String) : VoiceEvent
}

/** What the runner has to do because of a transition. */
sealed interface VoiceEffect {
    data object StartListening : VoiceEffect

    /** Wrap up what was said so far and deliver it as [VoiceEvent.Heard]. */
    data object FinishListening : VoiceEffect
    data object CancelListening : VoiceEffect
    data class Submit(val text: String, val interrupted: Boolean) : VoiceEffect

    /** Stop reading aloud and tell the server to stop the turn. */
    data object StopReply : VoiceEffect
    data object DownloadModel : VoiceEffect

    /** Open the detector microphone: the reading has started, listen for the user talking over it. */
    data object StartBargeWatch : VoiceEffect

    /** Close the detector microphone. Always comes before [StartListening] so two captures never overlap. */
    data object StopBargeWatch : VoiceEffect

    /** Free microphone, speaker and every job. */
    data object Release : VoiceEffect
}

data class Step(val ui: VoiceUi, val effects: List<VoiceEffect> = emptyList())

/**
 * The rules of the talk mode as pure logic: (state, event) -> (state, effects). No Android, no coroutines, so every
 * path (listen, send, think, speak, interrupt, silence, errors, end) is covered by plain unit tests.
 */
object VoiceMachine {
    /** Rounds of silence in a row (hands-free) before the mode pauses instead of listening forever. */
    const val MAX_SILENT_ROUNDS = 2

    fun reduce(s: VoiceUi, e: VoiceEvent): Step {
        if (s.phase == Phase.ENDED) return Step(s) // nothing revives a finished conversation
        val step = unattended(s, transition(s, e))
        val wasWatching = s.phase == Phase.SPEAKING && s.bargeIn
        val watching = step.ui.phase == Phase.SPEAKING && step.ui.bargeIn
        return when {
            // The detector microphone is closed first, before anything else (above all the recognizer) may open one.
            wasWatching && !watching -> Step(step.ui, listOf(VoiceEffect.StopBargeWatch) + step.effects)
            !wasWatching && watching -> Step(step.ui, step.effects + VoiceEffect.StartBargeWatch)
            else -> step
        }
    }

    /**
     * Nobody can tap in the background: a transition that would wait for a tap because something went wrong (microphone,
     * recognizer, sending) ends the conversation instead, with the notice that came with it.
     */
    private fun unattended(before: VoiceUi, step: Step): Step {
        val now = step.ui
        if (!now.background || now.phase != Phase.PAUSED || before.phase == Phase.PAUSED) return step
        if (now.notice == null) return step
        return Step(now.copy(phase = Phase.ENDED, partial = "", recognizing = false), step.effects + VoiceEffect.Release)
    }

    private fun transition(s: VoiceUi, e: VoiceEvent): Step {
        return when (e) {
            VoiceEvent.Begin -> if (s.phase == Phase.IDLE) listen(s, reset = true) else Step(s)
            VoiceEvent.Tap -> onTap(s)
            VoiceEvent.End -> Step(s.copy(phase = Phase.ENDED, partial = "", recognizing = false), listOf(VoiceEffect.Release))
            is VoiceEvent.SetHandsFree -> Step(s.copy(handsFree = e.on))
            is VoiceEvent.SetBargeIn -> Step(s.copy(bargeIn = e.on))
            is VoiceEvent.SetBackground -> Step(s.copy(background = e.on))
            VoiceEvent.IdleTimeout -> Step(s.copy(phase = Phase.ENDED, partial = "", recognizing = false), listOf(VoiceEffect.Release))
            VoiceEvent.BargeIn -> onBargeIn(s)
            is VoiceEvent.Partial -> if (s.phase == Phase.LISTENING) Step(s.copy(partial = e.text, recognizing = false)) else Step(s)
            VoiceEvent.Recognizing -> if (s.phase == Phase.LISTENING) Step(s.copy(recognizing = true)) else Step(s)
            is VoiceEvent.Heard -> onHeard(s, e.text)
            VoiceEvent.NoSpeech -> onNoSpeech(s)
            is VoiceEvent.ListenFailed -> onListenFailed(s, e)
            is VoiceEvent.ModelOffer -> Step(s.copy(modelOffer = e.available))
            VoiceEvent.AcceptOffer -> if (s.modelOffer) Step(s.copy(modelOffer = false), listOf(VoiceEffect.DownloadModel)) else Step(s)
            is VoiceEvent.SubmitFailed ->
                if (s.phase == Phase.THINKING || s.phase == Phase.SPEAKING) Step(s.copy(phase = Phase.PAUSED, notice = e.message, partial = ""), listOf(VoiceEffect.StopReply)) else Step(s)
            VoiceEvent.SpeechStarted -> if (s.phase == Phase.THINKING) Step(s.copy(phase = Phase.SPEAKING)) else Step(s)
            is VoiceEvent.ReplyFinished -> onReplyFinished(s, e.notice)
            is VoiceEvent.Notice -> Step(s.copy(notice = e.text))
        }
    }

    private fun listen(s: VoiceUi, reset: Boolean): Step = Step(
        s.copy(
            phase = Phase.LISTENING, partial = "", recognizing = false,
            notice = if (reset) null else s.notice,
            silentRounds = if (reset) 0 else s.silentRounds,
        ),
        listOf(VoiceEffect.StartListening),
    )

    private fun onTap(s: VoiceUi): Step = when (s.phase) {
        // Something was heard: send it now instead of waiting for the pause. Nothing heard: the tap means "not now".
        Phase.LISTENING ->
            if (s.partial.isNotBlank() && !s.recognizing) Step(s.copy(recognizing = true), listOf(VoiceEffect.FinishListening))
            else if (s.recognizing) Step(s)
            else Step(s.copy(phase = Phase.PAUSED, partial = "", notice = null), listOf(VoiceEffect.CancelListening))
        // Interrupt: speech and turn stop; hands-free listens again at once, otherwise the mode waits for a tap.
        Phase.THINKING, Phase.SPEAKING -> {
            val cut = s.copy(interruptedNext = true, notice = null)
            val stop = VoiceEffect.StopReply
            if (s.handsFree) {
                val l = listen(cut.copy(silentRounds = 0), reset = false)
                Step(l.ui, listOf(stop) + l.effects)
            } else {
                Step(cut.copy(phase = Phase.PAUSED, partial = ""), listOf(stop))
            }
        }
        Phase.PAUSED -> listen(s, reset = true)
        Phase.IDLE, Phase.ENDED -> Step(s)
    }

    // Talking over the reading: the same cut as a tap, but the user is obviously speaking, so the mode listens in any case.
    private fun onBargeIn(s: VoiceUi): Step {
        if (s.phase != Phase.SPEAKING) return Step(s)
        val l = listen(s.copy(interruptedNext = true, notice = null, silentRounds = 0), reset = false)
        return Step(l.ui, listOf(VoiceEffect.StopReply) + l.effects)
    }

    private fun onHeard(s: VoiceUi, text: String): Step {
        if (s.phase != Phase.LISTENING) return Step(s)
        val clean = text.trim()
        if (clean.isEmpty()) return onNoSpeech(s)
        // "Tschüss Kiro" / "Ende": the whole utterance is the farewell, nothing goes to the server.
        if (VoiceCommands.isEnd(clean)) return Step(s.copy(phase = Phase.ENDED, partial = "", recognizing = false, notice = null), listOf(VoiceEffect.Release))
        return Step(
            s.copy(phase = Phase.THINKING, partial = "", recognizing = false, sent = clean, notice = null, silentRounds = 0, interruptedNext = false),
            listOf(VoiceEffect.Submit(clean, s.interruptedNext)),
        )
    }

    private fun onNoSpeech(s: VoiceUi): Step {
        if (s.phase != Phase.LISTENING) return Step(s)
        val rounds = s.silentRounds + 1
        // Unattended (screen off) there is nobody to tap: keep listening, the host's idle timer ends it after two minutes.
        return if (s.background || (s.handsFree && rounds < MAX_SILENT_ROUNDS)) {
            Step(s.copy(silentRounds = rounds, partial = "", recognizing = false), listOf(VoiceEffect.StartListening))
        } else {
            Step(s.copy(phase = Phase.PAUSED, silentRounds = rounds, partial = "", recognizing = false), listOf(VoiceEffect.CancelListening))
        }
    }

    private fun onListenFailed(s: VoiceUi, e: VoiceEvent.ListenFailed): Step {
        if (s.phase != Phase.LISTENING) return Step(s)
        return if (e.fatal) {
            Step(s.copy(phase = Phase.ENDED, notice = e.message, partial = "", recognizing = false), listOf(VoiceEffect.Release))
        } else {
            Step(s.copy(phase = Phase.PAUSED, notice = e.message, partial = "", recognizing = false), listOf(VoiceEffect.CancelListening))
        }
    }

    private fun onReplyFinished(s: VoiceUi, notice: String?): Step {
        if (s.phase != Phase.THINKING && s.phase != Phase.SPEAKING) return Step(s)
        // A problem that came up during the turn (speech failed) stays visible unless the turn reports its own.
        val next = s.copy(notice = notice ?: s.notice, silentRounds = 0)
        if (!s.handsFree) return Step(next.copy(phase = Phase.PAUSED, partial = ""))
        // No turn limit (owner's decision, 0.2.1): hands-free goes on until silence, a tap or "Beenden".
        return listen(next, reset = false)
    }
}

/**
 * Spoken commands that end the conversation (only the whole utterance counts, so "das Ende der Welt" is just a sentence).
 *
 * Every language has the same three parts: whole-utterance endings that need nothing else, "<verb> <target>" endings for the
 * live conversation by any of its names, and filler words that may stand around the command ("Kiro, Gespräch beenden bitte").
 * Anything longer ("Timer beenden", "stop the timer", "parar el temporizador") is not an ending and goes to the agent like any
 * other text: there is no word list of exceptions, the whole-utterance rule is the negative list.
 *
 * German and the language the app is shown in are always both accepted (see [accepted]): German active means German only.
 */
object VoiceCommands {
    private class Rules(val ends: Set<String>, val filler: Set<String>, val fold: Boolean) {
        /** The command lists are written with accents; when [fold] is on both sides are compared without them. */
        val endsFolded: Set<String> = if (fold) ends.map { plain(it) }.toSet() else ends
        val fillerFolded: Set<String> = if (fold) filler.map { plain(it) }.toSet() else filler
    }

    private fun plain(s: String): String =
        java.text.Normalizer.normalize(s, java.text.Normalizer.Form.NFD).replace(Regex("\\p{M}+"), "")

    /** "<verb> [article] <target>" for every combination. */
    private fun phrases(verbs: List<String>, articles: List<String>, targets: List<String>): Set<String> =
        verbs.flatMap { v -> articles.flatMap { a -> targets.map { t -> listOf(v, a, t).filter { it.isNotEmpty() }.joinToString(" ") } } }.toSet()

    // ---- German (0.9.9, unchanged) -------------------------------------------------------------------------------------------

    /** "<target> beenden|stoppen" (0.9.9): the live conversation by any of its names. */
    private val DE_TARGETS = listOf("live chat", "livechat", "live gespräch", "live modus", "chat", "unterhaltung", "gespräch")
    private val DE_VERBS = listOf("beenden", "stoppen")
    private val GERMAN = Rules(
        ends = setOf("ende", "tschüss", "tschüs", "tschuess", "auf wiedersehen", "beenden", "stopp", "stop") +
            DE_TARGETS.flatMap { t -> DE_VERBS.map { v -> "$t $v" } },
        filler = setOf("ok", "okay", "hey", "kiro", "bitte", "jetzt", "danke", "so"),
        fold = false,
    )

    // ---- English -------------------------------------------------------------------------------------------------------------

    private val ENGLISH = Rules(
        ends = setOf("end", "stop", "stop talking", "goodbye", "good bye", "bye", "bye bye", "see you later") +
            phrases(
                listOf("end", "stop", "finish", "quit"), listOf("", "the", "this"),
                listOf("live chat", "livechat", "live conversation", "live mode", "chat", "conversation"),
            ),
        filler = setOf("ok", "okay", "hey", "kiro", "please", "now", "thanks", "thank", "you", "so"),
        fold = true,
    )

    // ---- Spanish -------------------------------------------------------------------------------------------------------------

    private val SPANISH = Rules(
        ends = setOf("fin", "adiós", "chao", "chau", "hasta luego", "hasta pronto", "basta", "para", "parar", "detente", "detén", "stop") +
            phrases(
                listOf("terminar", "termina", "finalizar", "finaliza", "parar", "para", "detener", "detén", "detente"), listOf("", "el", "la"),
                listOf("chat", "chat en vivo", "chat en directo", "live chat", "conversación", "conversación en vivo", "charla", "modo en vivo"),
            ),
        filler = setOf("ok", "okay", "hey", "kiro", "por", "favor", "ya", "ahora", "gracias", "muchas", "vale", "oye"),
        fold = true,
    )

    private val RULES: Map<AppLanguage, Rules> = mapOf(AppLanguage.GERMAN to GERMAN, AppLanguage.ENGLISH to ENGLISH, AppLanguage.SPANISH to SPANISH)

    /** German and [active] (the language the app is shown in): both are understood, whatever the app speaks. */
    fun accepted(active: AppLanguage = Lang.effective()): Set<AppLanguage> =
        if (active == AppLanguage.SYSTEM) setOf(AppLanguage.GERMAN) else setOf(AppLanguage.GERMAN, active)

    /** Lower case, everything but letters and digits is a space (so "Live-Chat" is "live chat"), single spaces. */
    private fun words(text: String, fold: Boolean): List<String> =
        (if (fold) plain(text.lowercase()) else text.lowercase()).replace(Regex("[^\\p{L}\\p{N} ]"), " ").trim().split(Regex("\\s+")).filter { it.isNotEmpty() }

    /**
     * True only if the WHOLE utterance is an ending command, optionally wrapped in filler words. A longer sentence that merely
     * contains one ("Timer beenden", "Wie kann ich das Gespräch beenden?", "stop the music") goes to the server like any other text.
     * [languages]: whose commands count; the default is German plus the app's language.
     */
    fun isEnd(text: String, languages: Set<AppLanguage> = accepted()): Boolean = languages.any { l -> RULES[l]?.let { endsAs(text, it) } == true }

    private fun endsAs(text: String, r: Rules): Boolean {
        val w = words(text, r.fold)
        var from = 0
        var to = w.size
        while (from < to && w[from] in r.fillerFolded) from++
        while (to > from && w[to - 1] in r.fillerFolded) to--
        if (from >= to) return false
        return w.subList(from, to).joinToString(" ") in r.endsFolded
    }
}

package app.kiro.voice

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognitionSupport
import android.speech.RecognitionSupportCallback
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.core.content.ContextCompat

/**
 * Speech recognition on the phone itself (no Google cloud): [SpeechRecognizer.createOnDeviceSpeechRecognizer] only.
 * Everything runs on the main thread; every callback is guarded so nothing can escape into the framework.
 */
class OnDeviceListener(
    private val context: Context,
    private val create: (Context) -> SpeechRecognizer = { SpeechRecognizer.createOnDeviceSpeechRecognizer(it) },
    /** The pause (ms) after which the recognizer should call the utterance finished; engines treat it as a hint. */
    private val silenceMs: () -> Int = { 1_500 },
) : VoiceListener {
    private var rec: SpeechRecognizer? = null
    private var sink: (VoiceEvent) -> Unit = {}
    private var listening = false
    private var lang = 0
    private var offeredPack = false

    private fun emit(e: VoiceEvent) {
        try { sink(e) } catch (t: Throwable) { /* the conversation guards itself; never throw into the recognizer */ }
    }

    private fun intent(): Intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
        putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        putExtra(RecognizerIntent.EXTRA_LANGUAGE, LANGS[lang])
        putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
        putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
        putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.packageName)
        putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, silenceMs().toLong())
        putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, silenceMs().toLong())
    }

    private val callbacks = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) = Unit
        override fun onBeginningOfSpeech() = Unit
        override fun onRmsChanged(rmsdB: Float) = Unit
        override fun onBufferReceived(buffer: ByteArray?) = Unit
        override fun onEvent(eventType: Int, params: Bundle?) = Unit

        override fun onEndOfSpeech() {
            if (listening) emit(VoiceEvent.Recognizing)
        }

        override fun onPartialResults(partialResults: Bundle?) {
            if (!listening) return
            val t = first(partialResults)
            if (t.isNotBlank()) emit(VoiceEvent.Partial(t))
        }

        override fun onResults(results: Bundle?) {
            if (!listening) return
            listening = false
            emit(VoiceEvent.Heard(first(results)))
        }

        override fun onError(error: Int) {
            if (!listening) return // after cancel() the recognizer reports ERROR_CLIENT; that is not news
            listening = false
            handleError(error)
        }
    }

    private fun first(b: Bundle?): String =
        b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim().orEmpty()

    private fun handleError(code: Int) {
        when (code) {
            SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> emit(VoiceEvent.NoSpeech)
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ->
                emit(VoiceEvent.ListenFailed("Mikrofon-Erlaubnis fehlt – du kannst sie in den Android-Einstellungen erlauben.", fatal = true))
            SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED, SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> languageTrouble()
            SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> {
                dropRecognizer()
                emit(VoiceEvent.ListenFailed("Die Spracherkennung ist gerade belegt – tippe gleich noch einmal.", fatal = false))
            }
            SpeechRecognizer.ERROR_AUDIO -> emit(VoiceEvent.ListenFailed("Das Mikrofon lässt sich gerade nicht öffnen.", fatal = false))
            else -> {
                dropRecognizer()
                emit(VoiceEvent.ListenFailed("Die Spracherkennung klappt gerade nicht – tippe zum Weitersprechen.", fatal = false))
            }
        }
    }

    /** German (Austria) unknown? Try German (Germany); if the pack is merely missing, offer to download it. */
    private fun languageTrouble() {
        if (lang + 1 < LANGS.size) {
            lang++
            val sink = sink
            start(sink)
            return
        }
        lang = 0
        val msg = "Für die Spracherkennung fehlt das deutsche Sprachpaket auf dem Handy."
        if (Build.VERSION.SDK_INT >= 33 && !offeredPack) {
            val r = rec
            if (r != null) {
                try {
                    r.checkRecognitionSupport(intent(), ContextCompat.getMainExecutor(context), object : RecognitionSupportCallback {
                        override fun onSupportResult(support: RecognitionSupport) {
                            val downloadable = support.supportedOnDeviceLanguages.any { it.startsWith("de") } &&
                                support.installedOnDeviceLanguages.none { it.startsWith("de") }
                            offeredPack = downloadable
                            if (downloadable) emit(VoiceEvent.ModelOffer(true))
                            emit(VoiceEvent.ListenFailed(if (downloadable) "$msg Du kannst es laden." else "$msg Es ist auch nicht ladbar.", fatal = false))
                        }

                        override fun onError(error: Int) {
                            emit(VoiceEvent.ListenFailed(msg, fatal = false))
                        }
                    })
                    return
                } catch (t: Throwable) {
                    // fall through to the plain message
                }
            }
        }
        emit(VoiceEvent.ListenFailed(msg, fatal = false))
    }

    @SuppressLint("MissingPermission")
    override fun start(sink: (VoiceEvent) -> Unit) {
        this.sink = sink
        try {
            val r = rec ?: create(context).also { it.setRecognitionListener(callbacks); rec = it }
            listening = true
            r.startListening(intent())
        } catch (t: Throwable) {
            listening = false
            dropRecognizer()
            emit(
                if (t is SecurityException) VoiceEvent.ListenFailed("Mikrofon-Erlaubnis fehlt – du kannst sie in den Android-Einstellungen erlauben.", fatal = true)
                else VoiceEvent.ListenFailed("Die Spracherkennung lässt sich gerade nicht starten.", fatal = false),
            )
        }
    }

    override fun finish() {
        try { if (listening) rec?.stopListening() } catch (t: Throwable) { dropRecognizer() }
    }

    override fun cancel() {
        listening = false
        try { rec?.cancel() } catch (t: Throwable) { dropRecognizer() }
    }

    override fun release() {
        listening = false
        dropRecognizer()
    }

    private fun dropRecognizer() {
        val r = rec ?: return
        rec = null
        try { r.setRecognitionListener(null) } catch (t: Throwable) { }
        try { r.cancel() } catch (t: Throwable) { }
        try { r.destroy() } catch (t: Throwable) { }
    }

    override fun downloadModel() {
        if (Build.VERSION.SDK_INT < 33) return
        try {
            val r = rec ?: create(context).also { it.setRecognitionListener(callbacks); rec = it }
            r.triggerModelDownload(intent())
            offeredPack = false
            emit(VoiceEvent.Notice("Das Sprachpaket wird geladen – tippe in ein paar Augenblicken zum Weitersprechen."))
        } catch (t: Throwable) {
            emit(VoiceEvent.Notice("Das Sprachpaket lässt sich gerade nicht laden."))
        }
    }

    companion object {
        /** German (Austria) first, then German (Germany) if the pack only knows that. */
        private val LANGS = listOf("de-AT", "de-DE")

        fun available(context: Context): Boolean = try {
            SpeechRecognizer.isOnDeviceRecognitionAvailable(context)
        } catch (t: Throwable) {
            false
        }
    }
}

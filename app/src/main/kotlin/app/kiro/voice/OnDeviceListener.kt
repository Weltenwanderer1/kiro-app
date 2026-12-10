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
import app.kiro.R
import app.kiro.i18n.AppLanguage
import app.kiro.i18n.Lang

/**
 * Speech recognition on the phone itself (no Google cloud): [SpeechRecognizer.createOnDeviceSpeechRecognizer] only.
 * Everything runs on the main thread; every callback is guarded so nothing can escape into the framework.
 */
class OnDeviceListener(
    private val context: Context,
    private val create: (Context) -> SpeechRecognizer = { SpeechRecognizer.createOnDeviceSpeechRecognizer(it) },
    /** The pause (ms) after which the recognizer should call the utterance finished; engines treat it as a hint. */
    private val silenceMs: () -> Int = { 1_500 },
    /** The language the recognizer is asked for: the one the app is shown in (0.9.12). */
    language: () -> AppLanguage = { Lang.effective() },
) : VoiceListener {
    /** German (Austria) first, then German (Germany) if the pack only knows that - or the same two steps for English / Spanish. */
    private val tags: List<String> = SpeechLanguage.recognizerTags(language())
    private val packPrefix: String = SpeechLanguage.code(language())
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
        putExtra(RecognizerIntent.EXTRA_LANGUAGE, tags[lang])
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
                emit(VoiceEvent.ListenFailed(Lang.s(R.string.voice_mic_permission_missing), fatal = true))
            SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED, SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> languageTrouble()
            SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> {
                dropRecognizer()
                emit(VoiceEvent.ListenFailed(Lang.s(R.string.speech_busy), fatal = false))
            }
            SpeechRecognizer.ERROR_AUDIO -> emit(VoiceEvent.ListenFailed(Lang.s(R.string.voice_mic_open_failed), fatal = false))
            else -> {
                dropRecognizer()
                emit(VoiceEvent.ListenFailed(Lang.s(R.string.speech_failed_now), fatal = false))
            }
        }
    }

    /** First tag unknown (German Austria)? Try the second (German Germany); if the pack is merely missing, offer to download it. */
    private fun languageTrouble() {
        if (lang + 1 < tags.size) {
            lang++
            val sink = sink
            start(sink)
            return
        }
        lang = 0
        val msg = Lang.s(R.string.speech_pack_missing)
        if (Build.VERSION.SDK_INT >= 33 && !offeredPack) {
            val r = rec
            if (r != null) {
                try {
                    r.checkRecognitionSupport(intent(), ContextCompat.getMainExecutor(context), object : RecognitionSupportCallback {
                        override fun onSupportResult(support: RecognitionSupport) {
                            val downloadable = support.supportedOnDeviceLanguages.any { it.startsWith(packPrefix) } &&
                                support.installedOnDeviceLanguages.none { it.startsWith(packPrefix) }
                            offeredPack = downloadable
                            if (downloadable) emit(VoiceEvent.ModelOffer(true))
                            emit(VoiceEvent.ListenFailed(Lang.s(if (downloadable) R.string.speech_pack_missing_loadable else R.string.speech_pack_missing_unavailable), fatal = false))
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
                if (t is SecurityException) VoiceEvent.ListenFailed(Lang.s(R.string.voice_mic_permission_missing), fatal = true)
                else VoiceEvent.ListenFailed(Lang.s(R.string.speech_cannot_start), fatal = false),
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
            emit(VoiceEvent.Notice(Lang.s(R.string.speech_pack_loading)))
        } catch (t: Throwable) {
            emit(VoiceEvent.Notice(Lang.s(R.string.speech_pack_load_failed)))
        }
    }

    companion object {
        fun available(context: Context): Boolean = try {
            SpeechRecognizer.isOnDeviceRecognitionAvailable(context)
        } catch (t: Throwable) {
            false
        }
    }
}

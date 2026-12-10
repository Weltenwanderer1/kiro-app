package app.kiro.voice.local

import android.content.res.AssetManager
import app.kiro.voice.SpeechLanguage
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineTransducerModelConfig
import com.k2fsa.sherpa.onnx.OfflineWhisperModelConfig
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig

/**
 * Whisper / Parakeet through sherpa-onnx (Apache-2.0) from the files in [ModelStore]. Whisper gets the language the app is shown in
 * as a fixed hint (German stays "de"; a language guess on a 3 s sentence is how "Kiro" turns into English); Parakeet detects the
 * language itself.
 */
class SherpaDecoder private constructor(private val recognizer: OfflineRecognizer) : SpeechDecoder {
    private var closed = false

    @Synchronized
    override fun decode(samples: FloatArray, sampleRate: Int): String {
        check(!closed) { "decoder closed" }
        if (samples.isEmpty()) return ""
        val stream = recognizer.createStream()
        try {
            stream.acceptWaveform(samples, sampleRate)
            recognizer.decode(stream)
            return recognizer.getResult(stream).text.trim()
        } finally {
            runCatching { stream.release() }
        }
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        runCatching { recognizer.release() }
    }

    companion object {
        /** 4 threads: the big cores of a current phone; more only fights with the audio thread. */
        const val THREADS = 4

        fun config(model: SpeechModel, store: ModelStore, threads: Int = THREADS, language: String = SpeechLanguage.code()): OfflineRecognizerConfig {
            fun p(name: String) = store.file(model, name).absolutePath
            val m = when (model.engine) {
                Engine.PARAKEET -> OfflineModelConfig(
                    transducer = OfflineTransducerModelConfig(encoder = p(SpeechModels.ENCODER), decoder = p(SpeechModels.DECODER), joiner = p(SpeechModels.JOINER)),
                    tokens = p(SpeechModels.TOKENS),
                    modelType = "nemo_transducer",
                    numThreads = threads,
                    provider = "cpu",
                )
                Engine.WHISPER -> OfflineModelConfig(
                    whisper = OfflineWhisperModelConfig(encoder = p(SpeechModels.ENCODER), decoder = p(SpeechModels.DECODER), language = language, task = "transcribe"),
                    tokens = p(SpeechModels.TOKENS),
                    modelType = "whisper",
                    numThreads = threads,
                    provider = "cpu",
                )
            }
            return OfflineRecognizerConfig(featConfig = FeatureConfig(sampleRate = LocalListener.SAMPLE_RATE, featureDim = 80), modelConfig = m)
        }

        /** Loads the model; throws when the files or the native library are not usable (the caller turns that into "unavailable"). */
        fun create(model: SpeechModel, store: ModelStore): SpeechDecoder {
            check(store.isReady(model)) { "model ${model.id} is not installed" }
            return SherpaDecoder(OfflineRecognizer(config = config(model, store)))
        }
    }
}

/**
 * Silero-VAD (MIT, bundled in the APK: 0.6 MB) through sherpa-onnx. The segments it cuts are not used: only the live "is speech
 * now" flag, so the pause that ends an utterance is our own setting. One instance per utterance.
 */
class SherpaSpeechDetector private constructor(private val vad: Vad) : SpeechDetector {
    private var floats = FloatArray(LocalListener.CHUNK)
    private var closed = false

    override fun isSpeech(buf: ShortArray, n: Int): Boolean {
        if (closed) return false
        return try {
            if (floats.size < n) floats = FloatArray(n)
            for (i in 0 until n) floats[i] = buf[i] / 32768f
            vad.acceptWaveform(if (n == floats.size) floats else floats.copyOf(n))
            while (!vad.empty()) vad.pop() // finished segments are not kept: memory stays flat
            vad.isSpeechDetected()
        } catch (t: Throwable) {
            false
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        runCatching { vad.release() }
    }

    companion object {
        const val ASSET = "vad/silero_vad.onnx"

        /** The detector, or null if the model/native library cannot be loaded (then loudness decides, see [EnergySpeechDetector]). */
        fun create(assets: AssetManager): SpeechDetector? = try {
            val cfg = VadModelConfig(
                sileroVadModelConfig = SileroVadModelConfig(
                    model = ASSET,
                    threshold = 0.5f,
                    minSilenceDuration = 0.1f, // our own endpointer owns the long pause; this only smooths flicker
                    minSpeechDuration = 0.1f,
                    windowSize = 512,
                    maxSpeechDuration = 30f,
                ),
                sampleRate = LocalListener.SAMPLE_RATE,
                numThreads = 1,
                provider = "cpu",
                debug = false,
            )
            SherpaSpeechDetector(Vad(assetManager = assets, config = cfg))
        } catch (t: Throwable) {
            null
        }
    }
}

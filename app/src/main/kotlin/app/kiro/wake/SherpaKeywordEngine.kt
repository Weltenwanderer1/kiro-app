package app.kiro.wake

import android.content.Context
import android.content.res.AssetManager
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.KeywordSpotter
import com.k2fsa.sherpa.onnx.KeywordSpotterConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineStream
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig

/**
 * "Hey Kiro" with sherpa-onnx keyword spotting (Apache-2.0): a small streaming zipformer model (about 5 MB, int8, in the
 * app's assets under `kws/`) that runs on the phone. No account, no key, no network; the audio only ever goes through
 * [accept] and is dropped. See docs/KWS-0.6.md for the model, its source and the SHA-256 of every file.
 */
class SherpaKeywordEngine private constructor(
    private val spotter: KeywordSpotter,
    private val stream: OnlineStream,
) : KeywordEngine {
    private val samples = FloatArray(MAX_FRAME)
    private var closed = false

    override fun accept(pcm: ShortArray, n: Int): Boolean {
        if (closed) return false
        return try {
            val count = minOf(n, pcm.size, samples.size)
            for (i in 0 until count) samples[i] = pcm[i] / 32768f
            stream.acceptWaveform(if (count == samples.size) samples else samples.copyOf(count), SAMPLE_RATE)
            var hit = false
            while (spotter.isReady(stream)) {
                spotter.decode(stream)
                if (spotter.getResult(stream).keyword.isNotBlank()) {
                    hit = true
                    spotter.reset(stream)
                }
            }
            hit
        } catch (t: Throwable) {
            false
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        runCatching { stream.release() }
        runCatching { spotter.release() }
    }

    companion object {
        const val SAMPLE_RATE = 16_000
        private const val MAX_FRAME = 4_096
        private const val DIR = "kws"
        private const val SUFFIX = "epoch-12-avg-2-chunk-16-left-64.int8.onnx"

        /** The engine, or null when the native library or the model cannot be loaded (then the feature says "nicht verfügbar"). */
        fun create(context: Context, threshold: WakeThreshold): KeywordEngine? = try {
            create(context.applicationContext.assets, threshold)
        } catch (t: Throwable) {
            null
        }

        private fun create(assets: AssetManager, threshold: WakeThreshold): KeywordEngine {
            val model = OnlineModelConfig(
                transducer = OnlineTransducerModelConfig(
                    encoder = "$DIR/encoder-$SUFFIX", decoder = "$DIR/decoder-$SUFFIX", joiner = "$DIR/joiner-$SUFFIX",
                ),
                tokens = "$DIR/tokens.txt",
                numThreads = 1, // one core is enough for a 3 M model and keeps the battery calm
                provider = "cpu",
            )
            val config = KeywordSpotterConfig(
                featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = 80),
                modelConfig = model,
                keywordsFile = "$DIR/keywords.txt",
                keywordsScore = 1.5f,
                keywordsThreshold = threshold.value,
            )
            val spotter = KeywordSpotter(assetManager = assets, config = config)
            return try {
                SherpaKeywordEngine(spotter, spotter.createStream())
            } catch (t: Throwable) {
                runCatching { spotter.release() }
                throw t
            }
        }
    }
}

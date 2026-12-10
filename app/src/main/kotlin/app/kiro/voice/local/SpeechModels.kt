package app.kiro.voice.local

import androidx.annotation.StringRes
import app.kiro.R
import app.kiro.i18n.Lang
import java.util.Locale

/** Which sherpa-onnx recognizer family a model belongs to. */
enum class Engine { WHISPER, PARAKEET }

/**
 * One file of a model. [name] is the name on the phone and comes from this catalog, never from the network, so a hostile
 * server cannot choose a path. [sha256] is the lower-case hex digest the finished file must have.
 */
data class ModelFile(val name: String, val url: String, val bytes: Long, val sha256: String)

/** A speech model the user can download once (the weights are not in the APK). */
class SpeechModel(
    val id: String,
    label: String,
    val engine: Engine,
    note: String,
    val license: String,
    val files: List<ModelFile>,
    /** When set (not 0) the label / note come from this string resource in the app language; [label] / [note] are then the fallback. */
    @StringRes private val labelRes: Int = 0,
    @StringRes private val noteRes: Int = 0,
) {
    private val plainLabel = label
    private val plainNote = note

    /** Shown name; resolved when read, so it follows the app language. */
    val label: String get() = if (labelRes != 0) Lang.s(labelRes) else plainLabel

    /** One line about the model; resolved when read. */
    val note: String get() = if (noteRes != 0) Lang.s(noteRes) else plainNote

    val totalBytes: Long get() = files.sumOf { it.bytes }
    fun file(name: String): ModelFile = files.first { it.name == name }

    override fun equals(other: Any?): Boolean =
        other is SpeechModel && id == other.id && engine == other.engine && license == other.license && files == other.files &&
            plainLabel == other.plainLabel && plainNote == other.plainNote

    override fun hashCode(): Int = id.hashCode() * 31 + files.hashCode()

    override fun toString(): String = "SpeechModel(id=$id, engine=$engine)"
}

/**
 * The catalog. Sources are the official sherpa-onnx conversions on Hugging Face (csukuangfj, the sherpa-onnx author), pinned to
 * a commit so the bytes cannot change under the SHA-256. All HTTPS. Only weights with a free licence: Whisper (MIT, OpenAI) and
 * Parakeet-TDT-0.6B-v3 (CC-BY-4.0, NVIDIA). Sizes and digests are of the int8 files as published.
 */
object SpeechModels {
    private const val HF = "https://huggingface.co/csukuangfj"
    private const val PARAKEET_REV = "ed5d745623472f97cfc2e6c2916ee248798fc5a8"
    private const val SMALL_REV = "8f3c18b358db4d1f2fc1eae49d75cd20989e4309"
    private const val BASE_REV = "bb53ee204431c90d314c1cc08d28d23e5b7927cc"

    private fun parakeet(file: String) = "$HF/sherpa-onnx-nemo-parakeet-tdt-0.6b-v3-int8/resolve/$PARAKEET_REV/$file"
    private fun small(file: String) = "$HF/sherpa-onnx-whisper-small/resolve/$SMALL_REV/$file"
    private fun base(file: String) = "$HF/sherpa-onnx-whisper-base/resolve/$BASE_REV/$file"

    // Local names are the same for every model of an engine: the recognizer config then needs no per-model paths.
    const val ENCODER = "encoder.int8.onnx"
    const val DECODER = "decoder.int8.onnx"
    const val JOINER = "joiner.int8.onnx"
    const val TOKENS = "tokens.txt"

    val PARAKEET_V3 = SpeechModel(
        id = "parakeet-v3",
        label = "Parakeet v3",
        labelRes = R.string.speech_model_parakeet_label,
        engine = Engine.PARAKEET,
        note = "",
        noteRes = R.string.speech_model_parakeet_note,
        license = "CC-BY-4.0",
        files = listOf(
            ModelFile(ENCODER, parakeet("encoder.int8.onnx"), 652_282_294, "1afbe69c1ffdabee94755f42e4daf1d93549131a3da11356bda84fcef0f2c479"),
            ModelFile(DECODER, parakeet("decoder.int8.onnx"), 11_845_274, "0222a86147299d4dee90edf95b6d13827edb42ad8b7c9cf0b2582f030937c0b5"),
            ModelFile(JOINER, parakeet("joiner.int8.onnx"), 6_355_277, "cbd02f3696e9944970111fb439d9c3fd365a80374565f13f2b9c7007d253fc98"),
            ModelFile(TOKENS, parakeet("tokens.txt"), 93_939, "d58544679ea4bc6ac563d1f545eb7d474bd6cfa467f0a6e2c1dc1c7d37e3c35d"),
        ),
    )

    val WHISPER_SMALL = SpeechModel(
        id = "whisper-small",
        label = "Whisper Small",
        engine = Engine.WHISPER,
        note = "",
        noteRes = R.string.speech_model_small_note,
        license = "MIT",
        files = listOf(
            ModelFile(ENCODER, small("small-encoder.int8.onnx"), 112_442_483, "4cbe7b22fa9026b843b60a68640c747de05bafb1a11b57edc0e66c232d9f33a9"),
            ModelFile(DECODER, small("small-decoder.int8.onnx"), 262_226_114, "acad50b5c782696e91b55914cc5ab4f756f1532f76e22aa6fc615f39fb69a8ee"),
            ModelFile(TOKENS, small("small-tokens.txt"), 816_730, "b34b360dbb493e781e479794586d661700670d65564001f23024971d1f2fa126"),
        ),
    )

    val WHISPER_BASE = SpeechModel(
        id = "whisper-base",
        label = "Whisper Base",
        engine = Engine.WHISPER,
        note = "",
        noteRes = R.string.speech_model_base_note,
        license = "MIT",
        files = listOf(
            ModelFile(ENCODER, base("base-encoder.int8.onnx"), 29_120_534, "0b8fb1304b6109976038efff5ace81720e00386f3ff6b54ee8c75291ca0a1e11"),
            ModelFile(DECODER, base("base-decoder.int8.onnx"), 130_672_026, "9759d217388a01b3a4c7c15533201067b48ae819c4daafc8624e64b9409dc02d"),
            ModelFile(TOKENS, base("base-tokens.txt"), 816_730, "b34b360dbb493e781e479794586d661700670d65564001f23024971d1f2fa126"),
        ),
    )

    val all: List<SpeechModel> = listOf(PARAKEET_V3, WHISPER_SMALL, WHISPER_BASE)
    val default: SpeechModel = PARAKEET_V3

    fun byId(id: String?): SpeechModel? = all.firstOrNull { it.id == id }

    /** "671 MB" / "160 MB": decimal megabytes, as the download is announced. */
    fun sizeText(bytes: Long, locale: Locale = Lang.locale()): String =
        if (bytes >= 1_000_000_000) "%.1f GB".format(locale, bytes / 1_000_000_000.0)
        else "${(bytes + 500_000) / 1_000_000} MB"
}

/** What the user picked under "Spracherkennung". */
enum class SpeechMode(val code: String, @StringRes private val labelRes: Int, private val plainLabel: String = "") {
    /** The model on the phone (Whisper/Parakeet) as soon as it is loaded; otherwise like [ANDROID]. The default. */
    LOCAL("local", R.string.speech_mode_local),

    /** Android's own on-device recognizer, as before 0.9. */
    ANDROID("android", 0, "Android"),

    /** The own server's transcription. */
    SERVER("server", 0, "Server");

    /** Name of the mode in the app language (Android / Server are the same in every language). */
    val label: String get() = if (labelRes != 0) Lang.s(labelRes) else plainLabel

    companion object {
        fun of(code: String?): SpeechMode = entries.firstOrNull { it.code == code } ?: LOCAL
    }
}

/** When the model comes down without being asked: the user chose (or left) local recognition and did not stop it. */
object AutoDownload {
    fun wanted(mode: SpeechMode, allowed: Boolean): Boolean = mode == SpeechMode.LOCAL && allowed

    /** A talk starts: the model is asked for when local recognition is wanted, the model is known and not on the phone yet. */
    fun atTalkStart(mode: SpeechMode, allowed: Boolean, modelKnown: Boolean, localReady: Boolean): Boolean = wanted(mode, allowed) && modelKnown && !localReady
}

/** Which listener the talk mode builds. */
enum class ListenerKind { LOCAL, ANDROID, SERVER_RECORDING }

object ListenerChoice {
    /**
     * Local needs the model on the phone; without it the old order applies (Android's recognizer, then the server).
     * Android and Server are taken as asked, except that Android falls back to the server where the phone has no such recognizer.
     */
    fun choose(mode: SpeechMode, localReady: Boolean, androidAvailable: Boolean): ListenerKind = when (mode) {
        SpeechMode.LOCAL -> when {
            localReady -> ListenerKind.LOCAL
            androidAvailable -> ListenerKind.ANDROID
            else -> ListenerKind.SERVER_RECORDING
        }
        SpeechMode.ANDROID -> if (androidAvailable) ListenerKind.ANDROID else ListenerKind.SERVER_RECORDING
        SpeechMode.SERVER -> ListenerKind.SERVER_RECORDING
    }
}

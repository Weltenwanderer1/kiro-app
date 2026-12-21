package app.kiro.protocol

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/*
 * 0.14: the voice an agent speaks with, chosen from the phone. The voice is the server's TTS (`tts.provider` and
 * `tts.<provider>.voice|voice_id` in the agent's config); Parakeet and Whisper only listen and have none.
 *
 *   GET api/config?profile=                     read ONLY the `tts` block; the rest of the answer is dropped unread (a foreign
 *                                               server may keep plain-text keys in it) and never logged or stored
 *   PUT api/config?profile=                     {"config":{"tts":{"<provider>":{"<voice key>":"<value>"}}}}: nothing else is ever
 *                                               sent (no other block, no `unset`, nothing taken from the GET). The server merges it
 *   GET api/audio/elevenlabs/voices?profile=    the voice list of ElevenLabs (the key stays on the server)
 *
 * The voice list of Edge (the default TTS) is Microsoft's public one, fetched by the phone itself ([EdgeVoiceList]).
 */

/** The provider and the voice of an agent's TTS. [voice] is blank when the config names none (the server's default applies). */
data class TtsSetting(val provider: String, val voice: String) {
    /** The key of the voice in the provider's block, or null when the app does not write this provider's voice. */
    val voiceKey: String? get() = TtsConfig.voiceKey(provider)
    val editable: Boolean get() = voiceKey != null
}

object TtsConfig {
    /** What Hermes uses when `tts.provider` is not set. */
    const val DEFAULT_PROVIDER = "edge"
    const val EDGE = "edge"
    const val ELEVENLABS = "elevenlabs"

    /** The voice key of the two providers the app can write. Other providers (their voice lists need the vendor key): read-only. */
    fun voiceKey(provider: String): String? = when (provider) {
        EDGE -> "voice"
        ELEVENLABS -> "voice_id"
        else -> null
    }

    private const val MAX_SHOWN = 120
    private val PROVIDER = Regex("[a-z0-9_-]{1,40}")
    private val VOICE = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,99}")

    /** Edge short names (`de-AT-JonasNeural`) and ElevenLabs ids: letters, digits, `.`, `_`, `-`; no spaces, quotes or control characters. */
    fun isValidVoice(value: String): Boolean = VOICE.matches(value)

    /**
     * The `tts` block of `GET api/config` and nothing else. A missing block or provider means the server's default provider with no
     * known voice. A provider outside the known set is kept as an id for display only and never becomes part of a request.
     */
    fun parse(config: JsonObject): TtsSetting {
        val tts = config.obj("tts")
        val raw = tts?.str("provider")?.trim()?.lowercase().orEmpty()
        val provider = if (raw.isEmpty()) DEFAULT_PROVIDER else if (PROVIDER.matches(raw)) raw else "other"
        val block = if (provider == "other") null else tts?.obj(provider)
        val voice = (voiceKey(provider)?.let { block?.str(it) } ?: block?.str("voice") ?: block?.str("voice_id")).orEmpty().trim()
        return TtsSetting(provider, voice.filter { !it.isISOControl() }.take(MAX_SHOWN))
    }

    /** The one body a voice change sends; null for a provider the app does not write or a value that is not a plain voice id. */
    fun body(provider: String, voice: String): String? {
        val key = voiceKey(provider) ?: return null
        if (!isValidVoice(voice)) return null
        return buildJsonObject { put("config", buildJsonObject { put("tts", buildJsonObject { put(provider, buildJsonObject { put(key, voice) }) }) }) }.toString()
    }
}

/** One voice of a picker. [id] is what is written; [locale] and [gender] are known for Edge voices. */
data class VoiceChoice(val id: String, val label: String, val locale: String = "", val gender: Gender? = null) {
    enum class Gender { FEMALE, MALE, OTHER }

    fun matches(query: String): Boolean {
        val q = query.trim().lowercase()
        return q.isEmpty() || id.lowercase().contains(q) || label.lowercase().contains(q) || locale.lowercase().contains(q)
    }
}

object EdgeVoices {
    /** Microsoft's public voice list; the token is the constant edge-tts itself uses. */
    const val LIST_URL = "https://speech.platform.bing.com/consumer/speech/synthesize/readaloud/voices/list?trustedclienttoken=6A5AA1D4EAFF4E9FB37E23D68491D6F4"

    /** The real list is about 160 kB; anything near these limits is not it. */
    const val MAX_BYTES = 2L * 1024 * 1024
    const val MAX_VOICES = 2000

    private val LOCALE = Regex("[A-Za-z]{2,3}(-[A-Za-z0-9]{2,8}){0,3}")
    private val WHITESPACE = Regex("\\s+")

    /** The real list nests two levels deep; anything near this is hostile. Bounds the recursion of the JSON parser. */
    const val MAX_DEPTH = 32

    /** A `FriendlyName` is cut to this before it is looked at, so no input can make the extraction expensive. */
    private const val MAX_FRIENDLY_CHARS = 200

    /** True when [text] nests arrays or objects deeper than [MAX_DEPTH]. One linear pass; brackets inside strings do not count. */
    private fun tooDeep(text: String): Boolean {
        var depth = 0
        var inString = false
        var escaped = false
        for (c in text) {
            if (inString) {
                when {
                    escaped -> escaped = false
                    c == '\\' -> escaped = true
                    c == '"' -> inString = false
                }
            } else when (c) {
                '"' -> inString = true
                '[', '{' -> if (++depth > MAX_DEPTH) return true
                ']', '}' -> if (depth > 0) depth--
            }
        }
        return false
    }

    /**
     * `Microsoft Katja Online (Natural) - German (Germany)` -> `Katja`: the words between `Microsoft` and the word `Online`.
     * Linear on purpose (no backtracking regex): the text is cut to [MAX_FRIENDLY_CHARS] first and split on whitespace once.
     */
    private fun friendlyName(raw: String): String? {
        val words = raw.take(MAX_FRIENDLY_CHARS).split(WHITESPACE)
        if (words.size < 3 || words[0] != "Microsoft") return null
        val online = (2 until words.size).firstOrNull { i ->
            val w = words[i]
            w.startsWith("Online") && (w.length == 6 || !(w[6].isLetterOrDigit() || w[6] == '_'))
        } ?: return null
        return words.subList(1, online).joinToString(" ").ifEmpty { null }
    }

    /** `de-AT-JonasNeural` -> `Jonas`; `de-DE-FlorianMultilingualNeural` -> `Florian Multilingual`. */
    fun plainName(shortName: String): String {
        val parts = shortName.split('-')
        val rest = if (parts.size >= 3 && LOCALE.matches(parts[0] + "-" + parts[1])) parts.drop(2).joinToString("-") else shortName
        return rest.removeSuffix("Neural").removeSuffix("Multilingual").let { base ->
            if (rest.endsWith("MultilingualNeural") && base.isNotEmpty()) "$base Multilingual" else rest.removeSuffix("Neural")
        }.ifBlank { shortName }
    }

    /** The locale of a short name (`de-AT`), or blank. */
    fun localeOf(shortName: String): String {
        val parts = shortName.split('-')
        return if (parts.size >= 3 && LOCALE.matches(parts[0] + "-" + parts[1])) parts[0] + "-" + parts[1] else ""
    }

    /**
     * Reads Microsoft's answer defensively: anything that is not an array of objects is an [IOException]; entries without a usable
     * `ShortName` are skipped, text is cleaned and cut, the count is capped. The same voice is listed once. Nesting deeper than
     * [MAX_DEPTH] is refused before the JSON parser sees it, and whatever the parser throws (a [StackOverflowError] included) is an
     * [IOException] with a fixed text; only a cancellation passes through.
     */
    fun parse(text: String): List<VoiceChoice> {
        if (tooDeep(text)) throw IOException("voice list is not JSON")
        val root = try {
            GatewayJson.parseToJsonElement(text)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            throw IOException("voice list is not JSON")
        }
        val array = root as? JsonArray ?: throw IOException("voice list is not an array")
        val out = LinkedHashMap<String, VoiceChoice>()
        for (e in array) {
            if (out.size >= MAX_VOICES) break
            val o = e as? JsonObject ?: continue
            val id = o.str("ShortName")?.trim() ?: continue
            if (!TtsConfig.isValidVoice(id) || id in out) continue
            val locale = o.str("Locale")?.trim()?.takeIf { LOCALE.matches(it) } ?: localeOf(id)
            val friendly = o.str("FriendlyName")?.let { friendlyName(it) }?.filter { !it.isISOControl() }?.trim()?.take(60)
            val gender = when (o.str("Gender")?.trim()?.lowercase()) {
                "female" -> VoiceChoice.Gender.FEMALE
                "male" -> VoiceChoice.Gender.MALE
                else -> VoiceChoice.Gender.OTHER
            }
            out[id] = VoiceChoice(id, friendly?.takeIf { it.isNotEmpty() } ?: plainName(id), locale, gender)
        }
        return out.values.sortedWith(compareBy<VoiceChoice> { it.locale.lowercase() }.thenBy { it.label.lowercase() })
    }

    /**
     * What the picker lists: the voices of [language] (`de`; everything when [allLanguages] or blank), and the [current] voice always,
     * first, even when the list does not contain it (Microsoft's list is incomplete: `de-DE-FlorianMultilingualNeural` works but is missing).
     */
    fun shown(list: List<VoiceChoice>, current: String, language: String, allLanguages: Boolean): List<VoiceChoice> {
        val lang = language.trim().lowercase()
        val narrowed = if (allLanguages || lang.isEmpty()) list else list.filter { it.locale.lowercase().let { l -> l == lang || l.startsWith("$lang-") } }
        if (current.isBlank()) return narrowed
        val known = list.firstOrNull { it.id == current } ?: VoiceChoice(current, plainName(current), localeOf(current))
        return listOf(known) + narrowed.filter { it.id != current }
    }
}

/** Where the Edge voices come from. A failure throws (no built-in list stands in for it). */
fun interface EdgeVoiceSource {
    suspend fun voices(): List<VoiceChoice>
}

/**
 * Fetches Microsoft's public Edge voice list directly from the phone. One plain GET: no cookie jar, no login, nothing of the
 * server or its data (a client without the gateway's cookies, built by [newClient]); redirects are not followed (so no hop to plain
 * HTTP), the answer is size- and time-limited and parsed defensively. A good answer is kept in memory for a day; a failure is not.
 */
class EdgeVoiceList(
    private val client: OkHttpClient = newClient(),
    private val url: HttpUrl = EdgeVoices.LIST_URL.toHttpUrl(),
    private val ttlMs: Long = DAY_MS,
    private val now: () -> Long = System::currentTimeMillis,
    /** Tests talk to a local MockWebServer; the app always asks over HTTPS. */
    private val requireHttps: Boolean = true,
) : EdgeVoiceSource {
    private val lock = Mutex()
    private var cached: List<VoiceChoice>? = null
    private var cachedAt = 0L

    override suspend fun voices(): List<VoiceChoice> = lock.withLock {
        cached?.takeIf { now() - cachedAt in 0 until ttlMs }?.let { return it }
        val text = fetch()
        // Off the caller's (main) thread: a big but valid answer must never block the UI while the lock is held.
        val list = withContext(Dispatchers.Default) { EdgeVoices.parse(text) }
        if (list.isEmpty()) throw IOException("voice list is empty")
        cached = list
        cachedAt = now()
        list
    }

    private suspend fun fetch(): String {
        if (requireHttps && !url.isHttps) throw IOException("voice list needs https")
        val request = Request.Builder().url(url).get().header("Accept", "application/json").build()
        val response = call(request)
        return withContext(Dispatchers.IO) {
            response.use { r ->
                if (!r.isSuccessful) throw IOException("voice list HTTP ${r.code}")
                val body = r.body
                if (body.contentLength() > EdgeVoices.MAX_BYTES) throw IOException("voice list too large")
                val source = body.source()
                source.request(EdgeVoices.MAX_BYTES + 1)
                if (source.buffer.size > EdgeVoices.MAX_BYTES) throw IOException("voice list too large")
                source.readUtf8()
            }
        }
    }

    private suspend fun call(request: Request): Response = withContext(Dispatchers.IO) {
        suspendCancellableCoroutine { cont ->
            val call = client.newCall(request)
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) = cont.resumeWithException(e)
                override fun onResponse(call: Call, response: Response) = cont.resume(response)
            })
        }
    }

    companion object {
        const val DAY_MS = 24L * 60 * 60 * 1000

        /** A client of its own: no cookie jar, no interceptors, no redirects, short limits. */
        fun newClient(): OkHttpClient = OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .callTimeout(15, TimeUnit.SECONDS)
            .build()
    }
}

/** What `GET api/audio/elevenlabs/voices` said. */
sealed interface ElevenLabsVoices {
    data class Available(val voices: List<VoiceChoice>) : ElevenLabsVoices

    /** `available:false`: this server has no (working) ElevenLabs key. */
    data object NoKey : ElevenLabsVoices
}

/** The server routes of the voice picker, for the active server. Every call may throw [AdminException], [AuthException] or [ServerUnreachableException]. */
interface VoiceBackend {
    /** `GET api/config?profile=`: only the `tts` block is read. */
    suspend fun tts(profile: String): TtsSetting

    /** `PUT api/config?profile=` with the minimal body. Throws [AdminException] (409 = locked or managed config). */
    suspend fun setVoice(profile: String, provider: String, voice: String)

    suspend fun elevenLabsVoices(profile: String): ElevenLabsVoices
}

class HttpVoiceBackend(private val http: GatewayHttp) : VoiceBackend {
    override suspend fun tts(profile: String): TtsSetting =
        TtsConfig.parse(adminReply(http.restCall("GET", "api/config", mapOf("profile" to profile))))

    override suspend fun setVoice(profile: String, provider: String, voice: String) {
        val body = TtsConfig.body(provider, voice) ?: throw AdminException(AdminFailure.REJECTED, 0)
        val o = adminReply(http.restCall("PUT", "api/config", mapOf("profile" to profile), body))
        if (o.bool("ok") == false) throw AdminException(AdminFailure.REJECTED, 200)
    }

    override suspend fun elevenLabsVoices(profile: String): ElevenLabsVoices {
        val o = adminReply(http.restCall("GET", "api/audio/elevenlabs/voices", mapOf("profile" to profile)))
        if (o.bool("available") != true) return ElevenLabsVoices.NoKey
        val voices = o.arr("voices").orEmpty().mapNotNull { e ->
            val v = e as? JsonObject ?: return@mapNotNull null
            val id = v.str("voice_id")?.trim()?.takeIf { TtsConfig.isValidVoice(it) } ?: return@mapNotNull null
            val label = (v.str("label") ?: v.str("name"))?.filter { !it.isISOControl() }?.trim()?.take(80)?.takeIf { it.isNotEmpty() } ?: id
            VoiceChoice(id, label)
        }
        return ElevenLabsVoices.Available(voices.distinctBy { it.id }.take(EdgeVoices.MAX_VOICES))
    }
}

/** Speaks [text] with the voice of agent [profile] through the server's speak-stream. True when it played to the end; never throws. */
fun interface VoiceSampler {
    suspend fun play(profile: String, text: String): Boolean
}

/**
 * The voice rows and picker of one server (0.14). Like the models page it talks to ONE server (the backend it is given), is thrown
 * away with the page, and asks the [WriteGate] before it writes. [stillActive] says that the server this page was made for is still
 * the active one: asked once more after the gate (which may wait for a fingerprint), so a switch in between sends nothing.
 */
class VoiceController(
    private val scope: CoroutineScope,
    private val backend: VoiceBackend,
    private val edge: EdgeVoiceSource,
    private val gate: WriteGate = WriteGate.OPEN,
    private val stillActive: () -> Boolean = { true },
    private val sampler: VoiceSampler? = null,
) {
    /** One agent. [tts] is null while it loads or when the read failed ([problem]). */
    data class Row(val profile: String, val tts: TtsSetting? = null, val problem: AdminProblem? = null)

    /** The picker of one agent. [voices] is null until the list arrived. */
    data class Picker(
        val profile: String,
        val provider: String,
        val voices: List<VoiceChoice>? = null,
        val loading: Boolean = true,
        val problem: AdminProblem? = null,
        /** The Edge list could not be fetched: the page says so and offers a retry (never a built-in list). */
        val listUnreachable: Boolean = false,
        /** ElevenLabs: this server has no key. */
        val noKey: Boolean = false,
    )

    sealed interface Outcome {
        val profile: String

        /** [stored] is what the read-back says (the server's word), null if the read-back failed; [changed] false when the voice was already this one. */
        data class Saved(override val profile: String, val voice: String, val stored: String?, val changed: Boolean = true) : Outcome
        data class Failed(override val profile: String, val problem: AdminProblem) : Outcome

        /** 409: the config is locked or managed on the server. */
        data class Managed(override val profile: String) : Outcome

        /** The app lock asked for the fingerprint and it was not given: nothing was sent. */
        data class Locked(override val profile: String) : Outcome
    }

    data class State(
        val rows: List<Row> = emptyList(),
        val loading: Boolean = false,
        val picker: Picker? = null,
        val allLanguages: Boolean = false,
        val working: Boolean = false,
        val outcome: Outcome? = null,
        /** The agent whose sample sentence is playing now. */
        val listening: String? = null,
        /** The last sample did not play (nothing was heard); cleared by the next one. */
        val listenFailed: Boolean = false,
    )

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()
    private var loadJob: Job? = null
    private var pickerJob: Job? = null

    /** (Re)reads the voice of every agent in [profiles]. */
    fun load(profiles: List<String>) {
        loadJob?.cancel()
        _state.update { it.copy(loading = true, rows = profiles.map { p -> it.rows.firstOrNull { r -> r.profile == p } ?: Row(p) }) }
        loadJob = scope.launch {
            val rows = coroutineScope { profiles.map { p -> async { readRow(p) } }.awaitAll() }
            _state.update { it.copy(rows = rows, loading = false) }
        }
    }

    private suspend fun readRow(profile: String): Row = try {
        Row(profile, backend.tts(profile))
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Row(profile, problem = AdminProblem.of(e))
    }

    fun openPicker(profile: String) {
        val tts = _state.value.rows.firstOrNull { it.profile == profile }?.tts ?: return
        if (!tts.editable) return
        _state.update { it.copy(picker = Picker(profile, tts.provider), outcome = null) }
        loadVoices(profile, tts.provider)
    }

    fun retryPicker() {
        val p = _state.value.picker ?: return
        _state.update { it.copy(picker = p.copy(loading = true, problem = null, listUnreachable = false, noKey = false)) }
        loadVoices(p.profile, p.provider)
    }

    private fun loadVoices(profile: String, provider: String) {
        pickerJob?.cancel()
        pickerJob = scope.launch {
            var voices: List<VoiceChoice>? = null
            var problem: AdminProblem? = null
            var unreachable = false
            var noKey = false
            try {
                when (provider) {
                    TtsConfig.EDGE -> voices = try { edge.voices() } catch (e: CancellationException) { throw e } catch (e: Exception) { unreachable = true; null }
                    TtsConfig.ELEVENLABS -> when (val r = backend.elevenLabsVoices(profile)) {
                        is ElevenLabsVoices.Available -> voices = r.voices
                        ElevenLabsVoices.NoKey -> noKey = true
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                problem = AdminProblem.of(e)
            }
            _state.update { s ->
                val p = s.picker?.takeIf { it.profile == profile } ?: return@update s
                s.copy(picker = p.copy(voices = voices ?: p.voices, loading = false, problem = problem, listUnreachable = unreachable, noKey = noKey))
            }
        }
    }

    fun closePicker() {
        pickerJob?.cancel()
        _state.update { it.copy(picker = null) }
    }

    fun setAllLanguages(on: Boolean) = _state.update { it.copy(allLanguages = on) }

    fun dismissOutcome() = _state.update { it.copy(outcome = null) }

    /**
     * "Listen": one fixed sample sentence in the voice the server now has for [profile]. One at a time; a second tap is ignored.
     * Leaving the page cancels [scope], which stops the sample (the speaker stops on cancellation).
     */
    fun listen(profile: String, text: String) {
        val player = sampler ?: return
        if (_state.value.listening != null) return
        _state.update { it.copy(listening = profile, listenFailed = false) }
        scope.launch {
            val ok = try { player.play(profile, text) } catch (e: CancellationException) { throw e } catch (e: Exception) { false }
            _state.update { it.copy(listening = null, listenFailed = !ok) }
        }
    }

    /**
     * The user chose [voice] in the picker: no question, it is reversible. Only a voice of the list or the current one is accepted
     * (and it must be a plain voice id); the write asks the gate, goes to the server of this page only, and is read back.
     */
    fun pick(voice: String) {
        val s = _state.value
        val p = s.picker ?: return
        if (s.working) return
        val tts = s.rows.firstOrNull { it.profile == p.profile }?.tts ?: return
        // The current voice first: nothing is written, so it needs no validation (the server may hold a name our pattern refuses).
        if (voice == tts.voice) {
            pickerJob?.cancel()
            _state.update { it.copy(picker = null, outcome = Outcome.Saved(p.profile, voice, voice, changed = false)) }
            return
        }
        if (p.voices.orEmpty().none { it.id == voice } || !TtsConfig.isValidVoice(voice)) {
            _state.update { it.copy(outcome = Outcome.Failed(p.profile, AdminProblem(AdminProblem.Kind.REJECTED))) }
            return
        }
        _state.update { it.copy(working = true, outcome = null) }
        scope.launch {
            var settle = true
            val outcome: Outcome? = try {
                when {
                    !gate.allow() -> Outcome.Locked(p.profile)
                    !stillActive() -> { settle = false; null } // another server is active now: nothing is sent
                    else -> {
                        backend.setVoice(p.profile, p.provider, voice)
                        val back = try { backend.tts(p.profile) } catch (e: CancellationException) { throw e } catch (e: Exception) { null }
                        Outcome.Saved(p.profile, voice, back?.voice)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: AdminException) {
                if (e.code == 409) Outcome.Managed(p.profile) else Outcome.Failed(p.profile, AdminProblem.of(e))
            } catch (e: Exception) {
                Outcome.Failed(p.profile, AdminProblem.of(e))
            }
            _state.update { cur ->
                if (!settle) return@update cur.copy(working = false)
                val rows = if (outcome is Outcome.Saved) cur.rows.map { r -> if (r.profile == outcome.profile) Row(r.profile, TtsSetting(p.provider, outcome.stored ?: outcome.voice)) else r } else cur.rows
                // A saved voice closes the picker; a failure leaves it open so the user can try another.
                cur.copy(working = false, outcome = outcome, rows = rows, picker = if (outcome is Outcome.Saved) null else cur.picker)
            }
        }
    }
}

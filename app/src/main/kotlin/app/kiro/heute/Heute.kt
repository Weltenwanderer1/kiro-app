package app.kiro.heute

import app.kiro.R
import app.kiro.i18n.Lang
import app.kiro.data.SecureBox
import app.kiro.dist.DistEndpoint
import app.kiro.dist.DistException
import app.kiro.dist.DistHttp
import app.kiro.protocol.GatewayJson
import app.kiro.protocol.arr
import app.kiro.protocol.str
import app.kiro.push.InboxItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.HttpUrl
import java.io.File
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** One appointment of `heute.json`. [zeit] is shown as the server wrote it ("09:00", "09:00–10:30", "ganztägig"). */
data class Termin(val zeit: String, val titel: String, val kalender: String? = null, val ort: String? = null)

/** A task line: [nr] is the number in Kiros task list (may be empty). */
data class Aufgabe(val nr: String, val titel: String)

/** The "Heute" card's data (`heute.json`, version 1). */
data class HeuteData(
    val erstellt: String,
    /** Epoch ms of [erstellt] when it could be read, else null. */
    val erstelltMs: Long?,
    val datum: String,
    val termineHeute: List<Termin>,
    val termineMorgen: List<Termin>,
    val aufgabenAktuell: List<Aufgabe>,
    val aufgabenWarten: List<Aufgabe>,
    /** Things the server could not read (e.g. "Kalender nicht lesbar"); shown quietly. */
    val fehler: List<String>,
) {
    val isEmpty: Boolean
        get() = termineHeute.isEmpty() && termineMorgen.isEmpty() && aufgabenAktuell.isEmpty() && aufgabenWarten.isEmpty() && fehler.isEmpty()
}

/**
 * Reads `heute.json`. Tolerant on purpose: unknown fields are ignored, a missing list is an empty one, a damaged entry is skipped.
 * Only something that is not a JSON object at all (or announces an unusable version) is "nothing".
 */
object HeuteParser {
    private const val MAX_ITEMS = 40
    private const val MAX_TEXT = 200

    fun parse(text: String): HeuteData? {
        val o = try {
            GatewayJson.parseToJsonElement(text) as? JsonObject
        } catch (e: Exception) {
            null
        } ?: return null
        val version = (o["version"] as? JsonPrimitive)?.content?.toLongOrNull()
        if (o["version"] != null && (version == null || version < 1)) return null
        val erstellt = o.str("erstellt").orEmpty().take(MAX_TEXT)
        return HeuteData(
            erstellt = erstellt,
            erstelltMs = parseTime(erstellt),
            datum = o.str("datum").orEmpty().take(MAX_TEXT),
            termineHeute = termine(o.arr("termine_heute")),
            termineMorgen = termine(o.arr("termine_morgen")),
            aufgabenAktuell = aufgaben(o.arr("aufgaben_aktuell")),
            aufgabenWarten = aufgaben(o.arr("aufgaben_warten")),
            fehler = (o.arr("fehler") ?: JsonArray(emptyList())).mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content?.trim()?.takeIf { s -> s.isNotEmpty() }?.take(MAX_TEXT) }.take(MAX_ITEMS),
        )
    }

    private fun termine(a: JsonArray?): List<Termin> = a.orEmpty().mapNotNull { e ->
        val o = e as? JsonObject ?: return@mapNotNull null
        val titel = o.str("titel")?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
        Termin(
            zeit = o.str("zeit").orEmpty().trim().take(MAX_TEXT),
            titel = titel.take(MAX_TEXT),
            kalender = o.str("kalender")?.trim()?.takeIf { it.isNotEmpty() }?.take(MAX_TEXT),
            ort = o.str("ort")?.trim()?.takeIf { it.isNotEmpty() }?.take(MAX_TEXT),
        )
    }.take(MAX_ITEMS)

    private fun aufgaben(a: JsonArray?): List<Aufgabe> = a.orEmpty().mapNotNull { e ->
        val o = e as? JsonObject ?: return@mapNotNull null
        val titel = o.str("titel")?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
        Aufgabe(o.str("nr").orEmpty().trim().take(20), titel.take(MAX_TEXT))
    }.take(MAX_ITEMS)

    internal fun parseTime(s: String): Long? = try {
        OffsetDateTime.parse(s).toInstant().toEpochMilli()
    } catch (e: Exception) {
        try { Instant.parse(s).toEpochMilli() } catch (e2: Exception) { null }
    }
}

/** What the card shows, decided in one place (pure, so it is unit-tested). */
object HeutePlan {
    /** From 18:00 on the card also lists tomorrow's appointments. */
    const val TOMORROW_FROM_HOUR = 18

    fun showTomorrow(hourOfDay: Int): Boolean = hourOfDay >= TOMORROW_FROM_HOUR

    /** "Stand 14:05": when the shown data was built (the server's time), else when the phone fetched it. */
    fun stand(data: HeuteData, fetchedAtMs: Long?, zone: ZoneId = ZoneId.systemDefault()): String? {
        val ms = data.erstelltMs ?: fetchedAtMs ?: return null
        return Lang.s(R.string.heute_stand, DateTimeFormatter.ofPattern("HH:mm").format(Instant.ofEpochMilli(ms).atZone(zone)))
    }

    /** The newest report of the local inbox that is the morning brief (a cron report titled "Morgenbrief"). */
    fun lastMorningBrief(items: List<InboxItem>): InboxItem? =
        items.filter { it.isReport && it.title.contains("morgenbrief", ignoreCase = true) && !it.title.contains("fehlgeschlagen", ignoreCase = true) }
            .maxByOrNull { it.time }

    /** The file is from another day than [today] (`yyyy-MM-dd`): the server's timer stopped, or the phone shows an old copy. */
    fun outdated(data: HeuteData, today: String): Boolean = data.datum.isNotBlank() && data.datum != today
}

/** The shown data plus how it got here. */
data class HeuteState(
    val data: HeuteData? = null,
    val loading: Boolean = false,
    /** The last fetch failed: [data] (if any) is the copy from earlier. */
    val offline: Boolean = false,
    /** When the phone last got a usable file (epoch ms). */
    val fetchedAtMs: Long? = null,
)

interface HeuteStorage {
    fun save(fetchedAtMs: Long, raw: String)
    fun load(): Pair<Long, String>?
    fun clear()
}

/** The last answer on disk, sealed with the Keystore key (calendar entries are not for other apps or a lost phone). Never throws. */
class EncryptedHeuteStorage(private val file: File, private val box: SecureBox) : HeuteStorage {
    @Synchronized
    override fun save(fetchedAtMs: Long, raw: String) {
        try {
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(box.seal("$fetchedAtMs\n$raw"))
            if (!tmp.renameTo(file)) {
                file.delete()
                tmp.renameTo(file)
            }
        } catch (e: Exception) {
            // the card still shows what is in memory
        }
    }

    @Synchronized
    override fun load(): Pair<Long, String>? = try {
        if (!file.exists()) null
        else box.open(file.readText())?.let { plain ->
            val i = plain.indexOf('\n')
            if (i < 0) null else plain.substring(0, i).toLongOrNull()?.let { it to plain.substring(i + 1) }
        }
    } catch (e: Exception) {
        null
    }

    @Synchronized
    override fun clear() {
        runCatching { file.delete() }
        runCatching { File(file.parentFile, file.name + ".tmp").delete() }
    }
}

/** Fetches `heute.json` when asked (opening the app, pulling down) and keeps the last good copy for offline. */
class HeuteRepository(
    private val scope: CoroutineScope,
    private val http: () -> DistHttp,
    private val base: () -> HttpUrl?,
    private val storage: HeuteStorage,
    private val clock: () -> Long = System::currentTimeMillis,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    private val _state = MutableStateFlow(HeuteState())
    val state: StateFlow<HeuteState> = _state.asStateFlow()
    private var job: Job? = null
    private var generation = 0

    /** Reads the saved copy (off the main thread); a copy that arrived from the server meanwhile stays. */
    fun loadSaved() {
        val gen = generation
        scope.launch {
            val saved = withContext(io) { storage.load() } ?: return@launch
            if (gen != generation || _state.value.data != null) return@launch // signed out meanwhile, or the server was faster
            val data = HeuteParser.parse(saved.second) ?: return@launch
            _state.value = _state.value.copy(data = data, fetchedAtMs = saved.first, offline = true)
        }
    }

    /** Fetches now (pull-to-refresh: [force]). A fetch that is already running is not doubled; a fresh copy is not fetched again at once. */
    fun refresh(force: Boolean = false) {
        if (job?.isActive == true) return
        val last = _state.value.let { if (it.offline) null else it.fetchedAtMs }
        if (!force && last != null && clock() - last in 0 until MIN_GAP_MS) return
        val url = base()?.let { DistEndpoint.heute(it) }
        if (url == null) {
            _state.value = _state.value.copy(offline = true)
            return
        }
        val gen = generation
        _state.value = _state.value.copy(loading = true)
        job = scope.launch {
            try {
                val text = http().text(url)
                val data = HeuteParser.parse(text)
                if (gen != generation) return@launch // signed out meanwhile: nothing of it stays
                if (data == null) {
                    _state.value = _state.value.copy(loading = false, offline = true)
                    return@launch
                }
                val now = clock()
                _state.value = HeuteState(data = data, loading = false, offline = false, fetchedAtMs = now)
                withContext(io) { storage.save(now, text) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: DistException) {
                if (gen == generation) _state.value = _state.value.copy(loading = false, offline = true)
            } catch (e: Exception) {
                if (gen == generation) _state.value = _state.value.copy(loading = false, offline = true)
            }
        }
    }

    /** Sign-out: memory and disk. */
    fun clear() {
        generation++
        job?.cancel()
        _state.value = HeuteState()
        scope.launch(io) { storage.clear() }
    }

    private companion object {
        /** Opening the app twice within this time asks the server once. */
        const val MIN_GAP_MS = 60_000L
    }
}

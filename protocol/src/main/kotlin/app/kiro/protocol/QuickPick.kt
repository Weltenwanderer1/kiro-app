package app.kiro.protocol

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/*
 * 0.13: the model quick picker of an empty new chat (three recent models and one recommended one) and the set of providers the
 * chat offers ("Offer in chat"). Everything here belongs to ONE server: the [QuickPickStore] the hub is given is that server's
 * (server 1 keeps the plain key names, server n gets `@<n>`, see the app's ServerScope).
 */

/** A small key/value store of the active server. Values are short strings (JSON); null removes the key. */
interface QuickPickStore {
    fun read(name: String): String?
    fun write(name: String, value: String?)
}

/** For tests and for hubs without storage: lives as long as the object. */
class MemoryQuickPickStore : QuickPickStore {
    val values = java.util.concurrent.ConcurrentHashMap<String, String>()
    override fun read(name: String): String? = values[name]
    override fun write(name: String, value: String?) { if (value == null) values.remove(name) else values[name] = value }
}

/**
 * Which providers the chat (model sheet, quick picker, recommendation) offers on one server. [base] says what a provider without
 * an explicit switch gets; [on]/[off] are the switches the owner set in Settings -> Models -> "Offer in chat".
 */
data class ChatOffer(val base: Base, val on: Set<String> = emptySet(), val off: Set<String> = emptySet()) {
    enum class Base {
        /** Only the old allow-list ([ModelCatalog.ALLOWED_PROVIDERS]): what a server that existed before 0.13 keeps. */
        ALLOW_LIST,

        /** Every authenticated provider: new servers, fresh installs, servers without any allow-listed provider. */
        ALL,

        /** Existed before 0.13, not decided yet: the first catalogue decides (allow-list if it has an allow-listed provider). */
        PENDING,
    }

    /** True when [slug] is offered. A [Base.PENDING] offer must be [resolve]d first; until then it behaves like the allow-list. */
    fun allows(slug: String): Boolean = when {
        slug in on -> true
        slug in off -> false
        base == Base.ALL -> true
        else -> slug in ModelCatalog.ALLOWED_PROVIDERS
    }

    /** [Base.PENDING] decided against the providers the server says are authenticated; any other offer comes back as it is. */
    fun resolve(authenticated: Collection<String>): ChatOffer =
        if (base != Base.PENDING) this
        else copy(base = if (authenticated.any { it in ModelCatalog.ALLOWED_PROVIDERS }) Base.ALLOW_LIST else Base.ALL)

    /** The switch of one provider changed (on the resolved offer). */
    fun with(slug: String, enabled: Boolean): ChatOffer =
        if (enabled) copy(on = on + slug, off = off - slug) else copy(on = on - slug, off = off + slug)

    /** [catalog] narrowed to the offered providers; the agent's default stays (it is what a new chat starts with anyway). */
    fun filter(catalog: ModelCatalog): ModelCatalog = catalog.copy(groups = catalog.groups.filter { allows(it.slug) })

    fun encode(): String = buildJsonObject {
        put("base", base.name.lowercase())
        put("on", buildJsonArray { on.sorted().forEach { add(it) } })
        put("off", buildJsonArray { off.sorted().forEach { add(it) } })
    }.toString()

    companion object {
        const val KEY = "chat_offer"

        /** Nothing stored: a server added from 0.13 on (or a fresh install) offers every authenticated provider. */
        val DEFAULT = ChatOffer(Base.ALL)

        fun decode(text: String?): ChatOffer {
            val o = text?.let { runCatching { GatewayJson.parseToJsonElement(it) as? JsonObject }.getOrNull() } ?: return DEFAULT
            val base = when (o.str("base")) {
                "allow_list" -> Base.ALLOW_LIST
                "pending" -> Base.PENDING
                else -> Base.ALL
            }
            return ChatOffer(base, o.strings("on").toSet(), o.strings("off").toSet())
        }

        fun load(store: QuickPickStore): ChatOffer = decode(store.read(KEY))
        fun save(store: QuickPickStore, offer: ChatOffer) = store.write(KEY, offer.encode())

        /**
         * The offer of the store for the catalogue [all] (every authenticated provider): a pending decision is taken now and written
         * down, so a later catalogue without an allow-listed provider (a login that expired for a moment) does not change it again.
         */
        fun settle(store: QuickPickStore, all: ModelCatalog): ChatOffer {
            val stored = load(store)
            if (stored.base != Base.PENDING) return stored
            val resolved = stored.resolve(all.groups.map { it.slug })
            save(store, resolved)
            return resolved
        }
    }
}

/** True for an Anthropic frontier tier (Opus, Fable): the same rule as Hermes `_is_anthropic_frontier_tier`. */
fun isFrontierTier(modelId: String): Boolean {
    val base = modelId.substringAfterLast('/').substringBefore(':').lowercase()
    if (!base.startsWith("claude-")) return false
    return "opus-" in base || "fable-" in base
}

/** True when [option] can be picked in [this] catalogue (its default, or a model of an offered provider). */
fun ModelCatalog.offers(option: ModelOption): Boolean {
    default?.let { if (it.id == option.id && sameProvider(it.provider, option.provider)) return true }
    return groups.any { g -> sameProvider(g.slug, option.provider) && (g.main + g.more).any { it.id == option.id } }
}

/** The provider block's title for [slug] (as the model sheet names it), or the slug itself. */
fun ModelCatalog.providerTitle(slug: String): UiText =
    groups.firstOrNull { sameProvider(it.slug, slug) }?.title ?: ModelCatalog.ALLOWED_PROVIDERS[slug] ?: verbatim(slug)

/** One row of the quick picker. */
data class QuickEntry(val option: ModelOption, val providerTitle: UiText, val role: Role, val isNew: Boolean = false) {
    enum class Role { RECENT, RECOMMENDED }
}

data class QuickPickState(val recent: List<QuickEntry> = emptyList(), val recommended: QuickEntry? = null) {
    val entries: List<QuickEntry> get() = recent + listOfNotNull(recommended)
    val isEmpty: Boolean get() = recent.isEmpty() && recommended == null
}

/**
 * The quick picker of one agent ([profile]) on one server. Recent models are recorded only from turns that really ran ([recordTurn]);
 * the recommendation comes from the server's own curation ([recommend] = `GET api/model/recommended-default`), is cached for
 * [CACHE_MS], and never blocks: [refresh] gives up after [timeoutMs]. Nothing here writes to the server.
 */
class QuickPicker(
    val profile: String,
    private val store: QuickPickStore,
    /** The server's recommended model for a provider slug; "" or null = none. Throws on errors (404 = an older server). */
    private val recommend: (suspend (provider: String) -> String?)? = null,
    private val clock: () -> Long = System::currentTimeMillis,
    private val timeoutMs: Long = 10_000,
) {
    private val _state = MutableStateFlow(QuickPickState())
    val state: StateFlow<QuickPickState> = _state.asStateFlow()
    private val lock = Mutex()

    private val recentKey = "quick_recent_$profile"
    private val cacheKey = "quick_reco_cache_$profile"
    private val seenKey = "quick_reco_seen_$profile"
    private val newKey = "quick_reco_new_$profile"

    /** Stored recent models, newest first (up to [MAX_STORED]). */
    fun recents(): List<ModelOption> = decodeOptions(store.read(recentKey))

    /**
     * A turn of this agent ran with [selection] (what the server confirmed for the session). [catalog] maps the provider the session
     * reports (`custom:mistral`) to the catalogue's slug, and gives a provider when the session only named the model.
     */
    fun recordTurn(selection: ModelSelection, catalog: ModelCatalog?) {
        val model = selection.model?.takeIf { it.isNotBlank() } ?: return
        val provider = providerOf(model, selection.provider?.takeIf { it.isNotBlank() }, catalog) ?: return
        val option = ModelOption(provider, model)
        val list = listOf(option) + recents().filterNot { same(it, option, catalog) }
        store.write(recentKey, encodeOptions(list.take(MAX_STORED)))
        // Used once: the "New" badge is gone.
        badge()?.let { if (it.option.id == model) store.write(newKey, null) }
    }

    private fun providerOf(model: String, provider: String?, catalog: ModelCatalog?): String? {
        if (catalog == null) return provider?.removePrefix("custom:")
        if (provider != null) return catalog.groups.firstOrNull { catalog.sameProvider(it.slug, provider) }?.slug ?: provider.removePrefix("custom:")
        val holders = catalog.groups.filter { g -> (g.main + g.more).any { it.id == model } }
        if (holders.size == 1) return holders.single().slug
        return catalog.default?.takeIf { it.id == model }?.provider
    }

    private fun same(a: ModelOption, b: ModelOption, catalog: ModelCatalog?): Boolean =
        a.id == b.id && (catalog?.sameProvider(a.provider, b.provider) ?: (a.provider.removePrefix("custom:") == b.provider.removePrefix("custom:")))

    /**
     * The recent entries [catalog] still offers, at most three; with no history at all the agent's default is the first. An older
     * version is shown as the newest of its line (0.16).
     */
    fun recentEntries(catalog: ModelCatalog): List<QuickEntry> {
        val stored = recents()
        val source = if (stored.isEmpty()) listOfNotNull(catalog.default) else stored
        return source.filter { catalog.offers(it) }.map { catalog.newestOf(it) }
            .distinctBy { it.provider.removePrefix("custom:") to it.id }
            .take(SHOWN_RECENTS)
            .map { QuickEntry(it, catalog.providerTitle(it.provider), QuickEntry.Role.RECENT) }
    }

    /**
     * Builds the picker for [catalog] (already narrowed to the offered providers): the recent entries at once, the recommendation
     * when it is known (cache or server). Null clears the picker (nothing to offer).
     */
    suspend fun refresh(catalog: ModelCatalog?) {
        if (catalog == null) { _state.value = QuickPickState(); return }
        val recent = recentEntries(catalog)
        _state.value = QuickPickState(recent, _state.value.recommended?.takeIf { r ->
            catalog.offers(r.option) && catalog.newestOf(r.option) == r.option && recent.none { same(it.option, r.option, catalog) }
        })
        val reco = try {
            lock.withLock { recommendation(catalog, recent) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
        _state.value = QuickPickState(recent, reco)
    }

    private suspend fun recommendation(catalog: ModelCatalog, recent: List<QuickEntry>): QuickEntry? {
        val now = clock()
        val cache = readCache()?.takeIf { now - it.first in 0 until CACHE_MS }
        val answers = LinkedHashMap(cache?.second.orEmpty())
        val startedAt = cache?.first ?: now
        fun usable(provider: String, model: String?): ModelOption? {
            if (model.isNullOrBlank() || isFrontierTier(model)) return null
            val o = catalog.newestOf(ModelOption(provider, model))
            // A free recommendation must not silently become a paid one. The complete picker still offers both.
            if (model.endsWith(":free", ignoreCase = true) && !o.id.endsWith(":free", ignoreCase = true)) return null
            if (!catalog.offers(o) || recent.any { same(it.option, o, catalog) }) return null
            return o
        }
        var picked: ModelOption? = null
        withTimeoutOrNull(timeoutMs) {
            for (g in catalog.groups) {
                val model = if (answers.containsKey(g.slug)) answers[g.slug] else {
                    val fetched = fetch(g.slug) ?: continue // an error: not cached, the next provider is asked
                    answers[g.slug] = fetched
                    writeCache(startedAt, answers)
                    fetched
                }
                val candidate = usable(g.slug, model)
                if (candidate != null) { picked = candidate; break }
            }
        }
        val option = picked ?: return null
        return QuickEntry(option, catalog.providerTitle(option.provider), QuickEntry.Role.RECOMMENDED, isNew = noteShown(option, now))
    }

    /** The server's answer for [slug]: the model id, "" for none (also a route the server does not have), null for an error. */
    private suspend fun fetch(slug: String): String? {
        val source = recommend ?: return ""
        return try {
            source(slug)?.trim().orEmpty()
        } catch (e: CancellationException) {
            throw e
        } catch (e: AdminException) {
            if (e.failure == AdminFailure.NOT_OFFERED) "" else null
        } catch (e: Exception) {
            null
        }
    }

    /** Remembers that [option] was recommended; true when it carries the "New" badge. The first recommendation only sets the baseline. */
    private fun noteShown(option: ModelOption, now: Long): Boolean {
        val seen = store.read(seenKey)?.let { decodeStrings(it) }
        if (seen == null) {
            store.write(seenKey, encodeStrings(setOf(option.id)))
            return false
        }
        if (option.id !in seen) {
            store.write(seenKey, encodeStrings((seen + option.id).toList().takeLast(MAX_SEEN).toSet()))
            store.write(newKey, buildJsonObject { put("p", option.provider); put("m", option.id); put("at", now) }.toString())
        }
        val b = badge() ?: return false
        if (now - b.atMs !in 0 until NEW_MS) {
            store.write(newKey, null)
            return false
        }
        return b.option.id == option.id
    }

    private data class Badge(val option: ModelOption, val atMs: Long)

    private fun badge(): Badge? {
        val o = store.read(newKey)?.let { runCatching { GatewayJson.parseToJsonElement(it) as? JsonObject }.getOrNull() } ?: return null
        val m = o.str("m") ?: return null
        return Badge(ModelOption(o.str("p").orEmpty(), m), o.long("at") ?: 0)
    }

    private fun readCache(): Pair<Long, Map<String, String>>? {
        val o = store.read(cacheKey)?.let { runCatching { GatewayJson.parseToJsonElement(it) as? JsonObject }.getOrNull() } ?: return null
        val at = o.long("at") ?: return null
        val answers = (o.obj("answers") ?: JsonObject(emptyMap())).mapNotNull { (k, v) -> (v as? JsonPrimitive)?.contentOrNull?.let { k to it } }.toMap()
        return at to answers
    }

    private fun writeCache(at: Long, answers: Map<String, String>) {
        store.write(cacheKey, buildJsonObject { put("at", at); put("answers", buildJsonObject { answers.forEach { (k, v) -> put(k, v) } }) }.toString())
    }

    companion object {
        const val SHOWN_RECENTS = 3
        const val MAX_STORED = 6
        const val MAX_SEEN = 50
        const val CACHE_MS = 12L * 60 * 60 * 1000
        const val NEW_MS = 14L * 24 * 60 * 60 * 1000

        private fun encodeOptions(list: List<ModelOption>): String =
            buildJsonArray { list.forEach { o -> add(buildJsonObject { put("p", o.provider); put("m", o.id) }) } }.toString()

        private fun decodeOptions(text: String?): List<ModelOption> {
            val a = text?.let { runCatching { GatewayJson.parseToJsonElement(it) as? JsonArray }.getOrNull() } ?: return emptyList()
            return a.mapNotNull { e -> (e as? JsonObject)?.let { o -> val p = o.str("p"); val m = o.str("m"); if (p.isNullOrBlank() || m.isNullOrBlank()) null else ModelOption(p, m) } }
        }

        private fun encodeStrings(s: Set<String>): String = buildJsonArray { s.forEach { add(it) } }.toString()

        private fun decodeStrings(text: String): Set<String> =
            runCatching { (GatewayJson.parseToJsonElement(text) as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }?.toSet() }.getOrNull() ?: emptySet()
    }
}

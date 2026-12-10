package app.kiro.protocol

import kotlinx.serialization.json.JsonObject

/** Which model and thinking depth a conversation runs with (all parts optional: the gateway may not tell). */
data class ModelSelection(
    val model: String? = null,
    val provider: String? = null,
    val effort: String? = null,
) {
    /** Chip text, e.g. `Sonnet 5.5 · hoch`; empty while nothing is known. */
    fun chipLabel(): String {
        val m = model?.let { ModelNames.shortName(it) }
        val e = effort?.let { ModelNames.effortLabel(it) }
        return listOfNotNull(m, e).joinToString(" · ")
    }
}

/**
 * Text of the chip in the chat header: confirmed values with unconfirmed picks laid over them ("…" marks those);
 * a new chat that knows nothing yet shows the profile default from [catalog].
 */
fun ChatScreenState.chipText(catalog: ModelCatalog?): String {
    val sel = shownSelection
    val default = catalog?.default
    val filled = if (sel.model == null && default != null) sel.copy(model = default.id, provider = default.provider) else sel
    val base = filled.chipLabel().ifBlank { "Modell" }
    return if (pending != null) "$base …" else base
}

/** Friendly German names for the handful of models the owner actually uses; unknown ids show as themselves. */
object ModelNames {
    /** Order matters: it is the order of the main list. */
    private val known = linkedMapOf(
        "claude-opus-5-5[1m]" to ("Claude Opus 5.5" to "Opus 5.5"),
        "claude-sonnet-5-5[1m]" to ("Claude Sonnet 5.5" to "Sonnet 5.5"),
        "claude-haiku-5-5[1m]" to ("Claude Haiku 5.5 (schnell)" to "Haiku 5.5"),
        "deepseek-v4-1-flash-1017" to ("DeepSeek V4.1 Flash" to "DeepSeek V4.1 Flash"),
        "mistral-large-4" to ("Mistral Large 4" to "Mistral Large 4"),
    )

    fun isFeatured(id: String) = id in known

    fun featuredRank(id: String): Int = known.keys.indexOf(id).let { if (it < 0) Int.MAX_VALUE else it }

    fun displayName(id: String): String = known[id]?.first ?: id

    fun shortName(id: String): String = known[id]?.second ?: id

    fun effortLabel(effort: String): String = when (effort.lowercase()) {
        EFFORT_OFF -> "Denken aus"
        "low" -> "niedrig"
        "medium" -> "mittel"
        "high" -> "hoch"
        else -> effort
    }

    /** The three depths the sheet offers, in display order. */
    val efforts: List<String> = listOf("low", "medium", "high")

    /** The server's "thinking off" (`reasoning` = none). Offered for live conversations only, the chat sheet keeps [efforts]. */
    const val EFFORT_OFF = "none"

    /** What the live-conversation settings offer: [EFFORT_OFF] first, then [efforts]. */
    val liveEfforts: List<String> = listOf(EFFORT_OFF) + efforts

    fun effortChoiceLabel(effort: String): String = when (effort) {
        EFFORT_OFF -> "Aus"
        "low" -> "Niedrig"
        "medium" -> "Mittel"
        "high" -> "Hoch"
        else -> effort
    }
}

/** One selectable model: [provider] is the gateway slug that goes on the wire. */
data class ModelOption(val provider: String, val id: String) {
    val name: String get() = ModelNames.displayName(id)
}

/** One provider block of the sheet: the main list first, everything else under "Weitere". */
data class ProviderGroup(
    val slug: String,
    val title: String,
    val main: List<ModelOption>,
    val more: List<ModelOption>,
    /** Provider ids the gateway also uses for this provider (`custom:mistral` for `mistral`). */
    val aliases: Set<String> = emptySet(),
)

/**
 * The model catalogue of one profile, already filtered to the providers the owner pays for.
 * [defaultModel]/[defaultProvider] are the profile's standard (what a new chat starts with).
 */
data class ModelCatalog(
    val defaultModel: String?,
    val defaultProvider: String?,
    val groups: List<ProviderGroup>,
) {
    val default: ModelOption? get() = if (defaultModel != null && defaultProvider != null) ModelOption(defaultProvider, defaultModel) else null

    /** True when [model]/[provider] (as reported by the session) is [option], tolerating `custom:` aliases. */
    fun matches(option: ModelOption, model: String?, provider: String?): Boolean {
        if (model == null || model != option.id) return false
        if (provider == null) return true
        return sameProvider(option.provider, provider)
    }

    fun sameProvider(a: String, b: String): Boolean {
        val x = canonical(a)
        val y = canonical(b)
        if (x == y) return true
        val g = groups.firstOrNull { canonical(it.slug) == x || it.aliases.any { al -> canonical(al) == x } }
        return g != null && (canonical(g.slug) == y || g.aliases.any { canonical(it) == y })
    }

    private fun canonical(p: String) = p.removePrefix("custom:")

    companion object {
        /** Providers that may be offered (Claude-Abo and Mistral-API); everything else costs money or has expired. */
        val ALLOWED_PROVIDERS: Map<String, String> = linkedMapOf(
            "claude-subscription-directsdk-experimental" to "Claude-Abo",
            "mistral" to "Mistral-API",
        )

        fun parse(o: JsonObject, allowed: Map<String, String> = ALLOWED_PROVIDERS): ModelCatalog {
            val groups = mutableListOf<ProviderGroup>()
            for (p in o.arr("providers").orEmpty()) {
                val po = p as? JsonObject ?: continue
                val slug = po.str("slug") ?: continue
                val title = allowed[slug] ?: continue
                if (po.bool("authenticated") == false) continue
                val ids = po.strings("models").filter { it.isNotBlank() }.distinct()
                if (ids.isEmpty()) continue
                val (featured, rest) = ids.partition { ModelNames.isFeatured(it) }
                groups += ProviderGroup(
                    slug = slug,
                    title = title,
                    main = featured.sortedBy { ModelNames.featuredRank(it) }.map { ModelOption(slug, it) },
                    more = rest.map { ModelOption(slug, it) },
                    aliases = po.strings("aliases").toSet(),
                )
            }
            // The order of the allow-list, not of the server, so Claude-Abo stays on top.
            val order = allowed.keys.toList()
            return ModelCatalog(o.str("model"), o.str("provider"), groups.sortedBy { order.indexOf(it.slug) })
        }
    }
}

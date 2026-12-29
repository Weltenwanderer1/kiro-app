package app.kiro.protocol

import kotlinx.serialization.json.JsonObject

/** Which model and thinking depth a conversation runs with (all parts optional: the gateway may not tell). */
data class ModelSelection(
    val model: String? = null,
    val provider: String? = null,
    val effort: String? = null,
) {
    /** Chip text, e.g. `Sonnet 5.5 · high`; blank while nothing is known. */
    fun chipLabel(): UiText {
        val m = model?.let { verbatim(ModelNames.shortName(it)) }
        val e = effort?.let { ModelNames.effortLabel(it) }
        return UiText.Joined(listOfNotNull(m, e), " · ")
    }
}

/**
 * The chip shows a session's confirmed choice. A draft can preview a choice (marked with "…") before any session exists.
 */
fun ChatScreenState.chipText(catalog: ModelCatalog?): UiText {
    val sel = shownSelection
    val default = catalog?.default.takeIf { sessionId == null }
    val filled = if (sel.model == null && default != null) sel.copy(model = default.id, provider = default.provider) else sel
    val label = filled.chipLabel()
    val base = if ((label as UiText.Joined).parts.isEmpty()) msg(MsgId.MODEL_CHIP_EMPTY) else label
    return if (sessionId == null && pending != null) UiText.Joined(listOf(base, verbatim("…")), " ") else base
}

/** Friendly names for the handful of models the owner actually uses; unknown ids show as themselves. */
object ModelNames {
    /** Order matters: it is the order of the main list. */
    private val known = linkedMapOf(
        "claude-opus-5-5[1m]" to ("Claude Opus 5.5" to "Opus 5.5"),
        "claude-sonnet-5-5[1m]" to ("Claude Sonnet 5.5" to "Sonnet 5.5"),
        "claude-haiku-5-5[1m]" to ("Claude Haiku 5.5" to "Haiku 5.5"),
        "deepseek-v4-1-flash-1017" to ("DeepSeek V4.1 Flash" to "DeepSeek V4.1 Flash"),
        "mistral-large-4" to ("Mistral Large 4" to "Mistral Large 4"),
    )

    fun isFeatured(id: String) = id in known

    fun featuredRank(id: String): Int = known.keys.indexOf(id).let { if (it < 0) Int.MAX_VALUE else it }

    /** The long name; Haiku carries a language-dependent suffix ("fast"). */
    fun displayName(id: String): UiText =
        if (id == HAIKU) msg(MsgId.MODEL_HAIKU_NAME) else verbatim(known[id]?.first ?: id)

    /** Plain long name without any language-dependent part (logs, tests). */
    fun plainName(id: String): String = known[id]?.first ?: id

    fun shortName(id: String): String = known[id]?.second ?: id

    private const val HAIKU = "claude-haiku-5-5[1m]"

    fun effortLabel(effort: String): UiText = when (effort.lowercase()) {
        EFFORT_OFF -> msg(MsgId.THINKING_OFF)
        "low" -> msg(MsgId.EFFORT_LOW)
        "medium" -> msg(MsgId.EFFORT_MEDIUM)
        "high" -> msg(MsgId.EFFORT_HIGH)
        else -> verbatim(effort)
    }

    /** The three depths the sheet offers, in display order. */
    val efforts: List<String> = listOf("low", "medium", "high")

    /** The server's "thinking off" (`reasoning` = none). Offered for live conversations only, the chat sheet keeps [efforts]. */
    const val EFFORT_OFF = "none"

    /** What the live-conversation settings offer: [EFFORT_OFF] first, then [efforts]. */
    val liveEfforts: List<String> = listOf(EFFORT_OFF) + efforts

    fun effortChoiceLabel(effort: String): UiText = when (effort) {
        EFFORT_OFF -> msg(MsgId.EFFORT_CHOICE_OFF)
        "low" -> msg(MsgId.EFFORT_CHOICE_LOW)
        "medium" -> msg(MsgId.EFFORT_CHOICE_MEDIUM)
        "high" -> msg(MsgId.EFFORT_CHOICE_HIGH)
        else -> verbatim(effort)
    }
}

/** One selectable model: [provider] is the gateway slug that goes on the wire. */
data class ModelOption(val provider: String, val id: String) {
    val name: UiText get() = ModelNames.displayName(id)
}

/** One provider's models, with familiar models ordered before the rest. */
data class ProviderGroup(
    val slug: String,
    val title: UiText,
    val main: List<ModelOption>,
    val more: List<ModelOption>,
    /** Provider ids the gateway also uses for this provider (`custom:mistral` for `mistral`). */
    val aliases: Set<String> = emptySet(),
)

/**
 * The model catalogue of one profile. A chat's saved offer can give a filtered view of these groups.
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
        val ALLOWED_PROVIDERS: Map<String, UiText> = linkedMapOf(
            "claude-subscription-directsdk-experimental" to msg(MsgId.PROVIDER_CLAUDE),
            "mistral" to msg(MsgId.PROVIDER_MISTRAL),
        )

        fun parse(o: JsonObject, allowed: Map<String, UiText> = ALLOWED_PROVIDERS, includeAuthenticatedEmpty: Boolean = false): ModelCatalog {
            val groups = mutableListOf<ProviderGroup>()
            for (p in o.arr("providers").orEmpty()) {
                val po = p as? JsonObject ?: continue
                val slug = po.str("slug") ?: continue
                val title = allowed[slug] ?: continue
                val authenticated = po.bool("authenticated")
                if (authenticated == false) continue
                val ids = po.strings("models").filter { it.isNotBlank() }.distinct()
                if (ids.isEmpty() && !(includeAuthenticatedEmpty && authenticated == true)) continue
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

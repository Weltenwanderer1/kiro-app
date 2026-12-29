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

/** Friendly names: Claude ids are read as a scheme (so a new version has its name at once), a few others by hand, the rest shows as it is. */
object ModelNames {
    private val known = mapOf(
        "deepseek-v4-1-flash-1017" to "DeepSeek V4.1 Flash",
        "mistral-large-4" to "Mistral Large 4",
    )
    private val CLAUDE = Regex("claude-([a-z]{1,20})-(\\d{1,2})(?:-(\\d{1,2}))?(?:-\\d{8})?(?:\\[1m])?")

    /** "Opus 5.6" for `claude-opus-5-6[1m]`; null for any other scheme. */
    private fun claude(id: String): String? = CLAUDE.matchEntire(id)?.let { m ->
        val (family, major, minor) = m.destructured
        family.replaceFirstChar { it.uppercaseChar() } + " " + major + if (minor.isEmpty()) "" else ".$minor"
    }

    /** The long name; Haiku carries a language-dependent suffix ("fast"). */
    fun displayName(id: String): UiText {
        val c = claude(id)
        return if (c != null && c.startsWith("Haiku ")) msg(MsgId.MODEL_HAIKU_NAME, "Claude $c") else verbatim(plainName(id))
    }

    /** Plain long name without any language-dependent part (logs, tests). */
    fun plainName(id: String): String = claude(id)?.let { "Claude $it" } ?: known[id] ?: id

    fun shortName(id: String): String = claude(id) ?: known[id] ?: id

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

/** One provider's models in the server's order: [main] the newest of every line ([ModelLines]), [more] the older versions and variants. */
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

    /** What replaces [option] when it is an older version: the newest of its line at the same provider, otherwise [option] itself. */
    fun newestOf(option: ModelOption): ModelOption {
        val g = groups.firstOrNull { sameProvider(it.slug, option.provider) } ?: return option
        val id = ModelLines.successor(option.id, g.main.map { it.id }) ?: return option
        return if (id == option.id) option else ModelOption(g.slug, id)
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
                val newest = ModelLines.newest(ids).toSet()
                groups += ProviderGroup(
                    slug = slug,
                    title = title,
                    main = ids.filter { it in newest }.map { ModelOption(slug, it) },
                    more = ids.filterNot { it in newest }.map { ModelOption(slug, it) },
                    aliases = po.strings("aliases").toSet(),
                )
            }
            // The order of the allow-list, not of the server, so Claude-Abo stays on top.
            val order = allowed.keys.toList()
            return ModelCatalog(o.str("model"), o.str("provider"), groups.sortedBy { order.indexOf(it.slug) })
        }
    }
}

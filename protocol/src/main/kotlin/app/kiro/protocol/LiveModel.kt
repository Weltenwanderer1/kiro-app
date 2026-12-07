package app.kiro.protocol

/**
 * "Modell für Live-Gespräche" (0.9): which model and thinking depth a new live conversation starts with. [provider]/[model]
 * are null as long as the user never chose one: then the default applies (Claude Haiku, found in the server's list).
 */
data class LiveModelChoice(
    val provider: String? = null,
    val model: String? = null,
    val effort: String = LiveModel.DEFAULT_EFFORT,
) {
    val explicit: ModelOption? get() = if (provider != null && model != null) ModelOption(provider, model) else null
}

/** What a live start does with the choice: the model to pick ([option] null = the profile's own default), the depth, and a short German hint. */
data class LiveModelResolution(
    val option: ModelOption?,
    val effort: String,
    /** Set when the saved model is gone from the server: shown once as a snackbar and in the settings. */
    val notice: String? = null,
)

object LiveModel {
    /** "low" again since 0.9.1: "none" (thinking off, `reasoning`=none) is still pickable but measured no latency gain with Haiku. */
    const val DEFAULT_EFFORT = "low"

    /** The provider the default model lives with (the Claude subscription). */
    const val DEFAULT_PROVIDER = "claude-subscription-directsdk-experimental"

    /** Used while the server's list is not (yet) known; real ids are looked up in the catalogue ([resolve]). */
    val FALLBACK_DEFAULT = ModelOption(DEFAULT_PROVIDER, "claude-haiku-5-5[1m]")

    fun effortOrDefault(effort: String?): String = effort?.takeIf { it in ModelNames.liveEfforts } ?: DEFAULT_EFFORT

    /** Every model the server offers (main lists first), in the order of the sheet. */
    fun options(catalog: ModelCatalog): List<ModelOption> = catalog.groups.flatMap { it.main + it.more }

    /** The first Haiku of the Claude subscription (a newer Haiku keeps working without an app update). */
    fun defaultHaiku(catalog: ModelCatalog): ModelOption? =
        catalog.groups.firstOrNull { it.slug == DEFAULT_PROVIDER }?.let { g -> (g.main + g.more).firstOrNull { "haiku" in it.id.lowercase() } }

    /**
     * Turns the saved [choice] into what the new session gets. With no [catalog] (not loaded, e.g. no connection yet) the choice
     * is taken as it is and the gateway has the last word. With one: a model the server no longer offers is not sent; the
     * session then starts on the server's default and [LiveModelResolution.notice] says so.
     */
    fun resolve(catalog: ModelCatalog?, choice: LiveModelChoice): LiveModelResolution {
        val effort = effortOrDefault(choice.effort)
        val saved = choice.explicit
        if (catalog == null) return LiveModelResolution(saved ?: FALLBACK_DEFAULT, effort)
        if (saved != null) {
            val found = options(catalog).firstOrNull { it.id == saved.id && catalog.sameProvider(it.provider, saved.provider) }
            return if (found != null) LiveModelResolution(found, effort)
            else LiveModelResolution(null, effort, "„${ModelNames.shortName(saved.id)}“ gibt es am Server nicht mehr – das Live-Gespräch nutzt das Standardmodell.")
        }
        val haiku = defaultHaiku(catalog)
        return if (haiku != null) LiveModelResolution(haiku, effort)
        else LiveModelResolution(null, effort, "Haiku gibt es am Server nicht mehr – das Live-Gespräch nutzt das Standardmodell.")
    }

    /** One line for the settings: what a live conversation will use, or why it falls back. */
    fun summary(catalog: ModelCatalog?, choice: LiveModelChoice): String {
        val r = resolve(catalog, choice)
        val depth = if (r.effort == ModelNames.EFFORT_OFF) "Denken aus" else "Denktiefe ${ModelNames.effortChoiceLabel(r.effort).lowercase()}"
        val model = r.option?.let { ModelNames.displayName(it.id) } ?: catalog?.default?.let { "Standard (${ModelNames.displayName(it.id)})" } ?: "Standardmodell"
        return "$model · $depth"
    }
}

package app.kiro.protocol

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/*
 * 0.12: the two admin pages of the settings, on the dashboard routes of the active server (same listener, same cookie login;
 * `hermes_cli/web_routers/models.py` and `config_env.py`):
 *
 *   GET  api/model/info?profile=       the default model of an agent (public on the listener)
 *   GET  api/model/options?profile=    providers with their model lists (`&refresh=true` busts the server's cache)
 *   GET  api/model/recommended-default?provider=&profile=   0.13: the server's cost-safe default of a provider (quick picker)
 *   POST api/model/set?profile=        {scope:"main", provider, model[, confirm_expensive_model]} -> {ok} | {ok:false, confirm_required, confirm_message}
 *   GET  api/env?profile=              every known env var with `is_set` and a REDACTED preview
 *   POST api/providers/validate        {key, value} -> {ok, reachable, message}
 *   PUT  api/env?profile=              {key, value, provider_setup:true}
 *   DELETE api/env?profile=            {key}
 *
 * `POST api/env/reveal` exists on the server and is NEVER called: the app shows only `redacted_value`. A key value lives in the
 * text field and in the one request body of [ServerAdminBackend.validateKey] / [ServerAdminBackend.saveKey]; it is wrapped in
 * [Secret] so that no log line, exception message or `toString()` can carry it.
 */

/** Why an admin call did not give an answer (the server was reachable, or [ServerUnreachableException] is thrown instead). */
enum class AdminFailure {
    /** 401/403/404: this login or this server does not offer the route. */
    NOT_OFFERED,

    /** 503 "Restart required: ..." (the server runs stale code after an update); [AdminException.serverText] says what to do. */
    RESTART_REQUIRED,

    /** 400/409/422: the server refused the request; [AdminException.serverText] is its reason. */
    REJECTED,

    /** Anything else the server answered with an error status. */
    SERVER_ERROR,
}

class AdminException(val failure: AdminFailure, val code: Int, val serverText: String? = null) : Exception("admin ${failure.name.lowercase()} HTTP $code")

/** A value that must not leak: [toString] is fixed and there is no `equals`/`hashCode` on the content. Read it once with [reveal]. */
class Secret(private val value: String) {
    fun reveal(): String = value
    val isBlank: Boolean get() = value.isBlank()
    override fun toString(): String = "Secret(…)"
    override fun equals(other: Any?): Boolean = this === other
    override fun hashCode(): Int = System.identityHashCode(this)
}

/** `GET api/model/info`: what a NEW conversation of the agent starts with. [model] is blank while the agent has none. */
data class AgentModelInfo(val model: String, val provider: String, val contextLength: Long?) {
    val isSet: Boolean get() = model.isNotBlank()

    companion object {
        fun parse(o: JsonObject) = AgentModelInfo(
            model = o.str("model").orEmpty().trim(),
            provider = o.str("provider").orEmpty().trim(),
            contextLength = o.long("effective_context_length")?.takeIf { it > 0 },
        )
    }
}

/** What `POST api/model/set` answered. */
sealed interface ModelSetResult {
    data object Saved : ModelSetResult

    /** `confirm_required`: the model costs more than the server's guard allows without a yes; [message] is the server's warning. */
    data class ConfirmRequired(val message: String) : ModelSetResult
}

/** One env var as `GET api/env` describes it. [redactedValue] is the server's own preview (`sk-…a1b2`); the real value is never fetched. */
data class EnvRow(
    val envVar: String,
    val isSet: Boolean,
    val redactedValue: String?,
    val description: String,
    val url: String?,
    val category: String,
    val isPassword: Boolean,
    val provider: String,
    val providerLabel: String,
    val providerPrimary: Boolean,
    val advanced: Boolean,
    val channelManaged: Boolean,
    val custom: Boolean,
) {
    companion object {
        fun parseAll(o: JsonObject): List<EnvRow> = o.entries.mapNotNull { (name, v) ->
            val r = v as? JsonObject ?: return@mapNotNull null
            EnvRow(
                envVar = name,
                isSet = r.bool("is_set") == true,
                redactedValue = r.str("redacted_value")?.takeIf { it.isNotBlank() },
                description = r.str("description").orEmpty().trim(),
                url = r.str("url")?.trim()?.takeIf { it.startsWith("https://") || it.startsWith("http://") },
                category = r.str("category").orEmpty(),
                isPassword = r.bool("is_password") == true,
                provider = r.str("provider").orEmpty(),
                providerLabel = r.str("provider_label").orEmpty().trim(),
                providerPrimary = r.bool("provider_primary") == true,
                advanced = r.bool("advanced") == true,
                channelManaged = r.bool("channel_managed") == true,
                custom = r.bool("custom") == true,
            )
        }
    }
}

/** `POST api/providers/validate`. */
sealed interface KeyCheck {
    /** The provider accepted the key, or has no probe (then the answer is `ok` and `reachable:false`; see [Unchecked]). */
    data object Accepted : KeyCheck

    /** `ok:false, reachable:true`: the key is bad. [message] is the server's English text. */
    data class Rejected(val message: String?) : KeyCheck

    /** `reachable:false` (the provider could not be asked, or there is no probe for it): the key may still be fine. */
    data object Unchecked : KeyCheck
}

/** One line of the API keys page: a provider (or one other key) with the var it is stored in. */
data class KeyProvider(
    val id: String,
    val label: String,
    /** The env var a new value is written to. */
    val envVar: String,
    val isSet: Boolean,
    val redacted: String?,
    val url: String?,
    val description: String,
    /** Every var of this entry that holds a value (the primary [envVar] and/or aliases such as an OAuth token). */
    val setVars: List<String>,
    /** Hidden unless "Show all" (advanced, channel-managed, or a key nobody asked for). */
    val hidden: Boolean,
    /** Keys outside the provider catalogue (tools, custom): grouped last. */
    val other: Boolean,
    /**
     * False when the server flagged no var of this provider as its primary one (`provider_primary` missing): [envVar] is then only the
     * first var of the group and may be an alias such as an OAuth token, so nothing counts as the primary var and "Remove" is never offered.
     */
    val primaryKnown: Boolean = true,
) {
    /** True when the var the app writes ([envVar]) holds a value: the only one "Remove" may delete and the one [redacted] describes. Never true while the primary var is unknown. */
    val primarySet: Boolean get() = primaryKnown && envVar in setVars

    /** Vars of this entry other than [envVar] that hold a value (e.g. `CLAUDE_CODE_OAUTH_TOKEN`): the app neither replaces nor removes them. */
    val aliasVars: List<String> get() = setVars.filter { it != envVar }

    /** Something is set, but only through an alias: the row says so and offers no "Remove". */
    val aliasOnly: Boolean get() = isSet && !primarySet
}

object KeyCatalog {
    /**
     * Turns the env map into the list of the page: password vars only, grouped by provider. An entry shows by default when it is the
     * provider's main key or holds a value, and is neither advanced nor channel-managed; everything else is [KeyProvider.hidden]
     * and appears with "Show all". Set entries come first inside their block, then by label.
     */
    fun providers(rows: List<EnvRow>): List<KeyProvider> {
        val secrets = rows.filter { it.isPassword }
        val byProvider = secrets.filter { it.provider.isNotBlank() }.groupBy { it.provider }
        val out = mutableListOf<KeyProvider>()
        for ((slug, group) in byProvider) {
            val flagged = group.firstOrNull { it.providerPrimary }
            val main = flagged ?: group.first() // no flag from the server: the first var names the row, but it is no safe "primary"
            val set = group.filter { it.isSet }
            // The preview belongs to the var that "Replace" writes and "Remove" deletes: the primary one, never an alias.
            val shown = if (flagged == null) null else set.firstOrNull { it.envVar == main.envVar }
            val visible = group.any { !it.advanced && !it.channelManaged && (it.providerPrimary || it.isSet) }
            out += KeyProvider(
                id = slug,
                label = main.providerLabel.ifBlank { slug },
                envVar = main.envVar,
                isSet = set.isNotEmpty(),
                redacted = shown?.redactedValue,
                url = main.url ?: group.firstNotNullOfOrNull { it.url },
                description = main.description,
                setVars = set.map { it.envVar },
                hidden = !visible,
                other = false,
                primaryKnown = flagged != null,
            )
        }
        for (r in secrets.filter { it.provider.isBlank() }) {
            out += KeyProvider(
                id = "env:${r.envVar}",
                label = r.description.ifBlank { r.envVar },
                envVar = r.envVar,
                isSet = r.isSet,
                redacted = r.redactedValue,
                url = r.url,
                description = r.description,
                setVars = if (r.isSet) listOf(r.envVar) else emptyList(),
                hidden = r.advanced || r.channelManaged || !r.isSet,
                other = true,
            )
        }
        return out.sortedWith(compareBy<KeyProvider> { it.other }.thenBy { !it.isSet }.thenBy { it.label.lowercase() })
    }
}

/** The routes. Every call may throw [AdminException] or [ServerUnreachableException] (and [AuthException] when the session ended). */
interface ServerAdminBackend {
    suspend fun modelInfo(profile: String): AgentModelInfo

    /** Every authenticated provider with its models, not narrowed to the chat sheet's allow-list ([AdminModels.catalog]). */
    suspend fun modelOptions(profile: String, refresh: Boolean): ModelCatalog

    /** The only call that changes a model. Never sends an endpoint or a key: provider and model id only. */
    suspend fun setModel(profile: String, provider: String, model: String, confirmExpensive: Boolean): ModelSetResult

    /**
     * 0.13: `GET api/model/recommended-default?provider=&profile=`, the server's cost-safe default for a provider (never a frontier
     * tier). Read-only. Blank = none; a server without the route answers 404 ([AdminFailure.NOT_OFFERED]).
     */
    suspend fun recommendedDefault(profile: String, provider: String): String = ""

    suspend fun envRows(profile: String): List<EnvRow>
    suspend fun validateKey(key: String, value: Secret): KeyCheck
    suspend fun saveKey(profile: String, key: String, value: Secret)
    suspend fun removeKey(profile: String, key: String)
}

/** The model list of the settings page: all providers the server says are authenticated, named by the server where the app has no name. */
object AdminModels {
    fun catalog(o: JsonObject, includeAuthenticatedEmpty: Boolean = false): ModelCatalog {
        val names = LinkedHashMap<String, UiText>()
        for (p in o.arr("providers").orEmpty()) {
            val po = p as? JsonObject ?: continue
            val slug = po.str("slug") ?: continue
            names[slug] = ModelCatalog.ALLOWED_PROVIDERS[slug] ?: verbatim(po.str("name")?.takeIf { it.isNotBlank() } ?: slug)
        }
        val known = ModelCatalog.ALLOWED_PROVIDERS.keys.filter { it in names }
        val ordered = LinkedHashMap<String, UiText>()
        known.forEach { ordered[it] = names.getValue(it) }
        names.forEach { (k, v) -> if (k !in ordered) ordered[k] = v }
        return ModelCatalog.parse(o, ordered, includeAuthenticatedEmpty)
    }
}

private fun adminDetail(r: RestReply): String? = (r.body?.get("detail") as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }

/** The body of a 2xx answer; any other status becomes an [AdminException]. Shared by every admin route (models, keys, voice). */
internal fun adminReply(r: RestReply): JsonObject {
    when {
        r.code in 200..299 -> return r.body ?: throw ServerUnreachableException(msg(MsgId.NOT_JSON))
        r.code == 401 || r.code == 403 || r.code == 404 -> throw AdminException(AdminFailure.NOT_OFFERED, r.code)
        r.code == 503 && adminDetail(r)?.startsWith("Restart required", ignoreCase = true) == true ->
            throw AdminException(AdminFailure.RESTART_REQUIRED, r.code, adminDetail(r))
        r.code == 400 || r.code == 409 || r.code == 422 -> throw AdminException(AdminFailure.REJECTED, r.code, adminDetail(r))
        else -> throw AdminException(AdminFailure.SERVER_ERROR, r.code)
    }
}

/** The dashboard routes over the signed-in [GatewayHttp] (cookie login, IO dispatcher, never the main thread). */
class HttpServerAdmin(private val http: GatewayHttp) : ServerAdminBackend {

    private fun ok(r: RestReply): JsonObject = adminReply(r)

    override suspend fun modelInfo(profile: String): AgentModelInfo =
        AgentModelInfo.parse(ok(http.restCall("GET", "api/model/info", mapOf("profile" to profile))))

    override suspend fun modelOptions(profile: String, refresh: Boolean): ModelCatalog {
        val q = buildMap { put("profile", profile); if (refresh) put("refresh", "true") }
        return AdminModels.catalog(ok(http.restCall("GET", "api/model/options", q)))
    }

    override suspend fun setModel(profile: String, provider: String, model: String, confirmExpensive: Boolean): ModelSetResult {
        val body = buildJsonObject {
            put("scope", "main")
            put("provider", provider)
            put("model", model)
            if (confirmExpensive) put("confirm_expensive_model", true)
        }.toString()
        val o = ok(http.restCall("POST", "api/model/set", mapOf("profile" to profile), body))
        return when {
            o.bool("confirm_required") == true -> ModelSetResult.ConfirmRequired(o.str("confirm_message").orEmpty())
            o.bool("ok") == false -> throw AdminException(AdminFailure.REJECTED, 200, o.str("error") ?: o.str("detail"))
            else -> ModelSetResult.Saved
        }
    }

    override suspend fun recommendedDefault(profile: String, provider: String): String =
        ok(http.restCall("GET", "api/model/recommended-default", mapOf("provider" to provider, "profile" to profile))).str("model")?.trim().orEmpty()

    override suspend fun envRows(profile: String): List<EnvRow> =
        EnvRow.parseAll(ok(http.restCall("GET", "api/env", mapOf("profile" to profile))))

    override suspend fun validateKey(key: String, value: Secret): KeyCheck {
        val reply = http.restCall("POST", "api/providers/validate", jsonBody = buildJsonObject { put("key", key); put("value", value.reveal()) }.toString())
        // No login for the check (or a listener without the gate): the key could not be asked about, which is not a verdict on it.
        if (reply.code == 401 || reply.code == 403 || reply.code == 404) return KeyCheck.Unchecked
        val o = ok(reply)
        return when {
            o.bool("ok") == true && o.bool("reachable") != false -> KeyCheck.Accepted
            o.bool("ok") == true -> KeyCheck.Unchecked
            o.bool("reachable") == false -> KeyCheck.Unchecked
            else -> KeyCheck.Rejected(o.str("message")?.trim()?.takeIf { it.isNotEmpty() })
        }
    }

    override suspend fun saveKey(profile: String, key: String, value: Secret) {
        val body = buildJsonObject { put("key", key); put("value", value.reveal()); put("provider_setup", true) }.toString()
        ok(http.restCall("PUT", "api/env", mapOf("profile" to profile), body))
    }

    override suspend fun removeKey(profile: String, key: String) {
        ok(http.restCall("DELETE", "api/env", mapOf("profile" to profile), buildJsonObject { put("key", key) }.toString()))
    }
}

/** Asked before anything that writes on the server (a model, a key). The app turns it into the fingerprint prompt when the app lock is on. */
fun interface WriteGate {
    /** True when the write may go ahead. May suspend (the system prompt) and may be answered from a "unlocked in this visit" memory. */
    suspend fun allow(): Boolean

    companion object {
        val OPEN = WriteGate { true }
    }
}

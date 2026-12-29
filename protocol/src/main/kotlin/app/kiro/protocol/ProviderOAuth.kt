package app.kiro.protocol

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.net.URI

private val providerSlug = Regex("[a-z0-9][a-z0-9_-]{0,95}")
private val sessionId = Regex("[A-Za-z0-9_-]{1,128}")
private val dnsLabel = Regex("[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?")
private val dnsSuffix = Regex("[A-Za-z]{2,63}|xn--[a-zA-Z0-9-]{2,59}")
private val privateSuffixes = setOf("local", "localhost", "localdomain", "internal", "lan", "home", "test", "invalid", "onion", "arpa")

enum class OAuthFlow(val wire: String) { Device("device_code"), Pkce("pkce"), External("external"), Unsupported("") }
enum class OAuthAccount { SignedOut, Connected, Unknown }
/** [Cancelling]: stopped here, the server has not confirmed it yet. [Unclear]: it could not be confirmed; the sign-in may still go through. */
enum class OAuthOutcome { Pending, Approved, Expired, Cancelling, Cancelled, Unclear, Denied, NotOffered, Failed, Locked }

/** Sign-ins after which the installed Hermes makes the new account its active provider, even if another one was chosen before. */
private val takesOverSetup = setOf("nous", "minimax-oauth")

class OAuthException(val outcome: OAuthOutcome) : Exception("Provider sign-in: ${outcome.name}")

data class OAuthProvider(val id: String, val label: String, val flow: OAuthFlow, val account: OAuthAccount) {
    // Nous can also replace a guest account and rewrite the model/default endpoint.
    val changesSetup: Boolean get() = id in takesOverSetup
    val supported: Boolean get() = !changesSetup && (flow == OAuthFlow.Device || flow == OAuthFlow.Pkce)
    val canStart: Boolean get() = supported && account == OAuthAccount.SignedOut && providerSlug.matches(id)
}

/** A short-lived, validated launch target and optionally the display code. Never saved or printed. */
class OAuthChallenge internal constructor(
    internal val url: Secret,
    val deviceCode: Secret?,
    val needsCallback: Boolean,
) {
    override fun toString(): String = "OAuthChallenge(…)"
}

class OAuthAttempt internal constructor(
    internal val profile: String,
    internal val provider: OAuthProvider,
    internal val id: Secret,
    val challenge: OAuthChallenge?,
    internal val expiresMs: Long,
    internal val intervalMs: Long,
    internal val owner: Any? = null,
) {
    override fun toString(): String = "OAuthAttempt(…)"
}

interface ProviderOAuthBackend {
    suspend fun catalog(profile: String): List<OAuthProvider>
    suspend fun start(profile: String, provider: OAuthProvider): OAuthAttempt
    suspend fun poll(attempt: OAuthAttempt): OAuthOutcome
    suspend fun submit(attempt: OAuthAttempt, code: Secret): OAuthOutcome

    /** True only if the server says it dropped this attempt. False: it no longer knows it, so it may have finished before. */
    suspend fun cancel(attempt: OAuthAttempt): Boolean
}

/** Match the installed dashboard router. All provider exchanges and credential writes stay on Hermes. */
class HttpProviderOAuth(private val http: GatewayHttp) : ProviderOAuthBackend {
    override suspend fun catalog(profile: String): List<OAuthProvider> {
        val rows = body("GET", "", profile).arr("providers") ?: throw OAuthException(OAuthOutcome.Failed)
        return rows.asSequence().mapNotNull { item ->
            val row = item as? JsonObject ?: return@mapNotNull null
            val id = row.string("id")?.takeIf(providerSlug::matches) ?: return@mapNotNull null
            val label = row.string("name")?.take(160)?.filterNot(Char::isISOControl)?.trim().orEmpty().ifBlank { id }
            val flow = OAuthFlow.entries.firstOrNull { it.wire == row.string("flow") } ?: OAuthFlow.Unsupported
            val status = row.obj("status")
            val account = when {
                status?.flag("check_failed") == true || status?.flag("auth_verified") == false -> OAuthAccount.Unknown
                status?.flag("logged_in") == true -> OAuthAccount.Connected
                status?.flag("logged_in") == false -> OAuthAccount.SignedOut
                else -> OAuthAccount.Unknown
            }
            OAuthProvider(id, label, flow, account)
        }.distinctBy { it.id }.take(128).toList()
    }

    override suspend fun start(profile: String, provider: OAuthProvider): OAuthAttempt {
        if (!provider.canStart) throw OAuthException(OAuthOutcome.NotOffered)
        val o = body("POST", "/${provider.id}/start", profile, "{}")
        val id = o.string("session_id")?.takeIf(sessionId::matches) ?: throw OAuthException(OAuthOutcome.Failed)
        val expires = o.long("expires_in")?.coerceIn(0, 900) ?: 0
        val interval = o.long("poll_interval")?.coerceIn(2, 900) ?: 3
        val matchingFlow = o.string("flow") == provider.flow.wire
        val challenge = if (!matchingFlow) null else when (provider.flow) {
            OAuthFlow.Pkce -> oauthBrowserUrl(o.string("auth_url"))?.let { OAuthChallenge(it, null, true) }
            OAuthFlow.Device -> {
                val code = o.string("user_code")?.takeIf { it.isNotBlank() && it.length <= 128 && it.all { c -> c in ' '..'~' } }
                oauthBrowserUrl(o.string("verification_url"))?.let { url -> code?.let { OAuthChallenge(url, Secret(it), false) } }
            }
            else -> null
        }
        // Even a malformed start with an identifiable session has to be cancelled on the same origin.
        return OAuthAttempt(profile, provider, Secret(id), challenge, expires * 1000, interval * 1000, owner = this)
    }

    override suspend fun poll(attempt: OAuthAttempt): OAuthOutcome {
        requireOwner(attempt)
        val o = body("GET", "/${attempt.provider.id}/poll/${attempt.id.reveal()}", attempt.profile, missing = OAuthOutcome.Expired)
        if (o.string("session_id") != attempt.id.reveal()) return OAuthOutcome.Failed
        return outcome(o)
    }

    override suspend fun submit(attempt: OAuthAttempt, code: Secret): OAuthOutcome {
        requireOwner(attempt)
        if (attempt.challenge?.needsCallback != true) throw OAuthException(OAuthOutcome.NotOffered)
        val value = code.reveal().trim()
        if (value.isEmpty() || value.length > MAX_CALLBACK || value.any(Char::isISOControl)) return OAuthOutcome.Failed
        val o = body("POST", "/${attempt.provider.id}/submit", attempt.profile, buildJsonObject {
            put("session_id", attempt.id.reveal())
            put("code", value)
        }.toString(), missing = OAuthOutcome.Expired)
        val result = outcome(o)
        // `ok` alone means nothing. A pending owner is resolved via poll, not by resending the code.
        return when {
            o.flag("ok") == true && result != OAuthOutcome.Approved -> OAuthOutcome.Failed
            o.flag("ok") != true && result == OAuthOutcome.Approved -> OAuthOutcome.Failed
            else -> result
        }
    }

    override suspend fun cancel(attempt: OAuthAttempt): Boolean {
        requireOwner(attempt)
        val reply = call("DELETE", "/sessions/${attempt.id.reveal()}", attempt.profile)
        if (reply.code !in 200..299 && reply.code != 404) throw OAuthException(OAuthOutcome.Failed)
        return reply.code != 404 && reply.body?.flag("ok") == true
    }

    private fun requireOwner(attempt: OAuthAttempt) {
        if (attempt.owner !== this) throw OAuthException(OAuthOutcome.NotOffered)
    }

    private suspend fun call(method: String, path: String, profile: String, payload: String? = null): RestReply {
        if (profile.isBlank() || profile.equals("current", true)) throw OAuthException(OAuthOutcome.NotOffered)
        try {
            return http.oauthCall(method, path, profile, payload)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Neither the URL (which may include a session ID) nor any exception/body reaches UI or logs.
            throw OAuthException(OAuthOutcome.Failed)
        }
    }

    private suspend fun body(method: String, path: String, profile: String, payload: String? = null,
                             missing: OAuthOutcome = OAuthOutcome.NotOffered): JsonObject {
        val reply = call(method, path, profile, payload)
        return when (reply.code) {
            in 200..299 -> reply.body ?: throw OAuthException(OAuthOutcome.Failed)
            401, 403, 405 -> throw OAuthException(OAuthOutcome.NotOffered)
            404 -> throw OAuthException(missing)
            else -> throw OAuthException(OAuthOutcome.Failed)
        }
    }

    private fun outcome(o: JsonObject): OAuthOutcome = when (o.string("status")) {
        "pending" -> OAuthOutcome.Pending
        "approved" -> OAuthOutcome.Approved
        "expired" -> OAuthOutcome.Expired
        "cancelled" -> OAuthOutcome.Cancelled
        "denied" -> OAuthOutcome.Denied
        else -> OAuthOutcome.Failed
    }

    companion object { const val MAX_CALLBACK = 8_192 }
}

private fun JsonObject.string(key: String) = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
private fun JsonObject.flag(key: String) = (this[key] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull

/** Reject local URLs/IPs, ambiguous URI syntax and non-HTTPS intents before they reach the system browser. */
internal fun oauthBrowserUrl(raw: String?): Secret? {
    val s = raw?.takeIf { it.length in 1..8192 && it.all { c -> c in '!'..'~' && c != '\\' } } ?: return null
    val uri = try { URI(s) } catch (_: java.net.URISyntaxException) { return null }
    if (!uri.scheme.equals("https", true) || uri.rawUserInfo != null || uri.rawFragment != null || uri.port !in setOf(-1, 443)) return null
    val host = uri.host ?: return null
    val labels = host.split('.')
    if (uri.rawAuthority != host && uri.rawAuthority != "$host:443") return null
    if (host.length > 253 || labels.size < 2 || labels.any { !dnsLabel.matches(it) } ||
        !dnsSuffix.matches(labels.last()) || labels.last().lowercase() in privateSuffixes ||
        host.endsWith(".ts.net", ignoreCase = true) || HostAddress.classify(host) != HostKind.NAME) return null
    return Secret(s)
}

/** Bound nesting before passing any response (including unrecognized fields) to the JSON parser. */
internal fun parseOAuthObject(text: String): JsonObject? {
    var depth = 0
    var quoted = false
    var escaped = false
    for (c in text) {
        if (quoted) {
            if (escaped) escaped = false
            else if (c == '\\') escaped = true
            else if (c == '"') quoted = false
        } else when (c) {
            '"' -> quoted = true
            '{', '[' -> if (++depth > 32) return null
            '}', ']' -> if (--depth < 0) return null
        }
    }
    if (depth != 0 || quoted) return null
    return try { GatewayJson.parseToJsonElement(text) as? JsonObject } catch (_: IllegalArgumentException) { null }
}

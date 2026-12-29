package app.kiro.data

import android.content.SharedPreferences
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import app.kiro.protocol.GatewayJson
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import java.io.IOException

/**
 * The dashboard session lives in cookies (`hermes_session_at` 12 h, `hermes_session_rt` 30 d; the gateway renews
 * the access cookie from the refresh cookie on its own). They are kept encrypted in the Keystore-backed [box], so
 * the login survives app restarts and updates without a password being stored.
 */
class PersistentCookieJar(private val prefs: SharedPreferences, private val box: SecureBox) : CookieJar {
    private val lock = Any()
    private var cookies: MutableList<Cookie> = load()
    private var loginEpoch = 0L

    override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
        synchronized(lock) {
            for (c in cookies) this.cookies.removeAll { it.name == c.name && it.domain == c.domain && it.path == c.path }
            this.cookies.addAll(cookies.filter { it.expiresAt > System.currentTimeMillis() })
            persist()
        }
    }

    override fun loadForRequest(url: HttpUrl): List<Cookie> = synchronized(lock) {
        val now = System.currentTimeMillis()
        cookies.removeAll { it.expiresAt <= now }
        cookies.filter { it.matches(url) }
    }

    fun hasSession(): Boolean = synchronized(lock) { cookies.any { it.name.startsWith("hermes_session_") && it.expiresAt > System.currentTimeMillis() } }

    fun clear() = synchronized(lock) {
        loginEpoch++
        cookies.clear()
        prefs.edit().remove(KEY).apply()
    }

    /** A sensitive dashboard flow can drain on the original login, never on a later login that reuses this server slot. */
    fun forCurrentLogin(): CookieJar {
        val epoch = synchronized(lock) { loginEpoch }
        return object : CookieJar {
            override fun loadForRequest(url: HttpUrl): List<Cookie> = synchronized(lock) {
                if (epoch != loginEpoch) throw IOException("Dashboard login changed")
                this@PersistentCookieJar.loadForRequest(url).also { scoped ->
                    if (scoped.none { it.name.startsWith("hermes_session_") }) throw IOException("Dashboard login required")
                }
            }

            override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) = synchronized(lock) {
                if (epoch == loginEpoch) this@PersistentCookieJar.saveFromResponse(url, cookies)
            }
        }
    }

    /**
     * Runs on OkHttp's thread inside the response: an exception here would kill the whole app. If the Keystore
     * refuses (vendor quirk, key invalidated), the session simply stays in memory for this process.
     */
    private fun persist() {
        try {
            val arr = JsonArray(cookies.map(::encode))
            prefs.edit().putString(KEY, box.seal(arr.toString())).apply()
        } catch (e: Exception) {
            android.util.Log.w("Kiro", "cookies not persisted", e)
            prefs.edit().remove(KEY).apply()
        }
    }

    private fun load(): MutableList<Cookie> {
        val blob = prefs.getString(KEY, null) ?: return mutableListOf()
        val plain = box.open(blob) ?: return mutableListOf<Cookie>().also { prefs.edit().remove(KEY).apply() }
        return try {
            GatewayJson.parseToJsonElement(plain).jsonArray.mapNotNull { decode(it.jsonObject) }.toMutableList()
        } catch (e: Exception) {
            mutableListOf()
        }
    }

    companion object {
        private const val KEY = "cookies"

        fun encode(c: Cookie): JsonObject = buildJsonObject {
            put("name", c.name); put("value", c.value); put("domain", c.domain); put("path", c.path)
            put("expires", c.expiresAt); put("secure", c.secure); put("httpOnly", c.httpOnly); put("hostOnly", c.hostOnly)
        }

        fun decode(o: JsonObject): Cookie? = try {
            val b = Cookie.Builder().name(o["name"]!!.jsonPrimitive.content).value(o["value"]!!.jsonPrimitive.content)
                .path(o["path"]?.jsonPrimitive?.contentOrNull ?: "/").expiresAt(o["expires"]!!.jsonPrimitive.long)
            val domain = o["domain"]!!.jsonPrimitive.content
            if (o["hostOnly"]?.jsonPrimitive?.boolean == true) b.hostOnlyDomain(domain) else b.domain(domain)
            if (o["secure"]?.jsonPrimitive?.boolean == true) b.secure()
            if (o["httpOnly"]?.jsonPrimitive?.boolean == true) b.httpOnly()
            b.build()
        } catch (e: Exception) {
            null
        }
    }
}

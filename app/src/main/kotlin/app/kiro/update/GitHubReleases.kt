package app.kiro.update

import app.kiro.protocol.GatewayJson
import app.kiro.protocol.arr
import app.kiro.protocol.bool
import app.kiro.protocol.str
import kotlinx.serialization.json.JsonObject
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Response
import java.io.IOException

/** What the app needs from one GitHub release: the tag and the https addresses of its assets by file name. */
data class GitHubRelease(val tag: String, val assets: Map<String, HttpUrl>) {
    /** The `latest.json` attached to the release (same format as the own server's), or null for a release that has none (before 0.9.12). */
    val latestJson: HttpUrl? get() = assets[LATEST_JSON]

    companion object {
        const val LATEST_JSON = "latest.json"
    }
}

/**
 * Updates from the GitHub releases of the app (0.10): `GET <api>/repos/<repo>/releases/latest` names the release and its assets; the
 * release's `latest.json` asset is read like the own server's file and its APK is one of the assets. Only https, only a short list
 * of GitHub's own hosts ([hostAllowed]); redirects (the asset addresses redirect to GitHub's download host) are followed but
 * every hop is held to the same list ([GitHubGuardInterceptor]). The APK itself still has to pass the whole [UpdateVerifier] chain:
 * size, SHA-256, package, version, and the signing certificate of the installed app. A fake release can announce anything, but
 * it can never get an APK installed that this phone's own app would not accept as its update.
 */
class GitHubReleases(
    val repo: String = DEFAULT_REPO,
    private val apiBase: HttpUrl = "https://api.github.com/".toHttpUrl(),
    /** Where release assets live (`https://github.com/`); tests point it at a local server. */
    private val downloadBase: HttpUrl = "https://github.com/".toHttpUrl(),
) {
    private fun sameOrigin(u: HttpUrl) = u.scheme == downloadBase.scheme && u.host == downloadBase.host && u.port == downloadBase.port


    /** `https://api.github.com/repos/<repo>/releases/latest`. */
    fun latestUrl(): HttpUrl = apiBase.newBuilder().addPathSegments("repos/$repo/releases/latest").build()

    /**
     * Reads the release JSON. Null for anything that is not a normal published release of this repository: a draft, a pre-release,
     * a missing tag, or no usable asset. Asset addresses that do not point into this repository's download path on an allowed
     * host are dropped one by one (never "fixed").
     */
    fun parse(text: String): GitHubRelease? {
        val o = try {
            GatewayJson.parseToJsonElement(text) as? JsonObject
        } catch (e: Exception) {
            null
        } ?: return null
        if (o.bool("draft") == true || o.bool("prerelease") == true) return null
        val tag = o.str("tag_name")?.trim()?.takeIf { TAG.matches(it) } ?: return null
        val assets = LinkedHashMap<String, HttpUrl>()
        for (a in o.arr("assets").orEmpty()) {
            val ao = a as? JsonObject ?: continue
            val name = ao.str("name")?.takeIf { it == GitHubRelease.LATEST_JSON || UpdateParser.SAFE_APK.matches(it) } ?: continue
            val url = ao.str("browser_download_url")?.toHttpUrlOrNull() ?: continue
            if (!isReleaseAsset(url, tag, name)) continue
            assets.putIfAbsent(name, url)
        }
        return if (assets.isEmpty()) null else GitHubRelease(tag, assets)
    }

    /** `https://github.com/<repo>/releases/download/<tag>/<name>`, exactly: nothing else is an asset of this release. */
    internal fun isReleaseAsset(url: HttpUrl, tag: String, name: String): Boolean =
        sameOrigin(url) && url.encodedPath == "/$repo/releases/download/$tag/$name" && url.query == null

    /** The address kept from an earlier check (settings) is only used again if it is still an address of this repository's releases. */
    fun validApkUrl(stored: String?, apk: String): HttpUrl? {
        val u = stored?.toHttpUrlOrNull() ?: return null
        if (!sameOrigin(u) || u.query != null) return null
        // /<owner>/<repo>/releases/download/<tag>/<file>
        val parts = u.pathSegments
        val ok = parts.size == 6 && "${parts[0]}/${parts[1]}" == repo && parts[2] == "releases" && parts[3] == "download" && TAG.matches(parts[4]) && parts[5] == apk
        return if (ok) u else null
    }

    companion object {
        const val DEFAULT_REPO = "Weltenwanderer1/kiro-app"
        private val TAG = Regex("^v?[0-9]{1,3}(\\.[0-9]{1,3}){1,3}([-+][A-Za-z0-9.]{1,20})?$")

        /**
         * GitHub itself and the two hosts its release downloads are served from: `github.com` redirects an asset to
         * `release-assets.githubusercontent.com` (since 2025; `objects.githubusercontent.com` before that).
         */
        val HOSTS = setOf("api.github.com", "github.com", "objects.githubusercontent.com", "release-assets.githubusercontent.com")

        fun hostAllowed(url: HttpUrl): Boolean = url.isHttps && url.host in HOSTS
    }
}

/** Refuses any hop that is not https to one of [GitHubReleases.HOSTS] (the first request and every redirect). */
class GitHubGuardInterceptor : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val url = chain.request().url
        if (!GitHubReleases.hostAllowed(url)) throw IOException("not a GitHub address")
        return chain.proceed(chain.request())
    }
}

/**
 * The client for GitHub: the app's own (timeouts, ...) but without the gateway's cookies, with redirects, and held to GitHub's hosts
 * at every hop. GitHub's API wants an `Accept` and a User-Agent.
 */
fun OkHttpClient.forGitHub(): OkHttpClient = newBuilder()
    .cookieJar(okhttp3.CookieJar.NO_COOKIES)
    .followRedirects(true)
    .followSslRedirects(true)
    .addInterceptor(GitHubGuardInterceptor())
    .addNetworkInterceptor(GitHubGuardInterceptor())
    .addInterceptor { chain ->
        chain.proceed(chain.request().newBuilder().header("Accept", "application/vnd.github+json, application/octet-stream, application/json").header("User-Agent", "kiro-app-updater").build())
    }
    .build()

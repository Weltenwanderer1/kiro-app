package app.kiro.update

import app.kiro.i18n.Lang
import app.kiro.R
import androidx.annotation.StringRes
import app.kiro.protocol.GatewayJson
import app.kiro.protocol.long
import app.kiro.protocol.str
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Where an announcement came from: the owner's own server (port 8766 next to the gateway) or the GitHub release of the app. */
enum class UpdateOrigin { OWN_SERVER, GITHUB }

/** What `latest.json` announces (the own server's, or the one attached to the GitHub release). Every field passed [UpdateParser]: nothing in here is "just a string". */
data class UpdateInfo(
    val versionName: String,
    val versionCode: Long,
    /** Plain file name on the same server (no path), checked by [UpdateParser.SAFE_APK]. */
    val apk: String,
    val size: Long,
    /** Lower-case hex SHA-256 of the APK. */
    val sha256: String,
    /** Lower-case hex SHA-256 of the signing certificate the APK must carry. */
    val certSha256: String,
    val notes: String,
    /** Not part of the file: where it was found. */
    val origin: UpdateOrigin = UpdateOrigin.OWN_SERVER,
    /** Not part of the file: for [UpdateOrigin.GITHUB] the https address of the APK among the release's assets (see [GitHubReleases]). */
    val apkUrl: String? = null,
    /** The selected source configuration at the time of this check, including the fallback policy. */
    val source: String? = null,
)

/** Reads `latest.json`. Anything that does not look exactly right is "no update" (null), never a guess. */
object UpdateParser {
    /** A real APK of this app is about 57 MB; a server that announces ten times more is not to be believed. */
    const val MAX_SIZE = 300L * 1024 * 1024
    private const val MAX_NOTES = 2_000

    val SAFE_APK = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{0,80}\\.apk$")
    private val HEX64 = Regex("^[0-9a-fA-F]{64}$")
    private val VERSION_NAME = Regex("^[0-9]{1,3}(\\.[0-9]{1,3}){1,3}([-+][A-Za-z0-9.]{1,20})?$")

    fun parse(text: String): UpdateInfo? {
        val o = try {
            GatewayJson.parseToJsonElement(text) as? JsonObject
        } catch (e: Exception) {
            null
        } ?: return null
        val name = o.str("versionName")?.trim()?.takeIf { VERSION_NAME.matches(it) } ?: return null
        val code = o.long("versionCode")?.takeIf { it in 1..Int.MAX_VALUE } ?: return null
        val apk = o.str("apk")?.takeIf { SAFE_APK.matches(it) && ".." !in it } ?: return null
        val size = o.long("size")?.takeIf { it in 1..MAX_SIZE } ?: return null
        // A number where text is expected (or the other way round) is a broken file, not something to coerce.
        if (o["sha256"] !is JsonPrimitive || o["certSha256"] !is JsonPrimitive) return null
        val sha = o.str("sha256")?.takeIf { HEX64.matches(it) }?.lowercase() ?: return null
        val cert = o.str("certSha256")?.takeIf { HEX64.matches(it) }?.lowercase() ?: return null
        return UpdateInfo(name, code, apk, size, sha, cert, o.str("notes").orEmpty().trim().take(MAX_NOTES))
    }
}

/** The outcome of reading `latest.json` against the installed version. */
sealed interface UpdateCheck {
    data object UpToDate : UpdateCheck
    data class Available(val info: UpdateInfo) : UpdateCheck

    /** The file is damaged or not ours: treated like "server not reachable", the app stays silent. */
    data object Unusable : UpdateCheck
}

object UpdateDecision {
    /** Only a strictly higher version code is an update: the same or an older one (also a rolled-back server) is not. */
    fun of(installedVersionCode: Long, announced: UpdateInfo?): UpdateCheck = when {
        announced == null -> UpdateCheck.Unusable
        announced.versionCode > installedVersionCode -> UpdateCheck.Available(announced)
        else -> UpdateCheck.UpToDate
    }
}

/** What the app learns about an APK file on the phone (from the package manager, not from the server). */
data class ApkFacts(val packageName: String?, val versionCode: Long, /** Lower-case hex SHA-256 of every signing certificate. */ val signerSha256: Set<String>)

enum class Reject { SIZE, HASH, UNREADABLE, PACKAGE, VERSION, DOWNGRADE, SIGNER }

sealed interface Verdict {
    data object Ok : Verdict
    data class Rejected(val reason: Reject, val message: String) : Verdict
}

/**
 * The chain every downloaded APK must pass before Android is even asked to install it. Any deviation: reject. Order matters
 * only for the message; there is no way to pass with one link missing.
 *
 *  1. the size is the announced one,
 *  2. the SHA-256 is the announced one,
 *  3. the package manager can read the file and says: package `app.kiro` (and the one that is installed),
 *  4. its version code is the announced one and higher than the installed one,
 *  5. it is signed by exactly one certificate, and that is the installed app's and the announced `certSha256`.
 */
object UpdateVerifier {
    const val PACKAGE = "app.kiro"

    fun verify(
        info: UpdateInfo,
        actualSize: Long,
        actualSha256: String,
        apk: ApkFacts?,
        installedPackage: String,
        installedVersionCode: Long,
        installedSigners: Set<String>,
    ): Verdict {
        if (actualSize != info.size) return reject(Reject.SIZE, R.string.sys_update_reject_size)
        if (!actualSha256.equals(info.sha256, ignoreCase = true)) return reject(Reject.HASH, R.string.sys_update_reject_hash)
        if (apk == null) return reject(Reject.UNREADABLE, R.string.sys_update_reject_unreadable)
        if (apk.packageName != PACKAGE || apk.packageName != installedPackage) return reject(Reject.PACKAGE, R.string.sys_update_reject_package)
        if (apk.versionCode != info.versionCode) return reject(Reject.VERSION, R.string.sys_update_reject_version)
        if (apk.versionCode <= installedVersionCode) return reject(Reject.DOWNGRADE, R.string.sys_update_reject_downgrade)
        val signers = apk.signerSha256.map { it.lowercase() }.toSet()
        val installed = installedSigners.map { it.lowercase() }.toSet()
        if (signers.isEmpty() || installed.isEmpty() || signers != installed || signers != setOf(info.certSha256.lowercase())) {
            return reject(Reject.SIGNER, R.string.sys_update_reject_signer)
        }
        return Verdict.Ok
    }

    private fun reject(reason: Reject, @StringRes text: Int) = Verdict.Rejected(reason, Lang.s(text))
}

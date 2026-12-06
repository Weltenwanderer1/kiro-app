package app.kiro.update

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.os.Build
import app.kiro.media.MediaActions
import java.io.File
import java.security.MessageDigest

/** The package manager's view of an APK file and of the installed app. Never throws: unreadable is `null` / empty. */
class AndroidApkInspector(private val context: Context) : ApkInspector {
    private val pm: PackageManager get() = context.packageManager

    override val installedPackage: String get() = context.packageName

    override val installedVersionCode: Long
        get() = try { installedInfo()?.longVersionCode ?: 0L } catch (e: Throwable) { 0L }

    override fun inspect(file: File): ApkFacts? = try {
        archiveInfo(file.absolutePath)?.let { ApkFacts(it.packageName, it.longVersionCode, signers(it)) }
    } catch (e: Throwable) {
        null
    }

    override fun installedSigners(): Set<String> = try { installedInfo()?.let(::signers).orEmpty() } catch (e: Throwable) { emptySet() }

    @Suppress("DEPRECATION")
    private fun archiveInfo(path: String): PackageInfo? =
        if (Build.VERSION.SDK_INT >= 33) pm.getPackageArchiveInfo(path, PackageManager.PackageInfoFlags.of(FLAGS.toLong()))
        else pm.getPackageArchiveInfo(path, FLAGS)

    @Suppress("DEPRECATION")
    private fun installedInfo(): PackageInfo? =
        if (Build.VERSION.SDK_INT >= 33) pm.getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(FLAGS.toLong()))
        else pm.getPackageInfo(context.packageName, FLAGS)

    /** The certificates the APK is signed with right now (`apkContentsSigners`; the old keys of a rotation do not count). */
    private fun signers(info: PackageInfo): Set<String> {
        val signing = info.signingInfo ?: return emptySet()
        val list: Array<Signature> = signing.apkContentsSigners ?: return emptySet()
        return list.map { sha256(it.toByteArray()) }.toSet()
    }

    private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private companion object {
        const val FLAGS = PackageManager.GET_SIGNING_CERTIFICATES
    }
}

/** The existing install path of the app (also used for APKs the agent produced). */
class AndroidApkInstaller(private val context: Context) : ApkInstaller {
    override fun install(file: File) = MediaActions.installApk(context, file)
}

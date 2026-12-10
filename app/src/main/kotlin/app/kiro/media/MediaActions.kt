package app.kiro.media

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.webkit.MimeTypeMap
import android.widget.Toast
import androidx.core.content.FileProvider
import app.kiro.R
import app.kiro.i18n.Lang
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

object MediaActions {
    private const val APK_MIME = "application/vnd.android.package-archive"

    /** Hex SHA-256 of a file, computed off the main thread (shown before an APK install). */
    suspend fun sha256(file: File): String = withContext(Dispatchers.IO) {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        md.digest().joinToString("") { "%02x".format(it) }
    }

    fun formatSize(bytes: Long): String = when {
        bytes >= 1024L * 1024 -> String.format(Lang.locale(), "%.1f MB", bytes / 1024.0 / 1024.0)
        bytes >= 1024 -> String.format(Lang.locale(), "%.0f KB", bytes / 1024.0)
        else -> Lang.s(R.string.media_size_bytes, bytes)
    }

    fun uriFor(context: Context, file: File): Uri =
        FileProvider.getUriForFile(context, "${context.packageName}.files", file)

    fun mimeOf(file: File): String =
        MimeTypeMap.getSingleton().getMimeTypeFromExtension(file.extension.lowercase()) ?: "*/*"

    /** "Open with": the system chooser for whatever app handles this type. */
    fun open(context: Context, file: File) {
        val intent = Intent(Intent.ACTION_VIEW).setDataAndType(uriFor(context, file), mimeOf(file))
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            context.startActivity(Intent.createChooser(intent, Lang.s(R.string.media_open_with)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(context, Lang.s(R.string.media_no_app), Toast.LENGTH_LONG).show()
        }
    }

    fun share(context: Context, file: File) {
        val intent = Intent(Intent.ACTION_SEND).setType(mimeOf(file)).putExtra(Intent.EXTRA_STREAM, uriFor(context, file))
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        context.startActivity(Intent.createChooser(intent, Lang.s(R.string.media_share)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    /** Hands an APK to the system installer; first sends the user to the one-time "install unknown apps" switch. */
    fun installApk(context: Context, file: File) {
        if (!context.packageManager.canRequestPackageInstalls()) {
            Toast.makeText(context, Lang.s(R.string.media_allow_install), Toast.LENGTH_LONG).show()
            context.startActivity(
                Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
            return
        }
        val intent = Intent(Intent.ACTION_VIEW).setDataAndType(uriFor(context, file), APK_MIME)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            context.startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(context, Lang.s(R.string.media_installer_missing), Toast.LENGTH_LONG).show()
        }
    }
}

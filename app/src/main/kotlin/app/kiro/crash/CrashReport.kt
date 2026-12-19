package app.kiro.crash

import app.kiro.i18n.Lang
import app.kiro.R
import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import app.kiro.BuildConfig
import java.io.File
import java.io.InputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * The crash report for [CrashActivity] (0.9.2). Deliberately plain Kotlin: no Compose, no AppContainer, nothing that could
 * itself fail at app start. Two sources: the stack trace the in-process handler wrote (`last-crash.txt`), and what Android
 * remembers about the last process deaths (`ActivityManager.getHistoricalProcessExitReasons`), which is the ONLY trace of a
 * native crash (the Java handler never runs for those). No chats, no tokens: see [redact].
 */
object CrashReport {
    const val FILE_NAME = "last-crash.txt"

    /** A crash this soon after the process start counts as a start-up crash and opens the report. */
    const val STARTUP_WINDOW_MS = 15_000L

    const val MAX_EXITS = 5
    internal const val MAX_TRACE_BYTES = 256 * 1024
    private const val MAX_EXCERPT_LINES = 40
    private const val MAX_EXCERPT_CHARS = 3_000
    private const val MAX_LINE = 200

    fun file(context: Context) = File(context.filesDir, FILE_NAME)

    fun shouldOpenReport(uptimeMs: Long) = uptimeMs in 0..STARTUP_WINDOW_MS

    /** One entry of Android's process-exit history. */
    data class Exit(
        val reason: Int,
        val timeMs: Long,
        val process: String,
        val description: String?,
        /** Readable lines out of the trace (native crash, ANR), or null when there is none or it is unreadable. */
        val traceExcerpt: String? = null,
    ) {
        val native: Boolean get() = reason == ApplicationExitInfo.REASON_CRASH_NATIVE
    }

    class Report(val text: String, val hasNativeCrash: Boolean)

    /** Everything the screen shows, read from the device. Never throws. */
    fun collect(context: Context, now: Long = System.currentTimeMillis()): Report {
        val f = file(context)
        val fileText = runCatching { f.takeIf { it.exists() }?.readText() }.getOrNull()
        val fileTime = runCatching { f.takeIf { it.exists() }?.lastModified() }.getOrNull()
        val exits = readExits(context)
        return Report(
            build(header(now), fileText, fileTime, exits),
            exits.any { it.native },
        )
    }

    fun readExits(context: Context, max: Int = MAX_EXITS): List<Exit> = runCatching {
        val am = context.getSystemService(ActivityManager::class.java)
        am.getHistoricalProcessExitReasons(context.packageName, 0, max).map { info ->
            val wantsTrace = info.reason == ApplicationExitInfo.REASON_CRASH_NATIVE || info.reason == ApplicationExitInfo.REASON_ANR
            Exit(
                reason = info.reason,
                timeMs = info.timestamp,
                process = info.processName.orEmpty(),
                description = info.description,
                traceExcerpt = if (wantsTrace) runCatching { info.traceInputStream?.use { traceExcerpt(it) } }.getOrNull() else null,
            )
        }
    }.getOrDefault(emptyList())

    fun header(now: Long): String =
        Lang.s(
            R.string.crash_report_header,
            BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE, Build.VERSION.RELEASE, Build.VERSION.SDK_INT, Build.MANUFACTURER, Build.MODEL, time(now),
        )

    /** The text that is shown and sent. Pure: tests feed it a file text and a list of exits. */
    fun build(header: String, fileText: String?, fileTimeMs: Long?, exits: List<Exit>, zone: TimeZone = TimeZone.getDefault()): String {
        val out = StringBuilder()
        out.append(Lang.s(R.string.crash_report_title)).append("\n").append(header).append("\n\n")

        out.append(Lang.s(R.string.crash_report_saved_title)).append("\n")
        if (fileText.isNullOrBlank()) {
            out.append(Lang.s(R.string.crash_report_saved_none)).append("\n")
        } else {
            if (fileTimeMs != null) out.append(Lang.s(R.string.crash_report_saved_at, time(fileTimeMs, zone))).append('\n')
            out.append(fileText.trim()).append('\n')
        }

        out.append("\n").append(Lang.s(R.string.crash_report_exits_title)).append("\n")
        if (exits.isEmpty()) {
            out.append(Lang.s(R.string.crash_report_exits_none)).append("\n")
        } else {
            exits.forEachIndexed { i, e ->
                out.append("\n").append(Lang.s(R.string.crash_report_exit_line, i + 1, time(e.timeMs, zone), reasonName(e.reason)))
                if (e.native) out.append("  ").append(Lang.s(R.string.crash_report_native_flag))
                out.append('\n')
                if (e.process.isNotBlank()) out.append(Lang.s(R.string.crash_report_process, e.process)).append('\n')
                out.append(Lang.s(R.string.crash_report_description, e.description?.takeIf { it.isNotBlank() } ?: Lang.s(R.string.crash_report_none))).append('\n')
                if (e.native) {
                    out.append(Lang.s(R.string.crash_report_native_note)).append("\n")
                }
                e.traceExcerpt?.takeIf { it.isNotBlank() }?.let { out.append(Lang.s(R.string.crash_report_trace_excerpt)).append("\n").append(it.trimEnd()).append('\n') }
            }
        }
        return redact(out.toString())
    }

    fun reasonName(reason: Int): String = when (reason) {
        ApplicationExitInfo.REASON_ANR -> Lang.s(R.string.crash_reason_anr)
        ApplicationExitInfo.REASON_CRASH -> Lang.s(R.string.crash_reason_crash)
        ApplicationExitInfo.REASON_CRASH_NATIVE -> Lang.s(R.string.crash_reason_crash_native)
        ApplicationExitInfo.REASON_DEPENDENCY_DIED -> Lang.s(R.string.crash_reason_dependency_died)
        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> Lang.s(R.string.crash_reason_excessive_resources)
        ApplicationExitInfo.REASON_EXIT_SELF -> Lang.s(R.string.crash_reason_exit_self)
        ApplicationExitInfo.REASON_FREEZER -> Lang.s(R.string.crash_reason_freezer)
        ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> Lang.s(R.string.crash_reason_init_failure)
        ApplicationExitInfo.REASON_LOW_MEMORY -> Lang.s(R.string.crash_reason_low_memory)
        ApplicationExitInfo.REASON_OTHER -> Lang.s(R.string.crash_reason_other)
        ApplicationExitInfo.REASON_PERMISSION_CHANGE -> Lang.s(R.string.crash_reason_permission_change)
        ApplicationExitInfo.REASON_SIGNALED -> Lang.s(R.string.crash_reason_signaled)
        ApplicationExitInfo.REASON_USER_REQUESTED -> Lang.s(R.string.crash_reason_user_requested)
        ApplicationExitInfo.REASON_USER_STOPPED -> Lang.s(R.string.crash_reason_user_stopped)
        ApplicationExitInfo.REASON_PACKAGE_STATE_CHANGE -> Lang.s(R.string.crash_reason_package_state)
        ApplicationExitInfo.REASON_PACKAGE_UPDATED -> Lang.s(R.string.crash_reason_package_updated)
        ApplicationExitInfo.REASON_UNKNOWN -> Lang.s(R.string.crash_reason_unknown)
        else -> Lang.s(R.string.crash_reason_code, reason)
    }

    fun time(ms: Long, zone: TimeZone = TimeZone.getDefault()): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT).apply { timeZone = zone }.format(Date(ms))

    /**
     * Readable lines out of a trace. An ANR trace or an old tombstone is text and is cut to its first lines. Since Android 12 a
     * native tombstone is a protobuf: its strings (signal, abort message, library and function names of the frames) are picked
     * out, and only the ones that look like a crash location, so no memory dump content can slip into the report. Null when
     * nothing readable is left.
     */
    /** Up to [max] bytes of [stream] (InputStream.readNBytes is API 33; the app runs from Android 12, API 31). */
    internal fun readAtMost(stream: InputStream, max: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(8 * 1024)
        while (out.size() < max) {
            val n = stream.read(buf, 0, minOf(buf.size, max - out.size()))
            if (n < 0) break
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    fun traceExcerpt(stream: InputStream): String? {
        val bytes = readAtMost(stream, MAX_TRACE_BYTES)
        if (bytes.isEmpty()) return null
        // Text only if it really is text: a protobuf tombstone always carries NULs and other control bytes.
        val printable = bytes.count { b -> b.toInt().let { it in 0x20..0x7e || it == 0x0a || it == 0x09 || it == 0x0d } }
        val lines = if (printable == bytes.size) {
            String(bytes, Charsets.UTF_8).lines().map { it.trim() }.filter { it.isNotEmpty() }
        } else {
            asciiRuns(bytes).filter { looksLikeCrashLocation(it) }
        }
        val seen = LinkedHashSet<String>()
        var chars = 0
        for (l in lines) {
            val line = l.take(MAX_LINE)
            if (line in seen) continue
            if (seen.size >= MAX_EXCERPT_LINES || chars + line.length > MAX_EXCERPT_CHARS) break
            seen.add(line)
            chars += line.length + 1
        }
        return seen.takeIf { it.isNotEmpty() }?.joinToString("\n")
    }

    private fun asciiRuns(bytes: ByteArray): List<String> {
        val runs = ArrayList<String>()
        val cur = StringBuilder()
        for (b in bytes) {
            val c = b.toInt() and 0xff
            if (c in 0x20..0x7e) cur.append(c.toChar())
            else {
                if (cur.length >= 5) runs.add(cur.toString())
                cur.setLength(0)
            }
        }
        if (cur.length >= 5) runs.add(cur.toString())
        return runs
    }

    private val LOCATION_HINTS = listOf(
        ".so", ".apk", ".jar", ".oat", ".vdex", "SIG", "signal", "abort", "Abort", "Fatal", "fault", "Java_", "art::", "_Z", "libc",
        "onnx", "Onnx", "sherpa", "app.kiro", "Build fingerprint", "ABI", "assert", "terminate",
    )

    private fun looksLikeCrashLocation(s: String) = LOCATION_HINTS.any { it in s }

    // Token-like strings never belong in a report that goes through a chat.
    private val BEARER = Regex("(?i)(bearer|basic)\\s+[A-Za-z0-9._~+/=-]{8,}")
    private val SECRET_PAIR = Regex("(?i)(token|secret|passwort|password|passwd|cookie|authorization|ticket|api[_-]?key|session)([\"'\\s]*[=:]\\s*[\"']?)[^\\s\"',;]{4,}")
    private val LONG_BLOB = Regex("(?<![A-Za-z0-9._$/-])(?=[A-Za-z0-9_+=-]*\\d)[A-Za-z0-9_+=-]{40,}(?![A-Za-z0-9._$/-])")

    fun redact(text: String): String {
        val removed = Lang.s(R.string.crash_report_removed)
        return text
            .replace(BEARER) { "${it.groupValues[1]} $removed" }
            .replace(SECRET_PAIR) { "${it.groupValues[1]}${it.groupValues[2]}$removed" }
            .replace(LONG_BLOB, removed)
    }
}

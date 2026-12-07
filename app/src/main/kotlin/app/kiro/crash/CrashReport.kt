package app.kiro.crash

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
    private const val MAX_TRACE_BYTES = 256 * 1024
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
        "Kiro ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) · Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}) · " +
            "${Build.MANUFACTURER} ${Build.MODEL} · Bericht von ${time(now)}"

    /** The text that is shown and sent. Pure: tests feed it a file text and a list of exits. */
    fun build(header: String, fileText: String?, fileTimeMs: Long?, exits: List<Exit>, zone: TimeZone = TimeZone.getDefault()): String {
        val out = StringBuilder()
        out.append("Kiro-Absturzbericht\n").append(header).append("\n\n")

        out.append("== Gespeicherter Absturz (last-crash.txt) ==\n")
        if (fileText.isNullOrBlank()) {
            out.append("Keiner. Ein Java-Absturz wäre hier mit Stacktrace gespeichert; ein nativer Absturz oder ein vom System beendeter Prozess steht nur unten.\n")
        } else {
            if (fileTimeMs != null) out.append("Gespeichert: ").append(time(fileTimeMs, zone)).append('\n')
            out.append(fileText.trim()).append('\n')
        }

        out.append("\n== Letzte Prozess-Enden laut Android (neueste zuerst) ==\n")
        if (exits.isEmpty()) {
            out.append("Android meldet keine (oder der Zugriff ist nicht möglich).\n")
        } else {
            exits.forEachIndexed { i, e ->
                out.append("\n#${i + 1} ").append(time(e.timeMs, zone)).append(" · Grund: ").append(reasonName(e.reason))
                if (e.native) out.append("  <<< NATIVER ABSTURZ >>>")
                out.append('\n')
                if (e.process.isNotBlank()) out.append("Prozess: ").append(e.process).append('\n')
                out.append("Beschreibung: ").append(e.description?.takeIf { it.isNotBlank() } ?: "(keine)").append('\n')
                if (e.native) {
                    out.append("Das war ein nativer Absturz (Bibliothek in C/C++, z. B. sherpa-onnx); ein Java-Stacktrace gibt es dafür nicht.\n")
                }
                e.traceExcerpt?.takeIf { it.isNotBlank() }?.let { out.append("Auszug aus dem Trace:\n").append(it.trimEnd()).append('\n') }
            }
        }
        return redact(out.toString())
    }

    fun reasonName(reason: Int): String = when (reason) {
        ApplicationExitInfo.REASON_ANR -> "ANR (App reagiert nicht)"
        ApplicationExitInfo.REASON_CRASH -> "Java-Absturz"
        ApplicationExitInfo.REASON_CRASH_NATIVE -> "nativer Absturz"
        ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "Abhängigkeit beendet"
        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "zu hoher Ressourcenverbrauch"
        ApplicationExitInfo.REASON_EXIT_SELF -> "App hat sich selbst beendet"
        ApplicationExitInfo.REASON_FREEZER -> "eingefroren"
        ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "Start fehlgeschlagen"
        ApplicationExitInfo.REASON_LOW_MEMORY -> "zu wenig Speicher"
        ApplicationExitInfo.REASON_OTHER -> "anderer Grund"
        ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "Rechte geändert"
        ApplicationExitInfo.REASON_SIGNALED -> "vom System beendet (Signal)"
        ApplicationExitInfo.REASON_USER_REQUESTED -> "vom Nutzer beendet"
        ApplicationExitInfo.REASON_USER_STOPPED -> "Nutzer hat gestoppt"
        ApplicationExitInfo.REASON_PACKAGE_STATE_CHANGE -> "Paketstatus geändert"
        ApplicationExitInfo.REASON_PACKAGE_UPDATED -> "App aktualisiert"
        ApplicationExitInfo.REASON_UNKNOWN -> "unbekannt"
        else -> "Code $reason"
    }

    fun time(ms: Long, zone: TimeZone = TimeZone.getDefault()): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT).apply { timeZone = zone }.format(Date(ms))

    /**
     * Readable lines out of a trace. An ANR trace or an old tombstone is text and is cut to its first lines. Since Android 12 a
     * native tombstone is a protobuf: its strings (signal, abort message, library and function names of the frames) are picked
     * out, and only the ones that look like a crash location, so no memory dump content can slip into the report. Null when
     * nothing readable is left.
     */
    fun traceExcerpt(stream: InputStream): String? {
        val bytes = stream.readNBytes(MAX_TRACE_BYTES)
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

    fun redact(text: String): String = text
        .replace(BEARER) { "${it.groupValues[1]} <entfernt>" }
        .replace(SECRET_PAIR) { "${it.groupValues[1]}${it.groupValues[2]}<entfernt>" }
        .replace(LONG_BLOB, "<entfernt>")
}

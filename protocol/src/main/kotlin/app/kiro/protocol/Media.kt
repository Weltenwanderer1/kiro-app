package app.kiro.protocol

enum class MediaKind { IMAGE, APK, PDF, AUDIO, VIDEO, OTHER }

data class MediaRef(val path: String, val kind: MediaKind) {
    val fileName: String get() = path.substringAfterLast('/')
}

data class ParsedMessage(val text: String, val media: List<MediaRef>)

/**
 * The agent delivers files as a line `MEDIA:/absolute/path` inside the message text (recorded in
 * `08_media_out`). The app strips those lines from the visible text and fetches each file through
 * `GET /api/fs/download?path=`.
 */
object MediaParser {
    private val line = Regex("""^[ \t]*MEDIA:[ \t]*(.+?)[ \t]*$""")
    private val imageExt = setOf("png", "jpg", "jpeg", "gif", "webp", "bmp", "heic", "heif")
    private val audioExt = setOf("mp3", "ogg", "oga", "opus", "wav", "m4a", "aac", "flac")
    private val videoExt = setOf("mp4", "mkv", "webm", "mov", "3gp")

    fun parse(text: String): ParsedMessage {
        if (!text.contains("MEDIA:")) return ParsedMessage(text, emptyList())
        val media = mutableListOf<MediaRef>()
        val kept = mutableListOf<String>()
        var inFence = false
        for (raw in text.split('\n')) {
            if (raw.trimStart().startsWith("```")) inFence = !inFence
            val m = if (inFence) null else line.matchEntire(raw)
            val path = m?.groupValues?.get(1)?.trim()?.trim('`', '"', '\'')
            if (path != null && path.startsWith("/")) {
                if (media.none { it.path == path }) media += MediaRef(path, kindOf(path))
            } else {
                kept += raw
            }
        }
        // Dropping a MEDIA line must not leave a hole of blank lines behind.
        val cleaned = kept.joinToString("\n").replace(Regex("\n{3,}"), "\n\n").trim()
        return ParsedMessage(cleaned, media)
    }

    fun kindOf(path: String): MediaKind {
        val ext = path.substringAfterLast('.', "").lowercase()
        return when {
            ext in imageExt -> MediaKind.IMAGE
            ext == "apk" -> MediaKind.APK
            ext == "pdf" -> MediaKind.PDF
            ext in audioExt -> MediaKind.AUDIO
            ext in videoExt -> MediaKind.VIDEO
            else -> MediaKind.OTHER
        }
    }
}

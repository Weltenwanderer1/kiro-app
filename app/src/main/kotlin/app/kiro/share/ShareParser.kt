package app.kiro.share

/** What an Android share (ACTION_SEND / SEND_MULTIPLE) carries, independent of Intent so it is unit-tested. */
data class ShareRequest(val text: String, val uris: List<String>) {
    val isEmpty: Boolean get() = text.isBlank() && uris.isEmpty()
}

object ShareParser {
    const val ACTION_SEND = "android.intent.action.SEND"
    const val ACTION_SEND_MULTIPLE = "android.intent.action.SEND_MULTIPLE"

    /**
     * @param text EXTRA_TEXT, @param subject EXTRA_SUBJECT (browsers put the page title there),
     * @param streamUris EXTRA_STREAM (one or many), @param clipUris URIs from the intent's ClipData.
     * Returns null for an action that is not a share.
     */
    fun parse(action: String?, text: CharSequence?, subject: CharSequence?, streamUris: List<String>, clipUris: List<String>): ShareRequest? {
        if (action != ACTION_SEND && action != ACTION_SEND_MULTIPLE) return null
        val body = text?.toString()?.trim().orEmpty()
        val title = subject?.toString()?.trim().orEmpty()
        // A page share is "title + url"; keep both, but do not repeat a title the text already contains.
        val combined = when {
            title.isEmpty() -> body
            body.isEmpty() -> title
            body.contains(title) -> body
            else -> "$title\n$body"
        }
        val uris = (streamUris + clipUris).filter { it.isNotBlank() }.distinct()
        return ShareRequest(combined, uris)
    }
}

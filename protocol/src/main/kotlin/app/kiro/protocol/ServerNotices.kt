package app.kiro.protocol

import kotlinx.serialization.json.JsonObject

/** Producer display contract from Hermes's session_rules/display_kinds.py and start_user_prompt_payload. */
internal object ServerNotices {
    private val noticeKinds = setOf("internal_notification", "process_complete", "async_delegation_complete")
    private val markerKinds = setOf("model_switch", "personality_switch")
    private val noticeIdentities = listOf("completion", "watch_match", "watch_disabled", "heartbeat", "async_delegation",
        "hook_wake", "kanban-wake", "cron").map { "[\"$it\"," }
    private const val modelSwitch = "[System: The active model for this chat has changed to "
    private val legacyStart = Regex(
        """^(?:\[IMPORTANT: Background process |\[IMPORTANT: Shell hook wake\.|\[ASYNC (?:DELEGATION )?(?:BATCH )?COMPLETE\b|""" +
            """A background fan-out of \d+ subagent\(s\) you dispatched earlier has finished\.|""" +
            """A background subagent you dispatched earlier has finished\.|""" +
            """Cronjob Response: |\[kanban\] Task |\[System note: the language server reported problems in files you edited this turn,)""",
    )

    private fun isLegacy(text: String) = text.trimStart().let { it.startsWith(modelSwitch) || legacyStart.containsMatchIn(it) }

    fun isRow(row: TranscriptRow): Boolean = row.role == "user" && when (row.presentation) {
        "user" -> false
        "notice" -> true
        else -> row.displayKind in noticeKinds || row.displayKind in markerKinds ||
            (row.displayKind == null && row.submissionId == null && isLegacy(row.text))
    }

    // Model-switch markers and detached results are persisted between turns, not a prompt the model answered.
    fun standalone(row: TranscriptRow): Boolean = row.displayKind in markerKinds || row.detachedNotice ||
        (row.displayKind == null && row.presentation == null && row.text.trimStart().startsWith(modelSwitch))

    /** A user row can begin either kind of turn. Standalone notices never own the next answer. */
    fun turnOf(row: TranscriptRow): Boolean? {
        if (row.role != "user") return null
        val notice = isRow(row)
        return notice.takeUnless { it && standalone(row) }
    }

    // `automation` describes execution trust, not presentation. Internal API prompts can be human.
    fun isPendingNotice(row: PendingAdmission): Boolean = row.displayKind in noticeKinds || row.automation == true &&
        (noticeIdentities.any { row.inputId?.startsWith(it) == true } || isLegacy(row.text))

    fun humanStart(payload: JsonObject): Boolean {
        val first = payload.arr("messages")?.firstOrNull() as? JsonObject
        val presentation = payload.obj("display_metadata")?.str("presentation") ?: first?.obj("display_metadata")?.str("presentation")
        return presentation == "user" || payload.str("user_text") != null || payload.str("user_submission_id") != null ||
            payload.bool("user_prompt_deferred") == true || !payload.arr("user_attachment_refs").isNullOrEmpty()
    }

    /** Null for non-producer starts. The empty string is a classified notice whose text was not sent. */
    fun start(payload: JsonObject): String? {
        val first = payload.arr("messages")?.firstOrNull() as? JsonObject
        val row = first?.takeIf { it.str("role") == "user" }?.let(TranscriptRow::parse)
        val metadata = payload.obj("display_metadata")
        val presentation = metadata?.str("presentation") ?: row?.presentation
        if (humanStart(payload)) return null
        if (presentation != "notice" && payload.str("display_kind") !in noticeKinds &&
            payload.str("notification_category") != "diagnostic" && metadata?.str("notification_category") != "diagnostic" && row?.let(::isRow) != true &&
            payload.str("text")?.let(::isLegacy) != true
        ) return null
        return payload.str("display_text")?.takeIf { it.isNotBlank() }
            ?: payload.str("text") ?: row?.text.orEmpty()
    }
}

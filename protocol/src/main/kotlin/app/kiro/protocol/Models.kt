package app.kiro.protocol

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** What `session.create` / `session.resume` hand back (CanonicalSnapshot), reduced to what the client uses. */
data class SessionSnapshot(
    val sessionId: String,
    val storedSessionId: String,
    val running: Boolean,
    val executionGeneration: Long,
    val lastSequence: Long,
    val replayEpoch: String?,
    val subscriptionId: String?,
    val pending: List<PendingAdmission>,
    val prompts: List<PendingPrompt>,
    val messageCount: Int,
    /** Fence for `session.mutate`; rises with every turn and every change. */
    val revision: Long = 0,
    /** Model, provider and thinking depth the session runs with (`info` of the snapshot). */
    val selection: ModelSelection = ModelSelection(),
) {
    companion object {
        fun parse(o: JsonObject): SessionSnapshot {
            val sid = o.str("session_id") ?: throw IllegalArgumentException("snapshot without session_id")
            return SessionSnapshot(
                sessionId = sid,
                storedSessionId = o.str("stored_session_id") ?: sid,
                running = o.bool("running") ?: false,
                executionGeneration = o.long("execution_generation") ?: 0,
                lastSequence = o.long("last_sequence") ?: 0,
                replayEpoch = o.str("replay_epoch"),
                subscriptionId = o.str("subscription_id"),
                pending = o.arr("pending")?.mapNotNull { (it as? JsonObject)?.let(PendingAdmission::parse) } ?: emptyList(),
                prompts = o.arr("prompts")?.mapNotNull { (it as? JsonObject)?.let(PendingPrompt::parse) } ?: emptyList(),
                messageCount = o.long("message_count")?.toInt() ?: 0,
                revision = o.long("revision") ?: 0,
                selection = o.obj("info")?.let(::selectionOf) ?: ModelSelection(),
            )
        }
    }
}

/** A submitted prompt the owner has admitted: `queued` while another turn runs, then `started`. */
data class PendingAdmission(
    val admissionId: String,
    val status: String,
    val text: String,
    val inputId: String?,
    val controls: List<String>,
    val automation: Boolean? = null,
    val steering: Boolean = false,
    val displayKind: String? = null,
) {
    companion object {
        fun parse(o: JsonObject) = PendingAdmission(
            admissionId = o.str("admission_id") ?: "",
            status = o.str("status") ?: "",
            text = o.str("text") ?: "",
            inputId = o.str("input_id"),
            controls = o.strings("controls"),
            automation = o.bool("automation"),
            steering = o.bool("steering") == true,
            displayKind = o.str("display_kind"),
        )
    }
}

/** An open `clarify` or `approval` question (snapshot form and live-event form share this shape). */
data class PendingPrompt(
    val kind: String,
    val promptId: String,
    val executionGeneration: Long,
    val choices: List<String>,
    val command: String?,
    val description: String?,
    val question: String?,
    val multiSelect: Boolean,
    val timeoutSeconds: Int?,
) {
    companion object {
        fun parse(o: JsonObject) = PendingPrompt(
            kind = o.str("kind") ?: "",
            promptId = o.str("prompt_id") ?: "",
            executionGeneration = o.long("execution_generation") ?: 0,
            choices = o.strings("choices"),
            command = o.str("command"),
            description = o.str("description"),
            question = o.str("question"),
            multiSelect = o.bool("multi_select") ?: false,
            timeoutSeconds = o.long("timeout_s")?.toInt(),
        )
    }
}

/** One row of `session.list`. */
data class SessionRow(
    val id: String,
    val title: String,
    val source: String?,
    val startedAt: Double?,
    val lastActiveAt: Double?,
    val messageCount: Int,
    val running: Boolean,
    val preview: String?,
    val lastReply: String?,
    /** 0.9.5: pinned (`session.mutate` op `sidebar`); the same flag as in Hermes Desktop (`sessions.pinned`). Absent on old servers = false. */
    val pinned: Boolean = false,
) {
    /** What the list shows when the session has no title yet. */
    val displayTitle: UiText
        get() = (title.takeIf { it.isNotBlank() && it != "<private>" } ?: preview?.takeIf { it.isNotBlank() })
            ?.let { verbatim(it) }
            ?: msg(MsgId.SESSION_NEW_TITLE)

    val sortKey: Double get() = lastActiveAt ?: startedAt ?: 0.0

    /** Automatic runs (morning brief ...): hidden from the list unless asked for. */
    val isAutomatic: Boolean get() = source == "cron"

    /** A chat that lives on Telegram. Its session is never resumed from the app: resuming would mount it on the Telegram lane. */
    val isTelegram: Boolean get() = source == "telegram"

    /** Chats the app itself (or the same person's terminal) started: the only ones the app renames or deletes. */
    val isOwn: Boolean get() = source == null || source == "local" || source == "gui"

    /** Short label of where the chat lives, for the list. */
    val originLabel: UiText
        get() = when (source) {
            null, "", "local", "gui" -> verbatim("App")
            "telegram" -> verbatim("Telegram")
            "cron" -> msg(MsgId.ORIGIN_AUTOMATIC)
            "tui", "cli" -> verbatim("Terminal")
            else -> verbatim(source.replaceFirstChar { it.uppercase() })
        }

    companion object {
        fun parse(o: JsonObject) = SessionRow(
            id = o.str("session_id") ?: o.str("id") ?: "",
            title = o.str("title") ?: "",
            source = o.str("source"),
            startedAt = o.double("started_at"),
            lastActiveAt = o.double("last_active_at"),
            messageCount = o.long("message_count")?.toInt() ?: 0,
            running = o.bool("running") ?: false,
            preview = o.str("preview"),
            lastReply = o.str("last_reply"),
            pinned = o.bool("pinned") ?: false,
        )
    }
}

/** One display row of `session.transcript` (or a message of a resume snapshot). */
data class TranscriptRow(
    val role: String,
    val text: String,
    val name: String?,
    val context: String?,
    val toolCallId: String?,
    val rowId: Long?,
    val timestamp: Double?,
    val rowKind: String,
    val displayKind: String?,
    /** The client's `submission_id` the server stored on a user row (`display_metadata.submission_id`): lets a send be matched to its row. */
    val submissionId: String? = null,
    val presentation: String? = null,
    val detachedNotice: Boolean = false,
) {
    companion object {
        fun parse(o: JsonObject): TranscriptRow {
            val content: JsonElement? = o["content"]
            val metadata = o.obj("display_metadata")
            val text = o.str("text")
                ?: (content as? JsonPrimitive)?.takeIf { it !is JsonNull }?.contentOrNull
                ?: ""
            return TranscriptRow(
                role = o.str("role") ?: "",
                text = text,
                name = o.str("name"),
                context = o.str("context"),
                toolCallId = o.str("tool_call_id"),
                rowId = o.long("row_id"),
                timestamp = o.double("timestamp"),
                rowKind = o.str("row_kind") ?: "message",
                displayKind = o.str("display_kind"),
                submissionId = (metadata?.str("submission_id") ?: o.str("submission_id"))?.takeIf { it.isNotBlank() },
                presentation = metadata?.str("presentation"),
                detachedNotice = metadata?.str("completion_admission") != null,
            )
        }
    }
}

data class TranscriptPage(val rows: List<TranscriptRow>, val nextCursor: String?, val reset: Boolean)

/** `prompt.submit` answer: the admission, plus whether it will wait behind a running turn. */
data class Admission(val admissionId: String, val status: String, val sequence: Long?) {
    val queued: Boolean get() = status == "queued"
}

/** `file.attach` answer. [refText] (`@file:/path`) must travel inside the prompt text. */
data class StagedFile(val name: String, val path: String, val refText: String)

/** `image.attach_bytes` answer; the image rides on `prompt.submit.attachments`. */
data class StagedImage(val name: String, val path: String, val mime: String)

data class ReplayResult(val events: List<IncomingFrame.Event>, val snapshotRequired: Boolean, val truncated: Boolean)

/** Model/provider/thinking depth out of a `session.info` payload (snapshot or event); absent keys stay null. */
fun selectionOf(info: JsonObject): ModelSelection = ModelSelection(
    model = info.str("model")?.takeIf { it.isNotBlank() },
    provider = info.str("provider")?.takeIf { it.isNotBlank() },
    effort = info.str("reasoning_effort")?.takeIf { it.isNotBlank() },
)

/** `session.mutate` answer: the new fences plus what changed. */
data class MutateResult(
    val revision: Long,
    val executionGeneration: Long,
    val operation: String,
    val model: String?,
    val provider: String?,
    val effort: String?,
    /** `operation:"compress"` only: what happened (never null for that operation). */
    val compress: CompressResult? = null,
    val sessionId: String? = null,
    val status: String? = null,
    val guard: ModelMutationGuard? = null,
)

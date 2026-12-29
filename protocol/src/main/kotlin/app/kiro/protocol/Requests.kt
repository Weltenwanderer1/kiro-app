package app.kiro.protocol

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Marks a prompt as spoken. [interrupted]: the user cut the previous answer off, the model should know. */
data class VoiceTurn(val interrupted: Boolean = false)

/**
 * Parameter builders for the canonical `hermes-gateway-v1` calls this client makes. Pure functions, so the
 * contract tests can compare them with the frames recorded from the real gateway.
 *
 * Verified against Hermes 0.23.5 (spike/fixtures/canonical):
 *  - `session.create` takes `client:{name,version,kind:"mobile"}`; `title` must NOT be sent (it is a
 *    get-or-create key: a repeated title returns the old session).
 *  - the session id is stable (`local-…`); `session.resume` works at any time, there is no 20 s reap.
 *  - clarify/approval arrive as events and are answered with `*.respond` carrying the prompt's own
 *    `execution_generation` and `prompt_id`.
 */
object Rpc {
    const val CLIENT_NAME = "kiro-app"
    const val CLIENT_KIND = "mobile"

    object Method {
        const val CAPABILITIES = "client.capabilities"
        const val DESCRIBE = "runtime.describe"
        const val PING = "gateway.ping"
        const val SESSION_CREATE = "session.create"
        const val SESSION_RESUME = "session.resume"
        const val SESSION_LIST = "session.list"
        const val SESSION_TRANSCRIPT = "session.transcript"
        const val SESSION_DETACH = "session.detach"
        const val SESSION_INTERRUPT = "session.interrupt"
        const val SESSION_STEER = "session.steer"
        const val EVENTS_SINCE = "session.events.since"
        const val PROMPT_SUBMIT = "prompt.submit"
        const val CLARIFY_RESPOND = "clarify.respond"
        const val APPROVAL_RESPOND = "approval.respond"
        const val IMAGE_ATTACH_BYTES = "image.attach_bytes"
        const val FILE_ATTACH = "file.attach"
        const val MODEL_OPTIONS = "model.options"
        const val SESSION_MUTATE = "session.mutate"
        const val COMMANDS_CATALOG = "commands.catalog"
        const val SLASH_EXEC = "slash.exec"
        const val COMMAND_DISPATCH = "command.dispatch"
        const val PROFILES_LIST = "profiles.list"
        const val PROFILES_GET_ASSET = "profiles.get_asset"
    }

    /** `profiles.list` without the per-profile session previews: names and descriptions only (read-only, cheap). */
    fun profilesList(): JsonObject = buildJsonObject { put("include_sessions", false) }

    fun profileAvatar(name: String): JsonObject = buildJsonObject {
        put("name", name)
        put("asset", "avatar")
    }

    fun capabilities(): JsonObject = buildJsonObject { put("server_requests", true) }

    fun sessionCreate(profile: String, appVersion: String): JsonObject = buildJsonObject {
        put("profile", profile)
        put("source", "gui")
        put(
            "client",
            buildJsonObject {
                put("name", CLIENT_NAME)
                put("version", appVersion)
                put("kind", CLIENT_KIND)
            },
        )
    }

    fun sessionResume(profile: String, sessionId: String): JsonObject = buildJsonObject {
        put("session_id", sessionId)
        put("profile", profile)
    }

    fun sessionList(profile: String, limit: Int, cursor: String? = null): JsonObject = buildJsonObject {
        put("profile", profile)
        put("scope", "stored")
        put("picker", true)
        put("limit", limit)
        // The cursor binds to the filters (verified: another limit is accepted, another scope is not).
        if (cursor != null) put("cursor", cursor)
    }

    /** The open sessions: `stored` leaves out every local session that is still open (verified, fixture 22). No cursor. */
    fun sessionListLive(profile: String, limit: Int): JsonObject = buildJsonObject {
        put("profile", profile)
        put("scope", "live")
        put("picker", true)
        put("limit", limit)
    }

    /**
     * Stored sessions whose title or id contains [text] (`scope:"stored"` + `query`, 1-200 characters), hidden ones included, any
     * source the list shows (Telegram, cron, terminal ...). Not the exact title lookup below: that one skips Telegram and archived
     * rows. The cursor binds to the same `query` and `include_hidden` (verified, fixture 24 / probe 0.8.2). At most 200 per page.
     */
    fun sessionListQuery(profile: String, text: String, limit: Int, cursor: String? = null): JsonObject = buildJsonObject {
        put("profile", profile)
        put("scope", "stored")
        put("query", text)
        put("include_hidden", true)
        put("limit", limit)
        if (cursor != null) put("cursor", cursor)
    }

    /** Exact (case-sensitive) title lookup of an OPEN or terminal session; no `scope`/`picker`, the gateway refuses both with it. */
    fun sessionByTitle(profile: String, title: String): JsonObject = buildJsonObject {
        put("profile", profile)
        put("title", title)
    }

    fun commandsCatalog(profile: String, sessionId: String?): JsonObject = buildJsonObject {
        put("profile", profile)
        if (sessionId != null) put("session_id", sessionId)
    }

    /** [command] is the whole line with its slash: `/status` or `/plan Text`. */
    fun slashExec(profile: String, sessionId: String, command: String): JsonObject = buildJsonObject {
        put("session_id", sessionId)
        put("profile", profile)
        put("command", command)
    }

    /** [name] has no slash. */
    fun commandDispatch(profile: String, sessionId: String, name: String, arg: String): JsonObject = buildJsonObject {
        put("session_id", sessionId)
        put("profile", profile)
        put("name", name)
        put("arg", arg)
    }

    fun transcript(profile: String, sessionId: String, limit: Int, cursor: String?): JsonObject = buildJsonObject {
        put("session_id", sessionId)
        put("profile", profile)
        put("limit", limit)
        put("order", "latest")
        if (cursor != null) put("cursor", cursor)
    }

    fun detach(sessionId: String, subscriptionId: String): JsonObject = buildJsonObject {
        put("session_id", sessionId)
        put("subscription_id", subscriptionId)
    }

    fun promptSubmit(
        profile: String,
        sessionId: String,
        text: String,
        submissionId: String,
        images: List<StagedImage> = emptyList(),
        voice: VoiceTurn? = null,
        queued: Boolean = false,
    ): JsonObject = buildJsonObject {
        put("session_id", sessionId)
        put("profile", profile)
        put("text", text)
        put("submission_id", submissionId)
        // `/queue`: the server holds the prompt behind a running turn and never redirects or steers with it.
        if (queued) put("queued", true)
        // A spoken turn: the server answers shorter and sayable, and runs it on the chat's own model pick.
        if (voice != null) {
            put("voice_turn", true)
            if (voice.interrupted) put("interrupted", true)
        }
        if (images.isNotEmpty()) {
            put(
                "attachments",
                buildJsonArray {
                    images.forEach {
                        add(
                            buildJsonObject {
                                put("path", it.path)
                                put("mime", it.mime)
                            },
                        )
                    }
                },
            )
        }
    }

    fun interrupt(profile: String, sessionId: String, generation: Long): JsonObject = buildJsonObject {
        put("session_id", sessionId)
        put("profile", profile)
        put("execution_generation", generation)
    }

    fun steer(profile: String, sessionId: String, generation: Long, text: String): JsonObject = buildJsonObject {
        put("session_id", sessionId)
        put("profile", profile)
        put("execution_generation", generation)
        put("text", text)
    }

    fun clarifyRespond(profile: String, sessionId: String, generation: Long, promptId: String, answer: String): JsonObject =
        buildJsonObject {
            put("session_id", sessionId)
            put("profile", profile)
            put("execution_generation", generation)
            put("prompt_id", promptId)
            put("answer", answer)
        }

    fun approvalRespond(profile: String, sessionId: String, generation: Long, promptId: String, choice: String): JsonObject =
        buildJsonObject {
            put("session_id", sessionId)
            put("profile", profile)
            put("execution_generation", generation)
            put("prompt_id", promptId)
            put("choice", choice)
        }

    fun imageAttachBytes(profile: String, sessionId: String, base64: String, filename: String): JsonObject = buildJsonObject {
        put("session_id", sessionId)
        put("profile", profile)
        put("content_base64", base64)
        put("filename", filename)
    }

    fun fileAttach(profile: String, sessionId: String, dataUrl: String, name: String): JsonObject = buildJsonObject {
        put("session_id", sessionId)
        put("profile", profile)
        put("data_url", dataUrl)
        put("name", name)
    }

    fun eventsSince(profile: String, sessionId: String, lastSequence: Long, replayEpoch: String?): JsonObject = buildJsonObject {
        put("session_id", sessionId)
        put("profile", profile)
        put("last_sequence", lastSequence)
        if (replayEpoch != null) put("replay_epoch", replayEpoch)
    }

    fun modelOptions(profile: String): JsonObject = buildJsonObject { put("profile", profile) }

    /**
     * `session.mutate` changes one setting of one session, fenced by the revision/generation the client last saw.
     * [operation] is `model` (payload model+provider) or `reasoning` (payload effort). Never `config.set`: the
     * gateway refuses that for `model`, and the profile default must stay untouched.
     */
    fun sessionMutate(
        profile: String,
        sessionId: String,
        requestId: String,
        revision: Long,
        generation: Long,
        operation: String,
        payload: JsonObject,
    ): JsonObject = buildJsonObject {
        put("session_id", sessionId)
        put("profile", profile)
        put("request_id", requestId)
        put("expected_revision", revision)
        put("expected_generation", generation)
        put("operation", operation)
        put("payload", payload)
    }

    fun modelPayload(model: String, provider: String, confirm: String? = null): JsonObject = buildJsonObject {
        put("model", model)
        put("provider", provider)
        if (confirm != null) put("confirm", confirm)
    }

    fun effortPayload(effort: String): JsonObject = buildJsonObject { put("effort", effort) }

    /** `compress`: `{}` or `{"focus": <raw argument text>}` (the server parses topic, `--preview`, `here N`). */
    fun compressPayload(focus: String): JsonObject = buildJsonObject { if (focus.isNotBlank()) put("focus", focus.trim()) }

    fun emptyArray(): JsonArray = JsonArray(emptyList())
}

package app.kiro.protocol

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/** What the chat logic needs from the gateway; [GatewayApi] is the real one, tests use a fake. */
interface ChatBackend {
    suspend fun createSession(profile: String): SessionSnapshot
    suspend fun resumeSession(profile: String, sessionId: String): SessionSnapshot
    suspend fun listSessions(profile: String, limit: Int = 40): List<SessionRow>

    /** One page of the stored session list; [cursor] continues after the page that returned it. */
    suspend fun listSessionsPage(profile: String, limit: Int, cursor: String?): SessionPage =
        SessionPage(listSessions(profile, limit), null)

    /**
     * The open (live) sessions (`session.list` scope `live`): they are not in the stored list until they are closed. No cursor,
     * newest first, at most [limit]. A server that does not know the scope may fail; callers treat that as "none".
     */
    suspend fun listLiveSessions(profile: String, limit: Int): List<SessionRow> = emptyList()

    /** One page of the stored sessions whose title or id contains [text] (`session.list` with `query`), hidden ones included. */
    suspend fun searchSessionsPage(profile: String, text: String, limit: Int, cursor: String?): SessionPage = SessionPage(emptyList(), null)

    /** The session whose title is exactly [title] (`session.list` with `title`), or null. Covers open sessions, which the stored list lacks. */
    suspend fun sessionByTitle(profile: String, title: String): SessionRow? = null

    /** The "/" commands of this profile (`commands.catalog`). */
    suspend fun commandCatalog(profile: String, sessionId: String?): SlashCatalog = SlashCatalog.EMPTY

    /** `slash.exec`: [line] is the whole command with its slash. Refusals arrive as [RpcException] (4001 unsupported, 4018 use dispatch). */
    suspend fun slashExec(profile: String, sessionId: String, line: String): SlashOutcome =
        throw RpcException(4001, "unsupported_command")

    /** `command.dispatch`: [name] without slash. */
    suspend fun commandDispatch(profile: String, sessionId: String, name: String, arg: String): SlashOutcome =
        throw RpcException(4001, "unsupported_command")
    suspend fun transcript(profile: String, sessionId: String, limit: Int = 60, cursor: String? = null): TranscriptPage
    suspend fun detach(sessionId: String, subscriptionId: String)
    suspend fun submit(profile: String, sessionId: String, text: String, submissionId: String, images: List<StagedImage> = emptyList(), voice: VoiceTurn? = null, queued: Boolean = false): Admission
    suspend fun interrupt(profile: String, sessionId: String, generation: Long)
    suspend fun steer(profile: String, sessionId: String, generation: Long, text: String): String
    suspend fun answerClarify(profile: String, sessionId: String, p: ChatItem.Prompt, answer: String)
    suspend fun answerApproval(profile: String, sessionId: String, p: ChatItem.Prompt, choice: String)
    suspend fun attachImage(profile: String, sessionId: String, base64: String, filename: String): StagedImage
    suspend fun attachFile(profile: String, sessionId: String, dataUrl: String, name: String): StagedFile
    suspend fun eventsSince(profile: String, sessionId: String, lastSeq: Long, epoch: String?): ReplayResult

    /** The profile's model catalogue: every authenticated provider (0.13; the chat narrows it with [ChatOffer]). */
    suspend fun modelOptions(profile: String): ModelCatalog

    /** The agents of the server (`profiles.list`, read-only). A fake that does not know them reports none. */
    suspend fun serverProfiles(): List<ServerProfile> = emptyList()

    /** Changes the model (`operation="model"`) or thinking depth (`"reasoning"`) of this session only. */
    suspend fun mutate(
        profile: String,
        sessionId: String,
        operation: String,
        payload: JsonObject,
        revision: Long,
        generation: Long,
        requestId: String,
    ): MutateResult
}

/** Typed calls on top of [GatewayClient]. One instance serves every session; the profile travels per call. */
class GatewayApi(private val client: GatewayClient, private val appVersion: String) : ChatBackend {

    private suspend fun obj(method: String, params: JsonObject, timeoutMs: Long = 30_000): JsonObject =
        client.call(method, params, timeoutMs) as? JsonObject
            ?: throw ConnectionLostException(msg(MsgId.RPC_NO_OBJECT, method))

    override suspend fun createSession(profile: String): SessionSnapshot =
        SessionSnapshot.parse(obj(Rpc.Method.SESSION_CREATE, Rpc.sessionCreate(profile, appVersion)))

    override suspend fun resumeSession(profile: String, sessionId: String): SessionSnapshot =
        SessionSnapshot.parse(obj(Rpc.Method.SESSION_RESUME, Rpc.sessionResume(profile, sessionId)))

    override suspend fun listSessions(profile: String, limit: Int): List<SessionRow> =
        obj(Rpc.Method.SESSION_LIST, Rpc.sessionList(profile, limit)).arr("sessions")
            ?.mapNotNull { (it as? JsonObject)?.let(SessionRow::parse) }
            ?.filter { it.id.isNotBlank() }
            ?: emptyList()

    override suspend fun listSessionsPage(profile: String, limit: Int, cursor: String?): SessionPage {
        val r = obj(Rpc.Method.SESSION_LIST, Rpc.sessionList(profile, limit, cursor))
        val rows = r.arr("sessions")?.mapNotNull { (it as? JsonObject)?.let(SessionRow::parse) }?.filter { it.id.isNotBlank() } ?: emptyList()
        return SessionPage(rows, r.str("next_cursor")?.takeIf { it.isNotBlank() })
    }

    override suspend fun listLiveSessions(profile: String, limit: Int): List<SessionRow> =
        obj(Rpc.Method.SESSION_LIST, Rpc.sessionListLive(profile, limit)).arr("sessions")
            ?.mapNotNull { (it as? JsonObject)?.let(SessionRow::parse) }
            ?.filter { it.id.isNotBlank() }
            ?: emptyList()

    override suspend fun searchSessionsPage(profile: String, text: String, limit: Int, cursor: String?): SessionPage {
        val r = obj(Rpc.Method.SESSION_LIST, Rpc.sessionListQuery(profile, text, limit, cursor))
        val rows = r.arr("sessions")?.mapNotNull { (it as? JsonObject)?.let(SessionRow::parse) }?.filter { it.id.isNotBlank() } ?: emptyList()
        return SessionPage(rows, r.str("next_cursor")?.takeIf { it.isNotBlank() })
    }

    override suspend fun sessionByTitle(profile: String, title: String): SessionRow? = try {
        obj(Rpc.Method.SESSION_LIST, Rpc.sessionByTitle(profile, title)).arr("sessions")
            ?.firstNotNullOfOrNull { (it as? JsonObject)?.let(SessionRow::parse)?.takeIf { row -> row.id.isNotBlank() } }
    } catch (e: RpcException) {
        // Telegram and archived rows answer `not_found`: not an open session, so none.
        if (e.reason == "not_found") null else throw e
    }

    override suspend fun commandCatalog(profile: String, sessionId: String?): SlashCatalog =
        SlashCatalog.parse(obj(Rpc.Method.COMMANDS_CATALOG, Rpc.commandsCatalog(profile, sessionId), 20_000))

    override suspend fun slashExec(profile: String, sessionId: String, line: String): SlashOutcome =
        SlashOutcome.parse(obj(Rpc.Method.SLASH_EXEC, Rpc.slashExec(profile, sessionId, line), 90_000))

    override suspend fun commandDispatch(profile: String, sessionId: String, name: String, arg: String): SlashOutcome =
        SlashOutcome.parse(obj(Rpc.Method.COMMAND_DISPATCH, Rpc.commandDispatch(profile, sessionId, name, arg), 90_000))

    /** History, oldest first. [cursor] pages further back. */
    override suspend fun transcript(profile: String, sessionId: String, limit: Int, cursor: String?): TranscriptPage {
        val r = obj(Rpc.Method.SESSION_TRANSCRIPT, Rpc.transcript(profile, sessionId, limit, cursor))
        val rows = r.arr("rows")?.mapNotNull { (it as? JsonObject)?.let(TranscriptRow::parse) } ?: emptyList()
        // The server answers newest-first for order=latest; the timeline wants oldest-first.
        return TranscriptPage(rows.sortedBy { it.timestamp ?: 0.0 }, r.str("next_cursor"), r.bool("reset") ?: false)
    }

    override suspend fun detach(sessionId: String, subscriptionId: String) {
        runCatching { client.call(Rpc.Method.SESSION_DETACH, Rpc.detach(sessionId, subscriptionId), 10_000) }
    }

    /** Idempotent per [submissionId]: a retry after a lost answer does not run the prompt twice. */
    override suspend fun submit(
        profile: String,
        sessionId: String,
        text: String,
        submissionId: String,
        images: List<StagedImage>,
        voice: VoiceTurn?,
        queued: Boolean,
    ): Admission {
        val r = obj(Rpc.Method.PROMPT_SUBMIT, Rpc.promptSubmit(profile, sessionId, text, submissionId, images, voice, queued))
        return Admission(r.str("admission_id") ?: "", r.str("status") ?: "", r.long("sequence"))
    }

    override suspend fun interrupt(profile: String, sessionId: String, generation: Long) {
        client.call(Rpc.Method.SESSION_INTERRUPT, Rpc.interrupt(profile, sessionId, generation), 15_000)
    }

    /** Redirects the running turn; returns the server's verdict (`queued`/`redirected`/`rejected`). */
    override suspend fun steer(profile: String, sessionId: String, generation: Long, text: String): String =
        obj(Rpc.Method.SESSION_STEER, Rpc.steer(profile, sessionId, generation, text)).str("status") ?: "queued"

    override suspend fun answerClarify(profile: String, sessionId: String, p: ChatItem.Prompt, answer: String) {
        client.call(Rpc.Method.CLARIFY_RESPOND, Rpc.clarifyRespond(profile, sessionId, p.generation, p.id.removePrefix("p:"), answer))
    }

    override suspend fun answerApproval(profile: String, sessionId: String, p: ChatItem.Prompt, choice: String) {
        client.call(Rpc.Method.APPROVAL_RESPOND, Rpc.approvalRespond(profile, sessionId, p.generation, p.id.removePrefix("p:"), choice))
    }

    override suspend fun attachImage(profile: String, sessionId: String, base64: String, filename: String): StagedImage {
        val r = obj(Rpc.Method.IMAGE_ATTACH_BYTES, Rpc.imageAttachBytes(profile, sessionId, base64, filename), 60_000)
        return StagedImage(
            name = r.str("name") ?: filename,
            path = r.str("path") ?: throw ConnectionLostException(msg(MsgId.UPLOAD_IMAGE_NO_PATH)),
            mime = r.str("mime") ?: "image/jpeg",
        )
    }

    override suspend fun attachFile(profile: String, sessionId: String, dataUrl: String, name: String): StagedFile {
        val r = obj(Rpc.Method.FILE_ATTACH, Rpc.fileAttach(profile, sessionId, dataUrl, name), 120_000)
        return StagedFile(
            name = r.str("name") ?: name,
            path = r.str("path") ?: "",
            refText = r.str("ref_text") ?: throw ConnectionLostException(msg(MsgId.UPLOAD_FILE_NO_REF)),
        )
    }

    override suspend fun eventsSince(profile: String, sessionId: String, lastSeq: Long, epoch: String?): ReplayResult {
        val r = obj(Rpc.Method.EVENTS_SINCE, Rpc.eventsSince(profile, sessionId, lastSeq, epoch))
        val events = r.arr("events")?.mapNotNull {
            (Frames.parse(wrapAsEventFrame(it)) as? IncomingFrame.Event)
        } ?: emptyList()
        return ReplayResult(events, r.bool("snapshot_required") ?: false, r.bool("truncated") ?: false)
    }

    override suspend fun modelOptions(profile: String): ModelCatalog =
        AdminModels.catalog(obj(Rpc.Method.MODEL_OPTIONS, Rpc.modelOptions(profile), 45_000), includeAuthenticatedEmpty = true)

    override suspend fun serverProfiles(): List<ServerProfile> =
        ServerProfiles.parse(obj(Rpc.Method.PROFILES_LIST, Rpc.profilesList(), 20_000))

    override suspend fun mutate(
        profile: String,
        sessionId: String,
        operation: String,
        payload: JsonObject,
        revision: Long,
        generation: Long,
        requestId: String,
    ): MutateResult {
        // `compress` runs a summary model on the server: minutes, not seconds.
        val timeout = if (operation == "compress") 240_000L else 30_000L
        val r = obj(Rpc.Method.SESSION_MUTATE, Rpc.sessionMutate(profile, sessionId, requestId, revision, generation, operation, payload), timeout)
        val pick = operation == "model" || operation == "reasoning"
        return MutateResult(
            revision = r.long("revision") ?: if (pick) -1 else revision,
            executionGeneration = r.long("execution_generation") ?: if (pick) -1 else generation,
            operation = r.str("operation") ?: if (pick) "" else operation,
            model = r.str("model"),
            provider = r.str("provider"),
            effort = r.str("effort"),
            compress = if (operation == "compress") CompressResult.parse(r) else null,
            sessionId = r.str("session_id") ?: if (pick) "" else null,
            status = r.str("status"),
            guard = ModelMutationGuard.parse(r),
        )
    }

    // events.since returns bare event objects; reuse the frame parser by wrapping them like live frames
    private fun wrapAsEventFrame(e: JsonElement): String =
        "{\"jsonrpc\":\"2.0\",\"method\":\"event\",\"params\":$e}"

}

package app.kiro.protocol

import kotlinx.serialization.json.JsonObject

/** Delivery state of something the user sent from this device. */
enum class SendState { SENDING, QUEUED, SENT, FAILED }

enum class ToolState { RUNNING, DONE, ERROR }

enum class PromptState { OPEN, ANSWERED, SETTLED }

/** One row of the conversation. Ids are stable so Compose can key on them. */
sealed interface ChatItem {
    val id: String

    data class User(
        override val id: String,
        val text: String,
        val attachmentNames: List<String> = emptyList(),
        val sendState: SendState = SendState.SENT,
        val error: UiText? = null,
        /** 0.9.4: a short line under the bubble, e.g. that a scheduled message went out late. */
        val note: UiText? = null,
        /** 0.12: the submission id the server stored with this row (history only); a local bubble is matched to its row by it. */
        val submissionId: String? = null,
    ) : ChatItem

    data class Assistant(
        override val id: String,
        val text: String,
        val streaming: Boolean,
        /** `interrupted` / `error` / null. */
        val status: String? = null,
        /** 0.14.4: the answer to one of the server's own messages; hidden with the notices (settings). */
        val notice: Boolean = false,
    ) : ChatItem

    data class Tool(
        override val id: String,
        val name: String,
        val context: String?,
        val state: ToolState,
        val durationSeconds: Double? = null,
    ) : ChatItem

    /** A `clarify` question or an `approval` request waiting for the user. */
    data class Prompt(
        override val id: String,
        val kind: String,
        val generation: Long,
        val title: UiText,
        val detail: String?,
        val choices: List<String>,
        val multiSelect: Boolean,
        val state: PromptState,
        val answer: String? = null,
    ) : ChatItem {
        val isApproval: Boolean get() = kind == "approval"
    }

    /**
     * The server talking to the model, not to the reader: a finished background process, a subagent result, a Kanban card.
     * The gateway marks such user rows (`display_kind` internal_notification, process_complete, async_delegation_complete, or
     * `presentation: notice`), and 0.14.4 draws them as this quiet row so they can be hidden (settings, default off).
     */
    data class Notice(override val id: String, val text: UiText) : ChatItem

    /**
     * What the gateway answered to a "/" command (or the app to itself): a quiet bubble in the chat, Markdown.
     * Local only: it is never sent to the model and does not come back after a reload.
     */
    data class System(override val id: String, val title: String?, val text: UiText, val isError: Boolean = false) : ChatItem
}

data class UsageInfo(val contextUsed: Long, val contextMax: Long, val model: String?)

/** Everything the chat screen needs about one session. Immutable; [ChatReducer] produces the next value. */
data class ChatState(
    val items: List<ChatItem> = emptyList(),
    val running: Boolean = false,
    val executionGeneration: Long = 0,
    val lastSeq: Long = 0,
    val replayEpoch: String? = null,
    val usage: UsageInfo? = null,
    /** Fence for `session.mutate` (with [executionGeneration]); rises with every turn and every change. */
    val revision: Long = 0,
    /** What the session runs with, as the gateway last confirmed it. */
    val selection: ModelSelection = ModelSelection(),
    /** The running turn was started by the server's own message (a background process, a Kanban card): its answer is a notice too. */
    val noticeTurn: Boolean = false,
    /** The latest terminal human reply, never a previous turn's text or an automation result. */
    val completedReply: String? = null,
    /** A public human prompt wins over heuristics and the execution-trust bit of a batched admission. */
    internal val humanStartGeneration: Long? = null,
) {
    val hasOpenPrompt: Boolean get() = items.any { it is ChatItem.Prompt && it.state == PromptState.OPEN }
}

/**
 * Folds the gateway's event stream into [ChatState]. Pure and deterministic, so the contract tests run it over
 * recorded frames.
 *
 * Rules learned from the recordings (Hermes 0.23.5):
 *  - A turn can contain several assistant bubbles (`turn_id` changes after a tool round or a steer); each
 *    bubble streams via `message.delta {text, turn_id, segment, offset}`. `offset` makes replays idempotent.
 *  - `message.complete.text` is only the *last* bubble after a steer, but the whole text after an interrupt:
 *    it replaces the last bubble's text only when it extends it.
 *  - A queued prompt becomes its own admission with a new `execution_generation`.
 *  - `clarify.request`/`approval.request` are events; `*.settled` closes them (also after an answer).
 */
object ChatReducer {
    fun reduce(state: ChatState, ev: IncomingFrame.Event): ChatState {
        // Replay hygiene: only session-scoped events carry seq; drop anything we already folded in.
        var s = state
        if (ev.seq != null) {
            if (s.replayEpoch != null && ev.replayEpoch != null && ev.replayEpoch != s.replayEpoch) {
                s = s.copy(replayEpoch = ev.replayEpoch, lastSeq = 0)
            } else if (s.replayEpoch == null && ev.replayEpoch != null) {
                s = s.copy(replayEpoch = ev.replayEpoch)
            }
            if (ev.seq <= s.lastSeq) return s
            s = s.copy(lastSeq = ev.seq)
        }
        val gen = ev.executionGeneration ?: s.executionGeneration
        return when (ev.type) {
            "message.start" -> onStart(s, ev, gen)
            "session.info" -> onInfo(s, ev, gen)
            "session.updated" -> onUpdated(s, ev)
            "message.delta" -> onDelta(s.copy(executionGeneration = gen), ev)
            "tool.start" -> onToolStart(s, ev)
            "tool.complete" -> onToolComplete(s, ev)
            "clarify.request", "approval.request" -> onPromptRequest(s, ev)
            "clarify.settled", "approval.settled" -> onPromptSettled(s, ev)
            "message.complete" -> onComplete(s, ev)
            "error" -> onError(s, ev)
            "session.usage" -> onUsage(s, ev)
            else -> s
        }
    }

    private fun onStart(s: ChatState, ev: IncomingFrame.Event, generation: Long): ChatState {
        val text = ServerNotices.start(ev.payload)
        // If a terminal frame was missed, a new start still fences the earlier turn's streaming bubble.
        val tail = s.items.indexOfLast { it is ChatItem.Assistant && it.streaming }
        val items = if (tail < 0 && text.isNullOrBlank()) s.items else s.items.toMutableList().apply {
            if (tail >= 0) this[tail] = (this[tail] as ChatItem.Assistant).copy(streaming = false)
            if (!text.isNullOrBlank()) {
                val id = "n:start:${ev.payload.str("turn_id") ?: ev.admissionId ?: ev.seq ?: size}"
                if (none { it.id == id }) add(ChatItem.Notice(id, verbatim(noticeText(text))))
            }
        }
        return s.copy(items = items, running = true, executionGeneration = generation, noticeTurn = text != null, completedReply = null,
            humanStartGeneration = generation.takeIf { ServerNotices.humanStart(ev.payload) })
    }

    private fun onError(s: ChatState, ev: IncomingFrame.Event): ChatState {
        val text = ev.payload.str("message")?.takeIf { it.isNotBlank() } ?: return s
        return s.copy(items = s.items + ChatItem.System("n:error:${ev.seq ?: s.items.size}", null, verbatim(text), isError = true))
    }

    fun reduceAll(state: ChatState, events: Iterable<IncomingFrame.Event>): ChatState =
        events.fold(state) { acc, e -> reduce(acc, e) }

    private fun bubbleId(turnId: String) = "a:$turnId"

    /** `session.info` carries the fence and (sometimes) model/provider/thinking depth; keys that are absent change nothing. */
    private fun onInfo(s: ChatState, ev: IncomingFrame.Event, generation: Long): ChatState {
        val p = ev.payload
        val sel = selectionOf(p)
        val running = p.bool("running") ?: s.running
        val sameTurn = s.executionGeneration == generation
        val active = if (p.bool("running") == true && s.humanStartGeneration != generation) {
            p.arr("pending")?.asSequence()?.filterIsInstance<JsonObject>()
                ?.filter { it.str("status") == "started" && it.bool("steering") != true }
                ?.take(2)?.singleOrNull()?.let(PendingAdmission::parse)
        } else null
        val notice = (s.noticeTurn && (sameTurn || !running)) || active?.let(ServerNotices::isPendingNotice) == true
        val items = if (notice && !s.noticeTurn && sameTurn) s.items.map { item ->
            if (item is ChatItem.Assistant && item.streaming) item.copy(notice = true) else item
        } else s.items
        return s.copy(
            items = items, running = running, executionGeneration = generation, noticeTurn = notice,
            completedReply = s.completedReply.takeUnless { notice || running && !sameTurn },
            revision = maxOf(s.revision, p.long("revision") ?: 0),
            selection = ModelSelection(sel.model ?: s.selection.model, sel.provider ?: s.selection.provider, sel.effort ?: s.selection.effort),
        )
    }

    /** `session.updated` is the gateway's own confirmation of a `session.mutate` (ours or another client's). */
    private fun onUpdated(s: ChatState, ev: IncomingFrame.Event): ChatState {
        val p = ev.payload
        val sel = s.selection
        val next = when (p.str("operation")) {
            "model" -> sel.copy(model = p.str("model") ?: sel.model, provider = p.str("provider") ?: sel.provider)
            "reasoning" -> sel.copy(effort = p.str("effort") ?: sel.effort)
            else -> sel
        }
        return s.copy(
            revision = maxOf(s.revision, p.long("revision") ?: 0),
            executionGeneration = maxOf(s.executionGeneration, p.long("execution_generation") ?: 0),
            selection = next,
        )
    }

    /** Folds the answer of our own `session.mutate` into the state (fences + what changed). */
    fun applyMutation(s: ChatState, r: MutateResult): ChatState {
        val sel = s.selection
        val next = when (r.operation) {
            "model" -> sel.copy(model = r.model ?: sel.model, provider = r.provider ?: sel.provider)
            "reasoning" -> sel.copy(effort = r.effort ?: sel.effort)
            else -> sel
        }
        return s.copy(
            revision = maxOf(s.revision, r.revision),
            executionGeneration = maxOf(s.executionGeneration, r.executionGeneration),
            selection = next,
        )
    }

    private fun onDelta(s: ChatState, ev: IncomingFrame.Event): ChatState {
        val text = ev.payload.str("text") ?: return s
        val turn = ev.payload.str("turn_id") ?: return s
        val offset = ev.payload.long("offset")?.toInt()
        val id = bubbleId(turn)
        val idx = s.items.indexOfFirst { it.id == id }
        val items = s.items.toMutableList()
        if (idx < 0) {
            // A new turn_id starts a new bubble; the previous one is final.
            for (i in items.indices) {
                val prev = items[i]
                if (prev is ChatItem.Assistant && prev.streaming) items[i] = prev.copy(streaming = false)
            }
            items += ChatItem.Assistant(id, text, streaming = true, notice = s.noticeTurn)
        } else {
            val cur = items[idx] as ChatItem.Assistant
            val merged = when {
                offset == null -> cur.text + text
                offset >= cur.text.length -> cur.text + text // in order (or a gap: better than dropping)
                offset + text.length <= cur.text.length -> cur.text // already have it (replay)
                else -> cur.text.substring(0, offset) + text // overlap: the delta is authoritative
            }
            items[idx] = cur.copy(text = merged, streaming = true)
        }
        return s.copy(items = items, running = true)
    }

    private fun onToolStart(s: ChatState, ev: IncomingFrame.Event): ChatState {
        val toolId = ev.payload.str("tool_id") ?: ev.payload.str("tool_call_id") ?: return s
        val id = "t:$toolId"
        val tool = ChatItem.Tool(
            id = id,
            name = ev.payload.str("name") ?: ev.payload.str("tool_name") ?: "Werkzeug",
            context = ev.payload.str("context"),
            state = ToolState.RUNNING,
        )
        val idx = s.items.indexOfFirst { it.id == id }
        return if (idx >= 0) s else s.copy(items = s.items + tool)
    }

    private fun onToolComplete(s: ChatState, ev: IncomingFrame.Event): ChatState {
        val toolId = ev.payload.str("tool_id") ?: ev.payload.str("tool_call_id") ?: return s
        val id = "t:$toolId"
        val failed = ev.payload.bool("is_error") == true
        val dur = ev.payload.double("duration_s")
        val idx = s.items.indexOfFirst { it.id == id }
        val items = s.items.toMutableList()
        if (idx >= 0) {
            val cur = items[idx] as ChatItem.Tool
            items[idx] = cur.copy(state = if (failed) ToolState.ERROR else ToolState.DONE, durationSeconds = dur)
        } else {
            items += ChatItem.Tool(
                id, ev.payload.str("name") ?: "Werkzeug", ev.payload.str("context"),
                if (failed) ToolState.ERROR else ToolState.DONE, dur,
            )
        }
        return s.copy(items = items)
    }

    private fun onPromptRequest(s: ChatState, ev: IncomingFrame.Event): ChatState {
        val p = PendingPrompt.parse(ev.payload)
        return upsertPrompt(s, p)
    }

    fun upsertPrompt(s: ChatState, p: PendingPrompt): ChatState {
        if (p.promptId.isBlank()) return s
        val id = "p:${p.promptId}"
        if (s.items.any { it.id == id }) return s
        val item = if (p.kind == "approval") {
            ChatItem.Prompt(
                id = id, kind = "approval", generation = p.executionGeneration,
                title = msg(MsgId.PROMPT_APPROVAL), detail = listOfNotNull(p.command, p.description).joinToString("\n").ifBlank { null },
                choices = p.choices, multiSelect = false, state = PromptState.OPEN,
            )
        } else {
            ChatItem.Prompt(
                id = id, kind = "clarify", generation = p.executionGeneration,
                title = p.question?.let { verbatim(it) } ?: msg(MsgId.PROMPT_CLARIFY), detail = null,
                choices = p.choices, multiSelect = p.multiSelect, state = PromptState.OPEN,
            )
        }
        return s.copy(items = s.items + item)
    }

    private fun onPromptSettled(s: ChatState, ev: IncomingFrame.Event): ChatState {
        val pid = ev.payload.str("prompt_id") ?: return s
        return settlePrompt(s, pid, null)
    }

    /** Marks a prompt as answered locally ([answer] set) or closed by the server. */
    fun settlePrompt(s: ChatState, promptId: String, answer: String?): ChatState {
        val id = "p:$promptId"
        val idx = s.items.indexOfFirst { it.id == id }
        if (idx < 0) return s
        val cur = s.items[idx] as ChatItem.Prompt
        val next = when {
            answer != null -> cur.copy(state = PromptState.ANSWERED, answer = answer)
            cur.state == PromptState.OPEN -> cur.copy(state = PromptState.SETTLED)
            else -> cur
        }
        return s.copy(items = s.items.toMutableList().also { it[idx] = next })
    }

    private fun onComplete(s: ChatState, ev: IncomingFrame.Event): ChatState {
        val status = ev.payload.str("status")
        val outcome = ev.payload.str("outcome")
        val items = s.items.toMutableList()
        val lastIdx = items.indexOfLast { it is ChatItem.Assistant }
        val tail = if (lastIdx >= 0) items[lastIdx] as ChatItem.Assistant else null
        val abnormal = when {
            outcome == "interrupted" || status == "interrupted" -> "interrupted"
            status == "error" || status == "failed" || outcome == "failed" || outcome == "error" -> "error"
            else -> null
        }
        val finalText = (ev.payload.str("text") ?: ev.payload.str("content"))?.takeIf { it.isNotBlank() }
            ?: (if (abnormal == "error") ev.payload.str("error") ?: ev.payload.str("failure_reason") else null).orEmpty()
        val notice = s.noticeTurn && abnormal != "error"
        var completed: String? = null
        // Only touch the last bubble if it belongs to this turn (still streaming); otherwise this completes
        // a turn we never saw deltas for (replay after reconnect) and the text is the whole answer.
        if (tail != null && tail.streaming) {
            val text = when {
                s.noticeTurn && abnormal == "error" && finalText.isNotBlank() -> finalText
                finalText.length >= tail.text.length && finalText.startsWith(tail.text) -> finalText
                else -> tail.text
            }
            items[lastIdx] = tail.copy(text = text, streaming = false, status = abnormal, notice = notice)
            completed = text
        } else if (finalText.isNotBlank()) {
            val id = bubbleId(ev.admissionId ?: "c${ev.seq ?: items.size}")
            if (items.none { it.id == id }) items += ChatItem.Assistant(id, finalText, streaming = false, status = abnormal, notice = notice)
            completed = finalText
        }
        // Any other bubble of this admission that was left streaming is final now.
        for (i in items.indices) {
            val it = items[i]
            if (it is ChatItem.Assistant && it.streaming) items[i] = it.copy(streaming = false)
            if (it is ChatItem.Tool && it.state == ToolState.RUNNING) items[i] = it.copy(state = ToolState.DONE)
        }
        if (abnormal == "interrupted") items += ChatItem.Notice("n:int:${ev.seq ?: items.size}", msg(MsgId.NOTICE_INTERRUPTED))
        val usage = ev.payload.obj("usage")?.let(::usageOf) ?: s.usage
        // The turn's own usage names the model that answered; it fills the chip when `info` never told us.
        val selection = if (s.selection.model == null && usage?.model != null) s.selection.copy(model = usage.model) else s.selection
        return s.copy(items = items, usage = usage, selection = selection,
            completedReply = completed?.takeIf { it.isNotBlank() && !s.noticeTurn && abnormal == null })
    }

    private fun onUsage(s: ChatState, ev: IncomingFrame.Event): ChatState =
        ev.payload.obj("usage")?.let { s.copy(usage = usageOf(it)) } ?: s

    private fun usageOf(u: kotlinx.serialization.json.JsonObject): UsageInfo? {
        val used = u.long("context_used") ?: return null
        val max = u.long("context_max") ?: return null
        return UsageInfo(used, max, u.str("model"))
    }

    /** Fold a `session.resume` snapshot in: open prompts and the running flag. History comes from the transcript. */
    fun applySnapshot(state: ChatState, snap: SessionSnapshot): ChatState {
        val active = snap.pending.singleOrNull { it.status == "started" && !it.steering }
        var s = state.copy(
            running = snap.running,
            // A rebuild can miss message.start. Prefer the owning admission, and retain known provenance over an idle
            // snapshot of the same turn so an automation completion cannot look like an ordinary answer-done alert.
            noticeTurn = state.humanStartGeneration != snap.executionGeneration &&
                (state.executionGeneration == snap.executionGeneration && state.noticeTurn ||
                    snap.running && active?.let(ServerNotices::isPendingNotice) == true),
            executionGeneration = snap.executionGeneration,
            replayEpoch = snap.replayEpoch ?: state.replayEpoch,
            revision = snap.revision,
            selection = ModelSelection(
                snap.selection.model ?: state.selection.model,
                snap.selection.provider ?: state.selection.provider,
                snap.selection.effort ?: state.selection.effort,
            ),
        )
        // Anything we show as open but the server no longer lists was answered elsewhere.
        val live = snap.prompts.map { "p:${it.promptId}" }.toSet()
        s = s.copy(
            items = s.items.map {
                if (it is ChatItem.Prompt && it.state == PromptState.OPEN && it.id !in live) it.copy(state = PromptState.SETTLED) else it
            },
        )
        snap.prompts.forEach { s = upsertPrompt(s, it) }
        return s
    }

    /**
     * A command that starts a turn (`/plan`, a skill) is stored as the full prompt the model got; the live bubble shows
     * what the user typed, and so should the reloaded one. The two prompt shapes are the gateway's (fixtures 15, 18);
     * anything else is shown as it is.
     */
    fun shownUserText(text: String): String {
        SKILL_PROMPT.find(text)?.let { return "/" + it.groupValues[1] }
        MODE_PROMPT.find(text)?.let { return "/" + it.groupValues[1] }
        return text
    }

    /** True for a user row the server produced itself (a background process, a delegation, a Kanban wake) rather than a person. */
    fun isServerNotice(row: TranscriptRow): Boolean = ServerNotices.isRow(row)

    /**
     * How a notice reads in one line (plus its command): the gateway writes a header line ("[IMPORTANT: Background process
     * proc_x completed normally (exit code 0).", "[kanban] Task t_1 completed.") and the details below it.
     */
    fun noticeText(text: String): String {
        val lines = text.trim().lineSequence().iterator()
        val head = lines.next().trim().removePrefix("[").removeSuffix("]").trim()
            .removePrefix("IMPORTANT: ").trim().removeSuffix("]").trim()
        val detail = (if (lines.hasNext()) lines.next().trim() else "").removeSuffix("]").trim()
        val shown = if (detail.isEmpty()) "" else "\n" + detail
        return (head.take(MAX_NOTICE) + shown.take(MAX_NOTICE * 2)).trim().ifBlank { text.trim().take(MAX_NOTICE) }
    }

    private const val MAX_NOTICE = 160

    private val SKILL_PROMPT = Regex("""^\[IMPORTANT: The user has invoked the "([^"]+)" skill""")
    private val MODE_PROMPT = Regex("""^\[/([A-Za-z0-9_-]+) — """)

    /** History rows (oldest first) as chat items, used when a session is opened. */
    fun fromTranscript(rows: List<TranscriptRow>, startsInNotice: Boolean = false): List<ChatItem> {
        val out = mutableListOf<ChatItem>()
        var noticeTurn = startsInNotice
        rows.forEachIndexed { i, r ->
            val key = r.rowId?.toString() ?: "i$i"
            when (r.role) {
                "user" -> {
                    val notice = isServerNotice(r)
                    ServerNotices.turnOf(r)?.let { noticeTurn = it }
                    if (r.text.isNotBlank() && r.displayKind != "hidden") {
                        if (notice) out += ChatItem.Notice("h:n:$key", verbatim(noticeText(r.text)))
                        else out += ChatItem.User("h:u:$key", shownUserText(r.text), submissionId = r.submissionId)
                    }
                }
                "assistant" -> if (r.text.isNotBlank()) {
                    val failed = r.displayKind == "failed_turn"
                    out += ChatItem.Assistant("h:a:$key", r.text, streaming = false,
                        status = if (failed) "error" else null, notice = noticeTurn && !failed)
                }
                "tool" -> out += ChatItem.Tool(
                    id = "h:t:${r.toolCallId ?: key}",
                    name = r.name ?: "Werkzeug",
                    context = r.context,
                    state = ToolState.DONE,
                )
            }
        }
        return out
    }
}

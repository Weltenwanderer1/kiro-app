package app.kiro.push

import app.kiro.protocol.ChatItem
import app.kiro.protocol.ChatScreenState
import app.kiro.protocol.PromptState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** What the tracker needs to know about one contact's open chat. [lastReply] only has to be right once [running] is false. */
data class TurnSnapshot(
    val profile: String,
    val running: Boolean,
    val openPrompts: Set<String> = emptySet(),
    val lastReply: String? = null,
    /** The conversation the turn belongs to: a reply from the notification (Android Auto) goes back into this very session. */
    val sessionId: String? = null,
    /** A producer turn can require a real decision, but it never announces a finished answer. */
    val noticeTurn: Boolean = false,
)

/** Use the terminal reply of this turn, never the latest historical assistant bubble. */
internal fun ChatScreenState.toTurnSnapshot(profile: String): TurnSnapshot = TurnSnapshot(
    profile = profile,
    running = chat.running,
    openPrompts = chat.items.filterIsInstance<ChatItem.Prompt>().filter { it.state == PromptState.OPEN }.map { it.id }.toSet(),
    lastReply = chat.completedReply.takeUnless { chat.running },
    sessionId = sessionId,
    noticeTurn = chat.noticeTurn,
)

/** What [TurnTracker.onDone] hands over: the session, the notification-sized first line, and the whole reply (null if there was none). */
data class TurnDone(val sessionId: String?, val firstLine: String?, val text: String?)

/**
 * "Kiro ist fertig" / "braucht dich". A turn that is running when the app goes to the background is *armed*;
 * while anything is armed the app keeps its gateway connection ([holding], at most [maxHoldMs]). When an armed
 * turn ends there is exactly one [onDone]; a new question or approval while armed gives one [onNeedsYou] per
 * prompt. Coming back to the foreground disarms everything silently (the user sees it live).
 *
 * [watch] arms a turn that starts while the app is already in the background (the reply typed or spoken into a notification,
 * Android Auto): it is announced like the others, once it has started and ended.
 *
 * Plain logic, no Android: the container feeds it chat states and the foreground flag.
 */
class TurnTracker(
    private val onDone: (profile: String, done: TurnDone) -> Unit,
    private val onNeedsYou: (profile: String) -> Unit,
    private val clock: () -> Long = System::currentTimeMillis,
    val maxHoldMs: Long = 30 * 60_000L,
    /** Off while push is switched off: without the service there is no process to hold. */
    private val armingEnabled: () -> Boolean = { true },
) {
    private val _holding = MutableStateFlow(false)
    val holding: StateFlow<Boolean> = _holding.asStateFlow()

    private var foreground = true
    private var latest: Map<String, TurnSnapshot> = emptyMap()
    private val armed = mutableSetOf<String>()
    private val announcedPrompts = mutableSetOf<String>()
    private var armedAt = 0L

    /** Watched without a running turn yet: the turn only counts as ended after it was seen running (or its reply changed). Value: the reply before. */
    private val awaitingStart = mutableMapOf<String, String?>()

    @Synchronized
    fun setForeground(value: Boolean) {
        if (foreground == value) return
        foreground = value
        if (value) {
            disarm()
            return
        }
        if (!armingEnabled()) return
        // Going to the background: every turn that is running right now is watched.
        latest.values.filter { it.running }.forEach {
            armed += it.profile
            announcedPrompts += it.openPrompts.map { id -> "${it.profile}:$id" } // already on screen when the user left
        }
        if (armed.isNotEmpty()) {
            armedAt = clock()
            _holding.value = true
        }
    }

    /**
     * [profile] has just been sent a message while the app is in the background: watch its turn although it was not running
     * when the app left. Does nothing in the foreground (the user sees the answer live) or with push switched off.
     */
    fun watch(profile: String) {
        synchronized(this) {
            if (foreground || !armingEnabled()) return
            armed += profile
            awaitingStart[profile] = latest[profile]?.lastReply
            armedAt = clock()
            _holding.value = true
        }
    }

    /** The message of [watch] could not be sent after all: nothing is going to come. A turn that already runs is left alone. */
    fun unwatch(profile: String) {
        synchronized(this) {
            if (!awaitingStart.containsKey(profile)) return
            awaitingStart.remove(profile)
            armed -= profile
            if (armed.isEmpty()) _holding.value = false
        }
    }

    fun update(snapshots: List<TurnSnapshot>) {
        val calls = mutableListOf<() -> Unit>()
        synchronized(this) {
            latest = snapshots.associateBy { it.profile }
            if (foreground || armed.isEmpty()) return
            if (clock() - armedAt > maxHoldMs) {
                disarm()
                return
            }
            for (profile in armed.toList()) {
                val s = latest[profile]
                if (s == null) { // chat closed / session gone: nothing to announce
                    armed -= profile
                    awaitingStart -= profile
                    continue
                }
                if (profile in awaitingStart) {
                    // A reply was just sent: the old, idle state is not "done". Started once it runs, or once a different reply is there.
                    val before = awaitingStart[profile]
                    if (!s.noticeTurn && (s.running || (s.lastReply != null && s.lastReply != before))) awaitingStart.remove(profile)
                    else if (!s.running) continue
                }
                if (s.running) {
                    for (id in s.openPrompts) {
                        if (announcedPrompts.add("$profile:$id")) calls += { onNeedsYou(profile) }
                    }
                } else {
                    armed -= profile
                    if (!s.noticeTurn) {
                        val done = TurnDone(s.sessionId, firstLine(s.lastReply), s.lastReply)
                        calls += { onDone(profile, done) }
                    }
                }
            }
            if (armed.isEmpty()) _holding.value = false
        }
        calls.forEach { runCatching { it() } }
    }

    /** The hold ran out (timer in the container): stop watching, announce nothing. */
    @Synchronized
    fun expire() {
        if (!foreground) disarm()
    }

    private fun disarm() {
        armed.clear()
        awaitingStart.clear()
        announcedPrompts.clear()
        _holding.value = false
    }

    companion object {
        private const val MAX_LINE = 140

        /** First non-blank line of a reply without the Markdown marks in front, cut to a notification-sized line. */
        fun firstLine(text: String?): String? {
            val raw = text?.lineSequence()?.map { it.trim() }?.firstOrNull { it.isNotEmpty() && !it.startsWith("```") } ?: return null
            val clean = raw.trimStart('#', '>', '-', '*', '+', ' ').replace("**", "").replace("__", "").replace("`", "").trim()
            if (clean.isEmpty()) return null
            return if (clean.length <= MAX_LINE) clean else clean.take(MAX_LINE - 1).trimEnd() + "…"
        }
    }
}

package app.kiro.push

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** What the tracker needs to know about one contact's open chat. [lastReply] only has to be right once [running] is false. */
data class TurnSnapshot(
    val profile: String,
    val running: Boolean,
    val openPrompts: Set<String> = emptySet(),
    val lastReply: String? = null,
)

/**
 * "Kiro ist fertig" / "braucht dich". A turn that is running when the app goes to the background is *armed*;
 * while anything is armed the app keeps its gateway connection ([holding], at most [maxHoldMs]). When an armed
 * turn ends there is exactly one [onDone]; a new question or approval while armed gives one [onNeedsYou] per
 * prompt. Coming back to the foreground disarms everything silently (the user sees it live).
 *
 * Plain logic, no Android: the container feeds it chat states and the foreground flag.
 */
class TurnTracker(
    private val onDone: (profile: String, firstLine: String?) -> Unit,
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
                    continue
                }
                if (s.running) {
                    for (id in s.openPrompts) {
                        if (announcedPrompts.add("$profile:$id")) calls += { onNeedsYou(profile) }
                    }
                } else {
                    armed -= profile
                    val line = firstLine(s.lastReply)
                    calls += { onDone(profile, line) }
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

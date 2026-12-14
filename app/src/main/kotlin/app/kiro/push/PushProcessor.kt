package app.kiro.push

/**
 * What happens to one message from the stream: dropped if its id was handled before, otherwise stored in the
 * inbox, announced, and only then marked as handled (a crash in between repeats the message rather than losing it;
 * the inbox refuses the second copy by id).
 *
 * Messages of the action topic (`kiro-act`) never reach the inbox as text: they go to [actions] (validation, decision,
 * execution) and are marked as handled whatever came of them, so a broken action does not come back on every reconnect.
 * Messages of any other topic are reports, even if their text looks like an action.
 */
class PushProcessor(
    private val state: PushState,
    private val inbox: Inbox,
    private val notifier: PushNotifier,
    private val clock: () -> Long = System::currentTimeMillis,
    private val actions: (NtfyMessage) -> Unit = {},
    /** The topic that carries phone actions (settings, 0.10); empty = none. */
    private val actionTopic: () -> String = { NtfyEndpoint.ACTION_TOPIC },
    /** 0.11: the server whose stream this is; the notification of a message carries it, so a tap opens that server. */
    private val server: String = "",
) {
    fun handle(m: NtfyMessage) {
        if (state.hasSeen(m.id)) return
        val at = actionTopic()
        if (at.isNotEmpty() && m.topic == at) {
            try {
                actions(m)
            } catch (e: Throwable) {
                // Nothing of the action is logged; the stream goes on.
            }
            state.markSeen(m, clock())
            return
        }
        if (inbox.add(m)) {
            notifier.message(InboxItem(m.id, m.time, m.title ?: "Kiro", m.message, m.priority, tags = m.tags, server = server))
        }
        state.markSeen(m, clock())
    }
}

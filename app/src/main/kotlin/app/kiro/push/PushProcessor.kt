package app.kiro.push

/**
 * What happens to one message from the stream: dropped if its id was handled before, otherwise stored in the
 * inbox, announced, and only then marked as handled (a crash in between repeats the message rather than losing it;
 * the inbox refuses the second copy by id).
 */
class PushProcessor(
    private val state: PushState,
    private val inbox: Inbox,
    private val notifier: PushNotifier,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    fun handle(m: NtfyMessage) {
        if (state.hasSeen(m.id)) return
        if (inbox.add(m)) {
            notifier.message(InboxItem(m.id, m.time, m.title ?: "Kiro", m.message, m.priority))
        }
        state.markSeen(m, clock())
    }
}

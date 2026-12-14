package app.kiro.actions

import app.kiro.R
import app.kiro.i18n.Lang
import app.kiro.push.Inbox
import app.kiro.push.InboxItem
import app.kiro.push.NtfyMessage
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** The notification side of an action that waits for a tap; tests record calls instead of posting. */
interface ActionNotifier {
    /**
     * Posts "Kiro hat eine Aktion": [text] says what would happen, [raw] is the original message (the buttons carry it, so
     * a tap works after the process was killed). [confirm]: Ausführen + Ablehnen; otherwise only Ausführen.
     * [expiresSec]: the notification disappears by itself then.
     */
    fun ask(inboxId: String, raw: String, text: String, confirm: Boolean, expiresSec: Long)

    fun cancel(inboxId: String)
}

/** A line for the little snackbar of the open app. [openDndSettings]: offer the button to the "Nicht stören" access page. */
data class ActionNotice(val text: String, val ok: Boolean, val openDndSettings: Boolean = false)

/** A question that waits in the open app (dialog). */
data class PendingAsk(val inboxId: String, val raw: String, val action: PhoneAction)

/**
 * Everything that happens to an action between "message arrived" and "inbox says what became of it": validate (version,
 * parameters, age, duplicates), decide with [ActionPolicy], then run, ask, hand to a notification, or only note it in the
 * inbox. Called from the stream's IO thread ([handle]) and from taps ([approve], [decline]); never throws, never
 * logs contents.
 */
class ActionEngine(
    private val enabled: () -> Boolean,
    private val direct: () -> Boolean,
    private val ledger: ActionLedger,
    private val inbox: Inbox,
    private val notifier: ActionNotifier,
    private val phone: PhoneControl,
    /** The app is on screen and not behind its own lock. */
    private val visible: () -> Boolean,
    private val clock: () -> Long = System::currentTimeMillis,
    /**
     * The phone is locked (lock screen up) or the app's own lock would ask. Whatever waits for a yes - the dialog or a notification button - is not run
     * then, whoever got the phone to listen (0.6: a conversation by "Hey Kiro" on a locked phone). It stays pending.
     */
    private val locked: () -> Boolean = { false },
    /**
     * 0.11: an action from a server whose phone actions are off is dropped without a trace in the inbox or a notification ([onDropped]
     * is told, so the app can log it locally). False keeps the 0.10 behaviour (an entry "ignoriert").
     */
    private val dropWhenDisabled: Boolean = false,
    private val onDropped: () -> Unit = {},
) {
    private val _notices = MutableSharedFlow<ActionNotice>(extraBufferCapacity = 16, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val notices: SharedFlow<ActionNotice> = _notices.asSharedFlow()

    private val _asks = MutableStateFlow<List<PendingAsk>>(emptyList())

    /** Questions for the dialog of the open app, oldest first. */
    val asks: StateFlow<List<PendingAsk>> = _asks.asStateFlow()

    private fun nowSec() = clock() / 1000

    private fun expired(expires: Long) = nowSec() > expires + EXPIRY_TOLERANCE_SEC

    /** One message of the `kiro-act` topic. */
    fun handle(m: NtfyMessage) {
        try {
            if (dropWhenDisabled && !enabled()) {
                onDropped()
                return
            }
            sweepExpired()
            when (val p = ActionParser.parse(m.message)) {
                is ParsedAction.Invalid -> note(m, Lang.s(R.string.act_inbox_title_plain), Lang.s(R.string.act_inbox_discarded, p.reason), ActionStatus.Invalid, 0)
                is ParsedAction.Valid -> valid(m, p.envelope)
            }
        } catch (e: Exception) {
            // One bad message must not end the stream (and nothing of it goes into a log).
        }
    }

    private fun valid(m: NtfyMessage, env: ActionEnvelope) {
        val a = env.action
        if (!ledger.receive(env.id)) return // the same action twice: the first one counts
        if (expired(env.expires)) {
            note(m, title(a), Lang.s(R.string.act_inbox_too_late, ActionText.summary(a)), ActionStatus.Expired, env.expires)
            return
        }
        when (ActionPolicy.decide(a, visible = visible(), enabled = enabled(), direct = direct())) {
            ActionDecision.Ignore -> note(m, title(a), Lang.s(R.string.act_inbox_disabled, ActionText.summary(a)), ActionStatus.Ignored, env.expires)
            ActionDecision.RunNow -> {
                note(m, title(a), ActionText.summary(a), ActionStatus.Pending, env.expires)
                finish(m.id, env, phone)
            }
            ActionDecision.AskInApp -> {
                note(m, title(a), ActionText.summary(a), ActionStatus.Pending, env.expires)
                _asks.update { it + PendingAsk(m.id, m.message, a) }
            }
            ActionDecision.NotifyRun, ActionDecision.NotifyAsk -> {
                note(m, title(a), ActionText.summary(a), ActionStatus.Pending, env.expires)
                notifier.ask(m.id, m.message, ActionText.ask(a), confirm = a.needsConfirmation || !direct(), expiresSec = env.expires + EXPIRY_TOLERANCE_SEC)
            }
        }
    }

    /** The dialog's "Ausführen". Returns what happened, or null if there is nothing (anymore) to run. */
    fun approve(inboxId: String): ActionOutcome? {
        if (!allowed(inboxId)) return null
        if (blockedWhileLocked()) return null
        val ask = _asks.value.firstOrNull { it.inboxId == inboxId } ?: return null
        _asks.update { list -> list.filterNot { it.inboxId == inboxId } }
        return approve(inboxId, ask.raw, phone)
    }

    /** "Ausführen" of a notification (or any other holder of the original message) on [on]: re-checked in full, runs at most once. */
    fun approve(inboxId: String, raw: String, on: PhoneControl = phone): ActionOutcome? = try {
        if (!allowed(inboxId)) null else if (blockedWhileLocked()) null else when (val p = ActionParser.parse(raw)) {
            is ParsedAction.Invalid -> { update(inboxId, ActionStatus.Invalid, Lang.s(R.string.act_inbox_discarded, p.reason)); null }
            is ParsedAction.Valid -> finish(inboxId, p.envelope, on)
        }
    } catch (e: Exception) {
        null
    }

    /**
     * 0.11: a yes only counts while the server's phone actions are on. A notification or dialog that was posted before the owner switched
     * them off (or removed the server) runs nothing; what is left of it goes away.
     */
    private fun allowed(inboxId: String): Boolean {
        if (enabled()) return true
        _asks.update { list -> list.filterNot { it.inboxId == inboxId } }
        notifier.cancel(inboxId)
        return false
    }

    /** The phone actions of this server went off: the questions that wait in the dialog are withdrawn. */
    fun dropAsks() {
        _asks.value = emptyList()
    }

    /** Phone locked or the app's lock would ask: a yes does nothing now. For callers that have no screen to show the notice on. */
    fun isBlocked(): Boolean = locked()

    private fun blockedWhileLocked(): Boolean {
        if (!locked()) return false
        _notices.tryEmit(ActionNotice(Lang.s(R.string.act_notice_locked), ok = false))
        return true
    }

    /** "Ablehnen" (dialog or notification). */
    fun decline(inboxId: String, raw: String? = null) {
        try {
            val ask = _asks.value.firstOrNull { it.inboxId == inboxId }
            _asks.update { list -> list.filterNot { it.inboxId == inboxId } }
            val text = raw ?: ask?.raw
            val env = (text?.let { ActionParser.parse(it) } as? ParsedAction.Valid)?.envelope
            if (env != null && !ledger.settle(env.id)) {
                notifier.cancel(inboxId)
                return // already run or declined
            }
            update(inboxId, ActionStatus.Declined, env?.action?.let { Lang.s(R.string.act_inbox_declined, ActionText.summary(it)) })
            notifier.cancel(inboxId)
        } catch (e: Exception) {
            // nothing
        }
    }

    /** The dialog went away with the app (home button): what still waits becomes a notification. */
    fun onBackgrounded() {
        val waiting = _asks.value
        if (waiting.isEmpty()) return
        _asks.value = emptyList()
        for (w in waiting) {
            val env = (ActionParser.parse(w.raw) as? ParsedAction.Valid)?.envelope ?: continue
            if (expired(env.expires)) continue
            notifier.ask(w.inboxId, w.raw, ActionText.ask(w.action), confirm = true, expiresSec = env.expires + EXPIRY_TOLERANCE_SEC)
        }
    }

    /** Entries that waited past their time are "abgelaufen" (the notification vanished by itself). */
    fun sweepExpired() {
        val now = nowSec()
        for (i in inbox.items.value) {
            if (i.status == ActionStatus.Pending.code && i.expires > 0 && now > i.expires + EXPIRY_TOLERANCE_SEC) {
                _asks.update { list -> list.filterNot { it.inboxId == i.id } }
                inbox.update(i.id) { it.copy(status = ActionStatus.Expired.code, read = true) }
            }
        }
    }

    /** Sign-out: nothing of the old account stays. */
    fun clear() {
        _asks.value = emptyList()
        ledger.clear()
    }

    // ---- inside ----

    private fun title(a: PhoneAction) = Lang.s(R.string.act_inbox_title, ActionText.title(a))

    private fun note(m: NtfyMessage, title: String, text: String, status: ActionStatus, expires: Long) {
        val time = if (m.time > 0) m.time else nowSec()
        inbox.put(InboxItem(m.id, time, title, text, priority = 3, read = status != ActionStatus.Pending && status != ActionStatus.Failed, status = status.code, expires = expires))
    }

    private fun update(inboxId: String, status: ActionStatus, text: String?) {
        inbox.update(inboxId) { it.copy(status = status.code, message = text ?: it.message, read = status != ActionStatus.Failed) }
    }

    /** Runs [env] once: not twice (ledger), not too late. Fills in the inbox entry, tells the open app. */
    private fun finish(inboxId: String, env: ActionEnvelope, on: PhoneControl): ActionOutcome? {
        val a = env.action
        if (expired(env.expires)) {
            update(inboxId, ActionStatus.Expired, Lang.s(R.string.act_inbox_expired, ActionText.summary(a)))
            notifier.cancel(inboxId)
            _notices.tryEmit(ActionNotice(Lang.s(R.string.act_notice_expired), ok = false))
            return null
        }
        if (!ledger.settle(env.id)) {
            notifier.cancel(inboxId)
            return null
        }
        val outcome = ActionExecutor(on).execute(a)
        notifier.cancel(inboxId)
        when (outcome) {
            is ActionOutcome.Done -> {
                update(inboxId, ActionStatus.Done, outcome.text)
                _notices.tryEmit(ActionNotice(outcome.text, ok = true))
            }
            is ActionOutcome.Failed -> {
                update(inboxId, ActionStatus.Failed, "${ActionText.summary(a)} – ${outcome.text}")
                _notices.tryEmit(ActionNotice(outcome.text, ok = false))
            }
            ActionOutcome.NeedsDndAccess -> {
                update(inboxId, ActionStatus.Failed, Lang.s(R.string.act_inbox_dnd_missing, ActionText.summary(a)))
                _notices.tryEmit(ActionNotice(Lang.s(R.string.act_notice_dnd_access), ok = false, openDndSettings = true))
            }
        }
        return outcome
    }

    companion object {
        /** Clock difference between the server and the phone that is forgiven (2 min). */
        const val EXPIRY_TOLERANCE_SEC = 120L
    }
}

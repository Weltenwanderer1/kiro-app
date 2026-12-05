package app.kiro.lock

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * When the app asks for the fingerprint/PIN again: at cold start, and when it was in the background longer
 * than [graceMs]. Pure logic (the system prompt lives in [BiometricGate]).
 */
class AppLock(
    private val enabled: () -> Boolean,
    private val graceMs: Long = 30_000,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val _locked = MutableStateFlow(enabled())
    val locked: StateFlow<Boolean> = _locked.asStateFlow()
    private var backgroundedAt: Long? = null

    fun onBackgrounded() {
        backgroundedAt = clock()
    }

    fun onForegrounded() {
        val since = backgroundedAt
        backgroundedAt = null
        if (!enabled()) {
            _locked.value = false
        } else if (since != null && clock() - since >= graceMs) {
            _locked.value = true
        }
    }

    /**
     * True when the fingerprint would be asked right now. [locked] is refreshed only when the app comes to the front, so in
     * the background it is stale: there the time since leaving counts too (>= [graceMs], same rule as [onForegrounded]).
     * Whatever acts without the user looking at the app (\"Hey Kiro\", a notification button) treats this like a locked phone.
     */
    fun needsUnlock(): Boolean {
        if (!enabled()) return false
        if (_locked.value) return true
        val since = backgroundedAt ?: return false
        return clock() - since >= graceMs
    }

    fun unlock() {
        _locked.value = false
    }

    /** The user switched the setting in the app. */
    fun settingChanged() {
        if (!enabled()) _locked.value = false
    }
}

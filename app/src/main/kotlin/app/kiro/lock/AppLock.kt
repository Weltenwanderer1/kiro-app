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

    fun unlock() {
        _locked.value = false
    }

    /** The user switched the setting in the app. */
    fun settingChanged() {
        if (!enabled()) _locked.value = false
    }
}

package app.kiro.protocol

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** Where a requested server restart stands. */
sealed interface RestartState {
    data object Idle : RestartState

    /** The request is on its way to the server. */
    data object Requesting : RestartState

    /** The server accepted; the connection drops and comes back by itself. The banner says "Server startet neu …". */
    data object Restarting : RestartState

    /** The server refused or never came back: [text] is short German, shown once. */
    data class Failed(val text: String) : RestartState
}

/** How the app asks the server to restart. Throws when the server does not offer it. */
fun interface ServerRestarter {
    suspend fun restart()
}

/**
 * `/restart`: asks once, then waits for the connection to drop and come back (a new link number). While that is going
 * on the connection banner reads "Server startet neu …" instead of "Keine Verbindung …", so the expected drop is not
 * an error. The chat controllers resume their sessions on the new link by themselves.
 */
class RestartTracker(
    private val scope: CoroutineScope,
    private val connection: StateFlow<ConnectionState>,
    private val restarter: ServerRestarter,
    private val timeoutMs: Long = 120_000,
) {
    private val _state = MutableStateFlow<RestartState>(RestartState.Idle)
    val state: StateFlow<RestartState> = _state.asStateFlow()
    private var job: Job? = null

    fun start() {
        if (job?.isActive == true) return
        job = scope.launch {
            val before = (connection.value as? ConnectionState.Connected)?.link ?: -1
            _state.value = RestartState.Requesting
            try {
                restarter.restart()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.value = RestartState.Failed(e.message?.takeIf { it.isNotBlank() } ?: "Neustart nicht möglich")
                return@launch
            }
            _state.value = RestartState.Restarting
            // Back = connected on a link we have not seen. (Still connected on the old link: the server has not gone down yet.)
            val back = withTimeoutOrNull(timeoutMs) {
                connection.first { c -> c is ConnectionState.Connected && c.link != before }
            }
            _state.value = if (back != null) RestartState.Idle else RestartState.Failed("Der Server hat sich nach dem Neustart nicht gemeldet")
        }
    }

    /** The failure text was shown. */
    fun dismiss() {
        if (_state.value is RestartState.Failed) _state.value = RestartState.Idle
    }

    fun close() { job?.cancel() }
}

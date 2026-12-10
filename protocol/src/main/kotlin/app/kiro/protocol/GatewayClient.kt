package app.kiro.protocol

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/** What the connection banner shows. */
sealed interface ConnectionState {
    data object Idle : ConnectionState
    data class Connecting(val attempt: Int) : ConnectionState
    data class Connected(val link: Int) : ConnectionState

    /** Connection failed; the next attempt starts after [retryInMs]. */
    data class Waiting(val attempt: Int, val retryInMs: Long, val reason: UiText, val vpnRequired: Boolean = false) : ConnectionState

    /** The session expired or was rejected: only a new sign-in helps. The supervisor stops. */
    data class AuthRequired(val reason: UiText) : ConnectionState
}

/** Retry delays: quick first retries, then a calm ceiling so a dead server does not drain the battery. */
class BackoffPolicy(private val stepsMs: List<Long> = listOf(1_000, 2_000, 4_000, 8_000, 15_000, 30_000)) {
    fun delayFor(attempt: Int): Long = stepsMs[(attempt - 1).coerceIn(0, stepsMs.lastIndex)]
}

/**
 * Keeps one [GatewayLink] alive: connect, hold, and reconnect after any loss with backoff. [nudge] (network
 * came back, app returned to the foreground) skips the wait. [link] increments on each successful connect so
 * session holders know they must resume.
 *
 * Contract (tested with a fake link): a socket loss never ends the supervisor; only [AuthException] does.
 */
class GatewayClient(
    private val factory: LinkFactory,
    private val scope: CoroutineScope,
    private val backoff: BackoffPolicy = BackoffPolicy(),
    private val stableAfterMs: Long = 10_000,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val _state = MutableStateFlow<ConnectionState>(ConnectionState.Idle)
    val state: StateFlow<ConnectionState> = _state.asStateFlow()

    private val _events = MutableSharedFlow<IncomingFrame.Event>(extraBufferCapacity = 4096)
    val events: SharedFlow<IncomingFrame.Event> = _events.asSharedFlow()

    @Volatile private var current: GatewayLink? = null
    private var job: Job? = null
    private val nudges = Channel<Unit>(Channel.CONFLATED)
    private var linkCount = 0

    fun start() {
        if (job?.isActive == true) return
        job = scope.launch { supervise() }
    }

    fun stop() {
        job?.cancel()
        job = null
        current?.close()
        current = null
        _state.value = ConnectionState.Idle
    }

    /** Retry now instead of waiting out the backoff (network change, app foregrounded). */
    fun nudge() {
        if (state.value !is ConnectionState.Connected) nudges.trySend(Unit)
    }

    /** Drops the socket so the supervisor reconnects (used when the app suspects a half-dead connection). */
    fun reconnect() {
        current?.close()
    }

    suspend fun awaitConnected(timeoutMs: Long): Boolean =
        withTimeoutOrNull(timeoutMs) { state.first { it is ConnectionState.Connected } } != null

    /** Calls a method on the live socket; fails fast with [NotConnectedException] instead of queueing. */
    suspend fun call(method: String, params: JsonObject, timeoutMs: Long = 30_000): JsonElement {
        val link = current ?: throw NotConnectedException()
        return link.call(method, params, timeoutMs)
    }

    private suspend fun supervise() {
        var attempt = 0
        while (scope.isActive) {
            attempt++
            _state.value = ConnectionState.Connecting(attempt)
            val outcome: Throwable? = try {
                val link = factory.open()
                current = link
                linkCount++
                _state.value = ConnectionState.Connected(linkCount)
                val connectedAt = clock()
                for (e in link.events) {
                    if (!_events.tryEmit(e)) link.close() // a consumer fell hopelessly behind: resync via reconnect
                }
                if (clock() - connectedAt >= stableAfterMs) attempt = 0
                link.closed.await() ?: ConnectionLostException(msg(MsgId.CONNECTION_ENDED))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                e
            } finally {
                current = null
            }
            if (outcome is AuthException) {
                _state.value = ConnectionState.AuthRequired(outcome.text)
                return
            }
            val wait = backoff.delayFor(maxOf(attempt, 1))
            _state.value = ConnectionState.Waiting(attempt, wait, outcome?.uiText(msg(MsgId.CONNECTION_LOST)) ?: msg(MsgId.CONNECTION_LOST), outcome?.isVpnRequired() == true)
            // Sleep out the backoff, but wake early on a nudge. Nudges that arrived meanwhile do not count.
            if (withTimeoutOrNull(wait) { nudges.receive() } != null) attempt = 0 // user-driven retry restarts the ladder
        }
    }
}

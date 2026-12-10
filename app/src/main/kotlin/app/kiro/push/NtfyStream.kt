package app.kiro.push

import app.kiro.i18n.text
import app.kiro.i18n.Lang
import app.kiro.R
import androidx.annotation.StringRes
import app.kiro.protocol.uiText
import app.kiro.protocol.isVpnRequired
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request

/** What the settings line and the permanent notification say about the stream. */
sealed interface PushStatus {
    /** Push is switched off (or the service is not running). */
    data object Off : PushStatus
    data object Connecting : PushStatus
    data object Connected : PushStatus

    /** No network / no Tailscale: quiet waiting, the next try starts in [retryInMs]. [reason] is worded when it is read (chosen language). */
    data class Waiting(val why: WaitReason, val retryInMs: Long) : PushStatus {
        val reason: String get() = Lang.s(why.text)
    }

    /** The server answered but refused (HTTP [code]); still retrying on the ladder. */
    data class Failed(val code: Int, val retryInMs: Long) : PushStatus
}

/** Why the stream waits; the words come from resources. */
enum class WaitReason(@StringRes val text: Int) {
    NO_NETWORK(R.string.push_wait_network),
    VPN_OFF(R.string.push_wait_vpn),
    BAD_URL(R.string.push_wait_bad_url),
}

/**
 * Holds one `GET /kiro/json?since=...` stream open, forever: reads line by line, hands messages to [onMessage],
 * and after any loss reconnects with the ladder 2 -> 5 -> 10 -> 30 -> 60 s (back to the start once a connection
 * lasted [stableAfterMs]). [nudge] (network is back) skips the wait; [reconnect] (network switched) also drops the
 * socket. All blocking I/O runs on [Dispatchers.IO]; nothing thrown by the network, the parser or [onMessage] leaves this class.
 */
class NtfyStream(
    private val client: OkHttpClient,
    private val urlFor: (cursor: String?) -> HttpUrl?,
    private val state: PushState,
    private val scope: CoroutineScope,
    private val onMessage: (NtfyMessage) -> Unit,
    private val backoff: PushBackoff = PushBackoff(),
    private val stableAfterMs: Long = 30_000,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val _status = MutableStateFlow<PushStatus>(PushStatus.Off)
    val status: StateFlow<PushStatus> = _status.asStateFlow()

    private var job: Job? = null
    private val nudges = Channel<Unit>(Channel.CONFLATED)
    @Volatile private var current: Call? = null

    @Synchronized
    fun start() {
        if (job?.isActive == true) return
        job = scope.launch(Dispatchers.IO) { supervise() }
    }

    @Synchronized
    fun stop() {
        val old = job
        job = null // from here on a late write of the cancelled loop is dropped (see publish)
        old?.cancel()
        current?.cancel()
        _status.value = PushStatus.Off
    }

    /** Status writes of a loop that was stopped meanwhile are dropped, so "Off" stays "Off". */
    @Synchronized
    private fun publish(s: PushStatus) {
        if (job?.isActive == true) _status.value = s
    }

    /** Retry now instead of waiting out the ladder (the network came back). Does nothing while connected. */
    fun nudge() {
        if (_status.value !is PushStatus.Connected) nudges.trySend(Unit)
    }

    /** The network switched: the old socket is dead even if it does not know yet. Drop it and reconnect at once. */
    fun reconnect() {
        nudges.trySend(Unit)
        current?.cancel()
    }

    private sealed interface Outcome {
        /** The stream ended (cleanly or not) after being open for [openMs]; null = it never got to `open`. */
        data class Ended(val openMs: Long?, val reason: String, val vpn: Boolean) : Outcome
        data class Http(val code: Int) : Outcome
        data object BadUrl : Outcome
    }

    private suspend fun supervise() {
        var attempt = 0
        while (scope.isActive) {
            attempt++
            while (nudges.tryReceive().isSuccess) { /* stale nudges must not skip the wait below */ }
            publish(PushStatus.Connecting)
            val outcome = try {
                runOnce()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Outcome.Ended(null, e.uiText(app.kiro.protocol.msg(app.kiro.protocol.MsgId.CONNECTION_LOST)).text(), e.isVpnRequired())
            }
            if (outcome is Outcome.Ended && (outcome.openMs ?: 0) >= stableAfterMs) attempt = 1
            val wait = backoff.delayFor(attempt)
            publish(when (outcome) {
                is Outcome.Http -> PushStatus.Failed(outcome.code, wait)
                is Outcome.BadUrl -> PushStatus.Waiting(WaitReason.BAD_URL, wait)
                is Outcome.Ended -> PushStatus.Waiting(if (outcome.vpn) WaitReason.VPN_OFF else WaitReason.NO_NETWORK, wait)
            })
            withTimeoutOrNull(wait) { nudges.receive() }
        }
    }

    private suspend fun runOnce(): Outcome = coroutineScope {
        val url = urlFor(state.cursor()) ?: return@coroutineScope Outcome.BadUrl
        val call = client.newCall(Request.Builder().url(url).get().build())
        current = call
        val reader = async(Dispatchers.IO) { read(call) }
        try {
            reader.await()
        } catch (e: CancellationException) {
            call.cancel() // unblocks the read, so the scope can finish
            throw e
        } finally {
            if (current === call) current = null
        }
    }

    /** The blocking part. Returns an [Outcome] for everything that can go wrong on the wire. */
    private fun read(call: Call): Outcome {
        var openedAt: Long? = null
        try {
            call.execute().use { resp ->
                if (!resp.isSuccessful) return Outcome.Http(resp.code)
                val source = resp.body.source()
                while (true) {
                    val line = source.readUtf8Line() ?: break
                    when (val l = NtfyParser.parse(line)) {
                        is NtfyLine.Open -> {
                            if (openedAt == null) {
                                openedAt = clock()
                                publish(PushStatus.Connected)
                                state.noteConnected(l.time)
                            }
                        }
                        is NtfyLine.Message -> {
                            if (openedAt == null) { openedAt = clock(); publish(PushStatus.Connected) }
                            try {
                                onMessage(l.message)
                            } catch (e: Throwable) {
                                // One bad message must not end the stream.
                            }
                        }
                        NtfyLine.Keepalive, NtfyLine.Ignored -> Unit
                    }
                }
            }
            return Outcome.Ended(openedAt?.let { clock() - it }, "Verbindung beendet", vpn = false)
        } catch (e: Throwable) {
            return Outcome.Ended(openedAt?.let { clock() - it }, e.uiText(app.kiro.protocol.msg(app.kiro.protocol.MsgId.CONNECTION_LOST)).text(), e.isVpnRequired())
        }
    }
}

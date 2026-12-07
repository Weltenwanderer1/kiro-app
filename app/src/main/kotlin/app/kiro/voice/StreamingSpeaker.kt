package app.kiro.voice

import app.kiro.protocol.AuthException
import app.kiro.protocol.SpeakConnection
import app.kiro.protocol.SpeakConnector
import app.kiro.protocol.SpeakEvent
import app.kiro.protocol.VpnRequiredException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The speaker side: plays raw PCM. [write] blocks until the samples are queued, so it is called off the main thread. */
interface AudioOut {
    /** Invoked (any thread) when the system takes the audio away, e.g. a phone call. */
    var onLost: (() -> Unit)?

    fun start(sampleRate: Int, channels: Int)
    fun write(pcm: ByteArray)

    /** Returns when everything written has been played. */
    suspend fun drain()

    /** Silence and release at once; safe from any thread, idempotent. */
    fun stop()
}

/**
 * Reads replies aloud through the gateway's speak-stream: the text goes out as it is filtered, the server's
 * sentence-sized PCM frames come back and are played as they arrive. One [open] = one reply = one socket.
 * Callbacks to the owner arrive on [scope]'s (main) thread; nothing is ever thrown at the caller.
 */
class StreamingSpeaker(
    private val scope: CoroutineScope,
    private val connector: SpeakConnector,
    private val audio: () -> AudioOut,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) : Speaker {
    /** A connection opened ahead of the first sentence, and the timer that drops it if no reply is spoken. */
    private var warm: Deferred<SpeakConnection?>? = null
    private var warmExpiry: Job? = null

    override fun open(onEvent: (SpeakerEvent) -> Unit): SpeakerSession = Session(onEvent)

    override fun warmUp() {
        if (warm != null) return
        val d = scope.async { runCatching { connector.open() }.getOrNull() } // a failed warm-up is just a cold start later
        warm = d
        warmExpiry = scope.launch {
            delay(WARM_TTL_MS)
            if (warm !== d) return@launch // somebody took it in the meantime: it is theirs now
            warm = null
            d.await()?.let { runCatching { it.close() } }
        }
    }

    /** The warmed connection if there is one, else a fresh one. */
    private suspend fun connection(): SpeakConnection {
        val d = warm
        warm = null
        warmExpiry?.cancel()
        warmExpiry = null
        return d?.await() ?: connector.open()
    }

    companion object {
        /** A pre-opened socket nobody used (the turn ended without a spoken sentence) is closed after this. */
        const val WARM_TTL_MS = 20_000L
    }

    private inner class Session(private val onEvent: (SpeakerEvent) -> Unit) : SpeakerSession {
        private val commands = Channel<String?>(Channel.UNLIMITED) // text deltas; null = the reply is complete
        private var dead = false
        private var conn: SpeakConnection? = null
        private var out: AudioOut? = null

        private val job = scope.launch {
            try {
                run()
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                fail(describe(t))
            } finally {
                teardown()
            }
        }

        private fun emit(e: SpeakerEvent) {
            if (dead) return
            try { onEvent(e) } catch (t: Throwable) { /* the owner guards itself */ }
        }

        private fun fail(message: String) {
            if (dead) return
            emit(SpeakerEvent.Failed(message))
            dead = true
        }

        private fun teardown() {
            runCatching { conn?.close() }
            runCatching { out?.stop() }
        }

        private suspend fun run() = coroutineScope {
            val c = connection()
            conn = c
            if (dead) { c.close(); return@coroutineScope }
            val sender = launch {
                for (cmd in commands) {
                    val ok = if (cmd == null) c.done() else c.sendText(cmd)
                    if (!ok) break
                }
            }
            var started = false
            for (e in c.events) {
                when (e) {
                    is SpeakEvent.Start -> if (out == null) out = newOut(e.sampleRate, e.channels)
                    is SpeakEvent.Audio -> {
                        val o = out ?: newOut(24_000, 1).also { out = it }
                        if (!started) { started = true; emit(SpeakerEvent.Started) }
                        withContext(io) { o.write(e.pcm) }
                    }
                    SpeakEvent.End -> {
                        withContext(io) { out?.drain() }
                        emit(SpeakerEvent.Finished)
                        dead = true
                        break
                    }
                    SpeakEvent.Fallback -> { fail("Vorlesen ist gerade nicht möglich – der Text steht im Chat."); break }
                    is SpeakEvent.Failed -> { fail(describe(e.error)); break }
                }
            }
            sender.cancel()
        }

        private fun newOut(rate: Int, channels: Int): AudioOut {
            val o = audio()
            o.onLost = { scope.launch { fail("Die Wiedergabe wurde unterbrochen."); cancel() } }
            out = o // before start(): if start() throws, teardown() still releases track and audio focus
            o.start(rate, channels)
            return o
        }

        private fun describe(t: Throwable): String = when (t) {
            is AuthException -> "Anmeldung abgelaufen – Vorlesen nicht möglich."
            is VpnRequiredException -> "Tailscale ist aus – Vorlesen nicht möglich."
            else -> "Vorlesen ist gerade nicht möglich – der Text steht im Chat."
        }

        override fun feed(text: String) { if (!dead) commands.trySend(text) }

        override fun end() { if (!dead) commands.trySend(null) }

        override fun cancel() {
            dead = true
            commands.close()
            runCatching { conn?.stop() }
            runCatching { out?.stop() }
            job.cancel()
        }
    }
}

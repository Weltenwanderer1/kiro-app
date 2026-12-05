package app.kiro.voice

import app.kiro.protocol.AuthException
import app.kiro.protocol.SpeakConnection
import app.kiro.protocol.SpeakConnector
import app.kiro.protocol.SpeakEvent
import app.kiro.protocol.VpnRequiredException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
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
    override fun open(onEvent: (SpeakerEvent) -> Unit): SpeakerSession = Session(onEvent)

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
            val c = connector.open()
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

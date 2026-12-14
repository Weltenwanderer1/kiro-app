package app.kiro.push

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * 0.11: the push side of several servers. Every server that is signed in and has push switched on gets its own ntfy stream
 * ([PushController]), built from that server's own settings. A stream that would read exactly the same URL and topics as one that
 * runs already is not started a second time (two servers behind one ntfy): the first server in the list owns it.
 *
 * It looks like one [PushController] from outside ([start], [stop], [restart], [status]); the service and the settings do not need to know.
 */
class PushHub(
    private val scope: CoroutineScope,
    /** The servers in the order of the list. */
    private val ids: () -> List<String>,
    /** The server is signed in and push is on for it. */
    private val wanted: (String) -> Boolean,
    /** What the stream of this server would read (URL without cursor); null when nothing is configured. Equal keys share one stream. */
    private val streamKey: (String) -> String?,
    private val build: (String) -> PushController,
    private val activeId: () -> String,
) {
    private val controllers = LinkedHashMap<String, PushController>()
    private var running = false
    private var statusJob: Job? = null

    private val _status = MutableStateFlow<PushStatus>(PushStatus.Off)

    /** The status the settings line and the permanent notification show: the active server's stream, else the first one running. */
    val status: StateFlow<PushStatus> = _status.asStateFlow()

    @Synchronized
    fun start() {
        running = true
        sync()
    }

    @Synchronized
    fun stop() {
        running = false
        controllers.values.forEach { it.stop() }
        controllers.clear()
        watch()
    }

    /** Settings changed (a topic, an address, a switch): streams that run reconnect with the new values, the set of streams is looked at again. */
    @Synchronized
    fun restart() {
        if (!running) return
        controllers.values.forEach { it.restart() }
        sync()
    }

    /** Another server became the active one: the status shown is that server's stream's. */
    @Synchronized
    fun activeChanged() = watch()

    /** A server's stream is stopped for good (the server was removed or signed out). */
    @Synchronized
    fun drop(id: String) {
        controllers.remove(id)?.stop()
        if (running) sync() else watch()
    }

    /** The ids of the servers that have a running stream of their own. */
    @Synchronized
    fun running(): List<String> = controllers.keys.toList()

    @Synchronized
    fun controller(id: String): PushController? = controllers[id]

    private fun sync() {
        val seen = HashSet<String>()
        val want = LinkedHashSet<String>()
        for (id in ids()) {
            if (!wanted(id)) continue
            val key = streamKey(id) ?: continue
            if (seen.add(key)) want += id
        }
        for (id in controllers.keys.toList()) if (id !in want) controllers.remove(id)?.stop()
        for (id in want) {
            if (id in controllers) continue
            val c = build(id)
            controllers[id] = c
            c.start()
        }
        watch()
    }

    /** One status out of all the streams. */
    private fun watch() {
        statusJob?.cancel()
        statusJob = null
        val list = controllers.entries.toList()
        if (list.isEmpty()) {
            _status.value = PushStatus.Off
            return
        }
        statusJob = scope.launch {
            combine(list.map { it.value.status }) { all -> list.indices.associate { list[it].key to all[it] } }
                .collect { byId -> _status.value = byId[activeId()] ?: byId.values.first() }
        }
    }
}

package app.kiro.voice.local

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

/** What the settings show for one model. */
sealed interface ModelState {
    data object Missing : ModelState
    data class Downloading(val done: Long, val total: Long) : ModelState {
        val percent: Int get() = if (total <= 0) 0 else (done * 100 / total).toInt().coerceIn(0, 100)
    }
    data object Ready : ModelState

    /** The last download did not work; [partial] bytes are kept so it can be resumed. */
    data class Failed(val message: String) : ModelState
}

/**
 * Owns the downloads. Only one runs at a time and every state change is a new value of [states] so the UI follows. It starts on
 * [download] (the "Laden" button) or [ensure] (local recognition chosen or default and the model missing; first talk): no
 * question is asked, the protection stays in [ModelDownloader] (HTTPS only, SHA-256 and size per file, resumable).
 */
class SpeechModelManager(
    private val scope: CoroutineScope,
    private val store: ModelStore,
    private val downloader: ModelDownloader,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    models: List<SpeechModel> = SpeechModels.all,
) {
    private val catalog = models
    private val _states = MutableStateFlow(catalog.associate { it.id to (ModelState.Missing as ModelState) })
    val states: StateFlow<Map<String, ModelState>> = _states.asStateFlow()

    private var job: Job? = null
    private var cancel = AtomicBoolean(false)

    private fun set(id: String, s: ModelState) { _states.update { it + (id to s) } }

    /** Looks at the disk (off the main thread) and updates every model's state, except one that is being downloaded. */
    fun refresh() {
        scope.launch {
            val ready = withContext(io) { catalog.associate { it.id to store.isReady(it) } }
            _states.update { cur ->
                cur.mapValues { (id, old) ->
                    when {
                        old is ModelState.Downloading -> old
                        ready[id] == true -> ModelState.Ready
                        old is ModelState.Failed -> old
                        else -> ModelState.Missing
                    }
                }
            }
        }
    }

    fun isReady(model: SpeechModel): Boolean = store.isReady(model)

    val downloading: Boolean get() = job?.isActive == true

    /** Starts the download of [model]. Ignored while another one runs or when the model is already there. */
    fun download(model: SpeechModel) {
        if (downloading) return
        if (_states.value[model.id] == ModelState.Ready) return
        cancel = AtomicBoolean(false)
        val flag = cancel
        set(model.id, ModelState.Downloading(0, model.totalBytes))
        job = scope.launch {
            val result = withContext(io) {
                downloader.download(model, { flag.get() }) { done, total -> set(model.id, ModelState.Downloading(done, total)) }
            }
            set(
                model.id,
                when (result) {
                    DownloadResult.Done -> ModelState.Ready
                    DownloadResult.Cancelled -> ModelState.Missing
                    is DownloadResult.Failed -> ModelState.Failed(result.message)
                },
            )
        }
    }

    /**
     * Starts the download of [model] on its own when it is simply missing (nothing on the phone, nothing running, no earlier
     * failure of this run): returns true if one started. A failed download is NOT retried by this (a mirror that serves wrong
     * bytes would otherwise cost 671 MB per call); the settings offer "Erneut versuchen".
     */
    fun ensure(model: SpeechModel): Boolean {
        if (downloading) return false
        if (store.isReady(model)) { set(model.id, ModelState.Ready); return false }
        if (_states.value[model.id] != ModelState.Missing) return false
        download(model)
        return true
    }

    fun cancelDownload() { cancel.set(true) }

    /** Deletes the files (also an unfinished download). A running download of this model is stopped first. */
    fun delete(model: SpeechModel) {
        if ((_states.value[model.id] as? ModelState.Downloading) != null) cancel.set(true)
        val running = job
        scope.launch {
            running?.join()
            withContext(io) { store.delete(model) }
            set(model.id, ModelState.Missing)
        }
    }
}

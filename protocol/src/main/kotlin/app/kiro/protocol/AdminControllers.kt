package app.kiro.protocol

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/*
 * 0.12: the state of the "Models" and "API keys" settings pages. One controller per page and per visit to the settings; both
 * talk to ONE server (the backend they are given is that server's) and are thrown away with the page, so nothing of them is
 * stored and a server switch (which builds the whole screen anew) starts them again. Every write asks the [WriteGate] first.
 */

/** What went wrong, without words: the page puts it into the chosen language. [serverText] is the server's own reason, shown as it is. */
data class AdminProblem(val kind: Kind, val serverText: String? = null) {
    enum class Kind { OFFLINE, SIGNED_OUT, NOT_OFFERED, RESTART_REQUIRED, REJECTED, SERVER }

    companion object {
        fun of(e: Throwable): AdminProblem = when (e) {
            is AdminException -> AdminProblem(
                when (e.failure) {
                    AdminFailure.NOT_OFFERED -> Kind.NOT_OFFERED
                    AdminFailure.RESTART_REQUIRED -> Kind.RESTART_REQUIRED
                    AdminFailure.REJECTED -> Kind.REJECTED
                    AdminFailure.SERVER_ERROR -> Kind.SERVER
                },
                e.serverText,
            )
            is AuthException -> AdminProblem(Kind.SIGNED_OUT)
            is ServerUnreachableException -> AdminProblem(Kind.OFFLINE)
            else -> AdminProblem(Kind.SERVER)
        }
    }
}

// ---------------------------------------------------------------------------------------------------------------------------------
// Models
// ---------------------------------------------------------------------------------------------------------------------------------

/** The default model of each agent of the active server, and the picker that changes it. */
class ModelsController(
    private val scope: CoroutineScope,
    private val backend: ServerAdminBackend,
    private val gate: WriteGate = WriteGate.OPEN,
) {
    /** One agent. [info] is null while it loads or when the read failed ([problem]). */
    data class Row(val profile: String, val info: AgentModelInfo? = null, val problem: AdminProblem? = null)

    data class Picker(val profile: String, val catalog: ModelCatalog? = null, val loading: Boolean = true, val problem: AdminProblem? = null)

    /** The two questions before a save: the plain one (every time), and the server's warning for an expensive model. */
    sealed interface Confirm {
        val profile: String
        val option: ModelOption

        data class Apply(override val profile: String, override val option: ModelOption) : Confirm
        data class Expensive(override val profile: String, override val option: ModelOption, val message: String) : Confirm
    }

    sealed interface Outcome {
        /** [info] is what `api/model/info` says after the save (the server's word, not our assumption); null if the re-read failed. */
        data class Saved(val profile: String, val option: ModelOption, val info: AgentModelInfo?) : Outcome
        data class Failed(val profile: String, val problem: AdminProblem) : Outcome

        /** The app lock asked for the fingerprint and it was not given: nothing was sent. */
        data class Locked(val profile: String) : Outcome
    }

    /** 0.13 "Offer in chat": the authenticated providers of the server (from `api/model/options`), one switch each. */
    data class OfferProviders(val groups: List<ProviderGroup> = emptyList(), val loading: Boolean = true, val problem: AdminProblem? = null)

    data class State(
        val rows: List<Row> = emptyList(),
        val loading: Boolean = false,
        val picker: Picker? = null,
        val confirm: Confirm? = null,
        val working: Boolean = false,
        val outcome: Outcome? = null,
        val offer: OfferProviders? = null,
    )

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()
    private var loadJob: Job? = null
    private var pickerJob: Job? = null
    private var offerJob: Job? = null

    /** Reads the authenticated providers of the server (for [profile], the default agent) for the "Offer in chat" switches. Read-only. */
    fun loadOfferProviders(profile: String) {
        offerJob?.cancel()
        _state.update { it.copy(offer = (it.offer ?: OfferProviders()).copy(loading = true, problem = null)) }
        offerJob = scope.launch {
            val next = try {
                OfferProviders(backend.modelOptions(profile, refresh = false).groups, loading = false)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                OfferProviders(_state.value.offer?.groups.orEmpty(), loading = false, problem = AdminProblem.of(e))
            }
            _state.update { it.copy(offer = next) }
        }
    }

    /** (Re)reads the default model of every agent in [profiles]. */
    fun load(profiles: List<String>) {
        loadJob?.cancel()
        _state.update { it.copy(loading = true, rows = profiles.map { p -> it.rows.firstOrNull { r -> r.profile == p } ?: Row(p) }) }
        loadJob = scope.launch {
            val rows = coroutineScope { profiles.map { p -> async { readRow(p) } }.awaitAll() }
            _state.update { it.copy(rows = rows, loading = false) }
        }
    }

    private suspend fun readRow(profile: String): Row = try {
        Row(profile, backend.modelInfo(profile))
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Row(profile, problem = AdminProblem.of(e))
    }

    fun openPicker(profile: String) {
        _state.update { it.copy(picker = Picker(profile), outcome = null) }
        loadOptions(profile, refresh = false)
    }

    fun refreshPicker() {
        val p = _state.value.picker ?: return
        _state.update { it.copy(picker = p.copy(loading = true, problem = null)) }
        loadOptions(p.profile, refresh = true)
    }

    private fun loadOptions(profile: String, refresh: Boolean) {
        pickerJob?.cancel()
        pickerJob = scope.launch {
            val result = try {
                backend.modelOptions(profile, refresh) to null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null to AdminProblem.of(e)
            }
            _state.update { s ->
                val p = s.picker?.takeIf { it.profile == profile } ?: return@update s
                s.copy(picker = p.copy(catalog = result.first ?: p.catalog, loading = false, problem = result.second))
            }
        }
    }

    fun closePicker() {
        pickerJob?.cancel()
        _state.update { it.copy(picker = null, confirm = null) }
    }

    /** The user chose [option] in the picker: nothing is sent yet, the dialog asks first. */
    fun pick(option: ModelOption) {
        val p = _state.value.picker ?: return
        _state.update { it.copy(confirm = Confirm.Apply(p.profile, option)) }
    }

    fun cancelConfirm() = _state.update { it.copy(confirm = null) }

    fun dismissOutcome() = _state.update { it.copy(outcome = null) }

    /** "Yes" in either dialog. The first one may be answered by the server with a second question ([Confirm.Expensive]). */
    fun confirm() {
        val c = _state.value.confirm ?: return
        if (_state.value.working) return
        _state.update { it.copy(working = true) }
        scope.launch {
            val outcome: Outcome? = try {
                if (!gate.allow()) {
                    Outcome.Locked(c.profile)
                } else when (val r = backend.setModel(c.profile, c.option.provider, c.option.id, confirmExpensive = c is Confirm.Expensive)) {
                    is ModelSetResult.ConfirmRequired -> {
                        _state.update { it.copy(confirm = Confirm.Expensive(c.profile, c.option, r.message), working = false) }
                        return@launch
                    }
                    ModelSetResult.Saved -> {
                        val info = try { backend.modelInfo(c.profile) } catch (e: CancellationException) { throw e } catch (e: Exception) { null }
                        Outcome.Saved(c.profile, c.option, info)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Outcome.Failed(c.profile, AdminProblem.of(e))
            }
            _state.update { s ->
                val rows = if (outcome is Outcome.Saved && outcome.info != null) s.rows.map { if (it.profile == outcome.profile) Row(it.profile, outcome.info) else it } else s.rows
                s.copy(
                    working = false, confirm = null, outcome = outcome, rows = rows,
                    // A saved model closes the picker; a failure leaves it open so the user can try another.
                    picker = if (outcome is Outcome.Saved) null else s.picker,
                )
            }
        }
    }
}

// ---------------------------------------------------------------------------------------------------------------------------------
// API keys
// ---------------------------------------------------------------------------------------------------------------------------------

/** What happened to a "Check & save" or a "Remove". */
sealed interface KeyResult {
    data class Saved(val label: String) : KeyResult
    data class Removed(val label: String) : KeyResult

    /** The provider said the key is bad: shown, nothing saved. [message] is the server's English text. */
    data class Rejected(val message: String?) : KeyResult

    /** The key could not be checked: the page asks "Save anyway?" and calls [KeysController.submit] again with `saveAnyway`. */
    data object CouldNotCheck : KeyResult

    data class Failed(val problem: AdminProblem) : KeyResult

    /** The app lock asked for the fingerprint and it was not given: nothing was sent. */
    data object Locked : KeyResult
}

/**
 * The API keys of one agent (profile) on the active server. It never holds a key value: [submit] gets a [Secret], uses it for the
 * check and the save, and returns. The list only ever has the server's redacted previews.
 */
class KeysController(
    private val scope: CoroutineScope,
    private val backend: ServerAdminBackend,
    private val gate: WriteGate = WriteGate.OPEN,
    profile: String = "default",
) {
    data class State(
        val profile: String,
        val loading: Boolean = false,
        val problem: AdminProblem? = null,
        val providers: List<KeyProvider> = emptyList(),
        val showAll: Boolean = false,
        val working: Boolean = false,
        val result: KeyResult? = null,
    ) {
        /** What the list shows: the visible entries, or all of them with "Show all". */
        val shown: List<KeyProvider> get() = if (showAll) providers else providers.filterNot { it.hidden }
        val hiddenCount: Int get() = providers.count { it.hidden }
        val setCount: Int get() = providers.count { it.isSet }
    }

    private val _state = MutableStateFlow(State(profile))
    val state: StateFlow<State> = _state.asStateFlow()
    private var loadJob: Job? = null

    fun load() {
        loadJob?.cancel()
        val profile = _state.value.profile
        _state.update { it.copy(loading = true, problem = null) }
        loadJob = scope.launch {
            try {
                val rows = KeyCatalog.providers(backend.envRows(profile))
                _state.update { s -> if (s.profile != profile) s else s.copy(providers = rows, loading = false, problem = null) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { s -> if (s.profile != profile) s else s.copy(loading = false, problem = AdminProblem.of(e)) }
            }
        }
    }

    /** Another agent: the list is cleared and read again for that profile. */
    fun selectProfile(profile: String) {
        if (profile == _state.value.profile) return
        pending = null
        _state.update { it.copy(profile = profile, providers = emptyList(), result = null) }
        load()
    }

    fun setShowAll(on: Boolean) = _state.update { it.copy(showAll = on) }

    fun dismissResult() = _state.update { it.copy(result = null) }

    /** The value of a key that could not be checked, kept in memory only until the user decides ([saveAnyway] / [discardPending]). */
    private var pending: Pair<KeyProvider, Secret>? = null

    /** True while a key waits for the "Save anyway?" answer. */
    val hasPending: Boolean get() = pending != null

    fun discardPending() {
        pending = null
    }

    /**
     * "Check & save": the key is validated first. A bad key stops here, one that could not be checked asks the page to confirm
     * ([KeyResult.CouldNotCheck]; the page then calls [saveAnyway] or [discardPending]). The value is read only for the two request
     * bodies and kept only in that one case; it is never part of [state].
     */
    suspend fun submit(provider: KeyProvider, value: Secret): KeyResult {
        if (value.isBlank || _state.value.working) return KeyResult.Failed(AdminProblem(AdminProblem.Kind.REJECTED))
        pending = null
        return run(provider, value, check = true)
    }

    /** "Save anyway" for the key that could not be checked. */
    suspend fun saveAnyway(): KeyResult {
        val (provider, value) = pending ?: return KeyResult.Failed(AdminProblem(AdminProblem.Kind.REJECTED))
        if (_state.value.working) return KeyResult.Failed(AdminProblem(AdminProblem.Kind.REJECTED))
        pending = null
        return run(provider, value, check = false)
    }

    private suspend fun run(provider: KeyProvider, value: Secret, check: Boolean): KeyResult {
        _state.update { it.copy(working = true, result = null) }
        val profile = _state.value.profile
        val result: KeyResult = try {
            if (!gate.allow()) {
                if (!check) pending = provider to value // "Save anyway" refused by the lock: the key is still waiting for the user
                KeyResult.Locked
            } else {
                when (val c = if (check) checkOf(provider.envVar, value) else KeyCheck.Accepted) {
                    is KeyCheck.Rejected -> KeyResult.Rejected(c.message)
                    KeyCheck.Unchecked -> { pending = provider to value; KeyResult.CouldNotCheck }
                    KeyCheck.Accepted -> {
                        backend.saveKey(profile, provider.envVar, value)
                        KeyResult.Saved(provider.label)
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            KeyResult.Failed(AdminProblem.of(e))
        }
        _state.update { it.copy(working = false, result = result) }
        if (result is KeyResult.Saved) load()
        return result
    }

    private suspend fun checkOf(envVar: String, value: Secret): KeyCheck = try {
        backend.validateKey(envVar, value)
    } catch (e: CancellationException) {
        throw e
    } catch (e: AuthException) {
        throw e
    } catch (e: Exception) {
        KeyCheck.Unchecked // the check itself failed: that says nothing about the key
    }

    /**
     * "Remove" after the page's confirmation: deletes the primary var ([KeyProvider.envVar], the one the app can also write) and
     * nothing else. Alias vars (an OAuth token set on the desktop, say) are never touched; a provider that is set only through an
     * alias has nothing here to remove.
     */
    suspend fun remove(provider: KeyProvider): KeyResult {
        if (_state.value.working || !provider.primarySet) return KeyResult.Failed(AdminProblem(AdminProblem.Kind.REJECTED))
        _state.update { it.copy(working = true) }
        val profile = _state.value.profile
        val result: KeyResult = try {
            if (!gate.allow()) {
                KeyResult.Locked
            } else {
                try {
                    backend.removeKey(profile, provider.envVar)
                } catch (e: AdminException) {
                    if (e.code != 404) throw e // 404: already gone
                }
                KeyResult.Removed(provider.label)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            KeyResult.Failed(AdminProblem.of(e))
        }
        _state.update { it.copy(working = false, result = result) }
        if (result is KeyResult.Removed) load()
        return result
    }
}

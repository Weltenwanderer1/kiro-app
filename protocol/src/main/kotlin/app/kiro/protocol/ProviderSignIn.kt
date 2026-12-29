package app.kiro.protocol

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

data class ProviderSignInState(
    val profile: String? = null,
    val providers: List<OAuthProvider> = emptyList(),
    val loading: Boolean = false,
    val working: Boolean = false,
    val cleaning: Boolean = false,
    val provider: OAuthProvider? = null,
    val challenge: OAuthChallenge? = null,
    val outcome: OAuthOutcome? = null,
)

/** Main-confined, in-memory state for a single dashboard login. [scope] also owns bounded cancellation after navigation. */
class ProviderSignIn(
    private val scope: CoroutineScope,
    private val backend: ProviderOAuthBackend,
    private val elapsedMs: () -> Long,
    private val canWrite: () -> Boolean = { true },
    private val onApproved: (profile: String) -> Unit,
) {
    private class Run(val profile: String) {
        var start: Job? = null
        var poll: Job? = null
        var submit: Job? = null
        var creating = false // a bounded POST might already have made a server session
        var ticket: OAuthAttempt? = null
        var expiresAt = 0L
    }

    private val mutable = MutableStateFlow(ProviderSignInState())
    val state: StateFlow<ProviderSignInState> = mutable.asStateFlow()
    private var active: Run? = null
    private var catalog: Job? = null
    private var drain: Job? = null
    private var closed = false

    fun open(profile: String) { if (state.value.profile == null) select(profile) }

    fun select(profile: String) {
        if (closed || profile == state.value.profile) return
        leave()
        mutable.value = ProviderSignInState(profile = profile, cleaning = drain?.isActive == true)
        load(profile)
    }

    fun reload() {
        if (!closed && active == null) state.value.profile?.let { load(it, clearOutcome = true) }
    }

    fun leave() {
        catalog?.cancel()
        abandon()
        mutable.value = ProviderSignInState()
    }

    /** Fence synchronously. An explicit dashboard logout can give the original cancellation time before revoking its cookie. */
    fun close(): Job? {
        closed = true
        leave()
        return drain
    }

    fun start(provider: OAuthProvider, gate: WriteGate) {
        val s = state.value
        val profile = s.profile ?: return
        if (closed || active != null || s.loading || s.cleaning || s.providers.none { it == provider && it.canStart }) return
        val run = Run(profile)
        active = run
        mutable.value = s.copy(provider = provider, working = true, outcome = null)
        run.start = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val allowed = gate.allow()
                if (active !== run) return@launch
                if (!allowed || !canWrite()) return@launch finish(run, OAuthOutcome.Locked)
                // The dashboard start route can replace credentials. Do not start over a known or unverifiable login.
                val providers = backend.catalog(profile)
                if (active !== run) return@launch
                mutable.value = state.value.copy(providers = providers)
                val fresh = providers.firstOrNull { it.id == provider.id && it.flow == provider.flow && it.canStart }
                    ?: return@launch finish(run, OAuthOutcome.NotOffered)
                if (!canWrite()) return@launch finish(run, OAuthOutcome.Locked)
                run.creating = true
                val ticket = backend.start(profile, fresh)
                run.ticket = ticket // even a late receipt is drained on the original connection/profile
                if (active !== run) return@launch
                val challenge = ticket.challenge ?: return@launch finish(run, OAuthOutcome.Failed)
                if (ticket.expiresMs <= 0) return@launch finish(run, OAuthOutcome.Expired)
                run.expiresAt = elapsedMs() + ticket.expiresMs
                mutable.value = state.value.copy(challenge = challenge, working = false, outcome = OAuthOutcome.Pending)
                watch(run, ticket)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                finish(run, e.asOutcome())
            }
        }.also { it.start() }
    }

    fun browserUrl(challenge: OAuthChallenge): Secret? =
        active?.takeIf { it.ticket?.challenge === challenge && elapsedMs() < it.expiresAt && canWrite() }?.ticket?.challenge?.url

    fun submit(challenge: OAuthChallenge, code: Secret, gate: WriteGate) {
        val run = active ?: return
        val ticket = run.ticket ?: return
        if (browserUrl(challenge) == null || !challenge.needsCallback || state.value.working || code.isBlank) return
        mutable.value = state.value.copy(working = true, outcome = OAuthOutcome.Pending)
        run.submit = scope.launch {
            try {
                val allowed = gate.allow()
                if (active !== run) return@launch
                if (!allowed || !canWrite()) {
                    mutable.value = state.value.copy(working = false, outcome = OAuthOutcome.Locked)
                    return@launch
                }
                if (elapsedMs() >= run.expiresAt) return@launch finish(run, OAuthOutcome.Expired)
                val result = backend.submit(ticket, code)
                if (active !== run) return@launch
                if (result == OAuthOutcome.Pending) mutable.value = state.value.copy(working = false)
                else finish(run, result)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                finish(run, e.asOutcome())
            }
        }
    }

    /** Stops here at once. Whether the server stopped too is only known after it answered and its account status was read again. */
    fun cancel() { active?.let { finish(it, if (it.creating) OAuthOutcome.Cancelling else OAuthOutcome.Cancelled) } }

    /** An abandoned attempt whose real end the next account status decides. */
    private class Abandoned(val provider: String, val dropped: Boolean)

    private fun settled(latest: OAuthOutcome?, attempt: Abandoned, providers: List<OAuthProvider>): OAuthOutcome? {
        val account = providers.firstOrNull { it.id == attempt.provider }?.account
        return when {
            // Signed out before the attempt started (checked then), connected now: the approval was faster than the end here.
            account == OAuthAccount.Connected -> OAuthOutcome.Approved
            latest != OAuthOutcome.Cancelling -> latest
            attempt.dropped && account == OAuthAccount.SignedOut -> OAuthOutcome.Cancelled
            else -> OAuthOutcome.Unclear
        }
    }

    private fun load(profile: String, clearOutcome: Boolean = false, abandoned: Abandoned? = null) {
        catalog?.cancel()
        val old = state.value
        mutable.value = old.copy(loading = true, outcome = old.outcome.takeUnless { clearOutcome })
        catalog = scope.launch {
            try {
                val providers = backend.catalog(profile)
                currentCoroutineContext().ensureActive()
                if (!closed && state.value.profile == profile) {
                    val latest = state.value
                    val outcome = if (abandoned == null) latest.outcome else settled(latest.outcome, abandoned, providers)
                    mutable.value = latest.copy(providers = providers, loading = false, outcome = outcome)
                    if (abandoned != null && outcome == OAuthOutcome.Approved) onApproved(profile)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!closed && state.value.profile == profile) {
                    val latest = state.value
                    val outcome = when {
                        latest.outcome == OAuthOutcome.Cancelling -> OAuthOutcome.Unclear
                        latest.outcome == OAuthOutcome.Approved || abandoned != null -> latest.outcome
                        else -> e.asOutcome()
                    }
                    mutable.value = latest.copy(loading = false, providers = emptyList(), outcome = outcome)
                }
            }
        }
    }

    private fun watch(run: Run, ticket: OAuthAttempt) {
        run.poll = scope.launch {
            try {
                val result = withTimeoutOrNull(ticket.expiresMs) { pollUntilSettled(run, ticket) } ?: OAuthOutcome.Expired
                finish(run, result)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                finish(run, e.asOutcome())
            }
        }
    }

    private suspend fun pollUntilSettled(run: Run, ticket: OAuthAttempt): OAuthOutcome {
        while (active === run) {
            delay(ticket.intervalMs)
            if (elapsedMs() >= run.expiresAt) return OAuthOutcome.Expired
            val result = backend.poll(ticket)
            if (result != OAuthOutcome.Pending) return result
        }
        return OAuthOutcome.Cancelled
    }

    private fun finish(run: Run, result: OAuthOutcome) {
        if (active !== run) return
        if (result == OAuthOutcome.Approved) {
            active = null
            run.poll?.cancel()
            run.submit?.cancel()
        }
        // The outcome first: ending the attempt on the server may already decide what it really is.
        mutable.value = state.value.copy(working = false, challenge = null, outcome = result)
        if (result != OAuthOutcome.Approved) abandon()
        mutable.value = state.value.copy(cleaning = drain?.isActive == true)
        if (result == OAuthOutcome.Approved) {
            onApproved(run.profile)
            load(run.profile)
        }
    }

    private fun abandon() {
        val run = active ?: return
        active = null
        run.poll?.cancel()
        run.submit?.cancel()
        if (!run.creating) {
            run.start?.cancel()
            return
        }
        drain = scope.launch(start = CoroutineStart.LAZY) {
            // Do not kill an in-flight start after the server may have received it. Read its bounded response and revoke only its ticket.
            run.start?.join()
            val dropped = run.ticket?.let { ticket ->
                try { backend.cancel(ticket) } catch (e: CancellationException) { throw e } catch (_: Exception) { false /* server expiry is the fallback */ }
            } ?: false
            drain = null
            val s = state.value
            mutable.value = s.copy(cleaning = false)
            val provider = run.ticket?.provider?.id ?: s.provider?.id
            if (!closed && active == null && s.profile == run.profile && s.outcome != null && provider != null) {
                load(run.profile, abandoned = Abandoned(provider, dropped))
            }
        }.also { it.start() }
    }

    private fun Exception.asOutcome(): OAuthOutcome = (this as? OAuthException)?.outcome ?: OAuthOutcome.Failed
}

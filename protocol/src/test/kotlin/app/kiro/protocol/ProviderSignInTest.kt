package app.kiro.protocol

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ProviderSignInTest {
    @Test fun `switching profiles while start waits cancels the returned ticket in its original profile`() = runTest {
        val backend = FakeOAuth()
        val controller = ProviderSignIn(this, backend, { testScheduler.currentTime }) { error("Not approved") }
        controller.open("first")
        runCurrent()
        controller.start(backend.provider, WriteGate.OPEN)
        runCurrent()
        assertEquals(listOf("first"), backend.starts)
        controller.select("second")
        runCurrent()
        assertEquals("second", controller.state.value.profile)
        assertTrue(controller.state.value.cleaning)
        backend.started.complete(backend.attempt("first"))
        runCurrent()
        assertEquals(listOf("first"), backend.cancels)
        assertNull(controller.state.value.challenge)
        assertFalse(controller.state.value.cleaning)
        assertTrue(backend.polls.isEmpty())
    }

    @Test fun `leaving or signing out during the unlock prevents a later authorized start`() = runTest {
        val backend = FakeOAuth()
        val controller = ProviderSignIn(this, backend, { testScheduler.currentTime }) {}
        controller.open("first")
        runCurrent()
        val unlocked = CompletableDeferred<Boolean>()
        controller.start(backend.provider, WriteGate { unlocked.await() })
        runCurrent()
        controller.close()
        unlocked.complete(true)
        runCurrent()
        assertTrue(backend.starts.isEmpty())
        assertNull(controller.state.value.profile)
    }

    @Test fun `device login polls only within deadline and expires without a false approval`() = runTest {
        val backend = FakeOAuth()
        val controller = ProviderSignIn(this, backend, { testScheduler.currentTime }) { error("Not approved") }
        controller.open("first")
        runCurrent()
        backend.started.complete(backend.attempt("first", expiry = 5500))
        controller.start(backend.provider, WriteGate.OPEN)
        runCurrent()
        val launch = controller.state.value.challenge ?: error("Missing challenge")
        assertNotNull(controller.browserUrl(launch))
        advanceTimeBy(6000)
        runCurrent()
        assertEquals(listOf("first", "first"), backend.polls)
        assertEquals(listOf("first"), backend.cancels)
        assertEquals(OAuthOutcome.Expired, controller.state.value.outcome)
        assertNull(controller.browserUrl(launch))
    }

    @Test fun `PKCE submit uses a new unlock, fails closed, and refreshes the original profile once approved`() = runTest {
        val backend = FakeOAuth(OAuthFlow.Pkce)
        val refreshed = mutableListOf<String>()
        val controller = ProviderSignIn(this, backend, { testScheduler.currentTime }, onApproved = { refreshed += it })
        controller.open("first")
        runCurrent()
        backend.started.complete(backend.attempt("first"))
        controller.start(backend.provider, WriteGate.OPEN)
        runCurrent()
        val launch = controller.state.value.challenge ?: error("Missing challenge")
        controller.submit(launch, Secret("opaque fixture"), WriteGate { false })
        runCurrent()
        assertEquals(OAuthOutcome.Locked, controller.state.value.outcome)
        assertEquals(0, backend.submits)
        controller.submit(launch, Secret("opaque fixture"), WriteGate.OPEN)
        runCurrent()
        assertEquals(1, backend.submits)
        assertEquals(OAuthOutcome.Approved, controller.state.value.outcome)
        assertEquals(listOf("first"), refreshed)
        assertEquals(listOf("first", "first", "first"), backend.catalogs)
        assertNull(controller.state.value.challenge)
        assertNull(controller.browserUrl(launch))
    }

    @Test fun `a fresh status check stops starting over an independently connected account`() = runTest {
        val backend = FakeOAuth()
        val controller = ProviderSignIn(this, backend, { testScheduler.currentTime }) { error("Not approved") }
        controller.open("first")
        runCurrent()
        backend.account = OAuthAccount.Connected
        controller.start(backend.provider, WriteGate.OPEN)
        runCurrent()
        assertEquals(OAuthAccount.Connected, controller.state.value.providers.single().account)
        assertEquals(OAuthOutcome.NotOffered, controller.state.value.outcome)
        assertTrue(backend.starts.isEmpty())
    }

    /** Starts a device login and stops while it waits for the provider. */
    private fun kotlinx.coroutines.test.TestScope.waiting(backend: FakeOAuth, onApproved: (String) -> Unit = { error("Not approved") }): ProviderSignIn {
        val controller = ProviderSignIn(this, backend, { testScheduler.currentTime }, onApproved = onApproved)
        controller.open("first")
        runCurrent()
        backend.started.complete(backend.attempt("first"))
        controller.start(backend.provider, WriteGate.OPEN)
        runCurrent()
        assertNotNull(controller.state.value.challenge)
        return controller
    }

    @Test fun `cancel locks at once but is only called cancelled after the server confirmed it`() = runTest {
        val backend = FakeOAuth()
        val controller = waiting(backend)
        val launch = controller.state.value.challenge!!
        val answer = CompletableDeferred<Boolean>()
        backend.onCancel = { answer.await() }
        controller.cancel()
        assertNull(controller.state.value.challenge)
        assertNull(controller.browserUrl(launch))
        assertEquals(OAuthOutcome.Cancelling, controller.state.value.outcome)
        runCurrent()
        assertEquals(OAuthOutcome.Cancelling, controller.state.value.outcome)
        assertTrue(controller.state.value.cleaning)
        answer.complete(true)
        runCurrent()
        assertEquals(OAuthOutcome.Cancelled, controller.state.value.outcome)
        assertFalse(controller.state.value.cleaning)
    }

    @Test fun `a cancellation that does not reach the server stays unclear`() = runTest {
        val backend = FakeOAuth()
        backend.onCancel = { throw OAuthException(OAuthOutcome.Failed) }
        val controller = waiting(backend)
        controller.cancel()
        runCurrent()
        assertEquals(OAuthOutcome.Unclear, controller.state.value.outcome)
        assertEquals(OAuthAccount.SignedOut, controller.state.value.providers.single().account)
        // The user's own refresh clears it once the status is read again.
        controller.reload()
        runCurrent()
        assertNull(controller.state.value.outcome)
    }

    @Test fun `an attempt the server no longer knows or a status it cannot give is unclear as well`() = runTest {
        for (case in listOf("unknown attempt", "unverified account", "no status")) {
            val backend = FakeOAuth()
            backend.onCancel = {
                if (case == "unverified account") backend.account = OAuthAccount.Unknown
                if (case == "no status") backend.catalogFails = true
                case != "unknown attempt"
            }
            val controller = waiting(backend)
            controller.cancel()
            runCurrent()
            assertEquals(case, OAuthOutcome.Unclear, controller.state.value.outcome)
        }
    }

    @Test fun `an approval that overtakes the cancellation is shown as connected`() = runTest {
        for (failing in listOf(true, false)) {
            val backend = FakeOAuth()
            backend.onCancel = {
                backend.account = OAuthAccount.Connected
                if (failing) throw OAuthException(OAuthOutcome.Failed)
                true
            }
            val refreshed = mutableListOf<String>()
            val controller = waiting(backend) { refreshed += it }
            controller.cancel()
            runCurrent()
            assertEquals(OAuthOutcome.Approved, controller.state.value.outcome)
            assertEquals(OAuthAccount.Connected, controller.state.value.providers.single().account)
            assertEquals(listOf("first"), refreshed)
        }
    }

    @Test fun `cancelling before anything was sent needs no server`() = runTest {
        val backend = FakeOAuth()
        val controller = ProviderSignIn(this, backend, { testScheduler.currentTime }) { error("Not approved") }
        controller.open("first")
        runCurrent()
        controller.start(backend.provider, WriteGate { CompletableDeferred<Boolean>().await() })
        runCurrent()
        controller.cancel()
        assertEquals(OAuthOutcome.Cancelled, controller.state.value.outcome)
        runCurrent()
        assertTrue(backend.starts.isEmpty() && backend.cancels.isEmpty())
    }

    private class FakeOAuth(flow: OAuthFlow = OAuthFlow.Device) : ProviderOAuthBackend {
        val provider = OAuthProvider("fixture", "Fixture", flow, OAuthAccount.SignedOut)
        var account = OAuthAccount.SignedOut
        val started = CompletableDeferred<OAuthAttempt>()
        val starts = mutableListOf<String>()
        val catalogs = mutableListOf<String>()
        val cancels = mutableListOf<String>()
        val polls = mutableListOf<String>()
        var submits = 0
        var catalogFails = false
        var onCancel: suspend () -> Boolean = { true }
        fun attempt(profile: String, expiry: Long = 30_000) = OAuthAttempt(profile, provider, Secret("session"),
            OAuthChallenge(Secret("https://accounts.example.org/"), null, provider.flow == OAuthFlow.Pkce), expiry, 2_000)
        override suspend fun catalog(profile: String): List<OAuthProvider> {
            catalogs += profile
            if (catalogFails) throw OAuthException(OAuthOutcome.Failed)
            return listOf(provider.copy(account = account))
        }
        override suspend fun start(profile: String, provider: OAuthProvider): OAuthAttempt { starts += profile; return started.await() }
        override suspend fun poll(attempt: OAuthAttempt): OAuthOutcome { polls += attempt.profile; return OAuthOutcome.Pending }
        override suspend fun cancel(attempt: OAuthAttempt): Boolean { cancels += attempt.profile; return onCancel() }
        override suspend fun submit(attempt: OAuthAttempt, code: Secret): OAuthOutcome {
            submits++
            account = OAuthAccount.Connected
            return OAuthOutcome.Approved
        }
    }
}

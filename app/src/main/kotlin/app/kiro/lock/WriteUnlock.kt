package app.kiro.lock

import androidx.fragment.app.FragmentActivity
import app.kiro.protocol.WriteGate
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/**
 * 0.12: the question before the settings change something on the server (a model, an API key). With the app lock on, the
 * system fingerprint/face/PIN prompt is shown; one success counts for the rest of this visit to the settings (one instance per
 * visit). With the lock off, or on a phone that cannot ask, nothing is asked. The prompt is the app's ordinary unlock prompt: it
 * names neither keys nor models.
 */
class WriteUnlock(
    private val activity: FragmentActivity,
    private val lockEnabled: () -> Boolean,
    private val canAsk: () -> Boolean = { BiometricGate.available(activity) },
) {
    private var unlocked = false

    val gate = WriteGate {
        if (unlocked || !lockEnabled() || !canAsk()) {
            true
        } else {
            suspendCancellableCoroutine { cont ->
                BiometricGate.prompt(
                    activity,
                    onSuccess = { unlocked = true; if (cont.isActive) cont.resume(true) },
                    onFail = { if (cont.isActive) cont.resume(false) },
                )
            }
        }
    }
}

package app.kiro.protocol

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** A refusal, not an accepted model. The challenge is only returned to the owner that issued it. */
class ModelMutationGuard internal constructor(
    internal val challenge: String,
    val reason: String,
) {
    companion object {
        internal fun parse(payload: JsonObject): ModelMutationGuard? {
            if (payload.str("status") != "confirmation_required") return null
            val token = (payload["confirm"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                ?.takeIf { it.isNotBlank() && it.length <= 256 } ?: return null
            val reason = payload.str("confirm_message")?.takeIf { it.isNotBlank() }
                ?: payload.arr("warnings")?.take(10)?.mapNotNull { (it as? JsonObject)?.str("message")?.take(4000) }
                    ?.joinToString("\n")?.takeIf { it.isNotBlank() } ?: return null
            return ModelMutationGuard(token, reason.take(4000))
        }
    }
}

/** An ephemeral question about the exact requested option, not the server's normalized display target. */
class ModelConfirmation internal constructor(
    val option: ModelOption,
    val reason: String,
    internal val challenge: String,
    internal val revision: Long,
    internal val generation: Long,
)

/** One model/depth write or, after a deferred receipt, the server-owned write we wait to see committed. */
class ModelMutationAttempt internal constructor(
    internal val operation: String,
    internal val payload: JsonObject,
    internal val revision: Long,
    internal val generation: Long,
    internal val settlement: Long,
    /** What the server had accepted when the pick went out: a different value later that is not this pick is somebody else's choice. */
    internal val before: ModelSelection = ModelSelection(),
) {
    /** The gateway keeps the pick until the turn is over. Only what is committed after [revision] can have replaced it. */
    internal fun deferredAt(revision: Long, generation: Long) =
        ModelMutationAttempt(operation, payload, revision, generation, settlement, before)

    internal fun selectionMoved(now: ModelSelection): Boolean {
        fun moved(old: String?, new: String?) = old != null && new != null && old.removePrefix("custom:") != new.removePrefix("custom:")
        return if (operation == "model") moved(before.model, now.model) || moved(before.provider, now.provider) else moved(before.effort, now.effort)
    }

    internal fun isPending(selection: ModelSelection?): Boolean = when (operation) {
        "model" -> selection != null && selection.model == payload.str("model") && selection.provider == payload.str("provider")
        else -> selection?.effort == payload.str("effort")
    }
}

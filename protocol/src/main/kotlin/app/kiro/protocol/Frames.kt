package app.kiro.protocol

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/** One shared Json instance: the server adds fields between releases, so unknown keys are ignored. */
val GatewayJson: Json = Json {
    ignoreUnknownKeys = true
    isLenient = true
    explicitNulls = false
}

// --- tolerant accessors: the wire has `null` where Kotlin would say "absent" -------------------------
fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
fun JsonObject.long(key: String): Long? = (this[key] as? JsonPrimitive)?.longOrNull
fun JsonObject.double(key: String): Double? = (this[key] as? JsonPrimitive)?.doubleOrNull
fun JsonObject.bool(key: String): Boolean? = (this[key] as? JsonPrimitive)?.booleanOrNull
fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject
fun JsonObject.arr(key: String): JsonArray? = this[key] as? JsonArray
fun JsonObject.strings(key: String): List<String> =
    arr(key)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull } ?: emptyList()

/** A JSON-RPC error answer. [reason] carries the gateway's typed refusal (`data.reason`). */
class RpcException(val code: Int, message: String, val data: JsonElement? = null) : Exception(message) {
    val reason: String? get() = (data as? JsonObject)?.str("reason")

    /**
     * The gateway does not know this session (deleted, or never there). `session.resume` answers code 4007 "session not found"
     * (without a typed reason); other methods use `reason: not_found`.
     */
    val isNotFound: Boolean get() = reason == "not_found" || code == 4007 || message.orEmpty().trim().equals("session not found", ignoreCase = true)
}

/** Whatever the gateway can put on the socket. */
sealed interface IncomingFrame {
    data class Response(val id: Long, val result: JsonElement?, val error: RpcException?) : IncomingFrame

    /** A `method:"event"` notification. Session events carry `seq`; global ones (`sessions.changed`) do not. */
    data class Event(
        val type: String,
        val sessionId: String,
        val payload: JsonObject,
        val seq: Long?,
        val executionGeneration: Long?,
        val admissionId: String?,
        val replayEpoch: String?,
    ) : IncomingFrame

    /** A request from the gateway to us (legacy `approval`/`clarify` style); answered by [Frames.response]. */
    data class ServerRequest(val id: JsonElement, val method: String, val params: JsonObject) : IncomingFrame

    data class Unparsed(val raw: String) : IncomingFrame
}

object Frames {
    fun parse(text: String): IncomingFrame {
        val root = try {
            GatewayJson.parseToJsonElement(text) as? JsonObject
        } catch (e: Exception) {
            null
        } ?: return IncomingFrame.Unparsed(text.take(200))

        val method = root.str("method")
        val id = root["id"]
        if (method == "event") {
            val p = root.obj("params") ?: return IncomingFrame.Unparsed(text.take(200))
            return IncomingFrame.Event(
                type = p.str("type") ?: return IncomingFrame.Unparsed(text.take(200)),
                sessionId = p.str("session_id") ?: "",
                payload = p.obj("payload") ?: JsonObject(emptyMap()),
                seq = p.long("seq"),
                executionGeneration = p.long("execution_generation"),
                admissionId = p.str("admission_id"),
                replayEpoch = p.str("replay_epoch"),
            )
        }
        if (method != null && id != null && id !is JsonNull) {
            return IncomingFrame.ServerRequest(id, method, root.obj("params") ?: JsonObject(emptyMap()))
        }
        if (id is JsonPrimitive && id !is JsonNull) {
            val numeric = id.longOrNull ?: return IncomingFrame.Unparsed(text.take(200))
            val err = root.obj("error")?.let {
                RpcException(it.long("code")?.toInt() ?: -1, it.str("message") ?: "error", it["data"])
            }
            return IncomingFrame.Response(numeric, root["result"], err)
        }
        return IncomingFrame.Unparsed(text.take(200))
    }

    fun request(id: Long, method: String, params: JsonObject): String =
        buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            put("method", method)
            put("params", params)
        }.toString()

    fun response(id: JsonElement, result: JsonElement): String =
        buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            put("result", result)
        }.toString()

    /** Unknown server request: answer -32601 so the agent fails fast instead of waiting out its timeout. */
    fun methodNotFound(id: JsonElement): String =
        buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            put(
                "error",
                buildJsonObject {
                    put("code", -32601)
                    put("message", "method not found")
                },
            )
        }.toString()
}

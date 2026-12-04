package app.kiro.protocol

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import java.io.File

/** A recorded frame: direction as seen from the client. */
data class Recorded(val dir: String, val frame: JsonObject, val raw: String)

/** Loads the real frames recorded from the gateway (spike/fixtures/canonical, redacted). */
object Fixtures {
    private val dir = File(System.getProperty("fixtures.dir") ?: error("fixtures.dir not set"))

    fun names(): List<String> = dir.listFiles { f -> f.extension == "json" }!!.map { it.nameWithoutExtension }.sorted()

    fun load(name: String): List<Recorded> {
        val root = GatewayJson.parseToJsonElement(File(dir, "$name.json").readText()) as JsonObject
        return (root["frames"] as JsonArray).map {
            val o = it as JsonObject
            val frame = o["frame"] as JsonObject
            Recorded((o["dir"] as kotlinx.serialization.json.JsonPrimitive).content, frame, frame.toString())
        }
    }

    fun meta(name: String): JsonObject {
        val root = GatewayJson.parseToJsonElement(File(dir, "$name.json").readText()) as JsonObject
        return JsonObject(root.filterKeys { it != "frames" })
    }

    /** Server -> client frames parsed with the production parser. */
    fun incoming(name: String): List<IncomingFrame> = load(name).filter { it.dir == "recv" }.map { Frames.parse(it.raw) }

    fun events(name: String): List<IncomingFrame.Event> = incoming(name).filterIsInstance<IncomingFrame.Event>()

    /** Client -> server requests as (method, params). */
    fun sent(name: String): List<Pair<String, JsonObject>> = load(name).filter { it.dir == "send" && "method" in it.frame }
        .map { (it.frame["method"] as kotlinx.serialization.json.JsonPrimitive).content to (it.frame["params"] as JsonObject) }

    /** The result the server returned for the first call of [method] in the recording. */
    fun resultOf(name: String, method: String): JsonObject {
        val recs = load(name)
        // Recordings that span two sockets restart their ids, so look for the answer *after* the request.
        val at = recs.indexOfFirst { it.dir == "send" && (it.frame["method"] as? kotlinx.serialization.json.JsonPrimitive)?.content == method }
        val id = recs[at].frame["id"]
        val resp = recs.drop(at).first { it.dir == "recv" && it.frame["id"] == id && "method" !in it.frame }
        return resp.frame["result"] as JsonObject
    }

    fun jsonElementOf(s: String): JsonElement = GatewayJson.parseToJsonElement(s)
}

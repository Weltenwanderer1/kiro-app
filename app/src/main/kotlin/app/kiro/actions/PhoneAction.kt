package app.kiro.actions

import app.kiro.R
import app.kiro.i18n.Lang
import app.kiro.protocol.GatewayJson
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** The four ways a navigation can go; the wire values are the server's (`kiro-phone.py --mode`). */
enum class NavMode(val wire: String) {
    Drive("drive"), Walk("walk"), Transit("transit"), Bike("bike");

    companion object {
        fun of(wire: String) = entries.firstOrNull { it.wire == wire }
    }
}

enum class MediaCmd(val wire: String) {
    Play("play"), Pause("pause"), Next("next"), Prev("prev");

    companion object {
        fun of(wire: String) = entries.firstOrNull { it.wire == wire }
    }
}

/** Weekdays of an alarm. The wire values are the German short names the server sends (the parser keeps accepting exactly those); [ActionText.weekdayName] shows them in the app language. */
enum class Weekday(val wire: String) {
    Mo("mo"), Di("di"), Mi("mi"), Do("do"), Fr("fr"), Sa("sa"), So("so");

    companion object {
        fun of(wire: String) = entries.firstOrNull { it.wire == wire }
    }
}

/**
 * A validated phone action. Only values that passed [ActionParser] exist as instances, so everything downstream (policy,
 * intents, texts) may rely on the limits below without checking again. [type] is the wire name.
 */
sealed class PhoneAction(val type: String) {
    data class Timer(val seconds: Int, val label: String) : PhoneAction("timer")
    data class Alarm(val hour: Int, val minute: Int, val days: List<Weekday>, val label: String) : PhoneAction("alarm")
    data class Navigate(val to: String, val mode: NavMode) : PhoneAction("navigate")
    data class OpenApp(val app: String) : PhoneAction("open_app")
    data class Torch(val on: Boolean) : PhoneAction("torch")
    data class Media(val cmd: MediaCmd) : PhoneAction("media")
    data class OpenUrl(val url: String) : PhoneAction("open_url")
    data class Dial(val number: String) : PhoneAction("dial")
    data class SmsDraft(val to: String, val text: String) : PhoneAction("sms_draft")
    data class Dnd(val on: Boolean, val minutes: Int?) : PhoneAction("dnd")

    /** Harmless things happen right away (see [ActionPolicy]); the rest always asks first. */
    val needsConfirmation: Boolean
        get() = when (this) {
            is OpenUrl, is Dial, is SmsDraft, is Dnd -> true
            is Timer, is Alarm, is Navigate, is OpenApp, is Torch, is Media -> false
        }

    /** Torch and media keys need no Activity, so they also work from the foreground service while the app is closed. */
    val needsActivity: Boolean
        get() = when (this) {
            is Torch, is Media, is Dnd -> false
            else -> true
        }
}

/** One message of `kiro-act` after validation. [expires] and [created] are epoch seconds of the server clock. */
data class ActionEnvelope(val id: String, val created: Long, val expires: Long, val action: PhoneAction)

sealed interface ParsedAction {
    data class Valid(val envelope: ActionEnvelope) : ParsedAction

    /** Not usable: broken JSON, wrong version, unknown type, a parameter out of range. [reason] holds no content of the message. */
    data class Invalid(val reason: String) : ParsedAction
}

/**
 * The strict reader of an action message. The limits are those of `~/.hermes/scripts/kiro-phone.py` (the source of
 * truth), nothing is guessed: a value out of range or of the wrong kind, a missing or an unknown parameter, rejects
 * the whole action. Never throws.
 */
object ActionParser {
    const val VERSION = 1L
    const val MAX_ID = 100
    const val MAX_LABEL = 200
    const val MAX_TO = 300
    const val MAX_APP = 100
    const val MAX_URL = 2000
    const val MAX_SMS = 1000
    const val MAX_TIMER_SECONDS = 24 * 3600
    const val MAX_DND_MINUTES = 24 * 60

    private val PHONE = Regex("""\+?[0-9 ()/\-]{3,30}""")

    fun parse(text: String): ParsedAction = try {
        read(text)
    } catch (e: Exception) {
        ParsedAction.Invalid(Lang.s(R.string.act_invalid_unreadable))
    }

    private fun bad(reason: String) = ParsedAction.Invalid(reason)

    private fun read(text: String): ParsedAction {
        val root = try {
            GatewayJson.parseToJsonElement(text.trim()) as? JsonObject
        } catch (e: Exception) {
            null
        } ?: return bad(Lang.s(R.string.act_invalid_no_json))

        val version = (root["v"] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull
        if (version != VERSION) return bad(Lang.s(R.string.act_invalid_version, version?.toString() ?: "?"))
        val id = root.string("id")?.takeIf { it.isNotBlank() && it.length <= MAX_ID } ?: return bad(Lang.s(R.string.act_invalid_no_id))
        val type = root.string("type") ?: return bad(Lang.s(R.string.act_invalid_no_type))
        val created = root.number("created") ?: return bad(Lang.s(R.string.act_invalid_no_created))
        val expires = root.number("expires") ?: return bad(Lang.s(R.string.act_invalid_no_expires))
        val params = root["params"] as? JsonObject ?: return bad(Lang.s(R.string.act_invalid_no_params))

        val action = action(type, params) ?: return bad(Lang.s(R.string.act_invalid_params, type))
        return ParsedAction.Valid(ActionEnvelope(id, created, expires, action))
    }

    /** null: unknown type or an invalid parameter. */
    private fun action(type: String, p: JsonObject): PhoneAction? = when (type) {
        "timer" -> only(p, "seconds", "label") {
            val s = p.int("seconds") ?: return@only null
            val label = p.optString("label") ?: return@only null
            if (s !in 1..MAX_TIMER_SECONDS) null else PhoneAction.Timer(s, label.clip(MAX_LABEL))
        }
        "alarm" -> only(p, "hour", "minute", "days", "label") {
            val h = p.int("hour") ?: return@only null
            val m = p.int("minute") ?: return@only null
            val label = p.optString("label") ?: return@only null
            val days = when (val d = p["days"]) {
                null, JsonNull -> emptyList()
                is JsonArray -> d.map { e -> (e as? JsonPrimitive)?.takeIf { it.isString }?.content?.let(Weekday::of) ?: return@only null }
                else -> return@only null
            }
            if (h !in 0..23 || m !in 0..59 || days.distinct().size != days.size) null
            else PhoneAction.Alarm(h, m, days, label.clip(MAX_LABEL))
        }
        "navigate" -> only(p, "to", "mode") {
            val to = p.string("to")?.trim()?.takeIf { it.isNotEmpty() && it.length <= MAX_TO } ?: return@only null
            val mode = if (p["mode"] == null) NavMode.Drive else NavMode.of(p.string("mode") ?: return@only null) ?: return@only null
            PhoneAction.Navigate(to, mode)
        }
        "open_app" -> only(p, "app") {
            val app = p.string("app")?.trim()?.takeIf { it.isNotEmpty() && it.length <= MAX_APP } ?: return@only null
            PhoneAction.OpenApp(app)
        }
        "torch" -> only(p, "on") { PhoneAction.Torch(p.boolean("on") ?: return@only null) }
        "media" -> only(p, "cmd") { PhoneAction.Media(MediaCmd.of(p.string("cmd") ?: return@only null) ?: return@only null) }
        "open_url" -> only(p, "url") {
            val url = p.string("url")?.takeIf { it.length <= MAX_URL && (it.startsWith("http://") || it.startsWith("https://")) } ?: return@only null
            if (url.toHttpUrlOrNull() == null) null else PhoneAction.OpenUrl(url)
        }
        "dial" -> only(p, "number") {
            val n = p.string("number")?.takeIf { PHONE.matches(it) } ?: return@only null
            PhoneAction.Dial(n)
        }
        "sms_draft" -> only(p, "to", "text") {
            val to = p.string("to")?.takeIf { PHONE.matches(it) } ?: return@only null
            val text = p.string("text")?.takeIf { it.isNotEmpty() && it.length <= MAX_SMS } ?: return@only null
            PhoneAction.SmsDraft(to, text)
        }
        "dnd" -> only(p, "on", "minutes") {
            val on = p.boolean("on") ?: return@only null
            val minutes = when (val m = p["minutes"]) {
                null, JsonNull -> null
                else -> (m as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull ?: return@only null
            }
            if (minutes != null && (!on || minutes !in 1..MAX_DND_MINUTES)) null else PhoneAction.Dnd(on, minutes)
        }
        else -> null
    }

    /** Runs [build] only if [p] has no key outside [allowed] (an unknown parameter is never ignored). */
    private inline fun only(p: JsonObject, vararg allowed: String, build: () -> PhoneAction?): PhoneAction? =
        if (p.keys.any { it !in allowed }) null else build()

    private fun String.clip(max: Int) = if (length <= max) this else take(max)

    private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

    /** Optional text: missing or null is "", a non-text value is invalid (null). */
    private fun JsonObject.optString(key: String): String? = when (val v = this[key]) {
        null, JsonNull -> ""
        is JsonPrimitive -> if (v.isString) v.content else null
        else -> null
    }

    private fun JsonObject.number(key: String): Long? = (this[key] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull

    private fun JsonObject.int(key: String): Int? = (this[key] as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull

    private fun JsonObject.boolean(key: String): Boolean? = (this[key] as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull
}

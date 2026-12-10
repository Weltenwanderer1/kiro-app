package app.kiro.protocol

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull


/** Where a "/" command runs. */
enum class CommandKind {
    /** Handled by the app itself (`/new`, `/restart`, `/queue`, `/compress`, `/update`). */
    LOCAL,

    /** `slash.exec` on the gateway (built-ins, quick and plugin commands). */
    SERVER,

    /** A skill: the gateway answers with the prompt, the app submits it as a normal turn. */
    SKILL,
}

/** One entry of the suggestion list. [name] carries the slash. */
/** [description] and [usage] are [UiText]: the app's own commands are messages in the app language, the server's are verbatim. */
data class SlashCommand(val name: String, val description: UiText, val kind: CommandKind, val usage: UiText? = null)

/** What a typed line means. */
sealed interface SlashInput {
    /** `/<word> [arg]`; [name] is lower-case and carries no slash. */
    data class Command(val name: String, val arg: String) : SlashInput
}

/**
 * Reads a composer line. Only `/<word>` at the very start counts: a path (`/home/x`), a lone `/` or a line that
 * merely contains a slash is an ordinary message (returns null).
 */
fun parseSlashInput(text: String): SlashInput.Command? {
    val t = text.trim()
    if (t.length < 2 || t[0] != '/') return null
    val word = t.substring(1).takeWhile { !it.isWhitespace() }
    if (word.isEmpty() || !WORD.matches(word)) return null
    val arg = t.substring(1 + word.length).trim()
    return SlashInput.Command(word.lowercase(), arg)
}

private val WORD = Regex("[A-Za-z0-9][A-Za-z0-9_:.-]*")

/**
 * The command list of one profile (`commands.catalog`). The server lists every command it knows, but only some of
 * them can run through `slash.exec`: the registry marks the others `slash_exec:false` (`/model`, `/queue`, `/new` ...).
 * Those are known (so they are not "unknown") but not offered, except the two the app runs itself.
 */
class SlashCatalog(
    val offered: List<SlashCommand>,
    private val known: Set<String>,
    private val aliases: Map<String, String>,
) {
    /** True for every name the server lists, offered or not, plus the app's own commands and aliases. */
    fun isKnown(name: String): Boolean = canonical(name) in known

    /** `/reset` -> `new`; names without an alias stay. [name] has no slash. */
    fun canonical(name: String): String {
        val n = name.lowercase()
        return aliases[n] ?: n
    }

    /** Suggestions for what has been typed so far (`"/"` or `"/pl"`; text after the first space means "no list"). */
    fun suggest(typed: String, textOf: (UiText) -> String = { (it as? UiText.Verbatim)?.text.orEmpty() }): List<SlashCommand> {
        val t = typed.trimStart()
        if (!t.startsWith("/") || t.any { it.isWhitespace() }) return emptyList()
        val q = t.substring(1).lowercase()
        if (q.isEmpty()) return offered
        val starts = offered.filter { it.name.substring(1).lowercase().startsWith(q) }
        val inside = offered.filter { c -> c !in starts && (q in c.name.lowercase() || q in textOf(c.description).lowercase()) }
        return starts + inside
    }

    fun find(name: String): SlashCommand? = canonical(name).let { c -> offered.firstOrNull { it.name.substring(1).equals(c, true) } }

    companion object {
        val NEW = SlashCommand("/new", msg(MsgId.SLASH_NEW), CommandKind.LOCAL)
        val RESTART = SlashCommand("/restart", msg(MsgId.SLASH_RESTART), CommandKind.LOCAL)
        val QUEUE = SlashCommand("/queue", msg(MsgId.SLASH_QUEUE), CommandKind.LOCAL, usage = msg(MsgId.SLASH_USAGE_QUEUE))
        val COMPRESS = SlashCommand("/compress", msg(MsgId.SLASH_COMPRESS), CommandKind.LOCAL, usage = msg(MsgId.SLASH_USAGE_COMPRESS))
        /** Hermes' own `/update` is a terminal command (hidden here), so the app runs it over the dashboard routes: [HermesUpdateTracker]. */
        val UPDATE = SlashCommand("/update", msg(MsgId.SLASH_UPDATE), CommandKind.LOCAL)
        val LOCAL: List<SlashCommand> = listOf(NEW, RESTART, QUEUE, COMPRESS, UPDATE)

        /** Names the app answers itself, aliases `reset` and `q` included. */
        val LOCAL_ALIASES: Map<String, String> = mapOf("reset" to "new", "q" to "queue", "compact" to "compress")

        /** Without a catalog (not loaded yet, or refused) only the app's own commands are known. */
        val EMPTY = SlashCatalog(LOCAL, LOCAL.map { it.name.substring(1) }.toSet() + LOCAL_ALIASES.keys, LOCAL_ALIASES)

        /**
         * Reads the `commands.catalog` result: `pairs` [[name, description]], `commands` (per name `slash_exec`),
         * `skills` (name -> usage/origin) and `canon` (alias -> canonical name).
         */
        fun parse(o: JsonObject): SlashCatalog {
            val meta = o.obj("commands") ?: JsonObject(emptyMap())
            val skills = o.obj("skills")?.keys ?: emptySet()
            val known = linkedSetOf<String>()
            val aliases = LinkedHashMap<String, String>(LOCAL_ALIASES)
            o.obj("canon")?.forEach { (alias, target) ->
                val a = alias.removePrefix("/").lowercase()
                val t = (target as? JsonPrimitive)?.contentOrNull?.removePrefix("/")?.lowercase()
                if (a.isNotEmpty() && t != null && a != t) aliases.putIfAbsent(a, t)
            }
            val offered = mutableListOf<SlashCommand>()
            offered += LOCAL
            val seen = LOCAL.map { it.name }.toMutableSet()
            // `pairs` lists everything; the per-category lists carry the same rows (and survive a trimmed `pairs`).
            val fromCategories = o.arr("categories").orEmpty().flatMap { (it as? JsonObject)?.arr("pairs").orEmpty() }
            val pairs: List<kotlinx.serialization.json.JsonElement> = (o.arr("pairs") ?: JsonArray(emptyList())) + fromCategories
            for (p in pairs) {
                val pair = p as? JsonArray ?: continue
                val name = (pair.getOrNull(0) as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                if (!name.startsWith("/") || name.length < 2) continue
                val desc = (pair.getOrNull(1) as? JsonPrimitive)?.contentOrNull.orEmpty()
                known += name.substring(1).lowercase()
                if (!seen.add(name)) continue
                val m = meta[name] as? JsonObject
                val isSkill = name in skills
                val offer = isSkill || m == null || m.bool("slash_exec") == true
                if (!offer) continue
                val (text, usage) = splitUsage(desc)
                offered += SlashCommand(name, verbatim(text), if (isSkill) CommandKind.SKILL else CommandKind.SERVER, usage?.let { verbatim(it) })
            }
            // Runnable but not in the palette's lists (`/status`, `/context`, `/approve` ...: the desktop files them elsewhere):
            // Telegram offers them, so do we, with the name alone. Aliases (`/ctx`, `/v`) stay out; their target is listed.
            for (key in meta.keys.sorted()) {
                val m = meta[key] as? JsonObject ?: continue
                val bare = key.removePrefix("/").lowercase()
                if (key in seen || key in skills || m.bool("slash_exec") != true || m.str("desktop") != null) continue
                if (aliases[bare]?.let { it != bare } == true) continue
                seen += key
                offered += SlashCommand(key, verbatim(""), CommandKind.SERVER)
            }
            meta.keys.forEach { known += it.removePrefix("/").lowercase() }
            known += LOCAL.map { it.name.substring(1) }
            known += aliases.keys
            return SlashCatalog(offered, known, aliases)
        }

        /** `"Show status (usage: /status [x])"` -> (`"Show status"`, `"/status [x]"`). */
        internal fun splitUsage(desc: String): Pair<String, String?> {
            val i = desc.lastIndexOf("(usage: ")
            if (i < 0 || !desc.trimEnd().endsWith(")")) return desc.trim() to null
            return desc.substring(0, i).trim() to desc.substring(i + 8).trimEnd().removeSuffix(")").trim()
        }
    }
}

/** What a command run by the gateway answered (`slash.exec` and `command.dispatch` share the shapes). */
sealed interface SlashOutcome {
    /** Text to show (`type:"exec"`, `"plugin"`, or the bare `{output}` of older gateways). */
    data class Output(val text: UiText, val warning: String? = null) : SlashOutcome

    /** A prompt to run as a normal turn (`type:"send"` or `"skill"`). [display] is what the user bubble shows. */
    data class Turn(val message: String, val display: String?, val notice: String?) : SlashOutcome

    /** `/undo`: put the text back into the composer. */
    data class Prefill(val text: String, val notice: String?) : SlashOutcome

    /** A quick-command alias: run [target] instead. */
    data class Alias(val target: String) : SlashOutcome

    companion object {
        fun parse(o: JsonObject): SlashOutcome {
            val notice = o.str("notice")?.takeIf { it.isNotBlank() }
            return when (o.str("type")) {
                "send", "skill" -> Turn(o.str("message").orEmpty(), o.str("display")?.takeIf { it.isNotBlank() }, notice)
                "prefill" -> Prefill(o.str("message").orEmpty(), notice)
                "alias" -> Alias(o.str("target").orEmpty())
                else -> Output(o.str("output")?.takeIf { it.isNotBlank() }?.let { verbatim(it) } ?: msg(MsgId.NO_OUTPUT), o.str("warning")?.takeIf { it.isNotBlank() })
            }
        }
    }
}

/** What the composer has to do after [ChatController.command] returned. */
sealed interface CommandResult {
    /** The line was no command: send it as a message. */
    data object NotACommand : CommandResult

    /** Done inside the controller (output bubble added, or a turn started). */
    data object Handled : CommandResult

    /** `/new` or `/reset`: open a fresh chat. */
    data object NewChat : CommandResult

    /** `/restart`: ask first, then restart the server. */
    data object RestartRequested : CommandResult

    /** `/update`: the composer starts [HermesUpdateTracker] (check, confirmation, update); nothing goes to the model. */
    data object UpdateRequested : CommandResult

    /** Not a command of this server: nothing was sent; the line goes back into the composer. */
    data class Unknown(val name: String) : CommandResult

    /** `/undo`: put [text] back into the composer. */
    data class Prefill(val text: String) : CommandResult

    /** Nothing was done (no connection ...): the line goes back into the composer, [text] says why. */
    data class Failed(val text: UiText) : CommandResult
}

/** State of the per-profile command list (cached for the process, "Neu laden" possible). */
data class SlashCatalogState(val catalog: SlashCatalog? = null, val loading: Boolean = false, val error: UiText? = null)

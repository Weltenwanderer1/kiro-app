package app.kiro.protocol

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Test helper: the words of a [UiText] in German, read from the app's `values-de/strings_proto.xml`. The protocol module
 * itself has no words (0.9.12); the tests that assert what the user reads compare against the German texts of 0.9.11,
 * which are exactly what the German resource file holds, so they also guard "German stays word-for-word".
 */
object GermanTexts {
    private val texts: Map<String, String> by lazy {
        val file = listOf("../app/src/main/res/values-de/strings_proto.xml", "app/src/main/res/values-de/strings_proto.xml")
            .map { File(it) }.first { it.exists() }
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
        val nodes = doc.getElementsByTagName("string")
        (0 until nodes.length).associate { i ->
            val n = nodes.item(i)
            n.attributes.getNamedItem("name").nodeValue to unescape(n.textContent)
        }
    }

    /** Android's string resource escaping: `\n`, `\'`, `\"`, `\\`, and quotes around text that keeps its spaces. */
    private fun unescape(raw: String): String {
        var s = raw
        if (s.length >= 2 && s.startsWith("\"") && s.endsWith("\"")) s = s.substring(1, s.length - 1)
        return s.replace("\\n", "\n").replace("\\'", "'").replace("\\\"", "\"").replace("\\@", "@").replace("\\?", "?").replace("\\\\", "\\")
    }

    fun of(id: MsgId): String = texts["p_" + id.name.lowercase()] ?: error("no German text for $id")

    private val PLACEHOLDER = Regex("%(\\d+)\\$[sd]")

    fun resolve(t: UiText): String = when (t) {
        is UiText.Verbatim -> t.text
        is UiText.Joined -> t.parts.joinToString(t.separator) { resolve(it) }
        is UiText.Msg -> PLACEHOLDER.replace(of(t.id)) { m ->
            val a = t.args[m.groupValues[1].toInt() - 1]
            if (a is UiText) resolve(a) else a.toString()
        }
    }
}

/** The German words of this text ("null" for an absent text, so an assertion against a German string simply fails). */
fun UiText?.de(): String = if (this == null) "null" else GermanTexts.resolve(this)

/** The id of the outermost message, null for verbatim or joined text. */
val UiText?.msgId: MsgId? get() = (this as? UiText.Msg)?.id

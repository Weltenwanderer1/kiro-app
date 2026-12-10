package app.kiro.i18n

import app.kiro.protocol.MsgId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * 0.9.12: the three resource sets (`values` = English, `values-de`, `values-es`) hold the same texts. Every string and plural of
 * English exists in German and Spanish with the same placeholders, nothing is left over, nothing is blank, and every typed
 * message of the protocol module ([MsgId]) has its text. Plain files, no Android: it runs in milliseconds.
 */
class ResourceCompletenessTest {
    private class Entry(val name: String, val items: Map<String, String>)

    private val res: File = listOf(File("src/main/res"), File("app/src/main/res")).first { it.isDirectory }

    /** All strings (`name -> one item keyed ""`) and plurals (`name -> items keyed by quantity`) of one resource folder. */
    private fun load(folder: String): Map<String, Entry> {
        val out = linkedMapOf<String, Entry>()
        val files = File(res, folder).listFiles { f -> f.extension == "xml" }.orEmpty().sortedBy { it.name }
        for (f in files) {
            val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(f)
            val strings = doc.getElementsByTagName("string")
            for (i in 0 until strings.length) {
                val n = strings.item(i)
                val name = n.attributes.getNamedItem("name").nodeValue
                if (n.attributes.getNamedItem("translatable")?.nodeValue == "false") continue
                assertTrue("duplicate string $name in $folder", out.put(name, Entry(name, mapOf("" to n.textContent))) == null)
            }
            val plurals = doc.getElementsByTagName("plurals")
            for (i in 0 until plurals.length) {
                val n = plurals.item(i)
                val name = n.attributes.getNamedItem("name").nodeValue
                val items = linkedMapOf<String, String>()
                for (j in 0 until n.childNodes.length) {
                    val c = n.childNodes.item(j)
                    if (c.nodeName == "item") items[c.attributes.getNamedItem("quantity").nodeValue] = c.textContent
                }
                assertTrue("duplicate plurals $name in $folder", out.put(name, Entry(name, items)) == null)
            }
        }
        return out
    }

    /** `%1$s`, `%2$d`, `%s`, `%d`, `%.1f` ... as a sorted list; `%%` is a literal percent sign and no placeholder. */
    private fun placeholders(text: String): List<String> =
        Regex("%(?:\\d+\\$)?[-#+ 0,(]*\\d*(?:\\.\\d+)?[a-zA-Z]").findAll(text.replace("%%", "")).map { it.value }.toList().sorted()

    private val en by lazy { load("values") }
    private val de by lazy { load("values-de") }
    private val es by lazy { load("values-es") }

    @Test fun `English has a sensible size and no blank texts`() {
        assertTrue("only ${en.size} resources in values/", en.size > 800)
        for ((name, e) in en) for ((q, t) in e.items) assertTrue("blank $name/$q in values", t.isNotBlank())
    }

    @Test fun `German has every resource of English and nothing else`() = sameKeys("values-de", de)

    @Test fun `Spanish has every resource of English and nothing else`() = sameKeys("values-es", es)

    private fun sameKeys(folder: String, other: Map<String, Entry>) {
        val missing = en.keys - other.keys
        val extra = other.keys - en.keys
        assertTrue("missing in $folder (${missing.size}): ${missing.take(15)}", missing.isEmpty())
        assertTrue("not in values/ but in $folder (${extra.size}): ${extra.take(15)}", extra.isEmpty())
    }

    @Test fun `placeholders match in all three languages`() {
        val problems = mutableListOf<String>()
        for ((name, e) in en) for (other in listOf("de" to de, "es" to es)) {
            val o = other.second[name] ?: continue
            for ((q, t) in e.items) {
                val ot = o.items[q] ?: continue
                if (placeholders(t) != placeholders(ot)) problems += "$name/$q (${other.first}): ${placeholders(t)} vs ${placeholders(ot)}"
            }
        }
        assertTrue("placeholder mismatch (${problems.size}): ${problems.take(15)}", problems.isEmpty())
    }

    @Test fun `no German or Spanish text is blank`() {
        for ((lang, set) in listOf("de" to de, "es" to es)) for ((name, e) in set) for ((q, t) in e.items) assertTrue("blank $name/$q in $lang", t.isNotBlank())
    }

    @Test fun `plurals have the forms their language needs`() {
        val bad = mutableListOf<String>()
        for ((name, e) in en) {
            if (e.items.keys == setOf("")) continue
            for ((lang, set) in listOf("en" to en, "de" to de, "es" to es)) {
                val q = set[name]?.items?.keys ?: continue
                // one + other in every language. (Spanish also has "many" in CLDR, but only for millions: a count here never gets there.)
                val need = setOf("one", "other")
                if (!q.containsAll(need)) bad += "$name ($lang) has $q, needs $need"
            }
        }
        assertTrue("plural forms: $bad", bad.isEmpty())
    }

    @Test fun `every typed message of the protocol module has a text in all three languages`() {
        val missing = mutableListOf<String>()
        for (id in MsgId.entries) {
            val key = "p_" + id.name.lowercase()
            for ((lang, set) in listOf("en" to en, "de" to de, "es" to es)) if (set[key] == null) missing += "$key ($lang)"
        }
        assertTrue("MsgId without text: $missing", missing.isEmpty())
        assertEquals(MsgId.entries.size, en.keys.count { it.startsWith("p_") })
    }

    @Test fun `typed messages take as many arguments as their text has placeholders`() {
        // The arguments come from the protocol call sites, which are not visible here; the numbering at least has to be gapless.
        val bad = mutableListOf<String>()
        for (id in MsgId.entries) {
            val t = en["p_" + id.name.lowercase()]?.items?.get("") ?: continue
            val nums = Regex("%(\\d+)\\$").findAll(t).map { it.groupValues[1].toInt() }.toSortedSet().toList()
            if (nums != (1..nums.size).toList()) bad += "${id.name}: $nums"
            if (Regex("%[sd]").containsMatchIn(t)) bad += "${id.name}: unnumbered placeholder"
        }
        assertTrue(bad.toString(), bad.isEmpty())
    }
}

package desktop.data.backup

import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import org.w3c.dom.Element
import org.xml.sax.InputSource
import java.io.InputStream
import java.io.StringReader
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Android's saved-preference files (`shared_prefs/<name>.xml`) as a phone backup holds them, read and written:
 * `<map>` with `<string name="k">v</string>`, `<boolean name="k" value="true" />`, `<int>`, `<long>`, `<float>` and
 * `<set name="k"><string>a</string></set>`. The desktop keeps the same preferences as text (android.content.FilePrefs:
 * booleans as "true", sets as a JSON list), so [toDesktop] turns a file into that and [write] back into the phone's,
 * each value with the kind the phone reads it as.
 */
object AndroidPrefs {
    enum class Kind { STRING, BOOLEAN, INT, LONG, FLOAT, SET }

    /** One value with its kind. */
    data class Value(val kind: Kind, val text: String = "", val set: List<String> = emptyList())

    /** The largest file read (a phone's preference files are small; one this big isn't one). */
    const val MAX_BYTES = 32L shl 20

    /** The values of a phone's preference file by key; throws when it isn't one. */
    fun read(input: InputStream): Map<String, Value> {
        val f = DocumentBuilderFactory.newInstance().apply {
            // Nothing outside the file is ever read: no DTD, no entities.
            setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            setFeature("http://xml.org/sax/features/external-general-entities", false)
            setFeature("http://xml.org/sax/features/external-parameter-entities", false)
            isExpandEntityReferences = false
            isXIncludeAware = false
            isNamespaceAware = false
        }
        val doc = f.newDocumentBuilder().parse(InputSource(StringReader(sanitizeXml(input.bufferedReader(Charsets.UTF_8).use { it.readText() }))))
        val root = doc.documentElement ?: error("no root")
        require(root.tagName == "map") { "not a preferences file" }
        val out = LinkedHashMap<String, Value>()
        val kids = root.childNodes
        for (i in 0 until kids.length) {
            val e = kids.item(i) as? Element ?: continue
            val name = e.getAttribute("name").takeIf { e.hasAttribute("name") } ?: continue
            val v = when (e.tagName) {
                "string" -> Value(Kind.STRING, e.textContent.orEmpty())
                "boolean" -> e.getAttribute("value").toBooleanStrictOrNull()?.let { Value(Kind.BOOLEAN, it.toString()) }
                "int" -> e.getAttribute("value").toIntOrNull()?.let { Value(Kind.INT, it.toString()) }
                "long" -> e.getAttribute("value").toLongOrNull()?.let { Value(Kind.LONG, it.toString()) }
                "float" -> e.getAttribute("value").toFloatOrNull()?.let { Value(Kind.FLOAT, it.toString()) }
                "set" -> {
                    val items = e.childNodes
                    val list = (0 until items.length).mapNotNull { j -> (items.item(j) as? Element)?.takeIf { it.tagName == "string" }?.textContent }
                    Value(Kind.SET, set = list)
                }
                else -> null
            } ?: continue
            out[name] = v
        }
        return out
    }

    /**
     * Android's `XmlUtils` writes a control character it can't put in XML as a numeric reference such as `&#1;`, which
     * a strict XML parser (the desktop's) refuses. Drop those characters and references, as [escape] does on write, so
     * a phone preference file with one still restores.
     */
    private fun sanitizeXml(text: String): String {
        val replaced = CHAR_REF.replace(text) { m ->
            val cp = m.groupValues[1].takeIf { it.isNotEmpty() }?.toIntOrNull(16)
                ?: m.groupValues[2].takeIf { it.isNotEmpty() }?.toIntOrNull()
            if (cp != null && validXmlChar(cp)) m.value else ""
        }
        val out = StringBuilder(replaced.length)
        var i = 0
        while (i < replaced.length) {
            val cp = replaced.codePointAt(i)
            if (validXmlChar(cp)) out.appendCodePoint(cp)
            i += Character.charCount(cp)
        }
        return out.toString()
    }

    private fun validXmlChar(cp: Int): Boolean =
        cp == 0x9 || cp == 0xA || cp == 0xD || cp in 0x20..0xD7FF || cp in 0xE000..0xFFFD || cp in 0x10000..0x10FFFF

    private val CHAR_REF = Regex("&#(?:x([0-9A-Fa-f]+)|([0-9]+));")

    /** In a kinds map: the kind of every key not named (a file keyed by song ids, all one kind). */
    const val ANY_KEY = "*"

    /** [values] as the desktop keeps them (all text: a set as a JSON list). */
    fun toDesktop(values: Map<String, Value>): Map<String, String> = values.mapValues { (_, v) ->
        if (v.kind == Kind.SET) Json.encodeToString(STRINGS, v.set) else v.text
    }

    /**
     * The desktop's text values as the phone's file, each key the kind [kinds] names (every other key the kind named for
     * [ANY_KEY], else text). Besides an exact key, a kinds map may give a prefix rule as `"prefix*"` (for files whose
     * keys mix kinds by their prefix, such as kept_scans' `marked_` booleans and `ids_` sets) or a suffix rule as `"*suffix"`
     * (for files whose keys mix kinds by their ending, such as local_no_art's `*@` stamps); the longest matching
     * prefix or suffix wins. A value that doesn't read as its kind is left out rather than written as something the phone would
     * fail on.
     */
    fun fromDesktop(values: Map<String, String>, kinds: Map<String, Kind>): Map<String, Value> = values.entries
        .sortedBy { it.key }
        .mapNotNull { (k, text) ->
            val v = when (kindOf(k, kinds)) {
                Kind.STRING -> Value(Kind.STRING, text)
                Kind.BOOLEAN -> text.toBooleanStrictOrNull()?.let { Value(Kind.BOOLEAN, it.toString()) }
                Kind.INT -> text.toIntOrNull()?.let { Value(Kind.INT, it.toString()) }
                Kind.LONG -> text.toLongOrNull()?.let { Value(Kind.LONG, it.toString()) }
                Kind.FLOAT -> text.toFloatOrNull()?.let { Value(Kind.FLOAT, it.toString()) }
                Kind.SET -> runCatching { Json.decodeFromString(STRINGS, text) }.getOrNull()?.let { Value(Kind.SET, set = it) }
            }
            v?.let { k to it }
        }.toMap(LinkedHashMap())

    /** The kind of [key]: an exact rule, else the longest `"prefix*"` or `"*suffix"` rule, else [ANY_KEY], else text. */
    private fun kindOf(key: String, kinds: Map<String, Kind>): Kind {
        kinds[key]?.let { return it }
        var best: Kind? = null
        var bestLength = -1
        for ((rule, kind) in kinds) {
            if (rule == ANY_KEY || rule.length <= 1) continue
            val matchLength = when {
                rule.endsWith("*") -> rule.dropLast(1).takeIf { key.startsWith(it) }?.length
                rule.startsWith("*") -> rule.drop(1).takeIf { key.endsWith(it) }?.length
                else -> null
            } ?: continue
            if (matchLength > bestLength) {
                best = kind
                bestLength = matchLength
            }
        }
        return best ?: kinds[ANY_KEY] ?: Kind.STRING
    }

    /**
     * The desktop's text values as phone values, choosing each one's kind from the text: a JSON list of strings is a
     * set, a whole number a long, else text. For files whose values mix kinds under dynamic keys (kept_playlists).
     */
    fun fromDesktopAuto(values: Map<String, String>): Map<String, Value> = values.entries
        .sortedBy { it.key }
        .mapNotNull { (k, text) ->
            val v = when {
                text.startsWith("[") -> runCatching { Json.decodeFromString(STRINGS, text) }.getOrNull()?.let { Value(Kind.SET, set = it) }
                text.toLongOrNull() != null -> Value(Kind.LONG, text)
                else -> Value(Kind.STRING, text)
            }
            v?.let { k to it }
        }.toMap(LinkedHashMap())

    /** The phone's file for [values], as Android writes one. */
    fun write(values: Map<String, Value>): String = buildString {
        append("<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\n<map>\n")
        for ((k, v) in values) {
            val name = escape(k)
            when (v.kind) {
                Kind.STRING -> append("    <string name=\"").append(name).append("\">").append(escape(v.text)).append("</string>\n")
                Kind.SET -> {
                    append("    <set name=\"").append(name).append("\">\n")
                    v.set.forEach { append("        <string>").append(escape(it)).append("</string>\n") }
                    append("    </set>\n")
                }
                else -> append("    <").append(v.kind.name.lowercase()).append(" name=\"").append(name).append("\" value=\"").append(escape(v.text)).append("\" />\n")
            }
        }
        append("</map>\n")
    }

    /** Text safe in an XML file: the five marks escaped, and characters XML can't hold at all dropped. */
    private fun escape(s: String): String = buildString(s.length) {
        for (ch in s) when (ch) {
            '&' -> append("&amp;")
            '<' -> append("&lt;")
            '>' -> append("&gt;")
            '"' -> append("&quot;")
            '\'' -> append("&apos;")
            '\t', '\n', '\r' -> append("&#").append(ch.code).append(';')
            else -> if (ch >= ' ' && ch != '￾' && ch != '￿') append(ch)
        }
    }

    private val STRINGS = ListSerializer(String.serializer())
}

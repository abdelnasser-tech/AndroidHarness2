package com.androidharness.app.tools

import org.w3c.dom.Element
import java.io.StringReader
import javax.xml.parsers.DocumentBuilderFactory
import org.xml.sax.InputSource

internal object SharedPrefsXml {
    /**
     * Set values shown verbatim before the remainder collapses to a
     * count. A Fossify ever_shown_folders history set can hold
     * thousands of paths; dumping it whole once flooded the tool
     * result and buried the included_folders value that mattered.
     */
    const val MAX_SET_VALUES_SHOWN = 20

    /** History set: count only, never the path list (see above). */
    const val COUNT_ONLY_SET = "ever_shown_folders"

    data class Entry(val name: String, val type: String, val value: String)
    sealed interface Result {
        data class Parsed(val entries: List<Entry>) : Result
        data class Fallback(val text: String, val reason: String) : Result
    }

    fun parse(text: String): Result {
        if (text.length > 2_000_000) return Result.Fallback(text, "oversize")
        if (text.contains("<!DOCTYPE", ignoreCase = true)) {
            return Result.Fallback(text, "doctype refused")
        }
        return try {
            val factory = DocumentBuilderFactory.newInstance().apply {
                isNamespaceAware = false
                isExpandEntityReferences = false
                runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
                runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
                runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
                setXIncludeAware(false)
            }
            val doc = factory.newDocumentBuilder().parse(InputSource(StringReader(text)))
            val root = doc.documentElement ?: return Result.Fallback(text, "no root")
            if (root.tagName != "map") return Result.Fallback(text, "root is not map")
            val entries = mutableListOf<Entry>()
            val children = root.childNodes
            for (i in 0 until children.length) {
                val node = children.item(i) as? Element ?: continue
                val name = node.getAttribute("name")
                if (name.isBlank()) continue
                val value = when (node.tagName) {
                    "string" -> node.textContent.orEmpty()
                    "set" -> {
                        // Values live in the <string> children, never
                        // in the <set> element's own text (that is
                        // only pretty-print whitespace). Reading the
                        // set element text once read a populated
                        // included_folders as empty.
                        val values = mutableListOf<String>()
                        val setChildren = node.childNodes
                        for (j in 0 until setChildren.length) {
                            val child = setChildren.item(j) as? Element ?: continue
                            if (child.tagName == "string") values += child.textContent.orEmpty()
                        }
                        renderSetValues(name, values)
                    }
                    "int", "long", "float", "boolean" -> node.getAttribute("value")
                    else -> continue
                }
                entries += Entry(name, node.tagName, value)
                if (entries.size >= 2000) break
            }
            Result.Parsed(entries)
        } catch (e: Exception) {
            Result.Fallback(text, e.javaClass.simpleName)
        }
    }

    /**
     * ever_shown_folders is history, not a restriction: count only,
     * no path list at any size. Any other set shows at most
     * [MAX_SET_VALUES_SHOWN] values plus the exact omitted count, so
     * absence beyond the shown prefix is never claimed silently.
     */
    fun renderSetValues(name: String, values: List<String>): String = when {
        name == COUNT_ONLY_SET ->
            "count=${values.size} (values omitted: history set, counts only)"
        values.size <= MAX_SET_VALUES_SHOWN ->
            values.joinToString(", ", "[", "]")
        else ->
            values.take(MAX_SET_VALUES_SHOWN).joinToString(", ", "[", "") +
                ", ... omitted ${values.size - MAX_SET_VALUES_SHOWN} of " +
                "${values.size} values]"
    }

    fun render(text: String): String = when (val result = parse(text)) {
        is Result.Parsed -> buildString {
            append("[SharedPrefs XML parsed: ${result.entries.size} entries]\n")
            result.entries.forEach { append("${it.name} (${it.type}) = ${it.value}\n") }
        }.trimEnd()
        is Result.Fallback ->
            "[SharedPrefs XML parse failed (${result.reason}); raw text fallback]\n" + result.text
    }
}

package com.androidharness.app.tools

import org.w3c.dom.Element
import java.io.StringReader
import javax.xml.parsers.DocumentBuilderFactory
import org.xml.sax.InputSource

internal object SharedPrefsXml {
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
                        val values = mutableListOf<String>()
                        val setChildren = node.childNodes
                        for (j in 0 until setChildren.length) {
                            val child = setChildren.item(j) as? Element ?: continue
                            if (child.tagName == "string") values += child.textContent.orEmpty()
                        }
                        values.joinToString(", ", "[", "]")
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

    fun render(text: String): String = when (val result = parse(text)) {
        is Result.Parsed -> buildString {
            append("[SharedPrefs XML parsed: ${result.entries.size} entries]\n")
            result.entries.forEach { append("${it.name} (${it.type}) = ${it.value}\n") }
        }.trimEnd()
        is Result.Fallback ->
            "[SharedPrefs XML parse failed (${result.reason}); raw text fallback]\n" + result.text
    }
}

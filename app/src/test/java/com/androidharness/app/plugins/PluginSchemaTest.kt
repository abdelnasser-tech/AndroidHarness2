package com.androidharness.app.plugins

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * docs/configuration/plugin.schema.json must describe the manifest the
 * parser actually accepts. It lagged behind: eight known fields were
 * missing under additionalProperties=false, so every adapted bundle
 * (format/agents/commandHooks/lsp/bin/settings/tools/notes) failed
 * schema validation while installing fine, and version was required
 * although the parser accepts a missing one. This pin fails CI when
 * the schema and PluginManifest drift apart again.
 */
class PluginSchemaTest {
    private val schema: JsonObject =
        Json.parseToJsonElement(File("../docs/configuration/plugin.schema.json").readText()).jsonObject

    private fun strings(element: kotlinx.serialization.json.JsonElement?): Set<String> =
        (element as? JsonArray).orEmpty().map { it.jsonPrimitive.content }.toSet()

    @Test
    fun schemaPropertiesAreExactlyTheKnownManifestFields() {
        val properties = schema.getValue("properties").jsonObject.keys
        assertEquals(PluginManifest.known, properties)
    }

    @Test
    fun onlyNameIsRequiredAndUnknownFieldsAreIgnored() {
        // PluginManifest.inspect requires a valid name; version may be
        // blank/omitted, and unknown fields warn ("Ignored manifest
        // field") instead of rejecting the bundle.
        assertEquals(setOf("name"), strings(schema["required"]))
        val additional = schema["additionalProperties"] as? JsonPrimitive
        assertFalse("unknown fields are ignored, not rejected", additional?.content == "false")
    }

    @Test
    fun componentRequirementMatchesTheParser() {
        // inspect() requires at least one of these to be non-empty;
        // tools/settings/format/notes alone do not make a plugin.
        val components = schema.getValue("anyOf").jsonArray
            .flatMap { strings(it.jsonObject["required"]) }.toSet()
        assertEquals(
            setOf("instructions", "skills", "hooks", "commandHooks", "agents", "mcp", "lsp", "bin"),
            components,
        )
    }

    @Test
    fun hookEventsMatchTheParser() {
        val properties = schema.getValue("properties").jsonObject
        val jsEvents = strings(
            properties.getValue("hooks").jsonObject.getValue("items").jsonObject["enum"],
        )
        assertEquals(PluginManifest.hookNames, jsEvents)
        val commandHook = properties.getValue("commandHooks").jsonObject
            .getValue("items").jsonObject.getValue("properties").jsonObject
        val types = strings(commandHook.getValue("type").jsonObject["enum"])
        assertEquals(PluginManifest.hookTypes, types)
        val sources = strings(commandHook.getValue("source").jsonObject["enum"])
        assertEquals(com.androidharness.app.config.HookEvents.external.keys, sources)
    }

    @Test
    fun hooksRequireAJavaScriptEntry() {
        val then = schema.getValue("then").jsonObject
        assertTrue("entry" in strings(then["required"]))
        val pattern = then.getValue("properties").jsonObject
            .getValue("entry").jsonObject.getValue("pattern").jsonPrimitive.content
        assertTrue(Regex(pattern).containsMatchIn("index.js"))
        assertFalse(Regex(pattern).containsMatchIn("index.ts"))
    }
}

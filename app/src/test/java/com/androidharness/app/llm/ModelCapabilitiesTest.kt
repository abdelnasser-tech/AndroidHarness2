package com.androidharness.app.llm

import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class ModelCapabilitiesTest {
    private fun directory(reasoning: Boolean? = true, tools: Boolean? = true, images: Boolean? = true) =
        ModelsDev.Entry(reasoning, null, false, null, false, tools = tools, imageInput = images)

    @Test fun providerReportsOverrideDirectoryIncludingExplicitUnsupported() {
        val value = ModelCapabilities.of(ModelEntry("model", reasoning = false, tools = false, imageInput = true),
            ProviderType.OPENAI_COMPAT, directory())
        assertEquals(ModelCapabilities.Capability(false, ModelCapabilities.Source.PROVIDER), value.thinking)
        assertEquals(ModelCapabilities.Capability(false, ModelCapabilities.Source.PROVIDER), value.tools)
        assertEquals(ModelCapabilities.Capability(true, ModelCapabilities.Source.PROVIDER), value.images)
    }

    @Test fun missingReportsUseDirectoryWithDistinctProvenanceAndKeepUnknownUnknown() {
        val listed = ModelCapabilities.of(ModelEntry("model"), ProviderType.OPENAI_COMPAT, directory())
        assertEquals(ModelCapabilities.Source.DIRECTORY, listed.tools.source)
        assertEquals(ModelCapabilities.Source.DIRECTORY, listed.images.source)
        val unknown = ModelCapabilities.of(ModelEntry("unrecognised"), ProviderType.OPENAI_COMPAT, null)
        assertNull(unknown.thinking.supported)
        assertNull(unknown.tools.supported)
        assertNull(unknown.images.supported)
        val hint = ModelCapabilities.of(ModelEntry("deepseek-r1"), ProviderType.OPENAI_COMPAT, null)
        assertEquals(ModelCapabilities.Source.FAMILY, hint.thinking.source)
        assertNull(hint.images.supported)
    }

    @Test fun catalogRetainsInputCapabilitiesAndMalformedMetadataCannotInventSupport() {
        val entries = ModelCatalog.parseCatalog(ProviderType.OPENAI_COMPAT, """{"data":[
            {"id":"yes","supported_parameters":["tools"],"architecture":{"input_modalities":["text","image"]}},
            {"id":"no","supported_parameters":["temperature"],"architecture":{"input_modalities":["text"],"output_modalities":["image"]}},
            {"id":"unknown","supported_parameters":[null,{}],"architecture":{"input_modalities":[{}]}}
        ]}""").associateBy { it.id }
        assertEquals(true, entries.getValue("yes").tools)
        assertEquals(true, entries.getValue("yes").imageInput)
        assertEquals(false, entries.getValue("no").tools)
        assertEquals(false, entries.getValue("no").imageInput)
        assertNull(entries.getValue("unknown").tools)
        assertNull(entries.getValue("unknown").imageInput)
    }

    @Test fun directoryParsesBooleanToolsAndInputImagesAndDoesNotCrossProviderBoundaries() {
        val parsed = ModelsDev.parse("""{"openai":{"models":{
            "demo":{"tool_call":true,"modalities":{"input":["text","image"]}},
            "malformed":{"tool_call":"true","modalities":{"input":[null]}},
            "plain":{"tool_call":false,"modalities":{"input":["text"],"output":["image"]}}
        }}}""").entries
        assertEquals(true, parsed.getValue("openai").getValue("demo").tools)
        assertEquals(true, parsed.getValue("openai").getValue("demo").imageInput)
        assertNull(parsed.getValue("openai").getValue("malformed").tools)
        assertNull(parsed.getValue("openai").getValue("malformed").imageInput)
        assertEquals(false, parsed.getValue("openai").getValue("plain").imageInput)
        ModelsDev.replaceForTesting(parsed)
        try {
            val provider = ProviderConfig("custom", "Custom", ProviderType.OPENAI_COMPAT, "https://example.test", "demo")
            assertNull(ModelCapabilities.of(ModelEntry("demo"), provider).tools.supported)
            assertEquals(ModelCapabilities.Source.DIRECTORY,
                ModelCapabilities.of(ModelEntry("demo"), provider.copy(baseUrl = "https://api.openai.com/v1")).images.source)
        } finally { ModelsDev.replaceForTesting(emptyMap()) }
    }

    @Test fun existingSavedCatalogsRemainReadableAndNewCapabilitiesRoundTrip() {
        val json = Json { ignoreUnknownKeys = true }
        assertNull(json.decodeFromString<ModelEntry>("""{"id":"old"}""").tools)
        val entry = ModelEntry("new", tools = true, imageInput = false)
        assertEquals(entry, json.decodeFromString<ModelEntry>(json.encodeToString(ModelEntry.serializer(), entry)))
    }

    @Test fun emberConfirmedImagesRouteNativeAndUnknownDoesNotPretend() {
        val ember = ModelCapabilities.of(
            ModelEntry("muse-ember-1.1", reasoning = true, contextTokens = 1_000_000, tools = true, imageInput = true),
            ProviderType.OPENAI_COMPAT, null, providerName = "Meta")
        assertEquals(ModelCapabilities.State.CONFIRMED, ember.images.state)
        assertTrue(ember.nativeImages)
        assertTrue(ember.promptLine().contains("directly visible"))
        assertTrue(ember.toolsAdvertisedUsable)
        val unknown = ModelCapabilities.of(ModelEntry("prime-intellect/intellect-4:free", reasoning = true, tools = true),
            ProviderType.OPENAI_COMPAT, null)
        assertEquals(ModelCapabilities.State.UNKNOWN, unknown.images.state)
        assertFalse(unknown.nativeImages)
        assertTrue(unknown.imageRouting.contains("do not assume"))
    }

    @Test fun nonChatTypesAndUnconfirmedThinkingStayLabeled() {
        assertEquals(ModelCapabilities.ModelType.EMBEDDING,
            ModelCapabilities.modelType("llama-3.2-nv-embedqa-1b"))
        assertEquals(ModelCapabilities.ModelType.RETRIEVER,
            ModelCapabilities.modelType("llama-3.2-nemoretriever-1b-vlm"))
        assertEquals(ModelCapabilities.ModelType.IMAGE_GENERATION,
            ModelCapabilities.modelType("muse-image-2.0"))
        val hint = ModelCapabilities.of(ModelEntry("deepseek-r1"), ProviderType.OPENAI_COMPAT, null)
        assertEquals(ModelCapabilities.State.UNCONFIRMED, hint.thinking.state)
        assertTrue(hint.promptLine().contains("Thinking is unconfirmed, not confirmed"))
        assertFalse(hint.toolsAdvertisedUsable)
    }
}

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

    @Test fun metaNonChatModelsAreClassifiedAndChatModelsStayChat() {
        assertEquals(ModelCapabilities.ModelType.REALTIME_VOICE,
            ModelCapabilities.modelType("muse-realtime-voice-1.0"))
        assertEquals(ModelCapabilities.ModelType.VIDEO_GENERATION,
            ModelCapabilities.modelType("muse-video-2.0"))
        assertEquals(ModelCapabilities.ModelType.SEGMENTATION,
            ModelCapabilities.modelType("sam-3.1"))
        assertEquals(ModelCapabilities.ModelType.IMAGE_GENERATION,
            ModelCapabilities.modelType("muse-image-1.0"))
        assertEquals(ModelCapabilities.ModelType.AUDIO,
            ModelCapabilities.modelType("muse-voice-transcribe-1.0"))
        for (chat in listOf("muse-ember-1.1", "muse-ember-1.0", "muse-spark-1.3", "muse-wonder-1.0")) {
            assertEquals(chat, ModelCapabilities.ModelType.CHAT,
                ModelCapabilities.modelType(chat, chatEvidence = false))
            assertTrue(ModelCapabilities.modelType(chat).chatLike)
        }
        for (nonChat in listOf("muse-realtime-voice-1.0", "muse-video-2.0", "sam-3.1",
            "muse-image-2.0", "muse-voice-transcribe-1.0")) {
            assertFalse(nonChat, ModelCapabilities.modelType(nonChat).chatLike)
        }
        // No capabilities and no known family: type unknown, not blank chat.
        val unknown = ModelCapabilities.of(ModelEntry("mystery-model-1"), ProviderType.OPENAI_COMPAT, null)
        assertEquals(ModelCapabilities.ModelType.UNKNOWN, unknown.modelType)
        assertTrue(unknown.promptLine().contains("type is unknown"))
        assertTrue(unknown.summary().contains("type=Type unknown"))
        // Reported chat capabilities are evidence even for an unknown family.
        val evidenced = ModelCapabilities.of(
            ModelEntry("mystery-model-1", tools = true), ProviderType.OPENAI_COMPAT, null)
        assertEquals(ModelCapabilities.ModelType.CHAT, evidenced.modelType)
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

    @Test fun summaryNamesUnconfirmedSourceAndMuseFamilyThinks() {
        val listed = ModelCapabilities.of(ModelEntry("muse-ember-1.1"),
            ProviderType.OPENAI_COMPAT, directory())
        assertTrue(listed.summary(), listed.summary().contains("thinking=unconfirmed(directory)"))
        assertTrue(listed.summary(), listed.summary().contains("tools=unconfirmed(directory)"))
        val family = ModelCapabilities.of(ModelEntry("muse-ember-1.1"),
            ProviderType.OPENAI_COMPAT, null)
        assertEquals(ModelCapabilities.Source.FAMILY, family.thinking.source)
        assertTrue(family.summary(), family.summary().contains("thinking=unconfirmed(family-hint)"))
        assertTrue(family.summary(), family.summary().contains("images=unconfirmed(family-hint)"))
    }
}

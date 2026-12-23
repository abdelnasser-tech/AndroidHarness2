package com.androidharness.app.llm

/**
 * One capability manifest for picker badges, runtime routing, model
 * self-awareness and run diagnostics. A badge is not a promise: every
 * capability keeps whether it is confirmed by this connection, listed in
 * the directory, set by the user, only a family hint, or unknown.
 */
data class ModelCapabilities(
    val thinking: Capability,
    val tools: Capability,
    val images: Capability,
    val audio: Capability = Capability(null, Source.UNKNOWN),
    val files: Capability = Capability(null, Source.UNKNOWN),
    val contextTokens: Long? = null,
    val modelType: ModelType = ModelType.CHAT,
    val modelId: String = "",
    val providerName: String = "",
    val wire: String = "",
) {
    enum class Source { PROVIDER, DIRECTORY, CUSTOM, FAMILY, UNKNOWN }
    enum class State { CONFIRMED, UNCONFIRMED, UNSUPPORTED, UNKNOWN }
    enum class ModelType(val label: String, val chatLike: Boolean) {
        CHAT("Chat", true),
        EMBEDDING("Embedding", false),
        RETRIEVER("Retriever", false),
        RERANKER("Reranker", false),
        IMAGE_GENERATION("Image generation", false),
        VIDEO_GENERATION("Video generation", false),
        REALTIME_VOICE("Realtime voice", false),
        AUDIO("Audio", false),
        SEGMENTATION("Segmentation", false),
        OCR("OCR", false),
        MODERATION("Moderation", false),
        UNKNOWN("Type unknown", false),
    }
    data class Capability(val supported: Boolean?, val source: Source) {
        val state: State get() = when {
            supported == false -> State.UNSUPPORTED
            supported == true && source in setOf(Source.PROVIDER, Source.CUSTOM) -> State.CONFIRMED
            supported == true -> State.UNCONFIRMED
            else -> State.UNKNOWN
        }
        val description: String get() = when (source) {
            Source.PROVIDER -> if (supported == true) "Confirmed by this provider" else "Reported as unsupported by this provider"
            Source.DIRECTORY -> if (supported == true) "Listed in the model directory; this connection has not confirmed it" else "Listed as unsupported in the model directory"
            Source.CUSTOM -> if (supported == true) "Set by you for this custom model" else "Marked as unsupported for this custom model"
            Source.FAMILY -> "Unconfirmed model-family hint"
            Source.UNKNOWN -> "Not reported"
        }
        fun stateLabel(): String = when (state) {
            State.CONFIRMED -> "confirmed"
            State.UNCONFIRMED -> "unconfirmed"
            State.UNSUPPORTED -> "unsupported"
            State.UNKNOWN -> "unknown"
        }
    }

    /** Native image blocks only when confirmed, directory-listed, or a known vision family. Unknown never pretends. */
    val nativeImages: Boolean get() = images.supported == true
    val imageRouting: String get() = when (images.state) {
        State.CONFIRMED -> "native image blocks, directly visible, no file or text read needed"
        State.UNCONFIRMED -> "native image blocks attempted from unconfirmed metadata; if not visible, use OCR or a vision tool"
        State.UNSUPPORTED -> "no native images; route attachments through OCR, caption, or a vision tool, or switch model"
        State.UNKNOWN -> "image support unknown; do not assume the model sees attachments, route through OCR, caption, or a vision tool, or switch model"
    }
    val toolsAdvertisedUsable: Boolean get() = tools.state == State.CONFIRMED
    /**
     * Diagnostics summary. Unconfirmed/unknown states name their source so
     * "thinking=unconfirmed" for a known family reads as the directory or
     * family hint it is, not as the connection denying the capability.
     * promptLine() is model-visible and deliberately unchanged (cache).
     */
    fun summary(): String {
        fun labeled(name: String, capability: Capability): String {
            val source = when (capability.source) {
                Source.DIRECTORY -> "directory"
                Source.FAMILY -> "family-hint"
                else -> null
            }
            return if (source != null && capability.state == State.UNCONFIRMED)
                "$name=unconfirmed($source)" else "$name=${capability.stateLabel()}"
        }
        return listOf(
            "type=${modelType.label}",
            labeled("thinking", thinking),
            labeled("tools", tools),
            labeled("images", images),
            labeled("audio", audio),
            labeled("files", files),
            contextTokens?.let { "context=$it" },
        ).filterNotNull().joinToString(", ")
    }
    fun promptLine(): String =
        "Capability manifest for ${modelId.ifBlank { "the selected model" }}" +
            (if (providerName.isNotBlank()) " via $providerName" else "") +
            (if (wire.isNotBlank()) " ($wire)" else "") + ": " + summary() + ". " +
            "Images: $imageRouting. " +
            when (tools.state) {
                State.CONFIRMED -> "Tools are confirmed for this connection."
                State.UNCONFIRMED -> "Tools are unconfirmed for this connection; do not claim they are guaranteed to work."
                State.UNSUPPORTED -> "Tools are reported unsupported for this connection; do not call tools."
                State.UNKNOWN -> "Tool support is unknown for this connection; do not claim tools are guaranteed to work."
            } + " " +
            when (thinking.state) {
                State.CONFIRMED -> "Thinking is confirmed."
                State.UNCONFIRMED -> "Thinking is unconfirmed, not confirmed."
                State.UNSUPPORTED -> "Thinking is reported unsupported."
                State.UNKNOWN -> "Thinking support is unknown."
            } +
            when {
                modelType == ModelType.UNKNOWN ->
                    " Model type is unknown and not confirmed; do not assume it is a normal chat model."
                !modelType.chatLike ->
                    " This is a ${modelType.label.lowercase()} model, not a normal chat model; warn before using it for chat."
                else -> ""
            }

    companion object {
        fun of(entry: ModelEntry, provider: ProviderConfig): ModelCapabilities = of(
            entry, provider.type,
            ModelsDev.entry(ModelsDev.providerKeyFor(provider.baseUrl), entry.id),
            providerName = provider.name,
        )

        fun of(config: ProviderConfig, catalogs: Map<String, List<ModelEntry>>): ModelCapabilities {
            val entry = catalogs[config.id]?.firstOrNull { it.id == config.model } ?: ModelEntry(config.model)
            return of(entry, config)
        }

        internal fun of(
            entry: ModelEntry,
            type: ProviderType?,
            directory: ModelsDev.Entry?,
            providerName: String = "",
        ): ModelCapabilities {
            fun reported(value: Boolean?, listed: Boolean?): Capability = when {
                value != null -> Capability(value, Source.PROVIDER)
                listed != null -> Capability(listed, Source.DIRECTORY)
                else -> Capability(null, Source.UNKNOWN)
            }
            val reasoning = ModelReasoning.of(entry, type)
            val thinking = when (reasoning) {
                ModelReasoning.REPORTED -> Capability(true, Source.PROVIDER)
                ModelReasoning.CUSTOM -> Capability(true, Source.CUSTOM)
                ModelReasoning.UNSUPPORTED -> Capability(false, if (entry.custom) Source.CUSTOM else Source.PROVIDER)
                else -> when {
                    directory?.reasoning != null -> Capability(directory.reasoning, Source.DIRECTORY)
                    reasoning == ModelReasoning.INFERRED -> Capability(true, Source.FAMILY)
                    else -> Capability(null, Source.UNKNOWN)
                }
            }
            val images = when {
                entry.imageInput != null -> Capability(entry.imageInput, Source.PROVIDER)
                directory?.imageInput != null -> Capability(directory.imageInput, Source.DIRECTORY)
                visionFamilyHint(entry.id) -> Capability(true, Source.FAMILY)
                else -> Capability(null, Source.UNKNOWN)
            }
            val tools = reported(entry.tools, directory?.tools)
            val audio = reported(entry.audioInput, directory?.audioInput)
            val files = reported(entry.fileInput, directory?.fileInput)
            val outputs = (entry.outputModalities ?: directory?.outputModalities).orEmpty()
                .map { it.lowercase() }
            // Chat evidence: a reported chat capability, text output, or a
            // known chat family. No evidence means type unknown, never a
            // blank row implying a normal chat model.
            val chatEvidence = listOf(thinking, tools, images, audio, files)
                .any { it.supported == true } || "text" in outputs || knownChatFamily(entry.id)
            return ModelCapabilities(
                thinking = thinking,
                tools = tools,
                images = images,
                audio = audio,
                files = files,
                contextTokens = entry.contextTokens ?: directory?.contextTokens,
                modelType = modelType(entry.id, entry.outputModalities, directory?.outputModalities, chatEvidence),
                modelId = entry.id,
                providerName = providerName,
                wire = type?.name?.lowercase()?.replace('_', '-') ?: "",
            )
        }

        fun knownChatFamily(modelId: String): Boolean {
            val id = modelId.lowercase()
            return listOf("muse-ember", "muse-spark", "muse-wonder").any { it in id }
        }

        fun modelType(
            modelId: String,
            outputModalities: List<String>? = null,
            directoryOutput: List<String>? = null,
            chatEvidence: Boolean = true,
        ): ModelType {
            val id = modelId.lowercase()
            val outputs = (outputModalities ?: directoryOutput).orEmpty().map { it.lowercase() }
            val only = { modality: String -> outputs.isNotEmpty() && modality in outputs && "text" !in outputs }
            return when {
                "rerank" in id -> ModelType.RERANKER
                "embed" in id -> ModelType.EMBEDDING
                "retriev" in id || "nemoretriever" in id -> ModelType.RETRIEVER
                "moderation" in id -> ModelType.MODERATION
                Regex("(^|[/_-])sam[-_]?[0-9]").containsMatchIn(id) || "segment" in id ->
                    ModelType.SEGMENTATION
                Regex("realtime[-_ ]?voice|voice[-_ ]?realtime|speech[-_ ]to[-_ ]speech|(^|[/_-])s2s([/_-]|$)")
                    .containsMatchIn(id) -> ModelType.REALTIME_VOICE
                Regex("(^|[/_-])(muse-video|video-generation|text-to-video|image-to-video|sora|veo|kling|runway|pika)|video[-_][0-9]")
                    .containsMatchIn(id) || only("video") -> ModelType.VIDEO_GENERATION
                Regex("(^|[/_-])(muse-image|dall-e|imagen|flux|stable-diffusion|sdxl|midjourney|ideogram|recraft|image-generation)")
                    .containsMatchIn(id) || only("image") -> ModelType.IMAGE_GENERATION
                Regex("(^|[/_-])(whisper|tts|stt|text-to-speech|speech-to-text|transcribe|voice-transcribe|audio-generation)")
                    .containsMatchIn(id) || only("audio") -> ModelType.AUDIO
                Regex("(^|[/_-])ocr([/_-]|$)").containsMatchIn(id) -> ModelType.OCR
                chatEvidence || knownChatFamily(id) -> ModelType.CHAT
                else -> ModelType.UNKNOWN
            }
        }
    }
}

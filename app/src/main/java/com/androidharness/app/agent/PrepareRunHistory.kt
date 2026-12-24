package com.androidharness.app.agent

import com.androidharness.app.core.ChatMessage
import com.androidharness.app.llm.ProviderConfig
import com.androidharness.app.llm.RequestOptions

/**
 * Model-capability gate and history resolve extracted verbatim from
 * AgentEngine.prepareRun (god-object slice): a known non-chat model
 * is refused before anything is sent, then history is resolved
 * (images resolved, workspace notes annotated outside Chat, chat
 * image context attached for image-capable Chat) and image data is
 * stripped up front for a text-only model. Engine dependencies
 * arrive through [Host] (the engine's own image-store bound
 * references, image resolver and vision-fallback strip, read at call
 * time), so the working history bytes are identical to the
 * in-engine code. Those bytes are sent-prefix material and must not
 * change here. The one textual deviation is the gate exit:
 * `return null` for the original `return@withContext null`, because
 * this function is not itself inside the run-context withContext;
 * prepareRun turns the null back into its own withContext null.
 */
internal object PrepareRunHistory {

    /** Engine dependencies for [prepare]. */
    internal class Host(
        val resolveImage: (com.androidharness.app.core.ImageRef) ->
            com.androidharness.app.core.ImageData?,
        val loadImage: suspend (String) -> com.androidharness.app.core.ImageData?,
        val withImagesResolved: (ChatMessage) -> ChatMessage,
        val stripImagesWithVisionFallback: suspend (
            List<ChatMessage>, ProviderConfig, String,
            com.androidharness.app.data.FunctionalModelsConfig,
            suspend (AgentEvent) -> Unit,
        ) -> Pair<List<ChatMessage>, Boolean>,
    )

    /** The resolved working history; null from [prepare] means gated. */
    internal class Result(
        val imageCapable: Boolean,
        val working: MutableList<ChatMessage>,
        val turnImages: com.androidharness.app.tools.ChatImageTurnInventory,
        val visionAvailable: Boolean,
    )

    suspend fun prepare(
        host: Host,
        config: ProviderConfig,
        apiKey: String,
        options: RequestOptions,
        conversation: com.androidharness.app.data.ConversationConfig,
        history: List<ChatMessage>,
        localChat: Boolean,
        agentContextEnabled: Boolean,
        projectConfig: com.androidharness.app.config.HarnessConfig,
        emit: suspend (AgentEvent) -> Unit,
    ): Result? {
        // The provider's catalog knows best in both modes; the name heuristic only fills in when it is silent.
        val capabilities = com.androidharness.app.llm.ModelCapabilities.of(config, options.modelCatalogs)
        if (!localChat && !capabilities.modelType.chatLike &&
            capabilities.modelType != com.androidharness.app.llm.ModelCapabilities.ModelType.UNKNOWN) {
            emit(AgentEvent.Notice(
                "${config.model} is a ${capabilities.modelType.label.lowercase()} model, not a normal chat model. " +
                    "AH2 did not send this chat, tools, or images to it. Switch to a chat model, or use the " +
                    "matching media or voice tool if one is configured."))
            emit(AgentEvent.Finished())
            return null
        }
        val imageCapable = capabilities.nativeImages
        val chatHistory = if (agentContextEnabled) history else com.androidharness.app.local.LocalChatCodec.plainChatMessages(history)
        // Resolve first; delivery status is reconciled with the actual request bytes below.
        val resolvedHistory = chatHistory.map { host.withImagesResolved(it) }
            .let { if (conversation.isChat) it else ImageWorkspaceNotes.clampThenAnnotate(it, modelSeesImages = imageCapable) }
        val working = (if (conversation.isChat && imageCapable)
            ChatImageContext.attach(resolvedHistory, resolve = host.resolveImage, load = host.loadImage) else resolvedHistory).toMutableList()
        // If active model is known to be text-only, strip image data upfront.
        // A configured functional Vision model describes the images first
        // (issue #157); unset or failed falls back to OCR/omission exactly
        // as before.
        if (!localChat && !imageCapable) {
            val (sanitized, _) = host.stripImagesWithVisionFallback(
                working, config, apiKey, projectConfig.functionalModels) { emit(it) }
            working.clear()
            working.addAll(sanitized)
        }
        val turnImages = com.androidharness.app.tools.ChatImageTurnInventory(working)
        var visionAvailable = imageCapable
        return Result(imageCapable, working, turnImages, visionAvailable)
    }
}

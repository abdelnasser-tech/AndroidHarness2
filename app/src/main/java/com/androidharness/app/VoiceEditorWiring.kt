package com.androidharness.app

import com.androidharness.app.data.ProviderRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/**
 * Voice/editor/local-model/ChatGPT/provider construction extracted
 * from [AppContainer] (god-object slice): the voice provider
 * repository, Edge voice catalogue and version provider, the TTS
 * controller, the editor scope and draft/tab stores, the local model
 * manager, the ChatGPT account store, and the provider repository.
 * The container keeps each declaration at its exact former position
 * (after runtimePolicy, before the provider-statics init) and only
 * delegates here, so construction order is identical by
 * construction: every builder reads only members declared earlier in
 * the container (appContext, keys, settings, and the managers above
 * it in this chain), exactly as the inline initializers did. The
 * ChatGPT callbacks capture the container receiver and resolve
 * settings/runManager at call time, exactly as inline — in
 * particular the disconnect callback still reads the
 * later-declared runManager only when invoked, never during
 * construction. No prompt, tool, schema, settings, or cache-prefix
 * change.
 */

/** Delegates from [AppContainer.voiceProviders]; see there for position. */
internal fun AppContainer.buildVoiceProviders() =
    com.androidharness.app.data.audio.VoiceProviderRepository(appContext, keys)

/** Delegates from [AppContainer.edgeVoices]; see there for position. */
internal fun AppContainer.buildEdgeVoices() =
    com.androidharness.app.data.audio.EdgeVoiceCatalog(appContext)

/** Delegates from [AppContainer.edgeVersion]; see there for position. */
internal fun AppContainer.buildEdgeVersion() =
    com.androidharness.app.data.audio.EdgeVersionProvider(appContext)

/** Delegates from [AppContainer.tts]; see there for position. */
internal fun AppContainer.buildTts() =
    com.androidharness.app.data.audio.TtsController(appContext, settings, keys, voiceProviders, edgeVoices, edgeVersion)

/** Delegates from [AppContainer.editorScope]; see there for position. */
internal fun AppContainer.buildEditorScope() =
    kotlinx.coroutines.CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

/** Delegates from [AppContainer.editorDrafts]; see there for position. */
internal fun AppContainer.buildEditorDrafts() =
    com.androidharness.app.ui.files.EditorDraftStore(
        java.io.File(appContext.noBackupFilesDir, "editor-drafts"), editorScope)

/** Delegates from [AppContainer.editorTabs]; see there for position. */
internal fun AppContainer.buildEditorTabs() =
    com.androidharness.app.ui.files.EditorTabsStore(
        java.io.File(appContext.noBackupFilesDir, "editor-tabs"), editorScope)

/** Delegates from [AppContainer.localModels]; see there for position. */
internal fun AppContainer.buildLocalModels() =
    com.androidharness.app.local.LocalModelManager(appContext)

/** Delegates from [AppContainer.chatGpt]; see there for position. */
internal fun AppContainer.buildChatGpt() =
    com.androidharness.app.chatgpt.ChatGptAccounts(keys::chatGptCredentials, keys::putChatGptCredentials,
        onConnected = { config ->
            settings.setActiveSelection(config.id, config.model)
        }, onDisconnected = { id ->
            runManager.runningSessionIds.value.filter {
                val saved = runManager.controls.flow(it).value
                saved.provider?.id == id || id in saved.usedProviderIds ||
                    runManager.subagents.runs.value.any { run -> run.sessionId == it && run.status.active && run.providerId == id }
            }
                .forEach { runManager.stopAndJoin(it) }
        })

/** Delegates from [AppContainer.providers]; see there for position. */
internal fun AppContainer.buildProviders(): ProviderRepository =
    ProviderRepository(appContext, keys, localModels, chatGpt, settings)

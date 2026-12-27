package com.androidharness.app

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Source pin for the voice/editor/local-model/ChatGPT/provider
 * god-object slice: the construction expressions live in
 * VoiceEditorWiring.kt as AppContainer extensions, the container
 * keeps every declaration at its exact former position (after
 * runtimePolicy, before the provider-statics init) and only
 * delegates, and the construction arguments — including the ChatGPT
 * connect/disconnect callbacks, which resolve settings/runManager at
 * call time — moved verbatim. No construction-order, capture-timing,
 * prompt, tool, schema, settings, or cache-prefix change may ride
 * along with the extraction.
 */
class VoiceEditorExtractionTest {
    private fun source(name: String): String =
        File("src/main/java/com/androidharness/app/$name").readText()

    @Test
    fun containerDelegatesAtSameDeclarationPositions() {
        val app = source("HarnessApp.kt")
        val delegates = listOf(
            "val voiceProviders = buildVoiceProviders()",
            "val edgeVoices by lazy { buildEdgeVoices() }",
            "val edgeVersion by lazy { buildEdgeVersion() }",
            "val tts = buildTts()",
            "internal val editorScope = buildEditorScope()",
            "internal val editorDrafts by lazy { buildEditorDrafts() }",
            "internal val editorTabs by lazy { buildEditorTabs() }",
            "val localModels = buildLocalModels()",
            "val chatGpt = buildChatGpt()",
            "val providers: ProviderRepository = buildProviders()",
        )
        delegates.forEach { assertTrue(it, app.contains(it)) }
        delegates.forEach {
            assertEquals(it, 1, Regex(Regex.escape(it)).findAll(app).count())
        }
        // Declaration order inside the chain is unchanged.
        val positions = delegates.map { app.indexOf(it) }
        assertEquals(positions.sorted(), positions)
        // The chain still sits after runtimePolicy and before the
        // provider-statics init that reads providers/chatGpt/localModels.
        assertTrue(positions.first() > app.indexOf("val runtimePolicy"))
        assertTrue(positions.last() < app.indexOf("init { installProviderStatics() }"))
        // The construction expressions themselves left the container.
        assertFalse(app.contains("VoiceProviderRepository(appContext"))
        assertFalse(app.contains("EdgeVoiceCatalog(appContext)"))
        assertFalse(app.contains("EdgeVersionProvider(appContext)"))
        assertFalse(app.contains("TtsController(appContext"))
        assertFalse(app.contains("CoroutineScope(SupervisorJob()"))
        assertFalse(app.contains("EditorDraftStore("))
        assertFalse(app.contains("EditorTabsStore("))
        assertFalse(app.contains("LocalModelManager(appContext)"))
        assertFalse(app.contains("ChatGptAccounts(keys::"))
        assertFalse(app.contains("ProviderRepository(appContext"))
        assertFalse(app.contains("setActiveSelection"))
        assertFalse(app.contains("stopAndJoin"))
    }

    @Test
    fun constructionArgumentsAreVerbatim() {
        val moved = source("VoiceEditorWiring.kt")
        val expected = listOf(
            "internal fun AppContainer.buildVoiceProviders()",
            "com.androidharness.app.data.audio.VoiceProviderRepository(appContext, keys)",
            "internal fun AppContainer.buildEdgeVoices()",
            "com.androidharness.app.data.audio.EdgeVoiceCatalog(appContext)",
            "internal fun AppContainer.buildEdgeVersion()",
            "com.androidharness.app.data.audio.EdgeVersionProvider(appContext)",
            "internal fun AppContainer.buildTts()",
            "com.androidharness.app.data.audio.TtsController(appContext, settings, keys, voiceProviders, edgeVoices, edgeVersion)",
            "internal fun AppContainer.buildEditorScope()",
            "kotlinx.coroutines.CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)",
            "internal fun AppContainer.buildEditorDrafts()",
            "com.androidharness.app.ui.files.EditorDraftStore(",
            "java.io.File(appContext.noBackupFilesDir, \"editor-drafts\"), editorScope)",
            "internal fun AppContainer.buildEditorTabs()",
            "com.androidharness.app.ui.files.EditorTabsStore(",
            "java.io.File(appContext.noBackupFilesDir, \"editor-tabs\"), editorScope)",
            "internal fun AppContainer.buildLocalModels()",
            "com.androidharness.app.local.LocalModelManager(appContext)",
            "internal fun AppContainer.buildChatGpt()",
            "com.androidharness.app.chatgpt.ChatGptAccounts(keys::chatGptCredentials, keys::putChatGptCredentials,",
            "onConnected = { config ->",
            "settings.setActiveSelection(config.id, config.model)",
            "onDisconnected = { id ->",
            "runManager.runningSessionIds.value.filter {",
            "val saved = runManager.controls.flow(it).value",
            "saved.provider?.id == id || id in saved.usedProviderIds ||",
            "runManager.subagents.runs.value.any { run -> run.sessionId == it && run.status.active && run.providerId == id }",
            ".forEach { runManager.stopAndJoin(it) }",
            "internal fun AppContainer.buildProviders(): ProviderRepository =",
            "ProviderRepository(appContext, keys, localModels, chatGpt, settings)",
        )
        expected.forEach { assertTrue(it, moved.contains(it)) }
        val positions = expected.map { moved.indexOf(it) }
        assertEquals(positions.sorted(), positions)
    }
}
